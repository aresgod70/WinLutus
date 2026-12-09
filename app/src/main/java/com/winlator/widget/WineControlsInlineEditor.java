package com.winlator.widget;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.PointF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import com.winlator.R;
import com.winlator.inputcontrols.Binding;
import com.winlator.inputcontrols.ControlElement;
import com.winlator.inputcontrols.ControlsProfile;
import com.winlator.math.Mathf;
import com.winlator.winhandler.MIDIHandler;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Live in-game virtual controls editor for Wine matching the Native Games editor:
 * long-press empty screen to add, tap a button to edit in a clean dialog, drag to move,
 * with Undo / Cancel / Save toolbar.
 */
public final class WineControlsInlineEditor {
    private static final ControlElement.Type[] TYPES = ControlElement.Type.values();
    private static final String[] TYPE_LABELS = {
        "Button", "D-Pad", "Range Button", "Stick", "Trackpad", "MIDI Key", "Radial Menu"
    };
    private static final String[] DIRECTIONS = {"Up", "Right", "Down", "Left"};

    private final Context context;
    private final FrameLayout rootContainer;
    private final InputControlsView inputControlsView;
    private final Runnable onFinishCallback;

    private final List<String> undoStack = new ArrayList<>();
    private ControlsProfile profile;
    private String editStartSnapshot;
    private LinearLayout toolbar;
    private TextView btnUndo;
    private boolean editing = false;

    public WineControlsInlineEditor(Context context, FrameLayout rootContainer, InputControlsView inputControlsView, Runnable onFinishCallback) {
        this.context = context;
        this.rootContainer = rootContainer;
        this.inputControlsView = inputControlsView;
        this.onFinishCallback = onFinishCallback;
    }

    public boolean isEditing() {
        return editing;
    }

    public void start(ControlsProfile targetProfile) {
        if (targetProfile == null || inputControlsView == null) return;
        this.profile = targetProfile;
        this.editing = true;

        if (!profile.isElementsLoaded()) profile.loadElements(inputControlsView);
        inputControlsView.setVisibility(View.VISIBLE);
        inputControlsView.setShowTouchscreenControls(true);
        inputControlsView.setProfile(profile);

        editStartSnapshot = profile.elementsToJSON().toString();
        undoStack.clear();

        inputControlsView.setEditListener(new InputControlsView.EditListener() {
            @Override
            public void onBeforeChange() {
                pushUndo();
            }

            @Override
            public void onElementTapped(ControlElement element) {
                openSettings(element, true);
            }

            @Override
            public void onLongPressEmpty(float x, float y) {
                pushUndo();
                ControlElement added = inputControlsView.addElementAt(x, y);
                if (added != null) openSettings(added, false);
            }
        });
        inputControlsView.setEditMode(true);
        inputControlsView.requestFocus();

        if (toolbar == null) {
            toolbar = buildToolbar();
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.topMargin = dp(14);
            lp.rightMargin = dp(14);
            rootContainer.addView(toolbar, lp);
        } else {
            toolbar.setVisibility(View.VISIBLE);
            toolbar.bringToFront();
        }
        updateToolbar();
        Toast.makeText(context, "Long press to add a button, tap a button to change it, drag to move", Toast.LENGTH_LONG).show();
    }

    public void stop() {
        stop(true);
    }

    public void stop(boolean save) {
        if (!editing) return;
        editing = false;
        if (profile != null) {
            if (save) profile.save();
            else if (editStartSnapshot != null) restore(editStartSnapshot);
        }
        if (inputControlsView != null) {
            inputControlsView.selectNone();
            inputControlsView.setEditListener(null);
            inputControlsView.setEditMode(false);
        }
        undoStack.clear();
        editStartSnapshot = null;
        if (toolbar != null) {
            toolbar.setVisibility(View.GONE);
        }
        if (onFinishCallback != null) onFinishCallback.run();
    }

    private void pushUndo() {
        if (profile == null) return;
        undoStack.add(profile.elementsToJSON().toString());
        if (undoStack.size() > 50) undoStack.remove(0);
        updateToolbar();
    }

    private void undo() {
        if (undoStack.isEmpty()) return;
        restore(undoStack.remove(undoStack.size() - 1));
        inputControlsView.selectNone();
        updateToolbar();
    }

    private void restore(String snapshot) {
        if (profile == null) return;
        try {
            profile.loadElements(inputControlsView, new JSONArray(snapshot));
        }
        catch (JSONException e) {}
        inputControlsView.invalidate();
    }

    private void updateToolbar() {
        if (btnUndo != null) {
            boolean canUndo = !undoStack.isEmpty();
            btnUndo.setEnabled(canUndo);
            btnUndo.setAlpha(canUndo ? 1f : 0.4f);
        }
    }

