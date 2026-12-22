package com.winlator.runtime.controls;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.SeekBar;
import android.widget.Toast;

import com.winlutus.translator.ScreenTranslatorOverlay;
import com.winlutus.translator.TranslatorConfig;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * On-screen controls for a runtime's game screen: Winlator's input controls, a full
 * keyboard, an editor on top of the game and a menu, all on one layer above the game.
 *
 * Side buttons: menu, controls on/off (edit and keyboard are in the menu). In edit mode: save, undo, cancel;
 * long press an empty spot to add a button, tap a button for its settings, drag to move.
 */
public final class ControlsOverlay {
    private static final String PREFS = "runtime_controls";
    private static final int CORNER_TOP_RIGHT = 0, CORNER_TOP_LEFT = 1, CORNER_BOTTOM_RIGHT = 2, CORNER_BOTTOM_LEFT = 3;
    private static final int MENU_PROFILE = 1000, MENU_NEW = 1001, MENU_DUPLICATE = 1002, MENU_RENAME = 1003,
        MENU_DELETE = 1004, MENU_IMPORT = 1005, MENU_EXPORT = 1006, MENU_OPACITY = 1007, MENU_EXIT = 1008,
        MENU_EDIT = 1010, MENU_KEYBOARD = 1011, MENU_TRANSLATOR = 1012, MENU_TOGGLE_CONTROLS = 1013,
        MENU_SUB_ENGINE = 1020, MENU_SUB_CONTROLS = 1021, MENU_SUB_PROFILE = 1022, MENU_SUB_KEYS = 1023,
        MENU_BACK = 1024, MENU_CONTROLLER = 1025, MENU_AUTO_HIDE = 1026;
    /** the side buttons (menu, show/hide controls) go away after this long without a touch */
    private static final long AUTO_HIDE_MS = 5000;
    private static final String AUTO_HIDE_KEY = "auto_hide";

    /** a menu entry that sends a key, e.g. "Game menu" = Esc */
    public static final class KeyAction {
        final String label;
        final int keyCode;

        public KeyAction(String label, int keyCode) {
            this.label = label;
            this.keyCode = keyCode;
        }
    }

    /** an extra menu entry of the app; checked == null for a plain entry */
    public static final class MenuItem {
        public interface BooleanSupplier {
            boolean get();
        }

        final String label;
        final BooleanSupplier checked;
        final Runnable action;

        public MenuItem(String label, BooleanSupplier checked, Runnable action) {
            this.label = label;
            this.checked = checked;
            this.action = action;
        }
    }

    public static final class Options {
        /** identifies the game for the remembered profile and visibility (the game folder) */
        public String gameKey = "";
        /** optional full game folder path (or display name) used for per-game Screen Translator prompts */
        public String translatorGamePath = "";
        /** profile used the first time a game starts */
        public int defaultProfileId = 0;
        public boolean startHidden = false;
        public boolean hapticFeedback = false;
        /** D-pads send only one direction at a time */
        public boolean fourWayDpad = false;
        public List<KeyAction> menuActions = new ArrayList<>();
        /** the engine's own settings, shown before "Exit game" */
        public List<MenuItem> menuItems = new ArrayList<>();
        /** when set, menuItems go in a submenu with this title (e.g. the engine name) */
        public String menuItemsTitle;
        /** what "Exit game" does; null ends the process (a runtime APK runs one game) */
        public Runnable onExit;
        /** toggles the game's pause, for "Action: Pause" bindings (null = unsupported) */
        public Runnable onPauseAction;
    }

