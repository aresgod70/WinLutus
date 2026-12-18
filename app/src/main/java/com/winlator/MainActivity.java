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
import android.provider.Settings;
import android.view.MenuItem;
import android.view.View;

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
        if (itemId == R.id.menu_item_add ||
            itemId == R.id.menu_item_contents ||
            itemId == R.id.menu_item_filter ||
            itemId == R.id.menu_item_create_shortcut ||
            itemId == R.id.menu_item_add_html5_games ||
            itemId == R.id.menu_item_sync_covers ||
            itemId == R.id.menu_item_mkxp_rtp ||
            itemId == R.id.menu_item_external_runtimes ||
            itemId == R.id.menu_item_home ||
            itemId == R.id.menu_item_view_style ||
            itemId == R.id.menu_item_filter_engine ||
            itemId == R.id.menu_item_show_missing ||
            itemId == R.id.menu_item_new_folder ||
            itemId == R.id.menu_item_new ||
            itemId == R.id.menu_item_search ||
            itemId == R.id.menu_item_side_panel ||
            itemId == R.id.menu_item_new_file ||
            itemId == R.id.menu_item_show_hidden ||
            itemId == R.id.menu_item_select_all ||
            itemId == R.id.menu_item_invert_selection ||
            itemId == R.id.menu_item_export ||
            itemId == R.id.menu_item_import ||
            itemId == R.id.menu_item_copy ||
            itemId == R.id.menu_item_cut ||
            itemId == R.id.menu_item_settings) {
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
}