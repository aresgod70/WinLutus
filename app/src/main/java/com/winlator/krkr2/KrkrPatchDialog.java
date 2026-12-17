package com.winlator.krkr2;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.URLUtil;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.winlator.R;
import com.winlator.contentdialog.ContentDialog;
import com.winlator.core.AppUtils;
import com.winlator.core.PreloaderDialog;
import com.winlator.core.UnitUtils;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Interactive KiriKiri2 patch browser & downloader for a specific game.
 * Supports the built-in Kirikiroid2 patch library (zeas2) plus user-added custom pages
 * (both alldata.js/JSON catalogs and arbitrary web pages via an in-app WebView downloader).
 */
public final class KrkrPatchDialog {
    private static final int MAX_VISIBLE_RESULTS = 200;

    private final Activity activity;
    private final KrkrGame game;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final PreloaderDialog preloader;

    private ContentDialog dialog;
    private Spinner sourceSpinner;
    private Button removeSourceButton;
    private Button openWebButton;
    private EditText searchInput;
    private TextView installedText;
    private TextView statusText;
    private ListView patchListView;
    private Button removePatchButton;

    private List<KrkrPatchManager.PatchSource> sources = new ArrayList<>();
    private KrkrPatchManager.PatchSource currentSource;
    private List<KrkrPatchManager.PatchEntry> allEntries = new ArrayList<>();
    private List<KrkrPatchManager.PatchEntry> filteredEntries = new ArrayList<>();
    private PatchListAdapter adapter;
    private int fetchGeneration = 0;

    private KrkrPatchDialog(Activity activity, KrkrGame game) {
        this.activity = activity;
        this.game = game;
        this.preloader = new PreloaderDialog(activity);
    }

    public static void show(Activity activity, KrkrGame game) {
        if (activity == null || game == null) return;
        new KrkrPatchDialog(activity, game).open();
    }

    private void open() {
        dialog = new ContentDialog(activity);
        dialog.setTitle(R.string.krkr_download_patch);

        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        int dialogWidth = (int) (dm.widthPixels * 0.94f);
        int dialogHeight = (int) (dm.heightPixels * 0.88f);
        int dp4 = (int) UnitUtils.dpToPx(4);
        int dp8 = (int) UnitUtils.dpToPx(8);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView gameHeader = new TextView(activity);
        gameHeader.setText(game.name);
        gameHeader.setTextSize(14f);
        gameHeader.setTypeface(Typeface.DEFAULT_BOLD);
        gameHeader.setMaxLines(1);
        gameHeader.setEllipsize(TextUtils.TruncateAt.END);
        root.addView(gameHeader);

        installedText = new TextView(activity);
        installedText.setTextSize(12f);
        installedText.setAlpha(0.8f);
        installedText.setPadding(0, dp4 / 2, 0, dp8);
        root.addView(installedText);

        // Source selector row: [Spinner] [+] [-] [Web]
        LinearLayout sourceRow = new LinearLayout(activity);
        sourceRow.setOrientation(LinearLayout.HORIZONTAL);
        sourceRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp8;
        sourceRow.setLayoutParams(rowLp);

        sourceSpinner = new Spinner(activity);
        LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        sourceSpinner.setLayoutParams(spinLp);
        sourceRow.addView(sourceSpinner);

        Button addSourceButton = makeCompactButton("+");
        addSourceButton.setContentDescription(activity.getString(R.string.krkr_patch_add_source));
        addSourceButton.setOnClickListener(v -> showAddSourceDialog());
        sourceRow.addView(addSourceButton);

        removeSourceButton = makeCompactButton("-");
        removeSourceButton.setContentDescription(activity.getString(R.string.remove));
        removeSourceButton.setOnClickListener(v -> confirmRemoveCurrentSource());
        sourceRow.addView(removeSourceButton);

        openWebButton = makeCompactButton(activity.getString(R.string.krkr_patch_web));
        openWebButton.setOnClickListener(v -> {
            if (currentSource != null) openWebPatchBrowser(currentSource.url);
        });
        sourceRow.addView(openWebButton);
        root.addView(sourceRow);

        // Search box row
        searchInput = createStyledEditText();
        searchInput.setHint(R.string.krkr_patch_search_hint);
        searchInput.setSingleLine(true);
        searchInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        searchInput.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                applyFilter(s != null ? s.toString() : "");
            }

