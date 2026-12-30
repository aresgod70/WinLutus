package com.winlator.widget;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import androidx.preference.PreferenceManager;

import com.winlator.R;

import java.util.ArrayList;
import java.util.List;

/**
 * Modern icon-rail + right content panel drawer for Wine (XServerDisplayActivity).
 * Left rail icons above Exit: Screen, Controls, Profile, Audio, HUD, Tools.
 */
public final class XServerSidePanel extends FrameLayout {
    public interface Host {
        void onToggleFullscreen();
        boolean isStretchToScreen();
        void onStretchToScreenChanged(boolean stretch);
        void onOpenResolution();
        void onOpenScreenEffects();
        void onEnterPip();
        void onToggleMagnifier();

        // Controls tab
        float getTouchControlsOpacity();
        void onTouchControlsOpacityChanged(float opacity);
        boolean isShowTouchscreenControls();
        void onShowTouchscreenControlsChanged(boolean show);
        void onEditVirtualControls();
        void onEditGamepad();
        boolean isRelativeMouseMovement();
        void onRelativeMouseMovementChanged(boolean relative);
        void onShowKeyboard();
        void onToggleJapaneseKeyboard();
        void onShowTouchpadHelp();

        // Profile tab
        List<String> getProfileNames();
        int getSelectedProfileIndex(); // 0 = Disabled, 1..N = profiles
        void onSelectProfile(int index);
        void onAddProfile();
        void onDuplicateProfile();
        void onRenameProfile();
        void onDeleteProfile();
        void onImportProfile();
        void onExportProfile();

        // Audio tab
        boolean isAudioMuted();
        void onAudioMutedChanged(boolean muted);
        float getAudioVolume();
        void onAudioVolumeChanged(float volume, boolean persist);

        // HUD tab
        void onHudConfigChanged();
        void onResetHud();

        // Tools / Translator
        boolean isTranslatorActive();
        void onToggleTranslator();
        void onOpenTaskManager();
        void onOpenActiveWindows();
        boolean isLogsEnabled();
        void onOpenLogs();

        void onExit();
    }

    private static final int TAB_SCREEN = 0;
    private static final int TAB_CONTROLS = 1;
    private static final int TAB_PROFILE = 2;
    private static final int TAB_AUDIO = 3;
    private static final int TAB_HUD = 4;
    private static final int TAB_TOOLS = 5;

    private final Host host;
    private final SharedPreferences prefs;
    private final boolean compact;
    private final ImageView[] railButtons = new ImageView[6];
    private final LinearLayout contentContainer;
    private int activeTab = TAB_SCREEN;
    private boolean suppressSpinnerCallback = false;

