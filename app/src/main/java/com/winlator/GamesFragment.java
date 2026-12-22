package com.winlator;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.LruCache;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.drawable.DrawableCompat;
import androidx.fragment.app.FragmentActivity;
import androidx.recyclerview.widget.RecyclerView;

import com.winlator.container.Container;
import com.winlator.container.Drive;
import com.winlator.container.Shortcut;
import com.winlator.contentdialog.BulkImportDialog;
import com.winlator.contentdialog.ContentDialog;
import com.winlator.contentdialog.ShortcutSettingsDialog;
import com.winlator.core.AppUtils;
import com.winlator.core.ArrayUtils;
import com.winlator.core.EvbUnpacker;
import com.winlator.core.FileUtils;
import com.winlator.core.GameFolderScanner;
import com.winlator.core.NativeCoverArt;
import com.winlator.core.StringUtils;
import com.winlator.core.UnitUtils;
import com.winlator.core.WineShortcuts;
import com.winlator.core.WineUtils;
import com.winlator.html5.Html5Game;
import com.winlator.html5.Html5GameActivity;
import com.winlator.html5.Html5GameScanner;
import com.winlator.html5.Html5Protection;
import com.winlator.krkr2.KrkrGame;
import com.winlator.krkr2.KrkrGameActivity;
import com.winlator.krkr2.KrkrGameScanner;
import com.winlator.krkr2.KrkrPatchDialog;
import com.winlator.krkr2.KrkrProtection;
import com.winlator.mkxp.MkxpEngine;
import com.winlator.mkxp.MkxpGame;
import com.winlator.mkxp.MkxpGameActivity;
import com.winlator.mkxp.MkxpGameScanner;
import com.winlator.mkxp.MkxpRtpManager;
import com.winlator.runtime.ExternalEngineType;
import com.winlator.runtime.ExternalRuntimeGame;
import com.winlator.runtime.ExternalRuntimeLauncher;
import com.winlator.runtime.GodotGameScanner;
import com.winlator.runtime.RenPyGameScanner;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Games tab: Wine shortcuts (the .desktop files on each container's Desktop, with their folders)
 * mixed with the games that run natively without Wine (HTML5/NW.js/Electron/RPG Maker MV & MZ
 * in :html5, RPG Maker XP / VX / VX Ace via mkxp-z in :mkxp, KiriKiri and external runtimes).
 */
public class GamesFragment extends BaseFileManagerFragment<GamesFragment.NativeGameEntry> {
    private static final String PAYLOAD_SELECTION = "selection";
    private static final int REQUEST_MKXP_GAME = 201;
    /** Engine filter key and subtitle fallback of the Wine shortcuts. */
    static final String WINE_ENGINE = "Wine";
    /** Process-wide cover/icon cache (KB-sized) so scrolling and switching tabs never flash back to the default icon. */
    private static final int ICON_CACHE_MAX_KB = (int) Math.min(128 * 1024, Math.max(32 * 1024, Runtime.getRuntime().maxMemory() / 1024 / 6));
    private static final LruCache<String, NativeCoverArt.Result> ICON_CACHE = new LruCache<String, NativeCoverArt.Result>(ICON_CACHE_MAX_KB) {
        @Override
        protected int sizeOf(String key, NativeCoverArt.Result value) {
            if (value == null || value.bitmap == null) return 1;
            return Math.max(1, value.bitmap.getAllocationByteCount() / 1024);
        }
    };
    private static final HashSet<String> MISSING_ICONS = new HashSet<>();

    public static void clearIconCache() {
        ICON_CACHE.evictAll();
        synchronized (MISSING_ICONS) { MISSING_ICONS.clear(); }
    }

    private final ExecutorService iconLoader = Executors.newFixedThreadPool(4);
    /** ids of the selected games (prefixed by runtime so HTML5 and mkxp ids never collide) */
    private final HashSet<String> selectedIds = new HashSet<>();
    private List<NativeGameEntry> allGames = new ArrayList<>();
    private List<NativeGameEntry> games = new ArrayList<>();
    private View selectionOptions;
    private View llFilter;
    private EditText etFilter;
    private String filterText = "";
    private String selectedEngineFilter = "";
    private static final int MISSING_SHOW = 0;
    private static final int MISSING_HIDE = 1;
    private static final int MISSING_ONLY = 2;
    private int missingFilterMode = MISSING_SHOW;
    private boolean hideCovers = false;
    private static final String PREF_LAST_PLAYED_GAME = "games_last_played_key";
    private String lastPlayedKey = "";
    /** Bumped by every refreshContent() so a slower earlier load never overwrites a newer one. */
    private int loadGeneration = 0;

    public static class NativeGameEntry {
        final Html5Game html5Game;
        final MkxpGame mkxpGame;
        final KrkrGame krkrGame;
        final ExternalRuntimeGame externalGame;
        final Shortcut shortcut;
        final boolean folder;
        private volatile Boolean cachedExists;

        NativeGameEntry(Html5Game html5Game) {
            this.html5Game = html5Game;
            this.mkxpGame = null;
            this.krkrGame = null;
            this.externalGame = null;
            this.shortcut = null;
            this.folder = false;
        }

        NativeGameEntry(MkxpGame mkxpGame) {
            this.html5Game = null;
            this.mkxpGame = mkxpGame;
            this.krkrGame = null;
            this.externalGame = null;
            this.shortcut = null;
            this.folder = false;
        }

        NativeGameEntry(KrkrGame krkrGame) {
            this.html5Game = null;
            this.mkxpGame = null;
            this.krkrGame = krkrGame;
            this.externalGame = null;
            this.shortcut = null;
            this.folder = false;
        }

        NativeGameEntry(ExternalRuntimeGame externalGame) {
            this.html5Game = null;
            this.mkxpGame = null;
            this.krkrGame = null;
            this.externalGame = externalGame;
            this.shortcut = null;
            this.folder = false;
        }

        NativeGameEntry(Shortcut shortcut) {
            this.html5Game = null;
            this.mkxpGame = null;
            this.krkrGame = null;
            this.externalGame = null;
            this.shortcut = shortcut;
            this.folder = shortcut != null && shortcut.file.isDirectory();
        }

        boolean isWine() {
            return shortcut != null;
        }

        /** A folder of Wine shortcuts (opened in place, never launched). */
        boolean isFolder() {
            return folder;
        }

        String getContainerName() {
            return shortcut != null && shortcut.container != null && shortcut.container.getName() != null
                ? shortcut.container.getName() : "";
        }

        String getWineVersion() {
            return shortcut != null && shortcut.container != null && shortcut.container.getWineVersion() != null
                ? shortcut.container.getWineVersion() : "";
        }

        boolean isMkxp() {
            return mkxpGame != null;
        }

        boolean isKrkr() {
            return krkrGame != null;
        }

        boolean isExternal() {
            return externalGame != null;
        }

        String getSelectionKey() {
            if (isWine()) return "wine:" + shortcut.file.getAbsolutePath();
            if (isMkxp()) return "mkxp:" + mkxpGame.id;
            if (isKrkr()) return "krkr2:" + krkrGame.id;
            if (isExternal()) return "ext:" + externalGame.id;
            return "html5:" + html5Game.id;
        }

        String getName() {
            if (isWine()) return shortcut.name;
            if (isMkxp()) return mkxpGame.name;
            if (isKrkr()) return krkrGame.name;
            if (isExternal()) return externalGame.name;
            return html5Game.name;
        }

        String getEngineTitle() {
            if (isWine()) return WINE_ENGINE;
            if (isMkxp()) return mkxpGame.engine.title;
            if (isKrkr()) return KrkrGame.ENGINE_TITLE;
            if (isExternal()) return externalGame.getDisplayEngineTitle();
            return html5Game.engine.title;
        }

        String getEngineFilterKey() {
            if (isWine()) return WINE_ENGINE;
            if (isMkxp()) return mkxpGame.engine.title;
            if (isKrkr()) return KrkrGame.ENGINE_TITLE;
            if (isExternal()) return externalGame.getEffectiveEngine().title;
            return html5Game.engine.title;
        }

        String getOrientation() {
            if (isMkxp()) return mkxpGame.orientation;
            if (isKrkr()) return krkrGame.orientation;
            if (isExternal()) return externalGame.orientation;
            return html5Game.orientation;
        }

        void setOrientation(Context context, String orientation) {
            if (isMkxp()) {
                mkxpGame.orientation = orientation;
                mkxpGame.save(context);
            }
            else if (isKrkr()) {
                krkrGame.orientation = orientation;
                krkrGame.save(context);
            }
            else if (isExternal()) {
                externalGame.orientation = orientation;
                externalGame.save(context);
            }
            else {
                html5Game.orientation = orientation;
                html5Game.save(context);
            }
        }

        boolean exists() {
            Boolean cached = cachedExists;
            return cached != null ? cached : existsFresh();
        }

        boolean existsFresh() {
            boolean result = computeExists();
            cachedExists = result;
            return result;
        }

        void preloadExists() {
            cachedExists = computeExists();
        }

        private boolean computeExists() {
            if (isWine()) return true;
            if (isMkxp()) return mkxpGame.exists();
            if (isKrkr()) return krkrGame.exists();
            if (isExternal()) return externalGame.exists();
            return html5Game.exists();
        }

        /** Id of the custom cover inside {@link #getCoverDir}. */
        String getCoverId() {
            if (isWine()) return NativeCoverArt.getShortcutCoverId(shortcut);
            if (isMkxp()) return mkxpGame.id;
            if (isKrkr()) return krkrGame.id;
            if (isExternal()) return externalGame.id;
            return html5Game.id;
        }

        File getCoverDir(Context context) {
            if (isWine()) return NativeCoverArt.getShortcutCoversDir(context);
            if (isMkxp()) return MkxpGame.getGamesDir(context);
            if (isKrkr()) return KrkrGame.getGamesDir(context);
            if (isExternal()) return ExternalRuntimeGame.getGamesDir(context);
            return Html5Game.getGamesDir(context);
        }

        boolean hasCustomCover(Context context) {
            return NativeCoverArt.hasCustomCover(getCoverDir(context), getCoverId());
        }

        NativeCoverArt.Result getCoverArt(Context context) {
            if (isWine()) return NativeCoverArt.loadForShortcut(context, shortcut);
            if (isMkxp()) return NativeCoverArt.loadForMkxp(context, mkxpGame);
            if (isKrkr()) return NativeCoverArt.loadForKrkr(context, krkrGame);
            if (isExternal()) return NativeCoverArt.loadForExternal(context, externalGame);
            return NativeCoverArt.loadForHtml5(context, html5Game);
        }

        NativeCoverArt.ScrapeStatus syncCoverArt(Context context) {
            if (isFolder()) return NativeCoverArt.ScrapeStatus.SKIPPED;
            if (isWine()) return NativeCoverArt.scrapeForShortcut(context, shortcut);
            if (isMkxp()) return NativeCoverArt.scrapeForMkxp(context, mkxpGame);
            if (isKrkr()) return NativeCoverArt.scrapeForKrkr(context, krkrGame);
            if (isExternal()) return NativeCoverArt.scrapeForExternal(context, externalGame);
            return NativeCoverArt.scrapeForHtml5(context, html5Game);
        }

        void remove(Context context) {
            String key = getSelectionKey();
            ICON_CACHE.remove(key);
            synchronized (MISSING_ICONS) { MISSING_ICONS.remove(key); }
            if (isWine()) {
                if (!isFolder()) NativeCoverArt.deleteCovers(getCoverDir(context), getCoverId());
                shortcut.remove();
            }
            else if (isMkxp()) mkxpGame.remove(context);
            else if (isKrkr()) krkrGame.remove(context);
            else if (isExternal()) externalGame.remove(context);
            else html5Game.remove(context);
        }
    }

    private static class ScanCandidate {
        final Html5GameScanner.Candidate html5;
        final MkxpGameScanner.Candidate mkxp;
        final KrkrGameScanner.Candidate krkr;
        final RenPyGameScanner.Candidate renpy;
        final GodotGameScanner.Candidate godot;
        final EvbUnpacker.Candidate evb;
        /** Only the game's own exe can read its files, so it needs Wine. */
        boolean needsWine;
        Html5Protection.Reason html5Reason;

        int wineMessage() {
            if (html5 == null) return R.string.krkr_protected_message;
            return html5WineMessage(html5Reason);
        }

        int wineLabel() {
            if (html5 == null) return R.string.krkr_protected_label;
            if (html5Reason == Html5Protection.Reason.HIDDEN_ENGINE) return R.string.html5_hidden_engine_label;
            if (html5Reason == Html5Protection.Reason.NATIVE_ADDON) return R.string.html5_native_addon_label;
            return R.string.html5_compiled_label;
        }

        static int html5WineMessage(Html5Protection.Reason reason) {
            if (reason == Html5Protection.Reason.HIDDEN_ENGINE) return R.string.html5_hidden_engine_message;
            if (reason == Html5Protection.Reason.NATIVE_ADDON) return R.string.html5_native_addon_message;
            return R.string.html5_compiled_message;
        }

        ScanCandidate(Html5GameScanner.Candidate html5) {
            this.html5 = html5;
            this.mkxp = null;
            this.krkr = null;
            this.renpy = null;
            this.godot = null;
            this.evb = null;
        }

        ScanCandidate(MkxpGameScanner.Candidate mkxp) {
            this.html5 = null;
            this.mkxp = mkxp;
            this.krkr = null;
            this.renpy = null;
            this.godot = null;
            this.evb = null;
        }

        ScanCandidate(KrkrGameScanner.Candidate krkr) {
            this.html5 = null;
            this.mkxp = null;
            this.krkr = krkr;
            this.renpy = null;
            this.godot = null;
            this.evb = null;
        }

        ScanCandidate(RenPyGameScanner.Candidate renpy) {
            this.html5 = null;
            this.mkxp = null;
            this.krkr = null;
            this.renpy = renpy;
            this.godot = null;
            this.evb = null;
        }

        ScanCandidate(GodotGameScanner.Candidate godot) {
            this.html5 = null;
            this.mkxp = null;
            this.krkr = null;
            this.renpy = null;
            this.godot = godot;
            this.evb = null;
        }

        ScanCandidate(EvbUnpacker.Candidate evb) {
            this.html5 = null;
            this.mkxp = null;
            this.krkr = null;
            this.renpy = null;
            this.godot = null;
            this.evb = evb;
        }

        String getName() {
            if (evb != null) return evb.name;
            if (krkr != null) return krkr.name;
            if (renpy != null) return renpy.name;
            if (godot != null) return godot.name;
            return mkxp != null ? mkxp.name : html5.name;
        }

        String getEngineTitle() {
            if (evb != null) return evb.engineLabel;
            if (krkr != null) return KrkrGame.ENGINE_TITLE;
            if (renpy != null) {
                return renpy.detectedVersion != null && !renpy.detectedVersion.isEmpty()
                    ? (renpy.engineType.title + " " + renpy.detectedVersion)
                    : renpy.engineType.title;
            }
            if (godot != null) {
                return godot.detectedVersion != null && !godot.detectedVersion.isEmpty()
                    ? (godot.engineType.title + " " + godot.detectedVersion)
                    : godot.engineType.title;
            }
            return mkxp != null ? mkxp.engine.title : html5.engine.title;
        }

        boolean isAlreadyAdded() {
            if (evb != null) return false;
            if (krkr != null) return krkr.alreadyAdded;
            if (renpy != null) return renpy.alreadyAdded;
            if (godot != null) return godot.alreadyAdded;
            return mkxp != null ? mkxp.alreadyAdded : html5.alreadyAdded;
        }

        boolean isEvb() {
            return evb != null;
        }

        boolean isEvbOverLooseGame() {
            return evb != null && evb.overLooseGame;
        }

        File getGameDir() {
            if (evb != null) return evb.gameDir;
            if (krkr != null) return krkr.gameDir;
            if (renpy != null) return renpy.gameDir;
            if (godot != null) return godot.gameDir;
            return mkxp != null ? mkxp.gameDir : html5.gameDir;
        }

        void save(Context context) {
            if (mkxp != null) MkxpGame.create(mkxp).save(context);
            else if (krkr != null) KrkrGame.create(krkr).save(context);
            else if (renpy != null) ExternalRuntimeGame.create(renpy.gameDir, "", renpy.engineType, renpy.name, renpy.detectedVersion).save(context);
            else if (godot != null) ExternalRuntimeGame.create(godot.gameDir, godot.entry, godot.engineType, godot.name, godot.detectedVersion).save(context);
            else if (html5 != null) Html5Game.create(html5).save(context);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (recyclerView != null && !games.isEmpty() && !recyclerView.isInTouchMode()) {
            recyclerView.post(this::focusPreferredItem);
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        iconLoader.shutdownNow();
    }

    private static final String ARG_SCAN_PATH = "scan_path";
    private static final String ARG_SCAN_CONTAINER = "scan_container_id";
    private String pendingScanPath;
    private int pendingScanContainerId;

    /** Opens the tab and scans path: for Wine games into the container, or for native games (containerId 0). */
    public static GamesFragment newScan(String path, int containerId) {
        GamesFragment fragment = new GamesFragment();
        Bundle args = new Bundle();
        args.putString(ARG_SCAN_PATH, path);
        args.putInt(ARG_SCAN_CONTAINER, containerId);
        fragment.setArguments(args);
        return fragment;
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Bundle args = getArguments();
        if (args != null && savedInstanceState == null) {
            pendingScanPath = args.getString(ARG_SCAN_PATH);
            pendingScanContainerId = args.getInt(ARG_SCAN_CONTAINER, 0);
        }
        viewStyle = ViewStyle.valueOf(preferences.getString("html5_games_view_style", "GRID"));
        hideCovers = preferences.getBoolean("games_hide_covers", false);
        lastPlayedKey = preferences.getString(PREF_LAST_PLAYED_GAME, "");
        selectedEngineFilter = preferences.getString("html5_games_engine_filter", "");
        if (preferences.contains("html5_games_missing_mode")) {
            missingFilterMode = preferences.getInt("html5_games_missing_mode", MISSING_SHOW);
        }
        else {
            missingFilterMode = preferences.getBoolean("html5_games_show_missing", true) ? MISSING_SHOW : MISSING_HIDE;
        }
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        if (pendingScanPath != null) {
            final String scanPath = pendingScanPath;
            final int containerId = pendingScanContainerId;
            pendingScanPath = null;
            view.post(() -> {
                if (!isAdded()) return;
                if (containerId > 0) {
                    Container container = manager.getContainerById(containerId);
                    if (container != null) scanFolderForWineGames(container, scanPath);
                }
                else scanFolderPath(scanPath);
            });
        }
        selectionOptions = view.findViewById(R.id.LLSelectionOptions);
        llFilter = view.findViewById(R.id.LLFilter);
        etFilter = view.findViewById(R.id.ETFilter);
        final View btClearFilter = view.findViewById(R.id.remove_button);
        if (llFilter != null) {
            llFilter.setVisibility(View.GONE);
        }
        if (etFilter != null) {
            Context context = getContext();
            if (context != null) {
                etFilter.setTextColor(AppUtils.getThemeColor(context, R.attr.colorPrimaryText));
                etFilter.setHintTextColor(AppUtils.getThemeColor(context, R.attr.colorSecondaryText));
            }
            etFilter.setHint(R.string.native_games_filter_hint);
            etFilter.setSingleLine(true);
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
                    if (btClearFilter != null) {
                        btClearFilter.setVisibility(s != null && s.length() > 0 ? View.VISIBLE : View.GONE);
                    }
                    applyFilter();
                }

                @Override
                public void afterTextChanged(Editable s) {}
            });
        }
        view.findViewById(R.id.BTCancelSelection).setOnClickListener((v) -> {
            selectedIds.clear();
            updateSelection();
        });

        view.findViewById(R.id.BTSelectAll).setOnClickListener((v) -> {
            boolean allSelected = !games.isEmpty();
            for (NativeGameEntry game : games) {
                if (!selectedIds.contains(game.getSelectionKey())) allSelected = false;
            }
            if (allSelected) {
                for (NativeGameEntry game : games) selectedIds.remove(game.getSelectionKey());
            }
            else {
                for (NativeGameEntry game : games) selectedIds.add(game.getSelectionKey());
            }
            updateSelection();
        });

        view.findViewById(R.id.BTRemoveSelected).setOnClickListener((v) -> {
            if (selectedIds.isEmpty()) return;
            final Context context = getContext();
            ContentDialog.confirm(context, R.string.html5_remove_selected_games, () -> {
                for (NativeGameEntry game : allGames) {
                    if (selectedIds.contains(game.getSelectionKey())) game.remove(context);
                }
                selectedIds.clear();
                refreshContent();
            });
        });
        updateSelectionBar();
    }

    private void applyViewStyleLayout() {
        super.refreshContent();
        if (recyclerView == null) return;
        int pad = viewStyle == ViewStyle.GRID ? (int) UnitUtils.dpToPx(8) : 0;
        int bottomPad = (int) UnitUtils.dpToPx(100);
        recyclerView.setPadding(pad, pad, pad, bottomPad);
        recyclerView.setClipToPadding(false);
    }

    @Override
    public void setViewStyle(ViewStyle viewStyle) {
        this.viewStyle = viewStyle;
        viewStyleNeedsUpdate = true;
        if (recyclerView != null) recyclerView.getRecycledViewPool().clear();
        applyViewStyleLayout();
        if (recyclerView != null) recyclerView.setAdapter(new GamesAdapter(games));
    }

    @Override
    public void onOrientationChanged() {
        viewStyleNeedsUpdate = true;
        applyViewStyleLayout();
        if (recyclerView != null) recyclerView.setAdapter(new GamesAdapter(games));
    }

    @Override
    public void refreshContent() {
        applyViewStyleLayout();
        final FragmentActivity activity = getActivity();
        if (activity == null) return;
        final Context context = activity.getApplicationContext();
        final NativeGameEntry folder = !folderStack.isEmpty() ? folderStack.peek() : null;
        final int generation = ++loadGeneration;

        if (allGames.isEmpty()) preloaderDialog.show(R.string.loading);
        Executors.newSingleThreadExecutor().execute(() -> {
            ArrayList<NativeGameEntry> merged = new ArrayList<>();
            try {
                for (Shortcut shortcut : manager.loadShortcuts(folder != null ? folder.shortcut : null)) {
                    merged.add(new NativeGameEntry(shortcut));
                }
                // Native games live at the top level only; Wine folders hold shortcuts.
                if (folder == null) {
                    for (Html5Game game : Html5Game.loadAll(context)) merged.add(new NativeGameEntry(game));
                    for (MkxpGame game : MkxpGame.loadAll(context)) merged.add(new NativeGameEntry(game));
                    for (KrkrGame game : KrkrGame.loadAll(context)) merged.add(new NativeGameEntry(game));
                    for (ExternalRuntimeGame game : ExternalRuntimeGame.loadAll(context)) merged.add(new NativeGameEntry(game));
                }
                merged.sort((a, b) -> {
                    int value = Boolean.compare(b.isFolder(), a.isFolder());
                    return value != 0 ? value : a.getName().compareToIgnoreCase(b.getName());
                });
                for (NativeGameEntry entry : merged) {
                    entry.preloadExists();
                }
            }
            catch (Throwable ignored) {}

            activity.runOnUiThread(() -> {
                if (!isAdded()) {
                    if (preloaderDialog != null) preloaderDialog.close();
                    return;
                }
                if (generation != loadGeneration) return;
                allGames = merged;
                HashSet<String> keys = new HashSet<>();
                for (NativeGameEntry game : allGames) keys.add(game.getSelectionKey());
                selectedIds.retainAll(keys);
                applyFilter();
                if (preloaderDialog.isShowing()) preloaderDialog.close();
            });
        });
    }

    private boolean matchesMissingFilter(NativeGameEntry game) {
        if (missingFilterMode == MISSING_HIDE) return game.exists();
        if (missingFilterMode == MISSING_ONLY) return !game.exists();
        return true;
    }

    private void applyFilter() {
        if (filterText.isEmpty() && selectedEngineFilter.isEmpty() && missingFilterMode == MISSING_SHOW) {
            games = new ArrayList<>(allGames);
        }
        else {
            ArrayList<NativeGameEntry> filtered = new ArrayList<>();
            for (NativeGameEntry game : allGames) {
                if (!matchesMissingFilter(game)) continue;
                if (!selectedEngineFilter.isEmpty() && !selectedEngineFilter.equals(game.getEngineFilterKey())) continue;
                if (filterText.isEmpty()) {
                    filtered.add(game);
                    continue;
                }
                String name = game.getName() != null ? game.getName().toLowerCase(Locale.ENGLISH) : "";
                String engine = game.getEngineTitle() != null ? game.getEngineTitle().toLowerCase(Locale.ENGLISH) : "";
                String containerName = game.getContainerName().toLowerCase(Locale.ENGLISH);
                if (name.contains(filterText) || engine.contains(filterText) || containerName.contains(filterText)) {
                    filtered.add(game);
                }
            }
            games = filtered;
        }

        if (recyclerView != null) {
            recyclerView.setAdapter(new GamesAdapter(games));
            if (!games.isEmpty()) {
                final int lastPos = findLastPlayedPosition();
                if (lastPos > 0) {
                    recyclerView.scrollToPosition(lastPos);
                }
                recyclerView.post(() -> {
                    FragmentActivity act = getActivity();
                    if (!isAdded() || act == null || recyclerView == null || recyclerView.getChildCount() == 0) return;
                    if (recyclerView.isInTouchMode()) return;
                    View cur = act.getCurrentFocus();
                    if (cur instanceof EditText) return;
                    if (cur == null || !cur.isShown() || cur == recyclerView || recyclerView.findContainingViewHolder(cur) == null) {
                        focusPreferredItem();
                    }
                });
            }
        }
        updateSelectionBar();
        if (emptyTextView != null) {
            emptyTextView.setText(allGames.isEmpty() && folderStack.isEmpty() ? R.string.html5_no_games : R.string.no_items_to_display);
            emptyTextView.setVisibility(games.isEmpty() ? View.VISIBLE : View.GONE);
        }
        setTitleWithBadge(!folderStack.isEmpty() ? folderStack.peek().getName() : getHomeTitle(), games.size());
    }

    @Override
    public boolean onBackPressed() {
        if (!selectedIds.isEmpty()) {
            selectedIds.clear();
            updateSelection();
            return true;
        }
        if (llFilter != null && llFilter.getVisibility() == View.VISIBLE) {
            toggleFilter();
            return true;
        }
        return super.onBackPressed();
    }

    @Override
    public boolean onOptionsMenuClicked() {
        if (!folderStack.isEmpty() && !selectedIds.isEmpty()) {
            selectedIds.clear();
            updateSelectionBar();
        }
        return super.onOptionsMenuClicked();
    }

    @Override
    protected String getHomeTitle() {
        return getString(R.string.games);
    }

    @Override
    public void onCreateOptionsMenu(@NonNull Menu menu, @NonNull MenuInflater menuInflater) {
        menuInflater.inflate(R.menu.games_menu, menu);
        MenuItem filterItem = menu.findItem(R.id.menu_item_filter);
        if (filterItem != null && filterItem.getIcon() != null) {
            Drawable icon = DrawableCompat.wrap(filterItem.getIcon().mutate());
            DrawableCompat.setTint(icon, Color.WHITE);
            filterItem.setIcon(icon);
        }
        updateHideCoversMenuItem(menu.findItem(R.id.menu_item_hide_covers));
        updateViewStyleMenuTitle(menu.findItem(R.id.menu_item_view_style));
        updateEngineFilterMenuTitle(menu.findItem(R.id.menu_item_filter_engine));
        updateShowMissingMenuTitle(menu.findItem(R.id.menu_item_show_missing));
    }

    private void updateHideCoversMenuItem(MenuItem menuItem) {
        if (menuItem == null) return;
        menuItem.setIcon(hideCovers ? R.drawable.icon_covers_hidden : R.drawable.icon_covers_visible);
        menuItem.setTitle(hideCovers ? R.string.games_show_covers : R.string.games_hide_covers);
    }

    private void updateViewStyleMenuTitle(MenuItem menuItem) {
        if (menuItem == null) return;
        refreshViewStyleMenuItem(menuItem);
        menuItem.setTitle(viewStyle == ViewStyle.GRID ? R.string.native_games_view_list : R.string.native_games_view_grid);
    }

    private void updateEngineFilterMenuTitle(MenuItem menuItem) {
        if (menuItem == null) return;
        if (selectedEngineFilter.isEmpty()) {
            menuItem.setTitle(R.string.native_games_filter_engine);
        }
        else {
            menuItem.setTitle(getString(R.string.native_games_filter_engine_active, selectedEngineFilter));
        }
    }

    private void updateShowMissingMenuTitle(MenuItem menuItem) {
        if (menuItem == null) return;
        if (missingFilterMode == MISSING_HIDE) {
            menuItem.setTitle(getString(R.string.native_games_missing_filter_active, getString(R.string.native_games_hide_missing)));
        }
        else if (missingFilterMode == MISSING_ONLY) {
            menuItem.setTitle(getString(R.string.native_games_missing_filter_active, getString(R.string.native_games_missing_only)));
        }
        else {
            menuItem.setTitle(R.string.native_games_missing_filter);
        }
    }

    private void showMissingFilterDialog(final MenuItem menuItem) {
        final Context context = getContext();
        if (context == null) return;

        int totalCount = 0, existingCount = 0, missingCount = 0;
        for (NativeGameEntry game : allGames) {
            if (!selectedEngineFilter.isEmpty() && !selectedEngineFilter.equals(game.getEngineFilterKey())) continue;
            totalCount++;
            if (game.exists()) existingCount++;
            else missingCount++;
        }

        final String[] labels = new String[]{
            getString(R.string.native_games_show_missing) + " (" + totalCount + ")",
            getString(R.string.native_games_hide_missing) + " (" + existingCount + ")",
            getString(R.string.native_games_missing_only) + " (" + missingCount + ")"
        };

        ContentDialog dialog = new ContentDialog(context);
        dialog.setTitle(R.string.native_games_missing_filter);
        final ListView listView = dialog.findViewById(R.id.ListView);
        listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(context);
        listView.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        listView.setAdapter(new ArrayAdapter<>(context, R.layout.simple_list_item_single_choice, labels));
        listView.setItemChecked(Math.max(0, Math.min(2, missingFilterMode)), true);
        listView.setVisibility(View.VISIBLE);
        dialog.findViewById(R.id.LLBottomBar).setVisibility(View.GONE);
        listView.setOnItemClickListener((parent, itemView, pos, id) -> {
            if (pos >= MISSING_SHOW && pos <= MISSING_ONLY) {
                missingFilterMode = pos;
                preferences.edit().putInt("html5_games_missing_mode", missingFilterMode).apply();
                updateShowMissingMenuTitle(menuItem);
                applyFilter();
            }
            dialog.dismiss();
        });
        dialog.show();
    }

    private void showEngineFilterDialog(final MenuItem menuItem) {
        final Context context = getContext();
        if (context == null) return;

        TreeMap<String, Integer> counts = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (NativeGameEntry game : allGames) {
            if (!matchesMissingFilter(game)) continue;
            String key = game.getEngineFilterKey();
            if (key == null || key.isEmpty()) continue;
            Integer cur = counts.get(key);
            counts.put(key, cur != null ? cur + 1 : 1);
        }

        final ArrayList<String> keys = new ArrayList<>();
        final ArrayList<String> labels = new ArrayList<>();
        int totalVisible = 0;
        for (Integer c : counts.values()) totalVisible += c;
        keys.add("");
        labels.add(getString(R.string.native_games_all_engines) + " (" + totalVisible + ")");

        int selectedIndex = 0;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            keys.add(entry.getKey());
            labels.add(entry.getKey() + " (" + entry.getValue() + ")");
            if (entry.getKey().equals(selectedEngineFilter)) {
                selectedIndex = keys.size() - 1;
            }
        }

        ContentDialog dialog = new ContentDialog(context);
        dialog.setTitle(R.string.native_games_filter_engine);
        final ListView listView = dialog.findViewById(R.id.ListView);
        listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(context);
        listView.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        listView.setAdapter(new ArrayAdapter<>(context, R.layout.simple_list_item_single_choice, labels));
        listView.setItemChecked(selectedIndex, true);
        listView.setVisibility(View.VISIBLE);
        // A tap applies the engine and closes; Back or tapping outside keeps the current filter.
        dialog.findViewById(R.id.LLBottomBar).setVisibility(View.GONE);
        listView.setOnItemClickListener((parent, itemView, pos, id) -> {
            if (pos >= 0 && pos < keys.size()) {
                selectedEngineFilter = keys.get(pos);
                preferences.edit().putString("html5_games_engine_filter", selectedEngineFilter).apply();
                updateEngineFilterMenuTitle(menuItem);
                applyFilter();
            }
            dialog.dismiss();
        });
        dialog.show();
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem menuItem) {
        int itemId = menuItem.getItemId();
        if (itemId == R.id.menu_item_filter) {
            toggleFilter();
            return true;
        }
        else if (itemId == R.id.menu_item_hide_covers) {
            hideCovers = !hideCovers;
            preferences.edit().putBoolean("games_hide_covers", hideCovers).apply();
            updateHideCoversMenuItem(menuItem);
            if (recyclerView != null && recyclerView.getAdapter() != null) {
                recyclerView.getAdapter().notifyDataSetChanged();
            }
            return true;
        }
        else if (itemId == R.id.menu_item_view_style) {
            setViewStyle(viewStyle == ViewStyle.GRID ? ViewStyle.LIST : ViewStyle.GRID);
            preferences.edit().putString("html5_games_view_style", viewStyle.name()).apply();
            updateViewStyleMenuTitle(menuItem);
            return true;
        }
        else if (itemId == R.id.menu_item_filter_engine) {
            showEngineFilterDialog(menuItem);
            return true;
        }
        else if (itemId == R.id.menu_item_show_missing) {
            showMissingFilterDialog(menuItem);
            return true;
        }
        else if (itemId == R.id.menu_item_add_html5_games) {
            pickFolderToScan();
            return true;
        }
        else if (itemId == R.id.menu_item_create_shortcut) {
            scanWineGames();
            return true;
        }
        else if (itemId == R.id.menu_item_sync_covers) {
            syncCovers();
            return true;
        }
        else if (itemId == R.id.menu_item_mkxp_rtp) {
            showRtpFoldersDialog();
            return true;
        }
        else if (itemId == R.id.menu_item_external_runtimes) {
            showExternalRuntimesDialog();
            return true;
        }
        return super.onOptionsItemSelected(menuItem);
    }

    private void syncCovers() {
        final MainActivity activity = (MainActivity) getActivity();
        if (activity == null) return;
        String baseUrl = NativeCoverArt.getConfiguredScraperUrl(activity);
        if (baseUrl.isEmpty()) {
            AppUtils.showToast(activity, R.string.games_sync_covers_no_url);
            return;
        }
        if (NativeCoverArt.hasConfiguredScraperApiKey(activity)
                && !baseUrl.toLowerCase(Locale.ENGLISH).startsWith("https://")) {
            AppUtils.showToast(activity, R.string.games_sync_covers_https_required);
            return;
        }

        final ArrayList<NativeGameEntry> targets = new ArrayList<>();
        for (NativeGameEntry entry : allGames) {
            if (!entry.isFolder()) targets.add(entry);
        }
        if (targets.isEmpty()) {
            AppUtils.showToast(activity, getString(R.string.games_sync_covers_done, 0, 0, 0));
            return;
        }

        activity.preloaderDialog.show(R.string.games_syncing_covers);
        Executors.newSingleThreadExecutor().execute(() -> {
            int downloaded = 0;
            int skipped = 0;
            int notFound = 0;
            final int total = targets.size();
            for (int i = 0; i < total; i++) {
                final int idx = i + 1;
                activity.runOnUiThread(() -> {
                    if (isAdded()) {
                        activity.preloaderDialog.setMessage(getString(R.string.games_syncing_covers) + " (" + idx + "/" + total + ")");
                    }
                });
                NativeCoverArt.ScrapeStatus status = targets.get(i).syncCoverArt(activity);
                if (status == NativeCoverArt.ScrapeStatus.DOWNLOADED) downloaded++;
                else if (status == NativeCoverArt.ScrapeStatus.NOT_FOUND) notFound++;
                else skipped++;
            }
            final int d = downloaded, s = skipped, nf = notFound;
            activity.runOnUiThread(() -> {
                activity.preloaderDialog.close();
                if (!isAdded()) return;
                clearIconCache();
                if (recyclerView != null && recyclerView.getAdapter() != null) {
                    recyclerView.getAdapter().notifyDataSetChanged();
                }
                AppUtils.showToast(activity, getString(R.string.games_sync_covers_done, d, s, nf));
            });
        });
    }

    private void toggleFilter() {
        if (llFilter == null || etFilter == null) return;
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
            applyFilter();
        }
        else {
            llFilter.setVisibility(View.VISIBLE);
            etFilter.requestFocus();
            FragmentActivity activity = getActivity();
            if (activity instanceof AppCompatActivity) {
                AppUtils.showKeyboard((AppCompatActivity) activity);
            }
        }
    }

    private void toggleSelection(int position, NativeGameEntry game) {
        markLastPlayedGame(game);
        String key = game.getSelectionKey();
        boolean wasSelecting = !selectedIds.isEmpty();
        if (!selectedIds.remove(key)) selectedIds.add(key);
        boolean nowSelecting = !selectedIds.isEmpty();
        RecyclerView.Adapter<?> adapter = recyclerView.getAdapter();
        if (adapter != null) {
            if (wasSelecting != nowSelecting || position < 0) {
                adapter.notifyItemRangeChanged(0, games.size(), PAYLOAD_SELECTION);
            }
            else {
                adapter.notifyItemChanged(position, PAYLOAD_SELECTION);
            }
        }
        updateSelectionBar();
    }

    private void updateSelection() {
        RecyclerView.Adapter<?> adapter = recyclerView.getAdapter();
        if (adapter != null) adapter.notifyItemRangeChanged(0, games.size(), PAYLOAD_SELECTION);
        updateSelectionBar();
    }

    private void updateSelectionBar() {
        if (selectionOptions != null) selectionOptions.setVisibility(selectedIds.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void pickFolderToScan() {
        MainActivity activity = (MainActivity) getActivity();
        if (activity == null) return;
        activity.setOpenFileCallback((uri) -> {
            if (uri != null) scanFolder(uri);
        });
        activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), MainActivity.OPEN_FILE_REQUEST_CODE);
    }

    private static String canonicalPath(File file) {
        if (file == null) return "";
        try {
            String path = file.getCanonicalPath();
            while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
            return path;
        }
        catch (Exception e) {
            String path = file.getAbsolutePath();
            while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
            return path;
        }
    }

    /** dir itself or a folder directly in it (an MV game's www). */
    private static boolean isDirOrChild(String path, String dir) {
        if (path.equals(dir)) return true;
        int slash = path.lastIndexOf('/');
        return slash > 0 && path.substring(0, slash).equals(dir);
    }

    /** Removes the scan candidates for dir or a folder directly in it; true if there were any. */
    private static boolean removeCandidatesInDir(List<ScanCandidate> candidates, String dir) {
        if (dir.isEmpty()) return false;
        boolean removed = false;
        for (int i = candidates.size() - 1; i >= 0; i--) {
            String candidateDir = canonicalPath(candidates.get(i).getGameDir());
            if (isDirOrChild(candidateDir, dir)) {
                candidates.remove(i);
                removed = true;
            }
        }
        return removed;
    }

    /** An added game lives in dir or a folder directly in it. */
    private static boolean isGameInDir(String dir, HashSet<String> existingDirs) {
        if (dir.isEmpty()) return false;
        for (String existing : existingDirs) {
            if (isDirOrChild(existing, dir)) return true;
        }
        return false;
    }

    private static boolean isGameDirAlreadyAdded(File dir, HashSet<String> existingDirs) {
        String canon = canonicalPath(dir);
        if (canon.isEmpty()) return false;
        if (existingDirs.contains(canon)) return true;
        // Also catch scanning a subfolder inside an already-added game (e.g. Game/data or Game/www).
        for (String existing : existingDirs) {
            if (canon.startsWith(existing + "/") || existing.startsWith(canon + "/")) {
                return true;
            }
        }
        return false;
    }

    private void scanFolder(Uri uri) {
        scanFolderPath(FileUtils.getFilePathFromUri(uri));
    }

    private void scanFolderPath(String path) {
        if (path == null || path.isEmpty()) {
            AppUtils.showToast(getContext(), R.string.html5_folder_not_readable);
            return;
        }

        final File root = new File(path);
        final FragmentActivity activity = getActivity();
        if (activity == null) return;

        final HashSet<String> existingHtml5 = new HashSet<>();
        final HashSet<String> existingMkxp = new HashSet<>();
        final HashSet<String> existingKrkr = new HashSet<>();
        final HashSet<String> existingExternal = new HashSet<>();
        final HashSet<String> existingDirs = new HashSet<>();
        for (Html5Game game : Html5Game.loadAll(activity)) {
            existingHtml5.add(game.getKey());
            existingDirs.add(canonicalPath(game.gameDir));
        }
        for (MkxpGame game : MkxpGame.loadAll(activity)) {
            existingMkxp.add(game.getKey());
            existingDirs.add(canonicalPath(game.gameDir));
        }
        for (KrkrGame game : KrkrGame.loadAll(activity)) {
            existingKrkr.add(game.getKey());
            existingDirs.add(canonicalPath(game.gameDir));
        }
        for (ExternalRuntimeGame game : ExternalRuntimeGame.loadAll(activity)) {
            existingExternal.add(game.getKey());
            existingDirs.add(canonicalPath(game.gameDir));
        }

        preloaderDialog.show(R.string.html5_scanning);
        Executors.newSingleThreadExecutor().execute(() -> {
            List<ScanCandidate> candidates = new ArrayList<>();
            HashSet<String> detectedDirs = new HashSet<>();
            for (Html5GameScanner.Candidate c : Html5GameScanner.scan(root, existingHtml5)) {
                String dirKey = canonicalPath(c.gameDir);
                if (detectedDirs.add(dirKey)) {
                    ScanCandidate candidate = new ScanCandidate(c);
                    candidate.html5Reason = c.alreadyAdded ? null : Html5Protection.check(Html5Game.create(c));
                    candidate.needsWine = candidate.html5Reason != null;
                    candidates.add(candidate);
                }
            }
            for (MkxpGameScanner.Candidate c : MkxpGameScanner.scan(root, existingMkxp)) {
                String dirKey = canonicalPath(c.gameDir);
                if (detectedDirs.add(dirKey)) {
                    candidates.add(new ScanCandidate(c));
                }
            }
            for (KrkrGameScanner.Candidate c : KrkrGameScanner.scan(root, existingKrkr)) {
                String dirKey = canonicalPath(c.gameDir);
                if (detectedDirs.add(dirKey)) {
                    ScanCandidate candidate = new ScanCandidate(c);
                    candidate.needsWine = !c.alreadyAdded && KrkrProtection.isEncrypted(c.gameDir, c.entry);
                    candidates.add(candidate);
                }
            }
            for (RenPyGameScanner.Candidate c : RenPyGameScanner.scan(root, existingExternal)) {
                String dirKey = canonicalPath(c.gameDir);
                if (detectedDirs.add(dirKey)) {
                    candidates.add(new ScanCandidate(c));
                }
            }
            for (GodotGameScanner.Candidate c : GodotGameScanner.scan(root, existingExternal)) {
                String dirKey = canonicalPath(c.gameDir);
                if (detectedDirs.add(dirKey)) {
                    candidates.add(new ScanCandidate(c));
                }
            }
            // folders already found or added too: an exe that packs the whole game can sit
            // next to a partial loose copy, which Windows overlays with the packed files
            for (EvbUnpacker.Candidate c : EvbUnpacker.scan(root, new HashSet<>())) {
                String dirKey = canonicalPath(c.gameDir);
                boolean loose = removeCandidatesInDir(candidates, dirKey);
                if (loose || isGameInDir(dirKey, existingDirs)) {
                    c.overLooseGame = true;
                    detectedDirs.add(dirKey);
                    candidates.add(new ScanCandidate(c));
                }
                else if (!isGameDirAlreadyAdded(c.gameDir, existingDirs) && detectedDirs.add(dirKey)) {
                    candidates.add(new ScanCandidate(c));
                }
            }
            candidates.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));

            activity.runOnUiThread(() -> {
                preloaderDialog.close();
                showScanResults(candidates, existingDirs);
            });
        });
    }

    private void showScanResults(List<ScanCandidate> candidates, HashSet<String> existingDirs) {
        final Context context = getContext();
        final ArrayList<ScanCandidate> newGames = new ArrayList<>();
        for (ScanCandidate candidate : candidates) {
            if (candidate.isEvbOverLooseGame() ||
                (!candidate.isAlreadyAdded() && !isGameDirAlreadyAdded(candidate.getGameDir(), existingDirs))) {
                newGames.add(candidate);
            }
        }

        if (newGames.isEmpty()) {
            AppUtils.showToast(context, candidates.isEmpty() ? R.string.html5_no_games_found : R.string.html5_games_already_added);
            return;
        }

        if (newGames.size() == 1 && newGames.get(0).needsWine) {
            final ScanCandidate candidate = newGames.get(0);
            showNeedsWineDialog(candidate.getName(), candidate.getGameDir(), candidate.wineMessage(),
                R.string.krkr_protected_add_anyway, () -> {
                candidate.save(context);
                refreshContent();
            });
            return;
        }

        String[] labels = new String[newGames.size()];
        boolean hasWineGames = false;
        for (int i = 0; i < labels.length; i++) {
            ScanCandidate candidate = newGames.get(i);
            labels[i] = candidate.getName() + "  (" + candidate.getEngineTitle() + ")";
            if (candidate.needsWine) {
                labels[i] += " - " + getString(candidate.wineLabel());
                hasWineGames = true;
            }
        }

        ContentDialog dialog = new ContentDialog(context);
        dialog.setTitle(getString(R.string.html5_games_found) + " (" + newGames.size() + ")");
        final ListView listView = dialog.findViewById(R.id.ListView);
        listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(context);
        listView.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        listView.setAdapter(new ArrayAdapter<>(context, R.layout.simple_list_item_multiple_choice, labels));
        for (int i = 0; i < labels.length; i++) listView.setItemChecked(i, !newGames.get(i).needsWine);
        listView.setVisibility(View.VISIBLE);
        if (hasWineGames) dialog.setMessage(getString(R.string.needs_wine_scan_hint, getString(R.string.games_scan_wine)));

        Button btConfirm = dialog.findViewById(R.id.BTConfirm);
        btConfirm.setText(R.string.add);
        dialog.setOnConfirmCallback(() -> {
            int added = 0;
            ArrayList<EvbUnpacker.Candidate> evbToExtract = new ArrayList<>();
            for (int i = 0; i < newGames.size(); i++) {
                if (!listView.isItemChecked(i)) continue;
                ScanCandidate item = newGames.get(i);
                if (!item.isEvbOverLooseGame() && isGameDirAlreadyAdded(item.getGameDir(), existingDirs)) continue;
                if (item.isEvb()) {
                    evbToExtract.add(item.evb);
                }
                else {
                    item.save(context);
                    existingDirs.add(canonicalPath(item.getGameDir()));
                    added++;
                }
            }
            if (added > 0) refreshContent();
            if (!evbToExtract.isEmpty()) extractAndAddEvbGames(evbToExtract);
        });
        dialog.show();
    }

    /** Suggests Wine for a game the native engine can't read; onAnyway continues without it. */
    private void showNeedsWineDialog(String name, final File gameDir, int messageResId, int anywayResId, final Runnable onAnyway) {
        final ContentDialog dialog = new ContentDialog(getContext());
        dialog.setTitle(name);
        dialog.setMessage(getString(messageResId));
        Button btConfirm = dialog.findViewById(R.id.BTConfirm);
        btConfirm.setText(R.string.krkr_protected_use_wine);
        dialog.setOnConfirmCallback(() -> scanWineGames(gameDir.getPath()));
        Button btAnyway = dialog.findViewById(R.id.BTReset);
        btAnyway.setText(anywayResId);
        btAnyway.setVisibility(View.VISIBLE);
        btAnyway.setOnClickListener((v) -> {
            dialog.dismiss();
            onAnyway.run();
        });
        dialog.show();
    }

    /** Starts the game, the first time only after checking that the native engine can read it. */
    private void runKrkrGame(final KrkrGame game) {
        final FragmentActivity activity = getActivity();
        if (activity == null) return;
        if (game.protectionChecked) {
            KrkrGameActivity.start(activity, game);
            return;
        }

        preloaderDialog.show(R.string.loading);
        Executors.newSingleThreadExecutor().execute(() -> {
            final boolean encrypted = KrkrProtection.isEncrypted(game.gameDir, game.entry);
            activity.runOnUiThread(() -> {
                preloaderDialog.close();
                if (!isAdded()) return;
                Runnable start = () -> {
                    game.protectionChecked = true;
                    game.save(activity);
                    KrkrGameActivity.start(activity, game);
                };
                if (encrypted) showNeedsWineDialog(game.name, game.gameDir, R.string.krkr_protected_message, R.string.krkr_protected_start_anyway, start);
                else start.run();
            });
        });
    }

    private void extractAndAddEvbGames(final List<EvbUnpacker.Candidate> evbList) {
        final FragmentActivity activity = getActivity();
        if (activity == null) return;

        preloaderDialog.show(R.string.evb_extracting);
        Executors.newSingleThreadExecutor().execute(() -> {
            final HashSet<String> existingHtml5 = new HashSet<>();
            for (Html5Game game : Html5Game.loadAll(activity)) existingHtml5.add(game.getKey());
            final HashSet<String> existingMkxp = new HashSet<>();
            for (MkxpGame game : MkxpGame.loadAll(activity)) existingMkxp.add(game.getKey());
            final HashSet<String> existingKrkr = new HashSet<>();
            for (KrkrGame game : KrkrGame.loadAll(activity)) existingKrkr.add(game.getKey());

            int added = 0;
            final ArrayList<String> failed = new ArrayList<>();

            for (final EvbUnpacker.Candidate evb : evbList) {
                final int[] lastPercent = {-1};
                try {
                    EvbUnpacker.extractAll(evb.evbFiles, evb.gameDir, evb.overLooseGame, (extracted, total, bytesDone, totalBytes) -> {
                        int percent = totalBytes > 0 ? (int) (bytesDone * 100L / totalBytes) : (total > 0 ? extracted * 100 / total : 0);
                        if (percent != lastPercent[0]) {
                            lastPercent[0] = percent;
                            final String msg = evb.name + " (" + percent + "%)";
                            activity.runOnUiThread(() -> preloaderDialog.setMessage(msg));
                        }
                    });

                    // a game already in the list (unpacked over its loose copy) keeps its entry
                    boolean gameAdded = false;
                    Html5GameScanner.Candidate html5 = Html5GameScanner.detect(evb.gameDir, existingHtml5);
                    if (html5 != null && (!html5.alreadyAdded || evb.overLooseGame)) {
                        if (!html5.alreadyAdded) {
                            Html5Game.create(html5).save(activity);
                            existingHtml5.add(Html5Game.makeKey(html5.gameDir, html5.archive, html5.entry));
                        }
                        added++;
                        gameAdded = true;
                    }
                    else {
                        MkxpGameScanner.Candidate mkxp = MkxpGameScanner.detect(evb.gameDir, existingMkxp);
                        if (mkxp != null && (!mkxp.alreadyAdded || evb.overLooseGame)) {
                            if (!mkxp.alreadyAdded) {
                                MkxpGame.create(mkxp).save(activity);
                                existingMkxp.add(MkxpGame.makeKey(mkxp.gameDir));
                            }
                            added++;
                            gameAdded = true;
                        }
                        else {
                            KrkrGameScanner.Candidate krkr = KrkrGameScanner.detect(evb.gameDir, existingKrkr);
                            if (krkr != null && (!krkr.alreadyAdded || evb.overLooseGame)) {
                                if (!krkr.alreadyAdded) {
                                    KrkrGame.create(krkr).save(activity);
                                    existingKrkr.add(KrkrGame.makeKey(krkr.gameDir, krkr.entry));
                                }
                                added++;
                                gameAdded = true;
                            }
                            else {
                                failed.add(evb.name);
                            }
                        }
                    }

                    if (gameAdded) {
                        File extractedDir = new File(evb.gameDir, "extracted");
                        if (extractedDir.isDirectory() || extractedDir.mkdirs()) {
                            for (File src : evb.evbFiles) {
                                if (src != null && src.isFile()) {
                                    File dst = new File(extractedDir, src.getName());
                                    if (dst.exists() || !src.renameTo(dst)) continue;
                                    // the game's own small exe in its place, to run the
                                    // unpacked files without the packed one
                                    if (src.getName().toLowerCase(Locale.ENGLISH).endsWith(".exe")) {
                                        EvbUnpacker.restoreMainExe(dst, src);
                                    }
                                }
                            }
                        }
                    }
                }
                catch (Exception e) {
                    failed.add(evb.name);
                }
            }

            final int finalAdded = added;
            activity.runOnUiThread(() -> {
                preloaderDialog.close();
                if (finalAdded > 0) refreshContent();
                for (String name : failed) {
                    AppUtils.showToast(activity, getString(R.string.evb_extract_failed, name));
                }
            });
        });
    }

    private void showRtpFoldersDialog() {
        final Context context = getContext();
        if (context == null) return;
        MkxpRtpManager.ensureExternalRtpDir();

        final MkxpEngine[] engines = {
            MkxpEngine.RPG_MAKER_XP,
            MkxpEngine.RPG_MAKER_VX,
            MkxpEngine.RPG_MAKER_VX_ACE
        };
        String[] items = new String[engines.length];
        for (int i = 0; i < engines.length; i++) {
            String path = MkxpRtpManager.getRtpPath(context, engines[i]);
            String display;
            if (!path.isEmpty()) {
                display = path;
            }
            else {
                File auto = MkxpRtpManager.findAutoDetectedRtpDir(engines[i]);
                display = auto != null ? "Auto: " + auto.getAbsolutePath() : getString(R.string.mkxp_rtp_not_set);
            }
            items[i] = engines[i].title + "\n" + display;
        }

        ContentDialog dialog = new ContentDialog(context);
        dialog.setTitle(R.string.mkxp_rtp_folders);
        final ListView listView = dialog.findViewById(R.id.ListView);
        listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(context);
        listView.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_list_item_1, items));
        listView.setVisibility(View.VISIBLE);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            dialog.dismiss();
            showRtpSlotActions(engines[position]);
        });
        dialog.findViewById(R.id.BTCancel).setVisibility(View.GONE);
        dialog.show();
    }

    private void showRtpSlotActions(final MkxpEngine engine) {
        final Context context = getContext();
        if (context == null) return;

        String current = MkxpRtpManager.getRtpPath(context, engine);
        File auto = current.isEmpty() ? MkxpRtpManager.findAutoDetectedRtpDir(engine) : null;
        String message = !current.isEmpty()
            ? current
            : (auto != null ? "Auto: " + auto.getAbsolutePath() : getString(R.string.mkxp_rtp_not_set) + "\n(" + MkxpRtpManager.getExternalRtpRootDir().getAbsolutePath() + ")");
        ContentDialog dialog = new ContentDialog(context);
        dialog.setTitle(engine.title + " RTP");
        dialog.setMessage(message);
        Button btConfirm = dialog.findViewById(R.id.BTConfirm);
        btConfirm.setText(R.string.mkxp_rtp_pick);
        dialog.setOnConfirmCallback(() -> pickRtpFolder(engine));

        if (!current.isEmpty()) {
            Button btClear = dialog.findViewById(R.id.BTReset);
            btClear.setText(R.string.mkxp_rtp_clear);
            btClear.setVisibility(View.VISIBLE);
            btClear.setOnClickListener((v) -> {
                MkxpRtpManager.setRtpPath(context, engine, "");
                dialog.dismiss();
                showRtpFoldersDialog();
            });
        }
        dialog.show();
    }

    private void pickRtpFolder(final MkxpEngine engine) {
        MainActivity activity = (MainActivity) getActivity();
        if (activity == null) return;
        activity.setOpenFileCallback((uri) -> {
            if (uri == null) return;
            String path = FileUtils.getFilePathFromUri(uri);
            if (path == null || path.isEmpty()) {
                AppUtils.showToast(getContext(), R.string.html5_folder_not_readable);
                return;
            }
            MkxpRtpManager.setRtpPath(getContext(), engine, path);
            AppUtils.showToast(getContext(), R.string.mkxp_rtp_saved);
            showRtpFoldersDialog();
        });
        activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), MainActivity.OPEN_FILE_REQUEST_CODE);
    }

    private void markLastPlayedGame(NativeGameEntry game) {
        markLastPlayedGame(game, true);
    }

    private void markLastPlayedGame(NativeGameEntry game, boolean persist) {
        if (game == null) return;
        String key = game.getSelectionKey();
        if (key == null || key.isEmpty()) return;
        boolean changed = !key.equals(lastPlayedKey);
        lastPlayedKey = key;
        if (persist && !game.isFolder() && preferences != null) {
            preferences.edit().putString(PREF_LAST_PLAYED_GAME, key).apply();
        }
        if (changed && recyclerView != null) {
            for (int i = 0; i < recyclerView.getChildCount(); i++) {
                View child = recyclerView.getChildAt(i);
                RecyclerView.ViewHolder vh = recyclerView.getChildViewHolder(child);
                int pos = vh != null ? vh.getBindingAdapterPosition() : RecyclerView.NO_POSITION;
                if (pos >= 0 && pos < games.size()) {
                    View card = child.findViewById(R.id.CardView);
                    if (card != null) card.setActivated(key.equals(games.get(pos).getSelectionKey()));
                }
            }
        }
    }

    private int findLastPlayedPosition() {
        if (lastPlayedKey == null || lastPlayedKey.isEmpty()) return -1;
        for (int i = 0; i < games.size(); i++) {
            if (lastPlayedKey.equals(games.get(i).getSelectionKey())) return i;
        }
        return -1;
    }

    public boolean hasActiveAnchor() {
        return findLastPlayedPosition() >= 0;
    }

    private int getGridSpanCount() {
        if (recyclerView != null && recyclerView.getLayoutManager() instanceof androidx.recyclerview.widget.GridLayoutManager) {
            return Math.max(1, ((androidx.recyclerview.widget.GridLayoutManager) recyclerView.getLayoutManager()).getSpanCount());
        }
        return 1;
    }

    /** Moves the active game highlight directly via D-pad, stick, arrows, Home, or End. */
    public boolean navigateByKey(int keyCode) {
        if (recyclerView == null || games.isEmpty()) return false;
        int count = games.size();
        int cur = findLastPlayedPosition();
        int span = getGridSpanCount();
        int next;
        if (cur < 0) {
            next = keyCode == android.view.KeyEvent.KEYCODE_MOVE_END ? count - 1 : 0;
        }
        else {
            switch (keyCode) {
                case android.view.KeyEvent.KEYCODE_DPAD_LEFT:
                    next = Math.max(0, cur - 1);
                    break;
                case android.view.KeyEvent.KEYCODE_DPAD_RIGHT:
                    next = Math.min(count - 1, cur + 1);
                    break;
                case android.view.KeyEvent.KEYCODE_DPAD_UP:
                    next = Math.max(0, cur - span);
                    break;
                case android.view.KeyEvent.KEYCODE_DPAD_DOWN:
                    next = Math.min(count - 1, cur + span);
                    break;
                case android.view.KeyEvent.KEYCODE_MOVE_HOME:
                    next = 0;
                    break;
                case android.view.KeyEvent.KEYCODE_MOVE_END:
                    next = count - 1;
                    break;
                default:
                    return false;
            }
        }
        markLastPlayedGame(games.get(next), false);
        scrollToAndHighlight(next);
        return true;
    }

    private void scrollToAndHighlight(final int pos) {
        if (recyclerView == null || pos < 0 || pos >= games.size()) return;
        RecyclerView.ViewHolder vh = recyclerView.findViewHolderForAdapterPosition(pos);
        if (vh != null) {
            View card = vh.itemView.findViewById(R.id.CardView);
            if (card != null) {
                card.setActivated(true);
                if (!recyclerView.isInTouchMode()) card.requestFocus();
            }
            // Ensure the item is fully visible if partially clipped at top/bottom.
            if (vh.itemView.getTop() < 0 || vh.itemView.getBottom() > recyclerView.getHeight()) {
                recyclerView.scrollToPosition(pos);
            }
            return;
        }
        recyclerView.scrollToPosition(pos);
        recyclerView.post(() -> {
            if (!isAdded() || recyclerView == null) return;
            RecyclerView.ViewHolder holder = recyclerView.findViewHolderForAdapterPosition(pos);
            if (holder != null) {
                View card = holder.itemView.findViewById(R.id.CardView);
                if (card != null) {
                    card.setActivated(true);
                    if (!recyclerView.isInTouchMode()) card.requestFocus();
                }
            }
        });
    }

    /** Launches (or toggles selection on) the currently highlighted game. */
    public boolean activateHighlightedItem() {
        if (games.isEmpty()) return false;
        int pos = findLastPlayedPosition();
        if (pos < 0) {
            markLastPlayedGame(games.get(0), false);
            scrollToAndHighlight(0);
            return true;
        }
        if (!selectedIds.isEmpty()) toggleSelection(pos, games.get(pos));
        else runGame(games.get(pos));
        return true;
    }

    /** Opens the 3-dot context menu for the currently highlighted game. */
    public boolean openMenuForHighlightedItem() {
        if (recyclerView == null || games.isEmpty()) return false;
        int pos = findLastPlayedPosition();
        if (pos < 0) pos = 0;
        RecyclerView.ViewHolder vh = recyclerView.findViewHolderForAdapterPosition(pos);
        View anchor = vh != null ? vh.itemView.findViewById(R.id.BTMenu) : null;
        if (anchor == null && vh != null) anchor = vh.itemView;
        if (anchor == null) anchor = recyclerView;
        showListItemMenu(anchor, games.get(pos));
        return true;
    }

    /** Toggles multi-select for the currently highlighted game. */
    public boolean toggleSelectionForHighlightedItem() {
        if (games.isEmpty()) return false;
        int pos = findLastPlayedPosition();
        if (pos < 0) pos = 0;
        toggleSelection(pos, games.get(pos));
        return true;
    }

    /** Focuses the last-played game card if present, otherwise the first visible game card. */
    public boolean focusPreferredItem() {
        if (recyclerView == null || games.isEmpty()) return false;
        int targetPos = findLastPlayedPosition();
        if (targetPos < 0) {
            targetPos = 0;
            markLastPlayedGame(games.get(0), false);
        }
        scrollToAndHighlight(targetPos);
        return true;
    }

    private void runGame(NativeGameEntry game) {
        if (game.isWine()) {
            if (!game.isFolder()) markLastPlayedGame(game);
            runShortcut(game);
            return;
        }
        if (!game.existsFresh()) {
            AppUtils.showToast(getContext(), R.string.html5_game_not_found);
            return;
        }
        markLastPlayedGame(game);
        if (game.isMkxp()) {
            startActivityForResult(MkxpGameActivity.createIntent(getContext(), game.mkxpGame), REQUEST_MKXP_GAME);
        }
        else if (game.isKrkr()) {
            runKrkrGame(game.krkrGame);
        }
        else if (game.isExternal()) {
            ExternalRuntimeLauncher.launch(getContext(), game.externalGame);
        }
        else {
            runHtml5Game(game.html5Game);
        }
    }

    /** Starts the game, the first time only after checking that the WebView can run it. */
    private void runHtml5Game(final Html5Game game) {
        final FragmentActivity activity = getActivity();
        if (activity == null) return;
        if (game.protectionChecked) {
            Html5GameActivity.start(activity, game);
            return;
        }

        preloaderDialog.show(R.string.loading);
        Executors.newSingleThreadExecutor().execute(() -> {
            final Html5Protection.Reason reason = Html5Protection.check(game);
            activity.runOnUiThread(() -> {
                preloaderDialog.close();
                if (!isAdded()) return;
                Runnable start = () -> {
                    game.protectionChecked = true;
                    game.save(activity);
                    Html5GameActivity.start(activity, game);
                };
                if (reason != null) {
                    int message = ScanCandidate.html5WineMessage(reason);
                    showNeedsWineDialog(game.name, game.gameDir, message, R.string.krkr_protected_start_anyway, start);
                }
                else start.run();
            });
        });
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (data == null) return;
        if (requestCode == REQUEST_MKXP_GAME && resultCode == MkxpGameActivity.RESULT_RESTART) {
            final String gameId = data.getStringExtra(MkxpGameActivity.EXTRA_GAME_ID);
            if (gameId != null) {
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    Context ctx = getContext();
                    if (ctx == null || !isAdded()) return;
                    MkxpGame reloaded = MkxpGame.findById(ctx, gameId);
                    if (reloaded != null && reloaded.exists()) {
                        startActivityForResult(MkxpGameActivity.createIntent(ctx, reloaded), REQUEST_MKXP_GAME);
                    }
                }, 250);
            }
        }
    }

    private void showListItemMenu(View anchorView, final NativeGameEntry game) {
        markLastPlayedGame(game);
        if (game.isWine()) {
            showShortcutMenu(anchorView, game);
            return;
        }
        final Context context = getContext();
        PopupMenu listItemMenu = new PopupMenu(context, anchorView);
        Menu menu = listItemMenu.getMenu();
        menu.add(0, 9, 0, R.string.native_game_change_cover);
        if (game.hasCustomCover(context)) {
            menu.add(0, 10, 0, R.string.native_game_reset_cover);
        }
        menu.add(0, 2, 0, R.string.html5_orientation);
        if (game.isMkxp()) {
            menu.add(0, 4, 0, R.string.mkxp_settings);
        }
        else if (game.isKrkr()) {
            menu.add(0, 5, 0, R.string.krkr_settings);
            menu.add(0, 7, 0, R.string.krkr_launch_entry);
            menu.add(0, 6, 0, R.string.krkr_download_patch);
        }
        else if (game.isExternal()) {
            menu.add(0, 11, 0, R.string.external_runtime_settings);
            menu.add(0, 12, 0, R.string.external_runtime_version);
        }
        menu.add(0, 3, 0, R.string.remove);

        listItemMenu.setOnMenuItemClickListener((menuItem) -> {
            int itemId = menuItem.getItemId();
            if (itemId == 1) {
                runGame(game);
            }
            else if (itemId == 8) {
                int idx = games.indexOf(game);
                toggleSelection(idx, game);
            }
            else if (itemId == 9) {
                pickCustomCover(game);
            }
            else if (itemId == 10) {
                resetCustomCover(game);
            }
            else if (itemId == 2) {
                showOrientationDialog(game);
            }
            else if (itemId == 4 && game.isMkxp()) {
                showMkxpSettingsDialog(game.mkxpGame);
            }
            else if (itemId == 5 && game.isKrkr()) {
                showKrkrSettingsDialog(game.krkrGame);
            }
            else if (itemId == 7 && game.isKrkr()) {
                showKrkrLaunchEntryDialog(game.krkrGame);
            }
            else if (itemId == 6 && game.isKrkr()) {
                if (getActivity() instanceof MainActivity) {
                    ((MainActivity) getActivity()).openKrkrPatchFragment(game.krkrGame);
                }
                else {
                    KrkrPatchDialog.show(getActivity(), game.krkrGame);
                }
            }
            else if (itemId == 11 && game.isExternal()) {
                showExternalSettingsDialog(game.externalGame);
            }
            else if (itemId == 12 && game.isExternal()) {
                showExternalRuntimeVersionDialog(game.externalGame);
            }
            else if (itemId == 3) {
                ContentDialog.confirm(context, R.string.html5_remove_game, () -> {
                    game.remove(context);
                    refreshContent();
                });
            }
            return true;
        });
        listItemMenu.show();
    }

    private void pickCustomCover(final NativeGameEntry game) {
        MainActivity activity = (MainActivity) getActivity();
        if (activity == null) return;
        activity.setOpenFileCallback((uri) -> {
            if (uri == null) return;
            final Context appContext = activity.getApplicationContext();
            final String key = game.getSelectionKey();
            iconLoader.execute(() -> {
                boolean saved = NativeCoverArt.saveCustomCover(appContext, game.getCoverDir(appContext), game.getCoverId(), uri);
                if (saved) {
                    ICON_CACHE.remove(key);
                    synchronized (MISSING_ICONS) { MISSING_ICONS.remove(key); }
                }
                activity.runOnUiThread(() -> {
                    if (!isAdded()) return;
                    if (saved) {
                        AppUtils.showToast(activity, R.string.native_game_cover_updated);
                        RecyclerView.Adapter<?> adapter = recyclerView.getAdapter();
                        int idx = games.indexOf(game);
                        if (adapter != null && idx >= 0) adapter.notifyItemChanged(idx);
                        else if (adapter != null) adapter.notifyDataSetChanged();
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

    private void resetCustomCover(final NativeGameEntry game) {
        Context context = getContext();
        if (context == null) return;
        NativeCoverArt.clearCustomCover(game.getCoverDir(context), game.getCoverId());
        String key = game.getSelectionKey();
        ICON_CACHE.remove(key);
        synchronized (MISSING_ICONS) { MISSING_ICONS.remove(key); }
        AppUtils.showToast(context, R.string.native_game_cover_reset);
        RecyclerView.Adapter<?> adapter = recyclerView.getAdapter();
        int idx = games.indexOf(game);
        if (adapter != null && idx >= 0) adapter.notifyItemChanged(idx);
        else if (adapter != null) adapter.notifyDataSetChanged();
    }

    private void showExternalRuntimesDialog() {
        final Context context = getContext();
        if (context == null) return;

        final ExternalEngineType[] engines = ExternalEngineType.values();
        String[] items = new String[engines.length];
        for (int i = 0; i < engines.length; i++) {
            ExternalRuntimeLauncher.ModuleStatus st = ExternalRuntimeLauncher.getModuleStatus(context, engines[i]);
            String state;
            if (st.isReady()) {
                String source = st.isPrimary ? "Winlator" : st.packageName;
                state = getString(R.string.external_runtime_installed, st.versionName, source);
            }
            else if (st.outdated) {
                state = getString(R.string.external_runtime_outdated, st.versionName);
            }
            else {
                state = getString(R.string.external_runtime_not_installed);
            }
            items[i] = engines[i].title + "\n" + state;
        }

        ContentDialog dialog = new ContentDialog(context);
        dialog.setTitle(R.string.external_runtime_modules);
        final ListView listView = dialog.findViewById(R.id.ListView);
        listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(context);
        listView.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_list_item_1, items));
        listView.setVisibility(View.VISIBLE);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            dialog.dismiss();
            ExternalRuntimeLauncher.openDownloadPage(context, engines[position]);
        });
        dialog.findViewById(R.id.BTCancel).setVisibility(View.GONE);
        dialog.show();
    }

    private void showExternalSettingsDialog(final ExternalRuntimeGame game) {
        final Context context = getContext();
        if (context == null) return;

        if (game.getEffectiveEngine().isRenPy()) {
            String[] labels = {
                getString(R.string.external_renpy_hw_video),
                getString(R.string.external_renpy_autosave),
                getString(R.string.external_renpy_phone_variant),
                getString(R.string.external_renpy_vsync),
                getString(R.string.external_renpy_less_memory),
                getString(R.string.external_renpy_less_updates),
                getString(R.string.external_renpy_dont_use_gl2),
                getString(R.string.external_renpy_recompile),
                getString(R.string.external_renpy_cheats)
            };
            boolean[] checked = {
                game.hwVideo, game.autosave, game.phoneSmallVariant, game.vsync,
                game.lessMemory, game.lessUpdates, game.dontUseGl2, game.recompile, game.cheats
            };

            ContentDialog dialog = new ContentDialog(context);
            dialog.setTitle(R.string.external_runtime_settings);
            final ListView listView = dialog.findViewById(R.id.ListView);
            listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(context);
            listView.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
            listView.setAdapter(new ArrayAdapter<>(context, R.layout.simple_list_item_multiple_choice, labels));
            for (int i = 0; i < checked.length; i++) listView.setItemChecked(i, checked[i]);
            listView.setVisibility(View.VISIBLE);
            dialog.setOnConfirmCallback(() -> {
                game.hwVideo = listView.isItemChecked(0);
                game.autosave = listView.isItemChecked(1);
                game.phoneSmallVariant = listView.isItemChecked(2);
                game.vsync = listView.isItemChecked(3);
                game.lessMemory = listView.isItemChecked(4);
                game.lessUpdates = listView.isItemChecked(5);
                game.dontUseGl2 = listView.isItemChecked(6);
                game.recompile = listView.isItemChecked(7);
                game.cheats = listView.isItemChecked(8);
                game.save(context);
            });
            dialog.show();
        }
        else {
            String[] labels = {
                getString(R.string.external_godot_compat_renderer),
                getString(R.string.external_godot_hide_gamepad),
                getString(R.string.external_godot_diagonal),
                getString(R.string.external_godot_haptic)
            };
            boolean[] checked = {
                game.compatibilityRenderer, game.hideGamepad, game.diagonalMovement, game.hapticFeedback
            };

            ContentDialog dialog = new ContentDialog(context);
            dialog.setTitle(R.string.external_runtime_settings);
            final ListView listView = dialog.findViewById(R.id.ListView);
            listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(context);
            listView.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
            listView.setAdapter(new ArrayAdapter<>(context, R.layout.simple_list_item_multiple_choice, labels));
            for (int i = 0; i < checked.length; i++) listView.setItemChecked(i, checked[i]);
            listView.setVisibility(View.VISIBLE);
            dialog.setOnConfirmCallback(() -> {
                game.compatibilityRenderer = listView.isItemChecked(0);
                game.hideGamepad = listView.isItemChecked(1);
                game.diagonalMovement = listView.isItemChecked(2);
                game.hapticFeedback = listView.isItemChecked(3);
                game.save(context);
            });
            dialog.show();
        }
    }

    private void showExternalRuntimeVersionDialog(final ExternalRuntimeGame game) {
        final Context context = getContext();
        if (context == null) return;

        final ExternalEngineType[] family = game.engineType.getFamilyVersions();
        String[] labels = new String[family.length + 1];
        labels[0] = getString(R.string.external_runtime_version_auto, game.engineType.title);
        int selected = 0;
        for (int i = 0; i < family.length; i++) {
            labels[i + 1] = family[i].title;
            if (game.runtimeOverride == family[i]) selected = i + 1;
        }

        ContentDialog dialog = new ContentDialog(context);
        dialog.setTitle(R.string.external_runtime_version);
        final ListView listView = dialog.findViewById(R.id.ListView);
        listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(context);
        listView.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        listView.setAdapter(new ArrayAdapter<>(context, R.layout.simple_list_item_single_choice, labels));
        listView.setItemChecked(selected, true);
        listView.setVisibility(View.VISIBLE);
        dialog.setOnConfirmCallback(() -> {
            int pos = listView.getCheckedItemPosition();
            if (pos == 0) {
                game.runtimeOverride = null;
            }
            else if (pos > 0 && pos <= family.length) {
                game.runtimeOverride = family[pos - 1];
            }
            game.save(context);
            refreshContent();
        });
        dialog.show();
    }

    private void showKrkrSettingsDialog(final KrkrGame game) {
        final Context context = getContext();
        if (context == null) return;

        String[] labels = {
            getString(R.string.krkr_virtual_mouse),
            getString(R.string.stretch_to_screen),
            getString(R.string.krkr_show_fps),
            getString(R.string.krkr_force_default_font)
        };
        final boolean[] checked = {
            game.virtualMouse,
            game.stretchScreen,
            game.showFps,
            game.forceDefaultFont
        };

        ContentDialog dialog = new ContentDialog(context);
        dialog.setTitle(R.string.krkr_settings);
        final ListView listView = dialog.findViewById(R.id.ListView);
        listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(context);
        listView.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        listView.setAdapter(new ArrayAdapter<>(context, R.layout.simple_list_item_multiple_choice, labels));
        for (int i = 0; i < checked.length; i++) listView.setItemChecked(i, checked[i]);
        listView.setVisibility(View.VISIBLE);
        dialog.setOnConfirmCallback(() -> {
            game.virtualMouse = listView.isItemChecked(0);
            game.stretchScreen = listView.isItemChecked(1);
            game.showFps = listView.isItemChecked(2);
            game.forceDefaultFont = listView.isItemChecked(3);
            game.save(context);
        });
        dialog.show();
    }

    private void showKrkrLaunchEntryDialog(final KrkrGame game) {
        final Context context = getContext();
        if (context == null) return;

        final List<String> entries = KrkrGameScanner.listLaunchEntries(game.gameDir);
        if (entries.isEmpty()) {
            AppUtils.showToast(context, R.string.krkr_launch_entry_none);
            return;
        }
        String current = game.entry != null ? game.entry : "";
        if (!entries.contains(current)) {
            entries.add(0, current);
        }
        String[] labels = new String[entries.size()];
        int selected = 0;
        for (int i = 0; i < entries.size(); i++) {
            String e = entries.get(i);
            if (e.isEmpty()) {
                labels[i] = getString(R.string.krkr_launch_entry_root);
            }
            else {
                File f = new File(game.gameDir, e);
                labels[i] = f.isDirectory() ? (e + "/") : e;
            }
            if (e.equals(current)) selected = i;
        }

        ContentDialog dialog = new ContentDialog(context);
        dialog.setTitle(R.string.krkr_launch_entry);
        final ListView listView = dialog.findViewById(R.id.ListView);
        listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(context);
        listView.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        listView.setAdapter(new ArrayAdapter<>(context, R.layout.simple_list_item_single_choice, labels));
        listView.setItemChecked(selected, true);
        listView.setVisibility(View.VISIBLE);
        dialog.setOnConfirmCallback(() -> {
            int pos = listView.getCheckedItemPosition();
            if (pos >= 0 && pos < entries.size()) {
                game.entry = entries.get(pos);
                game.manualEntry = true;
                game.protectionChecked = false;
                game.save(context);
                AppUtils.showToast(context, getString(R.string.krkr_launch_entry_saved, labels[pos]));
            }
        });
        dialog.show();
    }

    private void showMkxpSettingsDialog(final MkxpGame game) {
        final Context context = getContext();
        if (context == null) return;

        String[] labels = {
            getString(R.string.stretch_to_screen),
            getString(R.string.mkxp_smooth_scaling),
            getString(R.string.mkxp_vsync),
            getString(R.string.mkxp_frame_skip),
            getString(R.string.mkxp_compat_shim)
        };
        final boolean[] checked = {
            game.stretch,
            game.smoothScaling,
            game.vsync,
            game.frameSkip,
            game.compatShim
        };

        ContentDialog dialog = new ContentDialog(context);
        dialog.setTitle(R.string.mkxp_settings);
        final ListView listView = dialog.findViewById(R.id.ListView);
        listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(context);
        listView.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        listView.setAdapter(new ArrayAdapter<>(context, R.layout.simple_list_item_multiple_choice, labels));
        for (int i = 0; i < checked.length; i++) listView.setItemChecked(i, checked[i]);
        listView.setVisibility(View.VISIBLE);
        dialog.setOnConfirmCallback(() -> {
            game.stretch = listView.isItemChecked(0);
            game.smoothScaling = listView.isItemChecked(1);
            game.vsync = listView.isItemChecked(2);
            game.frameSkip = listView.isItemChecked(3);
            game.compatShim = listView.isItemChecked(4);
            game.save(context);
        });
        dialog.show();
    }

    private void showOrientationDialog(final NativeGameEntry game) {
        final Context context = getContext();
        if (context == null) return;
        final String[] values = {"landscape", "portrait", "auto"};
        String[] labels = {getString(R.string.html5_landscape), getString(R.string.html5_portrait), getString(R.string.html5_auto)};
        int selected = 0;
        String current = game.getOrientation();
        for (int i = 0; i < values.length; i++) if (values[i].equals(current)) selected = i;

        ContentDialog dialog = new ContentDialog(context);
        dialog.setTitle(R.string.html5_orientation);
        final ListView listView = dialog.findViewById(R.id.ListView);
        listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(context);
        listView.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        listView.setAdapter(new ArrayAdapter<>(context, R.layout.simple_list_item_single_choice, labels));
        listView.setItemChecked(selected, true);
        listView.setVisibility(View.VISIBLE);
        dialog.setOnConfirmCallback(() -> {
            int pos = listView.getCheckedItemPosition();
            if (pos >= 0 && pos < values.length) {
                game.setOrientation(context, values[pos]);
            }
        });
        dialog.show();
    }

    // ---- Wine shortcuts ----

    private void runShortcut(NativeGameEntry game) {
        AppCompatActivity activity = (AppCompatActivity) getActivity();
        if (activity == null) return;
        if (game.isFolder()) {
            selectedIds.clear();
            folderStack.push(game);
            refreshContent();
            ActionBar actionBar = activity.getSupportActionBar();
            if (actionBar != null) {
                actionBar.setHomeAsUpIndicator(R.drawable.icon_action_bar_back);
                actionBar.setTitle(game.getName());
            }
        }
        else {
            Intent intent = new Intent(activity, XServerDisplayActivity.class);
            intent.putExtra("container_id", game.shortcut.container.id);
            intent.putExtra("shortcut_path", game.shortcut.file.getPath());
            activity.startActivity(intent);
        }
    }

    private void showShortcutMenu(View anchorView, final NativeGameEntry game) {
        final MainActivity activity = (MainActivity) getActivity();
        if (activity == null) return;
        final Context context = activity;
        final Shortcut shortcut = game.shortcut;
        PopupMenu listItemMenu = new PopupMenu(context, anchorView);
        listItemMenu.inflate(R.menu.shortcut_popup_menu);
        Menu menu = listItemMenu.getMenu();
        if (game.isFolder()) {
            menu.findItem(R.id.menu_item_settings).setVisible(false);
            menu.findItem(R.id.menu_item_change_cover).setVisible(false);
            menu.findItem(R.id.menu_item_reset_cover).setVisible(false);
            menu.findItem(R.id.menu_item_export).setVisible(false);
            menu.findItem(R.id.menu_item_import).setVisible(false);
        }
        else {
            menu.findItem(R.id.menu_item_reset_cover).setVisible(game.hasCustomCover(context));
        }
        listItemMenu.setOnMenuItemClickListener((menuItem) -> {
            int itemId = menuItem.getItemId();
            if (itemId == R.id.menu_item_settings) {
                clearClipboard();
                (new ShortcutSettingsDialog(GamesFragment.this, shortcut)).show();
            }
            else if (itemId == R.id.menu_item_change_cover) {
                pickCustomCover(game);
            }
            else if (itemId == R.id.menu_item_reset_cover) {
                resetCustomCover(game);
            }
            else if (itemId == R.id.menu_item_copy || itemId == R.id.menu_item_cut) {
                instantiateClipboard(shortcut, itemId == R.id.menu_item_cut);
            }
            else if (itemId == R.id.menu_item_remove) {
                clearClipboard();
                ContentDialog.confirm(context, R.string.do_you_want_to_remove_this_file, () -> {
                    game.remove(context);
                    refreshContent();
                });
            }
            else if (itemId == R.id.menu_item_export) {
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/json");
                intent.putExtra(Intent.EXTRA_TITLE, shortcut.name + ".json");
                activity.setCreateFileCallback((uri) -> {
                    if (uri == null) return;
                    File tempFile = new File(context.getCacheDir(), "export.json");
                    manager.exportShortcutConfigAsync(shortcut, tempFile, () -> {
                        try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(uri, "wt");
                             FileOutputStream fos = new FileOutputStream(pfd.getFileDescriptor());
                             FileInputStream fis = new FileInputStream(tempFile)) {
                            byte[] buffer = new byte[4096];
                            int len;
                            while ((len = fis.read(buffer)) > 0) fos.write(buffer, 0, len);
                            AppUtils.showToast(context, "Exported successfully");
                        }
                        catch (IOException e) {}
                    });
                });
                activity.startActivityForResult(intent, MainActivity.CREATE_FILE_REQUEST_CODE);
            }
            else if (itemId == R.id.menu_item_import) {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/json");
                activity.setOpenFileCallback((uri) -> {
                    if (uri != null) importShortcutConfig(shortcut, uri);
                });
                activity.startActivityForResult(intent, MainActivity.OPEN_FILE_REQUEST_CODE);
            }
            return true;
        });
        listItemMenu.show();
    }

    private void importShortcutConfig(Shortcut shortcut, Uri uri) {
        Context context = getContext();
        if (context == null) return;
        File tempFile = new File(context.getCacheDir(), "import.json");
        try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(uri, "r");
             FileInputStream fis = new FileInputStream(pfd.getFileDescriptor());
             FileOutputStream fos = new FileOutputStream(tempFile)) {
            byte[] buffer = new byte[4096];
            int len;
            while ((len = fis.read(buffer)) > 0) fos.write(buffer, 0, len);
        }
        catch (IOException e) {
            AppUtils.showToast(context, "Error While Opening File");
            return;
        }

        try {
            JSONObject data = new JSONObject(FileUtils.readString(tempFile));
            Iterator<String> keys = data.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (key.equals("extraData")) continue;
                shortcut.putExtra(key, data.getString(key));
            }

            JSONObject extraData = data.optJSONObject("extraData");
            if (extraData != null) {
                keys = extraData.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    shortcut.putExtra(key, extraData.getString(key));
                }
                shortcut.saveData();
                AppUtils.showToast(context, "Imported successfully");
            }
        }
        catch (JSONException e) {
            AppUtils.showToast(context, "Error Importing File Malformed");
        }
    }

    private void instantiateClipboard(Shortcut shortcut, boolean cutMode) {
        clearClipboard();
        File linkFile = shortcut.getLinkFile();
        File[] files = {shortcut.file};
        if (shortcut.file.isFile()) files = ArrayUtils.concat(files, new File[]{linkFile});
        clipboard = new Clipboard(files, cutMode);
        pasteButton.setVisibility(View.VISIBLE);
    }

    @Override
    protected void pasteFiles() {
        if (folderStack.isEmpty()) {
            clearClipboard();
            AppUtils.showToast(getContext(), R.string.you_cannot_paste_files_here);
            return;
        }
        clipboard.targetDir = folderStack.peek().shortcut.file;
        super.pasteFiles();
    }

    /** "Scan Wine games": pick a container, then a folder; the found .exe files become shortcuts. */
    private void scanWineGames() {
        scanWineGames(null);
    }

    /** path is the folder to scan, or null to let the user pick one. */
    private void scanWineGames(final String path) {
        final ArrayList<Container> containers = manager.getContainers();
        if (containers.isEmpty()) {
            AppUtils.showToast(getContext(), "Please create a container first.");
            return;
        }
        final Context context = getContext();
        final ContentDialog dialog = new ContentDialog(context, R.layout.create_shortcut_dialog);
        dialog.setTitle(R.string.games_scan_wine);

        final Spinner sContainer = dialog.findViewById(R.id.SContainer);
        ArrayList<String> containerNames = new ArrayList<>();
        for (Container container : containers) containerNames.add(container.getName());
        sContainer.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, containerNames));

        dialog.setOnConfirmCallback(() -> {
            int position = sContainer.getSelectedItemPosition();
            if (position < 0) return;
            final Container container = containers.get(position);
            if (path != null) {
                scanFolderForWineGames(container, path);
                return;
            }
            MainActivity activity = (MainActivity) getActivity();
            if (activity == null) return;
            activity.setOpenFileCallback((uri) -> {
                if (uri != null) scanFolderForWineGames(container, uri);
            });
            activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), MainActivity.OPEN_FILE_REQUEST_CODE);
        });
        dialog.show();
    }

    private void collectExistingShortcutExePaths(Container targetContainer, Shortcut folder, HashSet<String> outExePaths, HashSet<String> outGameDirs) {
        for (Shortcut s : manager.loadShortcuts(folder)) {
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
                            String targetUnix = WineUtils.dosToUnixPath(linkInfo.getProgramPath(), s.container);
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

    private void scanFolderForWineGames(Container container, Uri uri) {
        String path = FileUtils.getFilePathFromUri(uri);
        if (path == null) path = uri.getPath();
        scanFolderForWineGames(container, path);
    }

    private void scanFolderForWineGames(Container container, String path) {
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

            String rootPath = StringUtils.removeEndSlash(root.getAbsolutePath());
            if (!WineShortcuts.hasDriveForPath(container, rootPath) && !isStorageRoot(rootPath)) {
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

    private boolean isStorageRoot(String path) {
        return WineShortcuts.isStorageRoot(getContext(), path);
    }

    private void createShortcutForCandidate(Container container, GameFolderScanner.Candidate candidate) {
        JSONObject extraData = null;
        if (candidate.appId != null) {
            try {
                extraData = new JSONObject();
                extraData.put("steamAppId", String.valueOf(candidate.appId));
                extraData.put("controlsProfile", "" + container.getControlsProfile());
            }
            catch (JSONException e) {
                extraData = null;
            }
        }

        // Inside a folder of the same container the shortcut goes there, otherwise on its Desktop.
        NativeGameEntry folder = !folderStack.isEmpty() ? folderStack.peek() : null;
        File destinationDir = folder != null && folder.shortcut.container != null && folder.shortcut.container.id == container.id
            ? folder.shortcut.file : new File(container.getUserDir(), "Desktop");
        WineShortcuts.create(getContext(), manager, container, candidate.exe, candidate.name, extraData, destinationDir);
    }

    private class GamesAdapter extends RecyclerView.Adapter<GamesAdapter.ViewHolder> {
        private final List<NativeGameEntry> data;
        private final boolean darkMode;
        /** UI-thread map of selectionKey -> currently bound ImageView for in-flight icon loads. */
        private final HashMap<String, ImageView> inFlightIcons = new HashMap<>();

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
            private final TextView missingBadge;
            private final TextView bottomBadge;
            private final View item;

            private ViewHolder(View view) {
                super(view);
                cardView = view.findViewById(R.id.CardView);
                coverArea = view.findViewById(R.id.FLCover);
                footerArea = view.findViewById(R.id.LLFooter);
                imageView = view.findViewById(R.id.ImageView);
                checkView = view.findViewById(R.id.IVCheck);
                title = view.findViewById(R.id.TVTitle);
                subtitle = view.findViewById(R.id.TVSubtitle);
                missingBadge = view.findViewById(R.id.TVMissing);
                bottomBadge = view.findViewById(R.id.TVBottomBadge);
                runButton = view.findViewById(R.id.BTRun);
                menuButton = view.findViewById(R.id.BTMenu);
                item = view.findViewById(R.id.item_select);
            }
        }

        GamesAdapter(List<NativeGameEntry> data) {
            this.data = data;
            this.darkMode = preferences != null
                && preferences.getInt("app_theme", SettingsFragment.APP_THEME_DARK) == SettingsFragment.APP_THEME_DARK;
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
                bindSelectionState(holder, data.get(position).getSelectionKey(), getItemViewType(position) == ViewStyle.GRID.ordinal());
                return;
            }
            onBindViewHolder(holder, position);
        }

        private void bindSelectionState(ViewHolder holder, String selectionKey, boolean isGridCard) {
            boolean selected = selectedIds.contains(selectionKey);
            if (holder.item != null) {
                holder.item.setSelected(selected);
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

        private void bindFolderArt(ImageView imageView, boolean isGridCard) {
            imageView.clearColorFilter();
            int pad = (int) UnitUtils.dpToPx(isGridCard ? 44 : 6);
            imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
            imageView.setPadding(pad, pad, pad, pad);
            imageView.setImageResource(R.drawable.container_folder);
        }

        private void bindArt(ImageView imageView, NativeCoverArt.Result art, boolean isGridCard) {
            if (art != null && art.bitmap != null) {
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
                if (darkMode) imageView.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
                else imageView.clearColorFilter();
                imageView.setImageResource(R.drawable.icon_gamepad);
            }
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            final NativeGameEntry game = data.get(position);
            final String selectionKey = game.getSelectionKey();
            final boolean isGridCard = getItemViewType(position) == ViewStyle.GRID.ordinal();
            holder.imageView.setTag(selectionKey);

            NativeCoverArt.Result cached = ICON_CACHE.get(selectionKey);
            if (game.isFolder()) {
                bindFolderArt(holder.imageView, isGridCard);
            }
            else if (hideCovers) {
                bindArt(holder.imageView, null, isGridCard);
            }
            else if (cached != null) {
                bindArt(holder.imageView, cached, isGridCard);
            }
            else {
                bindArt(holder.imageView, null, isGridCard);
                boolean knownMissing;
                synchronized (MISSING_ICONS) { knownMissing = MISSING_ICONS.contains(selectionKey); }
                if (!knownMissing) {
                    boolean alreadyLoading = inFlightIcons.containsKey(selectionKey);
                    inFlightIcons.put(selectionKey, holder.imageView);
                    if (!alreadyLoading) {
                        final Context context = holder.imageView.getContext().getApplicationContext();
                        iconLoader.execute(() -> {
                            NativeCoverArt.Result art = game.getCoverArt(context);
                            holder.imageView.post(() -> {
                                ImageView target = inFlightIcons.remove(selectionKey);
                                if (art == null || art.bitmap == null) {
                                    synchronized (MISSING_ICONS) { MISSING_ICONS.add(selectionKey); }
                                    return;
                                }
                                ICON_CACHE.put(selectionKey, art);
                                if (target != null && selectionKey.equals(target.getTag())) {
                                    bindArt(target, hideCovers ? null : art, isGridCard);
                                }
                            });
                        });
                    }
                }
            }

            holder.title.setText(game.getName());
            String subtitle = game.getEngineTitle();
            String badge = "";
            if (game.isWine()) {
                // Wine shortcuts show their container's Wine version and the container instead of an engine.
                String containerName = game.getContainerName();
                String wineVersion = game.getWineVersion();
                if (isGridCard) {
                    subtitle = wineVersion;
                    badge = containerName;
                }
                else {
                    subtitle = !wineVersion.isEmpty() ? wineVersion + " · " + containerName : containerName;
                }
            }
            holder.subtitle.setText(subtitle);
            holder.subtitle.setVisibility(subtitle.isEmpty() ? View.GONE : View.VISIBLE);
            if (holder.bottomBadge != null) {
                holder.bottomBadge.setText(badge);
                holder.bottomBadge.setVisibility(badge.isEmpty() ? View.GONE : View.VISIBLE);
            }
            if (holder.missingBadge != null) {
                holder.missingBadge.setVisibility(game.exists() ? View.GONE : View.VISIBLE);
            }
            if (holder.runButton != null) {
                holder.runButton.setImageResource(game.isFolder() ? R.drawable.icon_open : R.drawable.icon_run);
                holder.runButton.setOnClickListener((v) -> {
                    int pos = holder.getBindingAdapterPosition();
                    if (pos != RecyclerView.NO_POSITION) runGame(data.get(pos));
                });
            }

            holder.menuButton.setOnClickListener((v) -> {
                int pos = holder.getBindingAdapterPosition();
                if (pos != RecyclerView.NO_POSITION) showListItemMenu(v, data.get(pos));
            });

            if (holder.checkView != null) {
                holder.checkView.setOnClickListener((v) -> {
                    int pos = holder.getBindingAdapterPosition();
                    if (pos != RecyclerView.NO_POSITION) toggleSelection(pos, data.get(pos));
                });
            }

            View selectTarget = holder.footerArea != null ? holder.footerArea : holder.title;
            if (selectTarget != null) {
                selectTarget.setOnClickListener((v) -> {
                    int pos = holder.getBindingAdapterPosition();
                    if (pos != RecyclerView.NO_POSITION) toggleSelection(pos, data.get(pos));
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
                    if (!selectedIds.isEmpty()) toggleSelection(pos, data.get(pos));
                    else runGame(data.get(pos));
                });
                launchTarget.setOnLongClickListener((v) -> {
                    int pos = holder.getBindingAdapterPosition();
                    if (pos != RecyclerView.NO_POSITION) toggleSelection(pos, data.get(pos));
                    return true;
                });
            }

            if (holder.cardView != null) {
                holder.cardView.setActivated(selectionKey.equals(lastPlayedKey));
                holder.cardView.setOnFocusChangeListener((v, hasFocus) -> {
                    if (hasFocus) {
                        int pos = holder.getBindingAdapterPosition();
                        if (pos != RecyclerView.NO_POSITION && pos < data.size()) {
                            markLastPlayedGame(data.get(pos), false);
                        }
                    }
                });
                holder.cardView.setOnClickListener((v) -> {
                    int pos = holder.getBindingAdapterPosition();
                    if (pos == RecyclerView.NO_POSITION) return;
                    if (!selectedIds.isEmpty()) toggleSelection(pos, data.get(pos));
                    else runGame(data.get(pos));
                });
                holder.cardView.setOnLongClickListener((v) -> {
                    int pos = holder.getBindingAdapterPosition();
                    if (pos != RecyclerView.NO_POSITION) showListItemMenu(holder.menuButton, data.get(pos));
                    return true;
                });
            }

            bindSelectionState(holder, selectionKey, isGridCard);
        }

        @Override
        public int getItemCount() {
            return data.size();
        }
    }

    /** Toggles selection on the game item containing the currently focused view (e.g. gamepad X button). */
    public boolean toggleSelectionForView(View focused) {
        if (recyclerView == null || focused == null) return false;
        RecyclerView.ViewHolder vh = recyclerView.findContainingViewHolder(focused);
        if (vh == null) return false;
        int pos = vh.getBindingAdapterPosition();
        if (pos == RecyclerView.NO_POSITION || pos >= games.size()) return false;
        toggleSelection(pos, games.get(pos));
        return true;
    }
}
