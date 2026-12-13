package com.winlator;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ReplacementSpan;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.preference.PreferenceManager;
import androidx.recyclerview.widget.DividerItemDecoration;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.floatingactionbutton.FloatingActionButton;
import com.winlator.container.ContainerManager;
import com.winlator.core.AppUtils;
import com.winlator.core.FileUtils;
import com.winlator.core.PreloaderDialog;
import com.winlator.core.UnitUtils;

import java.io.File;
import java.util.Stack;
import java.util.concurrent.Executors;

public abstract class BaseFileManagerFragment<T> extends Fragment {
    protected enum ViewStyle {LIST, GRID};
    protected PreloaderDialog preloaderDialog;
    protected RecyclerView recyclerView;
    protected TextView emptyTextView;
    protected FloatingActionButton pasteButton;
    protected ViewStyle viewStyle = ViewStyle.GRID;
    protected boolean viewStyleNeedsUpdate = true;
    protected DividerItemDecoration itemDecoration;
    protected SharedPreferences preferences;
    protected Clipboard clipboard;
    protected ContainerManager manager;
    protected final Stack<T> folderStack = new Stack<>();

    static class Clipboard {
        File targetDir;
        final File[] files;
        final boolean cutMode;

        Clipboard(File[] files, boolean cutMode) {
            this.files = files;
            this.cutMode = cutMode;
        }
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setHasOptionsMenu(true);

        Activity activity = getActivity();
        preloaderDialog = new PreloaderDialog(activity);
        preferences = PreferenceManager.getDefaultSharedPreferences(activity);
        manager = new ContainerManager(activity);
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        View rootView = inflater.inflate(R.layout.base_file_manager_fragment, container, false);
        recyclerView = rootView.findViewById(R.id.RecyclerView);
        recyclerView.setHasFixedSize(true);
        emptyTextView = rootView.findViewById(R.id.TVEmptyText);

        pasteButton = rootView.findViewById(R.id.BTPaste);
        pasteButton.setOnClickListener((v) -> pasteFiles());

        if (itemDecoration == null) {
            Context context = getContext();
            itemDecoration = new DividerItemDecoration(context, DividerItemDecoration.VERTICAL);
            itemDecoration.setDrawable(ContextCompat.getDrawable(context, R.drawable.list_item_divider));
        }
        return rootView;
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        ((AppCompatActivity)getActivity()).getSupportActionBar().setTitle(getHomeTitle());
        refreshContent();
    }

    @Override
    public void onDestroyView() {
        if (preloaderDialog != null) preloaderDialog.close();
        super.onDestroyView();
    }

    @Override
    public void onDestroy() {
        if (preloaderDialog != null) preloaderDialog.close();
        super.onDestroy();
    }

    public void setViewStyle(ViewStyle viewStyle) {
        this.viewStyle = viewStyle;
        viewStyleNeedsUpdate = true;
        if (recyclerView != null) recyclerView.getRecycledViewPool().clear();
        refreshContent();
    }

    public boolean onBackPressed() {
        clearClipboard();
        return onOptionsMenuClicked();
    }

    public boolean onOptionsMenuClicked() {
        if (!folderStack.isEmpty()) {
            folderStack.pop();
            refreshContent();

            if (folderStack.isEmpty()) {
                ActionBar actionBar = ((AppCompatActivity)getActivity()).getSupportActionBar();
                actionBar.setHomeAsUpIndicator(R.drawable.icon_action_bar_menu);
                actionBar.setTitle(getHomeTitle());
            }
            return true;
        }
        else return false;
    }

    public void onOrientationChanged() {
        viewStyleNeedsUpdate = true;
        refreshContent();
    }

    public void refreshViewStyleMenuItem(MenuItem menuItem) {
        if (viewStyle == ViewStyle.LIST) {
            menuItem.setIcon(R.drawable.files_view_grid);
        }
        else if (viewStyle == ViewStyle.GRID) {
            menuItem.setIcon(R.drawable.files_view_list);
        }
    }

