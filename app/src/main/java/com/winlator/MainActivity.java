package com.winlator;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;

import androidx.annotation.IntRange;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.preference.PreferenceManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.navigation.NavigationView;
import com.winlator.contentdialog.AboutDialog;
import com.winlator.core.AppUtils;
import com.winlator.core.Callback;
import com.winlator.core.LocaleHelper;
import com.winlator.core.PreloaderDialog;
import com.winlator.mkxp.MkxpRtpManager;
import com.winlator.xenvironment.RootFSInstaller;

public class MainActivity extends AppCompatActivity implements NavigationView.OnNavigationItemSelectedListener {
    public static final boolean DEBUG_MODE = false; // FIXME change to false
    public static final @IntRange(from = 1, to = 19) byte CONTAINER_PATTERN_COMPRESSION_LEVEL = 3;
    public static final byte PERMISSION_WRITE_EXTERNAL_STORAGE_REQUEST_CODE = 1;
    public static final byte PERMISSION_MANAGE_EXTERNAL_STORAGE_REQUEST_CODE = 5;
    public static final byte OPEN_FILE_REQUEST_CODE = 2;
    public static final byte EDIT_INPUT_CONTROLS_REQUEST_CODE = 3;
    public static final byte OPEN_DIRECTORY_REQUEST_CODE = 4;
    public static final byte CREATE_FILE_REQUEST_CODE = 6;
    private DrawerLayout drawerLayout;
    public final PreloaderDialog preloaderDialog = new PreloaderDialog(this);
    private String filesStartPath;
    private boolean editInputControls = false;
    private int selectedProfileId;
    private Callback<Uri> openFileCallback;
    private Callback<Uri> createFileCallback;
    private SharedPreferences preferences;
    private Fragment currentFragment;
    private int lastStickDirection = KeyEvent.KEYCODE_UNKNOWN;
    private long lastStickMoveTime = 0L;
    private static final float STICK_DEADZONE = 0.55f;
    private static final long STICK_REPEAT_MS = 170L;
    private static final int[] MAIN_NAV_ITEMS = {
        R.id.menu_item_shortcuts,
        R.id.menu_item_containers,
        R.id.menu_item_files,
        R.id.menu_item_settings
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        AppUtils.setActivityTheme(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.main_activity);

        drawerLayout = findViewById(R.id.DrawerLayout);
        NavigationView navigationView = findViewById(R.id.NavigationView);
        navigationView.setNavigationItemSelectedListener(this);
        centerNavigationMenuItems(navigationView);
        View btAbout = findViewById(R.id.BTAbout);
        if (btAbout != null) {
            btAbout.setOnClickListener((v) -> {
                drawerLayout.closeDrawer(GravityCompat.START);
                (new AboutDialog(this)).show();
            });
        }

        androidx.appcompat.widget.Toolbar toolbar = findViewById(R.id.Toolbar);
        if (toolbar.getOverflowIcon() != null) {
            toolbar.getOverflowIcon().setTint(Color.WHITE);
        }
        setSupportActionBar(toolbar);
        ActionBar actionBar = getSupportActionBar();
        actionBar.setDisplayHomeAsUpEnabled(true);

        preferences = PreferenceManager.getDefaultSharedPreferences(this);

        Intent intent = getIntent();
        editInputControls = intent.getBooleanExtra("edit_input_controls", false);
        if (editInputControls) {
            selectedProfileId = intent.getIntExtra("selected_profile_id", 0);
            actionBar.setHomeAsUpIndicator(R.drawable.icon_action_bar_back);
            onNavigationItemSelected(navigationView.getMenu().findItem(R.id.menu_item_input_controls));
            navigationView.setCheckedItem(R.id.menu_item_input_controls);
        }
        else {
            boolean showShortcutsFirst = preferences.getBoolean("show_shortcuts_first", false);
            int selectedMenuItemId = intent.getIntExtra("selected_menu_item_id", 0);
            int menuItemId = selectedMenuItemId > 0 ? selectedMenuItemId : (showShortcutsFirst ? R.id.menu_item_shortcuts : R.id.menu_item_containers);
            if (menuItemId == R.id.menu_item_files) filesStartPath = intent.getStringExtra("start_path");

            actionBar.setHomeAsUpIndicator(R.drawable.icon_action_bar_menu);
            onNavigationItemSelected(navigationView.getMenu().findItem(menuItemId));
            navigationView.setCheckedItem(menuItemId);
            if (!requestAppPermissions()) {
                if (com.winlator.core.WinlutusConfigStore.restoreOrBackup(this)) {
                    AppUtils.restartActivity(this);
                    return;
                }
                MkxpRtpManager.ensureExternalRtpDir();
                RootFSInstaller.installIfNeeded(this);
            }

            int containerId = intent.getIntExtra("container_id", 0);
            String startPath = intent.getStringExtra("start_path");
            if (containerId > 0 && startPath != null) {
                showFragment(new ContainerFileManagerFragment(containerId, startPath));
            }
        }
    }

