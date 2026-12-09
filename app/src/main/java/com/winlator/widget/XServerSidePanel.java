package com.winlator.widget;

import android.content.Context;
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
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import com.winlator.R;

import java.util.ArrayList;
import java.util.List;

/**
 * Modern icon-rail + right content panel drawer for Wine (XServerDisplayActivity).
 * Left rail: Screen, Controls, Profile, Tools tabs + pinned Exit button at the bottom.
 */
public final class XServerSidePanel extends FrameLayout {
    public interface Host {
        void onToggleFullscreen();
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
    private static final int TAB_TOOLS = 3;

    private final Host host;
    private final boolean compact;
    private final ImageView[] railButtons = new ImageView[4];
    private final LinearLayout contentContainer;
    private int activeTab = TAB_SCREEN;
    private boolean suppressSpinnerCallback = false;

    public XServerSidePanel(Context context, Host host) {
        super(context);
        this.host = host;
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
        rail.setPadding(dp(6), dp(12), dp(6), dp(12));

        railButtons[TAB_SCREEN] = makeRailButton(R.drawable.icon_fullscreen, 0xFFE6E9EF, () -> selectTab(TAB_SCREEN));
        railButtons[TAB_CONTROLS] = makeRailButton(R.drawable.icon_input_controls, 0xFFE6E9EF, () -> selectTab(TAB_CONTROLS));
        railButtons[TAB_PROFILE] = makeRailButton(R.drawable.icon_action_bar_list, 0xFFE6E9EF, () -> selectTab(TAB_PROFILE));
        railButtons[TAB_TOOLS] = makeRailButton(R.drawable.icon_settings, 0xFFE6E9EF, () -> selectTab(TAB_TOOLS));

        rail.addView(railButtons[TAB_SCREEN]);
        rail.addView(railButtons[TAB_CONTROLS]);
        rail.addView(railButtons[TAB_PROFILE]);
        rail.addView(railButtons[TAB_TOOLS]);

        // Flexible spacer pushes Exit button to the bottom of the rail
        View spacer = new View(context);
        rail.addView(spacer, new LinearLayout.LayoutParams(1, 0, 1f));

        View railDivider = new View(context);
        railDivider.setBackgroundColor(0xFF262C36);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(dp(28), dp(1));
        divLp.bottomMargin = dp(8);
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
        renderActiveTab();
    }

    private void selectTab(int tab) {
        activeTab = tab;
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
        else {
            buildToolsTab();
        }
    }

    private void buildScreenTab() {
        Context ctx = getContext();
        contentContainer.addView(makeTitle("Screen"));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.toggle_fullscreen), host::onToggleFullscreen));
        String trLabel = host.isTranslatorActive()
            ? "Hide Translator"
            : ctx.getString(R.string.screen_translator);
        contentContainer.addView(makeActionButton(trLabel, host::onToggleTranslator));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.resolution), host::onOpenResolution));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.screen_effect), host::onOpenScreenEffects));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.pip_mode), host::onEnterPip));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.magnifier), host::onToggleMagnifier));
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

        // Touch Controls Opacity slider
        TextView opLabel = new TextView(ctx);
        opLabel.setText("Touch Controls Opacity");
        opLabel.setTextColor(0xFFB0B7C3);
        opLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams opLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        opLp.topMargin = dp(4);
        opLp.bottomMargin = dp(6);
        contentContainer.addView(opLabel, opLp);

        SeekBar sbOpacity = new SeekBar(ctx);
        sbOpacity.setMax(90); // 10%..100%
        int curProg = Math.max(0, Math.min(90, Math.round(host.getTouchControlsOpacity() * 100f) - 10));
        sbOpacity.setProgress(curProg);
        sbOpacity.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
        sbOpacity.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
        sbOpacity.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) host.onTouchControlsOpacityChanged((progress + 10) / 100f);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.bottomMargin = dp(12);
        contentContainer.addView(sbOpacity, sbLp);

        contentContainer.addView(makeSwitchCard(
            "Relative Mouse Movement",
            host.isRelativeMouseMovement(),
            host::onRelativeMouseMovementChanged));

        contentContainer.addView(makeActionButton(ctx.getString(R.string.keyboard), host::onShowKeyboard));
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

    private void buildToolsTab() {
        Context ctx = getContext();
        contentContainer.addView(makeTitle("Tools"));

        contentContainer.addView(makeActionButton(ctx.getString(R.string.active_windows), host::onOpenActiveWindows));
        contentContainer.addView(makeActionButton(ctx.getString(R.string.task_manager), host::onOpenTaskManager));
        if (host.isLogsEnabled()) {
            contentContainer.addView(makeActionButton(ctx.getString(R.string.logs), host::onOpenLogs));
        }
    }

    private ImageView makeRailButton(int iconRes, int tint, Runnable onClick) {
        ImageView iv = new ImageView(getContext());
        iv.setImageResource(iconRes);
        iv.setImageTintList(ColorStateList.valueOf(tint));
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setPadding(dp(10), dp(10), dp(10), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(44), dp(44));
        lp.topMargin = dp(4);
        lp.bottomMargin = dp(4);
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
