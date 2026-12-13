package com.winlator.contentdialog;

import android.graphics.Bitmap;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.collection.ArrayMap;

import com.winlator.R;
import com.winlator.XServerDisplayActivity;
import com.winlator.core.ImageUtils;
import com.winlator.core.UnitUtils;
import com.winlator.renderer.GLRenderer;
import com.winlator.renderer.GPUImage;
import com.winlator.renderer.Texture;
import com.winlator.xserver.Drawable;
import com.winlator.xserver.Window;
import com.winlator.xserver.XLock;
import com.winlator.xserver.XServer;

import java.nio.ByteBuffer;
import java.util.ArrayList;

public class ActiveWindowsDialog extends ContentDialog {
    private final XServerDisplayActivity activity;
    private final ArrayMap<Window, Window> surfaceWindows = new ArrayMap<>();

    public ActiveWindowsDialog(XServerDisplayActivity activity) {
        super(activity, R.layout.active_windows_dialog);
        this.activity = activity;
        setCancelable(false);
        setTitle(R.string.active_windows);
        setIcon(R.drawable.icon_active_windows);

        Button showDesktopButton = findViewById(R.id.BTCancel);
        showDesktopButton.setVisibility(View.VISIBLE);
        showDesktopButton.setText(R.string.show_desktop);
        showDesktopButton.setOnClickListener((v) -> {
            activity.getWinHandler().showDesktop();
            dismiss();
        });

        ArrayList<Window> windows = collectActiveWindows();
        loadWindowViews(windows);
    }

    private void loadWindowViews(ArrayList<Window> windows) {
        if (windows.isEmpty()) {
            findViewById(R.id.TVEmptyText).setVisibility(View.VISIBLE);
            return;
        }

        XServer xServer = activity.getXServer();
        LinearLayout llWindowList = findViewById(R.id.LLWindowList);
        llWindowList.removeAllViews();
        GLRenderer renderer = xServer.getRenderer();

        LayoutInflater inflater = LayoutInflater.from(activity);
        float iconSize = UnitUtils.dpToPx(24);
        int imageHeight = (int)UnitUtils.dpToPx(116);

        for (int i = windows.size()-1; i >= 0; i--) {
            final Window window = windows.get(i);
            Window parent = window.getParent();
            View itemView = inflater.inflate(R.layout.active_window_list_item, llWindowList, false);
            ImageView ivIcon = itemView.findViewById(R.id.IVIcon);
            final ImageView ivWindow = itemView.findViewById(R.id.IVWindow);
            TextView tvName = itemView.findViewById(R.id.TVName);

            String title = window.getName();
            if (title.isEmpty()) title = parent.getName();
            tvName.setText(title);

            Bitmap icon = xServer.pixmapManager.getWindowIcon(window);
            if (icon == null) icon = xServer.pixmapManager.getWindowIcon(parent);

            ivIcon.setImageResource(R.drawable.taskmgr_process);
            if (icon != null) ivIcon.setImageBitmap(icon);

            if (!window.isIconic()) {
                Window surfaceWindow = surfaceWindows.get(window);
                boolean useSurface = surfaceWindow != null && !surfaceWindow.getContent().isAwaitingFirstPresent();
                Drawable content = (useSurface ? surfaceWindow : window).getContent();
                int[] scaledSize = ImageUtils.getScaledSize(content.width, content.height, 0, imageHeight);
                tvName.setMaxWidth((int)(scaledSize[0] - iconSize));
                ivWindow.setLayoutParams(new FrameLayout.LayoutParams(scaledSize[0], scaledSize[1]));

                renderer.takeWindowScreenshot(content, (bitmap) -> ivWindow.post(() -> ivWindow.setImageBitmap(bitmap)));
            }
            else {
                itemView.findViewById(R.id.IVHidden).setVisibility(View.VISIBLE);
                itemView.findViewById(R.id.IVDashedFrame).setVisibility(View.VISIBLE);
                tvName.setMaxWidth((int)(imageHeight - iconSize));
                ivWindow.setLayoutParams(new FrameLayout.LayoutParams(imageHeight, imageHeight));
            }

            ivWindow.setOnClickListener((v) -> {
                activity.getWinHandler().bringToFront(window.getClassName(), window.getHandle());
                dismiss();
            });

            llWindowList.addView(itemView);
        }
    }

    private void collectActiveWindows(Window window, ArrayList<Window> result) {
        if (!window.isRenderable()) return;

        XServer xServer = activity.getXServer();
        if (window.isSurface() && result.contains(window.getParent())) {
            // Vulkan/GL client surface of an already listed window: show it as that window's content
            surfaceWindows.put(window.getParent(), window);
        }
        else if ((window != xServer.windowManager.rootWindow && !window.isDesktopWindow() && !window.getName().isEmpty()) || window.isSurface()) {
            result.add(window);
        }

        for (Window child : window.getChildren()) {
            collectActiveWindows(child, result);
        }
    }

    private ArrayList<Window> collectActiveWindows() {
        XServer xServer = activity.getXServer();
        ArrayList<Window> result = new ArrayList<>();

        try (XLock lock = xServer.lock(XServer.Lockable.WINDOW_MANAGER, XServer.Lockable.DRAWABLE_MANAGER)) {
            collectActiveWindows(xServer.windowManager.rootWindow, result);
            logWindowTree(xServer.windowManager.rootWindow, 0);
        }

        return result;
    }

    /* Debug aid: logs every X window with its state and the color of its left edge, for
     * finding which window shows unexpected content (logcat tag WinLutusWindows) */
    private static void logWindowTree(Window window, int depth) {
        Drawable content = window.getContent();
        String info = "";
        if (content != null) {
            Texture texture = content.getTexture();
            info = " content "+content.width+"x"+content.height+" texture "+(texture != null ? texture.getClass().getSimpleName() : "null")+
                " awaiting "+content.isAwaitingFirstPresent()+" offscreen "+content.isOffscreenStorage()+
                " left "+samplePixel(content, Math.min(8, content.width - 1), content.height / 2)+
                " center "+samplePixel(content, content.width / 2, content.height / 2);
        }
        Log.i("WinLutusWindows", "                ".substring(0, Math.min(16, depth * 2))+String.format("0x%x", window.id)+
            " '"+window.getName()+"' class '"+window.getClassName()+"' "+window.getX()+","+window.getY()+" "+window.getWidth()+"x"+window.getHeight()+
            " mapped "+window.attributes.isMapped()+" viewable "+window.attributes.isViewable()+" surface "+window.isSurface()+info);
        for (Window child : window.getChildren()) logWindowTree(child, depth + 1);
    }

    private static String samplePixel(Drawable content, int x, int y) {
        ByteBuffer data = content.getData();
        if (data == null || x < 0 || y < 0) return "-";
        Texture texture = content.getTexture();
        int stride = texture instanceof GPUImage ? ((GPUImage)texture).getStride() : content.width;
        int index = (y * stride + x) * 4;
        if (index + 4 > data.capacity()) return "-";
        return String.format("%08x", data.getInt(index));
    }
}
