package com.winlator.runtime.controls;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;

/**
 * Maps physical controller buttons, sticks and triggers to bindings of a runtime controls
 * profile (keys, gamepad buttons, Action: Pause/Translate). Buttons without a mapping keep
 * going to the game's own controller support.
 */
class ControllerBindingsDialog {
    private static final int THEME = android.R.style.Theme_DeviceDefault_Dialog_Alert;
    private static final float AXIS_PRESS = 0.6f;

    private final Activity activity;
    private final ControlsProfile profile;

    private ControllerBindingsDialog(Activity activity, ControlsProfile profile) {
        this.activity = activity;
        this.profile = profile;
    }

    static void show(Activity activity, ControlsProfile profile) {
        if (profile == null) {
            Toast.makeText(activity, "Select a controls profile first", Toast.LENGTH_SHORT).show();
            return;
        }
        new ControllerBindingsDialog(activity, profile).showList();
    }

    private static final class Entry {
        final ExternalController controller;
        final ExternalControllerBinding binding;

        Entry(ExternalController controller, ExternalControllerBinding binding) {
            this.controller = controller;
            this.binding = binding;
        }
    }

    private void showList() {
        ArrayList<Entry> entries = new ArrayList<>();
        ArrayList<String> labels = new ArrayList<>();
        ArrayList<ExternalController> controllers = profile.loadControllers();
        for (ExternalController controller : controllers) {
            for (int i = 0; i < controller.getControllerBindingCount(); i++) {
                ExternalControllerBinding binding = controller.getControllerBindingAt(i);
                entries.add(new Entry(controller, binding));
                String device = controllers.size() > 1 ? controller.getName() + ": " : "";
                labels.add(device + binding + "  →  " + ElementSettingsDialog.labelOf(binding.getBinding()));
            }
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(activity, THEME)
            .setTitle("Controller buttons (" + profile.getName() + ")")
            .setPositiveButton("Add", (d, w) -> captureInput())
            .setNegativeButton("Close", null);
        if (entries.isEmpty()) builder.setMessage("No buttons mapped. Unmapped buttons go to the game as a normal controller.");
        else builder.setItems(labels.toArray(new String[0]), (d, which) -> editEntry(entries.get(which)));
        builder.show();
    }

    private void editEntry(Entry entry) {
        new AlertDialog.Builder(activity, THEME)
            .setTitle(entry.binding.toString())
            .setItems(new String[]{"Change action", "Remove"}, (d, which) -> {
                if (which == 0) {
                    chooseBinding(entry.binding.getBinding(), binding -> {
                        entry.binding.setBinding(binding);
                        profile.save();
                        showList();
                    });
                }
                else {
                    entry.controller.removeControllerBinding(entry.binding);
                    if (entry.controller.getControllerBindingCount() == 0) profile.removeController(entry.controller);
                    profile.save();
                    showList();
                }
            })
            .setNegativeButton("Back", (d, w) -> showList())
            .show();
    }

    /** waits for a button, D-pad direction, trigger or stick direction on a controller */
    private void captureInput() {
        TextView view = new TextView(activity);
        int pad = (int)(24 * activity.getResources().getDisplayMetrics().density);
        view.setPadding(pad, pad, pad, pad);
        view.setText("Press a button on the controller, or move a stick or trigger.");
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);

        AlertDialog dialog = new AlertDialog.Builder(activity, THEME)
            .setTitle("Add controller button")
            .setView(view)
            .setNegativeButton("Cancel", (d, w) -> showList())
            .create();

        final boolean[] done = {false};
        dialog.setOnKeyListener((d, keyCode, event) -> {
            if (done[0] || !isController(event.getDevice())) return false;
            if (event.getAction() != KeyEvent.ACTION_UP) return true;
            done[0] = true;
            dialog.dismiss();
            onCaptured(event.getDevice(), keyCode);
            return true;
        });
        view.setOnGenericMotionListener((v, event) -> {
            if (done[0] || !isController(event.getDevice()) || event.getAction() != MotionEvent.ACTION_MOVE) return false;
            int keyCode = keyCodeForMotion(event);
            if (keyCode == KeyEvent.KEYCODE_UNKNOWN) return true;
            done[0] = true;
            dialog.dismiss();
            onCaptured(event.getDevice(), keyCode);
            return true;
        });
        dialog.setOnShowListener(d -> view.requestFocus());
        dialog.show();
    }

    private static boolean isController(InputDevice device) {
        return device != null && ExternalController.isGameController(device);
    }

    /** the binding key code of the first axis pushed far enough */
    private static int keyCodeForMotion(MotionEvent event) {
        if (Math.max(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE)) > AXIS_PRESS) {
            return KeyEvent.KEYCODE_BUTTON_L2;
        }
        if (Math.max(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS)) > AXIS_PRESS) {
            return KeyEvent.KEYCODE_BUTTON_R2;
        }
        final int[] axes = {MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y, MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ};
        for (int axis : axes) {
            float value = event.getAxisValue(axis);
            if (Math.abs(value) > AXIS_PRESS) {
                return ExternalControllerBinding.getKeyCodeForAxis(axis, Mathf.sign(value));
            }
        }
        return KeyEvent.KEYCODE_UNKNOWN;
    }

    private void onCaptured(InputDevice device, int keyCode) {
        String id = device.getDescriptor();
        ExternalController existing = profile.getController(id);
        ExternalControllerBinding current = existing != null ? existing.getControllerBinding(keyCode) : null;

        chooseBinding(current != null ? current.getBinding() : Binding.NONE, binding -> {
            ExternalController controller = profile.getController(id);
            if (controller == null) {
                controller = profile.addController(id);
                if (controller == null) {
                    Toast.makeText(activity, "Controller not connected", Toast.LENGTH_SHORT).show();
                    return;
                }
            }
            ExternalControllerBinding controllerBinding = controller.getControllerBinding(keyCode);
            if (controllerBinding == null) {
                controllerBinding = new ExternalControllerBinding();
                controllerBinding.setKeyCode(keyCode);
                controller.addControllerBinding(controllerBinding);
            }
            controllerBinding.setBinding(binding);
            profile.save();
            showList();
        });
    }

    private interface BindingCallback {
        void onBinding(Binding binding);
    }

    private void chooseBinding(Binding current, BindingCallback callback) {
        // the actions first, they are what this is mostly for
        ArrayList<Binding> values = new ArrayList<>();
        values.add(Binding.ACTION_PAUSE);
        values.add(Binding.ACTION_TRANSLATE);
        for (Binding binding : Binding.values()) {
            if (binding != Binding.NONE && binding != Binding.ACTION_PAUSE && binding != Binding.ACTION_TRANSLATE) values.add(binding);
        }
        String[] labels = new String[values.size()];
        int selected = -1;
        for (int i = 0; i < labels.length; i++) {
            labels[i] = ElementSettingsDialog.labelOf(values.get(i));
            if (values.get(i) == current) selected = i;
        }
        new AlertDialog.Builder(activity, THEME)
            .setTitle("Action")
            .setSingleChoiceItems(labels, selected, (d, which) -> {
                d.dismiss();
                callback.onBinding(values.get(which));
            })
            .setNegativeButton("Cancel", (d, w) -> showList())
            .show();
    }
}