    public XServerSidePanel(Context context, Host host) {
        super(context);
        this.host = host;
        this.prefs = PreferenceManager.getDefaultSharedPreferences(context);
        float hDp = context.getResources().getDisplayMetrics().heightPixels
            / context.getResources().getDisplayMetrics().density;
        this.compact = hDp < 460f;

        setPadding(0, 0, 0, 0);
        setClickable(true);
        setFocusable(true);

        // Outer dark card anchored flush to left, top, and bottom (rounded on right edge only)
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.HORIZONTAL);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xF513161B);
        float r = dp(18);
        cardBg.setCornerRadii(new float[]{0f, 0f, r, r, r, r, 0f, 0f});
        cardBg.setStroke(dp(1), 0xFF2B313C);
        card.setBackground(cardBg);

        // Left icon rail
        LinearLayout rail = new LinearLayout(context);
        rail.setOrientation(LinearLayout.VERTICAL);
        rail.setGravity(Gravity.CENTER_HORIZONTAL);
        int railVPad = dp(compact ? 8 : 12);
        rail.setPadding(dp(6), railVPad, dp(6), railVPad);

        // Top flexible spacer + bottom flexible spacer center the tab icons while pinning Exit at the bottom
        View spacerTop = new View(context);
        rail.addView(spacerTop, new LinearLayout.LayoutParams(1, 0, 1f));

        railButtons[TAB_SCREEN] = makeRailButton(R.drawable.icon_fullscreen, 0xFFE6E9EF, () -> selectTab(TAB_SCREEN));
        railButtons[TAB_CONTROLS] = makeRailButton(R.drawable.icon_input_controls, 0xFFE6E9EF, () -> selectTab(TAB_CONTROLS));
        railButtons[TAB_PROFILE] = makeRailButton(R.drawable.icon_action_bar_list, 0xFFE6E9EF, () -> selectTab(TAB_PROFILE));
        railButtons[TAB_AUDIO] = makeRailButton(getAudioRailIconRes(), 0xFFE6E9EF, () -> selectTab(TAB_AUDIO));
        railButtons[TAB_HUD] = makeRailButton(R.drawable.icon_hud, 0xFFE6E9EF, () -> selectTab(TAB_HUD));
        railButtons[TAB_TOOLS] = makeRailButton(R.drawable.icon_settings, 0xFFE6E9EF, () -> selectTab(TAB_TOOLS));

        rail.addView(railButtons[TAB_SCREEN]);
        rail.addView(railButtons[TAB_CONTROLS]);
        rail.addView(railButtons[TAB_PROFILE]);
        rail.addView(railButtons[TAB_AUDIO]);
        rail.addView(railButtons[TAB_HUD]);
        rail.addView(railButtons[TAB_TOOLS]);

        View spacerBottom = new View(context);
        rail.addView(spacerBottom, new LinearLayout.LayoutParams(1, 0, 1f));

        View railDivider = new View(context);
        railDivider.setBackgroundColor(0xFF262C36);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(dp(28), dp(1));
        divLp.topMargin = dp(compact ? 4 : 6);
        divLp.bottomMargin = dp(compact ? 4 : 8);
        rail.addView(railDivider, divLp);

        ImageView btnExit = makeRailButton(R.drawable.icon_exit, 0xFFF28B82, host::onExit);
        rail.addView(btnExit);

        card.addView(rail, new LinearLayout.LayoutParams(dp(58), ViewGroup.LayoutParams.MATCH_PARENT));

        // Vertical separator between rail and content panel
        View vSep = new View(context);
        vSep.setBackgroundColor(0xFF242A33);
        card.addView(vSep, new LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT));

        // Right scrollable content panel
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);

        contentContainer = new LinearLayout(context);
        contentContainer.setOrientation(LinearLayout.VERTICAL);
        contentContainer.setGravity(Gravity.CENTER_VERTICAL);
        int cPad = dp(compact ? 12 : 16);
        contentContainer.setPadding(cPad, cPad, cPad, cPad);
        scroll.addView(contentContainer, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        card.addView(scroll, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        addView(card, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        selectTab(TAB_SCREEN);
    }

    public void refreshState() {
        updateAudioRailIcon();
        renderActiveTab();
    }

    private int getAudioRailIconRes() {
        boolean silent = host.isAudioMuted() || Math.round(host.getAudioVolume() * 100f) <= 0;
        return silent ? R.drawable.icon_volume_off : R.drawable.icon_volume_up;
    }

    private void updateAudioRailIcon() {
        if (railButtons[TAB_AUDIO] != null) {
            railButtons[TAB_AUDIO].setImageResource(getAudioRailIconRes());
        }
    }

    private void selectTab(int tab) {
        activeTab = tab;
        updateAudioRailIcon();
        for (int i = 0; i < railButtons.length; i++) {
            boolean sel = (i == activeTab);
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(14));
            bg.setColor(sel ? 0xFF2B313C : Color.TRANSPARENT);
            railButtons[i].setBackground(bg);
            railButtons[i].setImageTintList(ColorStateList.valueOf(sel ? Color.WHITE : 0xFF9AA3B2));
        }
        renderActiveTab();
    }

    private void renderActiveTab() {
        contentContainer.removeAllViews();
        if (activeTab == TAB_SCREEN) {
            buildScreenTab();
        }
        else if (activeTab == TAB_CONTROLS) {
            buildControlsTab();
        }
        else if (activeTab == TAB_PROFILE) {
            buildProfileTab();
        }
        else if (activeTab == TAB_AUDIO) {
            buildAudioTab();
        }
        else if (activeTab == TAB_HUD) {
            buildHudTab();
        }
        else {
            buildToolsTab();
        }
    }

    private void buildScreenTab() {
        Context ctx = getContext();
        contentContainer.addView(makeTitle("Screen"));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.toggle_fullscreen), host::onToggleFullscreen));
        contentContainer.addView(makeSwitchCard(ctx.getString(R.string.stretch_to_screen),
            host.isStretchToScreen(), host::onStretchToScreenChanged));
        String trLabel = host.isTranslatorActive()
            ? "Hide Translator"
            : ctx.getString(R.string.screen_translator);
        contentContainer.addView(makeActionButton(trLabel, host::onToggleTranslator));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.resolution), host::onOpenResolution));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.pip_mode), host::onEnterPip));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.magnifier), host::onToggleMagnifier));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.screen_effect), host::onOpenScreenEffects));
    }

    private void buildControlsTab() {
        Context ctx = getContext();
        contentContainer.addView(makeTitle("Controls"));
        contentContainer.addView(makeProfileSpinner());

        contentContainer.addView(makeSwitchCard(
            "Touchscreen Controls",
            host.isShowTouchscreenControls(),
            host::onShowTouchscreenControlsChanged));

        contentContainer.addView(makeActionButton("Edit Virtual Controls", host::onEditVirtualControls));
        contentContainer.addView(makeActionButton("Edit Gamepad", host::onEditGamepad));

        TextView opLabel = makeSubLabel("Touch Controls Opacity");
        contentContainer.addView(opLabel);

        SeekBar sbOpacity = makeStyledSeekBar(90, Math.max(0, Math.min(90, Math.round(host.getTouchControlsOpacity() * 100f) - 10)),
            p -> host.onTouchControlsOpacityChanged((p + 10) / 100f));
        contentContainer.addView(sbOpacity);

        contentContainer.addView(makeSwitchCard(
            "Relative Mouse Movement",
            host.isRelativeMouseMovement(),
            host::onRelativeMouseMovementChanged));

        contentContainer.addView(makeActionButton(ctx.getString(R.string.keyboard), host::onShowKeyboard));
        contentContainer.addView(makeActionButton("Japanese Keyboard (日本語)", host::onToggleJapaneseKeyboard));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.touchpad_help), host::onShowTouchpadHelp));
    }

    private void buildProfileTab() {
        Context ctx = getContext();
        contentContainer.addView(makeTitle("Profile"));
        contentContainer.addView(makeProfileSpinner());

        contentContainer.addView(makeActionButton(ctx.getString(R.string.new_profile), host::onAddProfile));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.duplicate), host::onDuplicateProfile));
        contentContainer.addView(makeActionButton("Rename", host::onRenameProfile));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.remove), host::onDeleteProfile));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.import_profile), host::onImportProfile));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.export_profile), host::onExportProfile));
    }

    private void buildAudioTab() {
        Context ctx = getContext();
        contentContainer.addView(makeTitle(ctx.getString(R.string.audio)));

        final int initialPct = Math.max(0, Math.min(100, Math.round(host.getAudioVolume() * 100f)));
        final TextView volLabel = makeSubLabel(formatVolumeLabel(initialPct, host.isAudioMuted()));

        final TextView[] presetButtons = new TextView[4];
        final int[] presets = {25, 50, 75, 100};

        contentContainer.addView(makeSwitchCard("Mute Audio", host.isAudioMuted(), checked -> {
            host.onAudioMutedChanged(checked);
            int curPct = Math.max(0, Math.min(100, Math.round(host.getAudioVolume() * 100f)));
            volLabel.setText(formatVolumeLabel(curPct, checked));
            styleVolumePresetButtons(presetButtons, presets, curPct, checked);
            updateAudioRailIcon();
        }));

        contentContainer.addView(makeSectionHeader("VOLUME"));
        contentContainer.addView(volLabel);

        final SeekBar sbVolume = new SeekBar(ctx);
        sbVolume.setMax(100);
        sbVolume.setProgress(initialPct);
        sbVolume.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
        sbVolume.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
        sbVolume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int p, boolean fromUser) {
                if (!fromUser) return;
                host.onAudioVolumeChanged(p / 100f, false);
                volLabel.setText(formatVolumeLabel(p, host.isAudioMuted()));
                styleVolumePresetButtons(presetButtons, presets, p, host.isAudioMuted());
                updateAudioRailIcon();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                int p = seekBar.getProgress();
                host.onAudioVolumeChanged(p / 100f, true);
                volLabel.setText(formatVolumeLabel(p, host.isAudioMuted()));
                styleVolumePresetButtons(presetButtons, presets, p, host.isAudioMuted());
                updateAudioRailIcon();
            }
        });
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.bottomMargin = dp(12);
        sbVolume.setLayoutParams(sbLp);
        contentContainer.addView(sbVolume);

        contentContainer.addView(makeSectionHeader("PRESETS"));
        LinearLayout presetRow = new LinearLayout(ctx);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < presets.length; i++) {
            final int pct = presets[i];
            TextView pill = new TextView(ctx);
            pill.setText(pct + "%");
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, compact ? 12 : 13);
            pill.setTypeface(Typeface.DEFAULT_BOLD);
            pill.setGravity(Gravity.CENTER);
            pill.setPadding(dp(4), dp(compact ? 8 : 10), dp(4), dp(compact ? 8 : 10));
            pill.setOnClickListener(v -> {
                if (host.isAudioMuted()) {
                    host.onAudioMutedChanged(false);
                }
                host.onAudioVolumeChanged(pct / 100f, true);
                updateAudioRailIcon();
                renderActiveTab();
            });
            LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) pLp.leftMargin = dp(6);
            pill.setLayoutParams(pLp);
            presetButtons[i] = pill;
            presetRow.addView(pill);
        }
        styleVolumePresetButtons(presetButtons, presets, initialPct, host.isAudioMuted());
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        prLp.bottomMargin = dp(compact ? 8 : 10);
        presetRow.setLayoutParams(prLp);
        contentContainer.addView(presetRow);
    }

    private String formatVolumeLabel(int pct, boolean muted) {
        String base = getContext().getString(R.string.volume) + ": " + pct + "%";
        return muted ? base + " (Muted)" : base;
    }

    private void styleVolumePresetButtons(TextView[] buttons, int[] presets, int currentPct, boolean muted) {
        for (int i = 0; i < buttons.length; i++) {
            TextView btn = buttons[i];
            if (btn == null) continue;
            boolean active = !muted && currentPct == presets[i];
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(active ? 0xFF2B313C : 0xFF181C23);
            bg.setCornerRadius(dp(10));
            bg.setStroke(dp(1), active ? 0xFFE6E9EF : 0xFF353C47);
            btn.setBackground(bg);
            btn.setTextColor(active ? Color.WHITE : 0xFFE6E9EF);
        }
    }

    private void buildHudTab() {
        Context ctx = getContext();
        contentContainer.addView(makeTitle("HUD"));

        contentContainer.addView(makeSectionHeader("GENERAL"));
        contentContainer.addView(makeSwitchCard(
            "Enable HUD",
            prefs.getBoolean(PerformanceHudView.PREF_ENABLED, false),
            checked -> {
                prefs.edit().putBoolean(PerformanceHudView.PREF_ENABLED, checked).apply();
                host.onHudConfigChanged();
            }));

        contentContainer.addView(makeSectionHeader("APPEARANCE"));
        contentContainer.addView(makeSubLabel("Style"));

        final Spinner styleSpinner = new Spinner(ctx);
        GradientDrawable spinBg = new GradientDrawable();
        spinBg.setColor(0xFF1A1E26);
        spinBg.setCornerRadius(dp(12));
        spinBg.setStroke(dp(1), 0xFF353C47);
        styleSpinner.setBackground(spinBg);
        styleSpinner.setPadding(dp(10), dp(4), dp(10), dp(4));
        String[] styles = {"Modern", "Compact", "Classic"};
        ArrayAdapter<String> styleAdapter = new ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, styles) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextColor(Color.WHITE);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                tv.setTypeface(Typeface.DEFAULT_BOLD);
                return tv;
            }
            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getDropDownView(position, convertView, parent);
                tv.setTextColor(Color.WHITE);
                tv.setBackgroundColor(0xFF1A1E26);
                tv.setPadding(dp(12), dp(10), dp(12), dp(10));
                return tv;
            }
        };
        styleSpinner.setAdapter(styleAdapter);
        int curStyle = Math.max(0, Math.min(2, prefs.getInt(PerformanceHudView.PREF_STYLE, PerformanceHudView.STYLE_MODERN)));
        suppressSpinnerCallback = true;
        styleSpinner.setSelection(curStyle, false);
        styleSpinner.post(() -> suppressSpinnerCallback = false);
        styleSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (suppressSpinnerCallback) return;
                prefs.edit().putInt(PerformanceHudView.PREF_STYLE, position).apply();
                host.onHudConfigChanged();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        stLp.bottomMargin = dp(10);
        contentContainer.addView(styleSpinner, stLp);

        // Metrics card (2-column checkboxes + Dual-cell correction toggle)
        LinearLayout metricsCard = new LinearLayout(ctx);
        metricsCard.setOrientation(LinearLayout.VERTICAL);
        metricsCard.setPadding(dp(10), dp(10), dp(10), dp(10));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xFF1A1E26);
        cardBg.setCornerRadius(dp(12));
        cardBg.setStroke(dp(1), 0xFF282E38);
        metricsCard.setBackground(cardBg);

        metricsCard.addView(makeCheckboxPair("FPS", PerformanceHudView.PREF_FPS, true,
            "Renderer", PerformanceHudView.PREF_RENDERER, true));
        metricsCard.addView(makeCheckboxPair("GPU Usage", PerformanceHudView.PREF_GPU_USAGE, true,
            "GPU Name", PerformanceHudView.PREF_GPU_NAME, true));
        metricsCard.addView(makeCheckboxPair("CPU Usage", PerformanceHudView.PREF_CPU_USAGE, true,
            "CPU Temp", PerformanceHudView.PREF_CPU_TEMP, true));
        metricsCard.addView(makeCheckboxPair("RAM", PerformanceHudView.PREF_RAM, true,
            "Power", PerformanceHudView.PREF_POWER, true));
        metricsCard.addView(makeCheckboxPair("Battery Temp", PerformanceHudView.PREF_BAT_TEMP, true,
            "Charge State", PerformanceHudView.PREF_CHARGE_STATE, false));

        View cardDiv = new View(ctx);
        cardDiv.setBackgroundColor(0xFF282E38);
        LinearLayout.LayoutParams cdLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        cdLp.topMargin = dp(6);
        cdLp.bottomMargin = dp(8);
        metricsCard.addView(cardDiv, cdLp);

        // Dual-cell correction switch row inside metrics card
        LinearLayout dualRow = new LinearLayout(ctx);
        dualRow.setOrientation(LinearLayout.HORIZONTAL);
        dualRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView dualTv = new TextView(ctx);
        dualTv.setText("Dual-cell correction");
        dualTv.setTextColor(0xFFE6E9EF);
        dualTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        dualRow.addView(dualTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch dualSw = new Switch(ctx);
        dualSw.setChecked(prefs.getBoolean(PerformanceHudView.PREF_DUAL_CELL, false));
        dualSw.setOnCheckedChangeListener((b, checked) -> {
            prefs.edit().putBoolean(PerformanceHudView.PREF_DUAL_CELL, checked).apply();
            host.onHudConfigChanged();
        });
        dualRow.addView(dualSw);
        dualRow.setOnClickListener(v -> dualSw.toggle());
        metricsCard.addView(dualRow);

        LinearLayout.LayoutParams mcLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mcLp.bottomMargin = dp(12);
        contentContainer.addView(metricsCard, mcLp);

        contentContainer.addView(makeSectionHeader("HUD METRICS"));

        int curSize = Math.max(50, Math.min(160, prefs.getInt(PerformanceHudView.PREF_SIZE, 100)));
        final TextView sizeLabel = makeSubLabel("Text Size: " + curSize + "%");
        contentContainer.addView(sizeLabel);
        contentContainer.addView(makeStyledSeekBar(110, curSize - 50, p -> {
            int val = p + 50;
            sizeLabel.setText("Text Size: " + val + "%");
            prefs.edit().putInt(PerformanceHudView.PREF_SIZE, val).apply();
            host.onHudConfigChanged();
        }));

        int curOp = Math.max(10, Math.min(100, prefs.getInt(PerformanceHudView.PREF_OPACITY, 85)));
        final TextView opLabel = makeSubLabel("HUD Opacity: " + curOp + "%");
        contentContainer.addView(opLabel);
        contentContainer.addView(makeStyledSeekBar(90, curOp - 10, p -> {
            int val = p + 10;
            opLabel.setText("HUD Opacity: " + val + "%");
            prefs.edit().putInt(PerformanceHudView.PREF_OPACITY, val).apply();
            host.onHudConfigChanged();
        }));

        contentContainer.addView(makeSectionHeader("ACTIONS"));
        contentContainer.addView(makeActionButton("Reset HUD", () -> {
            host.onResetHud();
            refreshState();
        }));
    }

    private LinearLayout makeCheckboxPair(String label1, String key1, boolean def1,
                                          String label2, String key2, boolean def2) {
        Context ctx = getContext();
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(2);
        row.setLayoutParams(lp);

        row.addView(makeHudCheckbox(label1, key1, def1),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(makeHudCheckbox(label2, key2, def2),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    private CheckBox makeHudCheckbox(String label, String prefKey, boolean defaultVal) {
        CheckBox cb = new CheckBox(getContext());
        cb.setText(label);
        cb.setTextColor(0xFFE6E9EF);
        cb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        cb.setButtonTintList(ColorStateList.valueOf(Color.WHITE));
        cb.setChecked(prefs.getBoolean(prefKey, defaultVal));
        cb.setOnCheckedChangeListener((btn, checked) -> {
            prefs.edit().putBoolean(prefKey, checked).apply();
            host.onHudConfigChanged();
        });
        return cb;
    }

    private void buildToolsTab() {
        Context ctx = getContext();
        contentContainer.addView(makeTitle("Tools"));

        contentContainer.addView(makeActionButton(ctx.getString(R.string.active_windows), host::onOpenActiveWindows));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.task_manager), host::onOpenTaskManager));
        if (host.isLogsEnabled()) {
            contentContainer.addView(makeActionButton(ctx.getString(R.string.logs), host::onOpenLogs));
        }
    }

    private Spinner makeProfileSpinner() {
        Context ctx = getContext();
        final Spinner spinner = new Spinner(ctx);
        GradientDrawable spinBg = new GradientDrawable();
        spinBg.setColor(0xFF1A1E26);
        spinBg.setCornerRadius(dp(12));
        spinBg.setStroke(dp(1), 0xFF353C47);
        spinner.setBackground(spinBg);
        spinner.setPadding(dp(10), dp(4), dp(10), dp(4));

        List<String> names = host.getProfileNames();
        if (names == null) names = new ArrayList<>();
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, names) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextColor(Color.WHITE);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                tv.setSingleLine(true);
                return tv;
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getDropDownView(position, convertView, parent);
                tv.setTextColor(Color.WHITE);
                tv.setBackgroundColor(0xFF1A1E26);
                tv.setPadding(dp(12), dp(10), dp(12), dp(10));
                return tv;
            }
        };
        spinner.setAdapter(adapter);
        int selIdx = Math.max(0, Math.min(Math.max(0, names.size() - 1), host.getSelectedProfileIndex()));
        suppressSpinnerCallback = true;
        spinner.setSelection(selIdx, false);
        spinner.post(() -> suppressSpinnerCallback = false);
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (suppressSpinnerCallback) return;
                host.onSelectProfile(position);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        spinLp.bottomMargin = dp(compact ? 10 : 12);
        spinner.setLayoutParams(spinLp);
        return spinner;
    }

    private ImageView makeRailButton(int iconRes, int tint, Runnable onClick) {
        ImageView iv = new ImageView(getContext());
        iv.setImageResource(iconRes);
        iv.setImageTintList(ColorStateList.valueOf(tint));
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad = dp(compact ? 8 : 9);
        iv.setPadding(pad, pad, pad, pad);
        int sz = dp(compact ? 36 : 42);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sz, sz);
        int vMargin = dp(compact ? 2 : 3);
        lp.topMargin = vMargin;
        lp.bottomMargin = vMargin;
        iv.setLayoutParams(lp);
        iv.setOnClickListener(v -> onClick.run());
        return iv;
    }

    private TextView makeTitle(String title) {
        TextView tv = new TextView(getContext());
        tv.setText(title);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, compact ? 17 : 20);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(compact ? 10 : 14);
        tv.setLayoutParams(lp);
        return tv;
    }

    private TextView makeSectionHeader(String text) {
        TextView tv = new TextView(getContext());
        tv.setText(text);
        tv.setTextColor(0xFF9AA3B2);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setLetterSpacing(0.06f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        lp.bottomMargin = dp(6);
        tv.setLayoutParams(lp);
        return tv;
    }

    private TextView makeSubLabel(String text) {
        TextView tv = new TextView(getContext());
        tv.setText(text);
        tv.setTextColor(0xFFB0B7C3);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(2);
        lp.bottomMargin = dp(6);
        tv.setLayoutParams(lp);
        return tv;
    }

    private interface IntConsumer { void accept(int value); }

    private SeekBar makeStyledSeekBar(int max, int progress, IntConsumer onChange) {
        SeekBar sb = new SeekBar(getContext());
        sb.setMax(max);
        sb.setProgress(Math.max(0, Math.min(max, progress)));
        sb.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
        sb.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int p, boolean fromUser) {
                if (fromUser) onChange.accept(p);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        sb.setLayoutParams(lp);
        return sb;
    }

    private TextView makeActionButton(String label, Runnable onClick) {
        TextView tv = new TextView(getContext());
        tv.setText(label);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, compact ? 13 : 14);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(10), dp(compact ? 8 : 11), dp(10), dp(compact ? 8 : 11));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF181C23);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), 0xFF353C47);
        tv.setBackground(bg);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(compact ? 7 : 10);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }

    private interface BooleanConsumer { void accept(boolean value); }

    private LinearLayout makeSwitchCard(String label, boolean initial, BooleanConsumer onChanged) {
        Context ctx = getContext();
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(compact ? 8 : 10), dp(10), dp(compact ? 8 : 10));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1A1E26);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), 0xFF282E38);
        row.setBackground(bg);

        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextColor(0xFFE6E9EF);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(ctx);
        sw.setChecked(initial);
        sw.setOnCheckedChangeListener((btn, checked) -> onChanged.accept(checked));
        row.addView(sw, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        row.setOnClickListener(v -> sw.toggle());

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(compact ? 7 : 10);
        row.setLayoutParams(lp);
        return row;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
