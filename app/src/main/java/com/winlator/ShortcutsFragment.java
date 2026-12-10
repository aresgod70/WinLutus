package com.winlator;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.util.LruCache;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.drawable.DrawableCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.winlator.container.Container;
import com.winlator.container.Shortcut;
import com.winlator.contentdialog.BulkImportDialog;
import com.winlator.contentdialog.ContentDialog;
import com.winlator.contentdialog.ShortcutSettingsDialog;
import com.winlator.core.AppUtils;
import com.winlator.core.ArrayUtils;
import com.winlator.core.FileUtils;
import com.winlator.core.GameFolderScanner;
import com.winlator.core.NativeCoverArt;
import com.winlator.core.StringUtils;
import com.winlator.core.UnitUtils;
import com.winlator.core.WineUtils;
import com.winlator.win32.PEParser;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class ShortcutsFragment extends BaseFileManagerFragment<Shortcut> {
    private static final String PAYLOAD_SELECTION = "selection";
    private static final int MENU_CHANGE_COVER = 1001;
    private static final int MENU_RESET_COVER = 1002;
    private static final LruCache<String, NativeCoverArt.Result> COVER_CACHE = new LruCache<>(128);
    private static final HashSet<String> MISSING_COVERS = new HashSet<>();

    private final ExecutorService coverLoader = Executors.newFixedThreadPool(2);
    private Container selectedContainerForShortcut;
    private final HashSet<Shortcut> selectedShortcuts = new HashSet<>();
    private View selectionOptionsContainer;
    private EditText etFilter;
    private View llFilter;
    private String filterText = "";
    private List<Shortcut> displayedShortcuts = new ArrayList<>();
    private ShortcutsAdapter adapter;

    @Override
    public void onDestroy() {
        super.onDestroy();
        coverLoader.shutdownNow();
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        viewStyle = ViewStyle.valueOf(preferences.getString("shortcuts_view_style", "GRID"));
        filterText = "";
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        selectionOptionsContainer = view.findViewById(R.id.LLSelectionOptions);
        llFilter = view.findViewById(R.id.LLFilter);

        etFilter = view.findViewById(R.id.ETFilter);
        final View btClearFilter = view.findViewById(R.id.remove_button);
        if (etFilter != null) {
            Context context = getContext();
            if (context != null) {
                etFilter.setTextColor(AppUtils.getThemeColor(context, R.attr.colorPrimaryText));
                etFilter.setHintTextColor(AppUtils.getThemeColor(context, R.attr.colorSecondaryText));
            }
            etFilter.setHint(R.string.native_games_filter_hint);
            etFilter.setSingleLine(true);

            etFilter.setText("");

            if (btClearFilter != null) {
                btClearFilter.setVisibility(View.GONE);
                btClearFilter.setOnClickListener((v) -> etFilter.setText(""));
            }

            etFilter.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {
                    filterText = s != null ? s.toString().trim().toLowerCase(Locale.ENGLISH) : "";
                    if (btClearFilter != null) btClearFilter.setVisibility(s != null && s.length() > 0 ? View.VISIBLE : View.GONE);
                    refreshContent();
                }

                @Override
                public void afterTextChanged(Editable s) {}
            });
        }

        if (llFilter != null) {
            llFilter.setVisibility(View.GONE);
        }

        view.findViewById(R.id.BTSelectAll).setOnClickListener((v) -> {
            if (selectedShortcuts.containsAll(displayedShortcuts)) {
                selectedShortcuts.removeAll(displayedShortcuts);
            }
            else {
                selectedShortcuts.addAll(displayedShortcuts);
            }
            RecyclerView.Adapter<?> adapter = recyclerView.getAdapter();
            if (adapter != null) adapter.notifyItemRangeChanged(0, displayedShortcuts.size(), PAYLOAD_SELECTION);
            if (selectionOptionsContainer != null) selectionOptionsContainer.setVisibility(selectedShortcuts.isEmpty() ? View.GONE : View.VISIBLE);
        });

        view.findViewById(R.id.BTCancelSelection).setOnClickListener((v) -> {
            selectedShortcuts.clear();
            selectionOptionsContainer.setVisibility(View.GONE);
            RecyclerView.Adapter<?> adapter = recyclerView.getAdapter();
            if (adapter != null) adapter.notifyItemRangeChanged(0, displayedShortcuts.size(), PAYLOAD_SELECTION);
        });

        view.findViewById(R.id.BTRemoveSelected).setOnClickListener((v) -> {
            final Context context = getContext();
            ContentDialog.confirm(context, R.string.do_you_want_to_remove_this_file, () -> {
                for (Shortcut shortcut : selectedShortcuts) {
                    deleteShortcutCover(context, shortcut);
                    shortcut.remove();
                }
                selectedShortcuts.clear();
                selectionOptionsContainer.setVisibility(View.GONE);
                refreshContent();
            });
        });

        view.findViewById(R.id.BTExportAll).setOnClickListener((View v)->{
            if (selectedShortcuts.isEmpty()) return;
            Context context = getContext();
            File exportDir = new File(AppUtils.INTERNAL_STORAGE, "Winlator/Shortcuts");
            if (!exportDir.exists()) exportDir.mkdirs();

            for (Shortcut shortcut : new ArrayList<>(selectedShortcuts)) {
                if (shortcut.file.isDirectory()) continue;
                File outFile = new File(exportDir, shortcut.name + ".json");
                manager.exportShortcutConfigAsync(shortcut, outFile, () -> {});
            }

            AppUtils.showToast(context, "Shortcuts exported to Winlator/Shortcuts");
            selectedShortcuts.clear();
            selectionOptionsContainer.setVisibility(View.GONE);
            refreshContent();
        });
    }

    @Override
    public void refreshContent() {
        super.refreshContent();
        if (selectionOptionsContainer != null) selectionOptionsContainer.setVisibility(selectedShortcuts.isEmpty() ? View.GONE : View.VISIBLE);

        final Shortcut selectedFolder = !folderStack.isEmpty() ? folderStack.peek() : null;
        final Activity activity = getActivity();
        if (activity == null) return;

        int pad = viewStyle == ViewStyle.GRID ? (int) UnitUtils.dpToPx(8) : 0;
        int bottomPad = (int) UnitUtils.dpToPx(100);
        recyclerView.setPadding(pad, pad, pad, bottomPad);
        recyclerView.setClipToPadding(false);

        if (displayedShortcuts.isEmpty()) preloaderDialog.show(R.string.loading);
        Executors.newSingleThreadExecutor().execute(() -> {
            final ArrayList<Shortcut> shortcuts = manager.loadShortcuts(selectedFolder);
            if (!filterText.isEmpty()) {
                ArrayList<Shortcut> filteredShortcuts = new ArrayList<>();
                for (Shortcut shortcut : shortcuts) {
                    String name = shortcut.name != null ? shortcut.name.toLowerCase(Locale.ENGLISH) : "";
                    String containerName = shortcut.container != null && shortcut.container.getName() != null
                        ? shortcut.container.getName().toLowerCase(Locale.ENGLISH) : "";
                    if (name.contains(filterText) || containerName.contains(filterText)) {
                        filteredShortcuts.add(shortcut);
                    }
                }
                shortcuts.clear();
                shortcuts.addAll(filteredShortcuts);
            }

            activity.runOnUiThread(() -> {
                displayedShortcuts = shortcuts;
                if (adapter == null) {
                    adapter = new ShortcutsAdapter(shortcuts);
                    recyclerView.setAdapter(adapter);
                }
                else {
                    adapter.setData(shortcuts);
                    adapter.notifyDataSetChanged();
                }
                emptyTextView.setVisibility(shortcuts.isEmpty() ? View.VISIBLE : View.GONE);
                setTitleWithBadge(selectedFolder != null ? selectedFolder.name : getHomeTitle(), shortcuts.size());
                if (preloaderDialog.isShowing()) preloaderDialog.close();
            });
        });
    }

    @Override
    public boolean onBackPressed() {
        if (!selectedShortcuts.isEmpty()) {
            selectedShortcuts.clear();
            if (selectionOptionsContainer != null) selectionOptionsContainer.setVisibility(View.GONE);
            if (adapter != null) adapter.notifyItemRangeChanged(0, displayedShortcuts.size(), PAYLOAD_SELECTION);
            return true;
        }
        if (llFilter != null && llFilter.getVisibility() == View.VISIBLE) {
            showFilterShortcuts();
            return true;
        }
        return super.onBackPressed();
    }

    @Override
    public boolean onOptionsMenuClicked() {
        if (!folderStack.isEmpty()) selectedShortcuts.clear();
        return super.onOptionsMenuClicked();
    }

    @Override
    public void onCreateOptionsMenu(Menu menu, MenuInflater menuInflater) {
        menuInflater.inflate(R.menu.shortcuts_menu, menu);
        MenuItem filterItem = menu.findItem(R.id.menu_item_filter);
        if (filterItem != null && filterItem.getIcon() != null) {
            Drawable icon = DrawableCompat.wrap(filterItem.getIcon().mutate());
            DrawableCompat.setTint(icon, Color.WHITE);
            filterItem.setIcon(icon);
        }
        updateViewStyleMenuTitle(menu.findItem(R.id.menu_item_view_style));
    }

    private void updateViewStyleMenuTitle(MenuItem menuItem) {
        if (menuItem == null) return;
        menuItem.setTitle(viewStyle == ViewStyle.GRID ? R.string.native_games_view_list : R.string.native_games_view_grid);
    }

    @Override
    protected void pasteFiles() {
        if (folderStack.isEmpty()) {
            clearClipboard();
            AppUtils.showToast(getContext(), R.string.you_cannot_paste_files_here);
            return;
        }

        clipboard.targetDir = folderStack.peek().file;
        super.pasteFiles();
    }

    private void instantiateClipboard(Shortcut shortcut, boolean cutMode) {
        clearClipboard();
        File linkFile = shortcut.getLinkFile();
        File shortcutFile = new File(shortcut.file.getParentFile(), shortcut.file.getName());
        File[] files = {shortcutFile};
        if (shortcut.file.isFile()) files = ArrayUtils.concat(files, new File[]{new File(linkFile.getParentFile(), linkFile.getName())});

        clipboard = new Clipboard(files, cutMode);
        pasteButton.setVisibility(View.VISIBLE);
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem menuItem) {
        int itemId = menuItem.getItemId();
        if (itemId == R.id.menu_item_filter) {
            showFilterShortcuts();
            return true;
        }
        else if (itemId == R.id.menu_item_view_style) {
            setViewStyle(viewStyle == ViewStyle.GRID ? ViewStyle.LIST : ViewStyle.GRID);
            preferences.edit().putString("shortcuts_view_style", viewStyle.name()).apply();
            updateViewStyleMenuTitle(menuItem);
            return true;
        }
        else if (itemId == R.id.menu_item_create_shortcut) {
            createShortcutFromStorage();
            return true;
        }
        else if (itemId == R.id.menu_item_import) {
            final Shortcut selectedFolder = !folderStack.isEmpty() ? folderStack.peek() : null;
            if (selectedFolder == null) {
                AppUtils.showToast(getContext(), "Please enter a container folder to import shortcuts");
                return true;
            }

            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/json");
            MainActivity activity = (MainActivity)getActivity();
            if (activity != null) {
                activity.setOpenFileCallback((uri) -> {
                    if (uri != null) {
                        File cacheDir = getContext().getCacheDir();
                        if (cacheDir != null) {
                            File tempFile = new File(cacheDir, "import_shortcut.json");
                            try (ParcelFileDescriptor pfd = getContext().getContentResolver().openFileDescriptor(uri, "r");
                                 FileInputStream fis = new FileInputStream(pfd.getFileDescriptor());
                                 FileOutputStream fos = new FileOutputStream(tempFile)) {
                                byte[] buffer = new byte[4096];
                                int len;
                                while ((len = fis.read(buffer)) > 0) fos.write(buffer, 0, len);
                                fos.close();

                                manager.importShortcutConfigAsync(selectedFolder, tempFile, () -> {
                                    refreshContent();
                                    AppUtils.showToast(getContext(), "Imported successfully");
                                });
                            }
                            catch (IOException e) {}
                        }
                    }
                });
                activity.startActivityForResult(intent, MainActivity.OPEN_FILE_REQUEST_CODE);
            }
            return true;
        }
        else return super.onOptionsItemSelected(menuItem);
    }

    private void createShortcutFromStorage() {
        final ArrayList<Container> containers = manager.getContainers();
        if (containers.isEmpty()) {
            AppUtils.showToast(getContext(), "Please create a container first.");
            return;
        }
        final Context context = getContext();

        final ContentDialog dialog = new ContentDialog(context, R.layout.create_shortcut_dialog);
        dialog.setTitle(R.string.create_shortcut);

        final Spinner sContainer = dialog.findViewById(R.id.SContainer);

        ArrayList<String> containerNames = new ArrayList<>();
        for (Container container : containers) containerNames.add(container.getName());
        sContainer.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, containerNames));

        dialog.setOnConfirmCallback(() -> {
            int position = sContainer.getSelectedItemPosition();
            if (position >= 0) {
                selectedContainerForShortcut = containers.get(position);
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                MainActivity activity = (MainActivity)getActivity();
                if (activity != null) {
                    activity.setOpenFileCallback((uri) -> {
                        if (uri != null) scanFolderForGames(selectedContainerForShortcut, uri);
                    });
                    activity.startActivityForResult(intent, MainActivity.OPEN_FILE_REQUEST_CODE);
                }
            }
        });
        dialog.show();
    }

    private static String canonicalPath(File file) {
        if (file == null) return "";
        try {
            String path = file.getCanonicalPath();
            while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
            return path;
        }
        catch (IOException e) {
            String path = file.getAbsolutePath();
            while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
            return path;
        }
    }

    private void collectExistingShortcutExePaths(Container targetContainer, Shortcut folder, HashSet<String> outExePaths, HashSet<String> outGameDirs) {
        ArrayList<Shortcut> list = manager.loadShortcuts(folder);
        for (Shortcut s : list) {
            if (s.file.isDirectory()) {
                collectExistingShortcutExePaths(targetContainer, s, outExePaths, outGameDirs);
            }
            else if (s.path != null && !s.path.isEmpty() && s.container != null) {
                if (targetContainer != null && s.container.id != targetContainer.id) continue;
                String unixPath = WineUtils.dosToUnixPath(s.path, s.container);
                if ((unixPath == null || unixPath.isEmpty()) && s.path.startsWith("/")) {
                    unixPath = s.path;
                }
                if (unixPath != null && !unixPath.isEmpty()) {
                    File exeFile = new File(unixPath);
                    if (unixPath.toLowerCase(Locale.ENGLISH).endsWith(".lnk") && exeFile.isFile()) {
                        com.winlator.win32.MSLink.LinkInfo linkInfo = com.winlator.win32.MSLink.extractLinkInfo(exeFile);
                        if (linkInfo != null && linkInfo.targetPath != null && !linkInfo.targetPath.isEmpty()) {
                            String targetUnix = WineUtils.dosToUnixPath(linkInfo.targetPath, s.container);
                            if (targetUnix != null && !targetUnix.isEmpty()) {
                                exeFile = new File(targetUnix);
                            }
                        }
                    }
                    outExePaths.add(canonicalPath(exeFile));
                    File parent = exeFile.getParentFile();
                    if (parent != null) outGameDirs.add(canonicalPath(parent));
                }
            }
        }
    }

    private void scanFolderForGames(Container container, Uri uri) {
        String path = FileUtils.getFilePathFromUri(uri);
        if (path == null) path = uri.getPath();
        if (path == null || path.isEmpty()) return;

        File root = new File(path);
        final HashSet<String> existingExes = new HashSet<>();
        final HashSet<String> existingDirs = new HashSet<>();
        collectExistingShortcutExePaths(container, null, existingExes, existingDirs);

        List<GameFolderScanner.Candidate> scanned = GameFolderScanner.scan(root, existingExes);
        if (scanned.isEmpty()) {
            AppUtils.showToast(getContext(), "No games found in folder.");
            return;
        }

        List<GameFolderScanner.Candidate> candidates = new ArrayList<>();
        HashSet<String> seenExes = new HashSet<>();
        boolean hasNew = false;
        for (GameFolderScanner.Candidate c : scanned) {
            String exeCanon = canonicalPath(c.exe);
            if (!seenExes.add(exeCanon)) continue;
            boolean already = c.alreadyAdded || existingExes.contains(exeCanon) ||
                existingDirs.contains(canonicalPath(c.exe.getParentFile()));
            if (!already) hasNew = true;
            candidates.add(new GameFolderScanner.Candidate(
                c.folder, c.exe, c.name, c.appId, c.uncertain, already, c.alternatives
            ));
        }

        if (!hasNew) {
            AppUtils.showToast(getContext(), R.string.html5_games_already_added);
            return;
        }

        BulkImportDialog bulkDialog = new BulkImportDialog(getContext(), candidates);
        bulkDialog.setOnConfirmBulkCallback(selectedCandidates -> {
            ArrayList<GameFolderScanner.Candidate> toCreate = new ArrayList<>();
            for (GameFolderScanner.Candidate c : selectedCandidates) {
                String exeCanon = canonicalPath(c.exe);
                String dirCanon = canonicalPath(c.exe.getParentFile());
                if (existingExes.contains(exeCanon) || existingDirs.contains(dirCanon)) continue;
                existingExes.add(exeCanon);
                if (!dirCanon.isEmpty()) existingDirs.add(dirCanon);
                toCreate.add(c);
            }

            if (toCreate.isEmpty()) {
                AppUtils.showToast(getContext(), R.string.html5_games_already_added);
                return;
            }

            boolean driveExists = false;
            String rootPath = StringUtils.removeEndSlash(root.getAbsolutePath());
            for (com.winlator.container.Drive drive : container.drivesIterator()) {
                if (!isStorageRoot(drive.path) && rootPath.startsWith(drive.path)) {
                    driveExists = true;
                    break;
                }
            }

            if (!driveExists && !isStorageRoot(rootPath)) {
                container.addDrive(rootPath);
                container.saveData();
            }

            for (GameFolderScanner.Candidate c : toCreate) {
                createShortcutForCandidate(container, c);
            }
            refreshContent();
            AppUtils.showToast(getContext(), toCreate.size() + " shortcuts created.");
        });
        bulkDialog.show();
    }

    private String saveShortcutIcon(Container container, File exeFile, String shortcutName) {
        File gameFolder = exeFile.getParentFile();
        if (gameFolder == null) return "";

        Bitmap icon = NativeCoverArt.extractExeIconFromFolder(gameFolder, exeFile);
        if (icon == null) {
            File[] icoFiles = gameFolder.listFiles((dir, fileName) -> fileName.toLowerCase(Locale.ENGLISH).endsWith(".ico"));
            if (icoFiles != null) {
                for (File item : icoFiles) {
                    icon = com.winlator.win32.MSIcon.decodeFile(item);
                    if (icon != null) break;
                }
            }
        }

        if (icon != null) {
            String iconName = StringUtils.clearReservedChars(shortcutName).toLowerCase(Locale.ENGLISH);
            File iconDir = container.getIconsDir(48);
            if (!iconDir.exists()) iconDir.mkdirs();
            File iconFile = new File(iconDir, iconName + ".png");
            try (FileOutputStream out = new FileOutputStream(iconFile)) {
                icon.compress(Bitmap.CompressFormat.PNG, 100, out);
                return iconName;
            } catch (IOException e) {
                return "";
            }
        }
        return "";
    }

    private boolean isStorageRoot(String path) {
        if (path.equals(AppUtils.INTERNAL_STORAGE)) return true;
        ArrayList<String> externalPaths = FileUtils.getExternalStoragePaths(getContext());
        for (String externalPath : externalPaths) {
            if (path.equals(externalPath)) return true;
        }
        return false;
    }

    private void createShortcutForCandidate(Container container, GameFolderScanner.Candidate candidate) {
        File gameFolder = candidate.exe.getParentFile();
        if (gameFolder == null) return;

        File libraryFolder = gameFolder.getParentFile();
        File driveFolder = gameFolder;

        if (libraryFolder != null && !isStorageRoot(libraryFolder.getAbsolutePath())) {
            driveFolder = libraryFolder;
        }

        String driveFolderPath = StringUtils.removeEndSlash(driveFolder.getAbsolutePath());

        // Check if an existing drive is an ancestor of the EXE file
        boolean driveExists = false;
        for (com.winlator.container.Drive drive : container.drivesIterator()) {
            if (!isStorageRoot(drive.path) && candidate.exe.getAbsolutePath().startsWith(drive.path)) {
                driveExists = true;
                break;
            }
        }

        // Add drive folder as disk if no existing drive covers it
        if (!driveExists) {
            container.addDrive(driveFolderPath);
            container.saveData();
        }

        String dosPath = WineUtils.unixToDOSPath(candidate.exe.getAbsolutePath(), container);
        if (!dosPath.contains(":")) return;

        String iconName = saveShortcutIcon(container, candidate.exe, candidate.name);

        JSONObject data = new JSONObject();
        try {
            data.put("name", candidate.name);
            data.put("path", dosPath);
            if (!iconName.isEmpty()) data.put("icon", iconName);

            if (candidate.appId != null) {
                JSONObject extraData = new JSONObject();
                extraData.put("steamAppId", String.valueOf(candidate.appId));
                extraData.put("controlsProfile", ""+container.getControlsProfile());
                data.put("extraData", extraData);
            }

            Shortcut selectedFolder = !folderStack.isEmpty() ? folderStack.peek() : null;
            File destinationDir = selectedFolder != null ? selectedFolder.file : new File(container.getUserDir(), "Desktop");
            manager.createShortcut(container, data, destinationDir);
        } catch (JSONException ignored) {}
    }

    private void showFilterShortcuts(){
        if (llFilter != null && etFilter != null) {
            if (llFilter.getVisibility() == View.VISIBLE) {
                llFilter.setVisibility(View.GONE);
                etFilter.setText("");
                filterText = "";
                etFilter.clearFocus();
                Context context = getContext();
                if (context != null) {
                    InputMethodManager imm = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.hideSoftInputFromWindow(etFilter.getWindowToken(), 0);
                }
                refreshContent();
            }
            else {
                llFilter.setVisibility(View.VISIBLE);
                etFilter.requestFocus();
                Activity activity = getActivity();
                if (activity instanceof AppCompatActivity) {
                    AppUtils.showKeyboard((AppCompatActivity) activity);
                }
            }
        }
    }

    private void processSelectedExe(Container container, Uri uri) {
        Activity activity = getActivity();
        if (activity == null || container == null) return;

        String path = FileUtils.getFilePathFromUri(uri);
        if (path == null) path = uri.getPath(); // Fallback to URI path

        if (path == null || path.isEmpty()) {
            AppUtils.showToast(activity, "Unable to resolve file path.");
            return;
        }

        File exeFile = new File(path);
        Log.d("ShortcutsFragment", "Processing selected EXE: " + exeFile.getAbsolutePath());
        if (!FileUtils.endsWith(exeFile, ".exe", ".bat")) {
            AppUtils.showToast(activity, "Please select an executable file (.exe, .bat)");
            return;
        }

        File gameFolder = exeFile.getParentFile();
        if (gameFolder == null) {
            AppUtils.showToast(activity, "Unable to determine game folder.");
            return;
        }

        HashSet<String> existingExes = new HashSet<>();
        HashSet<String> existingDirs = new HashSet<>();
        collectExistingShortcutExePaths(container, null, existingExes, existingDirs);
        if (existingExes.contains(canonicalPath(exeFile)) || existingDirs.contains(canonicalPath(gameFolder))) {
            AppUtils.showToast(activity, R.string.html5_games_already_added);
            return;
        }

        File libraryFolder = gameFolder.getParentFile();
        File driveFolder = gameFolder;

        if (libraryFolder != null && !isStorageRoot(libraryFolder.getAbsolutePath())) {
            driveFolder = libraryFolder;
        }

        String driveFolderPath = StringUtils.removeEndSlash(driveFolder.getAbsolutePath());

        // Check if an existing drive is an ancestor of the EXE file
        boolean driveExists = false;
        for (com.winlator.container.Drive drive : container.drivesIterator()) {
            if (!isStorageRoot(drive.path) && exeFile.getAbsolutePath().startsWith(drive.path)) {
                driveExists = true;
                break;
            }
        }

        // Add drive folder as disk if no existing drive covers it
        if (!driveExists) {
            container.addDrive(driveFolderPath);
            container.saveData();
            AppUtils.showToast(activity, activity.getString(R.string.game_folder_added_as_disk));
        }

        // Create shortcut
        String name = gameFolder.getName();
        String dosPath = WineUtils.unixToDOSPath(exeFile.getAbsolutePath(), container);

        if (!dosPath.contains(":")) {
             AppUtils.showToast(activity, "Error: Could not map to DOS path.");
             return;
        }

        String iconName = saveShortcutIcon(container, exeFile, name);

        JSONObject data = new JSONObject();
        try {
            data.put("name", name);
            data.put("path", dosPath);
            if (!iconName.isEmpty()) data.put("icon", iconName);

            Shortcut selectedFolder = !folderStack.isEmpty() ? folderStack.peek() : null;
            File destinationDir = selectedFolder != null ? selectedFolder.file : new File(container.getUserDir(), "Desktop");
            manager.createShortcut(container, data, destinationDir);

            File shortcutFile = new File(destinationDir, name + ".desktop");
            if (shortcutFile.exists()) {
                activity.runOnUiThread(() -> {
                    refreshContent();
                    AppUtils.showToast(activity, activity.getString(R.string.shortcut_created_successfully));
                });
            } else {
                activity.runOnUiThread(() -> AppUtils.showToast(activity, "Error: Failed to create shortcut file."));
            }
        } catch (JSONException e) {
            AppUtils.showToast(activity, "Error creating shortcut data.");
        }
    }

    @Override
    protected String getHomeTitle() {
        return getString(R.string.shortcuts);
    }

    private void deleteShortcutCover(Context context, Shortcut shortcut) {
        if (context == null || shortcut == null || shortcut.file == null) return;
        String key = shortcut.file.getAbsolutePath();
        COVER_CACHE.remove(key);
        synchronized (MISSING_COVERS) { MISSING_COVERS.remove(key); }
        NativeCoverArt.deleteCovers(NativeCoverArt.getShortcutCoversDir(context), NativeCoverArt.getShortcutCoverId(shortcut));
    }

    private void pickCustomCover(final Shortcut shortcut) {
        MainActivity activity = (MainActivity)getActivity();
        if (activity == null || shortcut == null || shortcut.file == null) return;
        activity.setOpenFileCallback((uri) -> {
            if (uri == null) return;
            final Context appContext = activity.getApplicationContext();
            final String cacheKey = shortcut.file.getAbsolutePath();
            final String coverId = NativeCoverArt.getShortcutCoverId(shortcut);
            coverLoader.execute(() -> {
                boolean saved = NativeCoverArt.saveCustomCover(appContext, NativeCoverArt.getShortcutCoversDir(appContext), coverId, uri);
                if (saved) {
                    COVER_CACHE.remove(cacheKey);
                    synchronized (MISSING_COVERS) { MISSING_COVERS.remove(cacheKey); }
                }
                activity.runOnUiThread(() -> {
                    if (!isAdded()) return;
                    if (saved) {
                        AppUtils.showToast(activity, R.string.native_game_cover_updated);
                        if (adapter != null) {
                            int idx = displayedShortcuts.indexOf(shortcut);
                            if (idx >= 0) adapter.notifyItemChanged(idx);
                            else adapter.notifyDataSetChanged();
                        }
                    }
                    else {
                        AppUtils.showToast(activity, R.string.native_game_cover_failed);
                    }
                });
            });
        });
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        activity.startActivityForResult(intent, MainActivity.OPEN_FILE_REQUEST_CODE);
    }

    private void resetCustomCover(final Shortcut shortcut) {
        Context context = getContext();
        if (context == null || shortcut == null || shortcut.file == null) return;
        NativeCoverArt.clearCustomCover(NativeCoverArt.getShortcutCoversDir(context), NativeCoverArt.getShortcutCoverId(shortcut));
        String cacheKey = shortcut.file.getAbsolutePath();
        COVER_CACHE.remove(cacheKey);
        synchronized (MISSING_COVERS) { MISSING_COVERS.remove(cacheKey); }
        AppUtils.showToast(context, R.string.native_game_cover_reset);
        if (adapter != null) {
            int idx = displayedShortcuts.indexOf(shortcut);
            if (idx >= 0) adapter.notifyItemChanged(idx);
            else adapter.notifyDataSetChanged();
        }
    }

    private class ShortcutsAdapter extends RecyclerView.Adapter<ShortcutsAdapter.ViewHolder> {
        private List<Shortcut> data;

        public void setData(List<Shortcut> data) {
            this.data = data;
        }

        private class ViewHolder extends RecyclerView.ViewHolder {
            private final View cardView;
            private final View coverArea;
            private final View footerArea;
            private final ImageView runButton;
            private final ImageView menuButton;
            private final ImageView imageView;
            private final ImageView checkView;
            private final TextView title;
            private final TextView subtitle;
            private final TextView leftBadge;
            private final TextView bottomBadge;
            private final View SelectItem;

            private ViewHolder(View view) {
                super(view);
                this.cardView = view.findViewById(R.id.CardView);
                this.coverArea = view.findViewById(R.id.FLCover);
                this.footerArea = view.findViewById(R.id.LLFooter);
                this.imageView = view.findViewById(R.id.ImageView);
                this.checkView = view.findViewById(R.id.IVCheck);
                this.title = view.findViewById(R.id.TVTitle);
                this.subtitle = view.findViewById(R.id.TVSubtitle);
                this.leftBadge = view.findViewById(R.id.TVMissing);
                this.bottomBadge = view.findViewById(R.id.TVBottomBadge);
                this.runButton = view.findViewById(R.id.BTRun);
                this.menuButton = view.findViewById(R.id.BTMenu);
                this.SelectItem = view.findViewById(R.id.item_select);
            }
        }

        public ShortcutsAdapter(List<Shortcut> data) {
            this.data = data;
        }

        @Override
        public int getItemViewType(int position) {
            return viewStyle.ordinal();
        }

        @NonNull
        @Override
        public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            int resource = viewType == ViewStyle.LIST.ordinal()
                ? R.layout.native_game_list_item
                : R.layout.native_game_card_item;
            return new ViewHolder(LayoutInflater.from(parent.getContext()).inflate(resource, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position, @NonNull List<Object> payloads) {
            if (!payloads.isEmpty() && payloads.contains(PAYLOAD_SELECTION)) {
                bindSelectionState(holder, data.get(position), getItemViewType(position) == ViewStyle.GRID.ordinal());
                return;
            }
            onBindViewHolder(holder, position);
        }

        private void bindSelectionState(ViewHolder holder, Shortcut item, boolean isGridCard) {
            boolean selected = selectedShortcuts.contains(item);
            if (holder.SelectItem != null) {
                holder.SelectItem.setSelected(selected);
            }
            if (holder.checkView != null) {
                if (selected) {
                    holder.checkView.setVisibility(View.VISIBLE);
                    holder.checkView.setImageResource(R.drawable.native_game_check_checked);
                }
                else {
                    holder.checkView.setVisibility(isGridCard ? View.INVISIBLE : View.GONE);
                }
            }
        }

        private void bindArt(ImageView imageView, NativeCoverArt.Result art, boolean isDirectory, boolean isGridCard) {
            if (isDirectory) {
                imageView.clearColorFilter();
                int pad = (int) UnitUtils.dpToPx(isGridCard ? 44 : 6);
                imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
                imageView.setPadding(pad, pad, pad, pad);
                imageView.setImageResource(R.drawable.container_folder);
            }
            else if (art != null && art.bitmap != null) {
                imageView.clearColorFilter();
                if (art.isCover) {
                    imageView.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    imageView.setPadding(0, 0, 0, 0);
                }
                else {
                    int padH = (int) UnitUtils.dpToPx(isGridCard ? 58 : 8);
                    int padV = (int) UnitUtils.dpToPx(isGridCard ? 76 : 8);
                    imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    imageView.setPadding(padH, padV, padH, padV);
                }
                imageView.setImageBitmap(art.bitmap);
            }
            else {
                int pad = (int) UnitUtils.dpToPx(isGridCard ? 56 : 8);
                imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
                imageView.setPadding(pad, pad, pad, pad);
                boolean darkMode = preferences.getInt("app_theme", SettingsFragment.APP_THEME_DARK) == SettingsFragment.APP_THEME_DARK;
                if (darkMode) imageView.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
                else imageView.clearColorFilter();
                imageView.setImageResource(R.drawable.icon_gamepad);
            }
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            final Shortcut item = data.get(position);
            final boolean isDirectory = item.file.isDirectory();
            final boolean isGridCard = getItemViewType(position) == ViewStyle.GRID.ordinal();
            final String cacheKey = item.file.getAbsolutePath();
            holder.imageView.setTag(cacheKey);

            if (isDirectory) {
                bindArt(holder.imageView, null, true, isGridCard);
            }
            else {
                NativeCoverArt.Result cached = COVER_CACHE.get(cacheKey);
                if (cached != null) {
                    bindArt(holder.imageView, cached, false, isGridCard);
                }
                else {
                    bindArt(holder.imageView, null, false, isGridCard);
                    boolean knownMissing;
                    synchronized (MISSING_COVERS) { knownMissing = MISSING_COVERS.contains(cacheKey); }
                    if (!knownMissing) {
                        final Context appContext = holder.imageView.getContext().getApplicationContext();
                        coverLoader.execute(() -> {
                            NativeCoverArt.Result art = NativeCoverArt.loadForShortcut(appContext, item);
                            if (art == null || art.bitmap == null) {
                                synchronized (MISSING_COVERS) { MISSING_COVERS.add(cacheKey); }
                                return;
                            }
                            COVER_CACHE.put(cacheKey, art);
                            holder.imageView.post(() -> {
                                if (cacheKey.equals(holder.imageView.getTag())) {
                                    bindArt(holder.imageView, art, false, isGridCard);
                                }
                            });
                        });
                    }
                }
            }

            holder.title.setText(item.name);
            String containerName = item.container != null && item.container.getName() != null ? item.container.getName() : "";
            String wineVer = item.container != null && item.container.getWineVersion() != null ? item.container.getWineVersion() : "";
            if (holder.leftBadge != null) {
                holder.leftBadge.setVisibility(View.GONE);
            }
            if (isGridCard) {
                holder.subtitle.setText(containerName);
                holder.subtitle.setVisibility(containerName.isEmpty() ? View.GONE : View.VISIBLE);
                if (holder.bottomBadge != null) {
                    holder.bottomBadge.setText(wineVer);
                    holder.bottomBadge.setVisibility(wineVer.isEmpty() ? View.GONE : View.VISIBLE);
                }
            }
            else {
                String listSubtitle = !wineVer.isEmpty() ? (containerName + " · " + wineVer) : containerName;
                holder.subtitle.setText(listSubtitle);
                holder.subtitle.setVisibility(listSubtitle.isEmpty() ? View.GONE : View.VISIBLE);
            }

            if (holder.runButton != null) {
                holder.runButton.setImageResource(isDirectory ? R.drawable.icon_open : R.drawable.icon_run);
                holder.runButton.setOnClickListener((v) -> {
                    int pos = holder.getBindingAdapterPosition();
                    if (pos != RecyclerView.NO_POSITION) runFromShortcut(data.get(pos));
                });
            }

            holder.menuButton.setOnClickListener((v) -> {
                int pos = holder.getBindingAdapterPosition();
                if (pos != RecyclerView.NO_POSITION) showListItemMenu(v, data.get(pos));
            });

            if (holder.checkView != null) {
                holder.checkView.setOnClickListener((v) -> {
                    int pos = holder.getBindingAdapterPosition();
                    if (pos != RecyclerView.NO_POSITION) selectShortcut(pos, data.get(pos));
                });
            }

            View selectTarget = holder.footerArea != null ? holder.footerArea : holder.title;
            if (selectTarget != null) {
                selectTarget.setOnClickListener((v) -> {
                    int pos = holder.getBindingAdapterPosition();
                    if (pos != RecyclerView.NO_POSITION) selectShortcut(pos, data.get(pos));
                });
                selectTarget.setOnLongClickListener((v) -> {
                    int pos = holder.getBindingAdapterPosition();
                    if (pos != RecyclerView.NO_POSITION) showListItemMenu(holder.menuButton, data.get(pos));
                    return true;
                });
            }

            View launchTarget = holder.coverArea != null ? holder.coverArea : holder.imageView;
            if (launchTarget != null) {
                launchTarget.setOnClickListener((v) -> {
                    int pos = holder.getBindingAdapterPosition();
                    if (pos == RecyclerView.NO_POSITION) return;
                    if (!selectedShortcuts.isEmpty()) selectShortcut(pos, data.get(pos));
                    else runFromShortcut(data.get(pos));
                });
                launchTarget.setOnLongClickListener((v) -> {
                    int pos = holder.getBindingAdapterPosition();
                    if (pos != RecyclerView.NO_POSITION) selectShortcut(pos, data.get(pos));
                    return true;
                });
            }

            if (holder.cardView != null) {
                holder.cardView.setOnClickListener((v) -> {
                    int pos = holder.getBindingAdapterPosition();
                    if (pos != RecyclerView.NO_POSITION) selectShortcut(pos, data.get(pos));
                });
            }

            bindSelectionState(holder, item, isGridCard);
        }

        @Override
        public final int getItemCount() {
            return data.size();
        }

        private void showListItemMenu(View anchorView, final Shortcut shortcut) {
            MainActivity activity = (MainActivity)getActivity();
            if (activity == null) return;
            final Context context = getContext();
            PopupMenu listItemMenu = new PopupMenu(context, anchorView);

            listItemMenu.inflate(R.menu.shortcut_popup_menu);
            Menu menu = listItemMenu.getMenu();
            if(shortcut.file.isDirectory()) {
                menu.findItem(R.id.menu_item_settings).setVisible(false);
                menu.findItem(R.id.menu_item_change_cover).setVisible(false);
                menu.findItem(R.id.menu_item_reset_cover).setVisible(false);
                menu.findItem(R.id.menu_item_export).setVisible(false);
                menu.findItem(R.id.menu_item_import).setVisible(false);
            }
            else {
                boolean hasCover = NativeCoverArt.hasCustomCover(
                    NativeCoverArt.getShortcutCoversDir(context),
                    NativeCoverArt.getShortcutCoverId(shortcut));
                menu.findItem(R.id.menu_item_reset_cover).setVisible(hasCover);
            }
            listItemMenu.setOnMenuItemClickListener((menuItem) -> {
                int itemId = menuItem.getItemId();
                if (itemId == R.id.menu_item_settings) {
                    clearClipboard();
                    (new ShortcutSettingsDialog(ShortcutsFragment.this, shortcut)).show();
                } else if (itemId == R.id.menu_item_change_cover) {
                    pickCustomCover(shortcut);
                } else if (itemId == R.id.menu_item_reset_cover) {
                    resetCustomCover(shortcut);
                } else if (itemId == R.id.menu_item_copy || itemId == R.id.menu_item_cut) {
                    instantiateClipboard(shortcut, itemId == R.id.menu_item_cut);
                } else if (itemId == R.id.menu_item_remove) {
                    clearClipboard();
                    ContentDialog.confirm(context, R.string.do_you_want_to_remove_this_file, () -> {
                        deleteShortcutCover(context, shortcut);
                        shortcut.remove();
                        refreshContent();
                    });
                }else if(itemId == R.id.menu_item_export){
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("application/json");
                    intent.putExtra(Intent.EXTRA_TITLE, shortcut.name + ".json");
                    activity.setCreateFileCallback((uri) -> {
                        if (uri != null) {
                            File cacheDir = context.getCacheDir();
                            if (cacheDir != null) {
                                File tempFile = new File(cacheDir, "export.json");
                                manager.exportShortcutConfigAsync(shortcut, tempFile, () -> {
                                    try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(uri, "wt");
                                         FileOutputStream fos = new FileOutputStream(pfd.getFileDescriptor());
                                         FileInputStream fis = new FileInputStream(tempFile)) {
                                        byte[] buffer = new byte[4096];
                                        int len;
                                        while ((len = fis.read(buffer)) > 0) fos.write(buffer, 0, len);
                                        AppUtils.showToast(context, "Exported successfully");
                                    } catch (IOException e) {
                                    }
                                });
                            }
                        }
                    });
                    activity.startActivityForResult(intent, MainActivity.CREATE_FILE_REQUEST_CODE);
                }else if(itemId == R.id.menu_item_import){
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("application/json");
                    intent.putExtra(Intent.EXTRA_TITLE, shortcut.name + ".json");
                    activity.setOpenFileCallback((uri) -> {
                        if (uri != null) {
                            File cacheDir = getContext().getCacheDir();
                            if (cacheDir != null) {
                                File tempFile = new File(cacheDir, "import.json");
                                try (ParcelFileDescriptor pfd = getContext().getContentResolver().openFileDescriptor(uri, "r");
                                     FileInputStream fis = new FileInputStream(pfd.getFileDescriptor());
                                     FileOutputStream fos = new FileOutputStream(tempFile)) {
                                    byte[] buffer = new byte[4096];
                                    int len;
                                    while ((len = fis.read(buffer)) > 0) fos.write(buffer, 0, len);
                                    fos.close();

                                    try {
                                        JSONObject data = new JSONObject(FileUtils.readString(tempFile));

                                        Iterator<String> keys = data.keys();
                                        while (keys.hasNext()) {
                                            String key = keys.next();
                                            if(key.equals("extraData")) continue;
                                            shortcut.putExtra(key, data.getString(key));
                                        }

                                        JSONObject extraData = data.optJSONObject("extraData");
                                        if(extraData != null) {
                                            keys = extraData.keys();
                                            while (keys.hasNext()) {
                                                String key = keys.next();
                                                shortcut.putExtra(key, extraData.getString(key));
                                            }
                                            shortcut.saveData();
                                            AppUtils.showToast(getContext(), "Imported successfully");
                                        }
                                    }
                                    catch (JSONException e) {
                                        AppUtils.showToast(getContext(), "Error Importing File Malformed");}
                                }
                                catch (IOException e) {
                                    AppUtils.showToast(getContext(), "Error While Opening File");
                                }
                            }
                        }
                    });
                    activity.startActivityForResult(intent, MainActivity.OPEN_FILE_REQUEST_CODE);
                }
                return true;
            });
            listItemMenu.show();
        }
        private void selectShortcut(int position, final Shortcut shortcut){
            if (selectedShortcuts.contains(shortcut)) {
                selectedShortcuts.remove(shortcut);
            }
            else {
                selectedShortcuts.add(shortcut);
            }
            notifyItemChanged(position, PAYLOAD_SELECTION);
            if (selectionOptionsContainer != null) selectionOptionsContainer.setVisibility(selectedShortcuts.isEmpty() ? View.GONE : View.VISIBLE);
        }
        private void runFromShortcut(Shortcut shortcut) {
            AppCompatActivity activity = (AppCompatActivity)getActivity();
            if (activity == null) return;

            if (shortcut.file.isDirectory()) {
                selectedShortcuts.clear();
                folderStack.push(shortcut);
                refreshContent();

                ActionBar actionBar = activity.getSupportActionBar();
                if (actionBar != null) {
                    actionBar.setHomeAsUpIndicator(R.drawable.icon_action_bar_back);
                    actionBar.setTitle(shortcut.name);
                }
            }
            else {
                Intent intent = new Intent(activity, XServerDisplayActivity.class);
                intent.putExtra("container_id", shortcut.container.id);
                intent.putExtra("shortcut_path", shortcut.file.getPath());
                activity.startActivity(intent);
            }
        }
    }
}
