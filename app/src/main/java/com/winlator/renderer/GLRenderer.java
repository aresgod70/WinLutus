package com.winlator.renderer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.util.Log;

import androidx.core.graphics.ColorUtils;

import com.winlator.R;
import com.winlator.core.Bitmask;
import com.winlator.core.Callback;
import com.winlator.core.GPUHelper;
import com.winlator.core.ImageUtils;
import com.winlator.math.Mathf;
import com.winlator.math.XForm;
import com.winlator.renderer.effects.Anime4KUpscaler;
import com.winlator.renderer.material.CursorMaterial;
import com.winlator.renderer.material.ScreenMaterial;
import com.winlator.renderer.material.WindowMaterial;
import com.winlator.widget.XServerView;
import com.winlator.xserver.Cursor;
import com.winlator.xserver.Decoration;
import com.winlator.xserver.Drawable;
import com.winlator.xserver.Pointer;
import com.winlator.xserver.ScreenInfo;
import com.winlator.xserver.Window;
import com.winlator.xserver.WindowAttributes;
import com.winlator.xserver.WindowManager;
import com.winlator.xserver.XLock;
import com.winlator.xserver.XServer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

public class GLRenderer implements GLSurfaceView.Renderer, WindowManager.OnWindowModificationListener, Pointer.OnPointerMotionListener {
    public final XServerView xServerView;
    private final XServer xServer;
    protected final VertexAttribute quadVertices = new VertexAttribute("position", 2);
    private final float[] tmpXForm1 = XForm.getInstance();
    private final float[] tmpXForm2 = XForm.getInstance();
    private final CursorMaterial cursorMaterial = new CursorMaterial();
    private final WindowMaterial windowMaterial = new WindowMaterial();
    public final ViewTransformation viewTransformation = new ViewTransformation();
    private final Drawable rootCursorDrawable;
    private final ArrayList<RenderableWindow> renderableWindows = new ArrayList<>();
    private boolean forceWindowsFullscreen;
    /* stretch a game window that nearly fills the screen (e.g. 4:3 on 16:9) to the whole screen */
    private boolean stretchWindows;
    private boolean fullscreen = false;
    private boolean toggleFullscreen = false;
    protected boolean viewportNeedsUpdate = true;
    private boolean cursorVisible = true;
    private float cursorScale = 1.0f;
    private int cursorBackColor = 0xffffff;
    private int cursorForeColor = 0x000000;
    private boolean screenOffsetYRelativeToCursor = false;
    private float magnifierZoom = 1.0f;
    protected short surfaceWidth;
    protected short surfaceHeight;
    public final EffectComposer effectComposer = new EffectComposer(this);
    private boolean surfaceCreated = false;
    /* The part of the X screen shown on the device: Wine's virtual desktop window, which becomes
     * smaller (or larger) than the screen when a game or the user changes the resolution, so it
     * is scaled to fill the view instead of sitting in a corner. The whole screen without one. */
    private short sceneX = 0;
    private short sceneY = 0;
    private short sceneWidth;
    private short sceneHeight;
    /* shown while there is no desktop window: the size Wine's desktop is started with */
    private short defaultSceneWidth;
    private short defaultSceneHeight;
    private Runnable onSceneChangedListener;

    public GLRenderer(XServerView xServerView, XServer xServer) {
        this.xServerView = xServerView;
        this.xServer = xServer;
        sceneWidth = defaultSceneWidth = xServer.screenInfo.width;
        sceneHeight = defaultSceneHeight = xServer.screenInfo.height;
        rootCursorDrawable = createRootCursorDrawable();

        quadVertices.put(new float[]{
            0.0f, 0.0f,
            0.0f, 1.0f,
            1.0f, 0.0f,
            1.0f, 1.0f
        });

        xServer.windowManager.addOnWindowModificationListener(this);
        xServer.pointer.addOnPointerMotionListener(this);
    }

    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        GPUHelper.setGlobalEGLContext();