    private final Activity activity;
    private final GameInputTarget target;
    private final Options options;
    private final SharedPreferences prefs;
    private final InputControlsManager manager;
    private final FrameLayout root;
    private final InputControlsView controlsView;
    private final VirtualKeyboardView keyboardView;
    private final LinearLayout toolbar;
    /* the menu opens from here, left of the side buttons, so it covers none of them */
    private final View menuAnchor;
    private final ToolbarButton menuButton, saveButton, undoButton, cancelButton;
    /* shows or hides the on-screen controls; next to the menu button, on the side away from the corner */
    private final ToolbarButton controlsButton;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable autoHide = this::autoHideNow;
    private boolean autoHidden;
    private int fingersDown;
    private int popupsOpen;
    private final ArrayList<String> undoStack = new ArrayList<>();
    private String editStartSnapshot;
    private boolean controlsVisible;
    private int menuCorner = CORNER_TOP_RIGHT;
    private ScreenTranslatorOverlay translatorOverlay;

    private ControlsOverlay(Activity activity, GameInputTarget target, Options options) {
        this.activity = activity;
        this.target = target;
        this.options = options != null ? options : new Options();
        this.prefs = activity.getSharedPreferences(PREFS, Activity.MODE_PRIVATE);
        this.manager = new InputControlsManager(activity);

        root = new FrameLayout(activity) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent ev) {
                onScreenTouch(ev);
                if (translatorOverlay != null) translatorOverlay.onActivityTouch(ev);
                boolean handled = super.dispatchTouchEvent(ev);
                // a touch that misses the controls goes to the game view: its lift never
                // comes here, so count the hide time from the press
                if (ev.getActionMasked() == MotionEvent.ACTION_DOWN && !handled) {
                    fingersDown = 0;
                    scheduleAutoHide();
                }
                return handled;
            }
        };

        controlsView = new InputControlsView(activity);
        controlsView.setInputTarget(target);
        controlsView.setHapticFeedback(this.options.hapticFeedback);
        controlsView.setTranslateActionCallback(this::triggerTranslatorFromControl);
        controlsView.setPauseActionCallback(this.options.onPauseAction);
        controlsView.setOverlayOpacity(prefs.getFloat("opacity", InputControlsView.DEFAULT_OVERLAY_OPACITY));
        controlsView.setEditListener(new InputControlsView.EditListener() {
            @Override
            public void onAddRequested(int x, int y) {
                pushUndo();
                ControlElement element = controlsView.addElement(x, y);
                if (element != null) openSettings(element, false);
            }

            @Override
            public void onElementTapped(ControlElement element) {
                openSettings(element, true);
            }

            @Override
            public void onBeforeChange() {
                pushUndo();
            }
        });
        root.addView(controlsView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        keyboardView = new VirtualKeyboardView(activity);
        keyboardView.setKeySink(target::sendKey);
        keyboardView.setVisibility(View.GONE);
        root.addView(keyboardView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        toolbar = new LinearLayout(activity);
        toolbar.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams toolbarParams = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        toolbarParams.setMargins(0, dp(16), dp(16), 0);
        root.addView(toolbar, toolbarParams);

        menuAnchor = new View(activity);
        menuAnchor.setFocusable(false);
        FrameLayout.LayoutParams anchorParams = new FrameLayout.LayoutParams(1, 1, Gravity.TOP | Gravity.END);
        anchorParams.setMargins(0, dp(16), dp(16) + dp(44) + dp(8), 0);
        root.addView(menuAnchor, anchorParams);

        menuButton = addToolbarButton(ToolbarButton.Icon.MENU, this::showMenu);
        setupMenuButtonDrag();
        controlsButton = addToolbarButton(ToolbarButton.Icon.GAMEPAD, v -> setControlsVisible(!controlsVisible));
        saveButton = addToolbarButton(ToolbarButton.Icon.CHECK, v -> stopEditing(true));
        undoButton = addToolbarButton(ToolbarButton.Icon.UNDO, v -> undo());
        cancelButton = addToolbarButton(ToolbarButton.Icon.CLOSE, v -> stopEditing(false));
        applyMenuCorner(prefs.getInt(key("menu_corner"), CORNER_TOP_RIGHT), false);
        updateToolbar();

        ControlsProfile profile = findProfile(prefs.getInt(key("profile"), this.options.defaultProfileId));
        controlsView.setProfile(profile);
        controlsView.setForceFourWayDpad(this.options.fourWayDpad);
        // not saved here, so the runtime's default applies until the player picks one
        applyControlsVisible(prefs.getBoolean(key(VISIBLE_KEY), !this.options.startHidden));
        scheduleAutoHide();
    }

    /** adds the overlay on top of the activity's content */
    public static ControlsOverlay attach(Activity activity, GameInputTarget target, Options options) {
        ControlsOverlay overlay = new ControlsOverlay(activity, target, options);
        activity.addContentView(overlay.root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return overlay;
    }

    /** physical controller keys mapped by the profile; call from the activity's dispatchKeyEvent */
    public boolean onKeyEvent(KeyEvent event) {
        if (translatorOverlay != null) translatorOverlay.onActivityKeyEvent(event);
        return controlsView.getProfile() != null && !controlsView.isEditMode() && controlsView.onKeyEvent(event);
    }

    /** physical controller sticks mapped by the profile; call from dispatchGenericMotionEvent */
    public boolean onGenericMotionEvent(MotionEvent event) {
        return controlsView.getProfile() != null && controlsView.onControllerMotionEvent(event);
    }

    public void release() {
        handler.removeCallbacks(autoHide);
        if (translatorOverlay != null) {
            translatorOverlay.release();
            translatorOverlay = null;
        }
        target.release();
    }

    /** renamed from "visible", which was also saved at every start: old values are dropped */
    private static final String VISIBLE_KEY = "controls_visible";

    private String key(String name) {
        return Integer.toHexString(options.gameKey.hashCode()) + "/" + name;
    }

    private ControlsProfile findProfile(int id) {
        ArrayList<ControlsProfile> profiles = manager.getProfiles();
        for (ControlsProfile profile : profiles) if (profile.id == id) return profile;
        return profiles.isEmpty() ? null : profiles.get(0);
    }

    private ToolbarButton addToolbarButton(ToolbarButton.Icon icon, View.OnClickListener listener) {
        ToolbarButton button = new ToolbarButton(activity, icon);
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(44), dp(44));
        params.bottomMargin = dp(12);
        toolbar.addView(button, params);
        return button;
    }

    private void updateToolbar() {
        boolean editing = controlsView.isEditMode();
        menuButton.setVisibility(editing ? View.GONE : View.VISIBLE);
        controlsButton.setVisibility(editing ? View.GONE : View.VISIBLE);
        controlsButton.setIcon(controlsVisible ? ToolbarButton.Icon.GAMEPAD : ToolbarButton.Icon.GAMEPAD_OFF);
        saveButton.setVisibility(editing ? View.VISIBLE : View.GONE);
        undoButton.setVisibility(editing ? View.VISIBLE : View.GONE);
        cancelButton.setVisibility(editing ? View.VISIBLE : View.GONE);
        undoButton.setBadge(String.valueOf(undoStack.size()));
    }

    private void setControlsVisible(boolean visible) {
        applyControlsVisible(visible);
        prefs.edit().putBoolean(key(VISIBLE_KEY), visible).apply();
    }

    private void applyControlsVisible(boolean visible) {
        controlsVisible = visible;
        controlsView.setShowTouchscreenControls(visible);
        controlsView.invalidate();
        updateToolbar();
    }

    // ---- auto-hide ----

    private boolean isAutoHideEnabled() {
        return prefs.getBoolean(AUTO_HIDE_KEY, true);
    }

    /** any touch on the screen brings the buttons back; gamepads don't come this way */
    private void onScreenTouch(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                fingersDown = 1;
                handler.removeCallbacks(autoHide);
                if (autoHidden) setAutoHidden(false);
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                fingersDown++;
                break;
            case MotionEvent.ACTION_POINTER_UP:
                fingersDown = Math.max(1, fingersDown - 1);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                fingersDown = 0;
                scheduleAutoHide();
                break;
        }
    }

    private void scheduleAutoHide() {
        handler.removeCallbacks(autoHide);
        if (isAutoHideEnabled() && !controlsView.isEditMode()) handler.postDelayed(autoHide, AUTO_HIDE_MS);
    }

    private void autoHideNow() {
        // a held button, an open menu or the editor keep them; the next touch end tries again
        if (fingersDown > 0 || popupsOpen > 0 || controlsView.isEditMode() || !isAutoHideEnabled()) return;
        setAutoHidden(true);
    }

    /** only the side buttons; the on-screen controls stay as they are */
    private void setAutoHidden(boolean hidden) {
        autoHidden = hidden;
        toolbar.setVisibility(hidden ? View.INVISIBLE : View.VISIBLE);
    }

    private void toggleKeyboard() {
        boolean show = keyboardView.getVisibility() != View.VISIBLE;
        if (!show) keyboardView.releaseLockedModifiers();
        keyboardView.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    // ---- editing ----

    private void startEditing() {
        ControlsProfile profile = controlsView.getProfile();
        if (profile == null) {
            profile = manager.createProfile("My controls");
            controlsView.setProfile(profile);
            prefs.edit().putInt(key("profile"), profile.id).apply();
        }
        if (!profile.isElementsLoaded()) profile.loadElements(controlsView);
        keyboardView.releaseLockedModifiers();
        keyboardView.setVisibility(View.GONE);
        if (!controlsVisible) setControlsVisible(true);
        editStartSnapshot = profile.elementsToJSON().toString();
        undoStack.clear();
        controlsView.setEditMode(true);
        handler.removeCallbacks(autoHide);
        if (autoHidden) setAutoHidden(false);
        controlsView.invalidate();
        updateToolbar();
        Toast.makeText(activity, "Long press to add a button, tap a button to change it, drag to move", Toast.LENGTH_LONG).show();
    }

    private void stopEditing(boolean save) {
        ControlsProfile profile = controlsView.getProfile();
        if (profile != null) {
            if (save) profile.save();
            else if (editStartSnapshot != null) restore(editStartSnapshot);
        }
        controlsView.selectNone();
        controlsView.setEditMode(false);
        undoStack.clear();
        editStartSnapshot = null;
        controlsView.invalidate();
        updateToolbar();
        scheduleAutoHide();
    }

    private void pushUndo() {
        ControlsProfile profile = controlsView.getProfile();
        if (profile == null) return;
        undoStack.add(profile.elementsToJSON().toString());
        if (undoStack.size() > 50) undoStack.remove(0);
        updateToolbar();
    }

    private void undo() {
        if (undoStack.isEmpty()) return;
        restore(undoStack.remove(undoStack.size() - 1));
        controlsView.selectNone();
        updateToolbar();
    }

    private void restore(String snapshot) {
        ControlsProfile profile = controlsView.getProfile();
        if (profile == null) return;
        try {
            profile.loadElements(controlsView, new JSONArray(snapshot));
        }
        catch (JSONException e) {}
        controlsView.invalidate();
    }

    private void openSettings(ControlElement element, boolean snapshotOnChange) {
        final String before = controlsView.getProfile().elementsToJSON().toString();
        final boolean[] pushed = {!snapshotOnChange};
        new ElementSettingsDialog(activity, controlsView, element, new ElementSettingsDialog.Listener() {
            @Override
            public void onChanged() {
                if (!pushed[0]) {
                    pushed[0] = true;
                    undoStack.add(before);
                    updateToolbar();
                }
            }

            @Override
            public void onCopy(ControlElement source) {
                pushUndo();
                controlsView.duplicateElement(source);
            }

            @Override
            public void onDelete(ControlElement target) {
                pushUndo();
                controlsView.removeElement(target);
            }
        }).show();
    }

    private void setupMenuButtonDrag() {
        final float[] drag = new float[5]; // downRawX, downRawY, startTx, startTy, moved
        final int slop = dp(10);
        menuButton.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    drag[0] = ev.getRawX();
                    drag[1] = ev.getRawY();
                    drag[2] = toolbar.getTranslationX();
                    drag[3] = toolbar.getTranslationY();
                    drag[4] = 0f;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = ev.getRawX() - drag[0];
                    float dy = ev.getRawY() - drag[1];
                    if (drag[4] == 0f && Math.hypot(dx, dy) > slop) {
                        drag[4] = 1f;
                    }
                    if (drag[4] != 0f) {
                        toolbar.setTranslationX(drag[2] + dx);
                        toolbar.setTranslationY(drag[3] + dy);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (drag[4] == 0f) {
                        v.performClick();
                    } else {
                        int rw = root.getWidth();
                        int rh = root.getHeight();
                        float cx = toolbar.getX() + toolbar.getWidth() * 0.5f;
                        float cy = toolbar.getY() + toolbar.getHeight() * 0.5f;
                        boolean right = rw <= 0 || cx >= rw * 0.5f;
                        boolean bottom = rh > 0 && cy >= rh * 0.5f;
                        int corner = bottom
                            ? (right ? CORNER_BOTTOM_RIGHT : CORNER_BOTTOM_LEFT)
                            : (right ? CORNER_TOP_RIGHT : CORNER_TOP_LEFT);
                        toolbar.setTranslationX(0f);
                        toolbar.setTranslationY(0f);
                        applyMenuCorner(corner, true);
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    toolbar.setTranslationX(0f);
                    toolbar.setTranslationY(0f);
                    return true;
            }
            return false;
        });
    }

    private void applyMenuCorner(int corner, boolean persist) {
        if (corner < CORNER_TOP_RIGHT || corner > CORNER_BOTTOM_LEFT) corner = CORNER_TOP_RIGHT;
        menuCorner = corner;
        boolean right = (corner == CORNER_TOP_RIGHT || corner == CORNER_BOTTOM_RIGHT);
        boolean bottom = (corner == CORNER_BOTTOM_RIGHT || corner == CORNER_BOTTOM_LEFT);
        int grav = (bottom ? Gravity.BOTTOM : Gravity.TOP) | (right ? Gravity.END : Gravity.START);

        FrameLayout.LayoutParams tp = (FrameLayout.LayoutParams) toolbar.getLayoutParams();
        tp.gravity = grav;
        tp.setMargins(right ? 0 : dp(16), bottom ? 0 : dp(16), right ? dp(16) : 0, bottom ? dp(16) : 0);
        toolbar.setLayoutParams(tp);
        // the show/hide button sits below the menu button in a top corner, above it in a bottom one
        ViewGroup.LayoutParams cp = controlsButton.getLayoutParams();
        toolbar.removeView(controlsButton);
        toolbar.addView(controlsButton, bottom ? 0 : toolbar.indexOfChild(menuButton) + 1, cp);

        int anchorOff = dp(16) + dp(44) + dp(8);
        FrameLayout.LayoutParams ap = (FrameLayout.LayoutParams) menuAnchor.getLayoutParams();
        ap.gravity = grav;
        ap.setMargins(right ? 0 : anchorOff, bottom ? 0 : dp(16), right ? anchorOff : 0, bottom ? dp(16) : 0);
        menuAnchor.setLayoutParams(ap);

        if (translatorOverlay != null) {
            translatorOverlay.setMenuCorner(corner);
        }
        if (persist) {
            prefs.edit().putInt(key("menu_corner"), corner).apply();
        }
    }

    // ---- menu ----

    private PopupMenu createAnchoredPopup() {
        boolean right = (menuCorner == CORNER_TOP_RIGHT || menuCorner == CORNER_BOTTOM_RIGHT);
        PopupMenu popup = new PopupMenu(activity, menuAnchor, right ? Gravity.END : Gravity.START);
        // no fading while a menu is open
        popupsOpen++;
        handler.removeCallbacks(autoHide);
        popup.setOnDismissListener(menu -> {
            popupsOpen = Math.max(0, popupsOpen - 1);
            scheduleAutoHide();
        });
        return popup;
    }

    private void showMenu(View anchor) {
        PopupMenu popup = createAnchoredPopup();
        Menu menu = popup.getMenu();

        // 1. Engine menu first
        if (options.menuItemsTitle != null && !options.menuItems.isEmpty()) {
            menu.add(5, MENU_SUB_ENGINE, 0, options.menuItemsTitle + " ›");
        }
        else {
            for (int i = 0; i < options.menuItems.size(); i++) {
                MenuItem item = options.menuItems.get(i);
                android.view.MenuItem added = menu.add(4, i, 0, item.label);
                if (item.checked != null) added.setCheckable(true).setChecked(item.checked.get());
            }
        }

        // 2. Screen Translator right after engine menu
        if (TranslatorConfig.isEnabledFast()) {
            boolean trVisible = translatorOverlay != null && translatorOverlay.isVisible();
            menu.add(2, MENU_TRANSLATOR, 1, trVisible ? "Hide translator" : "Screen Translator");
        }

        // 3. Controls group
        menu.add(2, MENU_SUB_CONTROLS, 2, "Controls ›");

        // 4. Profile group
        menu.add(1, MENU_SUB_PROFILE, 3, "Profile ›");

        // 5. Keyboard, Game keys, Exit game
        menu.add(2, MENU_KEYBOARD, 4, keyboardView.getVisibility() == View.VISIBLE ? "Hide keyboard" : "Show keyboard");
        if (!options.menuActions.isEmpty()) {
            menu.add(3, MENU_SUB_KEYS, 5, "Game keys ›");
        }
        menu.add(2, MENU_EXIT, 6, "Exit game");

        popup.setOnMenuItemClickListener(this::handleMenuItem);
        popup.show();
    }

    private void showSubMenu(int subMenuId) {
        PopupMenu popup = createAnchoredPopup();
        Menu menu = popup.getMenu();
        ControlsProfile current = controlsView.getProfile();
        menu.add(2, MENU_BACK, 0, "‹ Back");

        if (subMenuId == MENU_SUB_ENGINE) {
            for (int i = 0; i < options.menuItems.size(); i++) {
                MenuItem item = options.menuItems.get(i);
                android.view.MenuItem added = menu.add(4, i, i + 1, item.label);
                if (item.checked != null) added.setCheckable(true).setChecked(item.checked.get());
            }
        }
        else if (subMenuId == MENU_SUB_CONTROLS) {
            menu.add(2, MENU_TOGGLE_CONTROLS, 1, controlsVisible ? "Hide controls" : "Show controls");
            menu.add(2, MENU_EDIT, 2, "Edit controls");
            menu.add(2, MENU_OPACITY, 3, "Controls opacity...");
            menu.add(2, MENU_CONTROLLER, 4, "Controller buttons...");
            menu.add(2, MENU_AUTO_HIDE, 5, "Auto-hide after 5 s").setCheckable(true).setChecked(isAutoHideEnabled());
        }
        else if (subMenuId == MENU_SUB_PROFILE) {
            menu.add(1, MENU_PROFILE, 1, "Profile: " + (current != null ? current.getName() : "none") + "...");
            menu.add(1, MENU_NEW, 2, "New profile");
            menu.add(1, MENU_DUPLICATE, 3, "Duplicate");
            menu.add(1, MENU_RENAME, 4, "Rename");
            menu.add(1, MENU_DELETE, 5, "Delete");
            menu.add(1, MENU_IMPORT, 6, "Import...");
            menu.add(1, MENU_EXPORT, 7, "Export");
        }
        else if (subMenuId == MENU_SUB_KEYS) {
            for (int i = 0; i < options.menuActions.size(); i++) {
                menu.add(0, i, i + 1, options.menuActions.get(i).label);
            }
        }

        popup.setOnMenuItemClickListener(this::handleMenuItem);
        popup.show();
    }

    private boolean handleMenuItem(android.view.MenuItem item) {
        ControlsProfile current = controlsView.getProfile();
        int id = item.getItemId();
        if (id == MENU_BACK) {
            menuAnchor.post(() -> showMenu(menuAnchor));
            return true;
        }
        if (id == MENU_SUB_ENGINE || id == MENU_SUB_CONTROLS || id == MENU_SUB_PROFILE || id == MENU_SUB_KEYS) {
            menuAnchor.post(() -> showSubMenu(id));
            return true;
        }
        if (item.getGroupId() == 4 && id < options.menuItems.size()) {
            options.menuItems.get(id).action.run();
            return true;
        }
        if (item.getGroupId() == 0 && id < options.menuActions.size()) {
            target.tapKey(options.menuActions.get(id).keyCode);
            return true;
        }
        switch (id) {
            case MENU_TOGGLE_CONTROLS: setControlsVisible(!controlsVisible); return true;
            case MENU_EDIT: startEditing(); return true;
            case MENU_KEYBOARD: toggleKeyboard(); return true;
            case MENU_TRANSLATOR: {
                ensureTranslatorOverlay();
                if (translatorOverlay != null) translatorOverlay.toggle();
                return true;
            }
            case MENU_PROFILE: chooseProfile(); return true;
            case MENU_NEW: askName("New profile", "My controls", name -> selectProfile(manager.createProfile(name))); return true;
            case MENU_DUPLICATE: {
                if (current != null) {
                    current.save();
                    selectProfile(manager.duplicateProfile(current));
                }
                return true;
            }
            case MENU_RENAME: {
                if (current != null) askName("Rename profile", current.getName(), name -> {
                    current.setName(name);
                    current.save();
                });
                return true;
            }
            case MENU_DELETE: deleteProfile(); return true;
            case MENU_IMPORT: importProfile(); return true;
            case MENU_EXPORT: {
                if (current != null) {
                    current.save();
                    File file = manager.exportProfile(current);
                    Toast.makeText(activity, file != null ? "Saved to " + file.getPath() : "Export failed", Toast.LENGTH_LONG).show();
                }
                return true;
            }
            case MENU_OPACITY: chooseOpacity(); return true;
            case MENU_CONTROLLER: ControllerBindingsDialog.show(activity, controlsView.getProfile()); return true;
            case MENU_AUTO_HIDE: {
                boolean enabled = !isAutoHideEnabled();
                prefs.edit().putBoolean(AUTO_HIDE_KEY, enabled).apply();
                if (!enabled && autoHidden) setAutoHidden(false);
                scheduleAutoHide();
                Toast.makeText(activity, enabled ? "Buttons hide after 5 s without a touch" : "Buttons stay on screen", Toast.LENGTH_SHORT).show();
                return true;
            }
            case MENU_EXIT:
                if (options.onExit != null) {
                    options.onExit.run();
                    return true;
                }
                activity.finishAffinity();
                System.exit(0);
                return true;
        }
        return false;
    }

    private void ensureTranslatorOverlay() {
        if (translatorOverlay != null) return;
        View captureTarget = ScreenTranslatorOverlay.findCaptureTarget(activity);
        if (captureTarget == null) return;
        String gk = "";
        if (options != null) {
            if (options.translatorGamePath != null && !options.translatorGamePath.isEmpty()) {
                gk = options.translatorGamePath;
            }
            else if (options.gameKey != null) {
                gk = options.gameKey;
            }
        }
        translatorOverlay = ScreenTranslatorOverlay.create(activity, captureTarget, gk);
        translatorOverlay.setMenuCorner(menuCorner);
    }

    private void triggerTranslatorFromControl() {
        if (!TranslatorConfig.isEnabledFast()) {
            Toast.makeText(activity, "Enable Screen Translator in settings first", Toast.LENGTH_SHORT).show();
            return;
        }
        ensureTranslatorOverlay();
        if (translatorOverlay != null) translatorOverlay.triggerTranslateAction();
    }

    private void selectProfile(ControlsProfile profile) {
        if (profile == null) return;
        controlsView.setProfile(profile);
        prefs.edit().putInt(key("profile"), profile.id).apply();
        if (!controlsVisible) setControlsVisible(true);
        controlsView.invalidate();
    }

    private void chooseProfile() {
        ArrayList<ControlsProfile> profiles = manager.getProfiles();
        if (profiles.isEmpty()) return;
        String[] names = new String[profiles.size()];
        int selected = -1;
        ControlsProfile current = controlsView.getProfile();
        for (int i = 0; i < names.length; i++) {
            names[i] = profiles.get(i).getName();
            if (current != null && profiles.get(i).id == current.id) selected = i;
        }
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Controls profile")
            .setSingleChoiceItems(names, selected, (d, which) -> {
                selectProfile(profiles.get(which));
                d.dismiss();
            })
            .show();
    }

    private void deleteProfile() {
        ControlsProfile current = controlsView.getProfile();
        if (current == null) return;
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setMessage("Delete profile \"" + current.getName() + "\"?")
            .setPositiveButton("OK", (d, w) -> {
                manager.removeProfile(current);
                ArrayList<ControlsProfile> profiles = manager.getProfiles();
                controlsView.setProfile(profiles.isEmpty() ? null : profiles.get(0));
                if (controlsView.getProfile() != null) prefs.edit().putInt(key("profile"), controlsView.getProfile().id).apply();
                controlsView.invalidate();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    /* WinLutus exports to Winlutus/profiles too, so its profiles show up here */
    private void importProfile() {
        File dir = new File(Environment.getExternalStorageDirectory(), "Winlutus/profiles");
        File[] files = dir.listFiles((d, name) -> name.toLowerCase().endsWith(".icp"));
        if (files == null || files.length == 0) {
            Toast.makeText(activity, "No .icp files in " + dir.getPath(), Toast.LENGTH_LONG).show();
            return;
        }
        Arrays.sort(files);
        String[] names = new String[files.length];
        for (int i = 0; i < files.length; i++) names[i] = files[i].getName();
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Import profile")
            .setItems(names, (d, which) -> {
                ControlsProfile profile = manager.importProfile(files[which]);
                if (profile != null) selectProfile(profile);
                else Toast.makeText(activity, "Not a controls profile", Toast.LENGTH_LONG).show();
            })
            .show();
    }

    private void chooseOpacity() {
        ContextThemeWrapper themed = new ContextThemeWrapper(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        SeekBar bar = new SeekBar(themed);
        bar.setMax(100);
        bar.setProgress(Math.round(controlsView.getOverlayOpacity() * 100));
        bar.setPadding(dp(24), dp(24), dp(24), dp(24));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                controlsView.setOverlayOpacity(Math.max(0.05f, progress / 100f));
                controlsView.invalidate();
            }
            public void onStartTrackingTouch(SeekBar seekBar) {}
            public void onStopTrackingTouch(SeekBar seekBar) {
                prefs.edit().putFloat("opacity", controlsView.getOverlayOpacity()).apply();
            }
        });
        new AlertDialog.Builder(themed, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Controls opacity").setView(bar).setPositiveButton("OK", null).show();
    }

    private interface NameCallback {
        void onName(String name);
    }

    private void askName(String title, String initial, NameCallback callback) {
        ContextThemeWrapper themed = new ContextThemeWrapper(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        EditText input = new EditText(themed);
        input.setSingleLine(true);
        input.setText(initial);
        input.selectAll();
        new AlertDialog.Builder(themed, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("OK", (d, w) -> {
                String name = input.getText().toString().trim();
                if (!name.isEmpty()) callback.onName(name);
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, activity.getResources().getDisplayMetrics()));
    }
}
