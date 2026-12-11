package com.winlator;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.MimeTypeMap;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;
import androidx.fragment.app.FragmentActivity;
import androidx.recyclerview.widget.RecyclerView;

import com.winlator.contentdialog.ContentDialog;
import com.winlator.core.AppUtils;
import com.winlator.core.DownloadProgressDialog;
import com.winlator.core.FileUtils;
import com.winlator.core.SevenZip;
import com.winlator.core.StringUtils;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Files tab: a general file manager for the device storage. Archives are extracted and created by
 * 7-Zip ({@link SevenZip}, a native multi-threaded process), so extraction runs at native speed.
 */
public class FilesFragment extends BaseFileManagerFragment<File> {
    private static final String PAYLOAD_SELECTION = "selection";
    private static final int[] LEVELS = {0, 1, 3, 5, 7, 9};

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final HashSet<String> selectedPaths = new HashSet<>();
    private List<File> files = new ArrayList<>();
    private View selectionOptions;
    private DownloadProgressDialog progressDialog;
    private boolean showHidden;
    private int loadGeneration;

    /** Cancels a running copy/move/delete. */
    private static final class CopyTask {
        volatile boolean canceled;
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        viewStyle = ViewStyle.valueOf(preferences.getString("files_view_style", "LIST"));
        showHidden = preferences.getBoolean("files_show_hidden", false);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        worker.shutdown();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        progressDialog = new DownloadProgressDialog(requireActivity());
        selectionOptions = view.findViewById(R.id.LLSelectionOptions);
        View filter = view.findViewById(R.id.LLFilter);
        if (filter != null) filter.setVisibility(View.GONE);

        view.findViewById(R.id.BTCancelSelection).setOnClickListener((v) -> clearSelection());
        view.findViewById(R.id.BTSelectAll).setOnClickListener((v) -> {
            boolean all = !files.isEmpty();
            for (File file : files) {
                if (!selectedPaths.contains(file.getPath())) all = false;
            }
            for (File file : files) {
                if (all) selectedPaths.remove(file.getPath());
                else selectedPaths.add(file.getPath());
            }
            updateSelection();
        });
        Button compress = view.findViewById(R.id.BTExportAll);
        if (compress != null) {
            compress.setText(R.string.files_compress);
            compress.setOnClickListener((v) -> showCompressDialog(getSelectedFiles()));
        }
        view.findViewById(R.id.BTRemoveSelected).setOnClickListener((v) -> deleteFiles(getSelectedFiles()));
        super.onViewCreated(view, savedInstanceState);
        updateSelectionBar();
    }

    // ---- listing ----

    private boolean isRootList() {
        return folderStack.isEmpty();
    }

    private ArrayList<File> getStorageRoots() {
        ArrayList<File> roots = new ArrayList<>();
        roots.add(Environment.getExternalStorageDirectory());
        for (String path : FileUtils.getExternalStoragePaths(getContext())) roots.add(new File(path));
        return roots;
    }

    private String getRootLabel(File root) {
        if (root.equals(Environment.getExternalStorageDirectory())) return getString(R.string.files_internal_storage);
        return getString(R.string.files_sd_card) + " (" + root.getName() + ")";
    }

    @Override
    public void refreshContent() {
        super.refreshContent();
        final Activity activity = getActivity();
        if (activity == null) return;
        final File dir = !folderStack.isEmpty() ? folderStack.peek() : null;
        final int generation = ++loadGeneration;
        final boolean hidden = showHidden;

        Executors.newSingleThreadExecutor().execute(() -> {
            ArrayList<File> list = new ArrayList<>();
            if (dir == null) {
                list.addAll(getStorageRoots());
            }
            else {
                File[] children = dir.listFiles();
                if (children != null) {
                    for (File child : children) {
                        if (hidden || !child.getName().startsWith(".")) list.add(child);
                    }
                }
                final HashSet<String> dirs = new HashSet<>();
                for (File file : list) {
                    if (file.isDirectory()) dirs.add(file.getPath());
                }
                list.sort((a, b) -> {
                    int value = Boolean.compare(dirs.contains(b.getPath()), dirs.contains(a.getPath()));
                    return value != 0 ? value : a.getName().compareToIgnoreCase(b.getName());
                });
            }

            activity.runOnUiThread(() -> {
                if (generation != loadGeneration || !isAdded()) return;
                files = list;
                HashSet<String> paths = new HashSet<>();
                for (File file : files) paths.add(file.getPath());
                selectedPaths.retainAll(paths);
                recyclerView.setAdapter(new FilesAdapter(files));
                emptyTextView.setVisibility(files.isEmpty() ? View.VISIBLE : View.GONE);
                updateSelectionBar();
                updateTitle();
            });
        });
    }

