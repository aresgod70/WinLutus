package com.winlator.krkr2;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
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
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.Fragment;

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
 * Fullscreen KiriKiri2 patch browser & downloader for a specific game.
 * Auto-loads the first patch source URL directly in an embedded WebView and intercepts
 * patch downloads (.tjs, .xp3, .zip, .pbd, or data: URLs) to install them into the game folder.
 */
public final class KrkrPatchFragment extends Fragment {
    private static final String ARG_GAME_NAME = "game_name";
    private static final String ARG_GAME_DIR = "game_dir";

    private String gameName;
    private File gameDir;

    private ExecutorService executor;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private PreloaderDialog preloader;

    private TextView installedText;
    private Button removePatchButton;
    private Spinner sourceSpinner;
    private Button removeSourceButton;
    private Button backButton;
    private ProgressBar progressBar;
    private WebView webView;

    private List<KrkrPatchManager.PatchSource> sources = new ArrayList<>();
    private KrkrPatchManager.PatchSource currentSource;
    private CharSequence previousTitle;

    public static KrkrPatchFragment newInstance(@NonNull KrkrGame game) {
        KrkrPatchFragment fragment = new KrkrPatchFragment();
        Bundle args = new Bundle();
        args.putString(ARG_GAME_NAME, game.name);
        args.putString(ARG_GAME_DIR, game.gameDir.getAbsolutePath());
        fragment.setArguments(args);
        return fragment;
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Bundle args = getArguments();
        if (args != null) {
            gameName = args.getString(ARG_GAME_NAME, "");
            String dirPath = args.getString(ARG_GAME_DIR, "");
            if (!dirPath.isEmpty()) gameDir = new File(dirPath);
        }
        executor = Executors.newSingleThreadExecutor();
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        final Context context = requireContext();
        preloader = new PreloaderDialog(requireActivity());

        int dp4 = (int) UnitUtils.dpToPx(4);
        int dp8 = (int) UnitUtils.dpToPx(8);
        int dp12 = (int) UnitUtils.dpToPx(12);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.setBackgroundColor(resolveThemeColor(context, R.attr.colorPrimarySurface, 0xFF0D1014));
        root.setClickable(true);

        // Compact header bar
        LinearLayout headerBar = new LinearLayout(context);
        headerBar.setOrientation(LinearLayout.VERTICAL);
        headerBar.setPadding(dp12, dp8, dp12, dp8);
        headerBar.setBackgroundColor(resolveThemeColor(context, R.attr.colorSecondarySurface, 0xFF13161B));

        // Row 1: Game name + installed summary + Remove button
        LinearLayout infoRow = new LinearLayout(context);
        infoRow.setOrientation(LinearLayout.HORIZONTAL);
        infoRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(context);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView gameHeader = new TextView(context);
        gameHeader.setText(gameName);
        gameHeader.setTextSize(14f);
        gameHeader.setTypeface(Typeface.DEFAULT_BOLD);
        gameHeader.setMaxLines(1);
        gameHeader.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(gameHeader);

        installedText = new TextView(context);
        installedText.setTextSize(12f);
        installedText.setAlpha(0.8f);
        installedText.setMaxLines(1);
        installedText.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(installedText);
        infoRow.addView(titleCol);

        removePatchButton = makeCompactButton(context, context.getString(R.string.krkr_patch_remove));
        removePatchButton.setVisibility(View.GONE);
        removePatchButton.setOnClickListener(v -> showRemoveInstalledPatchDialog());
        infoRow.addView(removePatchButton);
        headerBar.addView(infoRow);

        // Row 2: [Source Spinner] [+] [-] [<] [↻]
        LinearLayout controlsRow = new LinearLayout(context);
        controlsRow.setOrientation(LinearLayout.HORIZONTAL);
        controlsRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams controlsLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        controlsLp.topMargin = dp4;
        controlsRow.setLayoutParams(controlsLp);

        sourceSpinner = new Spinner(context);
        sourceSpinner.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        controlsRow.addView(sourceSpinner);

        Button addSourceButton = makeCompactButton(context, "+");
        addSourceButton.setContentDescription(context.getString(R.string.krkr_patch_add_source));
        addSourceButton.setOnClickListener(v -> showAddSourceDialog());
        controlsRow.addView(addSourceButton);

        removeSourceButton = makeCompactButton(context, "-");
        removeSourceButton.setContentDescription(context.getString(R.string.remove));
        removeSourceButton.setOnClickListener(v -> confirmRemoveCurrentSource());
        controlsRow.addView(removeSourceButton);

        backButton = makeCompactButton(context, "<");
        backButton.setContentDescription(context.getString(R.string.back));
        backButton.setEnabled(false);
        backButton.setAlpha(0.45f);
        backButton.setOnClickListener(v -> {
            if (webView != null && webView.canGoBack()) webView.goBack();
        });
        controlsRow.addView(backButton);

        Button reloadButton = makeCompactButton(context, "\u21BB");
        reloadButton.setOnClickListener(v -> {
            if (webView != null) {
                if (webView.getUrl() != null && !webView.getUrl().isEmpty()) {
                    webView.reload();
                }
                else if (currentSource != null) {
                    webView.loadUrl(currentSource.url);
                }
            }
        });
        controlsRow.addView(reloadButton);

        headerBar.addView(controlsRow);
        root.addView(headerBar);

        // Thin loading progress bar
        progressBar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, (int) UnitUtils.dpToPx(3)));
        progressBar.setVisibility(View.GONE);
        root.addView(progressBar);

        // Divider
        View divider = new View(context);
        divider.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, (int) UnitUtils.dpToPx(1)));
        divider.setBackgroundColor(resolveThemeColor(context, androidx.appcompat.R.attr.colorControlNormal, 0xFF353C47));
        root.addView(divider);

        // Fullscreen WebView
        webView = new WebView(context);
        webView.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        webView.setVerticalScrollBarEnabled(true);
        webView.setHorizontalScrollBarEnabled(true);
        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (progressBar == null) return;
                if (newProgress >= 100) {
                    progressBar.setVisibility(View.GONE);
                }
                else {
                    progressBar.setVisibility(View.VISIBLE);
                    progressBar.setProgress(newProgress);
                }
            }
        });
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

            @Override
            public void onPageFinished(WebView view, String url) {
                updateNavButtons();
            }
        });
        webView.setDownloadListener((downloadUrl, userAgent, contentDisposition, mimetype, contentLength) -> {
            String guess = URLUtil.guessFileName(downloadUrl, contentDisposition, mimetype);
            if (!handleWebDownloadIfApplicable(downloadUrl, guess)) {
                downloadDirectFromWeb(downloadUrl, guess);
            }
        });

        root.addView(webView);
        return root;
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        Activity act = getActivity();
        if (act instanceof AppCompatActivity) {
            ActionBar actionBar = ((AppCompatActivity) act).getSupportActionBar();
            if (actionBar != null) {
                previousTitle = actionBar.getTitle();
                actionBar.setTitle(R.string.krkr_download_patch);
                actionBar.setHomeAsUpIndicator(R.drawable.icon_action_bar_back);
            }
        }
        refreshInstalledSummary();
        reloadSources(null);
    }

    @Override
    public void onDestroyView() {
        Activity act = getActivity();
        if (act instanceof AppCompatActivity) {
            ActionBar actionBar = ((AppCompatActivity) act).getSupportActionBar();
            if (actionBar != null) {
                if (previousTitle != null) actionBar.setTitle(previousTitle);
                actionBar.setHomeAsUpIndicator(R.drawable.icon_action_bar_menu);
            }
        }
        if (preloader != null) preloader.close();
        if (webView != null) {
            webView.stopLoading();
            webView.destroy();
            webView = null;
        }
        super.onDestroyView();
    }

    @Override
    public void onDestroy() {
        if (executor != null) executor.shutdownNow();
        super.onDestroy();
    }

    /**
     * Handles hardware Back button: goes back in WebView history first.
     * Returns true if handled internally, false if the caller should pop this fragment.
     */
    public boolean onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return true;
        }
        return false;
    }

    private void updateNavButtons() {
        if (backButton == null || webView == null) return;
        boolean canBack = webView.canGoBack();
        backButton.setEnabled(canBack);
        backButton.setAlpha(canBack ? 1f : 0.45f);
    }

    private void reloadSources(@Nullable String selectUrl) {
        Context context = getContext();
        if (context == null) return;

        sources = KrkrPatchManager.getSources(context);
        ArrayAdapter<KrkrPatchManager.PatchSource> spinAdapter =
            new ArrayAdapter<>(context, android.R.layout.simple_spinner_item, sources);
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

        // Auto-load the selected (first by default) URL entry immediately
        if (webView != null && currentSource != null) {
            webView.loadUrl(currentSource.url);
        }

        sourceSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            private boolean firstCallback = true;

            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= sources.size()) return;
                if (firstCallback) {
                    firstCallback = false;
                    return;
                }
                currentSource = sources.get(position);
                removeSourceButton.setVisibility(currentSource.builtIn ? View.GONE : View.VISIBLE);
                if (webView != null) {
                    webView.loadUrl(currentSource.url);
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });
    }

    private void refreshInstalledSummary() {
        Context context = getContext();
        if (context == null || gameDir == null || installedText == null) return;

        List<File> installed = KrkrPatchManager.listInstalledPatchFiles(gameDir);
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
            installedText.setText(context.getString(R.string.krkr_patch_installed_list, sb.toString()));
            removePatchButton.setVisibility(View.VISIBLE);
        }
    }

    private void showAddSourceDialog() {
        Activity act = getActivity();
        if (act == null) return;

        ContentDialog addDialog = new ContentDialog(act);
        addDialog.setTitle(R.string.krkr_patch_add_source);

        int dp8 = (int) UnitUtils.dpToPx(8);
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutParams(new FrameLayout.LayoutParams(
            AppUtils.getPreferredDialogWidth(act), ViewGroup.LayoutParams.WRAP_CONTENT));

        EditText nameInput = createStyledEditText(act);
        nameInput.setHint(R.string.krkr_patch_source_name_hint);
        nameInput.setSingleLine(true);
        box.addView(nameInput);

        EditText urlInput = createStyledEditText(act);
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
            KrkrPatchManager.PatchSource added = KrkrPatchManager.addCustomSource(act, name, url);
            if (added == null) {
                AppUtils.showToast(act, R.string.krkr_patch_invalid_url);
                return;
            }
            reloadSources(added.url);
        });
        addDialog.show();
    }

    private void confirmRemoveCurrentSource() {
        Activity act = getActivity();
        if (act == null || currentSource == null || currentSource.builtIn) return;
        final KrkrPatchManager.PatchSource target = currentSource;
        ContentDialog.confirm(act, act.getString(R.string.krkr_patch_remove_source_confirm, target.name), () -> {
            KrkrPatchManager.removeCustomSource(act, target.url);
            reloadSources(null);
        });
    }

    private void showRemoveInstalledPatchDialog() {
        Activity act = getActivity();
        if (act == null || gameDir == null) return;
        final List<File> installed = KrkrPatchManager.listInstalledPatchFiles(gameDir);
        if (installed.isEmpty()) return;

        String[] labels = new String[installed.size()];
        for (int i = 0; i < installed.size(); i++) labels[i] = installed.get(i).getName();

        ContentDialog removeDialog = new ContentDialog(act);
        removeDialog.setTitle(R.string.krkr_patch_remove);
        final ListView listView = removeDialog.findViewById(R.id.ListView);
        listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(act);
        listView.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        listView.setAdapter(new ArrayAdapter<>(act, R.layout.simple_list_item_multiple_choice, labels));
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
            AppUtils.showToast(act, act.getString(R.string.krkr_patch_removed, deleted));
        });
        removeDialog.show();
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
        if (gameDir == null) return;
        preloader.show(R.string.krkr_patch_downloading);
        executor.execute(() -> {
            try {
                int count = KrkrPatchManager.downloadSingleUrl(url, suggestedName, gameDir, 1, 1,
                    (fileName, idx, total, read, totalBytes) -> mainHandler.post(() -> {
                        if (!isAdded()) return;
                        String msg = fileName;
                        if (totalBytes > 0) {
                            int pct = (int) Math.min(100L, read * 100L / totalBytes);
                            msg += " " + pct + "%";
                        }
                        preloader.setMessage(msg);
                    }));
                mainHandler.post(() -> {
                    preloader.close();
                    if (!isAdded()) return;
                    refreshInstalledSummary();
                    Activity act = getActivity();
                    if (act != null) {
                        AppUtils.showToast(act, act.getString(R.string.krkr_patch_download_done, count));
                    }
                });
            }
            catch (Exception e) {
                final String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                mainHandler.post(() -> {
                    preloader.close();
                    Activity act = getActivity();
                    if (act != null) {
                        AppUtils.showToast(act, act.getString(R.string.krkr_patch_download_failed, err));
                    }
                });
            }
        });
    }

    private void saveDataUrlToGameDir(final String dataUrl, @Nullable final String suggestedName) {
        if (gameDir == null) return;
        preloader.show(R.string.krkr_patch_downloading);
        executor.execute(() -> {
            try {
                int comma = dataUrl.indexOf(',');
                if (comma < 0) throw new IOException("Invalid data URL");
                String header = dataUrl.substring(0, comma).toLowerCase(Locale.ENGLISH);
                byte[] bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT);
                int count;
                if (header.contains("zip") || (suggestedName != null && suggestedName.toLowerCase(Locale.ENGLISH).endsWith(".zip"))) {
                    File tmp = new File(gameDir, ".krkr_patch_data.tmp");
                    try {
                        try (FileOutputStream out = new FileOutputStream(tmp, false)) {
                            out.write(bytes);
                        }
                        count = KrkrPatchManager.extractZipToGameDir(tmp, gameDir);
                    }
                    finally {
                        tmp.delete();
                    }
                }
                else {
                    String name = (suggestedName != null && !suggestedName.isEmpty())
                        ? KrkrPatchManager.extractFileName(suggestedName) : "patch.tjs";
                    if (name.isEmpty()) name = "patch.tjs";
                    try (FileOutputStream out = new FileOutputStream(new File(gameDir, name), false)) {
                        out.write(bytes);
                    }
                    count = 1;
                }
                mainHandler.post(() -> {
                    preloader.close();
                    if (!isAdded()) return;
                    refreshInstalledSummary();
                    Activity act = getActivity();
                    if (act != null) {
                        AppUtils.showToast(act, act.getString(R.string.krkr_patch_download_done, count));
                    }
                });
            }
            catch (Exception e) {
                final String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                mainHandler.post(() -> {
                    preloader.close();
                    Activity act = getActivity();
                    if (act != null) {
                        AppUtils.showToast(act, act.getString(R.string.krkr_patch_download_failed, err));
                    }
                });
            }
        });
    }

    private static int resolveThemeColor(Context context, int attrResId, int fallback) {
        TypedValue tv = new TypedValue();
        if (context.getTheme().resolveAttribute(attrResId, tv, true)) {
            if (tv.resourceId != 0) {
                try {
                    return context.getColor(tv.resourceId);
                }
                catch (Exception ignored) {}
            }
            return tv.data;
        }
        return fallback;
    }

    private static EditText createStyledEditText(Context context) {
        EditText et = new EditText(context);
        et.setTextColor(resolveThemeColor(context, R.attr.colorPrimaryText, 0xFFE6E9EF));
        et.setHintTextColor(resolveThemeColor(context, R.attr.colorSecondaryText, 0xFF9AA3B2));
        et.setBackgroundResource(R.drawable.edit_text);
        et.setTextSize(15f);
        et.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        int padH = (int) UnitUtils.dpToPx(12);
        int padV = (int) UnitUtils.dpToPx(8);
        et.setPadding(padH, padV, padH, padV);
        et.setMinHeight((int) UnitUtils.dpToPx(42));
        return et;
    }

    private static Button makeCompactButton(Context context, String label) {
        Button btn = new Button(context);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setBackgroundResource(R.drawable.button_neutral);
        btn.setTextColor(0xFFFFFFFF);
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setMinHeight((int) UnitUtils.dpToPx(34));
        btn.setMinimumHeight((int) UnitUtils.dpToPx(34));
        int padH = (int) UnitUtils.dpToPx(10);
        int padV = (int) UnitUtils.dpToPx(4);
        btn.setPadding(padH, padV, padH, padV);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = (int) UnitUtils.dpToPx(4);
        btn.setLayoutParams(lp);
        return btn;
    }
}
