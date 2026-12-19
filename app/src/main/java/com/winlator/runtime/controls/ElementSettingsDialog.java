package com.winlator.runtime.controls;

import android.app.AlertDialog;
import android.content.Context;
import android.view.ContextThemeWrapper;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Settings of one on-screen control, opened by tapping it in edit mode: type, keys,
 * shape, size, opacity, color, label, plus copy and delete.
 */
final class ElementSettingsDialog {
    interface Listener {
        void onChanged();

        void onCopy(ControlElement element);

        void onDelete(ControlElement element);
    }

    private static final ControlElement.Type[] TYPES = {
        ControlElement.Type.BUTTON, ControlElement.Type.D_PAD, ControlElement.Type.STICK, ControlElement.Type.TRACKPAD
    };
    private static final String[] DIRECTIONS = {"Up", "Right", "Down", "Left"};

    private final Context context;
    private final InputControlsView view;
    private final ControlElement element;
    private final Listener listener;
    private final Binding[] bindingValues;
    private final String[] bindingLabels;
    private LinearLayout bindingsBox;
    private LinearLayout typeOptionsBox;
    private View colorPreview;

    ElementSettingsDialog(Context context, InputControlsView view, ControlElement element, Listener listener) {
        this.context = new ContextThemeWrapper(context, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        this.view = view;
        this.element = element;
        this.listener = listener;

        List<Binding> values = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (Binding binding : Binding.values()) {
            values.add(binding);
            labels.add(labelOf(binding));
        }
        bindingValues = values.toArray(new Binding[0]);
        bindingLabels = labels.toArray(new String[0]);
    }

    static String labelOf(Binding binding) {
        if (binding == Binding.NONE) return "None";
        if (binding == Binding.ACTION_TRANSLATE) return "Action: Translate";
        if (binding == Binding.ACTION_PAUSE) return "Action: Pause";
        String s = binding.toString();
        if (s == null || s.isEmpty() || s.equals(binding.name())) {
            s = binding.name();
            if (s.startsWith("KEY_")) s = s.substring(4);
            s = s.replace('_', ' ');
        }
        if (binding.isMouse()) s = "Mouse: " + s.replace("MOUSE ", "");
        else if (binding.isGamepad()) s = "Gamepad: " + s.replace("GAMEPAD ", "");
        return s;
    }

    void show() {
        int pad = dp(20);
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, dp(12), pad, dp(12));

        // type
        root.addView(label("Type:"));
        Spinner typeSpinner = spinner(new String[]{"Button", "D-Pad", "Stick", "Trackpad"});
        int typeIndex = 0;
        for (int i = 0; i < TYPES.length; i++) if (TYPES[i] == element.getType()) typeIndex = i;
        typeSpinner.setSelection(typeIndex);
        root.addView(typeSpinner);

        // keys
        bindingsBox = new LinearLayout(context);
        bindingsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(bindingsBox);
        fillBindings();

        // dead zone and spacing of D-pads and sticks
        typeOptionsBox = new LinearLayout(context);
        typeOptionsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(typeOptionsBox);
        fillTypeOptions();

        typeSpinner.setOnItemSelectedListener(new SimpleItemListener(position -> {
            if (TYPES[position] == element.getType()) return;
            element.setType(TYPES[position]);
            if (TYPES[position] == ControlElement.Type.D_PAD || TYPES[position] == ControlElement.Type.STICK) {
                element.setBindingAt(0, Binding.KEY_UP);
                element.setBindingAt(1, Binding.KEY_RIGHT);
                element.setBindingAt(2, Binding.KEY_DOWN);
                element.setBindingAt(3, Binding.KEY_LEFT);
            }
            fillBindings();
            fillTypeOptions();
            changed();
        }));

        // label
        root.addView(label("Label (empty = key name):"));
        EditText text = new EditText(context);
        text.setSingleLine(true);
        text.setText(element.getText());
        text.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                element.setText(s.toString());
                changed();
            }
        });
        root.addView(text);

        // shape
        root.addView(label("Shape:"));
        ControlElement.Shape[] shapes = ControlElement.Shape.values();
        Spinner shapeSpinner = spinner(ControlElement.Shape.names());
        shapeSpinner.setSelection(element.getShape().ordinal());
        shapeSpinner.setOnItemSelectedListener(new SimpleItemListener(position -> {
            element.setShape(shapes[position]);
            changed();
        }));
        root.addView(shapeSpinner);

        // size, opacity
        root.addView(slider("Size", 25, 300, Math.round(element.getScale() * 100), "%", v -> {
            element.setScale(v / 100f);
            changed();
        }));
        root.addView(slider("Opacity", 5, 100, Math.round(element.getOpacity() * 100), "%", v -> {
            element.setOpacity(v / 100f);
            changed();
        }));

        // color
        CheckBox colorBox = new CheckBox(context);
        colorBox.setText("Fill color");
        colorBox.setChecked(element.getColor() != 0);
        root.addView(colorBox);
        colorPreview = new View(context);
        root.addView(colorPreview, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)));
        int color = element.getColor() != 0 ? element.getColor() : 0xff404040;
        final int[] rgb = {Color.red(color), Color.green(color), Color.blue(color)};
        LinearLayout colorSliders = new LinearLayout(context);
        colorSliders.setOrientation(LinearLayout.VERTICAL);
        String[] names = {"Red", "Green", "Blue"};
        for (int i = 0; i < 3; i++) {
            final int c = i;
            colorSliders.addView(slider(names[i], 0, 255, rgb[i], "", v -> {
                rgb[c] = v;
                if (colorBox.isChecked()) element.setColor(Color.rgb(rgb[0], rgb[1], rgb[2]));
                updatePreview();
                changed();
            }));
        }
        root.addView(colorSliders);
        colorBox.setOnCheckedChangeListener((b, checked) -> {
            element.setColor(checked ? Color.rgb(rgb[0], rgb[1], rgb[2]) : 0);
            colorSliders.setVisibility(checked ? View.VISIBLE : View.GONE);
            updatePreview();
            changed();
        });
        colorSliders.setVisibility(colorBox.isChecked() ? View.VISIBLE : View.GONE);
        updatePreview();

        // toggle
        CheckBox toggle = new CheckBox(context);
        toggle.setText("Toggle switch (tap to hold, tap again to release)");
        toggle.setChecked(element.isToggleSwitch());
        toggle.setOnCheckedChangeListener((b, checked) -> {
            element.setToggleSwitch(checked);
            changed();
        });
        root.addView(toggle);

        ScrollView scroll = new ScrollView(context);
        scroll.addView(root);

        AlertDialog[] dialog = new AlertDialog[1];
        LinearLayout actionsRow = new LinearLayout(context);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(12);
        rowLp.bottomMargin = dp(4);

        Button delete = new Button(context);
        delete.setText("Delete button");
        delete.setOnClickListener(v -> {
            dialog[0].dismiss();
            listener.onDelete(element);
        });
        LinearLayout.LayoutParams deleteLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        deleteLp.setMarginEnd(dp(6));
        actionsRow.addView(delete, deleteLp);

        Button copy = new Button(context);
        copy.setText("Copy button");
        copy.setOnClickListener(v -> {
            dialog[0].dismiss();
            listener.onCopy(element);
        });
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        copyLp.setMarginStart(dp(6));
        actionsRow.addView(copy, copyLp);

        root.addView(actionsRow, rowLp);

        dialog[0] = new AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setView(scroll)
            .setPositiveButton("OK", null)
            .create();
        dialog[0].show();
    }

    private void fillBindings() {
        bindingsBox.removeAllViews();
        ControlElement.Type type = element.getType();
        boolean directional = type == ControlElement.Type.D_PAD || type == ControlElement.Type.STICK || type == ControlElement.Type.TRACKPAD;
        int count = directional ? 4 : Math.min(element.getBindingCount(), 2);
        for (int i = 0; i < count; i++) {
            final int index = i;
            String title = directional ? DIRECTIONS[i] + ":" : (i == 0 ? "Key:" : "Second key (pressed together):");
            bindingsBox.addView(label(title));
            Spinner spinner = spinner(bindingLabels);
            Binding current = element.getBindingAt(i);
            for (int j = 0; j < bindingValues.length; j++) if (bindingValues[j] == current) spinner.setSelection(j);
            spinner.setOnItemSelectedListener(new SimpleItemListener(position -> {
                if (element.getBindingAt(index) == bindingValues[position]) return;
                element.setBindingAt(index, bindingValues[position]);
                changed();
            }));
            bindingsBox.addView(spinner);
        }
    }

    private void fillTypeOptions() {
        typeOptionsBox.removeAllViews();
        ControlElement.Type type = element.getType();
        if (type == ControlElement.Type.D_PAD) {
            typeOptionsBox.addView(slider("Dead zone", 5, 65, Math.round(element.getDpadDeadZone() * 100), "%", v -> {
                element.setDpadDeadZone(v / 100f);
                changed();
            }));
            typeOptionsBox.addView(slider("Spacing", 0, 100, Math.round(element.getDpadSeparation() * 100), "%", v -> {
                element.setDpadSeparation(v / 100f);
                changed();
            }));
        }
        else if (type == ControlElement.Type.STICK) {
            typeOptionsBox.addView(slider("Dead zone", 0, 90, Math.round(element.getStickDeadZone() * 100), "%", v -> {
                element.setStickDeadZone(v / 100f);
                changed();
            }));
        }
    }

    private void updatePreview() {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(6));
        int c = element.getColor();
        bg.setColor(c != 0 ? Color.argb(Math.round(element.getOpacity() * 255), Color.red(c), Color.green(c), Color.blue(c)) : 0x00000000);
        bg.setStroke(dp(1), 0x66ffffff);
        colorPreview.setBackground(bg);
    }

    private void changed() {
        view.invalidate();
        if (listener != null) listener.onChanged();
    }

    private interface IntConsumer {
        void accept(int value);
    }

    private View slider(String name, int min, int max, int value, String unit, IntConsumer onChange) {
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        TextView title = label(name + ": " + value + (unit.isEmpty() ? "" : " " + unit));
        box.addView(title);
        SeekBar bar = new SeekBar(context);
        bar.setMax(max - min);
        bar.setProgress(Math.max(0, Math.min(max - min, value - min)));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                int v = progress + min;
                title.setText(String.format(Locale.ENGLISH, "%s: %d%s", name, v, unit.isEmpty() ? "" : " " + unit));
                onChange.accept(v);
            }
            public void onStartTrackingTouch(SeekBar seekBar) {}
            public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        box.addView(bar);
        return box;
    }

    private TextView label(String text) {
        TextView tv = new TextView(context);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setPadding(0, dp(8), 0, dp(2));
        return tv;
    }

    private Spinner spinner(String[] items) {
        Spinner spinner = new Spinner(context);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(context, android.R.layout.simple_spinner_item, items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        return spinner;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics()));
    }

    /* ignores the first call Spinner makes when it is laid out */
    private static final class SimpleItemListener implements AdapterView.OnItemSelectedListener {
        interface OnItem {
            void onItem(int position);
        }

        private final OnItem onItem;
        private boolean first = true;

        SimpleItemListener(OnItem onItem) {
            this.onItem = onItem;
        }

        @Override
        public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
            if (first) {
                first = false;
                return;
            }
            onItem.onItem(position);
        }

        @Override
        public void onNothingSelected(AdapterView<?> parent) {}
    }
}