    @Override
    protected void onDestroy() {
        preloaderDialog.close();
        super.onDestroy();
    }

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.setSystemLocale(newBase));
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_WRITE_EXTERNAL_STORAGE_REQUEST_CODE) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (com.winlator.core.WinlutusConfigStore.restoreOrBackup(this)) {
                    AppUtils.restartActivity(this);
                    return;
                }
                MkxpRtpManager.ensureExternalRtpDir();
                RootFSInstaller.installIfNeeded(this);
            }
            else finish();
        }
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PERMISSION_MANAGE_EXTERNAL_STORAGE_REQUEST_CODE) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (Environment.isExternalStorageManager()) {
                    if (com.winlator.core.WinlutusConfigStore.restoreOrBackup(this)) {
                        AppUtils.restartActivity(this);
                        return;
                    }
                    MkxpRtpManager.ensureExternalRtpDir();
                    RootFSInstaller.installIfNeeded(this);
                }
                else finish();
            }
        }
        else if (requestCode == MainActivity.OPEN_FILE_REQUEST_CODE && resultCode == Activity.RESULT_OK) {
            if (openFileCallback != null) {
                openFileCallback.call(data.getData());
                openFileCallback = null;
            }
        }
        else if (requestCode == MainActivity.CREATE_FILE_REQUEST_CODE && resultCode == Activity.RESULT_OK) {
            if (createFileCallback != null) {
                createFileCallback.call(data.getData());
                createFileCallback = null;
            }
        }
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if ((newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE ||
            newConfig.orientation == Configuration.ORIENTATION_PORTRAIT) && currentFragment instanceof BaseFileManagerFragment) {
            ((BaseFileManagerFragment)currentFragment).onOrientationChanged();
        }
    }

    @Override
    public void onBackPressed() {
        Fragment patchFrag = getSupportFragmentManager().findFragmentByTag("krkr_patch");
        if (patchFrag instanceof com.winlator.krkr2.KrkrPatchFragment && patchFrag.isVisible()) {
            if (((com.winlator.krkr2.KrkrPatchFragment) patchFrag).onBackPressed()) return;
            getSupportFragmentManager().popBackStack();
            return;
        }
        if (currentFragment != null && currentFragment.isVisible()) {
            if (currentFragment instanceof BaseFileManagerFragment) {
                BaseFileManagerFragment fileManagerFragment = (BaseFileManagerFragment)currentFragment;
                if (fileManagerFragment.onBackPressed()) return;
            }
            else if (currentFragment instanceof ContainersFragment) {
                finish();
            }
        }

        showFragment(new ContainersFragment());
    }

    public void setOpenFileCallback(Callback<Uri> openFileCallback) {
        this.openFileCallback = openFileCallback;
    }

    public void setCreateFileCallback(Callback<Uri> createFileCallback) {
        this.createFileCallback = createFileCallback;
    }

    private boolean requestAppPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivityForResult(intent, PERMISSION_MANAGE_EXTERNAL_STORAGE_REQUEST_CODE);
                return true;
            }
            return false;
        }
        else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) return false;

            String[] permissions = new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE};
            ActivityCompat.requestPermissions(this, permissions, PERMISSION_WRITE_EXTERNAL_STORAGE_REQUEST_CODE);
            return true;
        }
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem menuItem) {
        int itemId = menuItem.getItemId();
        if (itemId != android.R.id.home) {
            return super.onOptionsItemSelected(menuItem);
        }
        else {
            if (editInputControls) {
                setResult(RESULT_OK);
                finish();
            }
            else {
                Fragment patchFrag = getSupportFragmentManager().findFragmentByTag("krkr_patch");
                if (patchFrag != null && patchFrag.isVisible()) {
                    getSupportFragmentManager().popBackStack();
                    return true;
                }
                if (currentFragment instanceof BaseFileManagerFragment) {
                    BaseFileManagerFragment fileManagerFragment = (BaseFileManagerFragment)currentFragment;
                    if (fileManagerFragment.onOptionsMenuClicked()) return true;
                }
                drawerLayout.openDrawer(GravityCompat.START);
            }
            return true;
        }
    }

    @Override
    public boolean onNavigationItemSelected(@NonNull MenuItem item) {
        FragmentManager fragmentManager = getSupportFragmentManager();
        if (fragmentManager.getBackStackEntryCount() > 0) {
            fragmentManager.popBackStack(null, FragmentManager.POP_BACK_STACK_INCLUSIVE);
        }

        int itemId = item.getItemId();
        if (itemId == R.id.menu_item_shortcuts) {
            preferences.edit().putBoolean("show_shortcuts_first", true).apply();
            showFragment(new GamesFragment());
        } else if (itemId == R.id.menu_item_files) {
            showFragment(FilesFragment.newInstance(filesStartPath));
            filesStartPath = null;
        } else if (itemId == R.id.menu_item_containers) {
            preferences.edit().putBoolean("show_shortcuts_first", false).apply();
            showFragment(new ContainersFragment());
        } else if (itemId == R.id.menu_item_input_controls) {
            showFragment(new InputControlsFragment(selectedProfileId));
        } else if (itemId == R.id.menu_item_translator) {
            showFragment(new TranslatorFragment());
        } else if (itemId == R.id.menu_item_settings) {
            showFragment(new SettingsFragment());
        }
        return true;
    }

    /** From the File Manager: switch to Games and scan a folder (containerId 0 = native games). */
    public void showGamesScan(String path, int containerId) {
        showFragment(GamesFragment.newScan(path, containerId));
        NavigationView navigationView = findViewById(R.id.NavigationView);
        navigationView.setCheckedItem(R.id.menu_item_shortcuts);
    }

    /** Opens the fullscreen KiriKiri2 patch browser over the current fragment without recreating it. */
    public void openKrkrPatchFragment(com.winlator.krkr2.KrkrGame game) {
        if (game == null) return;
        FragmentManager fragmentManager = getSupportFragmentManager();
        androidx.fragment.app.FragmentTransaction tx = fragmentManager.beginTransaction();
        if (currentFragment != null) tx.hide(currentFragment);
        tx.add(R.id.FLFragmentContainer, com.winlator.krkr2.KrkrPatchFragment.newInstance(game), "krkr_patch")
            .addToBackStack("krkr_patch")
            .commit();
        drawerLayout.closeDrawer(GravityCompat.START);
    }

    public void showFragment(Fragment fragment) {
        FragmentManager fragmentManager = getSupportFragmentManager();
        fragmentManager.beginTransaction()
            .replace(R.id.FLFragmentContainer, fragment)
            .commit();

        drawerLayout.closeDrawer(GravityCompat.START);
        currentFragment = fragment;
    }

    /** Vertically centers the main drawer menu items inside the NavigationView space below the header. */
    private void centerNavigationMenuItems(final NavigationView navigationView) {
        RecyclerView menuList = null;
        for (int i = 0; i < navigationView.getChildCount(); i++) {
            View child = navigationView.getChildAt(i);
            if (child instanceof RecyclerView) {
                menuList = (RecyclerView) child;
                break;
            }
        }
        if (menuList == null) return;
        final RecyclerView rv = menuList;
        rv.setClipToPadding(false);
        rv.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int availHeight = rv.getHeight();
            RecyclerView.Adapter<?> adapter = rv.getAdapter();
            if (availHeight <= 0 || adapter == null || rv.getChildCount() == 0) return;
            int desiredTop = 0;
            if (rv.getChildCount() >= adapter.getItemCount()) {
                int contentHeight = 0;
                for (int i = 0; i < rv.getChildCount(); i++) {
                    contentHeight += rv.getChildAt(i).getHeight();
                }
                desiredTop = Math.max(0, (availHeight - contentHeight) / 2);
            }
            if (Math.abs(rv.getPaddingTop() - desiredTop) > 2) {
                final int padTop = desiredTop;
                rv.post(() -> rv.setPadding(rv.getPaddingLeft(), padTop, rv.getPaddingRight(), rv.getPaddingBottom()));
            }
        });
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        int source = ev.getSource();
        if ((source & InputDevice.SOURCE_CLASS_POINTER) == 0
                && ev.getActionMasked() == MotionEvent.ACTION_MOVE) {
            float hx = ev.getAxisValue(MotionEvent.AXIS_HAT_X);
            float hy = ev.getAxisValue(MotionEvent.AXIS_HAT_Y);
            float lx = ev.getAxisValue(MotionEvent.AXIS_X);
            float ly = ev.getAxisValue(MotionEvent.AXIS_Y);
            float x = Math.abs(hx) > Math.abs(lx) ? hx : lx;
            float y = Math.abs(hy) > Math.abs(ly) ? hy : ly;

            int dir = KeyEvent.KEYCODE_UNKNOWN;
            if (Math.abs(x) >= STICK_DEADZONE || Math.abs(y) >= STICK_DEADZONE) {
                if (Math.abs(x) > Math.abs(y)) {
                    dir = x < 0 ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT;
                }
                else {
                    dir = y < 0 ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN;
                }
            }

            if (dir == KeyEvent.KEYCODE_UNKNOWN) {
                lastStickDirection = KeyEvent.KEYCODE_UNKNOWN;
                return super.dispatchGenericMotionEvent(ev);
            }

            long now = SystemClock.uptimeMillis();
            if (dir != lastStickDirection || (now - lastStickMoveTime) >= STICK_REPEAT_MS) {
                lastStickDirection = dir;
                lastStickMoveTime = now;
                int devId = ev.getDeviceId();
                dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, dir, 0, 0, devId, 0, 0, InputDevice.SOURCE_DPAD));
                dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, dir, 0, 0, devId, 0, 0, InputDevice.SOURCE_DPAD));
            }
            return true;
        }
        return super.dispatchGenericMotionEvent(ev);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        int action = event.getAction();
        View focused = getCurrentFocus();
        boolean editingText = focused instanceof EditText;

        // Gamepad Start toggles the main navigation drawer.
        if (keyCode == KeyEvent.KEYCODE_BUTTON_START) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && drawerLayout != null) {
                if (drawerLayout.isDrawerOpen(GravityCompat.START)) {
                    drawerLayout.closeDrawer(GravityCompat.START);
                    ensureInitialFocus();
                }
                else {
                    drawerLayout.openDrawer(GravityCompat.START);
                    NavigationView nav = findViewById(R.id.NavigationView);
                    if (nav != null) nav.post(nav::requestFocus);
                }
            }
            return true;
        }

        // L1 / R1 and PageUp / PageDown cycle between main sections (Games / File Manager / Containers / Settings).
        if (keyCode == KeyEvent.KEYCODE_BUTTON_L1 || keyCode == KeyEvent.KEYCODE_BUTTON_R1
                || keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_PAGE_DOWN) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                boolean forward = (keyCode == KeyEvent.KEYCODE_BUTTON_R1 || keyCode == KeyEvent.KEYCODE_PAGE_DOWN);
                cycleMainTab(forward ? 1 : -1);
            }
            return true;
        }

        // B / Esc goes back, closes drawer, or exits text input.
        if (keyCode == KeyEvent.KEYCODE_BUTTON_B || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                if (drawerLayout != null && drawerLayout.isDrawerOpen(GravityCompat.START)) {
                    drawerLayout.closeDrawer(GravityCompat.START);
                    ensureInitialFocus();
                }
                else if (editingText) {
                    focused.clearFocus();
                    InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.hideSoftInputFromWindow(focused.getWindowToken(), 0);
                    ensureInitialFocus();
                }
                else {
                    onBackPressed();
                }
            }
            return true;
        }

        if (editingText) {
            return super.dispatchKeyEvent(event);
        }

        boolean drawerOpen = drawerLayout != null && drawerLayout.isDrawerOpen(GravityCompat.START);

        // Y / Menu opens the context menu on the currently highlighted/focused item.
        if (keyCode == KeyEvent.KEYCODE_BUTTON_Y || keyCode == KeyEvent.KEYCODE_MENU) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                if (!drawerOpen && currentFragment instanceof GamesFragment && ((GamesFragment) currentFragment).openMenuForHighlightedItem()) {
                    return true;
                }
                if (!drawerOpen && currentFragment instanceof FilesFragment && ((FilesFragment) currentFragment).openMenuForHighlightedItem()) {
                    return true;
                }
                if (focused != null && focused.performLongClick()) return true;
            }
            return true;
        }

        // X toggles multi-selection on the highlighted item in GamesFragment.
        if (keyCode == KeyEvent.KEYCODE_BUTTON_X) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                if (!drawerOpen && currentFragment instanceof GamesFragment && ((GamesFragment) currentFragment).toggleSelectionForHighlightedItem()) {
                    return true;
                }
                if (focused != null && focused.performLongClick()) return true;
            }
            return true;
        }

        // Direct grid/list navigation in Games and File Manager (works identically for D-pad, stick, arrows, Home, End in any mode).
        if (!drawerOpen && (isDirectionalKey(keyCode) || keyCode == KeyEvent.KEYCODE_MOVE_HOME || keyCode == KeyEvent.KEYCODE_MOVE_END)) {
            if (currentFragment instanceof GamesFragment) {
                if (action == KeyEvent.ACTION_DOWN) ((GamesFragment) currentFragment).navigateByKey(keyCode);
                return true;
            }
            if (currentFragment instanceof FilesFragment) {
                if (action == KeyEvent.ACTION_DOWN) ((FilesFragment) currentFragment).navigateByKey(keyCode);
                return true;
            }
        }

        // Activate highlighted item on A / Enter / Dpad-Center in Games and File Manager.
        if (!drawerOpen && (keyCode == KeyEvent.KEYCODE_BUTTON_A || keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            if (currentFragment instanceof GamesFragment) {
                if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    ((GamesFragment) currentFragment).activateHighlightedItem();
                }
                return true;
            }
            if (currentFragment instanceof FilesFragment) {
                if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    ((FilesFragment) currentFragment).activateHighlightedItem();
                }
                return true;
            }
        }

        // Map gamepad A to DPAD_CENTER for drawer, containers, and settings.
        if (keyCode == KeyEvent.KEYCODE_BUTTON_A) {
            KeyEvent center = new KeyEvent(event.getDownTime(), event.getEventTime(), action,
                KeyEvent.KEYCODE_DPAD_CENTER, event.getRepeatCount(), event.getMetaState(),
                event.getDeviceId(), event.getScanCode(), event.getFlags(), event.getSource());
            return super.dispatchKeyEvent(center);
        }

        return super.dispatchKeyEvent(event);
    }

    private boolean needsFocusRecovery(View focused) {
        if (focused == null || !focused.isShown()) return true;
        boolean drawerOpen = drawerLayout != null && drawerLayout.isDrawerOpen(GravityCompat.START);
        View nav = findViewById(R.id.NavigationView);
        if (!drawerOpen && nav != null && isDescendantOf(focused, nav)) return true;
        if (!drawerOpen && focused instanceof RecyclerView) return true;
        return false;
    }

    private static boolean isDescendantOf(View view, View ancestor) {
        android.view.ViewParent p = view.getParent();
        while (p != null) {
            if (p == ancestor) return true;
            p = p.getParent();
        }
        return view == ancestor;
    }

    private static boolean isDirectionalKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_UP
            || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
            || keyCode == KeyEvent.KEYCODE_DPAD_LEFT
            || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT;
    }

    private void cycleMainTab(int delta) {
        int currentIdx = 0;
        if (currentFragment instanceof ContainersFragment) currentIdx = 1;
        else if (currentFragment instanceof FilesFragment) currentIdx = 2;
        else if (currentFragment instanceof SettingsFragment) currentIdx = 3;

        int nextIdx = (currentIdx + delta + MAIN_NAV_ITEMS.length) % MAIN_NAV_ITEMS.length;
        NavigationView nav = findViewById(R.id.NavigationView);
        if (nav == null) return;
        MenuItem item = nav.getMenu().findItem(MAIN_NAV_ITEMS[nextIdx]);
        if (item != null) {
            View cur = getCurrentFocus();
            if (cur != null) cur.clearFocus();
            nav.setCheckedItem(item.getItemId());
            onNavigationItemSelected(item);
            View container = findViewById(R.id.FLFragmentContainer);
            if (container != null) container.post(this::ensureInitialFocus);
        }
    }

    private boolean hasActiveAnchorInCurrentFragment() {
        if (drawerLayout != null && drawerLayout.isDrawerOpen(GravityCompat.START)) return false;
        if (currentFragment instanceof GamesFragment) return ((GamesFragment) currentFragment).hasActiveAnchor();
        if (currentFragment instanceof FilesFragment) return ((FilesFragment) currentFragment).hasActiveAnchor();
        return false;
    }

    private boolean ensureInitialFocus() {
        if (drawerLayout != null && drawerLayout.isDrawerOpen(GravityCompat.START)) {
            NavigationView nav = findViewById(R.id.NavigationView);
            return nav != null && nav.requestFocusFromTouch();
        }
        if (currentFragment instanceof GamesFragment && ((GamesFragment) currentFragment).focusPreferredItem()) {
            return true;
        }
        if (currentFragment instanceof FilesFragment && ((FilesFragment) currentFragment).focusPreferredItem()) {
            return true;
        }
        View container = findViewById(R.id.FLFragmentContainer);
        if (!(container instanceof ViewGroup)) return false;
        return focusFirstChild((ViewGroup) container);
    }

    private static boolean focusFirstChild(ViewGroup group) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) continue;
            if (child instanceof RecyclerView) {
                RecyclerView rv = (RecyclerView) child;
                if (rv.getChildCount() > 0) {
                    View first = rv.getChildAt(0);
                    if (first.isFocusable() && first.requestFocusFromTouch()) return true;
                    if (first instanceof ViewGroup && focusFirstChild((ViewGroup) first)) return true;
                }
            }
            if (child.isFocusable() && child.requestFocusFromTouch()) return true;
            if (child instanceof ViewGroup && focusFirstChild((ViewGroup) child)) return true;
        }
        return false;
    }
}