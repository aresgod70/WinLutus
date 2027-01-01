package com.winlator;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.MimeTypeMap;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;
import androidx.fragment.app.FragmentActivity;
import androidx.recyclerview.widget.RecyclerView;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import com.winlator.container.Container;
import com.winlator.container.ContainerManager;
import com.winlator.contentdialog.ContentDialog;
import com.winlator.contentdialog.TransferProgressDialog;
import com.winlator.core.AppUtils;
import com.winlator.core.Callback;
import com.winlator.core.DiscMount;
import com.winlator.core.FileUtils;
import com.winlator.core.NetDrives;
import com.winlator.core.InnoExtract;
import com.winlator.core.SevenZip;
import com.winlator.core.StringUtils;
import com.winlator.core.WineShortcuts;
import com.winlator.win32.MSIcon;
import com.winlator.win32.PEParser;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.DateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Files tab: a file manager for the device storage and for network shares (SMB, through the bundled
 * rclone, with the same server list as WFM). Archives are extracted and created by 7-Zip
 * ({@link SevenZip}, a native multi-threaded process), so extraction runs at native speed; archives
 * on a share are downloaded next to the destination first and removed after extraction.
 */
public class FilesFragment extends BaseFileManagerFragment<FilesFragment.Entry> {
    private static final String PAYLOAD_SELECTION = "selection";
    private static final String PAYLOAD_COUNT = "count";
    private static final int[] LEVELS = {0, 1, 3, 5, 7, 9};

    /** One row: a storage root, the Network folder, a server, a local file or a file on a share. */
    public static final class Entry {
        enum Kind { STORAGE_ROOT, NETWORK, SERVER, LOCAL, REMOTE }

        final Kind kind;
        final File file;
        final NetDrives.Server server;
        /** REMOTE: "share/dir/name"; SERVER: the folder to open first ("" = the share list) */
        final String path;
        final String name;
        final boolean dir;
        final long size;
        final long modified;
        /** Local or remote folders: number of children shown, or -1 if not counted yet. */
        int childCount = -1;

        private Entry(Kind kind, File file, NetDrives.Server server, String path, String name, boolean dir, long size, long modified) {
            this.kind = kind;
            this.file = file;
            this.server = server;
            this.path = path;
            this.name = name;
            this.dir = dir;
            this.size = size;
            this.modified = modified;
        }

        static Entry root(File file) {
            return new Entry(Kind.STORAGE_ROOT, file, null, "", file.getName(), true, 0, 0);
        }

        static Entry network() {
            return new Entry(Kind.NETWORK, null, null, "", "", true, 0, 0);
        }

        static Entry server(NetDrives.Server server) {
            return new Entry(Kind.SERVER, null, server, NetDrives.getHostPath(server.host), server.name, true, 0, 0);
        }

        static Entry local(File file, boolean dir) {
            return new Entry(Kind.LOCAL, file, null, "", file.getName(), dir, dir ? 0 : file.length(), file.lastModified());
        }

        static Entry remote(NetDrives.Server server, String dirPath, NetDrives.Item item) {
            return new Entry(Kind.REMOTE, null, server, NetDrives.join(dirPath, item.name), item.name, item.isDir, item.size, item.modified);
        }

        boolean isLocal() {
            return kind == Kind.LOCAL || kind == Kind.STORAGE_ROOT;
        }

        boolean isRemote() {
            return kind == Kind.REMOTE;
        }

        /** Folder of a REMOTE entry on its server. */
        String remoteParent() {
            int slash = path.lastIndexOf('/');
            return slash >= 0 ? path.substring(0, slash) : "";
        }

        String key() {
            switch (kind) {
                case NETWORK: return "net";
                case SERVER: return "s:" + server.name;
                case REMOTE: return "r:" + server.name + "/" + path;
                default: return "f:" + file.getPath();
            }
        }
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService iconLoader = Executors.newSingleThreadExecutor();
    private final ExecutorService remoteCounter = Executors.newSingleThreadExecutor();
    private final ExecutorService searchExecutor = Executors.newSingleThreadExecutor();
    private final ConcurrentHashMap<String, Integer> remoteChildCountCache = new ConcurrentHashMap<>();
    private static final LruCache<String, Bitmap> FILE_ICONS = new LruCache<>(256);
    private static final Set<String> FILES_WITHOUT_ICON = Collections.synchronizedSet(new HashSet<>());
    private final HashSet<String> selectedKeys = new HashSet<>();
    private List<Entry> entries = new ArrayList<>();
    private final ArrayList<Entry> clip = new ArrayList<>();
    private boolean clipMove;
    private HorizontalScrollView pathScroll;
    private LinearLayout pathBar;
    private LinearLayout actionBarView;
    private View actMove;
    private View actRename;
    private View actDelete;
    private View actMore;
    private boolean selectionMenuShown;
    private static final int MAX_RECENT = 8;
    private static final String PREF_SEARCH_HISTORY = "files_search_history";
    private static final int MAX_SEARCH_HISTORY = 8;
    private static final int MAX_SEARCH_RESULTS = 500;
    private View searchContainer;
    private EditText searchInput;
    private View clearSearchButton;
    private ProgressBar searchProgress;
    private View searchHistoryScroll;
    private LinearLayout searchHistoryList;
    private boolean searchMode;
    private String activeSearchQuery = "";
    private volatile int searchGeneration;
    private SwipeRefreshLayout swipeRefresh;
    private FrameLayout panelDock;
    private FrameLayout panelOverlay;
    private View panelScrim;
    private View sidePanel;
    private LinearLayout panelItems;
    private boolean panelDocked;
    private boolean overlayOpen;
    private List<File> panelRoots = new ArrayList<>();
    /** C: drives of the containers by folder; read from the worker threads too. */
    private volatile Map<File, Container> containerRoots = Collections.emptyMap();
    private List<NetDrives.Server> panelServers = new ArrayList<>();
    private static TransferProgressDialog sharedTransfer;
    private TransferProgressDialog transfer;
    private View transferBar;
    private NetDrives netDrives;
    private boolean showHidden;
    private volatile int loadGeneration;
    private final java.util.HashMap<String, android.os.Parcelable> folderScrollStates = new java.util.HashMap<>();
    private String pendingScrollToKey;

    /** Cancels a running copy/move/delete. */
    private static final class CopyTask {
        volatile boolean canceled;
        NetDrives.Job job;

        void cancel() {
            canceled = true;
            NetDrives.Job j = job;
            if (j != null) j.cancel();
        }
    }

    private static final String ARG_START_PATH = "start_path";
    public static final String ARG_PICK_MODE = "pick_mode";
    public static final String ARG_PICK_LABEL = "pick_label";
    public static final String ARG_PICK_EXTENSIONS = "pick_extensions";
    public static final String ARG_PICK_SAVE_NAME = "pick_save_name";
    public static final String ARG_PICK_MULTIPLE = "pick_multiple";
    public static final String ARG_PICK_REMEMBER = "pick_remember";
    public static final int PICK_NONE = 0, PICK_FOLDER = 1, PICK_FILE = 2, PICK_SAVE = 3;
    private String pendingStartPath;
    private int pickMode = PICK_NONE;
    private int pickLabel;
    private String[] pickExtensions;
    private String pickSaveName;
    private boolean pickMultiple;
    private String pickRemember;
    private LinearLayout pickBar;
    private TextView pickPath;
    private Button pickButton;

    /** The File Manager used to choose a folder or file, or where to save one (instead of the Android picker). */
    public static FilesFragment newPicker(Bundle args) {
        FilesFragment fragment = new FilesFragment();
        fragment.setArguments(args);
        return fragment;
    }

