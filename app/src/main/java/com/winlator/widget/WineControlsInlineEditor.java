package com.winlator.widget;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.PointF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.RadioGroup;
import android.widget.Spinner;
import android.widget.TextView;

import com.winlator.R;
import com.winlator.core.AppUtils;
import com.winlator.core.FileUtils;
import com.winlator.core.UnitUtils;
import com.winlator.inputcontrols.Binding;
import com.winlator.inputcontrols.ControlElement;
import com.winlator.inputcontrols.ControlsProfile;
import com.winlator.math.Mathf;
import com.winlator.winhandler.MIDIHandler;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * Live in-game overlay editor for Wine virtual controls (replaces exiting to ControlsEditorActivity).
 */
public final class WineControlsInlineEditor {
    private final Context context;
    private final FrameLayout rootContainer;
    private final InputControlsView inputControlsView;
    private final Runnable onFinishCallback;

    private ControlsProfile profile;
    private LinearLayout toolbar;
    private TextView tvProfileName;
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
        inputControlsView.setEditMode(true);
        inputControlsView.requestFocus();

        if (toolbar == null) {
            toolbar = buildToolbar();
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.topMargin = dp(12);
            rootContainer.addView(toolbar, lp);
        } else {
            toolbar.setVisibility(View.VISIBLE);
            toolbar.bringToFront();
        }
        tvProfileName.setText(profile.getName());
        AppUtils.showToast(context, "Drag controls to move, tap Settings to edit, tap Done to save");
    }

    public void stop() {
        if (!editing) return;
        editing = false;
        if (profile != null) profile.save();
        if (inputControlsView != null) {
            inputControlsView.setEditMode(false);
        }
        if (toolbar != null) {
            toolbar.setVisibility(View.GONE);
        }
        if (onFinishCallback != null) onFinishCallback.run();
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
        ImageView handle = makeBarIcon(R.drawable.icon_move, 0xFF9AA3B2, null);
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

        tvProfileName = new TextView(context);
        tvProfileName.setTextColor(0xFFE6E9EF);
        tvProfileName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvProfileName.setTypeface(Typeface.DEFAULT_BOLD);
        tvProfileName.setMaxWidth(dp(120));
        tvProfileName.setSingleLine(true);
        tvProfileName.setPadding(dp(4), 0, dp(8), 0);
        bar.addView(tvProfileName);

        bar.addView(makeDivider());

        // Add element
        bar.addView(makeBarIcon(R.drawable.icon_add, 0xFFE6E9EF, () -> {
            if (!inputControlsView.addElement()) {
                AppUtils.showToast(context, R.string.no_profile_selected);
            } else if (profile != null) {
                profile.save();
            }
        }));

        // Settings for selected element
        ImageView btnSettings = makeBarIcon(R.drawable.icon_settings, 0xFFE6E9EF, null);
        btnSettings.setOnClickListener(v -> {
            ControlElement selected = inputControlsView.getSelectedElement();
            if (selected != null) {
                showControlElementSettings(v, selected);
            } else {
                AppUtils.showToast(context, R.string.no_control_element_selected);
            }
        });
        bar.addView(btnSettings);

        // Remove selected element
        bar.addView(makeBarIcon(R.drawable.icon_remove, 0xFFF28B82, () -> {
            if (!inputControlsView.removeElement()) {
                AppUtils.showToast(context, R.string.no_control_element_selected);
            } else if (profile != null) {
                profile.save();
            }
        }));

        bar.addView(makeDivider());

        // Done / Save button
        TextView btnDone = new TextView(context);
        btnDone.setText("Done");
        btnDone.setTextColor(0xFF111418);
        btnDone.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btnDone.setTypeface(Typeface.DEFAULT_BOLD);
        btnDone.setGravity(Gravity.CENTER);
        btnDone.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable doneBg = new GradientDrawable();
        doneBg.setColor(0xFFF0F2F5);
        doneBg.setCornerRadius(dp(12));
        btnDone.setBackground(doneBg);
        LinearLayout.LayoutParams doneLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        doneLp.leftMargin = dp(4);
        btnDone.setLayoutParams(doneLp);
        btnDone.setOnClickListener(v -> stop());
        bar.addView(btnDone);

        return bar;
    }

    private ImageView makeBarIcon(int iconRes, int tint, Runnable onClick) {
        ImageView iv = new ImageView(context);
        iv.setImageResource(iconRes);
        iv.setImageTintList(ColorStateList.valueOf(tint));
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1A1E26);
        bg.setCornerRadius(dp(10));
        iv.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(36), dp(36));
        lp.leftMargin = dp(3);
        lp.rightMargin = dp(3);
        iv.setLayoutParams(lp);
        if (onClick != null) iv.setOnClickListener(v -> onClick.run());
        return iv;
    }

    private View makeDivider() {
        View v = new View(context);
        v.setBackgroundColor(0xFF2B313C);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(1), dp(22));
        lp.leftMargin = dp(4);
        lp.rightMargin = dp(4);
        v.setLayoutParams(lp);
        return v;
    }

    private void showControlElementSettings(View anchorView, final ControlElement element) {
        final View view = LayoutInflater.from(context).inflate(R.layout.control_element_settings, null);

        final Runnable updateLayout = () -> {
            ControlElement.Type type = element.getType();
            view.findViewById(R.id.LLShape).setVisibility(View.GONE);
            view.findViewById(R.id.CBToggleSwitch).setVisibility(View.GONE);
            view.findViewById(R.id.CBMouseMoveMode).setVisibility(View.GONE);
            view.findViewById(R.id.LLCustomTextIcon).setVisibility(View.GONE);
            view.findViewById(R.id.LLDPadOptions).setVisibility(View.GONE);
            view.findViewById(R.id.LLRangeOptions).setVisibility(View.GONE);
            view.findViewById(R.id.LLMIDIKeyOptions).setVisibility(View.GONE);
            view.findViewById(R.id.LLRadialMenuOptions).setVisibility(View.GONE);

            switch (type) {
                case BUTTON:
                    view.findViewById(R.id.LLShape).setVisibility(View.VISIBLE);
                    view.findViewById(R.id.CBToggleSwitch).setVisibility(View.VISIBLE);
                    view.findViewById(R.id.CBMouseMoveMode).setVisibility(View.VISIBLE);
                    view.findViewById(R.id.LLCustomTextIcon).setVisibility(View.VISIBLE);
                    break;
                case D_PAD:
                    ((SeekBar)view.findViewById(R.id.SBDPadSeparation)).setValue(element.getDpadSeparation() * 100);
                    ((SeekBar)view.findViewById(R.id.SBDPadDeadZone)).setValue(element.getDpadDeadZone() * 100);
                    ((CheckBox)view.findViewById(R.id.CBDPadFourWay)).setChecked(element.isDpadFourWay());
                    view.findViewById(R.id.LLDPadOptions).setVisibility(View.VISIBLE);
                    break;
                case RANGE_BUTTON:
                    view.findViewById(R.id.LLRangeOptions).setVisibility(View.VISIBLE);
                    break;
                case MIDI_KEY:
                    view.findViewById(R.id.LLMIDIKeyOptions).setVisibility(View.VISIBLE);
                    break;
                case RADIAL_MENU:
                    ((NumberPicker)view.findViewById(R.id.NPBindings)).setValue(element.getBindingCount());
                    view.findViewById(R.id.LLRadialMenuOptions).setVisibility(View.VISIBLE);
                    break;
            }

            loadBindingSpinners(element, view);
        };

        loadTypeSpinner(element, view.findViewById(R.id.SType), updateLayout);
        loadShapeSpinner(element, view.findViewById(R.id.SShape));
        loadRangeSpinner(element, view.findViewById(R.id.SRange));
        loadNoteSpinner(element, view.findViewById(R.id.SNote));

        RadioGroup rgOrientation = view.findViewById(R.id.RGOrientation);
        rgOrientation.check(element.getOrientation() == 1 ? R.id.RBVertical : R.id.RBHorizontal);
        rgOrientation.setOnCheckedChangeListener((group, checkedId) -> {
            element.setOrientation((byte)(checkedId == R.id.RBVertical ? 1 : 0));
            profile.save();
            inputControlsView.invalidate();
        });

        NumberPicker npColumns = view.findViewById(R.id.NPColumns);
        npColumns.setValue(element.getBindingCount());
        npColumns.setOnValueChangeListener((numberPicker, value) -> {
            element.setBindingCount(value);
            profile.save();
            inputControlsView.invalidate();
        });

        NumberPicker npBindings = view.findViewById(R.id.NPBindings);
        npBindings.setValue(element.getBindingCount());
        npBindings.setOnValueChangeListener((numberPicker, value) -> {
            element.setBindingCount(value);
            loadBindingSpinners(element, view);
            profile.save();
            inputControlsView.invalidate();
        });

        SeekBar sbScale = view.findViewById(R.id.SBScale);
        sbScale.setOnValueChangeListener((seekBar, value) -> {
            element.setScale(value / 100.0f);
            profile.save();
            inputControlsView.invalidate();
        });
        sbScale.setValue(element.getScale() * 100);

        SeekBar sbOpacity = view.findViewById(R.id.SBOpacity);
        sbOpacity.setOnValueChangeListener((seekBar, value) -> {
            element.setOpacity(value / 100.0f);
            profile.save();
            inputControlsView.invalidate();
        });
        sbOpacity.setValue(element.getOpacity() * 100);

        SeekBar sbDpadSeparation = view.findViewById(R.id.SBDPadSeparation);
        sbDpadSeparation.setOnValueChangeListener((seekBar, value) -> {
            element.setDpadSeparation(value / 100.0f);
            profile.save();
            inputControlsView.invalidate();
        });
        sbDpadSeparation.setValue(element.getDpadSeparation() * 100);

        SeekBar sbDpadDeadZone = view.findViewById(R.id.SBDPadDeadZone);
        sbDpadDeadZone.setOnValueChangeListener((seekBar, value) -> {
            element.setDpadDeadZone(value / 100.0f);
            profile.save();
            inputControlsView.invalidate();
        });
        sbDpadDeadZone.setValue(element.getDpadDeadZone() * 100);

        CheckBox cbDpadFourWay = view.findViewById(R.id.CBDPadFourWay);
        cbDpadFourWay.setChecked(element.isDpadFourWay());
        cbDpadFourWay.setOnCheckedChangeListener((buttonView, isChecked) -> {
            element.setDpadFourWay(isChecked);
            profile.save();
        });

        CheckBox cbToggleSwitch = view.findViewById(R.id.CBToggleSwitch);
        cbToggleSwitch.setChecked(element.isToggleSwitch());
        cbToggleSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            element.setToggleSwitch(isChecked);
            profile.save();
        });

        CheckBox cbMouseMoveMode = view.findViewById(R.id.CBMouseMoveMode);
        cbMouseMoveMode.setChecked(element.isMouseMoveMode());
        cbMouseMoveMode.setOnCheckedChangeListener((buttonView, isChecked) -> {
            element.setMouseMoveMode(isChecked);
            profile.save();
        });

        final EditText etCustomText = view.findViewById(R.id.ETCustomText);
        etCustomText.setText(element.getText());
        final LinearLayout llIconList = view.findViewById(R.id.LLIconList);
        loadIcons(llIconList, element.getIconId());

        updateLayout.run();

        PopupWindow popupWindow = AppUtils.showPopupWindow(anchorView, view, 340, 0);
        popupWindow.setOnDismissListener(() -> {
            byte iconId = 0;
            if (element.getType() == ControlElement.Type.BUTTON) {
                for (int i = 0; i < llIconList.getChildCount(); i++) {
                    View child = llIconList.getChildAt(i);
                    if (child.isSelected()) {
                        iconId = (byte)child.getTag();
                        break;
                    }
                }
                String text = etCustomText.getText().toString().trim();
                element.setText(text);
            }
            element.setIconId(iconId);
            profile.save();
            inputControlsView.invalidate();
        });
    }

    private void loadTypeSpinner(final ControlElement element, Spinner spinner, final Runnable callback) {
        spinner.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, ControlElement.Type.names()));
        spinner.setSelection(element.getType().ordinal(), false);
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                ControlElement.Type newType = ControlElement.Type.values()[position];
                if (newType == element.getType()) return;
                element.setType(newType);
                profile.save();
                callback.run();
                inputControlsView.invalidate();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
    }

    private void loadShapeSpinner(final ControlElement element, Spinner spinner) {
        spinner.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, ControlElement.Shape.names()));
        spinner.setSelection(element.getShape().ordinal(), false);
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                element.setShape(ControlElement.Shape.values()[position]);
                profile.save();
                inputControlsView.invalidate();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
    }

    private void loadBindingSpinners(ControlElement element, View view) {
        LinearLayout container = view.findViewById(R.id.LLBindings);
        container.removeAllViews();

        ControlElement.Type type = element.getType();
        if (type == ControlElement.Type.BUTTON) {
            byte first = element.getFirstBindingIndex();
            for (byte i = 0, count = 0; i < element.getBindingCount(); i++) {
                if (i <= first || element.getBindingAt(i) != Binding.NONE) {
                    loadBindingSpinner(element, container, i, count++ == 0 ? R.string.binding : 0);
                }
            }
        }
        else if (type == ControlElement.Type.D_PAD || type == ControlElement.Type.STICK || type == ControlElement.Type.TRACKPAD) {
            loadBindingSpinner(element, container, 0, R.string.binding_up);
            loadBindingSpinner(element, container, 1, R.string.binding_right);
            loadBindingSpinner(element, container, 2, R.string.binding_down);
            loadBindingSpinner(element, container, 3, R.string.binding_left);
        }
        else if (type == ControlElement.Type.RADIAL_MENU) {
            for (byte i = 0; i < element.getBindingCount(); i++) loadBindingSpinner(element, container, i, 0);
        }
    }

    private void loadBindingSpinner(final ControlElement element, final LinearLayout container, final int index, int titleResId) {
        View view = LayoutInflater.from(context).inflate(R.layout.binding_field, container, false);

        LinearLayout titleBar = view.findViewById(R.id.LLTitleBar);
        if (titleResId > 0) {
            titleBar.setVisibility(View.VISIBLE);
            ((TextView)view.findViewById(R.id.TVTitle)).setText(titleResId);
        }
        else titleBar.setVisibility(View.GONE);

        final Spinner sBindingType = view.findViewById(R.id.SBindingType);
        final Spinner sBinding = view.findViewById(R.id.SBinding);

        ControlElement.Type type = element.getType();
        if (type == ControlElement.Type.BUTTON || type == ControlElement.Type.RADIAL_MENU) {
            ImageButton addButton = view.findViewById(R.id.BTAdd);
            addButton.setVisibility(View.VISIBLE);
            addButton.setOnClickListener((v) -> {
                int nextIndex = container.getChildCount();
                if (nextIndex < element.getBindingCount()) loadBindingSpinner(element, container, nextIndex, 0);
            });
        }

        Runnable update = () -> {
            String[] bindingEntries = null;
            switch (sBindingType.getSelectedItemPosition()) {
                case 0: bindingEntries = Binding.keyboardBindingLabels(); break;
                case 1: bindingEntries = Binding.mouseBindingLabels(); break;
                case 2: bindingEntries = Binding.gamepadBindingLabels(); break;
            }
            sBinding.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, bindingEntries));
            AppUtils.setSpinnerSelectionFromValue(sBinding, element.getBindingAt(index).toString());
        };

        sBindingType.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                update.run();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        Binding selectedBinding = element.getBindingAt(index);
        if (selectedBinding.isKeyboard()) sBindingType.setSelection(0, false);
        else if (selectedBinding.isMouse()) sBindingType.setSelection(1, false);
        else if (selectedBinding.isGamepad()) sBindingType.setSelection(2, false);

        sBinding.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                Binding binding = Binding.NONE;
                switch (sBindingType.getSelectedItemPosition()) {
                    case 0: binding = Binding.keyboardBindingValues()[position]; break;
                    case 1: binding = Binding.mouseBindingValues()[position]; break;
                    case 2: binding = Binding.gamepadBindingValues()[position]; break;
                }
                if (binding != element.getBindingAt(index)) {
                    element.setBindingAt(index, binding);
                    profile.save();
                    inputControlsView.invalidate();
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        update.run();
        container.addView(view);
    }

    private void loadRangeSpinner(final ControlElement element, Spinner spinner) {
        spinner.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, ControlElement.Range.names()));
        spinner.setSelection(element.getRange().ordinal(), false);
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                element.setRange(ControlElement.Range.values()[position]);
                profile.save();
                inputControlsView.invalidate();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
    }

    private void loadNoteSpinner(final ControlElement element, Spinner spinner) {
        String[] notes = MIDIHandler.getNotes();
        spinner.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, notes));
        AppUtils.setSpinnerSelectionFromValue(spinner, element.getText());
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                element.setText(notes[position]);
                profile.save();
                inputControlsView.invalidate();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
    }

    private void loadIcons(final LinearLayout parent, byte selectedId) {
        byte[] iconIds = new byte[0];
        try {
            String[] filenames = context.getAssets().list("inputcontrols/icons/");
            if (filenames != null) {
                iconIds = new byte[filenames.length];
                for (int i = 0; i < filenames.length; i++) {
                    iconIds[i] = Byte.parseByte(FileUtils.getBasename(filenames[i]));
                }
            }
        }
        catch (IOException e) {}

        Arrays.sort(iconIds);

        int size = (int)UnitUtils.dpToPx(40);
        int margin = (int)UnitUtils.dpToPx(2);
        int padding = (int)UnitUtils.dpToPx(4);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(size, size);
        params.setMargins(margin, 0, margin, 0);

        for (final byte id : iconIds) {
            ImageView imageView = new ImageView(context);
            imageView.setLayoutParams(params);
            imageView.setPadding(padding, padding, padding, padding);
            imageView.setBackgroundResource(R.drawable.icon_background);
            imageView.setTag(id);
            imageView.setSelected(id == selectedId);
            imageView.setOnClickListener((v) -> {
                for (int i = 0; i < parent.getChildCount(); i++) parent.getChildAt(i).setSelected(false);
                imageView.setSelected(true);
            });

            try (InputStream is = context.getAssets().open("inputcontrols/icons/" + id + ".png")) {
                imageView.setImageBitmap(BitmapFactory.decodeStream(is));
            }
            catch (IOException e) {}

            parent.addView(imageView);
        }
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v, context.getResources().getDisplayMetrics()));
    }
}