    private void updateTitle() {
        AppCompatActivity activity = (AppCompatActivity) getActivity();
        if (activity == null) return;
        ActionBar actionBar = activity.getSupportActionBar();
        if (actionBar == null) return;
        if (isRootList()) {
            actionBar.setHomeAsUpIndicator(R.drawable.icon_action_bar_menu);
            actionBar.setTitle(getHomeTitle());
            return;
        }
        File root = folderStack.firstElement();
        File dir = folderStack.peek();
        actionBar.setHomeAsUpIndicator(R.drawable.icon_action_bar_back);
        actionBar.setTitle(getRootLabel(root) + dir.getPath().substring(root.getPath().length()));
    }

    @Override
    protected String getHomeTitle() {
        return getString(R.string.files);
    }

    private void openFolder(File dir) {
        clearSelection();
        folderStack.push(dir);
        refreshContent();
    }

    @Override
    public boolean onBackPressed() {
        if (!selectedPaths.isEmpty()) {
            clearSelection();
            return true;
        }
        // Going up keeps the clipboard, so copied files can be pasted in a parent folder.
        if (!folderStack.isEmpty()) return onOptionsMenuClicked();
        return super.onBackPressed();
    }

    @Override
    public boolean onOptionsMenuClicked() {
        clearSelection();
        return super.onOptionsMenuClicked();
    }

    // ---- toolbar menu ----

    @Override
    public void onCreateOptionsMenu(@NonNull Menu menu, @NonNull MenuInflater menuInflater) {
        menuInflater.inflate(R.menu.files_menu, menu);
        refreshViewStyleMenuItem(menu.findItem(R.id.menu_item_view_style));
        MenuItem hidden = menu.findItem(R.id.menu_item_show_hidden);
        if (hidden != null) hidden.setTitle(showHidden ? R.string.files_hide_hidden : R.string.files_show_hidden);
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem menuItem) {
        int itemId = menuItem.getItemId();
        if (itemId == R.id.menu_item_home) {
            clearSelection();
            folderStack.clear();
            refreshContent();
            return true;
        }
        else if (itemId == R.id.menu_item_new_folder) {
            createFolder();
            return true;
        }
        else if (itemId == R.id.menu_item_view_style) {
            setViewStyle(viewStyle == ViewStyle.GRID ? ViewStyle.LIST : ViewStyle.GRID);
            preferences.edit().putString("files_view_style", viewStyle.name()).apply();
            refreshViewStyleMenuItem(menuItem);
            return true;
        }
        else if (itemId == R.id.menu_item_show_hidden) {
            showHidden = !showHidden;
            preferences.edit().putBoolean("files_show_hidden", showHidden).apply();
            menuItem.setTitle(showHidden ? R.string.files_hide_hidden : R.string.files_show_hidden);
            refreshContent();
            return true;
        }
        return super.onOptionsItemSelected(menuItem);
    }

    private void createFolder() {
        if (isRootList()) {
            AppUtils.showToast(getContext(), R.string.you_cannot_paste_files_here);
            return;
        }
        final File dir = folderStack.peek();
        ContentDialog.prompt(getContext(), R.string.new_folder, null, (name) -> {
            File folder = new File(dir, name.trim());
            if (folder.exists()) AppUtils.showToast(getContext(), R.string.there_already_file_with_that_name);
            else if (!folder.mkdirs()) AppUtils.showToast(getContext(), R.string.files_operation_failed);
            refreshContent();
        });
    }

    // ---- selection ----

    private List<File> getSelectedFiles() {
        ArrayList<File> result = new ArrayList<>();
        for (File file : files) {
            if (selectedPaths.contains(file.getPath())) result.add(file);
        }
        return result;
    }

    /** The files an item menu acts on: the whole selection if the item is part of it. */
    private List<File> getTargets(File item) {
        if (selectedPaths.contains(item.getPath())) return getSelectedFiles();
        return new ArrayList<>(Arrays.asList(item));
    }