    public void refreshContent() {
        if (viewStyleNeedsUpdate) {
            Context context = getContext();
            recyclerView.removeItemDecoration(itemDecoration);
            if (viewStyle == ViewStyle.LIST) {
                recyclerView.setLayoutManager(new LinearLayoutManager(context));
                recyclerView.addItemDecoration(itemDecoration);
            }
            else if (viewStyle == ViewStyle.GRID) {
                int spanCount = Math.max(2, (int)(AppUtils.getScreenWidth() / UnitUtils.dpToPx(200)));
                recyclerView.setLayoutManager(new GridLayoutManager(context, spanCount));
            }
            viewStyleNeedsUpdate = false;
        }
    }

    protected void pasteFiles() {
        if (clipboard == null) return;
        FragmentActivity activity = getActivity();

        for (File file : clipboard.files) {
            File targetFile = new File(clipboard.targetDir, file.getName());
            if (targetFile.exists()) {
                AppUtils.showToast(activity, R.string.there_already_file_with_that_name);
                return;
            }
        }

        preloaderDialog.show(R.string.copying_files);
        Executors.newSingleThreadExecutor().execute(() -> {
            for (File originFile : clipboard.files) {
                if (originFile.exists()) {
                    File targetFile = new File(clipboard.targetDir, originFile.getName());
                    if (FileUtils.copy(originFile, targetFile) && clipboard.cutMode) FileUtils.delete(originFile);
                }
            }

            activity.runOnUiThread(() -> {
                clearClipboard();
                refreshContent();
                preloaderDialog.close();
            });
        });
    }

    protected void removeFile(final File file) {
        preloaderDialog.show(R.string.removing_files);
        Executors.newSingleThreadExecutor().execute(() -> {
            FileUtils.delete(file);

            getActivity().runOnUiThread(() -> {
                clearClipboard();
                refreshContent();
                preloaderDialog.close();
            });
        });
    }

    public void clearClipboard() {
        if (clipboard != null) {
            clipboard = null;
            pasteButton.setVisibility(View.GONE);
        }
    }

    public ContainerManager getManager() {
        return manager;
    }

    protected void setTitleWithBadge(String title, int count) {
        FragmentActivity activity = getActivity();
        if (!(activity instanceof AppCompatActivity)) return;
        ActionBar actionBar = ((AppCompatActivity) activity).getSupportActionBar();
        if (actionBar == null) return;

        SpannableStringBuilder sb = new SpannableStringBuilder(title);
        sb.append("  ");
        int start = sb.length();
        sb.append(String.valueOf(count));
        sb.setSpan(new CountBadgeSpan(), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        actionBar.setTitle(sb);
    }

    private static class CountBadgeSpan extends ReplacementSpan {
        private final float padH = UnitUtils.dpToPx(7);
        private final float minWidth = UnitUtils.dpToPx(22);
        private final float height = UnitUtils.dpToPx(22);
        private final float textSize = UnitUtils.dpToPx(12);
        private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        CountBadgeSpan() {
            badgePaint.setColor(0xFF0288D1);
            textPaint.setColor(Color.WHITE);
            textPaint.setTextSize(textSize);
            textPaint.setTypeface(Typeface.DEFAULT_BOLD);
            textPaint.setTextAlign(Paint.Align.CENTER);
        }

        private float measureBadgeWidth(CharSequence text, int start, int end) {
            return Math.max(minWidth, textPaint.measureText(text, start, end) + padH * 2f);
        }

        @Override
        public int getSize(@NonNull Paint paint, CharSequence text, int start, int end, @Nullable Paint.FontMetricsInt fm) {
            return Math.round(measureBadgeWidth(text, start, end));
        }

        @Override
        public void draw(@NonNull Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom, @NonNull Paint paint) {
            float width = measureBadgeWidth(text, start, end);
            Paint.FontMetrics titleFm = paint.getFontMetrics();
            float centerY = y + (titleFm.ascent + titleFm.descent) * 0.5f;
            float rectTop = centerY - height * 0.5f;
            RectF rect = new RectF(x, rectTop, x + width, rectTop + height);
            float radius = height * 0.5f;
            canvas.drawRoundRect(rect, radius, radius, badgePaint);

            Paint.FontMetrics badgeFm = textPaint.getFontMetrics();
            float textY = centerY - (badgeFm.ascent + badgeFm.descent) * 0.5f;
            canvas.drawText(text, start, end, rect.centerX(), textY, textPaint);
        }
    }

    protected abstract String getHomeTitle();
}