    private LinearLayout buildToolbar() {
        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(6), dp(8), dp(6));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xEE13161B);
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), 0xFF2E3542);
        bar.setBackground(bg);
        bar.setElevation(dp(8));

        // Drag handle
        ImageView handle = new ImageView(context);
        handle.setImageResource(R.drawable.icon_move);
        handle.setImageTintList(ColorStateList.valueOf(0xFF9AA3B2));
        handle.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        handle.setPadding(dp(6), dp(6), dp(6), dp(6));
        LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        handleLp.rightMargin = dp(4);
        handle.setLayoutParams(handleLp);
        final PointF startPoint = new PointF();
        final boolean[] dragging = {false};
        handle.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    startPoint.x = event.getRawX() - bar.getX();
                    startPoint.y = event.getRawY() - bar.getY();
                    dragging[0] = true;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (dragging[0]) {
                        int pad = dp(8);
                        float nx = Mathf.clamp(event.getRawX() - startPoint.x, pad, Math.max(pad, rootContainer.getWidth() - pad - bar.getWidth()));
                        float ny = Mathf.clamp(event.getRawY() - startPoint.y, pad, Math.max(pad, rootContainer.getHeight() - pad - bar.getHeight()));
                        bar.setX(nx);
                        bar.setY(ny);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragging[0] = false;
                    return true;
            }
            return false;
        });
        bar.addView(handle);

        btnUndo = makePillButton("Undo", 0xFF1A1E26, 0xFFE6E9EF, this::undo);
        bar.addView(btnUndo);

        TextView btnCancel = makePillButton("Cancel", 0xFF1A1E26, 0xFFF28B82, () -> stop(false));
        bar.addView(btnCancel);

        TextView btnSave = makePillButton("Save", 0xFFF0F2F5, 0xFF111418, () -> stop(true));
        bar.addView(btnSave);

        return bar;
    }

    private TextView makePillButton(String label, int bgColor, int textColor, Runnable onClick) {
        TextView tv = new TextView(context);
        tv.setText(label);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(12), dp(6), dp(12), dp(6));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(12));
        if (bgColor == 0xFF1A1E26) bg.setStroke(dp(1), 0xFF353C47);
        tv.setBackground(bg);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        lp.leftMargin = dp(4);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }

    // ---- Native Games style Element Settings Dialog ----

    private void openSettings(final ControlElement element, boolean snapshotOnChange) {
        final String before = profile.elementsToJSON().toString();
        final boolean[] pushed = {!snapshotOnChange};
        final Context dlgCtx = new ContextThemeWrapper(context, R.style.AppAlertDialogDark);

        List<Binding> bValues = new ArrayList<>();
        List<String> bLabels = new ArrayList<>();
        for (Binding b : Binding.values()) {
            bValues.add(b);
            bLabels.add(labelOf(b));
        }
        final Binding[] bindingValues = bValues.toArray(new Binding[0]);
        final String[] bindingLabels = bLabels.toArray(new String[0]);

        Runnable onChanged = () -> {
            if (!pushed[0]) {
                pushed[0] = true;
                undoStack.add(before);
                updateToolbar();
            }
            inputControlsView.invalidate();
        };

        int pad = dp(20);
        LinearLayout root = new LinearLayout(dlgCtx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, dp(12), pad, dp(12));

        // Type
        root.addView(label(dlgCtx, "Type:"));
        Spinner typeSpinner = spinner(dlgCtx, TYPE_LABELS);
        int typeIndex = element.getType().ordinal();
        typeSpinner.setSelection(typeIndex);
        root.addView(typeSpinner);

        // Bindings
        LinearLayout bindingsBox = new LinearLayout(dlgCtx);
        bindingsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(bindingsBox);

        // Type-specific options (D-Pad, Range Button, MIDI Key, Radial Menu, Button Mouse Move Mode)
        LinearLayout typeOptionsBox = new LinearLayout(dlgCtx);
        typeOptionsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(typeOptionsBox);

        // Label & Shape containers (only shown where relevant)
        LinearLayout buttonExtrasBox = new LinearLayout(dlgCtx);
        buttonExtrasBox.setOrientation(LinearLayout.VERTICAL);

        final Runnable[] fillBindingsRef = new Runnable[1];
        fillBindingsRef[0] = () -> {
            bindingsBox.removeAllViews();
            ControlElement.Type type = element.getType();
            if (type == ControlElement.Type.RANGE_BUTTON || type == ControlElement.Type.MIDI_KEY) {
                return;
            }
            boolean directional = type == ControlElement.Type.D_PAD || type == ControlElement.Type.STICK || type == ControlElement.Type.TRACKPAD;
            int count;
            if (directional) count = 4;
            else if (type == ControlElement.Type.RADIAL_MENU) count = element.getBindingCount();
            else count = Math.min(element.getBindingCount(), 2);

            for (int i = 0; i < count; i++) {
                final int index = i;
                String title;
                if (directional) title = DIRECTIONS[i] + ":";
                else if (type == ControlElement.Type.RADIAL_MENU) title = "Slot " + (i + 1) + ":";
                else title = (i == 0 ? "Key:" : "Second key (pressed together):");
                bindingsBox.addView(label(dlgCtx, title));
                Spinner sp = spinner(dlgCtx, bindingLabels);
                Binding current = element.getBindingAt(i);
                for (int j = 0; j < bindingValues.length; j++) if (bindingValues[j] == current) sp.setSelection(j);
                sp.setOnItemSelectedListener(new SimpleItemListener(position -> {
                    if (element.getBindingAt(index) == bindingValues[position]) return;
                    element.setBindingAt(index, bindingValues[position]);
                    onChanged.run();
                }));
                bindingsBox.addView(sp);
            }
        };

        Runnable fillTypeOptions = () -> {
            typeOptionsBox.removeAllViews();
            ControlElement.Type type = element.getType();
            buttonExtrasBox.setVisibility(type == ControlElement.Type.BUTTON ? View.VISIBLE : View.GONE);

            if (type == ControlElement.Type.D_PAD) {
                typeOptionsBox.addView(slider(dlgCtx, "Dead zone", 5, 65, Math.round(element.getDpadDeadZone() * 100), "%", v -> {
                    element.setDpadDeadZone(v / 100f);
                    onChanged.run();
                }));
                typeOptionsBox.addView(slider(dlgCtx, "Spacing", 0, 100, Math.round(element.getDpadSeparation() * 100), "%", v -> {
                    element.setDpadSeparation(v / 100f);
                    onChanged.run();
                }));
                CheckBox fourWay = new CheckBox(dlgCtx);
                fourWay.setText("4-way D-Pad (no diagonals)");
                fourWay.setChecked(element.isDpadFourWay());
                fourWay.setOnCheckedChangeListener((b, checked) -> {
                    element.setDpadFourWay(checked);
                    onChanged.run();
                });
                typeOptionsBox.addView(fourWay);
            }
            else if (type == ControlElement.Type.RANGE_BUTTON) {
                typeOptionsBox.addView(label(dlgCtx, "Range:"));
                ControlElement.Range[] ranges = ControlElement.Range.values();
                Spinner rangeSpinner = spinner(dlgCtx, ControlElement.Range.names());
                rangeSpinner.setSelection(element.getRange().ordinal());
                rangeSpinner.setOnItemSelectedListener(new SimpleItemListener(position -> {
                    element.setRange(ranges[position]);
                    onChanged.run();
                }));
                typeOptionsBox.addView(rangeSpinner);

                typeOptionsBox.addView(label(dlgCtx, "Orientation:"));
                Spinner orientSpinner = spinner(dlgCtx, new String[]{"Horizontal", "Vertical"});
                orientSpinner.setSelection(element.getOrientation() == 1 ? 1 : 0);
                orientSpinner.setOnItemSelectedListener(new SimpleItemListener(position -> {
                    element.setOrientation((byte)position);
                    onChanged.run();
                }));
                typeOptionsBox.addView(orientSpinner);

                typeOptionsBox.addView(slider(dlgCtx, "Columns", 1, 12, Math.max(1, element.getBindingCount()), "", v -> {
                    element.setBindingCount(v);
                    onChanged.run();
                }));
            }
            else if (type == ControlElement.Type.MIDI_KEY) {
                typeOptionsBox.addView(label(dlgCtx, "MIDI Note:"));
                String[] notes = MIDIHandler.getNotes();
                Spinner noteSpinner = spinner(dlgCtx, notes);
                int noteIdx = 0;
                String curNote = element.getText();
                for (int i = 0; i < notes.length; i++) if (notes[i].equals(curNote)) { noteIdx = i; break; }
                noteSpinner.setSelection(noteIdx);
                noteSpinner.setOnItemSelectedListener(new SimpleItemListener(position -> {
                    element.setText(notes[position]);
                    onChanged.run();
                }));
                typeOptionsBox.addView(noteSpinner);
            }
            else if (type == ControlElement.Type.RADIAL_MENU) {
                typeOptionsBox.addView(slider(dlgCtx, "Bindings count", 2, 12, Math.max(2, element.getBindingCount()), "", v -> {
                    element.setBindingCount(v);
                    fillBindingsRef[0].run();
                    onChanged.run();
                }));
            }
        };

        fillBindingsRef[0].run();
        fillTypeOptions.run();

        typeSpinner.setOnItemSelectedListener(new SimpleItemListener(position -> {
            if (TYPES[position] == element.getType()) return;
            element.setType(TYPES[position]);
            if (TYPES[position] == ControlElement.Type.D_PAD || TYPES[position] == ControlElement.Type.STICK) {
                element.setBindingAt(0, Binding.KEY_UP);
                element.setBindingAt(1, Binding.KEY_RIGHT);
                element.setBindingAt(2, Binding.KEY_DOWN);
                element.setBindingAt(3, Binding.KEY_LEFT);
            }
            fillBindingsRef[0].run();
            fillTypeOptions.run();
            onChanged.run();
        }));

        // Button-specific extras (Label, Shape, Toggle switch, Mouse Move Mode)
        buttonExtrasBox.addView(label(dlgCtx, "Label (empty = key name):"));
        EditText text = new EditText(dlgCtx);
        text.setSingleLine(true);
        text.setText(element.getText());
        text.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                element.setText(s.toString());
                onChanged.run();
            }
        });
        buttonExtrasBox.addView(text);

        buttonExtrasBox.addView(label(dlgCtx, "Shape:"));
        ControlElement.Shape[] shapes = ControlElement.Shape.values();
        Spinner shapeSpinner = spinner(dlgCtx, ControlElement.Shape.names());
        shapeSpinner.setSelection(element.getShape().ordinal());
        shapeSpinner.setOnItemSelectedListener(new SimpleItemListener(position -> {
            element.setShape(shapes[position]);
            onChanged.run();
        }));
        buttonExtrasBox.addView(shapeSpinner);

        CheckBox toggle = new CheckBox(dlgCtx);
        toggle.setText("Toggle switch (tap to hold, tap again to release)");
        toggle.setChecked(element.isToggleSwitch());
        toggle.setOnCheckedChangeListener((b, checked) -> {
            element.setToggleSwitch(checked);
            onChanged.run();
        });
        buttonExtrasBox.addView(toggle);

        CheckBox mouseMove = new CheckBox(dlgCtx);
        mouseMove.setText("Mouse move mode (drag while holding)");
        mouseMove.setChecked(element.isMouseMoveMode());
        mouseMove.setOnCheckedChangeListener((b, checked) -> {
            element.setMouseMoveMode(checked);
            onChanged.run();
        });
        buttonExtrasBox.addView(mouseMove);

        root.addView(buttonExtrasBox);

        // Size & Opacity
        root.addView(slider(dlgCtx, "Size", 25, 300, Math.round(element.getScale() * 100), "%", v -> {
            element.setScale(v / 100f);
            onChanged.run();
        }));
        root.addView(slider(dlgCtx, "Opacity", 5, 100, Math.round(element.getOpacity() * 100), "%", v -> {
            element.setOpacity(v / 100f);
            onChanged.run();
        }));

        // Delete & Copy buttons
        AlertDialog[] dialog = new AlertDialog[1];
        LinearLayout actionsRow = new LinearLayout(dlgCtx);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(12);
        rowLp.bottomMargin = dp(4);

        Button delete = new Button(dlgCtx);
        delete.setText("Delete button");
        delete.setOnClickListener(v -> {
            dialog[0].dismiss();
            pushUndo();
            inputControlsView.removeElement(element);
        });
        LinearLayout.LayoutParams deleteLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        deleteLp.setMarginEnd(dp(6));
        actionsRow.addView(delete, deleteLp);

        Button copy = new Button(dlgCtx);
        copy.setText("Copy button");
        copy.setOnClickListener(v -> {
            dialog[0].dismiss();
            pushUndo();
            inputControlsView.duplicateElement(element);
        });
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        copyLp.setMarginStart(dp(6));
        actionsRow.addView(copy, copyLp);

        root.addView(actionsRow, rowLp);

        ScrollView scroll = new ScrollView(dlgCtx);
        scroll.addView(root);

        dialog[0] = new AlertDialog.Builder(context, R.style.AppAlertDialogDark)
            .setView(scroll)
            .setPositiveButton("OK", null)
            .create();
        dialog[0].show();
    }

    private static String labelOf(Binding binding) {
        if (binding == Binding.NONE) return "None";
        if (binding == Binding.ACTION_TRANSLATE) return "Action: Translate";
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

    private interface IntConsumer { void accept(int value); }

    private View slider(Context ctx, String name, int min, int max, int value, String unit, IntConsumer onChange) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        TextView title = label(ctx, name + ": " + value + (unit.isEmpty() ? "" : " " + unit));
        box.addView(title);
        SeekBar bar = new SeekBar(ctx);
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

    private TextView label(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(0xFFE6E9EF);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setPadding(0, dp(8), 0, dp(2));
        return tv;
    }

    private Spinner spinner(Context ctx, String[] items) {
        Spinner spinner = new Spinner(ctx);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(ctx, android.R.layout.simple_spinner_item, items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        return spinner;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v, context.getResources().getDisplayMetrics()));
    }

    private static final class SimpleItemListener implements AdapterView.OnItemSelectedListener {
        interface OnItem { void onItem(int position); }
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