    /** startPath: a folder to open once the storages are known (null = the storage list). */
    public static FilesFragment newInstance(String startPath) {
        FilesFragment fragment = new FilesFragment();
        if (startPath != null) {
            Bundle args = new Bundle();
            args.putString(ARG_START_PATH, startPath);
            fragment.setArguments(args);
        }
        return fragment;
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Bundle args = getArguments();
        if (args != null && savedInstanceState == null) pendingStartPath = args.getString(ARG_START_PATH);
        if (args != null && args.getInt(ARG_PICK_MODE, PICK_NONE) != PICK_NONE) {
            pickMode = args.getInt(ARG_PICK_MODE);
            pickLabel = args.getInt(ARG_PICK_LABEL, 0);
            pickExtensions = args.getStringArray(ARG_PICK_EXTENSIONS);
            pickSaveName = args.getString(ARG_PICK_SAVE_NAME);
            pickMultiple = args.getBoolean(ARG_PICK_MULTIPLE, false);
            pickRemember = args.getString(ARG_PICK_REMEMBER, "files_pick_last_" + pickMode);
            if (savedInstanceState == null) pendingStartPath = preferences.getString(pickRemember, null);
        }
        viewStyle = ViewStyle.valueOf(preferences.getString("files_view_style", "LIST"));
        showHidden = preferences.getBoolean("files_show_hidden", false);
        netDrives = new NetDrives(requireContext());
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        worker.shutdown();
        iconLoader.shutdownNow();
        remoteCounter.shutdownNow();
        searchExecutor.shutdownNow();
        // rclone only runs while the tab is open (stopped off the UI thread: it may still be busy),
        // or until a transfer started here ends.
        // A picker opened over the Files tab shares rclone with it: leave it running.
        if (pickMode != PICK_NONE && getActivity() instanceof MainActivity
            && ((MainActivity)getActivity()).getCurrentFragment() instanceof FilesFragment) return;
        final NetDrives net = netDrives;
        Runnable stopNet = () -> Executors.newSingleThreadExecutor().execute(net::stop);
        if (transfer != null && transfer.isActive()) transfer.addOnFinished(stopNet);
        else stopNet.run();
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        LinearLayout root = (LinearLayout)super.onCreateView(inflater, container, savedInstanceState);
        pathScroll = (HorizontalScrollView)inflater.inflate(R.layout.files_path_bar, root, false);
        pathBar = pathScroll.findViewById(R.id.LLPath);
        root.addView(pathScroll, 1);

        searchContainer = inflater.inflate(R.layout.files_search_bar, root, false);
        searchInput = searchContainer.findViewById(R.id.ETSearch);
        clearSearchButton = searchContainer.findViewById(R.id.BTClearSearch);
        searchProgress = searchContainer.findViewById(R.id.PBSearching);
        searchHistoryScroll = searchContainer.findViewById(R.id.SVSearchHistory);
        searchHistoryList = searchContainer.findViewById(R.id.LLSearchHistory);
        searchContainer.findViewById(R.id.BTCloseSearch).setOnClickListener((v) -> closeSearch(true));
        clearSearchButton.setOnClickListener((v) -> {
            searchInput.setText("");
            searchInput.requestFocus();
            searchGeneration++;
            activeSearchQuery = "";
            searchProgress.setVisibility(View.GONE);
            updateSearchHistoryView();
        });
        searchInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN)) {
                performSearch(searchInput.getText().toString());
                return true;
            }
            return false;
        });
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override
            public void afterTextChanged(Editable s) {
                boolean empty = s == null || s.length() == 0;
                clearSearchButton.setVisibility(empty ? View.GONE : View.VISIBLE);
                if (searchMode && empty && activeSearchQuery.isEmpty()) {
                    updateSearchHistoryView();
                }
            }
        });
        root.addView(searchContainer, 2);

        ViewGroup listParent = (ViewGroup)recyclerView.getParent();
        int listIndex = listParent.indexOfChild(recyclerView);
        ViewGroup.LayoutParams listParams = recyclerView.getLayoutParams();
        listParent.removeView(recyclerView);
        swipeRefresh = new SwipeRefreshLayout(inflater.getContext());
        swipeRefresh.addView(recyclerView, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        swipeRefresh.setOnRefreshListener(() -> {
            remoteChildCountCache.clear();
            if (searchMode && !activeSearchQuery.isEmpty()) {
                swipeRefresh.setRefreshing(false);
                performSearch(activeSearchQuery);
            }
            else refreshContent();
        });
        listParent.addView(swipeRefresh, listIndex, listParams);

        transferBar = inflater.inflate(R.layout.files_transfer_bar, root, false);
        root.addView(transferBar);
        if (pickMode != PICK_NONE) root.addView(createPickBar(inflater.getContext()));

        actionBarView = (LinearLayout)inflater.inflate(R.layout.files_action_bar, root, false);
        root.addView(actionBarView);
        addAction(inflater, R.drawable.icon_popup_menu_copy, R.string.copy, (v) -> setClip(getSelected(), false));
        actMove = addAction(inflater, R.drawable.icon_popup_menu_cut, R.string.files_move, (v) -> setClip(getSelected(), true));
        actRename = addAction(inflater, R.drawable.icon_popup_menu_edit, R.string.rename, (v) -> {
            List<Entry> targets = getSelected();
            if (targets.size() == 1) rename(targets.get(0));
        });
        actDelete = addAction(inflater, R.drawable.icon_popup_menu_remove, R.string.files_delete, (v) -> deleteEntries(getSelected()));
        actMore = addAction(inflater, R.drawable.icon_list_item_menu_white, R.string.files_more, this::showMoreMenu);

        // [side panel | file list], plus an overlay slot for the panel on narrow screens.
        Context context = inflater.getContext();
        FrameLayout outer = new FrameLayout(context);
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        panelDock = new FrameLayout(context);
        row.addView(panelDock, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        row.addView(root, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
        outer.addView(row, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        panelScrim = new View(context);
        panelScrim.setBackgroundColor(0x80000000);
        panelScrim.setVisibility(View.GONE);
        panelScrim.setOnClickListener((v) -> closeOverlay());
        outer.addView(panelScrim, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        panelOverlay = new FrameLayout(context);
        panelOverlay.setElevation(16 * getResources().getDisplayMetrics().density);
        panelOverlay.setVisibility(View.GONE);
        outer.addView(panelOverlay, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));

        sidePanel = inflater.inflate(R.layout.files_side_panel, outer, false);
        panelItems = sidePanel.findViewById(R.id.LLPanelItems);
        applyPanelMode();
        return outer;
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (sidePanel != null) applyPanelMode();
    }

    // ---- side panel ----

    /** Docked on the left in landscape and on tablets; on portrait phones it slides in from the left as an overlay. */
    private void applyPanelMode() {
        Configuration config = getResources().getConfiguration();
        panelDocked = config.orientation == Configuration.ORIENTATION_LANDSCAPE || config.smallestScreenWidthDp >= 600;
        ViewGroup parent = (ViewGroup)sidePanel.getParent();
        if (parent != null) parent.removeView(sidePanel);
        overlayOpen = false;
        panelScrim.animate().cancel();
        panelOverlay.animate().cancel();
        panelScrim.setAlpha(1f);
        panelOverlay.setTranslationX(0f);
        panelScrim.setVisibility(View.GONE);
        panelOverlay.setVisibility(View.GONE);
        float density = getResources().getDisplayMetrics().density;
        View scroll = sidePanel.findViewById(R.id.SVPanel);
        ViewGroup.LayoutParams scrollParams = scroll.getLayoutParams();
        scrollParams.width = (int)(260 * density);
        scrollParams.height = ViewGroup.LayoutParams.MATCH_PARENT;
        scroll.setLayoutParams(scrollParams);
        sidePanel.findViewById(R.id.VPanelDivider).setVisibility(View.VISIBLE);

        if (panelDocked) {
            panelDock.addView(sidePanel, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
            panelDock.setVisibility(preferences.getBoolean("files_side_panel", true) ? View.VISIBLE : View.GONE);
        }
        else {
            panelOverlay.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START));
            panelOverlay.addView(sidePanel, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
            panelDock.setVisibility(View.GONE);
        }
        updatePanel();
    }

    private void togglePanel() {
        if (panelDocked) {
            boolean show = panelDock.getVisibility() != View.VISIBLE;
            preferences.edit().putBoolean("files_side_panel", show).apply();
            panelDock.setVisibility(show ? View.VISIBLE : View.GONE);
        }
        else if (overlayOpen) closeOverlay();
        else {
            overlayOpen = true;
            updatePanel();
            float panelWidth = 260 * getResources().getDisplayMetrics().density;
            panelScrim.animate().cancel();
            panelOverlay.animate().cancel();
            panelScrim.setAlpha(0f);
            panelScrim.setVisibility(View.VISIBLE);
            panelScrim.animate().alpha(1f).setDuration(180).start();

            panelOverlay.setTranslationX(-panelWidth);
            panelOverlay.setVisibility(View.VISIBLE);
            panelOverlay.animate().translationX(0f).setDuration(200).start();
        }
    }

    private void closeOverlay() {
        if (!overlayOpen) return;
        overlayOpen = false;
        float panelWidth = panelOverlay.getWidth() > 0 ? panelOverlay.getWidth() : 260 * getResources().getDisplayMetrics().density;
        panelScrim.animate().cancel();
        panelOverlay.animate().cancel();
        panelScrim.animate().alpha(0f).setDuration(160).withEndAction(() -> {
            if (!overlayOpen) panelScrim.setVisibility(View.GONE);
        }).start();
        panelOverlay.animate().translationX(-panelWidth).setDuration(180).withEndAction(() -> {
            if (!overlayOpen) panelOverlay.setVisibility(View.GONE);
        }).start();
    }

    private void setStack(List<Entry> stack) {
        if (searchMode) closeSearch(false);
        clearSelection();
        folderStack.clear();
        folderStack.addAll(stack);
        closeOverlay();
        refreshContent();
    }

    private void updatePanel() {
        Context context = getContext();
        if (panelItems == null || context == null) return;
        panelItems.removeAllViews();
        Entry c = current();

        View home = addPanelItem(R.drawable.icon_action_bar_home, getString(R.string.home), null, (v) -> setStack(new ArrayList<>()));
        ((ImageView)home.findViewById(R.id.ImageView)).setColorFilter(resolveAttr(context, R.attr.colorSecondaryText, true));

        for (File root : addPanelHeader(R.string.files_storage, "storage") ? panelRoots : new ArrayList<File>()) {
            View item = addPanelItem(R.drawable.container_drive, getRootLabel(root),
                getString(R.string.files_free_of, StringUtils.formatBytes(root.getFreeSpace()), StringUtils.formatBytes(root.getTotalSpace())), (v) -> setStack(new ArrayList<>(Arrays.asList(Entry.root(root)))));
            long total = root.getTotalSpace();
            if (total > 0) {
                int percent = (int)((total - root.getFreeSpace()) * 100 / total);
                TextView percentView = item.findViewById(R.id.TVPercent);
                percentView.setText(percent + "%");
                percentView.setVisibility(View.VISIBLE);
                ProgressBar usage = item.findViewById(R.id.PBUsage);
                usage.setProgress(percent);
                usage.setVisibility(View.VISIBLE);
            }
            item.setOnLongClickListener((v) -> {
                showStorageMenu(v, root);
                return true;
            });
        }

        if (!containerRoots.isEmpty() && addPanelHeader(R.string.containers, "containers")) {
            for (File root : containerRoots.keySet()) {
                View item = addPanelItem(isDiscDrive(root) ? R.drawable.files_type_disc : R.drawable.container_drive, getRootLabel(root), getContainerDriveText(root),
                    (v) -> setStack(new ArrayList<>(Arrays.asList(Entry.root(root)))));
                item.setOnLongClickListener((v) -> {
                    showStorageMenu(v, root);
                    return true;
                });
            }
        }

        if (addPanelHeader(R.string.files_network, "network")) {
            if (panelServers.isEmpty()) {
                addPanelItem(R.drawable.icon_network, getString(R.string.files_network), getString(R.string.files_network_subtitle), (v) -> setStack(new ArrayList<>(Arrays.asList(Entry.network()))));
            }
            for (NetDrives.Server server : panelServers) {
                View serverItem = addPanelItem(R.drawable.container_drive, server.name, NetDrives.cleanHost(server.host),
                    (v) -> setStack(new ArrayList<>(Arrays.asList(Entry.network(), Entry.server(server)))));
                serverItem.setOnLongClickListener((v) -> {
                    showItemMenu(v, Entry.server(server));
                    return true;
                });
            }
        }

        ArrayList<String> bookmarks = loadKeys(PREF_BOOKMARKS);
        if (!bookmarks.isEmpty() && addPanelHeader(R.string.files_bookmarks, "bookmarks")) {
            final LinearLayout bookmarkContainer = new LinearLayout(context);
            bookmarkContainer.setOrientation(LinearLayout.VERTICAL);
            bookmarkContainer.setClipChildren(false);
            panelItems.addView(bookmarkContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            final ArrayList<String> visibleBookmarkKeys = new ArrayList<>();
            for (final String key : bookmarks) {
                String label = recentLabel(key);
                if (label == null) continue;
                visibleBookmarkKeys.add(key);
                int slash = label.lastIndexOf('/');
                View item = addPanelItem(bookmarkContainer, R.drawable.container_folder_favorites,
                    slash >= 0 ? label.substring(slash + 1) : label, label, (v) -> openLocation(key, false));
                attachBookmarkDragAndLongPress(item, bookmarkContainer, visibleBookmarkKeys, key);
            }
        }

        String currentKey = c != null ? recentKey(c) : null;
        ArrayList<String> recentKeys = new ArrayList<>();
        ArrayList<String> recentLabels = new ArrayList<>();
        ArrayList<String> recent = loadRecent();
        if (currentKey != null && recent.remove(currentKey)) recent.add(0, currentKey);
        for (String key : recent) {
            String label = recentLabel(key);
            if (label == null) continue;
            recentKeys.add(key);
            recentLabels.add(label);
        }
        if (!recentKeys.isEmpty() && addPanelHeader(R.string.files_recent, "recent")) {
            for (int i = 0; i < recentKeys.size(); i++) {
                final String key = recentKeys.get(i);
                String label = recentLabels.get(i);
                int slash = label.lastIndexOf('/');
                View item = addPanelItem(R.drawable.icon_folder_3d, slash >= 0 ? label.substring(slash + 1) : label, label, (v) -> {
                    if (key.equals(currentKey)) closeOverlay();
                    else openRecent(key);
                });
                item.setOnLongClickListener((v) -> {
                    PopupMenu popup = new PopupMenu(requireContext(), v, Gravity.END);
                    popup.getMenu().add(0, 1, 0, R.string.files_add_bookmark);
                    popup.setOnMenuItemClickListener((menuItem) -> {
                        addBookmarkKey(key);
                        return true;
                    });
                    popup.show();
                    return true;
                });
            }
        }
    }

    /** Adds a section header that collapses/expands the section; returns whether it is expanded. */
    private boolean addPanelHeader(int textResId, String section) {
        final String prefKey = "files_panel_collapsed_" + section;
        boolean expanded = !preferences.getBoolean(prefKey, false);
        TextView header = (TextView)LayoutInflater.from(getContext()).inflate(R.layout.files_panel_header, panelItems, false);
        header.setText((expanded ? "\u25BE  " : "\u25B8  ") + getString(textResId));
        header.setBackgroundResource(resolveAttr(requireContext(), android.R.attr.selectableItemBackground, false));
        header.setOnClickListener((v) -> {
            preferences.edit().putBoolean(prefKey, expanded).apply();
            updatePanel();
        });
        panelItems.addView(header);
        return expanded;
    }

    private void showStorageMenu(View anchor, final File root) {
        final boolean primary = root.equals(Environment.getExternalStorageDirectory());
        PopupMenu popup = new PopupMenu(requireContext(), anchor);
        popup.getMenu().add(0, 1, 0, R.string.files_open);
        if (!containerRoots.containsKey(root)) popup.getMenu().add(0, 2, 0, primary ? R.string.files_storage_settings : R.string.files_eject);
        final Container container = containerRoots.get(root);
        final String mounted = container != null ? DiscMount.getMounted(container) : null;
        if (mounted != null) popup.getMenu().add(0, 3, 0, getString(R.string.files_unmount_disc, mounted.substring(mounted.lastIndexOf('\\') + 1)));
        popup.setOnMenuItemClickListener((menuItem) -> {
            if (menuItem.getItemId() == 1) setStack(new ArrayList<>(Arrays.asList(Entry.root(root))));
            else if (menuItem.getItemId() == 3) unmountDisc(container);
            else openStorageSettings(root, primary);
            return true;
        });
        popup.show();
    }

    /** Apps cannot unmount volumes; the system page of the volume has Unmount. */
    private void openStorageSettings(File root, boolean primary) {
        closeOverlay();
        if (!primary) {
            Intent intent = new Intent("android.provider.action.DOCUMENT_ROOT_SETTINGS");
            intent.setDataAndType(DocumentsContract.buildRootUri("com.android.externalstorage.documents", root.getName()), DocumentsContract.Root.MIME_TYPE_ITEM);
            try {
                startActivity(intent);
                return;
            }
            catch (ActivityNotFoundException | SecurityException e) {
                // fall back to the storage list
            }
        }
        for (String action : new String[]{Settings.ACTION_INTERNAL_STORAGE_SETTINGS, Settings.ACTION_SETTINGS}) {
            try {
                startActivity(new Intent(action));
                return;
            }
            catch (ActivityNotFoundException | SecurityException e) {
                // try the next one
            }
        }
    }

    private View addPanelItem(int iconResId, String title, String subtitle, View.OnClickListener listener) {
        return addPanelItem(panelItems, iconResId, title, subtitle, listener);
    }

    private View addPanelItem(ViewGroup container, int iconResId, String title, String subtitle, View.OnClickListener listener) {
        View item = LayoutInflater.from(getContext()).inflate(R.layout.files_panel_item, container, false);
        ((ImageView)item.findViewById(R.id.ImageView)).setImageResource(iconResId);
        ((TextView)item.findViewById(R.id.TVTitle)).setText(title);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView subtitleView = item.findViewById(R.id.TVSubtitle);
            subtitleView.setText(subtitle);
            subtitleView.setVisibility(View.VISIBLE);
        }
        item.setOnClickListener(listener);
        container.addView(item);
        return item;
    }

    /**
     * Enables drag-to-reorder on bookmark items after a long press.
     * Releasing without dragging shows the Remove bookmark popup; dragging reorders and saves.
     */
    private void attachBookmarkDragAndLongPress(final View item, final LinearLayout container,
                                                final ArrayList<String> visibleKeys, final String key) {
        final Context context = requireContext();
        final int touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        final int longPressTimeout = ViewConfiguration.getLongPressTimeout();
        final float liftPx = 8f * getResources().getDisplayMetrics().density;

        item.setOnTouchListener(new View.OnTouchListener() {
            private float downRawX;
            private float downRawY;
            private float anchorRawY;
            private boolean longPressed;
            private boolean moved;
            private boolean canceledByScroll;

            private final Runnable longPressRunnable = () -> {
                longPressed = true;
                moved = false;
                anchorRawY = downRawY;
                item.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                item.setPressed(false);
                if (container.getParent() != null) container.getParent().requestDisallowInterceptTouchEvent(true);
                item.setAlpha(0.92f);
                item.setScaleX(1.02f);
                item.setScaleY(1.02f);
                item.setTranslationZ(liftPx);
            };

            private void finishDrag(boolean showMenuIfStatic) {
                item.removeCallbacks(longPressRunnable);
                if (container.getParent() != null) container.getParent().requestDisallowInterceptTouchEvent(false);
                item.setAlpha(1f);
                item.setScaleX(1f);
                item.setScaleY(1f);
                item.setTranslationY(0f);
                item.setTranslationZ(0f);
                boolean wasMoved = moved;
                longPressed = false;
                moved = false;
                if (wasMoved) {
                    saveBookmarkOrder(visibleKeys);
                }
                else if (showMenuIfStatic && isAdded()) {
                    PopupMenu popup = new PopupMenu(requireContext(), item, Gravity.END);
                    popup.getMenu().add(0, 1, 0, R.string.files_remove_bookmark);
                    popup.setOnMenuItemClickListener((menuItem) -> {
                        removeBookmark(key);
                        return true;
                    });
                    popup.show();
                }
            }

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = event.getRawX();
                        downRawY = event.getRawY();
                        anchorRawY = downRawY;
                        longPressed = false;
                        moved = false;
                        canceledByScroll = false;
                        v.setPressed(true);
                        v.postDelayed(longPressRunnable, longPressTimeout);
                        return true;

                    case MotionEvent.ACTION_MOVE:
                        if (!longPressed) {
                            if (Math.abs(event.getRawX() - downRawX) > touchSlop
                                || Math.abs(event.getRawY() - downRawY) > touchSlop) {
                                v.removeCallbacks(longPressRunnable);
                                v.setPressed(false);
                                canceledByScroll = true;
                                return false;
                            }
                            return true;
                        }

                        if (!moved && Math.abs(event.getRawY() - downRawY) > touchSlop) moved = true;
                        float dy = event.getRawY() - anchorRawY;
                        v.setTranslationY(dy);

                        int idx = container.indexOfChild(v);
                        if (idx >= 0 && container.getChildCount() > 1) {
                            if (dy < 0 && idx > 0) {
                                View prev = container.getChildAt(idx - 1);
                                float threshold = prev.getHeight() * 0.5f;
                                if (-dy > threshold && threshold > 0) {
                                    // Move the sibling rather than v so v keeps the active touch target.
                                    container.removeViewAt(idx - 1);
                                    container.addView(prev, idx);
                                    Collections.swap(visibleKeys, idx, idx - 1);
                                    anchorRawY -= prev.getHeight();
                                    v.setTranslationY(event.getRawY() - anchorRawY);
                                    moved = true;
                                }
                            }
                            else if (dy > 0 && idx < container.getChildCount() - 1) {
                                View next = container.getChildAt(idx + 1);
                                float threshold = next.getHeight() * 0.5f;
                                if (dy > threshold && threshold > 0) {
                                    // Move the sibling rather than v so v keeps the active touch target.
                                    container.removeViewAt(idx + 1);
                                    container.addView(next, idx);
                                    Collections.swap(visibleKeys, idx, idx + 1);
                                    anchorRawY += next.getHeight();
                                    v.setTranslationY(event.getRawY() - anchorRawY);
                                    moved = true;
                                }
                            }
                        }
                        return true;

                    case MotionEvent.ACTION_UP:
                        v.removeCallbacks(longPressRunnable);
                        v.setPressed(false);
                        if (longPressed) {
                            finishDrag(true);
                        }
                        else if (!canceledByScroll) {
                            v.performClick();
                        }
                        return true;

                    case MotionEvent.ACTION_CANCEL:
                        v.removeCallbacks(longPressRunnable);
                        v.setPressed(false);
                        if (longPressed) finishDrag(false);
                        return false;
                }
                return false;
            }
        });
    }

    private void saveBookmarkOrder(List<String> reorderedVisible) {
        ArrayList<String> existing = loadKeys(PREF_BOOKMARKS);
        ArrayList<String> updated = new ArrayList<>(reorderedVisible);
        for (String key : existing) {
            if (!updated.contains(key)) updated.add(key);
        }
        saveKeys(PREF_BOOKMARKS, updated);
    }

    private File findRoot(File file) {
        File best = null;
        String path = file.getPath();
        ArrayList<File> roots = new ArrayList<>(panelRoots);
        roots.addAll(containerRoots.keySet());
        for (File root : roots) {
            String rootPath = root.getPath();
            if ((path.equals(rootPath) || path.startsWith(rootPath + "/")) && (best == null || rootPath.length() > best.getPath().length())) best = root;
        }
        return best;
    }

    // ---- recent folders: "f:<path>" or "r:<server>\n<path>" ----

    private static String recentKey(Entry entry) {
        if (entry.kind == Entry.Kind.LOCAL) return "f:" + entry.file.getPath();
        if ((entry.kind == Entry.Kind.REMOTE || entry.kind == Entry.Kind.SERVER) && !entry.path.isEmpty()) return "r:" + entry.server.name + "\n" + entry.path;
        return null;
    }

    private static final String PREF_RECENT = "files_recent";
    private static final String PREF_BOOKMARKS = "files_bookmarks";

    private ArrayList<String> loadRecent() {
        return loadKeys(PREF_RECENT);
    }

    private void saveRecent(List<String> keys) {
        saveKeys(PREF_RECENT, keys);
    }

    private ArrayList<String> loadKeys(String prefName) {
        return com.winlator.core.WinlutusConfigStore.loadFileManagerList(preferences, prefName);
    }

    private void saveKeys(String prefName, List<String> keys) {
        com.winlator.core.WinlutusConfigStore.saveFileManagerList(preferences, prefName, keys);
    }

    private void addBookmark(Entry entry) {
        addBookmarkKey(recentKey(entry));
    }

    private void addBookmarkKey(String key) {
        if (key == null) return;
        ArrayList<String> keys = loadKeys(PREF_BOOKMARKS);
        if (!keys.contains(key)) {
            keys.add(key);
            saveKeys(PREF_BOOKMARKS, keys);
        }
        AppUtils.showToast(getContext(), R.string.files_bookmarked);
        updatePanel();
    }

    private void removeBookmark(String key) {
        ArrayList<String> keys = loadKeys(PREF_BOOKMARKS);
        if (keys.remove(key)) saveKeys(PREF_BOOKMARKS, keys);
        updatePanel();
    }

    private void addRecent(Entry entry) {
        String key = recentKey(entry);
        if (key == null) return;
        ArrayList<String> keys = loadRecent();
        keys.remove(key);
        keys.add(0, key);
        while (keys.size() > MAX_RECENT) keys.remove(keys.size() - 1);
        saveRecent(keys);
    }

    private void removeRecent(String key) {
        ArrayList<String> keys = loadRecent();
        if (keys.remove(key)) saveRecent(keys);
    }

    private String recentLabel(String key) {
        if (key.startsWith("f:")) {
            File dir = new File(key.substring(2));
            return displayPath(dir);
        }
        int newline = key.indexOf('\n');
        return newline > 2 ? key.substring(2, newline) + "/" + key.substring(newline + 1) : null;
    }

    private void openRecent(String key) {
        openLocation(key, true);
    }

    /** Opens a "f:"/"r:" location; a missing one is dropped from the recent list (bookmarks stay). */
    private void openLocation(String key, boolean recent) {
        ArrayList<Entry> stack = new ArrayList<>();
        if (key.startsWith("f:")) {
            File dir = new File(key.substring(2));
            File root = findRoot(dir);
            if (!dir.isDirectory() || root == null) {
                if (recent) removeRecent(key);
                AppUtils.showToast(getContext(), R.string.files_folder_missing);
                updatePanel();
                return;
            }
            stack.add(Entry.root(root));
            String rel = dir.getPath().substring(root.getPath().length());
            File folder = root;
            for (String part : rel.split("/")) {
                if (part.isEmpty()) continue;
                folder = new File(folder, part);
                stack.add(Entry.local(folder, true));
            }
        }
        else {
            int newline = key.indexOf('\n');
            String name = key.substring(2, newline);
            String path = key.substring(newline + 1);
            NetDrives.Server server = null;
            for (NetDrives.Server s : panelServers) {
                if (s.name.equals(name)) server = s;
            }
            if (server == null) {
                if (recent) removeRecent(key);
                AppUtils.showToast(getContext(), R.string.files_folder_missing);
                updatePanel();
                return;
            }
            Entry serverEntry = Entry.server(server);
            stack.add(Entry.network());
            stack.add(serverEntry);
            String base = serverEntry.path;
            if (!path.equals(base)) {
                if (base.isEmpty() || path.startsWith(base + "/")) {
                    String dir = base;
                    for (String part : path.substring(base.isEmpty() ? 0 : base.length() + 1).split("/")) {
                        if (part.isEmpty()) continue;
                        dir = NetDrives.join(dir, part);
                        stack.add(new Entry(Entry.Kind.REMOTE, null, server, dir, part, true, 0, 0));
                    }
                }
                else {
                    int slash = path.lastIndexOf('/');
                    stack.add(new Entry(Entry.Kind.REMOTE, null, server, path, slash >= 0 ? path.substring(slash + 1) : path, true, 0, 0));
                }
            }
        }
        setStack(stack);
    }

    private View addAction(LayoutInflater inflater, int iconResId, int textResId, View.OnClickListener listener) {
        View view = inflater.inflate(R.layout.files_action_item, actionBarView, false);
        ImageView icon = view.findViewById(R.id.ImageView);
        icon.setImageResource(iconResId);
        icon.setColorFilter(Color.WHITE);
        ((TextView)view.findViewById(R.id.TVTitle)).setText(textResId);
        view.setOnClickListener(listener);
        actionBarView.addView(view);
        return view;
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        // A transfer started in an earlier File Manager view keeps going: take it over.
        if (sharedTransfer != null && sharedTransfer.isActive() && sharedTransfer.getActivity() == requireActivity()) {
            transfer = sharedTransfer;
            transfer.setBar(transferBar);
        }
        else {
            transfer = new TransferProgressDialog(requireActivity(), transferBar);
            sharedTransfer = transfer;
        }
        View selectionOptions = view.findViewById(R.id.LLSelectionOptions);
        if (selectionOptions != null) selectionOptions.setVisibility(View.GONE);
        View filter = view.findViewById(R.id.LLFilter);
        if (filter != null) filter.setVisibility(View.GONE);
        super.onViewCreated(view, savedInstanceState);
        updateSelectionBar();
    }

    // ---- location ----

    private Entry current() {
        return !folderStack.isEmpty() ? folderStack.peek() : null;
    }

    /** The local folder shown, or null. */
    private File currentLocalDir() {
        Entry c = current();
        return c != null && c.isLocal() ? c.file : null;
    }

    /** The server folder shown ("" = share list), or null when not on a share. */
    private String currentRemotePath() {
        Entry c = current();
        if (c == null) return null;
        if (c.kind == Entry.Kind.SERVER || c.kind == Entry.Kind.REMOTE) return c.path;
        return null;
    }

    /** Whether files can be created/pasted here. */
    private boolean isWritableLocation() {
        if (currentLocalDir() != null) return true;
        String remote = currentRemotePath();
        return remote != null && !remote.isEmpty();
    }

    // ---- listing ----

    private final Map<String, String> rootLabels = new ConcurrentHashMap<>();

    /** Internal storage, SD cards and USB drives. getExternalFilesDirs() leaves USB OTG volumes out. */
    private ArrayList<File> getStorageRoots() {
        ArrayList<File> roots = new ArrayList<>();
        File primary = Environment.getExternalStorageDirectory();
        roots.add(primary);
        Context context = getContext();
        if (context == null) return roots;

        StorageManager storageManager = (StorageManager)context.getSystemService(Context.STORAGE_SERVICE);
        if (storageManager != null) {
            for (StorageVolume volume : storageManager.getStorageVolumes()) {
                if (volume.isPrimary() || !Environment.MEDIA_MOUNTED.equals(volume.getState()) && !Environment.MEDIA_MOUNTED_READ_ONLY.equals(volume.getState())) continue;
                File dir = getVolumeDirectory(volume);
                if (dir == null || containsRoot(roots, dir)) continue;
                roots.add(dir);
                String description = volume.getDescription(context);
                if (description != null && !description.isEmpty()) rootLabels.put(dir.getPath(), description);
            }
        }

        for (String path : FileUtils.getExternalStoragePaths(context)) {
            File dir = new File(path);
            if (!containsRoot(roots, dir)) roots.add(dir);
        }

        File[] mounts = new File("/storage").listFiles();
        if (mounts != null) {
            for (File dir : mounts) {
                String name = dir.getName();
                if (name.equals("emulated") || name.equals("self") || !dir.isDirectory() || !dir.canRead()) continue;
                if (!containsRoot(roots, dir)) roots.add(dir);
            }
        }
        return roots;
    }

    /** The containers as they are now: they can be added, renamed or removed while this view exists. */
    private Map<File, Container> findContainerRoots() {
        LinkedHashMap<File, Container> roots = new LinkedHashMap<>();
        Context context = getContext();
        if (context == null) return roots;
        ArrayList<Container> containers = new ArrayList<>(new ContainerManager(context).getContainers());
        containers.sort((a, b) -> Integer.compare(a.id, b.id));
        for (Container container : containers) {
            File dir = new File(container.getRootDir(), ".wine/drive_c");
            if (dir.isDirectory()) roots.put(dir, container);
            File disc = DiscMount.getDrive(container);
            if (disc != null) roots.put(disc, container);
        }
        return roots;
    }

    private static boolean isDiscDrive(File root) {
        return root.getName().equals("drive_x");
    }

    private String getContainerDriveText(File root) {
        return getString(isDiscDrive(root) ? R.string.files_drive_x : R.string.files_drive_c);
    }

    /** The container whose C: or X: drive holds the file, or null. */
    private Container containerOf(File file) {
        for (Map.Entry<File, Container> entry : containerRoots.entrySet()) {
            if (file.getPath().startsWith(entry.getKey().getPath() + "/")) return entry.getValue();
        }
        return null;
    }

    /** C:\\windows itself or something in it: Wine and the container's components live there. */
    private boolean isContainerSystemFile(Entry entry) {
        if (entry.file == null || containerOf(entry.file) == null) return false;
        for (File root : containerRoots.keySet()) {
            if (isDiscDrive(root)) continue;
            String windows = new File(root, "windows").getPath();
            if (entry.file.getPath().equals(windows) || entry.file.getPath().startsWith(windows + "/")) return true;
        }
        return false;
    }

    /** A linked folder (Documents of a container can be the one of the phone): not followed into by copies and searches. */
    private static boolean isLinkedFolder(File file) {
        return FileUtils.isSymlink(file) && file.isDirectory();
    }

    private static boolean containsRoot(ArrayList<File> roots, File dir) {
        for (File root : roots) if (root.getPath().equals(dir.getPath())) return true;
        return false;
    }

    private static File getVolumeDirectory(StorageVolume volume) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return volume.getDirectory();
        try {
            return (File)StorageVolume.class.getMethod("getPathFile").invoke(volume);
        }
        catch (Exception e) {
            String uuid = volume.getUuid();
            return uuid != null ? new File("/storage/" + uuid) : null;
        }
    }

    private String getRootLabel(File root) {
        Container container = containerRoots.get(root);
        if (container != null) return isDiscDrive(root) ? container.getName() + " (X:)" : container.getName();
        if (root.equals(Environment.getExternalStorageDirectory())) return getString(R.string.files_internal_storage);
        String description = rootLabels.get(root.getPath());
        if (description != null) return description + " (" + root.getName() + ")";
        return getString(R.string.files_sd_card) + " (" + root.getName() + ")";
    }

    @Override
    public void refreshContent() {
        super.refreshContent();
        final Activity activity = getActivity();
        if (activity == null) return;
        final Entry location = current();
        final int generation = ++loadGeneration;
        final boolean hidden = showHidden;
        final boolean network = location != null && (location.kind == Entry.Kind.SERVER || location.kind == Entry.Kind.REMOTE);
        if (network) {
            // An unreachable server can take a while to fail: let the user give up and go back.
            preloaderDialog.setOnCancelListener(() -> {
                preloaderDialog.setOnCancelListener(null);
                if (generation != loadGeneration) return;
                loadGeneration++;
                if (!folderStack.isEmpty() && folderStack.peek() == location) folderStack.pop();
                refreshContent();
            });
            preloaderDialog.show(R.string.files_connecting);
        }

        Executors.newSingleThreadExecutor().execute(() -> {
            ArrayList<Entry> list = new ArrayList<>();
            String error = null;
            final ArrayList<File> roots = getStorageRoots();
            final Map<File, Container> containers = findContainerRoots();
            final ArrayList<NetDrives.Server> servers = NetDrives.loadServers();
            if (location == null) {
                for (File root : roots) list.add(Entry.root(root));
                for (File root : containers.keySet()) list.add(Entry.root(root));
                list.add(Entry.network());
            }
            else if (location.kind == Entry.Kind.NETWORK) {
                for (NetDrives.Server server : servers) list.add(Entry.server(server));
            }
            else if (network) {
                try {
                    for (NetDrives.Item item : netDrives.list(location.server, location.path)) {
                        if (hidden || !item.name.startsWith(".")) {
                            Entry entry = Entry.remote(location.server, location.path, item);
                            if (entry.dir) {
                                Integer cached = remoteChildCountCache.get(remoteCountCacheKey(entry, hidden));
                                if (cached != null) entry.childCount = cached;
                            }
                            list.add(entry);
                        }
                    }
                    if (location.kind == Entry.Kind.REMOTE) {
                        remoteChildCountCache.put(remoteCountCacheKey(location, hidden), list.size());
                    }
                }
                catch (NetDrives.NetException e) {
                    error = e.getMessage();
                }
            }
            else {
                File[] children = location.file.listFiles();
                if (children != null) {
                    for (File child : children) {
                        if (!hidden && child.getName().startsWith(".")) continue;
                        boolean dir = child.isDirectory();
                        Entry entry = Entry.local(child, dir);
                        if (dir) entry.childCount = countChildren(child, hidden);
                        list.add(entry);
                    }
                }
                list.sort((a, b) -> {
                    int value = Boolean.compare(b.dir, a.dir);
                    return value != 0 ? value : a.name.compareToIgnoreCase(b.name);
                });
            }

            final String loadError = error;
            containerRoots = containers;
            activity.runOnUiThread(() -> {
                if (generation != loadGeneration || !isAdded()) return;
                if (preloaderDialog.isShowing()) preloaderDialog.close();
                preloaderDialog.setOnCancelListener(null);
                if (swipeRefresh != null) swipeRefresh.setRefreshing(false);
                entries = list;
                HashSet<String> keys = new HashSet<>();
                for (Entry entry : entries) keys.add(entry.key());
                selectedKeys.retainAll(keys);
                final FilesAdapter adapter = new FilesAdapter(entries);
                recyclerView.setAdapter(adapter);
                restoreOrScrollToExitedFolder(location, entries);
                if (network && loadError == null) startRemoteFolderCounting(activity, adapter, entries, generation, hidden);
                emptyTextView.setText(location != null && location.kind == Entry.Kind.NETWORK
                    ? R.string.files_no_servers : R.string.no_items_to_display);
                emptyTextView.setVisibility(entries.isEmpty() ? View.VISIBLE : View.GONE);
                updateSelectionBar();
                updatePathBar();
                panelRoots = roots;
                panelServers = servers;
                if (location != null && loadError == null) addRecent(location);
                updatePanel();
                if (pendingStartPath != null) {
                    String startPath = pendingStartPath;
                    pendingStartPath = null;
                    if (new File(startPath).isDirectory() && findRoot(new File(startPath)) != null) openLocation("f:" + startPath, false);
                }
                if (loadError != null) ContentDialog.alert(getContext(), getString(R.string.files_network_error, loadError), null);
            });
        });
    }

    private static String remoteCountCacheKey(Entry entry, boolean hidden) {
        return entry.key() + "|" + (hidden ? "1" : "0");
    }

    /** Counts children of remote subfolders serially in the background to stay within SMB connection limits. */
    private void startRemoteFolderCounting(final Activity activity, final FilesAdapter adapter,
                                           final List<Entry> list, final int generation, final boolean hidden) {
        final ArrayList<Entry> dirs = new ArrayList<>();
        final ArrayList<Integer> positions = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            Entry entry = list.get(i);
            if (entry.kind == Entry.Kind.REMOTE && entry.dir && entry.childCount < 0) {
                dirs.add(entry);
                positions.add(i);
            }
        }
        if (dirs.isEmpty()) return;

        try {
            remoteCounter.execute(() -> {
                int consecutiveErrors = 0;
                for (int i = 0; i < dirs.size(); i++) {
                    if (generation != loadGeneration || !isAdded()) return;
                    if (transfer != null && transfer.isActive()) return;
                    final Entry entry = dirs.get(i);
                    final int pos = positions.get(i);
                    final String cacheKey = remoteCountCacheKey(entry, hidden);
                    Integer cached = remoteChildCountCache.get(cacheKey);
                    int count;
                    if (cached != null) {
                        count = cached;
                    }
                    else {
                        try {
                            List<NetDrives.Item> children = netDrives.list(entry.server, entry.path);
                            if (generation != loadGeneration || !isAdded()) return;
                            if (hidden) count = children.size();
                            else {
                                count = 0;
                                for (NetDrives.Item item : children) {
                                    if (!item.name.startsWith(".")) count++;
                                }
                            }
                            remoteChildCountCache.put(cacheKey, count);
                            consecutiveErrors = 0;
                        }
                        catch (NetDrives.NetException e) {
                            consecutiveErrors++;
                            if (consecutiveErrors >= 3) return;
                            continue;
                        }
                    }
                    final int finalCount = count;
                    activity.runOnUiThread(() -> {
                        if (generation != loadGeneration || !isAdded()) return;
                        entry.childCount = finalCount;
                        if (pos < adapter.getItemCount()) adapter.notifyItemChanged(pos, PAYLOAD_COUNT);
                    });
                }
            });
        }
        catch (RejectedExecutionException ignored) {
            // Fragment is closing.
        }
    }

    private static int countChildren(File dir, boolean hidden) {
        String[] names = dir.list();
        if (names == null) return -1;
        if (hidden) return names.length;
        int count = 0;
        for (String name : names) {
            if (!name.startsWith(".")) count++;
        }
        return count;
    }

    private void updateTitle() {
        AppCompatActivity activity = (AppCompatActivity) getActivity();
        if (activity == null) return;
        ActionBar actionBar = activity.getSupportActionBar();
        if (actionBar == null) return;
        Entry c = current();
        actionBar.setHomeAsUpIndicator(R.drawable.icon_action_bar_menu);
        if (!selectedKeys.isEmpty()) {
            int total = 0;
            for (Entry entry : entries) {
                if (isSelectable(entry)) total++;
            }
            actionBar.setTitle(getString(R.string.files_selection_count, selectedKeys.size(), total));
        }
        else if (c == null) actionBar.setTitle(getHomeTitle());
        else actionBar.setTitle(getTitle(c));
    }

    /** Home › storage › folder … ; each part jumps to that folder. */
    private void updatePathBar() {
        Context context = getContext();
        if (pathBar == null || context == null) return;
        pathScroll.setVisibility(folderStack.isEmpty() ? View.GONE : View.VISIBLE);
        pathBar.removeAllViews();
        if (folderStack.isEmpty()) return;

        int primary = resolveAttr(context, R.attr.colorPrimaryText, true);
        int secondary = resolveAttr(context, R.attr.colorSecondaryText, true);
        int ripple = resolveAttr(context, android.R.attr.selectableItemBackground, false);
        float density = getResources().getDisplayMetrics().density;
        int pad = (int)(8 * density);

        ImageView home = new ImageView(context);
        home.setImageResource(R.drawable.icon_action_bar_home);
        home.setColorFilter(secondary);
        home.setPadding(pad, pad, pad, pad);
        home.setBackgroundResource(ripple);
        home.setContentDescription(getString(R.string.home));
        home.setOnClickListener((v) -> goToDepth(0));
        pathBar.addView(home, new LinearLayout.LayoutParams((int)(36 * density), (int)(36 * density)));

        for (int i = 0; i < folderStack.size(); i++) {
            TextView separator = new TextView(context);
            separator.setText("\u203A");
            separator.setTextColor(secondary);
            separator.setTextSize(18);
            pathBar.addView(separator);

            boolean last = i == folderStack.size() - 1;
            Entry segment = folderStack.get(i);
            TextView part = new TextView(context);
            boolean isInternalRoot = segment.kind == Entry.Kind.STORAGE_ROOT
                && segment.file != null && segment.file.equals(Environment.getExternalStorageDirectory());
            part.setText(isInternalRoot ? "/" : getTitle(segment));
            part.setSingleLine(true);
            part.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            part.setMaxWidth((int)(200 * density));
            part.setGravity(Gravity.CENTER_VERTICAL);
            part.setPadding(pad, 0, pad, 0);
            part.setTextColor(last ? primary : secondary);
            if (last) part.setTypeface(Typeface.DEFAULT_BOLD);
            part.setBackgroundResource(ripple);
            final int depth = i + 1;
            part.setOnClickListener((v) -> goToDepth(depth));
            pathBar.addView(part, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        pathScroll.post(() -> pathScroll.fullScroll(View.FOCUS_RIGHT));
        Activity activity = getActivity();
        if (activity != null) activity.invalidateOptionsMenu();
    }

    private static int resolveAttr(Context context, int attr, boolean color) {
        TypedValue value = new TypedValue();
        context.getTheme().resolveAttribute(attr, value, true);
        return color ? value.data : value.resourceId;
    }

    private static String locationScrollKey(Entry location) {
        return location != null ? location.key() : "__home__";
    }

    private void saveCurrentScrollState() {
        if (recyclerView == null) return;
        RecyclerView.LayoutManager lm = recyclerView.getLayoutManager();
        if (lm != null) {
            folderScrollStates.put(locationScrollKey(current()), lm.onSaveInstanceState());
        }
    }

    private void restoreOrScrollToExitedFolder(Entry location, List<Entry> list) {
        String targetKey = pendingScrollToKey;
        pendingScrollToKey = null;
        if (targetKey == null || recyclerView == null) return;
        RecyclerView.LayoutManager lm = recyclerView.getLayoutManager();
        if (lm == null) return;

        android.os.Parcelable savedState = folderScrollStates.remove(locationScrollKey(location));
        if (savedState != null) {
            lm.onRestoreInstanceState(savedState);
            return;
        }

        int targetIndex = -1;
        for (int i = 0; i < list.size(); i++) {
            if (targetKey.equals(list.get(i).key())) {
                targetIndex = i;
                break;
            }
        }
        if (targetIndex < 0) return;

        final int idx = targetIndex;
        recyclerView.post(() -> {
            RecyclerView.LayoutManager curLm = recyclerView.getLayoutManager();
            int offset = recyclerView.getHeight() / 3;
            if (curLm instanceof androidx.recyclerview.widget.LinearLayoutManager) {
                ((androidx.recyclerview.widget.LinearLayoutManager) curLm).scrollToPositionWithOffset(idx, offset);
            }
            else if (curLm != null) {
                curLm.scrollToPosition(idx);
            }
        });
    }

    private void goToDepth(int depth) {
        if (searchMode) closeSearch(false);
        if (depth >= folderStack.size()) return;
        clearSelection();
        Entry exited = folderStack.get(depth);
        pendingScrollToKey = exited != null ? exited.key() : null;
        while (folderStack.size() > depth) folderStack.pop();
        refreshContent();
    }

    @Override
    protected String getHomeTitle() {
        return getString(R.string.files);
    }

    private void openFolder(Entry dir) {
        if (searchMode) {
            closeSearch(false);
            if (dir.kind == Entry.Kind.LOCAL && dir.file != null) {
                openLocation("f:" + dir.file.getPath(), false);
                return;
            }
            if (dir.kind == Entry.Kind.REMOTE && dir.server != null) {
                openLocation("r:" + dir.server.name + "\n" + dir.path, false);
                return;
            }
        }
        saveCurrentScrollState();
        pendingScrollToKey = null;
        clearSelection();
        folderStack.push(dir);
        refreshContent();
    }

    @Override
    public boolean onBackPressed() {
        if (overlayOpen) {
            closeOverlay();
            return true;
        }
        if (!selectedKeys.isEmpty()) {
            clearSelection();
            return true;
        }
        if (searchMode) {
            closeSearch(true);
            return true;
        }
        // Going up keeps the clipboard, so copied files can be pasted in a parent folder.
        if (!folderStack.isEmpty()) {
            Entry exited = folderStack.peek();
            pendingScrollToKey = exited != null ? exited.key() : null;
            return super.onOptionsMenuClicked();
        }
        clearClipboard();
        return false;
    }

    // ---- search ----

    private boolean canSearch() {
        Entry loc = current();
        return loc != null && loc.kind != Entry.Kind.NETWORK;
    }

    private void openSearch() {
        if (!canSearch() || searchContainer == null) return;
        closeOverlay();
        clearSelection();
        searchMode = true;
        activeSearchQuery = "";
        pathScroll.setVisibility(View.GONE);
        searchContainer.setVisibility(View.VISIBLE);
        searchProgress.setVisibility(View.GONE);
        searchInput.setText("");
        searchInput.requestFocus();
        updateSearchHistoryView();
        showKeyboard(searchInput);
        Activity activity = getActivity();
        if (activity != null) activity.invalidateOptionsMenu();
    }

    private void closeSearch(boolean reloadFolder) {
        searchGeneration++;
        searchMode = false;
        activeSearchQuery = "";
        hideKeyboard();
        if (searchProgress != null) searchProgress.setVisibility(View.GONE);
        if (searchHistoryScroll != null) searchHistoryScroll.setVisibility(View.GONE);
        if (searchContainer != null) searchContainer.setVisibility(View.GONE);
        if (pathScroll != null) pathScroll.setVisibility(View.VISIBLE);
        clearSelection();
        Activity activity = getActivity();
        if (activity != null) activity.invalidateOptionsMenu();
        if (reloadFolder) refreshContent();
    }

    private void showKeyboard(View view) {
        Context context = getContext();
        if (context == null || view == null) return;
        view.post(() -> {
            InputMethodManager imm = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT);
        });
    }

    private void hideKeyboard() {
        Context context = getContext();
        if (context == null || searchInput == null) return;
        InputMethodManager imm = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(searchInput.getWindowToken(), 0);
    }

    private void addSearchHistory(String query) {
        ArrayList<String> list = loadKeys(PREF_SEARCH_HISTORY);
        list.remove(query);
        list.add(0, query);
        while (list.size() > MAX_SEARCH_HISTORY) list.remove(list.size() - 1);
        saveKeys(PREF_SEARCH_HISTORY, list);
    }

    private void removeSearchHistory(String query) {
        ArrayList<String> list = loadKeys(PREF_SEARCH_HISTORY);
        if (list.remove(query)) saveKeys(PREF_SEARCH_HISTORY, list);
        updateSearchHistoryView();
    }

    private void updateSearchHistoryView() {
        Context context = getContext();
        if (context == null || searchHistoryList == null || searchHistoryScroll == null) return;
        searchHistoryList.removeAllViews();
        ArrayList<String> history = loadKeys(PREF_SEARCH_HISTORY);
        if (!searchMode || history.isEmpty()) {
            searchHistoryScroll.setVisibility(View.GONE);
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        int primary = resolveAttr(context, R.attr.colorPrimaryText, true);
        int secondary = resolveAttr(context, R.attr.colorSecondaryText, true);
        int ripple = resolveAttr(context, android.R.attr.selectableItemBackground, false);
        int padH = (int)(14 * density);
        int rowH = (int)(44 * density);

        for (final String q : history) {
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackgroundResource(ripple);
            row.setPadding(padH, 0, (int)(6 * density), 0);

            TextView icon = new TextView(context);
            icon.setText("\u21BA");
            icon.setTextColor(secondary);
            icon.setTextSize(16);
            icon.setPadding(0, 0, (int)(12 * density), 0);
            row.addView(icon);

            TextView label = new TextView(context);
            label.setText(q);
            label.setTextColor(primary);
            label.setTextSize(14);
            label.setSingleLine(true);
            label.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

            TextView remove = new TextView(context);
            remove.setText("\u2715");
            remove.setTextColor(secondary);
            remove.setTextSize(15);
            remove.setGravity(Gravity.CENTER);
            remove.setBackgroundResource(ripple);
            remove.setOnClickListener((v) -> removeSearchHistory(q));
            row.addView(remove, new LinearLayout.LayoutParams((int)(38 * density), (int)(38 * density)));

            row.setOnClickListener((v) -> {
                searchInput.setText(q);
                searchInput.setSelection(q.length());
                performSearch(q);
            });
            searchHistoryList.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowH));
        }
        searchHistoryScroll.setVisibility(View.VISIBLE);
    }

    private void performSearch(String rawQuery) {
        final String query = rawQuery != null ? rawQuery.trim() : "";
        if (query.isEmpty()) {
            updateSearchHistoryView();
            return;
        }
        final Entry location = current();
        final Activity activity = getActivity();
        if (location == null || activity == null) return;

        addSearchHistory(query);
        hideKeyboard();
        if (searchHistoryScroll != null) searchHistoryScroll.setVisibility(View.GONE);
        activeSearchQuery = query;
        final String lowerQuery = query.toLowerCase(Locale.ENGLISH);
        final boolean hidden = showHidden;
        final int gen = ++searchGeneration;

        clearSelection();
        entries = new ArrayList<>();
        final FilesAdapter adapter = new FilesAdapter(entries);
        recyclerView.setAdapter(adapter);
        emptyTextView.setVisibility(View.GONE);
        if (searchProgress != null) searchProgress.setVisibility(View.VISIBLE);

        try {
            searchExecutor.execute(() -> {
                final ArrayList<Entry> batch = new ArrayList<>();
                final int[] totalFound = {0};
                final long[] lastFlush = {System.currentTimeMillis()};

                Runnable flush = () -> {
                    if (batch.isEmpty()) return;
                    final ArrayList<Entry> toAdd = new ArrayList<>(batch);
                    batch.clear();
                    lastFlush[0] = System.currentTimeMillis();
                    activity.runOnUiThread(() -> {
                        if (gen != searchGeneration || !searchMode || !isAdded()) return;
                        int start = entries.size();
                        entries.addAll(toAdd);
                        adapter.notifyItemRangeInserted(start, toAdd.size());
                        emptyTextView.setVisibility(View.GONE);
                    });
                };

                if (location.isLocal() && location.file != null) {
                    ArrayDeque<File> queue = new ArrayDeque<>();
                    queue.add(location.file);
                    while (!queue.isEmpty() && gen == searchGeneration && totalFound[0] < MAX_SEARCH_RESULTS) {
                        File dir = queue.poll();
                        File[] children = dir != null ? dir.listFiles() : null;
                        if (children == null) continue;
                        for (File child : children) {
                            if (gen != searchGeneration || totalFound[0] >= MAX_SEARCH_RESULTS) break;
                            String name = child.getName();
                            if (!hidden && name.startsWith(".")) continue;
                            boolean isDir = child.isDirectory();
                            if (isDir && !isLinkedFolder(child)) queue.add(child);
                            if (name.toLowerCase(Locale.ENGLISH).contains(lowerQuery)) {
                                batch.add(Entry.local(child, isDir));
                                totalFound[0]++;
                                if (batch.size() >= 10 || System.currentTimeMillis() - lastFlush[0] >= 150) flush.run();
                            }
                        }
                    }
                }
                else if (location.kind == Entry.Kind.SERVER || location.kind == Entry.Kind.REMOTE) {
                    ArrayDeque<String> queue = new ArrayDeque<>();
                    queue.add(location.path);
                    while (!queue.isEmpty() && gen == searchGeneration && totalFound[0] < MAX_SEARCH_RESULTS) {
                        String dirPath = queue.poll();
                        List<NetDrives.Item> items;
                        try {
                            items = netDrives.list(location.server, dirPath);
                        }
                        catch (NetDrives.NetException e) {
                            continue;
                        }
                        for (NetDrives.Item item : items) {
                            if (gen != searchGeneration || totalFound[0] >= MAX_SEARCH_RESULTS) break;
                            if (!hidden && item.name.startsWith(".")) continue;
                            Entry entry = Entry.remote(location.server, dirPath, item);
                            if (item.isDir) queue.add(entry.path);
                            if (item.name.toLowerCase(Locale.ENGLISH).contains(lowerQuery)) {
                                batch.add(entry);
                                totalFound[0]++;
                                if (batch.size() >= 10 || System.currentTimeMillis() - lastFlush[0] >= 150) flush.run();
                            }
                        }
                    }
                }

                flush.run();
                activity.runOnUiThread(() -> {
                    if (gen != searchGeneration || !searchMode || !isAdded()) return;
                    if (searchProgress != null) searchProgress.setVisibility(View.GONE);
                    emptyTextView.setText(R.string.files_search_no_results);
                    emptyTextView.setVisibility(entries.isEmpty() ? View.VISIBLE : View.GONE);
                });
            });
        }
        catch (RejectedExecutionException ignored) {}
    }

    private String searchParentPath(Entry entry) {
        if (entry.kind == Entry.Kind.REMOTE) {
            String parent = entry.remoteParent();
            return entry.server.name + "/" + (parent.isEmpty() ? "" : parent + "/");
        }
        if (entry.file != null) {
            File parent = entry.file.getParentFile();
            if (parent != null) {
                String p = displayPath(parent);
                return p.endsWith("/") ? p : p + "/";
            }
        }
        return "";
    }

    private CharSequence highlightMatch(String text, String query) {
        if (text == null || query == null || query.isEmpty()) return text;
        int start = text.toLowerCase(Locale.ENGLISH).indexOf(query.toLowerCase(Locale.ENGLISH));
        if (start < 0) return text;
        SpannableString span = new SpannableString(text);
        span.setSpan(new BackgroundColorSpan(0x55C8B560), start, Math.min(text.length(), start + query.length()), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return span;
    }

    /** The toolbar button always opens the app menu; the path bar and side panel navigate folders. */
    @Override
    public boolean onOptionsMenuClicked() {
        closeOverlay();
        return false;
    }

    // ---- toolbar menu ----

    @Override
    public void onCreateOptionsMenu(@NonNull Menu menu, @NonNull MenuInflater menuInflater) {
        if (!selectedKeys.isEmpty()) {
            menuInflater.inflate(R.menu.files_selection_menu, menu);
            return;
        }
        menuInflater.inflate(R.menu.files_menu, menu);
        MenuItem searchItem = menu.findItem(R.id.menu_item_search);
        if (searchItem != null) searchItem.setVisible(!searchMode && canSearch());
        refreshViewStyleMenuItem(menu.findItem(R.id.menu_item_view_style));
        MenuItem hidden = menu.findItem(R.id.menu_item_show_hidden);
        if (hidden != null) hidden.setTitle(showHidden ? R.string.files_hide_hidden : R.string.files_show_hidden);
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem menuItem) {
        int itemId = menuItem.getItemId();
        if (itemId == R.id.menu_item_search) {
            openSearch();
            return true;
        }
        if (itemId == R.id.menu_item_side_panel) {
            togglePanel();
            return true;
        }
        else if (itemId == R.id.menu_item_select_all) {
            int selectable = 0;
            int selected = 0;
            for (Entry entry : entries) {
                if (isSelectable(entry)) {
                    selectable++;
                    if (selectedKeys.contains(entry.key())) selected++;
                }
            }
            if (selectable > 0 && selected == selectable) {
                selectedKeys.clear();
            }
            else {
                for (Entry entry : entries) {
                    if (isSelectable(entry)) selectedKeys.add(entry.key());
                }
            }
            updateSelection();
            return true;
        }
        else if (itemId == R.id.menu_item_invert_selection) {
            for (Entry entry : entries) {
                if (isSelectable(entry) && !selectedKeys.remove(entry.key())) selectedKeys.add(entry.key());
            }
            updateSelection();
            return true;
        }
        else if (itemId == R.id.menu_item_new_folder) {
            createFolder();
            return true;
        }
        else if (itemId == R.id.menu_item_new_file) {
            createFile();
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
        else if (itemId == R.id.menu_item_add) {
            showServerDialog(null);
            return true;
        }
        return super.onOptionsItemSelected(menuItem);
    }

    private void createFolder() {
        if (!isWritableLocation()) {
            AppUtils.showToast(getContext(), R.string.you_cannot_paste_files_here);
            return;
        }
        final File dir = currentLocalDir();
        final Entry location = current();
        ContentDialog.prompt(getContext(), R.string.new_folder, null, (name) -> {
            if (dir != null) {
                File folder = new File(dir, name.trim());
                if (folder.exists()) AppUtils.showToast(getContext(), R.string.there_already_file_with_that_name);
                else if (!folder.mkdirs()) AppUtils.showToast(getContext(), R.string.files_operation_failed);
                refreshContent();
            }
            else runNetwork(() -> netDrives.mkdir(location.server, NetDrives.join(location.path, name.trim())));
        });
    }

    /** Creates an empty file; a name without an extension gets ".txt". */
    private void createFile() {
        if (!isWritableLocation()) {
            AppUtils.showToast(getContext(), R.string.you_cannot_paste_files_here);
            return;
        }
        final File dir = currentLocalDir();
        final Entry location = current();
        final File cacheDir = requireContext().getCacheDir();
        ContentDialog.prompt(getContext(), R.string.files_new_file, null, (input) -> {
            String trimmed = input.trim();
            if (trimmed.isEmpty() || trimmed.contains("/")) {
                AppUtils.showToast(getContext(), R.string.files_operation_failed);
                return;
            }
            final String name = trimmed.lastIndexOf('.') > 0 ? trimmed : trimmed + ".txt";
            for (Entry entry : entries) {
                if (entry.name.equals(name)) {
                    AppUtils.showToast(getContext(), R.string.there_already_file_with_that_name);
                    return;
                }
            }
            if (dir != null) {
                try {
                    if (!new File(dir, name).createNewFile()) AppUtils.showToast(getContext(), R.string.there_already_file_with_that_name);
                }
                catch (IOException e) {
                    AppUtils.showToast(getContext(), R.string.files_operation_failed);
                }
                refreshContent();
            }
            else runNetwork(() -> {
                File tmpDir = new File(cacheDir, "new-file-" + System.currentTimeMillis());
                try {
                    if (!tmpDir.mkdirs() || !new File(tmpDir, name).createNewFile()) throw new NetDrives.NetException("cannot create a temporary file");
                    netDrives.copy(NetDrives.localFs(tmpDir), NetDrives.serverFs(location.server, location.path), name, false, false, new NetDrives.Job(), null);
                }
                catch (IOException e) {
                    throw new NetDrives.NetException(e.getMessage());
                }
                finally {
                    FileUtils.delete(tmpDir);
                }
            });
        });
    }

    // ---- selection ----

    private List<Entry> getSelected() {
        ArrayList<Entry> result = new ArrayList<>();
        for (Entry entry : entries) {
            if (selectedKeys.contains(entry.key())) result.add(entry);
        }
        return result;
    }

    /** The entries an item menu acts on: the whole selection if the item is part of it. */
    private List<Entry> getTargets(Entry item) {
        if (selectedKeys.contains(item.key())) return getSelected();
        return new ArrayList<>(Arrays.asList(item));
    }

    private boolean isSelectable(Entry entry) {
        return entry.kind == Entry.Kind.LOCAL || entry.kind == Entry.Kind.REMOTE;
    }

    private void toggleSelection(Entry entry) {
        if (!isSelectable(entry)) return;
        if (!selectedKeys.remove(entry.key())) selectedKeys.add(entry.key());
        updateSelection();
    }

    private void clearSelection() {
        if (selectedKeys.isEmpty()) return;
        selectedKeys.clear();
        updateSelection();
    }

    private void updateSelection() {
        RecyclerView.Adapter<?> adapter = recyclerView != null ? recyclerView.getAdapter() : null;
        if (adapter != null) adapter.notifyItemRangeChanged(0, entries.size(), PAYLOAD_SELECTION);
        updateSelectionBar();
    }

    // ---- choosing a folder or file for another screen ----

    private LinearLayout createPickBar(Context context) {
        float density = context.getResources().getDisplayMetrics().density;
        pickBar = new LinearLayout(context);
        pickBar.setOrientation(LinearLayout.HORIZONTAL);
        pickBar.setGravity(Gravity.CENTER_VERTICAL);
        int pad = (int)(10 * density);
        pickBar.setPadding(pad, pad / 2, pad, pad / 2);
        TypedValue value = new TypedValue();
        if (context.getTheme().resolveAttribute(R.attr.colorSecondaryVariant, value, true)) pickBar.setBackgroundColor(value.data);

        pickPath = new TextView(context);
        pickPath.setMaxLines(2);
        pickPath.setEllipsize(TextUtils.TruncateAt.START);
        pickPath.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        if (context.getTheme().resolveAttribute(R.attr.colorPrimaryText, value, true)) pickPath.setTextColor(value.data);
        pickBar.addView(pickPath, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        Button cancel = new Button(context);
        cancel.setText(R.string.cancel);
        cancel.setOnClickListener((v) -> finishPick(null));
        pickBar.addView(cancel, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        pickButton = new Button(context);
        if (pickMode == PICK_SAVE) pickButton.setText(R.string.files_pick_save_here);
        else if (pickMode == PICK_FILE) pickButton.setText(R.string.files_pick_open_selected);
        else pickButton.setText(pickLabel != 0 ? pickLabel : R.string.files_pick_use_folder);
        pickButton.setOnClickListener((v) -> onPickButton());
        pickBar.addView(pickButton, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        updatePickBar();
        return pickBar;
    }

    /** The folder a folder/save pick uses: one selected local folder, else the open folder. */
    private File pickTargetDir() {
        List<Entry> selected = getSelected();
        if (selected.size() == 1 && selected.get(0).dir && selected.get(0).isLocal()) return selected.get(0).file;
        return currentLocalDir();
    }

    private void updatePickBar() {
        if (pickBar == null) return;
        File dir = pickMode == PICK_FILE ? currentLocalDir() : pickTargetDir();
        boolean enabled;
        if (pickMode == PICK_FILE) {
            pickPath.setText(dir != null ? dir.getPath() : getString(R.string.files_pick_tap_file));
            int count = 0;
            for (Entry entry : getSelected()) if ((entry.isLocal() || entry.isRemote()) && !entry.dir) count++;
            pickButton.setVisibility(pickMultiple && count > 0 ? View.VISIBLE : View.GONE);
            enabled = count > 0;
        }
        else if (pickMode == PICK_SAVE && dir == null && isRemoteSaveFolder()) {
            pickPath.setText(displayPath(current()));
            enabled = true;
        }
        else {
            pickPath.setText(dir != null ? dir.getPath() : getString(R.string.files_pick_open_folder_first));
            enabled = dir != null;
        }
        pickButton.setEnabled(enabled);
        pickButton.setAlpha(enabled ? 1f : 0.5f);
    }

    private boolean matchesPickExtensions(File file) {
        if (pickExtensions == null || pickExtensions.length == 0) return true;
        String ext = FileUtils.getExtension(file.getName()).toLowerCase(Locale.ENGLISH);
        for (String allowed : pickExtensions) if (allowed.equals(ext)) return true;
        return false;
    }

    /** In file mode a tap on a local file chooses it. */
    private boolean pickFileEntry(Entry entry) {
        if (pickMode != PICK_FILE || entry.dir) return false;
        if (!entry.isLocal() && !entry.isRemote()) {
            AppUtils.showToast(getContext(), R.string.files_pick_local_only);
            return true;
        }
        if (!matchesPickExtensions(new File(entry.name))) {
            AppUtils.showToast(getContext(), getString(R.string.files_pick_wrong_type, String.join(", ", pickExtensions)));
            return true;
        }
        if (entry.isRemote()) downloadForPick(Collections.singletonList(entry));
        else finishPick(Collections.singletonList(entry.file));
        return true;
    }

    /** Inside a share (not the share list): a save can go there through a local copy. */
    private boolean isRemoteSaveFolder() {
        Entry c = current();
        String remote = currentRemotePath();
        return c != null && c.server != null && remote != null && !remote.isEmpty();
    }

    /** Files on a share are downloaded to the cache first; the caller gets the local copies. */
    private void downloadForPick(final List<Entry> remotes) {
        final Context context = getContext();
        if (context == null) return;
        final File dir = new File(context.getCacheDir(), "file-pick");
        final CopyTask task = new CopyTask();
        if (!beginLongOperation(R.string.files_downloading, task::cancel)) return;
        worker.execute(() -> {
            String error = null;
            final ArrayList<File> files = new ArrayList<>();
            FileUtils.delete(dir);
            if (!dir.mkdirs()) error = getString(R.string.files_operation_failed);
            for (Entry remote : remotes) {
                if (error != null || task.canceled) break;
                task.job = new NetDrives.Job();
                try {
                    transfer.setPaths(displayPath(remote), dir.getPath() + "/" + remote.name);
                    netDrives.copy(NetDrives.serverFs(remote.server, remote.remoteParent()), NetDrives.localFs(dir), remote.name, false, false, task.job,
                        (bytes, all, count, allCount) -> transfer.setBytes(bytes, all));
                    File local = new File(dir, remote.name);
                    if (local.isFile()) files.add(local);
                    else error = getString(R.string.files_operation_failed);
                }
                catch (NetDrives.NetException e) {
                    if (!task.canceled) error = e.getMessage();
                }
            }
            final String message = error;
            endLongOperation();
            runOnUi(() -> {
                if (task.canceled) AppUtils.showToast(context, R.string.files_canceled);
                else if (message != null) ContentDialog.alert(context, getString(R.string.files_network_error, message), null);
                else if (!files.isEmpty() && isAdded()) finishPick(files);
            });
        });
    }

    /** Saving to a share: the caller writes a local file, which is uploaded once it is closed. */
    private void saveToRemote(String name) {
        final Context context = requireContext().getApplicationContext();
        final Entry folder = current();
        final File dir = new File(context.getCacheDir(), "file-pick-save");
        FileUtils.delete(dir);
        if (!dir.mkdirs()) {
            AppUtils.showToast(context, R.string.files_operation_failed);
            return;
        }
        final File local = new File(dir, name);
        RemoteUpload.whenWritten(context, local, folder.server, folder.path);
        finishPick(Collections.singletonList(local));
    }

    /** Waits until a file is written and closed, then copies it to a share folder. */
    private static final class RemoteUpload extends android.os.FileObserver {
        private static final java.util.Set<RemoteUpload> ACTIVE = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
        private final Context context;
        private final File file;
        private final NetDrives.Server server;
        private final String remoteDir;
        private boolean done;

        @SuppressWarnings("deprecation")
        private RemoteUpload(Context context, File file, NetDrives.Server server, String remoteDir) {
            super(file.getParent(), CLOSE_WRITE);
            this.context = context;
            this.file = file;
            this.server = server;
            this.remoteDir = remoteDir;
        }

        static void whenWritten(Context context, File file, NetDrives.Server server, String remoteDir) {
            final RemoteUpload upload = new RemoteUpload(context, file, server, remoteDir);
            ACTIVE.add(upload);
            upload.startWatching();
            // Give up when nothing was written (export failed or was canceled).
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(upload::finish, 120_000);
        }

        private synchronized boolean finish() {
            if (done) return false;
            done = true;
            stopWatching();
            ACTIVE.remove(this);
            return true;
        }

        @Override
        public void onEvent(int event, String path) {
            if (path == null || !path.equals(file.getName()) || !finish()) return;
            Executors.newSingleThreadExecutor().execute(() -> {
                NetDrives net = new NetDrives(context);
                String error = null;
                try {
                    net.copySmallFile(NetDrives.localFs(file.getParentFile()), NetDrives.serverFs(server, remoteDir), file.getName());
                }
                catch (NetDrives.NetException e) {
                    error = e.getMessage();
                }
                finally {
                    net.stop();
                }
                final String message = error;
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                    if (message != null) AppUtils.showToast(context, context.getString(R.string.files_network_error, message));
                    else AppUtils.showToast(context, context.getString(R.string.files_pick_uploaded, file.getName()));
                });
            });
        }
    }

    private void onPickButton() {
        File dir = pickMode == PICK_FILE ? currentLocalDir() : pickTargetDir();
        if (pickMode == PICK_FILE) {
            ArrayList<File> files = new ArrayList<>();
            ArrayList<Entry> remotes = new ArrayList<>();
            for (Entry entry : getSelected()) {
                if (entry.dir || !matchesPickExtensions(new File(entry.name))) continue;
                if (entry.isLocal()) files.add(entry.file);
                else if (entry.isRemote()) remotes.add(entry);
            }
            if (!remotes.isEmpty()) {
                if (files.isEmpty()) downloadForPick(remotes);
                else AppUtils.showToast(getContext(), R.string.files_pick_local_only);
            }
            else if (!files.isEmpty()) finishPick(files);
            return;
        }
        if (dir == null && pickMode == PICK_SAVE && isRemoteSaveFolder()) {
            ContentDialog.prompt(requireContext(), R.string.files_pick_save_as, pickSaveName != null ? pickSaveName : "", (name) -> {
                name = name != null ? name.trim() : "";
                if (name.isEmpty() || name.contains("/")) AppUtils.showToast(getContext(), R.string.files_operation_failed);
                else saveToRemote(name);
            });
            return;
        }
        if (dir == null) {
            AppUtils.showToast(getContext(), R.string.files_pick_open_folder_first);
            return;
        }
        if (pickMode == PICK_FOLDER) {
            finishPick(Collections.singletonList(dir));
            return;
        }
        // save: ask for the file name
        final Context context = requireContext();
        ContentDialog.prompt(context, R.string.files_pick_save_as, pickSaveName != null ? pickSaveName : "", (name) -> {
            name = name != null ? name.trim() : "";
            if (name.isEmpty() || name.contains("/")) {
                AppUtils.showToast(context, R.string.files_operation_failed);
                return;
            }
            final File target = new File(dir, name);
            if (target.exists()) ContentDialog.confirm(context, getString(R.string.files_pick_overwrite, name), () -> finishPick(Collections.singletonList(target)));
            else finishPick(Collections.singletonList(target));
        });
    }

    private void finishPick(List<File> files) {
        File dir = pickMode == PICK_FILE ? currentLocalDir() : pickTargetDir();
        if (files != null && dir != null) preferences.edit().putString(pickRemember, dir.getPath()).apply();
        MainActivity activity = (MainActivity)getActivity();
        if (activity != null) activity.finishFilePicker(files);
    }

    private void updateSelectionBar() {
        updatePickBar();
        boolean selecting = !selectedKeys.isEmpty();
        if (actionBarView != null) {
            actionBarView.setVisibility(selecting ? View.VISIBLE : View.GONE);
            if (selecting) {
                List<Entry> targets = getSelected();
                boolean shareList = false;
                for (Entry entry : targets) {
                    if (entry.isRemote() && entry.remoteParent().isEmpty()) shareList = true;
                }
                setActionEnabled(actMove, !shareList);
                setActionEnabled(actRename, targets.size() == 1 && !shareList);
                setActionEnabled(actDelete, !shareList);
                setActionEnabled(actMore, !buildMoreMenu(new PopupMenu(requireContext(), actionBarView).getMenu(), targets).isEmpty());
            }
        }
        if (selecting != selectionMenuShown) {
            selectionMenuShown = selecting;
            Activity activity = getActivity();
            if (activity != null) activity.invalidateOptionsMenu();
        }
        updateTitle();
    }

    private static void setActionEnabled(View view, boolean enabled) {
        view.setEnabled(enabled);
        view.setAlpha(enabled ? 1.0f : 0.35f);
    }

    /** Adds the "More" items for the selection; returns their ids. */
    private List<Integer> buildMoreMenu(Menu menu, List<Entry> targets) {
        ArrayList<Integer> ids = new ArrayList<>();
        if (targets.isEmpty()) return ids;
        Entry first = targets.get(0);
        boolean single = targets.size() == 1;
        boolean local = first.isLocal();
        if (single && !first.dir && (SevenZip.isArchive(new File(first.name)) || isContentPackage(first))) addExtractItems(menu, first);
        if (single) addMountItem(menu, first);
        if (single && isApk(first)) menu.add(0, MENU_INSTALL, 0, R.string.files_install);
        if (single && isWineExecutable(first)) {
            menu.add(0, MENU_RUN_IN_CONTAINER, 0, R.string.files_run_in_container);
            menu.add(0, MENU_CREATE_SHORTCUT, 0, R.string.files_create_shortcut);
            addInstallerItems(menu, first);
        }
        if (single && !first.dir && (local || first.isRemote())) menu.add(0, MENU_EDIT_TEXT, 0, R.string.files_edit_as_text);
        if (single && !first.dir && local) {
            menu.add(0, MENU_OPEN_WITH, 0, R.string.files_open_with);
        }
        if (single && first.dir && recentKey(first) != null) menu.add(0, MENU_BOOKMARK, 0, R.string.files_add_bookmark);
        if (single && first.dir && first.kind == Entry.Kind.LOCAL) {
            menu.add(0, MENU_SCAN_WINE, 0, R.string.games_scan_wine);
            menu.add(0, MENU_SCAN_NATIVE, 0, R.string.games_scan_native);
        }
        if (local) {
            menu.add(0, MENU_COMPRESS, 0, R.string.files_compress);
            menu.add(0, MENU_INFO, 0, R.string.information);
        }
        for (int i = 0; i < menu.size(); i++) ids.add(menu.getItem(i).getItemId());
        return ids;
    }

    private void showMoreMenu(View anchor) {
        final List<Entry> targets = getSelected();
        if (targets.isEmpty()) return;
        final Entry first = targets.get(0);
        PopupMenu popup = new PopupMenu(requireContext(), anchor);
        if (buildMoreMenu(popup.getMenu(), targets).isEmpty()) return;
        popup.setOnMenuItemClickListener((menuItem) -> {
            int id = menuItem.getItemId();
            if (onExtractItem(id, first) || onWineItem(id, first.file)) clearSelection();
            else if (id == MENU_OPEN_WITH) openWith(first.file);
            else if (id == MENU_COMPRESS) showCompressDialog(targets);
            else if (id == MENU_INFO) showInfo(targets);
            else if (id == MENU_SCAN_WINE || id == MENU_SCAN_NATIVE) {
                final String path = first.file.getPath();
                clearSelection();
                if (id == MENU_SCAN_NATIVE) showGamesScan(path, 0);
                else pickContainer(R.string.games_scan_wine, (container) -> showGamesScan(path, container.id));
            }
            else if (id == MENU_INSTALL) {
                clearSelection();
                if (first.isRemote()) downloadAndInstall(first);
                else installApk(first.file);
            }
            else if (id == MENU_EDIT_TEXT) {
                clearSelection();
                editText(first);
            }
            else if (id == MENU_BOOKMARK) {
                addBookmark(first);
                clearSelection();
            }
            return true;
        });
        popup.show();
    }

    // ---- opening ----

    private void open(Entry entry) {
        if (pickFileEntry(entry)) return;
        if (entry.dir) {
            openFolder(entry);
        }
        else if (isApk(entry)) {
            if (entry.isRemote()) downloadAndInstall(entry);
            else installApk(entry.file);
        }
        else if (entry.isRemote()) {
            if (hasTextExtension(entry.name)) editText(entry);
            else showItemMenu(findAnchor(entry), entry);
        }
        else if (isWineExecutable(entry)) {
            PopupMenu menu = new PopupMenu(getContext(), findAnchor(entry));
            menu.getMenu().add(0, MENU_RUN_IN_CONTAINER, 0, R.string.files_run_in_container);
            menu.getMenu().add(0, MENU_CREATE_SHORTCUT, 0, R.string.files_create_shortcut);
            addInstallerItems(menu.getMenu(), entry);
            if (isTextFile(entry.file)) menu.getMenu().add(0, MENU_EDIT_TEXT, 0, R.string.files_edit_as_text);
            menu.setOnMenuItemClickListener((item) -> {
                if (item.getItemId() == MENU_EDIT_TEXT) editText(entry);
                else onWineItem(item.getItemId(), entry.file);
                return true;
            });
            menu.show();
        }
        else if (SevenZip.isArchive(entry.file) || isContentPackage(entry) || DiscMount.isDiscImage(entry.name)) {
            PopupMenu menu = new PopupMenu(getContext(), findAnchor(entry));
            addMountItem(menu.getMenu(), entry);
            if (SevenZip.isArchive(entry.file) || isContentPackage(entry)) addExtractItems(menu.getMenu(), entry);
            if (entry.name.toLowerCase(Locale.ENGLISH).endsWith(".cue")) menu.getMenu().add(0, MENU_EDIT_TEXT, 0, R.string.files_edit_as_text);
            menu.setOnMenuItemClickListener((item) -> {
                if (item.getItemId() == MENU_EDIT_TEXT) editText(entry);
                else if (!onWineItem(item.getItemId(), entry.file)) onExtractItem(item.getItemId(), entry);
                return true;
            });
            menu.show();
        }
        else if (ImageViewerActivity.isImage(entry.name)) {
            Intent intent = new Intent(getActivity(), ImageViewerActivity.class);
            intent.putExtra(ImageViewerActivity.EXTRA_PATH, entry.file.getPath());
            startActivity(intent);
        }
        else if (isTextFile(entry.file)) editText(entry);
        else openWith(entry.file);
    }

    private View findAnchor(Entry entry) {
        int index = entries.indexOf(entry);
        RecyclerView.ViewHolder holder = index >= 0 ? recyclerView.findViewHolderForAdapterPosition(index) : null;
        View anchor = holder != null ? holder.itemView.findViewById(R.id.TVTitle) : null;
        return anchor != null ? anchor : recyclerView;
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
    private static final int MENU_EXTRACT_DOWNLOADS = 11;
    private static final int MENU_EDIT_SERVER = 12;
    private static final int MENU_REMOVE_SERVER = 13;
    private static final int MENU_BOOKMARK = 14;
    private static final int MENU_RUN_IN_CONTAINER = 15;
    private static final int MENU_CREATE_SHORTCUT = 16;
    private static final int MENU_SCAN_WINE = 17;
    private static final int MENU_SCAN_NATIVE = 18;
    private static final int MENU_EDIT_TEXT = 19;
    private static final int MENU_INSTALL = 20;
    private static final int MENU_INNO_FOLDER = 21;
    private static final int MENU_INNO_TO = 22;
    private static final int MENU_INSTALL_CONTENT = 23;
    private static final int MENU_MOUNT = 24;

    // ---- APKs ----

    private File pendingInstall;

    private static boolean isApk(Entry entry) {
        return !entry.dir && (entry.kind == Entry.Kind.LOCAL || entry.kind == Entry.Kind.REMOTE)
            && FileUtils.getExtension(entry.name).toLowerCase(Locale.ENGLISH).equals("apk");
    }

    /** A small copy of an image for the list, decoded at a reduced size. */
    private static Bitmap loadThumbnail(File file, int size) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), options);
        if (options.outWidth > 0 && options.outHeight > 0) {
            int sample = 1;
            while (Math.min(options.outWidth, options.outHeight) / (sample * 2) >= size) sample *= 2;
            options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            Bitmap bitmap = BitmapFactory.decodeFile(file.getPath(), options);
            if (bitmap != null) return bitmap;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // HEIC/AVIF and others BitmapFactory can't read.
            try {
                return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file), (decoder, info, source) -> {
                    int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                    float scale = Math.min(1f, (float)size / Math.min(w, h));
                    decoder.setTargetSize(Math.max(1, (int)(w * scale)), Math.max(1, (int)(h * scale)));
                });
            }
            catch (IOException | RuntimeException e) {
                return null;
            }
        }
        return null;
    }

    /** The app icon inside an APK file, or null. */
    private static Bitmap loadApkIcon(Context context, File apk) {
        PackageManager pm = context.getPackageManager();
        PackageInfo info = pm.getPackageArchiveInfo(apk.getPath(), 0);
        if (info == null || info.applicationInfo == null) return null;
        info.applicationInfo.sourceDir = apk.getPath();
        info.applicationInfo.publicSourceDir = apk.getPath();
        Drawable drawable = info.applicationInfo.loadIcon(pm);
        if (drawable == null) return null;
        int size = 120;
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        drawable.setBounds(0, 0, size, size);
        drawable.draw(canvas);
        return bitmap;
    }

    private void installApk(File apk) {
        Context context = getContext();
        if (context == null || !apk.isFile()) return;
        if (!isResumed()) {
            pendingInstall = apk;
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.getPackageManager().canRequestPackageInstalls()) {
            pendingInstall = apk;
            AppUtils.showToast(context, R.string.files_allow_install);
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.getPackageName())));
            }
            catch (ActivityNotFoundException e) {
                pendingInstall = null;
            }
            return;
        }
        try {
            Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".FileProvider", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            // Own task: updating WinLutus itself kills our task, and an installer inside it could then
            // not open the new version.
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        }
        catch (IllegalArgumentException | ActivityNotFoundException e) {
            AppUtils.showToast(context, R.string.files_operation_failed);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        boolean changed = ImageViewerActivity.consumeDeleted();
        if (TextEditorActivity.consumeSaved()) changed = true;
        if (changed) {
            if (searchMode && !activeSearchQuery.isEmpty()) performSearch(activeSearchQuery);
            else refreshContent();
        }
        // Back from the "install unknown apps" setting: continue the install if it was allowed.
        Context context = getContext();
        if (pendingInstall != null && context != null && (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.getPackageManager().canRequestPackageInstalls())) {
            File apk = pendingInstall;
            pendingInstall = null;
            installApk(apk);
        }
    }

    /**
     * An APK on a share is copied to the app cache and installed from there.
     * Reuses the cached copy when the remote path, size, and modified timestamp are unchanged.
     */
    private void downloadAndInstall(final Entry apk) {
        final Context context = getContext();
        if (context == null) return;
        final File dir = new File(context.getCacheDir(), "apk-install");
        final File local = new File(dir, apk.name);
        final File metaFile = new File(dir, ".meta");
        final String expectedSig = apk.key() + "\n" + apk.size + "\n" + apk.modified;

        if (apk.size > 0 && apk.modified > 0 && local.isFile() && local.length() == apk.size && metaFile.isFile()) {
            String cachedSig = FileUtils.readString(metaFile);
            if (expectedSig.equals(cachedSig)) {
                installApk(local);
                return;
            }
        }

        final CopyTask task = new CopyTask();
        if (!beginLongOperation(R.string.files_downloading, task::cancel)) return;
        worker.execute(() -> {
            String error = null;
            FileUtils.delete(dir);
            if (!dir.mkdirs()) error = getString(R.string.files_operation_failed);
            if (error == null) {
                task.job = new NetDrives.Job();
                try {
                    transfer.setPaths(displayPath(apk), dir.getPath() + "/" + apk.name);
                    netDrives.copy(NetDrives.serverFs(apk.server, apk.remoteParent()), NetDrives.localFs(dir), apk.name, false, false, task.job,
                        (bytes, all, files, allFiles) -> transfer.setBytes(bytes, all));
                }
                catch (NetDrives.NetException e) {
                    if (!task.canceled) error = e.getMessage();
                }
            }
            if (!task.canceled && error == null && local.isFile() && apk.size > 0 && apk.modified > 0 && local.length() == apk.size) {
                FileUtils.writeString(metaFile, expectedSig);
            }
            else if (task.canceled || error != null) {
                FileUtils.delete(metaFile);
            }
            final String message = error;
            endLongOperation();
            runOnUi(() -> {
                if (task.canceled) AppUtils.showToast(context, R.string.files_canceled);
                else if (message != null) ContentDialog.alert(context, getString(R.string.files_network_error, message), null);
                else if (!local.isFile()) AppUtils.showToast(context, R.string.files_operation_failed);
                else {
                    // Wait a beat for TransferProgressDialog dismissal to return window focus
                    // so PackageInstaller is not swallowed on the first launch.
                    View view = getView();
                    Runnable launch = () -> {
                        if (isAdded()) installApk(local);
                    };
                    if (view != null) view.postDelayed(launch, 150);
                    else launch.run();
                }
            });
        });
    }

    private static final Set<String> TEXT_EXTENSIONS = new HashSet<>(Arrays.asList(
        "txt", "text", "log", "ini", "cfg", "conf", "config", "inf", "info", "nfo", "diz", "md", "readme",
        "json", "xml", "html", "htm", "xhtml", "css", "js", "mjs", "ts", "csv", "tsv", "yml", "yaml", "toml",
        "properties", "reg", "bat", "cmd", "sh", "py", "lua", "rb", "pl", "php", "sql", "java", "c", "h", "cpp",
        "ks", "tjs", "rpy", "gd", "tscn", "tres", "srt", "ass", "ssa", "vtt", "lst", "desktop", "url", "svg", "manifest"));

    private static boolean hasTextExtension(String name) {
        return TEXT_EXTENSIONS.contains(FileUtils.getExtension(name).toLowerCase(Locale.ENGLISH));
    }

    /** Known text extensions; other files count as text when small and free of zero bytes at the start. */
    private static boolean isTextFile(File file) {
        String ext = FileUtils.getExtension(file.getName()).toLowerCase(Locale.ENGLISH);
        if (hasTextExtension(file.getName())) return true;
        if (ext.equals("exe") || ext.equals("dll") || ext.equals("msi") || ext.equals("lnk")) return false;
        long length = file.length();
        if (length == 0 || length > TextEditorActivity.MAX_SIZE) return length == 0;
        byte[] head = new byte[(int)Math.min(length, 8192)];
        try (FileInputStream in = new FileInputStream(file)) {
            int read = in.read(head);
            for (int i = 0; i < read; i++) {
                if (head[i] == 0) return false;
            }
            return read > 0;
        }
        catch (IOException e) {
            return false;
        }
    }

    /** Opens the text editor; a file on a share is downloaded and uploaded by the editor itself. */
    private void editText(Entry entry) {
        if ((entry.isRemote() ? entry.size : entry.file.length()) > TextEditorActivity.MAX_SIZE) {
            AppUtils.showToast(getContext(), R.string.text_editor_cannot_open);
            return;
        }
        Intent intent = new Intent(getActivity(), TextEditorActivity.class);
        intent.putExtra(TextEditorActivity.EXTRA_PATH, entry.isRemote() ? entry.path : entry.file.getPath());
        if (entry.isRemote()) intent.putExtra(TextEditorActivity.EXTRA_SERVER, entry.server.name);
        startActivity(intent);
    }

    private void showGamesScan(String path, int containerId) {
        MainActivity activity = (MainActivity)getActivity();
        if (activity != null) activity.showGamesScan(path, containerId);
    }

    // ---- Wine executables ----

    private static boolean isWineExecutable(Entry entry) {
        if (entry.kind != Entry.Kind.LOCAL || entry.dir) return false;
        String ext = FileUtils.getExtension(entry.name).toLowerCase(Locale.ENGLISH);
        return ext.equals("exe") || ext.equals("bat") || ext.equals("msi") || ext.equals("lnk");
    }

    private boolean onWineItem(int itemId, File exe) {
        if (itemId == MENU_RUN_IN_CONTAINER) pickContainer(R.string.files_run_in_container, exe, (container) -> runInContainer(container, exe));
        else if (itemId == MENU_CREATE_SHORTCUT) pickContainer(R.string.files_create_shortcut, exe, (container) -> createWineShortcut(container, exe));
        else if (itemId == MENU_MOUNT) pickContainer(R.string.files_mount_in_container, exe, (container) -> mountDisc(container, exe));
        else if (itemId == MENU_INNO_FOLDER) extractInstaller(exe, new File(exe.getParentFile(), InnoExtract.getBaseName(exe)), null);
        else if (itemId == MENU_INNO_TO) {
            MainActivity activity = (MainActivity) getActivity();
            if (activity == null) return true;
            activity.setOpenFileCallback((uri) -> {
                if (uri == null) return;
                String path = FileUtils.getFilePathFromUri(uri);
                if (path == null || path.isEmpty()) {
                    AppUtils.showToast(getContext(), R.string.files_operation_failed);
                    return;
                }
                extractInstaller(exe, new File(path), null);
            });
            activity.startPicker(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), MainActivity.OPEN_FILE_REQUEST_CODE, null);
        }
        else return false;
        return true;
    }

    /** "Unpack installer" items for Inno Setup installers (unpacked by innoextract, nothing is run). */
    // ---- disc images ----

    private void addMountItem(Menu menu, Entry entry) {
        if (entry.kind != Entry.Kind.LOCAL || entry.dir || !DiscMount.isDiscImage(entry.name)) return;
        menu.add(0, MENU_MOUNT, 0, R.string.files_mount_in_container);
    }

    private void mountDisc(final Container container, final File image) {
        final Context context = getContext();
        if (DiscMount.isWineRunning()) {
            ContentDialog.alert(context, R.string.files_mount_container_running, null);
            return;
        }
        final SevenZip.Task task = new SevenZip.Task();
        if (!beginLongOperation(R.string.files_mounting, task::cancel)) return;
        worker.execute(() -> {
            transfer.setPaths(displayPath(image), container.getName() + " (X:)");
            DiscMount.Result result = DiscMount.mount(context, container, image, task, (percent) -> transfer.setPercent(percent));
            endLongOperation();
            runOnUi(() -> {
                if (result.success) {
                    String text = getString(result.audioOnly ? R.string.files_mounted_audio : R.string.files_mounted, image.getName(), container.getName());
                    if (result.incomplete > 0) text += "\n\n" + getString(R.string.files_mounted_incomplete, result.incomplete);
                    ContentDialog.confirm(context, text + "\n\n" + getString(R.string.files_open_container_now), () -> openContainer(container));
                }
                else if (task.isCanceled()) AppUtils.showToast(context, R.string.files_canceled);
                else ContentDialog.alert(context, getString(R.string.files_mount_failed) + (result.text != null && !result.text.isEmpty() ? "\n\n" + result.text : ""), null);
                refreshContent();
            });
        });
    }

    private void unmountDisc(final Container container) {
        final Context context = getContext();
        if (DiscMount.isWineRunning()) {
            ContentDialog.alert(context, R.string.files_mount_container_running, null);
            return;
        }
        if (transfer.isActive()) {
            AppUtils.showToast(context, R.string.files_transfer_running);
            return;
        }
        worker.execute(() -> {
            final boolean done = DiscMount.unmount(container);
            runOnUi(() -> {
                AppUtils.showToast(context, done ? R.string.files_unmounted : R.string.files_operation_failed);
                refreshContent();
            });
        });
    }

    private void openContainer(Container container) {
        Activity activity = getActivity();
        if (activity == null) return;
        Intent intent = new Intent(activity, XServerDisplayActivity.class);
        intent.putExtra("container_id", container.id);
        activity.startActivity(intent);
    }

    private void addInstallerItems(Menu menu, Entry exe) {
        if (!exe.isLocal() || !InnoExtract.isInstaller(exe.file)) return;
        menu.add(0, MENU_INNO_FOLDER, 0, getString(R.string.files_extract_installer_to_folder, InnoExtract.getBaseName(exe.file)));
        menu.add(0, MENU_INNO_TO, 0, R.string.files_extract_installer_to);
    }

    private void extractInstaller(final File installer, final File outDir, final String password) {
        final Context context = getContext();
        if (!outDir.isDirectory() && !outDir.mkdirs()) {
            AppUtils.showToast(context, R.string.files_operation_failed);
            return;
        }
        final SevenZip.Task task = new SevenZip.Task();
        if (!beginLongOperation(R.string.files_extracting, task::cancel)) return;
        worker.execute(() -> {
            transfer.setPaths(displayPath(installer), displayPath(outDir));
            SevenZip.Result result = InnoExtract.extract(context, installer, outDir, password, task,
                (percent) -> transfer.setPercent(percent));
            endLongOperation();
            runOnUi(() -> {
                if (result.isWrongPassword() && !result.canceled) {
                    if (password != null) AppUtils.showToast(context, R.string.files_wrong_password);
                    askInstallerPassword(installer, outDir);
                }
                else if (result.canceled) AppUtils.showToast(context, R.string.files_canceled);
                else if (result.isSuccess()) AppUtils.showToast(context, getString(R.string.files_extracted_to, outDir.getPath()));
                else showErrors(result);
                refreshContent();
            });
        });
    }

    private void askInstallerPassword(File installer, File outDir) {
        final ContentDialog dialog = new ContentDialog(getContext());
        dialog.setTitle(R.string.files_password);
        final EditText editText = dialog.findViewById(R.id.EditText);
        editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        editText.setVisibility(View.VISIBLE);
        dialog.setOnConfirmCallback(() -> extractInstaller(installer, outDir, editText.getText().toString()));
        dialog.show();
    }

    /** A program on the C: drive of a container belongs to that container. */
    private void pickContainer(int titleResId, File exe, Callback<Container> callback) {
        Container own = containerOf(exe);
        if (own != null) callback.call(own);
        else pickContainer(titleResId, callback);
    }

    /** One container: used directly; more: a picker that starts on the last one used here. */
    private void pickContainer(int titleResId, Callback<Container> callback) {
        final ArrayList<Container> containers = manager.getContainers();
        if (containers.isEmpty()) {
            AppUtils.showToast(getContext(), R.string.files_no_containers);
            return;
        }
        if (containers.size() == 1) {
            callback.call(containers.get(0));
            return;
        }
        Context context = requireContext();
        ContentDialog dialog = new ContentDialog(context, R.layout.create_shortcut_dialog);
        dialog.setTitle(titleResId);
        Spinner sContainer = dialog.findViewById(R.id.SContainer);
        ArrayList<String> names = new ArrayList<>();
        int lastId = preferences.getInt("files_last_container", -1);
        int selection = 0;
        for (int i = 0; i < containers.size(); i++) {
            names.add(containers.get(i).getName());
            if (containers.get(i).id == lastId) selection = i;
        }
        sContainer.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, names));
        sContainer.setSelection(selection);
        dialog.setOnConfirmCallback(() -> {
            int position = sContainer.getSelectedItemPosition();
            if (position < 0) return;
            Container container = containers.get(position);
            preferences.edit().putInt("files_last_container", container.id).apply();
            callback.call(container);
        });
        dialog.show();
    }

    /** Runs the file with the container's own settings (no shortcut overrides). */
    private void runInContainer(Container container, File exe) {
        Activity activity = getActivity();
        if (activity == null) return;
        WineShortcuts.ensureDrive(activity, container, exe);
        Intent intent = new Intent(activity, XServerDisplayActivity.class);
        intent.putExtra("container_id", container.id);
        intent.putExtra("exec_path", exe.getAbsolutePath());
        intent.putExtra("files_return_path", exe.getParent());
        activity.startActivity(intent);
    }

    private void createWineShortcut(Container container, File exe) {
        File gameFolder = exe.getParentFile();
        String suggested = gameFolder != null && findRoot(gameFolder) != null && !gameFolder.equals(findRoot(gameFolder))
            ? gameFolder.getName() : FileUtils.getBasename(exe.getName());
        ContentDialog.prompt(getContext(), R.string.files_shortcut_name, suggested, (input) -> {
            String name = StringUtils.clearReservedChars(input.trim());
            if (name.isEmpty()) return;
            File shortcut = WineShortcuts.create(getContext(), manager, container, exe, name, null, null);
            if (shortcut == null) {
                AppUtils.showToast(getContext(), R.string.files_operation_failed);
                return;
            }
            ContentDialog.confirm(getContext(), R.string.files_shortcut_created, () -> {
                Activity activity = getActivity();
                if (activity == null) return;
                Intent intent = new Intent(activity, XServerDisplayActivity.class);
                intent.putExtra("container_id", container.id);
                intent.putExtra("shortcut_path", shortcut.getPath());
                intent.putExtra("files_return_path", exe.getParent());
                activity.startActivity(intent);
            });
        });
    }

    /** .wcp and .tzst files can be Contents packages (Wine, DXVK, Box64, components ...). */
    private static boolean isContentPackage(Entry entry) {
        if (entry.dir || !entry.isLocal()) return false;
        String name = entry.name.toLowerCase(Locale.ENGLISH);
        return name.endsWith(".wcp") || name.endsWith(".tzst");
    }

    private void installContent(File file) {
        MainActivity activity = (MainActivity)getActivity();
        if (activity != null) activity.showContentsInstall(file.getPath());
    }

    private void addExtractItems(Menu menu, Entry archive) {
        if (isContentPackage(archive)) menu.add(0, MENU_INSTALL_CONTENT, 0, R.string.files_install_content);
        if (!SevenZip.isArchive(new File(archive.name))) return;
        String base = SevenZip.getBaseName(new File(archive.name));
        if (archive.isRemote()) {
            if (!archive.remoteParent().isEmpty()) {
                menu.add(0, MENU_EXTRACT_HERE, 0, R.string.files_extract_here);
                menu.add(0, MENU_EXTRACT_FOLDER, 0, getString(R.string.files_extract_to_folder, base));
            }
            menu.add(0, MENU_EXTRACT_DOWNLOADS, 0, getString(R.string.files_extract_to_downloads, base));
        }
        else {
            menu.add(0, MENU_EXTRACT_HERE, 0, R.string.files_extract_here);
            menu.add(0, MENU_EXTRACT_FOLDER, 0, getString(R.string.files_extract_to_folder, base));
        }
        menu.add(0, MENU_EXTRACT_TO, 0, R.string.files_extract_to);
    }

    private boolean onExtractItem(int itemId, Entry archive) {
        if (itemId == MENU_INSTALL_CONTENT) {
            installContent(archive.file);
            return true;
        }
        if (itemId == MENU_EXTRACT_HERE) {
            if (archive.isRemote()) extractRemoteHere(archive, false);
            else extract(archive.file, archive.file.getParentFile(), false, null);
        }
        else if (itemId == MENU_EXTRACT_FOLDER) {
            if (archive.isRemote()) extractRemoteHere(archive, true);
            else extract(archive.file, new File(archive.file.getParentFile(), SevenZip.getBaseName(archive.file)), true, null);
        }
        else if (itemId == MENU_EXTRACT_DOWNLOADS) {
            extractRemote(archive, Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS));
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
                if (archive.isRemote()) extractRemote(archive, new File(path));
                else extract(archive.file, new File(path), false, null);
            });
            activity.startPicker(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), MainActivity.OPEN_FILE_REQUEST_CODE, null);
        }
        else return false;
        return true;
    }

    private void showItemMenu(View anchor, Entry item) {
        if (item.kind == Entry.Kind.STORAGE_ROOT) {
            showStorageMenu(anchor, item.file);
            return;
        }
        if (item.kind == Entry.Kind.NETWORK) {
            openFolder(item);
            return;
        }
        PopupMenu popup = new PopupMenu(getContext(), anchor);
        Menu menu = popup.getMenu();
        if (item.kind == Entry.Kind.SERVER) {
            menu.add(0, MENU_EDIT_SERVER, 0, R.string.files_edit_server);
            menu.add(0, MENU_REMOVE_SERVER, 0, R.string.remove);
            popup.setOnMenuItemClickListener((menuItem) -> {
                if (menuItem.getItemId() == MENU_EDIT_SERVER) showServerDialog(item.server);
                else removeServer(item.server);
                return true;
            });
            popup.show();
            return;
        }

        final List<Entry> targets = getTargets(item);
        final boolean single = targets.size() == 1;
        final boolean local = item.isLocal();
        final boolean shareList = item.isRemote() && item.remoteParent().isEmpty();
        if (single && !item.dir && SevenZip.isArchive(new File(item.name))) addExtractItems(menu, item);
        if (single) addMountItem(menu, item);
        if (single && isWineExecutable(item)) addInstallerItems(menu, item);
        if (single && !item.dir && item.isRemote()) menu.add(0, MENU_EDIT_TEXT, 0, R.string.files_edit_as_text);
        if (single && !item.dir && local) menu.add(0, MENU_OPEN_WITH, 0, R.string.files_open_with);
        menu.add(0, MENU_COPY, 0, R.string.copy);
        if (!shareList) {
            menu.add(0, MENU_CUT, 0, R.string.cut);
            if (local) menu.add(0, MENU_COMPRESS, 0, R.string.files_compress);
            if (single) menu.add(0, MENU_RENAME, 0, R.string.rename);
            menu.add(0, MENU_DELETE, 0, R.string.remove);
        }
        if (local) menu.add(0, MENU_INFO, 0, R.string.information);

        popup.setOnMenuItemClickListener((menuItem) -> {
            int id = menuItem.getItemId();
            if (onExtractItem(id, item) || onWineItem(id, item.file)) return true;
            if (id == MENU_OPEN_WITH) openWith(item.file);
            else if (id == MENU_EDIT_TEXT) editText(item);
            else if (id == MENU_COPY || id == MENU_CUT) setClip(targets, id == MENU_CUT);
            else if (id == MENU_COMPRESS) showCompressDialog(targets);
            else if (id == MENU_RENAME) rename(item);
            else if (id == MENU_DELETE) deleteEntries(targets);
            else if (id == MENU_INFO) showInfo(targets);
            return true;
        });
        popup.show();
    }

    private void rename(Entry entry) {
        ContentDialog.prompt(getContext(), R.string.rename, entry.name, (name) -> {
            final String newName = name.trim();
            if (newName.isEmpty() || newName.equals(entry.name)) return;
            for (Entry e : entries) {
                if (e.name.equals(newName)) {
                    AppUtils.showToast(getContext(), R.string.there_already_file_with_that_name);
                    return;
                }
            }
            if (entry.isRemote()) {
                runNetwork(() -> netDrives.rename(entry.server, entry.path, NetDrives.join(entry.remoteParent(), newName), entry.dir, null));
            }
            else {
                if (!entry.file.renameTo(new File(entry.file.getParentFile(), newName)))
                    AppUtils.showToast(getContext(), R.string.files_operation_failed);
                refreshContent();
            }
        });
    }

    private interface NetAction {
        void run() throws NetDrives.NetException;
    }

    /** Runs a quick network call (mkdir, rename, delete) and refreshes. */
    private void runNetwork(NetAction action) {
        final Context context = getContext();
        preloaderDialog.show(R.string.loading);
        worker.execute(() -> {
            String error = null;
            try {
                action.run();
            }
            catch (NetDrives.NetException e) {
                error = e.getMessage();
            }
            final String message = error;
            runOnUi(() -> {
                preloaderDialog.close();
                if (message != null) ContentDialog.alert(context, getString(R.string.files_network_error, message), null);
                remoteChildCountCache.clear();
                refreshContent();
            });
        });
    }

    private void showInfo(List<Entry> targets) {
        final Context context = getContext();
        preloaderDialog.show(R.string.loading);
        worker.execute(() -> {
            long[] totals = new long[3];
            for (Entry entry : targets) measure(entry.file, totals);
            File first = targets.get(0).file;
            String text = (targets.size() == 1 ? first.getPath() + "\n\n" : "")
                + context.getString(R.string.files_info_size, StringUtils.formatBytes(totals[0]))
                + "\n" + context.getString(R.string.files_info_count, totals[1], totals[2])
                + (targets.size() == 1 ? "\n" + DateFormat.getDateTimeInstance().format(new Date(first.lastModified())) : "");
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
            if (children != null) for (File child : children) if (!isLinkedFolder(child)) measure(child, totals);
        }
        else {
            totals[0] += file.length();
            totals[1]++;
        }
    }

    // ---- network servers ----

    private void showServerDialog(final NetDrives.Server existing) {
        final Context context = getContext();
        final ContentDialog dialog = new ContentDialog(context, R.layout.net_server_dialog);
        dialog.setTitle(existing == null ? R.string.files_add_server : R.string.files_edit_server);
        final EditText etName = dialog.findViewById(R.id.ETName);
        final EditText etHost = dialog.findViewById(R.id.ETHost);
        final EditText etUser = dialog.findViewById(R.id.ETUser);
        final EditText etPassword = dialog.findViewById(R.id.ETPassword);
        final EditText etDomain = dialog.findViewById(R.id.ETDomain);
        if (existing != null) {
            etName.setText(existing.name);
            etHost.setText(existing.host);
            etUser.setText(existing.user);
            etDomain.setText(existing.domain);
            etPassword.setHint(R.string.files_password_unchanged);
        }

        dialog.setOnConfirmCallback(() -> {
            final NetDrives.Server server = new NetDrives.Server();
            server.host = etHost.getText().toString().trim();
            server.name = etName.getText().toString().trim().replace("[", "(").replace("]", ")");
            if (server.name.isEmpty()) server.name = NetDrives.cleanHost(server.host);
            server.user = etUser.getText().toString().trim();
            server.domain = etDomain.getText().toString().trim();
            final String password = etPassword.getText().toString();
            if (server.host.isEmpty()) return;

            preloaderDialog.show(R.string.files_connecting);
            worker.execute(() -> {
                String error = null;
                try {
                    if (!password.isEmpty()) server.pass = netDrives.obscure(password);
                    else if (existing != null) server.pass = existing.pass;
                    ArrayList<NetDrives.Server> servers = NetDrives.loadServers();
                    servers.removeIf((s) -> s.name.equalsIgnoreCase(server.name)
                        || (existing != null && s.name.equalsIgnoreCase(existing.name)));
                    servers.add(server);
                    if (!NetDrives.saveServers(servers)) error = getString(R.string.files_operation_failed);
                }
                catch (NetDrives.NetException e) {
                    error = e.getMessage();
                }
                final String message = error;
                runOnUi(() -> {
                    preloaderDialog.close();
                    if (message != null) ContentDialog.alert(context, getString(R.string.files_network_error, message), null);
                    refreshContent();
                });
            });
        });
        dialog.show();
    }

    private void removeServer(NetDrives.Server server) {
        ContentDialog.confirm(getContext(), getString(R.string.files_delete_one, server.name), () -> {
            ArrayList<NetDrives.Server> servers = NetDrives.loadServers();
            servers.removeIf((s) -> s.name.equalsIgnoreCase(server.name));
            if (!NetDrives.saveServers(servers)) AppUtils.showToast(getContext(), R.string.files_operation_failed);
            refreshContent();
        });
    }

    // ---- 7-Zip: extract / compress ----

    private void extract(final File archive, final File outDir, final boolean toNewFolder, final Runnable afterwards) {
        extract(archive, outDir, toNewFolder, false, (ok) -> {
            if (afterwards != null) afterwards.run();
        });
    }

    private void extract(final File archive, final File outDir, final boolean toNewFolder, final boolean quietSuccess, final Callback<Boolean> onDone) {
        final Context context = getContext();
        preloaderDialog.show(R.string.loading);
        worker.execute(() -> {
            boolean needsPassword = SevenZip.needsPassword(context, archive);
            runOnUi(() -> {
                preloaderDialog.close();
                if (needsPassword) askPasswordAndExtract(archive, outDir, toNewFolder, quietSuccess, onDone);
                else runExtract(archive, outDir, toNewFolder, null, quietSuccess, onDone);
            });
        });
    }

    private void askPasswordAndExtract(File archive, File outDir, boolean toNewFolder, boolean quietSuccess, Callback<Boolean> onDone) {
        final ContentDialog dialog = new ContentDialog(getContext());
        dialog.setTitle(R.string.files_password);
        final EditText editText = dialog.findViewById(R.id.EditText);
        editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        editText.setVisibility(View.VISIBLE);
        final boolean[] confirmed = {false};
        dialog.setOnConfirmCallback(() -> {
            confirmed[0] = true;
            runExtract(archive, outDir, toNewFolder, editText.getText().toString(), quietSuccess, onDone);
        });
        dialog.setOnDismissListener((d) -> {
            if (!confirmed[0] && onDone != null) onDone.call(false);
        });
        dialog.show();
    }

    private void runExtract(final File archive, final File outDir, final boolean toNewFolder, final String password, final boolean quietSuccess, final Callback<Boolean> onDone) {
        final Context context = getContext();
        if (!outDir.isDirectory() && !outDir.mkdirs()) {
            AppUtils.showToast(context, R.string.files_operation_failed);
            if (onDone != null) onDone.call(false);
            return;
        }
        final SevenZip.Task task = new SevenZip.Task();
        if (!beginLongOperation(R.string.files_extracting, task::cancel)) {
            if (onDone != null) onDone.call(false);
            return;
        }
        worker.execute(() -> {
            transfer.setPaths(displayPath(archive), displayPath(outDir));
            SevenZip.Result result = SevenZip.extract(context, archive, outDir, password, toNewFolder, task,
                (percent) -> transfer.setPercent(percent));
            endLongOperation();
            runOnUi(() -> {
                if (result.isWrongPassword() && !result.canceled) {
                    AppUtils.showToast(context, R.string.files_wrong_password);
                    askPasswordAndExtract(archive, outDir, toNewFolder, quietSuccess, onDone);
                    return;
                }
                boolean ok = !result.canceled && result.isSuccess();
                if (result.canceled) AppUtils.showToast(context, R.string.files_canceled);
                else if (result.isSuccess()) {
                    if (!quietSuccess) AppUtils.showToast(context, getString(R.string.files_extracted_to, outDir.getPath()));
                }
                else showErrors(result);
                if (onDone != null) onDone.call(ok);
                if (!quietSuccess || !ok) refreshContent();
            });
        });
    }

    /** All volumes of a multi-volume archive listed next to it (or just the archive). */
    private List<Entry> getVolumes(Entry archive) {
        ArrayList<Entry> volumes = new ArrayList<>();
        String name = archive.name;
        String prefix = null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)^(.*\\.(?:7z|zip|rar|tar))\\.\\d{3}$").matcher(name);
        if (m.matches()) prefix = m.group(1) + ".";
        else {
            m = java.util.regex.Pattern.compile("(?i)^(.*)\\.part\\d+\\.rar$").matcher(name);
            if (m.matches()) prefix = m.group(1) + ".part";
            else if (name.toLowerCase(Locale.ENGLISH).endsWith(".rar")) {
                // old style volumes: name.rar, name.r00, name.r01...
                String stem = name.substring(0, name.length() - 4);
                for (Entry e : entries) {
                    if (!e.dir && e.name.regionMatches(true, 0, stem + ".r", 0, stem.length() + 2)
                        && e.name.length() == stem.length() + 4 && Character.isDigit(e.name.charAt(e.name.length() - 1))) volumes.add(e);
                }
            }
        }
        if (prefix != null) {
            for (Entry e : entries) {
                if (!e.dir && e.name.regionMatches(true, 0, prefix, 0, prefix.length())) volumes.add(e);
            }
        }
        if (!volumes.contains(archive)) volumes.add(0, archive);
        return volumes;
    }

    /** Downloads an archive (and its volumes) next to the destination, extracts it into <dest>/<name>/, then removes the download. */
    private void extractRemote(final Entry archive, final File destParent) {
        final Context context = getContext();
        final List<Entry> volumes = getVolumes(archive);
        final File tmp = new File(destParent, ".winlutus-download-" + System.currentTimeMillis());
        final CopyTask task = new CopyTask();
        if (!beginLongOperation(R.string.files_downloading, task::cancel)) return;
        worker.execute(() -> {
            String error = null;
            if (!tmp.isDirectory() && !tmp.mkdirs()) error = getString(R.string.files_operation_failed);
            long total = 0;
            for (Entry v : volumes) total += v.size;
            final long totalBytes = total;
            long done = 0;
            for (int i = 0; i < volumes.size() && error == null && !task.canceled; i++) {
                Entry v = volumes.get(i);
                final long before = done;
                task.job = new NetDrives.Job();
                try {
                    transfer.setPaths(displayPath(v), displayPath(destParent) + "/" + v.name);
                    transfer.setFiles(i, volumes.size());
                    netDrives.copy(NetDrives.serverFs(v.server, v.remoteParent()), NetDrives.localFs(tmp), v.name, false, false, task.job,
                        (bytes, all, files, allFiles) -> transfer.setBytes(before + bytes, totalBytes));
                }
                catch (NetDrives.NetException e) {
                    if (!task.canceled) error = e.getMessage();
                }
                done += v.size;
            }
            final String message = error;
            endLongOperation();
            runOnUi(() -> {
                Runnable cleanup = () -> Executors.newSingleThreadExecutor().execute(() -> FileUtils.delete(tmp));
                if (task.canceled || message != null) {
                    cleanup.run();
                    if (task.canceled) AppUtils.showToast(context, R.string.files_canceled);
                    else ContentDialog.alert(context, getString(R.string.files_network_error, message), null);
                    return;
                }
                File local = new File(tmp, archive.name);
                extract(local, new File(destParent, SevenZip.getBaseName(local)), true, cleanup);
            });
        });
    }

    /** Downloads a remote archive to app cache, extracts it locally, then uploads the extracted files back to the remote folder. */
    private void extractRemoteHere(final Entry archive, final boolean toFolder) {
        final Context context = getContext();
        if (context == null) return;
        final List<Entry> volumes = getVolumes(archive);
        final File stage = new File(context.getCacheDir(), "remote-extract-" + System.currentTimeMillis());
        final File dlDir = new File(stage, "dl");
        final File outDir = new File(stage, "out");
        final CopyTask task = new CopyTask();
        if (!beginLongOperation(R.string.files_downloading, task::cancel)) return;
        worker.execute(() -> {
            String error = null;
            if (!dlDir.mkdirs() || !outDir.mkdirs()) error = getString(R.string.files_operation_failed);
            long total = 0;
            for (Entry v : volumes) total += v.size;
            final long totalBytes = total;
            long done = 0;
            for (int i = 0; i < volumes.size() && error == null && !task.canceled; i++) {
                Entry v = volumes.get(i);
                final long before = done;
                task.job = new NetDrives.Job();
                try {
                    transfer.setPaths(displayPath(v), dlDir.getPath() + "/" + v.name);
                    transfer.setFiles(i, volumes.size());
                    netDrives.copy(NetDrives.serverFs(v.server, v.remoteParent()), NetDrives.localFs(dlDir), v.name, false, false, task.job,
                        (bytes, all, files, allFiles) -> transfer.setBytes(before + bytes, totalBytes));
                }
                catch (NetDrives.NetException e) {
                    if (!task.canceled) error = e.getMessage();
                }
                done += v.size;
            }
            final String message = error;
            endLongOperation();
            runOnUi(() -> {
                if (task.canceled || message != null) {
                    Executors.newSingleThreadExecutor().execute(() -> FileUtils.delete(stage));
                    if (task.canceled) AppUtils.showToast(context, R.string.files_canceled);
                    else ContentDialog.alert(context, getString(R.string.files_network_error, message), null);
                    return;
                }
                File local = new File(dlDir, archive.name);
                File extractTarget = toFolder ? new File(outDir, SevenZip.getBaseName(local)) : outDir;
                extract(local, extractTarget, toFolder, true, (ok) -> {
                    if (!ok) {
                        Executors.newSingleThreadExecutor().execute(() -> FileUtils.delete(stage));
                        return;
                    }
                    uploadExtractedToRemote(archive, dlDir, outDir, stage, toFolder ? SevenZip.getBaseName(local) : null);
                });
            });
        });
    }

    private void uploadExtractedToRemote(final Entry archive, final File dlDir, final File outDir, final File stage, final String subFolderName) {
        final Context context = getContext();
        final CopyTask task = new CopyTask();
        if (!beginLongOperation(R.string.files_copying, task::cancel)) {
            Executors.newSingleThreadExecutor().execute(() -> FileUtils.delete(stage));
            return;
        }
        worker.execute(() -> {
            FileUtils.delete(dlDir);
            File[] children = outDir.listFiles();
            String error = null;
            if (children != null && children.length > 0) {
                long[] totals = new long[3];
                for (File child : children) measure(child, totals);
                final long totalBytes = totals[0];
                final long totalFiles = totals[1];
                transfer.setFiles(0, totalFiles);
                transfer.setBytes(0, totalBytes);

                String dstFs = NetDrives.serverFs(archive.server, archive.remoteParent());
                String srcFs = NetDrives.localFs(outDir);
                long bytesDone = 0, filesDone = 0;
                for (int i = 0; i < children.length && error == null && !task.canceled; i++) {
                    File child = children[i];
                    long[] itemTotals = new long[3];
                    measure(child, itemTotals);
                    final long baseBytes = bytesDone;
                    final long baseFiles = filesDone;
                    task.job = new NetDrives.Job();
                    try {
                        String remoteDest = archive.server.name + "/" + NetDrives.join(archive.remoteParent(), child.getName());
                        transfer.setPaths(child.getName(), remoteDest);
                        netDrives.copy(srcFs, dstFs, child.getName(), child.isDirectory(), false, task.job, (bytes, all, files, allFiles) -> {
                            transfer.setFiles(Math.min(totalFiles, baseFiles + files), totalFiles);
                            transfer.setBytes(Math.min(totalBytes, baseBytes + bytes), totalBytes);
                        });
                        bytesDone += itemTotals[0];
                        filesDone += itemTotals[1];
                        transfer.setFiles(Math.min(totalFiles, filesDone), totalFiles);
                        transfer.setBytes(Math.min(totalBytes, bytesDone), totalBytes);
                    }
                    catch (NetDrives.NetException e) {
                        if (!task.canceled) error = e.getMessage();
                    }
                }
            }
            FileUtils.delete(stage);
            final String message = error;
            endLongOperation();
            runOnUi(() -> {
                if (task.canceled) AppUtils.showToast(context, R.string.files_canceled);
                else if (message != null) ContentDialog.alert(context, getString(R.string.files_network_error, message), null);
                else {
                    String dest = archive.server.name + "/" + (subFolderName != null
                        ? NetDrives.join(archive.remoteParent(), subFolderName)
                        : archive.remoteParent());
                    AppUtils.showToast(context, getString(R.string.files_extracted_to, dest));
                }
                remoteChildCountCache.clear();
                refreshContent();
            });
        });
    }

    private void showCompressDialog(final List<Entry> targets) {
        final File dir = currentLocalDir();
        if (targets.isEmpty() || dir == null) return;
        final Context context = getContext();
        final ContentDialog dialog = new ContentDialog(context, R.layout.compress_dialog);
        dialog.setTitle(R.string.files_compress);

        final EditText etName = dialog.findViewById(R.id.ETName);
        String defaultName = targets.size() == 1 ? targets.get(0).name : dir.getName();
        if (targets.size() == 1 && !targets.get(0).dir) {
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
            final ArrayList<File> files = new ArrayList<>();
            for (Entry entry : targets) files.add(entry.file);
            if (archive.exists()) {
                ContentDialog.confirm(context, getString(R.string.files_archive_exists, archive.getName()), () -> {
                    if (archive.delete()) runCompress(archive, files, fmt, mx);
                    else AppUtils.showToast(context, R.string.files_operation_failed);
                });
            }
            else runCompress(archive, files, fmt, mx);
        });
        dialog.show();
    }

    private void runCompress(final File archive, final List<File> files, final SevenZip.Format format, final int level) {
        final Context context = getContext();
        final SevenZip.Task task = new SevenZip.Task();
        clearSelection();
        if (!beginLongOperation(R.string.files_compressing, task::cancel)) return;
        worker.execute(() -> {
            transfer.setPaths(files.size() == 1 ? displayPath(files.get(0)) : getResources().getQuantityString(R.plurals.files_item_count, files.size(), files.size()),
                displayPath(archive));
            SevenZip.Result result = SevenZip.compress(context, archive, files, format, level, task,
                (percent) -> transfer.setPercent(percent));
            if (result.canceled) archive.delete();
            endLongOperation();
            runOnUi(() -> {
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

    private void setClip(List<Entry> targets, boolean move) {
        clip.clear();
        clip.addAll(targets);
        clipMove = move;
        pasteButton.setVisibility(View.VISIBLE);
        clearSelection();
    }

    @Override
    public void clearClipboard() {
        super.clearClipboard();
        clip.clear();
        if (pasteButton != null) pasteButton.setVisibility(View.GONE);
    }

    @Override
    protected void pasteFiles() {
        if (clip.isEmpty()) return;
        if (!isWritableLocation()) {
            AppUtils.showToast(getContext(), R.string.you_cannot_paste_files_here);
            return;
        }
        final Entry location = current();
        final File localDir = currentLocalDir();
        final ArrayList<Entry> sources = new ArrayList<>(clip);
        final boolean move = clipMove;

        HashSet<String> names = new HashSet<>();
        for (Entry e : entries) names.add(e.name);
        int existing = 0;
        for (Entry source : sources) {
            if (localDir != null && source.isLocal()) {
                if (source.dir && (localDir.getPath() + "/").startsWith(source.file.getPath() + "/")) {
                    AppUtils.showToast(getContext(), R.string.files_cannot_paste_into_itself);
                    return;
                }
                File parent = source.file.getParentFile();
                if (move && localDir.equals(parent)) {
                    clearClipboard();
                    return;
                }
            }
            if (localDir == null && source.isRemote() && source.server.name.equals(location.server.name)) {
                if (source.dir && (location.path + "/").startsWith(source.path + "/")) {
                    AppUtils.showToast(getContext(), R.string.files_cannot_paste_into_itself);
                    return;
                }
                if (move && source.remoteParent().equals(location.path)) {
                    clearClipboard();
                    return;
                }
            }
            if (names.contains(source.name)) existing++;
        }

        if (existing > 0) {
            final HashSet<String> existingNames = new HashSet<>(names);
            ContentDialog conflictDialog = new ContentDialog(getContext());
            conflictDialog.setMessage(getString(R.string.files_overwrite_existing, existing));
            Button btOverwrite = conflictDialog.findViewById(R.id.BTConfirm);
            Button btCancel = conflictDialog.findViewById(R.id.BTCancel);
            Button btSkip = conflictDialog.findViewById(R.id.BTReset);
            int padH = (int) com.winlator.core.UnitUtils.dpToPx(14);
            for (Button b : new Button[]{btSkip, btCancel, btOverwrite}) {
                b.setTextSize(14f);
                b.setPadding(padH, 0, padH, 0);
                b.setMinWidth(0);
                b.setMinimumWidth(0);
                b.setSingleLine(true);
            }
            btOverwrite.setText(R.string.files_overwrite);
            conflictDialog.setOnConfirmCallback(() -> runPaste(sources, location, move, false, existingNames));

            btSkip.setText(R.string.files_skip);
            btSkip.setVisibility(View.VISIBLE);
            btSkip.setOnClickListener(v -> {
                conflictDialog.dismiss();
                runPaste(sources, location, move, true, existingNames);
            });
            conflictDialog.show();
        }
        else runPaste(sources, location, move, false, null);
    }

    private void runPaste(final List<Entry> sources, final Entry location, final boolean move,
                          final boolean skipExisting, @Nullable final Set<String> existingNames) {
        final Context context = getContext();
        final File localDir = location.isLocal() ? location.file : null;

        // Filter out top-level files that already exist when skipping existing files.
        final ArrayList<Entry> activeSources = new ArrayList<>();
        for (Entry source : sources) {
            if (skipExisting && !source.dir) {
                boolean exists = localDir != null
                    ? new File(localDir, source.name).exists()
                    : (existingNames != null && existingNames.contains(source.name));
                if (exists) continue;
            }
            activeSources.add(source);
        }
        if (activeSources.isEmpty()) {
            clearClipboard();
            refreshContent();
            return;
        }

        // Fast path: handle instant same-storage local renames without spinning up the transfer service/dialog.
        final ArrayList<Entry> remaining = new ArrayList<>();
        if (move && localDir != null) {
            for (Entry source : activeSources) {
                if (source.isLocal() && source.file != null) {
                    File target = new File(localDir, source.name);
                    if (!target.exists() && source.file.renameTo(target)) continue;
                }
                remaining.add(source);
            }
            if (remaining.isEmpty()) {
                clearClipboard();
                refreshContent();
                return;
            }
        }
        else {
            remaining.addAll(activeSources);
        }

        final CopyTask task = new CopyTask();
        if (!beginLongOperation(move ? R.string.files_moving : R.string.files_copying, task::cancel)) return;
        clearClipboard();
        worker.execute(() -> {
            String error = null;
            ArrayList<Entry> localCopies = new ArrayList<>();
            ArrayList<Entry> netCopies = new ArrayList<>();
            for (Entry source : remaining) {
                if (source.isLocal() && localDir != null) {
                    // A move inside the same storage is a rename: instant, whatever the size.
                    File target = new File(localDir, source.name);
                    if (move && !target.exists() && source.file.renameTo(target)) continue;
                    localCopies.add(source);
                }
                else netCopies.add(source);
            }

            long[] totals = new long[3];
            for (Entry source : localCopies) measure(source.file, totals);
            long[] done = {0, totals[0], 0, totals[1]};
            final String targetDir = localDir != null ? displayPath(localDir) : "";
            byte[] buffer = new byte[1 << 20];
            for (Entry source : localCopies) {
                if (task.canceled) break;
                if (!copyRecursive(source.file, new File(localDir, source.name), buffer, done, task, targetDir + "/" + source.name, skipExisting, move && skipExisting)) {
                    if (!task.canceled) error = getString(R.string.files_operation_failed) + ": " + source.name;
                    break;
                }
                if (move) {
                    if (skipExisting) deleteEmptyDirs(source.file);
                    else FileUtils.delete(source.file);
                }
            }

            String dstFs = localDir != null ? NetDrives.localFs(localDir) : NetDrives.serverFs(location.server, location.path);
            final long[] itemBytes = new long[netCopies.size()];
            final long[] itemFiles = new long[netCopies.size()];
            long measuredBytes = 0, measuredFiles = 0;
            boolean hasKnownTotals = !netCopies.isEmpty();
            for (int i = 0; i < netCopies.size() && error == null && !task.canceled && hasKnownTotals; i++) {
                Entry source = netCopies.get(i);
                if (source.isLocal()) {
                    long[] m = new long[3];
                    measure(source.file, m);
                    itemBytes[i] = m[0];
                    itemFiles[i] = m[1];
                }
                else if (!source.dir) {
                    itemBytes[i] = Math.max(0, source.size);
                    itemFiles[i] = 1;
                }
                else {
                    transfer.setPaths(displayPath(source), displayPath(location) + "/" + source.name);
                    task.job = new NetDrives.Job();
                    try {
                        NetDrives.SizeInfo info = netDrives.size(source.server, source.path, task.job);
                        itemBytes[i] = Math.max(0, info.bytes);
                        itemFiles[i] = Math.max(0, info.count);
                    }
                    catch (NetDrives.NetException e) {
                        if (!task.canceled) hasKnownTotals = false;
                    }
                }
                measuredBytes += itemBytes[i];
                measuredFiles += itemFiles[i];
                if (hasKnownTotals && !task.canceled) {
                    transfer.setFiles(0, measuredFiles);
                    transfer.setBytes(0, measuredBytes);
                }
            }

            final boolean useKnownTotals = hasKnownTotals && !task.canceled;
            final long totalNetBytes = measuredBytes;
            final long totalNetFiles = measuredFiles;
            if (useKnownTotals) {
                transfer.setFiles(0, totalNetFiles);
                transfer.setBytes(0, totalNetBytes);
            }

            final long[] bytesDone = {0}, filesDone = {0}, filesSeen = {0};
            for (int i = 0; i < netCopies.size() && error == null && !task.canceled; i++) {
                Entry source = netCopies.get(i);
                String srcFs = source.isLocal() ? NetDrives.localFs(source.file.getParentFile())
                    : NetDrives.serverFs(source.server, source.remoteParent());
                final int index = i, count = netCopies.size();
                task.job = new NetDrives.Job();
                try {
                    transfer.setPaths(displayPath(source), displayPath(location) + "/" + source.name);
                    final long baseBytes = bytesDone[0];
                    final long baseFiles = filesDone[0];
                    filesSeen[0] = 0;
                    if (!useKnownTotals) transfer.setFiles(baseFiles, baseFiles + count - index);
                    netDrives.copy(srcFs, dstFs, source.name, source.dir, move, skipExisting, task.job, (bytes, all, files, allFiles) -> {
                        if (useKnownTotals) {
                            long overallBytes = totalNetBytes > 0 ? Math.min(totalNetBytes, baseBytes + bytes) : baseBytes + bytes;
                            long overallFiles = totalNetFiles > 0 ? Math.min(totalNetFiles, baseFiles + files) : baseFiles + files;
                            transfer.setFiles(overallFiles, totalNetFiles);
                            transfer.setBytes(overallBytes, totalNetBytes);
                        }
                        else {
                            filesSeen[0] = Math.max(1, allFiles);
                            // Items not started yet count as one file each until rclone lists them.
                            transfer.setFiles(baseFiles + files, baseFiles + filesSeen[0] + count - index - 1);
                            transfer.setBytes(bytes, all);
                        }
                    });
                    if (move && source.isLocal() && source.dir && source.file != null) {
                        deleteEmptyDirs(source.file);
                    }
                    if (useKnownTotals) {
                        bytesDone[0] += itemBytes[i];
                        filesDone[0] += itemFiles[i];
                        transfer.setFiles(Math.min(totalNetFiles, filesDone[0]), totalNetFiles);
                        transfer.setBytes(Math.min(totalNetBytes, bytesDone[0]), totalNetBytes);
                    }
                    else {
                        filesDone[0] += Math.max(1, filesSeen[0]);
                    }
                }
                catch (NetDrives.NetException e) {
                    if (!task.canceled) error = getString(R.string.files_network_error, source.name + ": " + e.getMessage());
                }
            }

            final boolean hadNetCopies = !netCopies.isEmpty();
            final String message = error;
            final Context appCtx = context != null ? context.getApplicationContext() : null;
            final String destLabel = displayPath(location);
            final int totalItems = sources.size();
            final String singleName = totalItems == 1 ? sources.get(0).name : null;
            endLongOperation();
            if (!task.canceled && appCtx != null) {
                String notifTitle = message != null
                    ? (move ? "Move failed" : "Copy failed")
                    : (move ? "Move complete" : "Copy complete");
                String notifText = message != null
                    ? message
                    : (singleName != null ? singleName + " → " + destLabel : totalItems + " items → " + destLabel);
                com.winlator.services.FileTransferService.notifyComplete(appCtx, notifTitle, notifText);
            }
            runOnUi(() -> {
                if (task.canceled) AppUtils.showToast(context, R.string.files_canceled);
                else if (message != null) ContentDialog.alert(context, message, null);
                if (hadNetCopies) remoteChildCountCache.clear();
                refreshContent();
            });
        });
    }

    /** Removes empty subdirectories bottom-up and deletes dir itself only if empty. */
    private static void deleteEmptyDirs(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory() && !isLinkedFolder(child)) deleteEmptyDirs(child);
            }
        }
        String[] remaining = dir.list();
        if (remaining != null && remaining.length == 0) dir.delete();
    }

    /** done: [0] bytes copied, [1] total bytes, [2] files copied, [3] total files. */
    private boolean copyRecursive(File source, File target, byte[] buffer, long[] done, CopyTask task,
                                  String targetLabel, boolean skipExisting, boolean deleteMovedFiles) {
        if (task.canceled) return false;
        if (source.isDirectory()) {
            if (!target.isDirectory() && !target.mkdirs()) return false;
            File[] children = source.listFiles();
            boolean ok = true;
            if (children != null) {
                for (File child : children) if (!isLinkedFolder(child)) ok &= copyRecursive(child, new File(target, child.getName()), buffer, done, task, targetLabel + "/" + child.getName(), skipExisting, deleteMovedFiles);
            }
            return ok;
        }
        if (skipExisting && target.exists()) {
            done[0] += source.length();
            done[2]++;
            transfer.setBytes(done[0], done[1]);
            transfer.setFiles(done[2], done[3]);
            return true;
        }
        transfer.setPaths(displayPath(source), targetLabel);
        transfer.setFiles(done[2], done[3]);
        try (FileInputStream in = new FileInputStream(source); FileOutputStream out = new FileOutputStream(target)) {
            int n;
            long lastReport = 0;
            while ((n = in.read(buffer)) > 0) {
                if (task.canceled) return false;
                out.write(buffer, 0, n);
                done[0] += n;
                long now = System.currentTimeMillis();
                if (now - lastReport >= 200) {
                    lastReport = now;
                    transfer.setBytes(done[0], done[1]);
                }
            }
            transfer.setBytes(done[0], done[1]);
        }
        catch (IOException e) {
            return false;
        }
        target.setLastModified(source.lastModified());
        if (deleteMovedFiles) source.delete();
        done[2]++;
        transfer.setFiles(done[2], done[3]);
        return true;
    }

    private void deleteEntries(final List<Entry> targets) {
        targets.removeIf((e) -> !isSelectable(e) || (e.isRemote() && e.remoteParent().isEmpty()));
        if (targets.isEmpty()) return;
        final Context context = getContext();
        String message = targets.size() == 1
            ? getString(R.string.files_delete_one, targets.get(0).name)
            : getString(R.string.files_delete_many, targets.size());
        for (Entry target : targets) {
            if (!isContainerSystemFile(target)) continue;
            message += "\n\n" + getString(R.string.files_delete_windows_warning);
            break;
        }
        ContentDialog.confirm(context, message, () -> {
            clearSelection();
            preloaderDialog.show(R.string.removing_files);
            worker.execute(() -> {
                String error = null;
                boolean hadRemote = false;
                for (Entry entry : targets) {
                    if (entry.isRemote()) {
                        hadRemote = true;
                        try {
                            netDrives.delete(entry.server, entry.path, entry.dir);
                        }
                        catch (NetDrives.NetException e) {
                            error = getString(R.string.files_network_error, entry.name + ": " + e.getMessage());
                        }
                    }
                    else if (!FileUtils.delete(entry.file) && entry.file.exists()) {
                        error = getString(R.string.files_operation_failed) + ": " + entry.name;
                    }
                }
                final boolean clearRemoteCache = hadRemote;
                final String text = error;
                runOnUi(() -> {
                    preloaderDialog.close();
                    if (text != null) ContentDialog.alert(context, text, null);
                    if (clearRemoteCache) remoteChildCountCache.clear();
                    refreshContent();
                });
            });
        });
    }

    // ---- helpers ----

    /** Starts the transfer dialog; false (with a message) while another transfer runs. */
    private boolean beginLongOperation(int textResId, Runnable onCancel) {
        if (transfer.isActive()) {
            AppUtils.showToast(getContext(), R.string.files_transfer_running);
            return false;
        }
        FragmentActivity activity = getActivity();
        if (activity != null) activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        transfer.start(getString(textResId), onCancel);
        return true;
    }

    /** Ends the transfer dialog; may be called from the worker thread, even after the view is gone. */
    private void endLongOperation() {
        final TransferProgressDialog current = transfer;
        current.finish();
        current.addOnFinished(() -> current.getActivity().getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
    }

    /** "/Download/x" for internal storage, "SD card/x" for external roots, "server/share/dir" for shares. */
    private String displayPath(File file) {
        File root = findRoot(file);
        if (root == null) return file.getPath();
        String rel = file.getPath().substring(root.getPath().length());
        if (root.equals(Environment.getExternalStorageDirectory())) {
            return rel.isEmpty() ? "/" : rel;
        }
        return getRootLabel(root) + rel;
    }

    private String displayPath(Entry entry) {
        if (entry.server != null) return entry.server.name + (entry.path.isEmpty() ? "" : "/" + entry.path);
        return entry.file != null ? displayPath(entry.file) : getTitle(entry);
    }

    private void runOnUi(Runnable runnable) {
        Activity activity = getActivity();
        if (activity != null) activity.runOnUiThread(() -> {
            if (isAdded()) runnable.run();
        });
    }

    private int getIconFor(Entry entry) {
        switch (entry.kind) {
            case STORAGE_ROOT: return containerRoots.containsKey(entry.file) && isDiscDrive(entry.file) ? R.drawable.files_type_disc : R.drawable.container_drive;
            case NETWORK: return R.drawable.icon_network;
            case SERVER: return R.drawable.container_drive;
            default: break;
        }
        if (entry.dir) return R.drawable.icon_folder_3d;
        String ext = FileUtils.getExtension(entry.name).toLowerCase(Locale.ENGLISH);
        if (ext.equals("exe") || ext.equals("bat") || ext.equals("msi")) return R.drawable.container_file_window;
        if (ext.equals("dll")) return R.drawable.container_file_library;
        if (ext.equals("lnk")) return R.drawable.container_file_link;
        if (DISC_IMAGE_EXTENSIONS.contains(ext)) return R.drawable.files_type_disc;
        if (ext.equals("apk")) return R.drawable.files_type_apk;
        if (ext.equals("zip")) return R.drawable.files_type_zip;
        if (ext.equals("rar")) return R.drawable.files_type_rar;
        if (ext.equals("7z")) return R.drawable.files_type_7z;
        if (ext.equals("tzst") || ext.equals("zst")) return R.drawable.files_type_tzst;
        if (ext.equals("tar") || ext.equals("gz") || ext.equals("tgz")
            || ext.equals("bz2") || ext.equals("tbz") || ext.equals("tbz2")
            || ext.equals("xz") || ext.equals("txz")) return R.drawable.files_type_tar;
        if (ext.equals("wcp")) return R.drawable.files_type_wcp;
        if (SevenZip.isArchive(new File(entry.name))) return R.drawable.files_type_archive;
        return R.drawable.container_file;
    }

    private static final Set<String> DISC_IMAGE_EXTENSIONS = new HashSet<>(Arrays.asList(
        "iso", "cue", "mdf", "mds", "nrg", "ccd", "img", "chd", "cdi", "b5t", "b6t", "isz", "pdi"));

    private String getTitle(Entry entry) {
        switch (entry.kind) {
            case STORAGE_ROOT: return getRootLabel(entry.file);
            case NETWORK: return getString(R.string.files_network);
            default: return entry.name;
        }
    }

    /** Left part of the second line: free space, host, item count or size. */
    private String getInfo(Entry entry) {
        switch (entry.kind) {
            case STORAGE_ROOT:
                if (containerRoots.containsKey(entry.file)) return getContainerDriveText(entry.file);
                return getString(R.string.files_free_of, StringUtils.formatBytes(entry.file.getFreeSpace()), StringUtils.formatBytes(entry.file.getTotalSpace()));
            case NETWORK:
                return getString(R.string.files_network_subtitle);
            case SERVER:
                return NetDrives.cleanHost(entry.server.host);
            default:
                break;
        }
        if (searchMode) {
            String parentPath = searchParentPath(entry);
            if (entry.dir) return parentPath;
            return parentPath.isEmpty() ? StringUtils.formatBytes(entry.size) : StringUtils.formatBytes(entry.size) + "\n" + parentPath;
        }
        if (entry.dir) return entry.childCount >= 0 ? getResources().getQuantityString(R.plurals.files_item_count, entry.childCount, entry.childCount) : "";
        return StringUtils.formatBytes(entry.size);
    }

    private String getDate(Entry entry) {
        if ((entry.kind != Entry.Kind.LOCAL && entry.kind != Entry.Kind.REMOTE) || entry.modified <= 0) return "";
        return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(entry.modified));
    }

    /** .exe files show their own icon and .ico files their image, loaded in the background. */
    private void bindFileIcon(ImageView imageView, Entry entry) {
        imageView.setTag(null);
        if (entry.kind != Entry.Kind.LOCAL || entry.dir) return;
        String ext = FileUtils.getExtension(entry.name).toLowerCase(Locale.ENGLISH);
        final boolean image = !ext.equals("ico") && ImageViewerActivity.isImage(entry.name);
        if (!ext.equals("exe") && !ext.equals("ico") && !ext.equals("apk") && !image) return;
        final String key = entry.file.getPath() + ":" + entry.modified;
        Bitmap cached = FILE_ICONS.get(key);
        if (cached != null) {
            imageView.setImageBitmap(cached);
            return;
        }
        if (FILES_WITHOUT_ICON.contains(key)) return;
        imageView.setTag(key);
        final File file = entry.file;
        final boolean ico = ext.equals("ico");
        final boolean apk = ext.equals("apk");
        final Context appContext = imageView.getContext().getApplicationContext();
        try {
            iconLoader.execute(() -> {
                if (!key.equals(imageView.getTag())) return;
                Bitmap icon = null;
                try {
                    if (image) icon = loadThumbnail(file, 128);
                    else if (apk) icon = loadApkIcon(appContext, file);
                    else icon = ico ? MSIcon.decodeFile(file) : PEParser.extractIcon(file);
                }
                catch (Throwable e) {
                    icon = null;
                }
                if (icon == null) {
                    FILES_WITHOUT_ICON.add(key);
                    return;
                }
                FILE_ICONS.put(key, icon);
                final Bitmap result = icon;
                imageView.post(() -> {
                    if (key.equals(imageView.getTag())) imageView.setImageBitmap(result);
                });
            });
        }
        catch (RejectedExecutionException e) {
            // the tab is closing
        }
    }

    private class FilesAdapter extends RecyclerView.Adapter<FilesAdapter.ViewHolder> {
        private final List<Entry> data;

        private class ViewHolder extends RecyclerView.ViewHolder {
            private final View item;
            private final ImageView imageView;
            private final TextView title;
            private final TextView subtitle;
            private final TextView date;
            private final ImageView check;

            private ViewHolder(View view) {
                super(view);
                item = view.findViewById(R.id.item_select);
                imageView = view.findViewById(R.id.ImageView);
                title = view.findViewById(R.id.TVTitle);
                subtitle = view.findViewById(R.id.TVSubtitle);
                date = view.findViewById(R.id.TVDate);
                check = view.findViewById(R.id.IVCheck);
                for (int id : new int[]{R.id.TVWineVersion, R.id.BTRun, R.id.BTMenu}) {
                    View unused = view.findViewById(id);
                    if (unused != null) unused.setVisibility(View.GONE);
                }
            }
        }

        FilesAdapter(List<Entry> data) {
            this.data = data;
        }

        @Override
        public int getItemViewType(int position) {
            return viewStyle.ordinal();
        }

        @NonNull
        @Override
        public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            int resource = viewType == ViewStyle.LIST.ordinal() ? R.layout.files_list_item : R.layout.file_grid_item;
            return new ViewHolder(LayoutInflater.from(parent.getContext()).inflate(resource, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position, @NonNull List<Object> payloads) {
            if (!payloads.isEmpty()) {
                boolean handled = false;
                if (payloads.contains(PAYLOAD_SELECTION)) {
                    bindSelection(holder, data.get(position));
                    handled = true;
                }
                if (payloads.contains(PAYLOAD_COUNT)) {
                    bindSubtitle(holder, data.get(position));
                    handled = true;
                }
                if (handled) return;
            }
            onBindViewHolder(holder, position);
        }

        private void bindSelection(ViewHolder holder, Entry entry) {
            boolean selected = selectedKeys.contains(entry.key());
            if (holder.item != null) holder.item.setSelected(selected);
            if (holder.check != null) holder.check.setVisibility(selected ? View.VISIBLE : View.GONE);
        }

        private void bindSubtitle(ViewHolder holder, Entry entry) {
            String info = getInfo(entry);
            holder.subtitle.setMaxLines(searchMode ? 2 : 1);
            holder.subtitle.setText(info);
            if (holder.date != null) {
                holder.date.setText(getDate(entry));
                holder.subtitle.setVisibility(View.VISIBLE);
            }
            else holder.subtitle.setVisibility(info.isEmpty() ? View.GONE : View.VISIBLE);
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            final Entry entry = data.get(position);
            holder.imageView.setImageResource(getIconFor(entry));
            bindFileIcon(holder.imageView, entry);
            String titleText = getTitle(entry);
            holder.title.setText(searchMode && !activeSearchQuery.isEmpty() ? highlightMatch(titleText, activeSearchQuery) : titleText);
            bindSubtitle(holder, entry);

            View.OnClickListener click = (v) -> {
                int pos = holder.getBindingAdapterPosition();
                if (pos == RecyclerView.NO_POSITION) return;
                Entry e = data.get(pos);
                if (!selectedKeys.isEmpty() && isSelectable(e)) toggleSelection(e);
                else open(e);
            };
            View.OnLongClickListener longClick = (v) -> {
                int pos = holder.getBindingAdapterPosition();
                if (pos == RecyclerView.NO_POSITION) return true;
                Entry e = data.get(pos);
                if (isSelectable(e)) toggleSelection(e);
                else showItemMenu(holder.title, e);
                return true;
            };
            View target = holder.item != null ? holder.item : holder.itemView;
            target.setOnClickListener(click);
            target.setOnLongClickListener(longClick);
            // Tapping the icon selects (and so starts selection mode) instead of opening.
            holder.imageView.setOnClickListener((v) -> {
                int pos = holder.getBindingAdapterPosition();
                if (pos == RecyclerView.NO_POSITION) return;
                Entry e = data.get(pos);
                if (isSelectable(e)) toggleSelection(e);
                else open(e);
            });
            holder.imageView.setOnLongClickListener(longClick);
            bindSelection(holder, entry);
        }

        @Override
        public int getItemCount() {
            return data.size();
        }
    }
}