            @Override
            public void afterTextChanged(Editable s) {}
        });
        root.addView(searchInput);

        statusText = new TextView(activity);
        statusText.setTextSize(12f);
        statusText.setAlpha(0.8f);
        statusText.setPadding(0, dp4, 0, dp4);
        root.addView(statusText);

        patchListView = new ListView(activity);
        patchListView.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        adapter = new PatchListAdapter(activity, filteredEntries);
        patchListView.setAdapter(adapter);
        patchListView.setOnItemClickListener((parent, view, position, id) -> {
            if (position >= 0 && position < filteredEntries.size()) {
                showPatchFilesDialog(filteredEntries.get(position));
            }
        });
        root.addView(patchListView);

        FrameLayout frame = dialog.findViewById(R.id.FrameLayout);
        frame.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        frame.setVisibility(View.VISIBLE);
        frame.addView(root);

        dialog.findViewById(R.id.BTCancel).setVisibility(View.GONE);
        Button btClose = dialog.findViewById(R.id.BTConfirm);
        btClose.setText(R.string.close);

        removePatchButton = dialog.findViewById(R.id.BTReset);
        removePatchButton.setText(R.string.krkr_patch_remove);
        removePatchButton.setOnClickListener(v -> showRemoveInstalledPatchDialog());

        dialog.setOnDismissListener(d -> executor.shutdownNow());

        refreshInstalledSummary();
        reloadSources(null);
        dialog.show();
        applyDialogWindowSize(dialog, dialogWidth, dialogHeight);
    }

    private int resolveThemeColor(int attrResId, int fallback) {
        TypedValue tv = new TypedValue();
        if (activity.getTheme().resolveAttribute(attrResId, tv, true)) {
            if (tv.resourceId != 0) {
                try {
                    return activity.getColor(tv.resourceId);
                }
                catch (Exception ignored) {}
            }
            return tv.data;
        }
        return fallback;
    }

    private EditText createStyledEditText() {
        EditText et = new EditText(activity);
        et.setTextColor(resolveThemeColor(R.attr.colorPrimaryText, 0xFFE6E9EF));
        et.setHintTextColor(resolveThemeColor(R.attr.colorSecondaryText, 0xFF9AA3B2));
        et.setBackgroundResource(R.drawable.edit_text);
        et.setTextSize(15f);
        et.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        int padH = (int) UnitUtils.dpToPx(12);
        int padV = (int) UnitUtils.dpToPx(8);
        et.setPadding(padH, padV, padH, padV);
        et.setMinHeight((int) UnitUtils.dpToPx(42));
        return et;
    }

    private static void applyDialogWindowSize(ContentDialog dlg, int width, int height) {
        View contentView = dlg.getContentView();
        if (contentView != null) {
            ViewGroup.LayoutParams lp = contentView.getLayoutParams();
            if (lp != null) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
                contentView.setLayoutParams(lp);
            }
        }
        Window window = dlg.getWindow();
        if (window != null) {
            window.setLayout(width, height);
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
    }

    private Button makeCompactButton(String label) {
        Button btn = new Button(activity);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setBackgroundResource(R.drawable.button_neutral);
        btn.setTextColor(0xFFFFFFFF);
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setMinHeight((int) UnitUtils.dpToPx(36));
        btn.setMinimumHeight((int) UnitUtils.dpToPx(36));
        int padH = (int) UnitUtils.dpToPx(12);
        int padV = (int) UnitUtils.dpToPx(4);
        btn.setPadding(padH, padV, padH, padV);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = (int) UnitUtils.dpToPx(4);
        btn.setLayoutParams(lp);
        return btn;
    }

    private void reloadSources(@Nullable String selectUrl) {
        sources = KrkrPatchManager.getSources(activity);
        ArrayAdapter<KrkrPatchManager.PatchSource> spinAdapter =
            new ArrayAdapter<>(activity, android.R.layout.simple_spinner_item, sources);
        spinAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sourceSpinner.setOnItemSelectedListener(null);
        sourceSpinner.setAdapter(spinAdapter);

        int selectedIndex = 0;
        if (selectUrl != null) {
            for (int i = 0; i < sources.size(); i++) {
                if (sources.get(i).url.equalsIgnoreCase(selectUrl)) {
                    selectedIndex = i;
                    break;
                }
            }
        }
        sourceSpinner.setSelection(selectedIndex);
        currentSource = sources.get(selectedIndex);
        removeSourceButton.setVisibility(currentSource.builtIn ? View.GONE : View.VISIBLE);

        sourceSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= sources.size()) return;
                currentSource = sources.get(position);
                removeSourceButton.setVisibility(currentSource.builtIn ? View.GONE : View.VISIBLE);
                loadCurrentSource();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        loadCurrentSource();
    }

    private void loadCurrentSource() {
        final KrkrPatchManager.PatchSource source = currentSource;
        if (source == null) return;
        final int gen = ++fetchGeneration;
        allEntries = new ArrayList<>();
        filteredEntries.clear();
        adapter.notifyDataSetChanged();
        statusText.setText(R.string.krkr_patch_loading);

        executor.execute(() -> {
            try {
                KrkrPatchManager.CatalogResult result = KrkrPatchManager.fetchCatalog(source);
                mainHandler.post(() -> {
                    if (gen != fetchGeneration || dialog == null || !dialog.isShowing()) return;
                    if (result.isCatalog) {
                        allEntries = result.entries;
                        applyFilter(searchInput.getText() != null ? searchInput.getText().toString() : "");
                    }
                    else {
                        statusText.setText(activity.getString(R.string.krkr_patch_web_hint, result.webUrl));
                        openWebPatchBrowser(result.webUrl);
                    }
                });
            }
            catch (Exception e) {
                final String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                mainHandler.post(() -> {
                    if (gen != fetchGeneration || dialog == null || !dialog.isShowing()) return;
                    statusText.setText(activity.getString(R.string.krkr_patch_load_failed, err));
                });
            }
        });
    }

    private void applyFilter(String query) {
        String needle = query != null ? query.trim().toLowerCase(Locale.ROOT) : "";
        filteredEntries.clear();
        int totalMatches = 0;
        for (KrkrPatchManager.PatchEntry entry : allEntries) {
            if (needle.isEmpty() ||
                entry.title.toLowerCase(Locale.ROOT).contains(needle) ||
                entry.brand.toLowerCase(Locale.ROOT).contains(needle) ||
                entry.id.toLowerCase(Locale.ROOT).contains(needle)) {
                totalMatches++;
                if (filteredEntries.size() < MAX_VISIBLE_RESULTS) {
                    filteredEntries.add(entry);
                }
            }
        }
        adapter.notifyDataSetChanged();
        if (allEntries.isEmpty()) {
            statusText.setText(R.string.krkr_patch_none_found);
        }
        else if (totalMatches > filteredEntries.size()) {
            statusText.setText(activity.getString(R.string.krkr_patch_count_capped,
                filteredEntries.size(), totalMatches, allEntries.size()));
        }
        else {
            statusText.setText(activity.getString(R.string.krkr_patch_count, totalMatches, allEntries.size()));
        }
    }

    private void refreshInstalledSummary() {
        List<File> installed = KrkrPatchManager.listInstalledPatchFiles(game.gameDir);
        if (installed.isEmpty()) {
            installedText.setText(R.string.krkr_patch_none_installed);
            removePatchButton.setVisibility(View.GONE);
        }
        else {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < installed.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(installed.get(i).getName());
            }
            installedText.setText(activity.getString(R.string.krkr_patch_installed_list, sb.toString()));
            removePatchButton.setVisibility(View.VISIBLE);
        }
    }

    private void showAddSourceDialog() {
        ContentDialog addDialog = new ContentDialog(activity);
        addDialog.setTitle(R.string.krkr_patch_add_source);

        int dp8 = (int) UnitUtils.dpToPx(8);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutParams(new FrameLayout.LayoutParams(
            AppUtils.getPreferredDialogWidth(activity), ViewGroup.LayoutParams.WRAP_CONTENT));

        EditText nameInput = createStyledEditText();
        nameInput.setHint(R.string.krkr_patch_source_name_hint);
        nameInput.setSingleLine(true);
        box.addView(nameInput);

        EditText urlInput = createStyledEditText();
        urlInput.setHint(R.string.krkr_patch_source_url_hint);
        urlInput.setSingleLine(true);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        LinearLayout.LayoutParams urlLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        urlLp.topMargin = dp8;
        urlInput.setLayoutParams(urlLp);
        box.addView(urlInput);

        FrameLayout frame = addDialog.findViewById(R.id.FrameLayout);
        frame.setVisibility(View.VISIBLE);
        frame.addView(box);

        Button btAdd = addDialog.findViewById(R.id.BTConfirm);
        btAdd.setText(R.string.add);
        addDialog.setOnConfirmCallback(() -> {
            String url = urlInput.getText() != null ? urlInput.getText().toString().trim() : "";
            String name = nameInput.getText() != null ? nameInput.getText().toString().trim() : "";
            KrkrPatchManager.PatchSource added = KrkrPatchManager.addCustomSource(activity, name, url);
            if (added == null) {
                AppUtils.showToast(activity, R.string.krkr_patch_invalid_url);
                return;
            }
            reloadSources(added.url);
        });
        addDialog.show();
    }

    private void confirmRemoveCurrentSource() {
        if (currentSource == null || currentSource.builtIn) return;
        final KrkrPatchManager.PatchSource target = currentSource;
        ContentDialog.confirm(activity, activity.getString(R.string.krkr_patch_remove_source_confirm, target.name), () -> {
            KrkrPatchManager.removeCustomSource(activity, target.url);
            reloadSources(null);
        });
    }

    private void showPatchFilesDialog(final KrkrPatchManager.PatchEntry entry) {
        if (entry.files.isEmpty()) return;

        String[] labels = new String[entry.files.size()];
        for (int i = 0; i < entry.files.size(); i++) {
            labels[i] = KrkrPatchManager.extractFileName(entry.files.get(i));
        }

        ContentDialog filesDialog = new ContentDialog(activity);
        filesDialog.setTitle(entry.title);
        if (!entry.brand.isEmpty()) filesDialog.setMessage(entry.brand);

        final ListView listView = filesDialog.findViewById(R.id.ListView);
        listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(activity);
        listView.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        listView.setAdapter(new ArrayAdapter<>(activity, R.layout.simple_list_item_multiple_choice, labels));
        for (int i = 0; i < entry.files.size(); i++) {
            listView.setItemChecked(i, KrkrPatchManager.isDefaultCheckedFile(entry.files.get(i)));
        }
        listView.setVisibility(View.VISIBLE);

        Button btDownload = filesDialog.findViewById(R.id.BTConfirm);
        btDownload.setText(R.string.download);
        filesDialog.setOnConfirmCallback(() -> {
            List<String> selected = new ArrayList<>();
            for (int i = 0; i < entry.files.size(); i++) {
                if (listView.isItemChecked(i)) selected.add(entry.files.get(i));
            }
            if (!selected.isEmpty()) {
                startPatchDownload(entry.baseUrl, selected);
            }
        });
        filesDialog.show();
    }

    private void startPatchDownload(final String baseUrl, final List<String> fileRefs) {
        preloader.show(R.string.krkr_patch_downloading);
        executor.execute(() -> {
            try {
                int count = KrkrPatchManager.downloadPatchFiles(baseUrl, fileRefs, game.gameDir,
                    (fileName, idx, total, read, totalBytes) -> mainHandler.post(() -> {
                        String msg = fileName + " (" + idx + "/" + total + ")";
                        if (totalBytes > 0) {
                            int pct = (int) Math.min(100L, read * 100L / totalBytes);
                            msg += " " + pct + "%";
                        }
                        preloader.setMessage(msg);
                    }));
                mainHandler.post(() -> {
                    preloader.close();
                    refreshInstalledSummary();
                    AppUtils.showToast(activity, activity.getString(R.string.krkr_patch_download_done, count));
                });
            }
            catch (Exception e) {
                final String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                mainHandler.post(() -> {
                    preloader.close();
                    AppUtils.showToast(activity, activity.getString(R.string.krkr_patch_download_failed, err));
                });
            }
        });
    }

    private void showRemoveInstalledPatchDialog() {
        final List<File> installed = KrkrPatchManager.listInstalledPatchFiles(game.gameDir);
        if (installed.isEmpty()) return;

        String[] labels = new String[installed.size()];
        for (int i = 0; i < installed.size(); i++) labels[i] = installed.get(i).getName();

        ContentDialog removeDialog = new ContentDialog(activity);
        removeDialog.setTitle(R.string.krkr_patch_remove);
        final ListView listView = removeDialog.findViewById(R.id.ListView);
        listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(activity);
        listView.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        listView.setAdapter(new ArrayAdapter<>(activity, R.layout.simple_list_item_multiple_choice, labels));
        for (int i = 0; i < labels.length; i++) listView.setItemChecked(i, true);
        listView.setVisibility(View.VISIBLE);

        Button btRemove = removeDialog.findViewById(R.id.BTConfirm);
        btRemove.setText(R.string.remove);
        removeDialog.setOnConfirmCallback(() -> {
            int deleted = 0;
            for (int i = 0; i < installed.size(); i++) {
                if (listView.isItemChecked(i) && installed.get(i).delete()) deleted++;
            }
            refreshInstalledSummary();
            AppUtils.showToast(activity, activity.getString(R.string.krkr_patch_removed, deleted));
        });
        removeDialog.show();
    }

    /**
     * In-app WebView patch browser for custom HTML pages that don't expose alldata.js.
     * Intercepts downloads (.tjs, .xp3, .zip, or data: zip URLs) and installs them directly
     * into game.gameDir.
     */
    @SuppressLint({"SetJavaScriptEnabled", "ClickableViewAccessibility"})
    private void openWebPatchBrowser(String url) {
        ContentDialog webDialog = new ContentDialog(activity);
        webDialog.setTitle(currentSource != null ? currentSource.name : activity.getString(R.string.krkr_download_patch));

        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        int dialogWidth = (int) (dm.widthPixels * 0.96f);
        int dialogHeight = (int) (dm.heightPixels * 0.92f);

        final WebView webView = new WebView(activity);
        webView.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        webView.setVerticalScrollBarEnabled(true);
        webView.setHorizontalScrollBarEnabled(true);
        webView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);
        webView.setNestedScrollingEnabled(true);
        webView.setOnTouchListener((v, event) -> {
            if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
            return false;
        });

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);

        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String target = request != null && request.getUrl() != null ? request.getUrl().toString() : null;
                return handleWebDownloadIfApplicable(target, null);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String target) {
                return handleWebDownloadIfApplicable(target, null);
            }
        });
        webView.setDownloadListener((downloadUrl, userAgent, contentDisposition, mimetype, contentLength) -> {
            String guess = URLUtil.guessFileName(downloadUrl, contentDisposition, mimetype);
            if (!handleWebDownloadIfApplicable(downloadUrl, guess)) {
                downloadDirectFromWeb(downloadUrl, guess);
            }
        });

        FrameLayout frame = webDialog.findViewById(R.id.FrameLayout);
        frame.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        frame.setVisibility(View.VISIBLE);
        frame.addView(webView);

        webDialog.findViewById(R.id.BTCancel).setVisibility(View.GONE);
        Button btClose = webDialog.findViewById(R.id.BTConfirm);
        btClose.setText(R.string.close);

        Button btBack = webDialog.findViewById(R.id.BTReset);
        btBack.setText(R.string.back);
        btBack.setVisibility(View.VISIBLE);
        btBack.setOnClickListener(v -> {
            if (webView.canGoBack()) webView.goBack();
        });

        webDialog.setOnDismissListener(d -> {
            webView.stopLoading();
            webView.destroy();
        });

        webView.loadUrl(url);
        webDialog.show();
        applyDialogWindowSize(webDialog, dialogWidth, dialogHeight);
    }

    private boolean handleWebDownloadIfApplicable(String url, @Nullable String suggestedName) {
        if (url == null || url.isEmpty()) return false;

        if (url.startsWith("data:") && url.contains(";base64,")) {
            saveDataUrlToGameDir(url, suggestedName);
            return true;
        }

        String lower = url.toLowerCase(Locale.ENGLISH);
        int q = lower.indexOf('?');
        String cleanPath = q >= 0 ? lower.substring(0, q) : lower;
        if (cleanPath.endsWith(".tjs") || cleanPath.endsWith(".xp3") ||
            cleanPath.endsWith(".zip") || cleanPath.endsWith(".pbd")) {
            downloadDirectFromWeb(url, suggestedName);
            return true;
        }
        return false;
    }

    private void downloadDirectFromWeb(final String url, @Nullable final String suggestedName) {
        preloader.show(R.string.krkr_patch_downloading);
        executor.execute(() -> {
            try {
                int count = KrkrPatchManager.downloadSingleUrl(url, suggestedName, game.gameDir, 1, 1,
                    (fileName, idx, total, read, totalBytes) -> mainHandler.post(() -> {
                        String msg = fileName;
                        if (totalBytes > 0) {
                            int pct = (int) Math.min(100L, read * 100L / totalBytes);
                            msg += " " + pct + "%";
                        }
                        preloader.setMessage(msg);
                    }));
                mainHandler.post(() -> {
                    preloader.close();
                    refreshInstalledSummary();
                    AppUtils.showToast(activity, activity.getString(R.string.krkr_patch_download_done, count));
                });
            }
            catch (Exception e) {
                final String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                mainHandler.post(() -> {
                    preloader.close();
                    AppUtils.showToast(activity, activity.getString(R.string.krkr_patch_download_failed, err));
                });
            }
        });
    }

    private void saveDataUrlToGameDir(final String dataUrl, @Nullable final String suggestedName) {
        preloader.show(R.string.krkr_patch_downloading);
        executor.execute(() -> {
            try {
                int comma = dataUrl.indexOf(',');
                if (comma < 0) throw new IOException("Invalid data URL");
                String header = dataUrl.substring(0, comma).toLowerCase(Locale.ENGLISH);
                byte[] bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT);
                int count;
                if (header.contains("zip") || (suggestedName != null && suggestedName.toLowerCase(Locale.ENGLISH).endsWith(".zip"))) {
                    File tmp = new File(game.gameDir, ".krkr_patch_data.tmp");
                    try {
                        try (FileOutputStream out = new FileOutputStream(tmp, false)) {
                            out.write(bytes);
                        }
                        count = KrkrPatchManager.extractZipToGameDir(tmp, game.gameDir);
                    }
                    finally {
                        tmp.delete();
                    }
                }
                else {
                    String name = (suggestedName != null && !suggestedName.isEmpty())
                        ? KrkrPatchManager.extractFileName(suggestedName) : "patch.tjs";
                    if (name.isEmpty()) name = "patch.tjs";
                    try (FileOutputStream out = new FileOutputStream(new File(game.gameDir, name), false)) {
                        out.write(bytes);
                    }
                    count = 1;
                }
                mainHandler.post(() -> {
                    preloader.close();
                    refreshInstalledSummary();
                    AppUtils.showToast(activity, activity.getString(R.string.krkr_patch_download_done, count));
                });
            }
            catch (Exception e) {
                final String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                mainHandler.post(() -> {
                    preloader.close();
                    AppUtils.showToast(activity, activity.getString(R.string.krkr_patch_download_failed, err));
                });
            }
        });
    }

    private static final class PatchListAdapter extends ArrayAdapter<KrkrPatchManager.PatchEntry> {
        private final int padH;
        private final int padV;

        PatchListAdapter(Context context, List<KrkrPatchManager.PatchEntry> items) {
            super(context, 0, items);
            padH = (int) UnitUtils.dpToPx(6);
            padV = (int) UnitUtils.dpToPx(8);
        }

        @NonNull
        @Override
        public View getView(int position, @Nullable View convertView, @NonNull ViewGroup parent) {
            LinearLayout row;
            TextView titleView;
            TextView subView;
            if (convertView instanceof LinearLayout && convertView.getTag() instanceof TextView[]) {
                row = (LinearLayout) convertView;
                TextView[] views = (TextView[]) convertView.getTag();
                titleView = views[0];
                subView = views[1];
            }
            else {
                row = new LinearLayout(getContext());
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(padH, padV, padH, padV);

                titleView = new TextView(getContext());
                titleView.setTextSize(14f);
                titleView.setTypeface(Typeface.DEFAULT_BOLD);
                titleView.setMaxLines(2);
                titleView.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(titleView);

                subView = new TextView(getContext());
                subView.setTextSize(12f);
                subView.setAlpha(0.75f);
                subView.setMaxLines(1);
                subView.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(subView);

                row.setTag(new TextView[]{titleView, subView});
            }

            KrkrPatchManager.PatchEntry item = getItem(position);
            if (item != null) {
                titleView.setText(item.title);
                String files = item.getFileSummary();
                String sub = !item.brand.isEmpty() ? item.brand + "  •  " + files : files;
                subView.setText(sub);
            }
            return row;
        }
    }
}