    private void toggleSelection(File file) {
        if (isRootList()) return;
        if (!selectedPaths.remove(file.getPath())) selectedPaths.add(file.getPath());
        updateSelection();
    }

    private void clearSelection() {
        if (selectedPaths.isEmpty()) return;
        selectedPaths.clear();
        updateSelection();
    }

    private void updateSelection() {
        RecyclerView.Adapter<?> adapter = recyclerView != null ? recyclerView.getAdapter() : null;
        if (adapter != null) adapter.notifyItemRangeChanged(0, files.size(), PAYLOAD_SELECTION);
        updateSelectionBar();
    }

    private void updateSelectionBar() {
        if (selectionOptions != null) selectionOptions.setVisibility(selectedPaths.isEmpty() ? View.GONE : View.VISIBLE);
    }

    // ---- opening ----

    private void open(File file) {
        if (file.isDirectory()) openFolder(file);
        else if (SevenZip.isArchive(file)) showExtractMenu(file);
        else openWith(file);
    }

    private void openWith(File file) {
        Context context = getContext();
        if (context == null) return;
        String ext = FileUtils.getExtension(file.getName()).toLowerCase(Locale.ENGLISH);
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        try {
            Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".FileProvider", file);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, mime != null ? mime : "*/*");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(intent, file.getName()));
        }
        catch (IllegalArgumentException | ActivityNotFoundException e) {
            AppUtils.showToast(context, R.string.files_no_app_to_open);
        }
    }

    private void showExtractMenu(File archive) {
        View anchor = null;
        int index = files.indexOf(archive);
        RecyclerView.ViewHolder holder = index >= 0 ? recyclerView.findViewHolderForAdapterPosition(index) : null;
        if (holder != null) anchor = holder.itemView.findViewById(R.id.BTMenu);
        if (anchor == null) anchor = recyclerView;
        PopupMenu menu = new PopupMenu(getContext(), anchor);
        addExtractItems(menu.getMenu(), archive);
        menu.setOnMenuItemClickListener((item) -> onExtractItem(item.getItemId(), archive));
        menu.show();
    }

    private static final int MENU_EXTRACT_HERE = 1;
    private static final int MENU_EXTRACT_FOLDER = 2;
    private static final int MENU_EXTRACT_TO = 3;
    private static final int MENU_OPEN_WITH = 4;
    private static final int MENU_COPY = 5;
    private static final int MENU_CUT = 6;
    private static final int MENU_COMPRESS = 7;
    private static final int MENU_RENAME = 8;
    private static final int MENU_DELETE = 9;
    private static final int MENU_INFO = 10;

    private void addExtractItems(Menu menu, File archive) {
        menu.add(0, MENU_EXTRACT_HERE, 0, R.string.files_extract_here);
        menu.add(0, MENU_EXTRACT_FOLDER, 0, getString(R.string.files_extract_to_folder, SevenZip.getBaseName(archive)));
        menu.add(0, MENU_EXTRACT_TO, 0, R.string.files_extract_to);
    }

    private boolean onExtractItem(int itemId, File archive) {
        File parent = archive.getParentFile();
        if (itemId == MENU_EXTRACT_HERE) {
            extract(archive, parent, false);
        }
        else if (itemId == MENU_EXTRACT_FOLDER) {
            extract(archive, new File(parent, SevenZip.getBaseName(archive)), true);
        }
        else if (itemId == MENU_EXTRACT_TO) {
            MainActivity activity = (MainActivity) getActivity();
            if (activity == null) return true;
            activity.setOpenFileCallback((uri) -> {
                if (uri == null) return;
                String path = FileUtils.getFilePathFromUri(uri);
                if (path == null || path.isEmpty()) {
                    AppUtils.showToast(getContext(), R.string.files_operation_failed);
                    return;
                }
                extract(archive, new File(path), false);
            });
            activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), MainActivity.OPEN_FILE_REQUEST_CODE);
        }
        else return false;
        return true;
    }

    private void showItemMenu(View anchor, File item) {
        if (isRootList()) {
            openFolder(item);
            return;
        }
        final List<File> targets = getTargets(item);
        final boolean single = targets.size() == 1;
        PopupMenu popup = new PopupMenu(getContext(), anchor);
        Menu menu = popup.getMenu();
        if (single && !item.isDirectory() && SevenZip.isArchive(item)) addExtractItems(menu, item);
        if (single && !item.isDirectory()) menu.add(0, MENU_OPEN_WITH, 0, R.string.files_open_with);
        menu.add(0, MENU_COPY, 0, R.string.copy);
        menu.add(0, MENU_CUT, 0, R.string.cut);
        menu.add(0, MENU_COMPRESS, 0, R.string.files_compress);
        if (single) menu.add(0, MENU_RENAME, 0, R.string.rename);
        menu.add(0, MENU_DELETE, 0, R.string.remove);
        menu.add(0, MENU_INFO, 0, R.string.information);

        popup.setOnMenuItemClickListener((menuItem) -> {
            int id = menuItem.getItemId();
            if (onExtractItem(id, item)) return true;
            if (id == MENU_OPEN_WITH) openWith(item);
            else if (id == MENU_COPY || id == MENU_CUT) {
                clearClipboard();
                clipboard = new Clipboard(targets.toArray(new File[0]), id == MENU_CUT);
                pasteButton.setVisibility(View.VISIBLE);
                clearSelection();
            }
            else if (id == MENU_COMPRESS) showCompressDialog(targets);
            else if (id == MENU_RENAME) rename(item);
            else if (id == MENU_DELETE) deleteFiles(targets);
            else if (id == MENU_INFO) showInfo(targets);
            return true;
        });
        popup.show();
    }

    private void rename(File file) {
        ContentDialog.prompt(getContext(), R.string.rename, file.getName(), (name) -> {
            name = name.trim();
            if (name.isEmpty() || name.equals(file.getName())) return;
            File target = new File(file.getParentFile(), name);
            if (target.exists()) AppUtils.showToast(getContext(), R.string.there_already_file_with_that_name);
            else if (!file.renameTo(target)) AppUtils.showToast(getContext(), R.string.files_operation_failed);
            refreshContent();
        });
    }

    private void showInfo(List<File> targets) {
        final Context context = getContext();
        preloaderDialog.show(R.string.loading);
        worker.execute(() -> {
            long[] totals = new long[3];
            for (File file : targets) measure(file, totals);
            String text = (targets.size() == 1 ? targets.get(0).getPath() + "\n\n" : "")
                + context.getString(R.string.files_info_size, StringUtils.formatBytes(totals[0]))
                + "\n" + context.getString(R.string.files_info_count, totals[1], totals[2])
                + (targets.size() == 1 ? "\n" + DateFormat.getDateTimeInstance().format(new Date(targets.get(0).lastModified())) : "");
            runOnUi(() -> {
                preloaderDialog.close();
                ContentDialog.alert(context, text, null);
            });
        });
    }

    /** totals: [0] bytes, [1] files, [2] folders. */
    private static void measure(File file, long[] totals) {
        if (file.isDirectory()) {
            totals[2]++;
            File[] children = file.listFiles();
            if (children != null) for (File child : children) measure(child, totals);
        }
        else {
            totals[0] += file.length();
            totals[1]++;
        }
    }

    // ---- 7-Zip: extract / compress ----

    private void extract(final File archive, final File outDir, final boolean toNewFolder) {
        final Context context = getContext();
        preloaderDialog.show(R.string.loading);
        worker.execute(() -> {
            boolean needsPassword = SevenZip.needsPassword(context, archive);
            runOnUi(() -> {
                preloaderDialog.close();
                if (needsPassword) askPasswordAndExtract(archive, outDir, toNewFolder);
                else runExtract(archive, outDir, toNewFolder, null);
            });
        });
    }

    private void askPasswordAndExtract(File archive, File outDir, boolean toNewFolder) {
        ContentDialog.prompt(getContext(), R.string.files_password, "", (password) ->
            runExtract(archive, outDir, toNewFolder, password));
    }

    private void runExtract(final File archive, final File outDir, final boolean toNewFolder, final String password) {
        final Context context = getContext();
        if (!outDir.isDirectory() && !outDir.mkdirs()) {
            AppUtils.showToast(context, R.string.files_operation_failed);
            return;
        }
        final SevenZip.Task task = new SevenZip.Task();
        beginLongOperation(R.string.files_extracting, task::cancel);
        worker.execute(() -> {
            SevenZip.Result result = SevenZip.extract(context, archive, outDir, password, toNewFolder, task,
                (percent) -> runOnUi(() -> progressDialog.setProgress(percent)));
            runOnUi(() -> {
                endLongOperation();
                if (result.canceled) {
                    AppUtils.showToast(context, R.string.files_canceled);
                }
                else if (result.isWrongPassword()) {
                    AppUtils.showToast(context, R.string.files_wrong_password);
                    askPasswordAndExtract(archive, outDir, toNewFolder);
                }
                else if (result.isSuccess()) {
                    AppUtils.showToast(context, R.string.files_extracted);
                }
                else {
                    showErrors(result);
                }
                refreshContent();
            });
        });
    }

    private void showCompressDialog(final List<File> targets) {
        if (targets.isEmpty() || isRootList()) return;
        final Context context = getContext();
        final File dir = folderStack.peek();
        final ContentDialog dialog = new ContentDialog(context, R.layout.compress_dialog);
        dialog.setTitle(R.string.files_compress);

        final EditText etName = dialog.findViewById(R.id.ETName);
        String defaultName = targets.size() == 1 ? targets.get(0).getName() : dir.getName();
        if (targets.size() == 1 && targets.get(0).isFile()) {
            int dot = defaultName.lastIndexOf('.');
            if (dot > 0) defaultName = defaultName.substring(0, dot);
        }
        etName.setText(defaultName);

        final Spinner sFormat = dialog.findViewById(R.id.SFormat);
        sFormat.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, new String[]{"7z", "zip"}));
        sFormat.setSelection(preferences.getInt("files_compress_format", 0));

        final Spinner sLevel = dialog.findViewById(R.id.SLevel);
        sLevel.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item,
            context.getResources().getStringArray(R.array.files_compression_levels)));
        sLevel.setSelection(preferences.getInt("files_compress_level", 3));

        dialog.setOnConfirmCallback(() -> {
            String name = etName.getText().toString().trim();
            if (name.isEmpty()) return;
            int format = sFormat.getSelectedItemPosition();
            int level = sLevel.getSelectedItemPosition();
            preferences.edit().putInt("files_compress_format", format).putInt("files_compress_level", level).apply();
            String ext = format == 0 ? ".7z" : ".zip";
            if (!name.toLowerCase(Locale.ENGLISH).endsWith(ext)) name += ext;
            final File archive = new File(dir, name);
            final SevenZip.Format fmt = format == 0 ? SevenZip.Format.SEVEN_ZIP : SevenZip.Format.ZIP;
            final int mx = LEVELS[Math.max(0, Math.min(LEVELS.length - 1, level))];
            if (archive.exists()) {
                ContentDialog.confirm(context, getString(R.string.files_archive_exists, archive.getName()), () -> {
                    if (archive.delete()) runCompress(archive, targets, fmt, mx);
                    else AppUtils.showToast(context, R.string.files_operation_failed);
                });
            }
            else runCompress(archive, targets, fmt, mx);
        });
        dialog.show();
    }

    private void runCompress(final File archive, final List<File> targets, final SevenZip.Format format, final int level) {
        final Context context = getContext();
        final SevenZip.Task task = new SevenZip.Task();
        clearSelection();
        beginLongOperation(R.string.files_compressing, task::cancel);
        worker.execute(() -> {
            SevenZip.Result result = SevenZip.compress(context, archive, targets, format, level, task,
                (percent) -> runOnUi(() -> progressDialog.setProgress(percent)));
            if (result.canceled) archive.delete();
            runOnUi(() -> {
                endLongOperation();
                if (result.canceled) AppUtils.showToast(context, R.string.files_canceled);
                else if (result.isSuccess()) AppUtils.showToast(context, R.string.files_compressed);
                else showErrors(result);
                refreshContent();
            });
        });
    }

    private void showErrors(SevenZip.Result result) {
        String text = result.getErrorText();
        if (text.isEmpty()) text = getString(R.string.files_operation_failed) + " (" + result.exitCode + ")";
        if (result.hasWarningsOnly()) text = getString(R.string.files_finished_with_warnings) + "\n\n" + text;
        ContentDialog.alert(getContext(), text, null);
    }

    // ---- copy / move / delete ----

    @Override
    protected void pasteFiles() {
        if (clipboard == null) return;
        if (isRootList()) {
            AppUtils.showToast(getContext(), R.string.you_cannot_paste_files_here);
            return;
        }
        final File targetDir = folderStack.peek();
        final File[] sources = clipboard.files;
        final boolean move = clipboard.cutMode;

        int existing = 0;
        for (File source : sources) {
            File parent = source.getParentFile();
            if (source.isDirectory() && (targetDir.getPath() + "/").startsWith(source.getPath() + "/")) {
                AppUtils.showToast(getContext(), R.string.files_cannot_paste_into_itself);
                return;
            }
            if (move && parent != null && parent.equals(targetDir)) {
                clearClipboard();
                return;
            }
            if (new File(targetDir, source.getName()).exists()) existing++;
        }

        if (existing > 0) {
            ContentDialog.confirm(getContext(), getString(R.string.files_overwrite_existing, existing),
                () -> runPaste(sources, targetDir, move));
        }
        else runPaste(sources, targetDir, move);
    }

    private void runPaste(final File[] sources, final File targetDir, final boolean move) {
        final Context context = getContext();
        final CopyTask task = new CopyTask();
        clearClipboard();
        beginLongOperation(move ? R.string.files_moving : R.string.files_copying, () -> task.canceled = true);
        worker.execute(() -> {
            boolean ok = true;
            ArrayList<File> toCopy = new ArrayList<>();
            // A move inside the same storage is a rename: instant, whatever the size.
            for (File source : sources) {
                File target = new File(targetDir, source.getName());
                if (move && !target.exists() && source.renameTo(target)) continue;
                toCopy.add(source);
            }
            long[] totals = new long[3];
            for (File source : toCopy) measure(source, totals);
            long[] done = {0, totals[0], -1};
            byte[] buffer = new byte[1 << 20];
            for (File source : toCopy) {
                if (task.canceled) break;
                ok &= copyRecursive(source, new File(targetDir, source.getName()), buffer, done, task);
                if (ok && move && !task.canceled) FileUtils.delete(source);
            }
            final boolean success = ok;
            runOnUi(() -> {
                endLongOperation();
                if (task.canceled) AppUtils.showToast(context, R.string.files_canceled);
                else if (!success) AppUtils.showToast(context, R.string.files_operation_failed);
                refreshContent();
            });
        });
    }

    /** done: [0] bytes copied, [1] total bytes, [2] last percent shown. */
    private boolean copyRecursive(File source, File target, byte[] buffer, long[] done, CopyTask task) {
        if (task.canceled) return false;
        if (source.isDirectory()) {
            if (!target.isDirectory() && !target.mkdirs()) return false;
            File[] children = source.listFiles();
            boolean ok = true;
            if (children != null) {
                for (File child : children) ok &= copyRecursive(child, new File(target, child.getName()), buffer, done, task);
            }
            return ok;
        }
        try (FileInputStream in = new FileInputStream(source); FileOutputStream out = new FileOutputStream(target)) {
            int n;
            while ((n = in.read(buffer)) > 0) {
                if (task.canceled) return false;
                out.write(buffer, 0, n);
                done[0] += n;
                int percent = done[1] > 0 ? (int) (done[0] * 100 / done[1]) : 100;
                if (percent != done[2]) {
                    done[2] = percent;
                    runOnUi(() -> progressDialog.setProgress(percent));
                }
            }
        }
        catch (IOException e) {
            return false;
        }
        target.setLastModified(source.lastModified());
        return true;
    }

    private void deleteFiles(final List<File> targets) {
        if (targets.isEmpty() || isRootList()) return;
        final Context context = getContext();
        String message = targets.size() == 1
            ? getString(R.string.files_delete_one, targets.get(0).getName())
            : getString(R.string.files_delete_many, targets.size());
        ContentDialog.confirm(context, message, () -> {
            clearSelection();
            preloaderDialog.show(R.string.removing_files);
            worker.execute(() -> {
                boolean ok = true;
                for (File file : targets) ok &= FileUtils.delete(file) || !file.exists();
                final boolean success = ok;
                runOnUi(() -> {
                    preloaderDialog.close();
                    if (!success) AppUtils.showToast(context, R.string.files_operation_failed);
                    refreshContent();
                });
            });
        });
    }

    // ---- helpers ----

    private void beginLongOperation(int textResId, Runnable onCancel) {
        FragmentActivity activity = getActivity();
        if (activity != null) activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        progressDialog.show(textResId, onCancel);
    }

    private void endLongOperation() {
        FragmentActivity activity = getActivity();
        if (activity != null) activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        progressDialog.close();
    }

    private void runOnUi(Runnable runnable) {
        Activity activity = getActivity();
        if (activity != null) activity.runOnUiThread(() -> {
            if (isAdded()) runnable.run();
        });
    }

    private int getIconFor(File file) {
        if (isRootList()) return R.drawable.container_drive;
        if (file.isDirectory()) return R.drawable.container_folder;
        String ext = FileUtils.getExtension(file.getName()).toLowerCase(Locale.ENGLISH);
        if (ext.equals("exe") || ext.equals("bat") || ext.equals("msi")) return R.drawable.container_file_window;
        if (ext.equals("dll")) return R.drawable.container_file_library;
        if (ext.equals("lnk")) return R.drawable.container_file_link;
        return R.drawable.container_file;
    }

    private String getSubtitle(File file) {
        if (isRootList()) {
            return getString(R.string.files_free_of, StringUtils.formatBytes(file.getFreeSpace()), StringUtils.formatBytes(file.getTotalSpace()));
        }
        String date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(file.lastModified()));
        return file.isDirectory() ? date : StringUtils.formatBytes(file.length()) + " · " + date;
    }

    private class FilesAdapter extends RecyclerView.Adapter<FilesAdapter.ViewHolder> {
        private final List<File> data;

        private class ViewHolder extends RecyclerView.ViewHolder {
            private final View item;
            private final ImageView imageView;
            private final TextView title;
            private final TextView subtitle;
            private final ImageView runButton;
            private final ImageView menuButton;

            private ViewHolder(View view) {
                super(view);
                item = view.findViewById(R.id.item_select);
                imageView = view.findViewById(R.id.ImageView);
                title = view.findViewById(R.id.TVTitle);
                subtitle = view.findViewById(R.id.TVSubtitle);
                runButton = view.findViewById(R.id.BTRun);
                menuButton = view.findViewById(R.id.BTMenu);
                View wineVersion = view.findViewById(R.id.TVWineVersion);
                if (wineVersion != null) wineVersion.setVisibility(View.GONE);
            }
        }

        FilesAdapter(List<File> data) {
            this.data = data;
        }

        @Override
        public int getItemViewType(int position) {
            return viewStyle.ordinal();
        }

        @NonNull
        @Override
        public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            int resource = viewType == ViewStyle.LIST.ordinal() ? R.layout.file_list_item : R.layout.file_grid_item;
            return new ViewHolder(LayoutInflater.from(parent.getContext()).inflate(resource, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position, @NonNull List<Object> payloads) {
            if (!payloads.isEmpty() && payloads.contains(PAYLOAD_SELECTION)) {
                bindSelection(holder, data.get(position));
                return;
            }
            onBindViewHolder(holder, position);
        }

        private void bindSelection(ViewHolder holder, File file) {
            if (holder.item != null) holder.item.setSelected(selectedPaths.contains(file.getPath()));
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            final File file = data.get(position);
            holder.imageView.setImageResource(getIconFor(file));
            holder.title.setText(isRootList() ? getRootLabel(file) : file.getName());
            holder.subtitle.setText(getSubtitle(file));
            holder.subtitle.setVisibility(View.VISIBLE);
            holder.runButton.setImageResource(R.drawable.icon_open);

            View.OnClickListener click = (v) -> {
                int pos = holder.getBindingAdapterPosition();
                if (pos == RecyclerView.NO_POSITION) return;
                File f = data.get(pos);
                if (!selectedPaths.isEmpty()) toggleSelection(f);
                else if (isRootList()) openFolder(f);
                else open(f);
            };
            View.OnLongClickListener longClick = (v) -> {
                int pos = holder.getBindingAdapterPosition();
                if (pos != RecyclerView.NO_POSITION) toggleSelection(data.get(pos));
                return true;
            };
            View target = holder.item != null ? holder.item : holder.itemView;
            target.setOnClickListener(click);
            target.setOnLongClickListener(longClick);
            holder.imageView.setOnClickListener(click);
            holder.imageView.setOnLongClickListener(longClick);
            holder.runButton.setOnClickListener(click);
            holder.menuButton.setOnClickListener((v) -> {
                int pos = holder.getBindingAdapterPosition();
                if (pos != RecyclerView.NO_POSITION) showItemMenu(v, data.get(pos));
            });
            bindSelection(holder, file);
        }

        @Override
        public int getItemCount() {
            return data.size();
        }
    }
}