        /* Called again only when Android dropped the EGL context (setPreserveEGLContextOnPause is a hint):
         * every cached GL object id is now invalid, so forget them and let them be recreated lazily */
        if (surfaceCreated) {
            Log.w("GLRenderer", "EGL context was recreated, restoring GL resources");
            quadVertices.onContextLost();
            cursorMaterial.onContextLost();
            windowMaterial.onContextLost();
            effectComposer.onContextLost();
            if (rootCursorDrawable.getTexture() != null) rootCursorDrawable.getTexture().onContextLost();
            try (XLock lock = xServer.lock(XServer.Lockable.DRAWABLE_MANAGER, XServer.Lockable.CURSOR_MANAGER)) {
                xServer.drawableManager.onContextLost();
                xServer.cursorManager.onContextLost();
            }
            viewportNeedsUpdate = true;
        }
        surfaceCreated = true;

        GLES20.glFrontFace(GLES20.GL_CCW);
        GLES20.glDisable(GLES20.GL_CULL_FACE);

        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDepthMask(false);

        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glClearColor(0.0f, 0.0f, 0.0f, 0.0f);
    }

    @Override
    public void onSurfaceChanged(GL10 gl, int width, int height) {
        surfaceWidth = (short)width;
        surfaceHeight = (short)height;
        viewTransformation.update(width, height, sceneWidth, sceneHeight);
        viewportNeedsUpdate = true;
    }

    @Override
    public void onDrawFrame(GL10 gl) {
        if (toggleFullscreen) {
            fullscreen = !fullscreen;
            toggleFullscreen = false;
            viewportNeedsUpdate = true;
            /* the touch mapping follows the viewport */
            if (onSceneChangedListener != null) onSceneChangedListener.run();
        }

        if (effectComposer.hasEffects()) {
            effectComposer.render();
        }
        else drawFrame();
    }

    protected void drawFrame() {
        updateViewport();
        drawScene();
        drawCursor();
    }

    protected void updateViewport() {
        if (viewportNeedsUpdate) {
            if (fullscreen) {
                GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight);
            }
            else GLES20.glViewport(viewTransformation.viewOffsetX, viewTransformation.viewOffsetY, viewTransformation.viewWidth, viewTransformation.viewHeight);
            viewportNeedsUpdate = false;
        }
    }

    /* the windows, without the pointer, into the current viewport */
    protected void drawScene() {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        float pointerX = 0;
        float pointerY = 0;
        float magnifierZoom = !screenOffsetYRelativeToCursor ? this.magnifierZoom : 1.0f;

        if (magnifierZoom != 1.0f) {
            pointerX = Mathf.clamp((xServer.pointer.getX() - sceneX) * magnifierZoom - sceneWidth * 0.5f, 0, sceneWidth * Math.abs(1.0f - magnifierZoom));
        }

        if (screenOffsetYRelativeToCursor || magnifierZoom != 1.0f) {
            float scaleY = magnifierZoom != 1.0f ? Math.abs(1.0f - magnifierZoom) : 0.5f;
            float offsetY = sceneHeight * (screenOffsetYRelativeToCursor ? 0.25f : 0.5f);
            pointerY = Mathf.clamp((xServer.pointer.getY() - sceneY) * magnifierZoom - offsetY, 0, sceneHeight * scaleY);
        }

        XForm.makeTransform(tmpXForm2, -sceneX * magnifierZoom - pointerX, -sceneY * magnifierZoom - pointerY, magnifierZoom, magnifierZoom, 0);

        if (stretchWindows) checkLetterboxes();
        renderWindows();
    }

    /* after drawScene() */
    protected void drawCursor() {
        if (cursorVisible) renderCursor();
    }

    /* The size of the picture before it is scaled to the device's screen: the scene, or less when the
     * window on top is itself stretched over the scene. Null if it is not shown enlarged, or magnified. */
    protected int[] getSourceSize() {
        if (magnifierZoom != 1.0f) return null;
        float scaleX = 1.0f, scaleY = 1.0f;
        for (int i = renderableWindows.size() - 1; i >= 0; i--) {
            RenderableWindow window = renderableWindows.get(i);
            if (window.inferiorOverlay || window.content.isOffscreenStorage() || window.content.isAwaitingFirstPresent()) continue;
            FullscreenTransformation ft = window.fullscreenTransformation;
            int width = ft != null ? ft.width : window.content.width;
            int height = ft != null ? ft.height : window.content.height;
            if (width <= 0 || height <= 0 || width * height < sceneWidth * sceneHeight / 2) continue;
            scaleX = Math.min((float)window.content.width / width, 1.0f);
            scaleY = Math.min((float)window.content.height / height, 1.0f);
            break;
        }

        int width = Math.round(sceneWidth * scaleX);
        int height = Math.round(sceneHeight * scaleY);
        int viewWidth = fullscreen ? surfaceWidth : viewTransformation.viewWidth;
        int viewHeight = fullscreen ? surfaceHeight : viewTransformation.viewHeight;
        return Anime4KUpscaler.isUseful(width, height, viewWidth, viewHeight) ? new int[]{width, height} : null;
    }

    /* finds black bars in windows that cover the screen, see FullscreenTransformation.checkLetterbox() */
    private void checkLetterboxes() {
        long now = System.currentTimeMillis();
        boolean changed = false;
        try (XLock lock = xServer.lock(XServer.Lockable.DRAWABLE_MANAGER)) {
            for (RenderableWindow window : renderableWindows) {
                FullscreenTransformation ft = window.fullscreenTransformation;
                if (ft == null || !ft.letterbox || window.inferiorOverlay) continue;
                if (ft.checkLetterbox(window.content, now)) {
                    ft.updateLetterbox(sceneX, sceneY, sceneWidth, sceneHeight);
                    changed = true;
                }
            }
        }
        /* the check runs on drawn frames only; look again soon while bars are being found */
        if (changed) xServerView.requestRender();
    }

    @Override
    public void onMapWindow(Window window) {
        xServerView.queueEvent(this::updateScene);
        xServerView.requestRender();
    }

    @Override
    public void onUnmapWindow(Window window) {
        xServerView.queueEvent(this::updateScene);
        xServerView.requestRender();
    }

    @Override
    public void onChangeWindowZOrder(Window window) {
        xServerView.queueEvent(this::updateScene);
        xServerView.requestRender();
    }

    @Override
    public void onUpdateWindowContent(Window window) {
        xServerView.requestRender();
    }

    @Override
    public void onUpdateWindowGeometry(final Window window, boolean resized) {
        if (resized) {
            xServerView.queueEvent(this::updateScene);
        }
        else xServerView.queueEvent(() -> updateWindowPosition(window));
        xServerView.requestRender();
    }

    @Override
    public void onUpdateWindowAttributes(Window window, Bitmask mask) {
        if (mask.isSet(WindowAttributes.FLAG_CURSOR)) xServerView.requestRender();
    }

    @Override
    public void onPointerMove(short x, short y) {
        xServerView.requestRender();
    }

    private void renderCursorDrawable(Drawable drawable, int x, int y) {
        synchronized (drawable.renderLock) {
            Texture texture = drawable.getTexture();
            texture.updateFromDrawable();

            XForm.set(tmpXForm1, x, y, drawable.width * cursorScale, drawable.height * cursorScale);
            XForm.multiply(tmpXForm1, tmpXForm1, tmpXForm2);

            cursorMaterial.setUniformColor(cursorMaterial.uniforms.backColor, cursorBackColor);
            cursorMaterial.setUniformColor(cursorMaterial.uniforms.foreColor, cursorForeColor);

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture.getTextureId());
            cursorMaterial.setUniformInt(cursorMaterial.uniforms.texture, 0);
            cursorMaterial.setUniformFloatArray(cursorMaterial.uniforms.xform, tmpXForm1);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, quadVertices.count());
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        }
    }

    private void renderWindowDrawable(Drawable drawable, int x, int y, boolean transparent, FullscreenTransformation fullscreenTransformation) {
        synchronized (drawable.renderLock) {
            Texture texture = drawable.getTexture();
            texture.updateFromDrawable();

            if (fullscreenTransformation != null) {
                XForm.set(tmpXForm1, fullscreenTransformation.x, fullscreenTransformation.y, fullscreenTransformation.width, fullscreenTransformation.height);
            }
            else XForm.set(tmpXForm1, x, y, drawable.width, drawable.height);

            XForm.multiply(tmpXForm1, tmpXForm1, tmpXForm2);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture.getTextureId());
            windowMaterial.setUniformInt(windowMaterial.uniforms.texture, 0);
            windowMaterial.setUniformFloat(windowMaterial.uniforms.noAlpha, !transparent ? 1.0f : 0.0f);
            windowMaterial.setUniformFloatArray(windowMaterial.uniforms.xform, tmpXForm1);
            windowMaterial.setUniformBool(windowMaterial.uniforms.flipY, texture.isFlipY());
            windowMaterial.setUniformVec4(windowMaterial.uniforms.uvRect, 0.0f, 0.0f, 1.0f, 1.0f);
            windowMaterial.setUniformVec4(windowMaterial.uniforms.uvClamp, 0.0f, 0.0f, 1.0f, 1.0f);

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, quadVertices.count());
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        }
    }

    /* Shows what was drawn into a window with an IncludeInferiors GC (Wine's window DCs) above its
     * child windows until they show a newer frame: e.g. a GDI video child window over the game's
     * GL/Vulkan client window. For desktop windows only while it keeps being redrawn. */
    private static final long INFERIOR_OVERLAY_MAX_AGE = 300;

    private void renderInferiorOverlay(Drawable drawable, int x, int y, FullscreenTransformation fullscreenTransformation, long childPresentTime) {
        short[] rects = drawable.getInferiorOverlays(INFERIOR_OVERLAY_MAX_AGE, childPresentTime);
        if (rects == null || !drawable.hasOwnData()) return;

        synchronized (drawable.renderLock) {
            Texture texture = drawable.getTexture();
            boolean ownMainTexture = texture != null && !(texture instanceof GPUImage) && texture.getOwner() == drawable;
            if (!ownMainTexture) texture = drawable.getOwnTexture();
            texture.updateFromDrawable();
            if (!texture.isAllocated()) return;

            float baseX = x, baseY = y, scaleX = 1.0f, scaleY = 1.0f;
            if (fullscreenTransformation != null) {
                baseX = fullscreenTransformation.x;
                baseY = fullscreenTransformation.y;
                scaleX = (float)fullscreenTransformation.width / drawable.width;
                scaleY = (float)fullscreenTransformation.height / drawable.height;
            }

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture.getTextureId());
            windowMaterial.setUniformInt(windowMaterial.uniforms.texture, 0);
            windowMaterial.setUniformFloat(windowMaterial.uniforms.noAlpha, 1.0f);
            windowMaterial.setUniformBool(windowMaterial.uniforms.flipY, false);
            for (int i = 0; i + 3 < rects.length; i += 4) {
                float rectX = rects[i], rectY = rects[i+1], rectWidth = rects[i+2], rectHeight = rects[i+3];
                XForm.set(tmpXForm1, baseX + rectX * scaleX, baseY + rectY * scaleY, rectWidth * scaleX, rectHeight * scaleY);
                XForm.multiply(tmpXForm1, tmpXForm1, tmpXForm2);
                windowMaterial.setUniformFloatArray(windowMaterial.uniforms.xform, tmpXForm1);
                windowMaterial.setUniformVec4(windowMaterial.uniforms.uvRect, rectX / drawable.width, rectY / drawable.height,
                    rectWidth / drawable.width, rectHeight / drawable.height);
                /* scaled up, linear filtering at the rect's edge would blend in the pixels next to it
                   (often black), leaving a thin dark line where the part ends: read only inside it */
                windowMaterial.setUniformVec4(windowMaterial.uniforms.uvClamp,
                    (rectX + 0.5f) / drawable.width, (rectY + 0.5f) / drawable.height,
                    (rectX + rectWidth - 0.5f) / drawable.width, (rectY + rectHeight - 0.5f) / drawable.height);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, quadVertices.count());
            }
            windowMaterial.setUniformVec4(windowMaterial.uniforms.uvRect, 0.0f, 0.0f, 1.0f, 1.0f);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        }
    }

    /* Time of the last frame shown by the children of the window whose overlay entry is at index */
    private long getChildPresentTime(int index) {
        RenderableWindow overlay = renderableWindows.get(index);
        if (!overlay.keepOverlays) return -1;
        long time = 0;
        for (int i = index - 1; i >= 0 && renderableWindows.get(i).content != overlay.content; i--) {
            time = Math.max(time, renderableWindows.get(i).content.getLastPresentTime());
        }
        return time;
    }

    private void renderWindows() {
        windowMaterial.use();
        windowMaterial.setUniformVec2(windowMaterial.uniforms.viewSize, sceneWidth, sceneHeight);
        quadVertices.bind(windowMaterial.programId);

        try (XLock lock = xServer.lock(XServer.Lockable.DRAWABLE_MANAGER)) {
            for (int i = 0; i < renderableWindows.size(); i++) {
                RenderableWindow window = renderableWindows.get(i);
                if (window.inferiorOverlay) {
                    renderInferiorOverlay(window.content, window.rootX, window.rootY, window.fullscreenTransformation, getChildPresentTime(i));
                    continue;
                }
                if (!window.content.isOffscreenStorage() && !window.content.isAwaitingFirstPresent()) {
                    renderWindowDrawable(window.content, window.rootX, window.rootY, window.transparent, window.fullscreenTransformation);
                }
            }
        }

        quadVertices.disable();
    }

    private void renderCursor() {
        cursorMaterial.use();
        cursorMaterial.setUniformVec2(cursorMaterial.uniforms.viewSize, sceneWidth, sceneHeight);
        quadVertices.bind(cursorMaterial.programId);

        try (XLock lock = xServer.lock(XServer.Lockable.DRAWABLE_MANAGER)) {
            Window pointWindow = xServer.inputDeviceManager.getPointWindow();
            Cursor cursor = pointWindow != null ? pointWindow.attributes.getCursor() : null;
            short x = xServer.pointer.getClampedX();
            short y = xServer.pointer.getClampedY();

            if (cursor != null) {
                if (cursor.isVisible()) renderCursorDrawable(cursor.cursorImage, x - cursor.hotSpotX, y - cursor.hotSpotY);
            }
            else renderCursorDrawable(rootCursorDrawable, x, y);
        }

        quadVertices.disable();
    }

    public void toggleFullscreen() {
        toggleFullscreen = true;
        xServerView.requestRender();
    }

    private Drawable createRootCursorDrawable() {
        Context context = xServerView.getContext();
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inScaled = false;
        Bitmap bitmap = BitmapFactory.decodeResource(context.getResources(), R.drawable.cursor, options);
        return Drawable.fromBitmap(bitmap);
    }

    private void updateScene() {
        try (XLock lock = xServer.lock(XServer.Lockable.WINDOW_MANAGER, XServer.Lockable.DRAWABLE_MANAGER)) {
            updateSceneRect();
            renderableWindows.clear();
            collectRenderableWindows(xServer.windowManager.rootWindow, xServer.windowManager.rootWindow.getX(), xServer.windowManager.rootWindow.getY());
        }
    }

    /* the size Wine's desktop is started with, when the X screen is made larger than it */
    public void setDefaultSceneSize(short width, short height) {
        /* set now: the touch view reads the scene size before the GL thread runs */
        defaultSceneWidth = sceneWidth = width;
        defaultSceneHeight = sceneHeight = height;
        viewportNeedsUpdate = true;
        xServerView.queueEvent(this::updateScene);
        xServerView.requestRender();
    }

    /* Called on the GL thread with the window manager locked */
    private void updateSceneRect() {
        short x = 0, y = 0, width = defaultSceneWidth, height = defaultSceneHeight;
        int largestArea = 0;
        for (Window child : xServer.windowManager.rootWindow.getChildren()) {
            /* mapped, not viewable: shortcuts hide the desktop window but still run the game in it */
            if (!child.attributes.isMapped() || !child.isDesktopWindow()) continue;
            int area = child.getWidth() * child.getHeight();
            if (child.getWidth() < ScreenInfo.MIN_WIDTH || child.getHeight() < ScreenInfo.MIN_HEIGHT || area <= largestArea) continue;
            largestArea = area;
            x = child.getX();
            y = child.getY();
            width = child.getWidth();
            height = child.getHeight();
        }

        if (x == sceneX && y == sceneY && width == sceneWidth && height == sceneHeight) return;
        sceneX = x;
        sceneY = y;
        sceneWidth = width;
        sceneHeight = height;
        if (surfaceWidth > 0 && surfaceHeight > 0) viewTransformation.update(surfaceWidth, surfaceHeight, sceneWidth, sceneHeight);
        viewportNeedsUpdate = true;
        if (onSceneChangedListener != null) onSceneChangedListener.run();
    }

    public short getSceneX() {
        return sceneX;
    }

    public short getSceneY() {
        return sceneY;
    }

    public short getSceneWidth() {
        return sceneWidth;
    }

    public short getSceneHeight() {
        return sceneHeight;
    }

    /* Runs on the GL thread when the shown part of the screen changes */
    public void setOnSceneChangedListener(Runnable onSceneChangedListener) {
        this.onSceneChangedListener = onSceneChangedListener;
    }

    private void collectRenderableWindows(Window window, int x, int y) {
        if (!window.isRenderable()) return;
        if (window != xServer.windowManager.rootWindow && window.attributes.isViewable()) {
            Window parent = window.getParent();
            boolean transparent = window.attributes.isTransparent() || parent.attributes.isTransparent() || parent.isLayered() || window.isLayered();

            if (forceWindowsFullscreen || stretchWindows) {
                short width = window.getWidth();
                short height = window.getHeight();
                FullscreenTransformation fullscreenTransformation = null;
                /* fill the shown desktop, not the whole (larger) X screen */
                ScreenInfo sceneInfo = new ScreenInfo(sceneWidth, sceneHeight);

                boolean coversScene = stretchWindows && !window.isDesktopWindow() && width == sceneWidth && height == sceneHeight
                    && x == sceneX && y == sceneY && window.getContent() != null;
                boolean inBounds;
                if (coversScene) inBounds = false;
                else if (forceWindowsFullscreen && !stretchWindows) {
                    inBounds = width >= ScreenInfo.MIN_WIDTH && height >= ScreenInfo.MIN_HEIGHT && width < sceneInfo.width && height < sceneInfo.height;
                }
                else {
                    /* stretching: also a window as tall or as wide as the screen (4:3 on 16:9);
                       without force fullscreen only one that nearly fills the screen, not dialogs */
                    boolean fits = width >= ScreenInfo.MIN_WIDTH && height >= ScreenInfo.MIN_HEIGHT
                        && width <= sceneInfo.width && height <= sceneInfo.height
                        && (width < sceneInfo.width || height < sceneInfo.height);
                    inBounds = fits && (forceWindowsFullscreen || width >= sceneInfo.width * 0.9f || height >= sceneInfo.height * 0.9f);
                }
                if (window.getType() == Window.Type.NORMAL && inBounds && window.hasNoDecorations()) {
                    fullscreenTransformation = window.getFullscreenTransformation();
                    if (fullscreenTransformation == null) window.setFullscreenTransformation(fullscreenTransformation = new FullscreenTransformation(window));
                    fullscreenTransformation.update(sceneInfo, window.getWidth(), window.getHeight(), stretchWindows);

                    if (parent != xServer.windowManager.rootWindow && parent.getChildCount() == 1 && parent.hasDecoration(Decoration.BORDER) && parent.hasDecoration(Decoration.TITLE)) {
                        FullscreenTransformation parentFullscreenTransformation = parent.getFullscreenTransformation();
                        if (parentFullscreenTransformation == null) parent.setFullscreenTransformation(parentFullscreenTransformation = new FullscreenTransformation(parent));
                        parentFullscreenTransformation.update(sceneInfo, parent.getWidth(), parent.getHeight(), stretchWindows);

                        removeRenderableWindow(parent);
                    }
                    else parent.setFullscreenTransformation(null);
                }
                else if (coversScene) {
                    /* the game drew its own black bars around the picture: crop them */
                    fullscreenTransformation = window.getFullscreenTransformation();
                    if (fullscreenTransformation == null) window.setFullscreenTransformation(fullscreenTransformation = new FullscreenTransformation(window));
                    fullscreenTransformation.updateLetterbox(sceneX, sceneY, sceneWidth, sceneHeight);
                }
                else window.setFullscreenTransformation(null);

                renderableWindows.add(new RenderableWindow(window.getContent(), x, y, transparent, fullscreenTransformation));
            }
            else {
                /* drop what an earlier stretch left, so clicks are not mapped through it */
                window.setFullscreenTransformation(null);
                renderableWindows.add(new RenderableWindow(window.getContent(), x, y, transparent, null));
            }
        }

        if (!window.attributes.isRenderSubwindows()) syncCompositeRedirectTexture(window);

        if (window.attributes.isRenderSubwindows()) {
            boolean hasViewableChild = false;
            for (Window child : window.getChildren()) {
                if (child.attributes.isViewable()) hasViewableChild = true;
                collectRenderableWindows(child, child.getX() + x, child.getY() + y);
            }

            if (hasViewableChild && window != xServer.windowManager.rootWindow && window.attributes.isViewable()) {
                FullscreenTransformation fullscreenTransformation = forceWindowsFullscreen || stretchWindows ? window.getFullscreenTransformation() : null;
                RenderableWindow overlay = new RenderableWindow(window.getContent(), x, y, false, fullscreenTransformation, true);
                /* not for the desktop: its children are other programs' windows, which can move */
                overlay.keepOverlays = !window.isDesktopWindow();
                renderableWindows.add(overlay);
            }
        }
    }

    private void syncCompositeRedirectTexture(Window window) {
        Drawable content = window.getContent();
        if (content == null) return;
        for (Window child : window.getChildren()) {
            if (child.getTag("compositeRedirectParent") != window || !child.isSurface()) continue;
            Texture texture = child.getContent().getTexture();
            if (texture != null && content.getTexture() != texture) content.setTexture(texture);
            break;
        }
    }

    private void removeRenderableWindow(Window window) {
        for (int i = 0; i < renderableWindows.size(); i++) {
            if (renderableWindows.get(i).content == window.getContent()) {
                renderableWindows.remove(i);
                break;
            }
        }
    }

    private void updateWindowPosition(Window window) {
        try (XLock lock = xServer.lock(XServer.Lockable.WINDOW_MANAGER)) {
            updateWindowTreePosition(window);
        }
    }

    /* the window and its children move together: the image of a Direct3D/Vulkan/OpenGL program
     * is a child window of its Wine window, which stayed behind when only the parent was updated */
    private void updateWindowTreePosition(Window window) {
        for (RenderableWindow renderableWindow : renderableWindows) {
            if (renderableWindow.content == window.getContent()) {
                renderableWindow.rootX = window.getRootX();
                renderableWindow.rootY = window.getRootY();
                break;
            }
        }
        for (Window child : window.getChildren()) updateWindowTreePosition(child);
    }

    public void setCursorVisible(boolean cursorVisible) {
        this.cursorVisible = cursorVisible;
        xServerView.requestRender();
    }

    public boolean isCursorVisible() {
        return cursorVisible;
    }

    public float getCursorScale() {
        return cursorScale;
    }

    public void setCursorScale(float cursorScale) {
        this.cursorScale = cursorScale;
    }

    public int getCursorColor() {
        return cursorBackColor;
    }

    public void setCursorColor(int cursorColor) {
        this.cursorBackColor = cursorColor;
        this.cursorForeColor = ColorUtils.calculateLuminance(cursorColor) < 0.5f ? 0xffffff : 0x000000;
    }

    public boolean isScreenOffsetYRelativeToCursor() {
        return screenOffsetYRelativeToCursor;
    }

    public void setScreenOffsetYRelativeToCursor(boolean screenOffsetYRelativeToCursor) {
        this.screenOffsetYRelativeToCursor = screenOffsetYRelativeToCursor;
        xServerView.requestRender();
    }

    public boolean isForceWindowsFullscreen() {
        return forceWindowsFullscreen;
    }

    public void setForceWindowsFullscreen(boolean forceWindowsFullscreen) {
        this.forceWindowsFullscreen = forceWindowsFullscreen;
    }

    public boolean isStretchWindows() {
        return stretchWindows;
    }

    public void setStretchWindows(boolean stretchWindows) {
        this.stretchWindows = stretchWindows;
        xServerView.queueEvent(this::updateScene);
        xServerView.requestRender();
    }

    public void setFullscreen(boolean fullscreen) {
        this.fullscreen = fullscreen;
        viewportNeedsUpdate = true;
        if (onSceneChangedListener != null) onSceneChangedListener.run();
        if (xServerView != null) xServerView.requestRender();
    }
    
    public boolean isFullscreen() {
        return fullscreen;
    }

    public float getMagnifierZoom() {
        return magnifierZoom;
    }

    public void setMagnifierZoom(float magnifierZoom) {
        this.magnifierZoom = magnifierZoom;
        xServerView.requestRender();
    }

    public int[] getPixelsARGB(int x, int y, int width, int height, boolean flipY) {
        ByteBuffer pixelBuffer = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder());
        GLES20.glReadPixels(x, y, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuffer);

        IntBuffer colors = pixelBuffer.asIntBuffer();
        int[] result = new int[width * height];
        if (flipY) {
            for (int i = 0; i < height; i++) {
                colors.position((height - i - 1) * width);
                colors.get(result, i * width, width);
            }
        }
        else colors.get(result);

        for (int i = 0; i < result.length; i++) {
            result[i] = ((result[i] & 0xff00ff00)) | ((result[i] & 0x000000ff) << 16) | ((result[i] & 0x00ff0000) >> 16);
        }
        return result;
    }

    public void takeWindowScreenshot(final Drawable drawable, final Callback<Bitmap> callback) {
        xServerView.queueEvent(() -> {
            synchronized (drawable.renderLock) {
                Texture texture = drawable.getTexture();
                texture.updateFromDrawable();

                int[] framebufferSize = ImageUtils.getScaledSize(drawable.width, drawable.height, 0, 256);

                RenderTarget renderTarget = new RenderTarget();
                renderTarget.allocateFramebuffer(framebufferSize[0], framebufferSize[1]);

                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, renderTarget.getFramebuffer());
                GLES20.glViewport(0, 0, framebufferSize[0], framebufferSize[1]);
                viewportNeedsUpdate = true;
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

                ScreenMaterial material = new ScreenMaterial();
                material.use();
                material.setUniformBool(material.uniforms.flipY, texture.isFlipY());
                quadVertices.bind(material.programId);

                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture.getTextureId());
                material.setUniformInt(material.uniforms.screenTexture, 0);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, quadVertices.count());
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
                quadVertices.disable();

                int[] colors = getPixelsARGB(0, 0, framebufferSize[0], framebufferSize[1], false);
                Bitmap bitmap = Bitmap.createBitmap(colors, framebufferSize[0], framebufferSize[1], Bitmap.Config.ARGB_8888);

                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                renderTarget.destroy();
                material.destroy();

                callback.call(bitmap);
            }
        });
        xServerView.requestRender();
    }
}
