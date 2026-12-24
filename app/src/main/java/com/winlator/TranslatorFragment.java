package com.winlator;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.Fragment;
import androidx.preference.PreferenceManager;

import com.winlator.contentdialog.ContentDialog;
import com.winlator.core.AppUtils;
import com.winlutus.translator.MeikiOcrEngine;
import com.winlutus.translator.MnnLlmModels;
import com.winlutus.translator.TranslatorConfig;

import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class TranslatorFragment extends Fragment {
    private static final String[] TRANSLATOR_LANG_CODES = {"ja", "zh", "ko", "en", "es", "pt", "ru", "fr", "de"};
    private static final String[] TRANSLATOR_LANG_NAMES = {"Japanese", "Chinese", "Korean", "English", "Spanish", "Portuguese", "Russian", "French", "German"};
    private static final String[] TRANSLATOR_OCR_VALUES = {TranslatorConfig.OCR_MEIKI, TranslatorConfig.OCR_MLKIT};
    private static final String[] TRANSLATOR_OCR_NAMES = {"Meiki OCR (Japanese)", "ML Kit (Multi-language)"};
    private static final String[] TRANSLATOR_BACKEND_VALUES = {
            TranslatorConfig.BACKEND_MLKIT,
            TranslatorConfig.BACKEND_CAT14,
            TranslatorConfig.BACKEND_LFM2,
            TranslatorConfig.BACKEND_HYMT2,
            TranslatorConfig.BACKEND_QWEN35,
            TranslatorConfig.BACKEND_GEMMA4,
            TranslatorConfig.BACKEND_GOOGLE,
            TranslatorConfig.BACKEND_DEEPL,
            TranslatorConfig.BACKEND_OPENAI
    };
    private static final String[] TRANSLATOR_BACKEND_NAMES = {
            "Offline (ML Kit — Fast)",
            "Offline LLM: CAT-Translate 1.4B JA/EN (~1.5 GB)",
            "Offline LLM: LFM2 350M JA/EN — Fast (~220 MB)",
            "Offline LLM: HY-MT2 1.8B (~966 MB)",
            "Offline LLM: Qwen 3.5 2B (~1.3 GB)",
            "Offline LLM: Gemma 4 E2B (~2.8 GB)",
            "Google Translate (Online)",
            "DeepL API",
            "OpenAI-compatible API"
    };

    private SharedPreferences preferences;
    private TranslatorConfig translatorConfig;
    private View rootView;

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setHasOptionsMenu(false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        ((AppCompatActivity)getActivity()).getSupportActionBar().setTitle(R.string.screen_translator);
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.translator_fragment, container, false);
        rootView = view;
        final Context context = getContext();
        preferences = PreferenceManager.getDefaultSharedPreferences(context);
        translatorConfig = TranslatorConfig.load();

        loadScreenTranslatorSettings(view, translatorConfig);

        view.findViewById(R.id.BTSaveTranslator).setOnClickListener((v) -> {
            saveScreenTranslatorSettings(view, translatorConfig);
            AppUtils.showToast(context, "Translator settings saved");
        });

        return view;
    }

    @Override
    public void onPause() {
        super.onPause();
        if (rootView != null && translatorConfig != null) {
            saveScreenTranslatorSettings(rootView, translatorConfig);
        }
    }

    private static int indexOfString(String[] arr, String val, int def) {
        if (val != null) {
            for (int i = 0; i < arr.length; i++) {
                if (arr[i].equals(val)) return i;
            }
        }
        return def;
    }

    private void loadScreenTranslatorSettings(View view, TranslatorConfig cfg) {
        final Context context = getContext();
        final CheckBox cbEnable = view.findViewById(R.id.CBEnableScreenTranslator);
        final View optionsContainer = view.findViewById(R.id.LLScreenTranslatorOptions);
        final Spinner sSource = view.findViewById(R.id.STranslatorSourceLang);
        final Spinner sTarget = view.findViewById(R.id.STranslatorTargetLang);
        final Spinner sOcr = view.findViewById(R.id.STranslatorOcrEngine);
        final Button btMeiki = view.findViewById(R.id.BTMeikiModels);
        final Spinner sBackend = view.findViewById(R.id.STranslatorBackend);
        final Button btLlmModel = view.findViewById(R.id.BTLlmModel);
        final View apiFields = view.findViewById(R.id.LLTranslatorApiFields);
        final View apiUrlBox = view.findViewById(R.id.LLTranslatorApiUrl);
        final View apiModelBox = view.findViewById(R.id.LLTranslatorApiModel);
        final EditText etApiUrl = view.findViewById(R.id.ETTranslatorApiUrl);
        final EditText etApiKey = view.findViewById(R.id.ETTranslatorApiKey);
        final EditText etApiModel = view.findViewById(R.id.ETTranslatorApiModel);
        final View customPromptBox = view.findViewById(R.id.LLTranslatorCustomPrompt);
        final EditText etCustomPrompt = view.findViewById(R.id.ETTranslatorCustomPrompt);
        final EditText etReplacements = view.findViewById(R.id.ETTranslatorReplacements);

        cbEnable.setChecked(cfg.enabled);
        optionsContainer.setVisibility(cfg.enabled ? View.VISIBLE : View.GONE);
        cbEnable.setOnCheckedChangeListener((btn, checked) -> {
            optionsContainer.setVisibility(checked ? View.VISIBLE : View.GONE);
            saveScreenTranslatorSettings(view, cfg);
        });

        sSource.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, TRANSLATOR_LANG_NAMES));
        sSource.setSelection(indexOfString(TRANSLATOR_LANG_CODES, cfg.sourceLang, 0));

        sTarget.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, TRANSLATOR_LANG_NAMES));
        sTarget.setSelection(indexOfString(TRANSLATOR_LANG_CODES, cfg.targetLang, 3));

        sOcr.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, TRANSLATOR_OCR_NAMES));
        sOcr.setSelection(indexOfString(TRANSLATOR_OCR_VALUES, cfg.ocrEngine, 0));

        Runnable updateMeikiButton = () -> {
            boolean showMeiki = sOcr.getSelectedItemPosition() == 0;
            btMeiki.setVisibility(showMeiki ? View.VISIBLE : View.GONE);
            if (showMeiki) {
                btMeiki.setText(MeikiOcrEngine.isInstalled()
                        ? R.string.translator_meiki_delete
                        : R.string.translator_meiki_download);
            }
        };
        updateMeikiButton.run();
        sOcr.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View v, int position, long id) {
                updateMeikiButton.run();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        btMeiki.setOnClickListener((v) -> {
            if (MeikiOcrEngine.isInstalled()) {
                ContentDialog.confirm(context, R.string.translator_meiki_delete_confirm, () -> {
                    MeikiOcrEngine.deleteModels();
                    updateMeikiButton.run();
                    AppUtils.showToast(context, R.string.translator_meiki_deleted);
                });
            }
            else {
                downloadMeikiModels(updateMeikiButton);
            }
        });

        sBackend.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, TRANSLATOR_BACKEND_NAMES));
        sBackend.setSelection(indexOfString(TRANSLATOR_BACKEND_VALUES, cfg.backend, 0));

        etApiUrl.setText(cfg.apiUrl);
        etApiKey.setText(cfg.apiKey);
        etApiModel.setText(cfg.apiModel);
        etCustomPrompt.setText(cfg.customPrompt);
        etReplacements.setText(TranslatorConfig.loadReplacementsText());

        Runnable updateApiVisibility = () -> {
            String backend = TRANSLATOR_BACKEND_VALUES[sBackend.getSelectedItemPosition()];
            boolean isDeepl = TranslatorConfig.BACKEND_DEEPL.equals(backend);
            boolean isOpenAi = TranslatorConfig.BACKEND_OPENAI.equals(backend);
            apiFields.setVisibility((isDeepl || isOpenAi) ? View.VISIBLE : View.GONE);
            apiUrlBox.setVisibility(isOpenAi ? View.VISIBLE : View.GONE);
            apiModelBox.setVisibility(isOpenAi ? View.VISIBLE : View.GONE);

            MnnLlmModels.ModelSpec spec = MnnLlmModels.forBackend(backend);
            customPromptBox.setVisibility((spec != null || isOpenAi) ? View.VISIBLE : View.GONE);
            if (spec != null) {
                btLlmModel.setVisibility(View.VISIBLE);
                btLlmModel.setText(MnnLlmModels.isInstalled(spec)
                        ? "Delete " + spec.displayName + " (Installed)"
                        : spec.manualOnly
                            ? "How to install " + spec.displayName
                            : "Download " + spec.displayName + " (" + spec.sizeLabel + ")");
            }
            else {
                btLlmModel.setVisibility(View.GONE);
            }
        };
        updateApiVisibility.run();
        sBackend.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View v, int position, long id) {
                updateApiVisibility.run();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        btLlmModel.setOnClickListener((v) -> {
            String backend = TRANSLATOR_BACKEND_VALUES[sBackend.getSelectedItemPosition()];
            MnnLlmModels.ModelSpec spec = MnnLlmModels.forBackend(backend);
            if (spec == null) return;
            if (MnnLlmModels.isInstalled(spec)) {
                ContentDialog.confirm(context, "Delete " + spec.displayName + "?", () -> {
                    MnnLlmModels.deleteModel(spec);
                    updateApiVisibility.run();
                    AppUtils.showToast(context, spec.displayName + " deleted");
                });
            }
            else if (spec.manualOnly) {
                ContentDialog.alert(context, spec.displayName + " has no download.\n\nCopy its folder \""
                        + spec.dirName + "\" into:\n" + TranslatorConfig.getLlmBaseDir().getAbsolutePath(), null);
            }
            else {
                downloadLlmModel(spec, updateApiVisibility);
            }
        });
    }

    private void saveScreenTranslatorSettings(View view, TranslatorConfig cfg) {
        CheckBox cbEnable = view.findViewById(R.id.CBEnableScreenTranslator);
        Spinner sSource = view.findViewById(R.id.STranslatorSourceLang);
        Spinner sTarget = view.findViewById(R.id.STranslatorTargetLang);
        Spinner sOcr = view.findViewById(R.id.STranslatorOcrEngine);
        Spinner sBackend = view.findViewById(R.id.STranslatorBackend);
        EditText etApiUrl = view.findViewById(R.id.ETTranslatorApiUrl);
        EditText etApiKey = view.findViewById(R.id.ETTranslatorApiKey);
        EditText etApiModel = view.findViewById(R.id.ETTranslatorApiModel);
        EditText etCustomPrompt = view.findViewById(R.id.ETTranslatorCustomPrompt);
        EditText etReplacements = view.findViewById(R.id.ETTranslatorReplacements);

        cfg.enabled = cbEnable.isChecked();
        cfg.sourceLang = TRANSLATOR_LANG_CODES[sSource.getSelectedItemPosition()];
        cfg.targetLang = TRANSLATOR_LANG_CODES[sTarget.getSelectedItemPosition()];
        cfg.ocrEngine = TRANSLATOR_OCR_VALUES[sOcr.getSelectedItemPosition()];
        cfg.backend = TRANSLATOR_BACKEND_VALUES[sBackend.getSelectedItemPosition()];
        cfg.apiUrl = etApiUrl.getText().toString().trim();
        cfg.apiKey = etApiKey.getText().toString().trim();
        cfg.apiModel = etApiModel.getText().toString().trim();
        cfg.customPrompt = etCustomPrompt.getText().toString().trim();
        cfg.save();
        TranslatorConfig.saveReplacementsText(etReplacements.getText().toString());
    }

    private void downloadMeikiModels(Runnable onDone) {
        final Activity activity = getActivity();
        if (activity == null) return;
        final boolean isDark = preferences.getInt("app_theme", SettingsFragment.APP_THEME_DARK) == SettingsFragment.APP_THEME_DARK;
        final int themeRes = isDark
                ? R.style.AppAlertDialogDark
                : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;

        float density = activity.getResources().getDisplayMetrics().density;
        int pad = (int)(20 * density);

        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(pad, (int)(12 * density), pad, pad);

        final TextView msgView = new TextView(activity);
        msgView.setTextColor(isDark ? 0xFFFAFAFA : 0xFF212121);
        msgView.setTextSize(15f);
        msgView.setText(R.string.translator_meiki_downloading);
        container.addView(msgView);

        final ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(true);
        progressBar.setMax(100);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pbLp.topMargin = (int)(12 * density);
        container.addView(progressBar, pbLp);

        final AlertDialog dlg = new AlertDialog.Builder(activity, themeRes)
                .setTitle(R.string.screen_translator)
                .setView(container)
                .setCancelable(false)
                .create();
        dlg.show();

        final long[] lastUiUpdate = {0L};
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                MeikiOcrEngine.downloadModels((fileName, fileNum, totalFiles, read, total) -> {
                    long now = System.currentTimeMillis();
                    if (now - lastUiUpdate[0] < 100L && read < total) return;
                    lastUiUpdate[0] = now;
                    final int pct = total > 0 ? (int)((read * 100L) / total) : -1;
                    final String line = pct >= 0
                            ? String.format("Downloading %s (%d/%d) — %.1f / %.1f MB (%d%%)",
                                    fileName, fileNum, totalFiles, read / 1048576.0, total / 1048576.0, pct)
                            : String.format("Downloading %s (%d/%d) — %.1f MB",
                                    fileName, fileNum, totalFiles, read / 1048576.0);
                    activity.runOnUiThread(() -> {
                        msgView.setText(line);
                        if (pct >= 0) {
                            progressBar.setIndeterminate(false);
                            progressBar.setProgress(pct);
                        }
                    });
                });
                activity.runOnUiThread(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    onDone.run();
                    AppUtils.showToast(activity, R.string.translator_meiki_downloaded);
                });
            }
            catch (Exception e) {
                final String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                activity.runOnUiThread(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    onDone.run();
                    AppUtils.showToast(activity, "Download failed: " + err);
                });
            }
        });
    }

    private void downloadLlmModel(MnnLlmModels.ModelSpec spec, Runnable onDone) {
        final Activity activity = getActivity();
        if (activity == null) return;
        final boolean isDark = preferences.getInt("app_theme", SettingsFragment.APP_THEME_DARK) == SettingsFragment.APP_THEME_DARK;
        final int themeRes = isDark
                ? R.style.AppAlertDialogDark
                : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;

        float density = activity.getResources().getDisplayMetrics().density;
        int pad = (int)(20 * density);

        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(pad, (int)(12 * density), pad, pad);

        final TextView msgView = new TextView(activity);
        msgView.setTextColor(isDark ? 0xFFFAFAFA : 0xFF212121);
        msgView.setTextSize(15f);
        msgView.setText("Starting download of " + spec.displayName + "…");
        container.addView(msgView);

        final ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(true);
        progressBar.setMax(100);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pbLp.topMargin = (int)(12 * density);
        container.addView(progressBar, pbLp);

        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AlertDialog dlg = new AlertDialog.Builder(activity, themeRes)
                .setTitle(spec.displayName)
                .setView(container)
                .setCancelable(false)
                .setNegativeButton(R.string.cancel, (d, w) -> cancelled.set(true))
                .create();
        dlg.show();

        final long[] lastUiUpdate = {0L};
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                MnnLlmModels.downloadModel(spec, cancelled, (phase, itemNum, totalItems, read, total) -> {
                    long now = System.currentTimeMillis();
                    if (now - lastUiUpdate[0] < 120L && total > 0 && read < total) return;
                    lastUiUpdate[0] = now;
                    final int pct = total > 0 ? Math.min(100, (int)((read * 100L) / total)) : -1;
                    final String suffix = totalItems > 1 ? String.format(" (%d/%d)", itemNum, totalItems) : "";
                    final String line = pct >= 0
                            ? String.format("%s%s — %.1f / %.1f MB (%d%%)",
                                    phase, suffix, read / 1048576.0, total / 1048576.0, pct)
                            : phase + suffix;
                    activity.runOnUiThread(() -> {
                        msgView.setText(line);
                        if (pct >= 0) {
                            progressBar.setIndeterminate(false);
                            progressBar.setProgress(pct);
                        } else {
                            progressBar.setIndeterminate(true);
                        }
                    });
                });
                activity.runOnUiThread(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    onDone.run();
                    AppUtils.showToast(activity, spec.displayName + " installed");
                });
            }
            catch (Exception e) {
                final boolean wasCancelled = cancelled.get();
                final String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                activity.runOnUiThread(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    onDone.run();
                    AppUtils.showToast(activity, wasCancelled ? "Download paused (tap again to resume)" : ("Download failed: " + err));
                });
            }
        });
    }
}
