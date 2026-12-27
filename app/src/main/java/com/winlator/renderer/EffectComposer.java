package com.winlator.renderer;

import android.opengl.GLES20;

import com.winlator.renderer.effects.Anime4KUpscaler;
import com.winlator.renderer.effects.Effect;
import com.winlator.renderer.material.ScreenMaterial;

import java.util.ArrayList;

public class EffectComposer {
    private final GLRenderer renderer;
    private RenderTarget readBuffer = null;
    private RenderTarget writeBuffer = null;
    private final ArrayList<Effect> effects = new ArrayList<>();
    /* runs before the effects, on the picture in its own size */
    private Anime4KUpscaler upscaler = null;

    public EffectComposer(GLRenderer renderer) {
        this.renderer = renderer;
    }

    public synchronized void addEffect(Effect effect) {
        if (!effects.contains(effect)) effects.add(effect);
        renderer.xServerView.requestRender();
    }

    public synchronized void removeEffect(Effect effect) {
        effects.remove(effect);
        renderer.xServerView.requestRender();
    }

    public synchronized  <T extends Effect> T getEffect(Class<T> effectClass) {
        for (Effect effect : effects) {
            if (effect.getClass() == effectClass) return (T)effect;
        }
        return null;
    }

    public synchronized boolean hasEffects() {
        return !effects.isEmpty() || upscaler != null;
    }

    public synchronized boolean isAnime4KEnabled() {
        return upscaler != null;
    }

    public synchronized void setAnime4KEnabled(boolean enabled) {
        if (enabled == (upscaler != null)) return;
        if (!enabled) {
            final Anime4KUpscaler oldUpscaler = upscaler;
            renderer.xServerView.queueEvent(oldUpscaler::destroy);
        }
        upscaler = enabled ? new Anime4KUpscaler() : null;
        renderer.viewportNeedsUpdate = true;
        renderer.xServerView.requestRender();
    }

    public synchronized void onContextLost() {
        readBuffer = null;
        writeBuffer = null;
        if (upscaler != null) upscaler.onContextLost();
        for (Effect effect : effects) effect.getMaterial().onContextLost();
    }

    private void swapBuffers() {
        RenderTarget tmp = writeBuffer;
        writeBuffer = readBuffer;
        readBuffer = tmp;
    }

    private void renderEffect(Effect effect) {
        ScreenMaterial material = effect.getMaterial();
        material.use();
        renderer.quadVertices.bind(material.programId);

        material.setUniformVec2(material.uniforms.resolution, renderer.surfaceWidth, renderer.surfaceHeight);


        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, readBuffer.getTextureId());
        material.setUniformInt(material.uniforms.screenTexture, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, renderer.quadVertices.count());
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
    }

    private void initBuffers() {
        if (readBuffer == null) {
            readBuffer = new RenderTarget();
            readBuffer.allocateFramebuffer(renderer.surfaceWidth, renderer.surfaceHeight);
        }

        if (writeBuffer == null) {
            writeBuffer = new RenderTarget();
            writeBuffer.allocateFramebuffer(renderer.surfaceWidth, renderer.surfaceHeight);
        }
    }

    /* false if the picture is not enlarged enough to gain anything, or the device can't do it */
    private boolean renderUpscaled(int framebuffer) {
        int[] size = renderer.getSourceSize();
        if (size == null) return false;
        int source = upscaler.begin(renderer.xServerView.getContext(), size[0], size[1]);
        if (source == 0) return false;

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, source);
        GLES20.glViewport(0, 0, size[0], size[1]);
        renderer.drawScene();
        upscaler.process(renderer.quadVertices);

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer);
        renderer.viewportNeedsUpdate = true;
        renderer.updateViewport();
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        upscaler.drawOutput(renderer.quadVertices);
        /* on top, in full resolution: the pointer is not part of the game's picture */
        renderer.drawCursor();
        return true;
    }

    public synchronized void render() {
        int framebuffer = 0;
        if (!effects.isEmpty()) {
            initBuffers();
            framebuffer = readBuffer.getFramebuffer();
        }

        if (upscaler == null || !renderUpscaled(framebuffer)) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer);
            renderer.drawFrame();
        }

        for (Effect effect : effects) {
            boolean renderToScreen = effect == effects.get(effects.size()-1);

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, !renderToScreen ? writeBuffer.getFramebuffer() : 0);
            GLES20.glViewport(0, 0, renderer.surfaceWidth, renderer.surfaceHeight);
            renderer.viewportNeedsUpdate = true;
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            renderEffect(effect);
            swapBuffers();
        }
    }
}