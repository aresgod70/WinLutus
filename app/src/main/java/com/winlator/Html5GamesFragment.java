package com.winlator;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.drawable.DrawableCompat;
import androidx.fragment.app.FragmentActivity;
import androidx.recyclerview.widget.RecyclerView;

import com.winlator.contentdialog.ContentDialog;
import com.winlator.core.AppUtils;
import com.winlator.core.EvbUnpacker;
import com.winlator.core.FileUtils;
import com.winlator.core.NativeCoverArt;
import com.winlator.core.UnitUtils;
import com.winlator.html5.Html5Game;
import com.winlator.html5.Html5GameActivity;
import com.winlator.html5.Html5GameScanner;
import com.winlator.krkr2.KrkrGame;
import com.winlator.krkr2.KrkrGameActivity;
import com.winlator.krkr2.KrkrGameScanner;
import com.winlator.krkr2.KrkrPatchDialog;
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

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Unified Native Games tab: runs both HTML5/NW.js/Electron/RPG Maker MV & MZ games
 * (in :html5) and RPG Maker XP / VX / VX Ace games natively via mkxp-z (in :mkxp),
 * without Wine containers.
 */
public class Html5GamesFragment extends BaseFileManagerFragment<Html5GamesFragment.NativeGameEntry> {
    private static final String PAYLOAD_SELECTION = "selection";
    private static final int REQUEST_MKXP_GAME = 201;
    /** Process-wide cover/icon cache so scrolling and switching tabs never flash back to the default icon. */
    private static final LruCache<String, NativeCoverArt.Result> ICON_CACHE = new LruCache<>(128);
    private static final HashSet<String> MISSING_ICONS = new HashSet<>();

    private final ExecutorService iconLoader = Executors.newFixedThreadPool(2);
    /** ids of the selected games (prefixed by runtime so HTML5 and mkxp ids never collide) */
    private final HashSet<String> selectedIds = new HashSet<>();
    private List<NativeGameEntry> allGames = new ArrayList<>();
    private List<NativeGameEntry> games = new ArrayList<>();
    private View selectionOptions;
    private View llFilter;
    private EditText etFilter;
    private String filterText = "";
    private String selectedEngineFilter = "";
    private boolean showMissing = true;

    public static class NativeGameEntry {
        final Html5Game html5Game;
        final MkxpGame mkxpGame;
        final KrkrGame krkrGame;
        final ExternalRuntimeGame externalGame;

        NativeGameEntry(Html5Game html5Game) {
            this.html5Game = html5Game;
            this.mkxpGame = null;
            this.krkrGame = null;
            this.externalGame = null;
        }

        NativeGameEntry(MkxpGame mkxpGame) {
            this.html5Game = null;
            this.mkxpGame = mkxpGame;
            this.krkrGame = null;
            this.externalGame = null;
        }

        NativeGameEntry(KrkrGame krkrGame) {
            this.html5Game = null;
            this.mkxpGame = null;
            this.krkrGame = krkrGame;
            this.externalGame = null;
        }

        NativeGameEntry(ExternalRuntimeGame externalGame) {
            this.html5Game = null;
            this.mkxpGame = null;
            this.krkrGame = null;
            this.externalGame = externalGame;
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
            if (isMkxp()) return "mkxp:" + mkxpGame.id;
            if (isKrkr()) return "krkr2:" + krkrGame.id;
            if (isExternal()) return "ext:" + externalGame.id;
            return "html5:" + html5Game.id;
        }

        String getName() {
            if (isMkxp()) return mkxpGame.name;
            if (isKrkr()) return krkrGame.name;
            if (isExternal()) return externalGame.name;
            return html5Game.name;
        }

        String getEngineTitle() {
            if (isMkxp()) return mkxpGame.engine.title;
            if (isKrkr()) return KrkrGame.ENGINE_TITLE;
            if (isExternal()) return externalGame.getDisplayEngineTitle();
            return html5Game.engine.title;
        }

        String getEngineFilterKey() {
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
            if (isMkxp()) return mkxpGame.exists();
            if (isKrkr()) return krkrGame.exists();
            if (isExternal()) return externalGame.exists();
            return html5Game.exists();
        }

        String getId() {
            if (isMkxp()) return mkxpGame.id;
            if (isKrkr()) return krkrGame.id;
            if (isExternal()) return externalGame.id;
            return html5Game.id;
        }

        File getGamesDir(Context context) {
            if (isMkxp()) return MkxpGame.getGamesDir(context);
            if (isKrkr()) return KrkrGame.getGamesDir(context);
            if (isExternal()) return ExternalRuntimeGame.getGamesDir(context);
            return Html5Game.getGamesDir(context);
        }

        boolean hasCustomCover(Context context) {
            return NativeCoverArt.hasCustomCover(getGamesDir(context), getId());
        }

        NativeCoverArt.Result getCoverArt(Context context) {
            if (isMkxp()) return NativeCoverArt.loadForMkxp(context, mkxpGame);
            if (isKrkr()) return NativeCoverArt.loadForKrkr(context, krkrGame);
            if (isExternal()) return NativeCoverArt.loadForExternal(context, externalGame);
            return NativeCoverArt.loadForHtml5(context, html5Game);
        }

        void remove(Context context) {
            String key = getSelectionKey();
            ICON_CACHE.remove(key);
            synchronized (MISSING_ICONS) { MISSING_ICONS.remove(key); }
            if (isMkxp()) mkxpGame.remove(context);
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
    public void onDestroy() {
        super.onDestroy();
        iconLoader.shutdownNow();
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        viewStyle = ViewStyle.valueOf(preferences.getString("html5_games_view_style", "GRID"));
        selectedEngineFilter = preferences.getString("html5_games_engine_filter", "");
        showMissing = preferences.getBoolean("html5_games_show_missing", true);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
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
        View exportAll = view.findViewById(R.id.BTExportAll);
        if (exportAll != null) exportAll.setVisibility(View.GONE);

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

    @Override
    public void refreshContent() {
        super.refreshContent();
        Context context = getContext();
        ArrayList<NativeGameEntry> merged = new ArrayList<>();
        for (Html5Game game : Html5Game.loadAll(context)) {
            merged.add(new NativeGameEntry(game));
        }
        for (MkxpGame game : MkxpGame.loadAll(context)) {
            merged.add(new NativeGameEntry(game));
        }
        for (KrkrGame game : KrkrGame.loadAll(context)) {
            merged.add(new NativeGameEntry(game));
        }
        for (ExternalRuntimeGame game : ExternalRuntimeGame.loadAll(context)) {
            merged.add(new NativeGameEntry(game));
        }
        merged.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        allGames = merged;

        HashSet<String> keys = new HashSet<>();
        for (NativeGameEntry game : allGames) keys.add(game.getSelectionKey());
        selectedIds.retainAll(keys);

        int pad = viewStyle == ViewStyle.GRID ? (int) UnitUtils.dpToPx(8) : 0;
        int bottomPad = (int) UnitUtils.dpToPx(100);
        recyclerView.setPadding(pad, pad, pad, bottomPad);
        recyclerView.setClipToPadding(false);
        applyFilter();
    }

    private void applyFilter() {
        if (filterText.isEmpty() && selectedEngineFilter.isEmpty() && showMissing) {
            games = new ArrayList<>(allGames);
        }
        else {
            ArrayList<NativeGameEntry> filtered = new ArrayList<>();
            for (NativeGameEntry game : allGames) {
                if (!showMissing && !game.exists()) continue;
                if (!selectedEngineFilter.isEmpty() && !selectedEngineFilter.equals(game.getEngineFilterKey())) continue;
                if (filterText.isEmpty()) {
                    filtered.add(game);
                    continue;
                }
                String name = game.getName() != null ? game.getName().toLowerCase(Locale.ENGLISH) : "";
                String engine = game.getEngineTitle() != null ? game.getEngineTitle().toLowerCase(Locale.ENGLISH) : "";
                if (name.contains(filterText) || engine.contains(filterText)) {
                    filtered.add(game);
                }
            }
            games = filtered;
        }

        if (recyclerView != null) {
            recyclerView.setAdapter(new GamesAdapter(games));
        }
        updateSelectionBar();
        if (emptyTextView != null) {
            emptyTextView.setText(allGames.isEmpty() ? R.string.html5_no_games : R.string.no_items_to_display);
            emptyTextView.setVisibility(games.isEmpty() ? View.VISIBLE : View.GONE);
        }
        setTitleWithBadge(getHomeTitle(), games.size());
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
    public void onCreateOptionsMenu(@NonNull Menu menu, @NonNull MenuInflater menuInflater) {
        menuInflater.inflate(R.menu.html5_games_menu, menu);
        MenuItem filterItem = menu.findItem(R.id.menu_item_filter);
        if (filterItem != null && filterItem.getIcon() != null) {
            Drawable icon = DrawableCompat.wrap(filterItem.getIcon().mutate());
            DrawableCompat.setTint(icon, Color.WHITE);
            filterItem.setIcon(icon);
        }
        updateViewStyleMenuTitle(menu.findItem(R.id.menu_item_view_style));
        updateEngineFilterMenuTitle(menu.findItem(R.id.menu_item_filter_engine));
        updateShowMissingMenuTitle(menu.findItem(R.id.menu_item_show_missing));
    }

    private void updateViewStyleMenuTitle(MenuItem menuItem) {
        if (menuItem == null) return;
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
        menuItem.setTitle(showMissing ? R.string.native_games_hide_missing : R.string.native_games_show_missing);
    }

    private void showEngineFilterDialog(final MenuItem menuItem) {
        final Context context = getContext();
        if (context == null) return;

        TreeMap<String, Integer> counts = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (NativeGameEntry game : allGames) {
            if (!showMissing && !game.exists()) continue;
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
        dialog.setOnConfirmCallback(() -> {
            int pos = listView.getCheckedItemPosition();
            if (pos >= 0 && pos < keys.size()) {
                selectedEngineFilter = keys.get(pos);
                preferences.edit().putString("html5_games_engine_filter", selectedEngineFilter).apply();
                updateEngineFilterMenuTitle(menuItem);
                applyFilter();
            }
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
            showMissing = !showMissing;
            preferences.edit().putBoolean("html5_games_show_missing", showMissing).apply();
            updateShowMissingMenuTitle(menuItem);
            applyFilter();
            return true;
        }
        else if (itemId == R.id.menu_item_add_html5_games) {
            pickFolderToScan();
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
        String path = FileUtils.getFilePathFromUri(uri);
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
                    candidates.add(new ScanCandidate(c));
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
                    candidates.add(new ScanCandidate(c));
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
            HashSet<String> skipForEvb = new HashSet<>(detectedDirs);
            skipForEvb.addAll(existingDirs);
            for (EvbUnpacker.Candidate c : EvbUnpacker.scan(root, skipForEvb)) {
                String dirKey = canonicalPath(c.gameDir);
                if (!isGameDirAlreadyAdded(c.gameDir, existingDirs) && detectedDirs.add(dirKey)) {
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
            if (!candidate.isAlreadyAdded() && !isGameDirAlreadyAdded(candidate.getGameDir(), existingDirs)) {
                newGames.add(candidate);
            }
        }

        if (newGames.isEmpty()) {
            AppUtils.showToast(context, candidates.isEmpty() ? R.string.html5_no_games_found : R.string.html5_games_already_added);
            return;
        }

        String[] labels = new String[newGames.size()];
        for (int i = 0; i < labels.length; i++) {
            ScanCandidate candidate = newGames.get(i);
            labels[i] = candidate.getName() + "  (" + candidate.getEngineTitle() + ")";
        }

        ContentDialog dialog = new ContentDialog(context);
        dialog.setTitle(getString(R.string.html5_games_found) + " (" + newGames.size() + ")");
        final ListView listView = dialog.findViewById(R.id.ListView);
        listView.getLayoutParams().width = AppUtils.getPreferredDialogWidth(context);
        listView.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        listView.setAdapter(new ArrayAdapter<>(context, R.layout.simple_list_item_multiple_choice, labels));
        for (int i = 0; i < labels.length; i++) listView.setItemChecked(i, true);
        listView.setVisibility(View.VISIBLE);

        Button btConfirm = dialog.findViewById(R.id.BTConfirm);
        btConfirm.setText(R.string.add);
        dialog.setOnConfirmCallback(() -> {
            int added = 0;
            ArrayList<EvbUnpacker.Candidate> evbToExtract = new ArrayList<>();
            for (int i = 0; i < newGames.size(); i++) {
                if (!listView.isItemChecked(i)) continue;
                ScanCandidate item = newGames.get(i);
                if (isGameDirAlreadyAdded(item.getGameDir(), existingDirs)) continue;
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
                    EvbUnpacker.extractAll(evb.evbFiles, evb.gameDir, (extracted, total, bytesDone, totalBytes) -> {
                        int percent = totalBytes > 0 ? (int) (bytesDone * 100L / totalBytes) : (total > 0 ? extracted * 100 / total : 0);
                        if (percent != lastPercent[0]) {
                            lastPercent[0] = percent;
                            final String msg = evb.name + " (" + percent + "%)";
                            activity.runOnUiThread(() -> preloaderDialog.setMessage(msg));
                        }
                    });

                    boolean gameAdded = false;
                    Html5GameScanner.Candidate html5 = Html5GameScanner.detect(evb.gameDir, existingHtml5);
                    if (html5 != null && !html5.alreadyAdded) {
                        Html5Game.create(html5).save(activity);
                        existingHtml5.add(Html5Game.makeKey(html5.gameDir, html5.archive, html5.entry));
                        added++;
                        gameAdded = true;
                    }
                    else {
                        MkxpGameScanner.Candidate mkxp = MkxpGameScanner.detect(evb.gameDir, existingMkxp);
                        if (mkxp != null && !mkxp.alreadyAdded) {
                            MkxpGame.create(mkxp).save(activity);
                            existingMkxp.add(MkxpGame.makeKey(mkxp.gameDir));
                            added++;
                            gameAdded = true;
                        }
                        else {
                            KrkrGameScanner.Candidate krkr = KrkrGameScanner.detect(evb.gameDir, existingKrkr);
                            if (krkr != null && !krkr.alreadyAdded) {
                                KrkrGame.create(krkr).save(activity);
                                existingKrkr.add(KrkrGame.makeKey(krkr.gameDir, krkr.entry));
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
                                    if (!dst.exists()) src.renameTo(dst);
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

    private void runGame(NativeGameEntry game) {
        if (!game.exists()) {
            AppUtils.showToast(getContext(), R.string.html5_game_not_found);
            return;
        }
        if (game.isMkxp()) {
            startActivityForResult(MkxpGameActivity.createIntent(getContext(), game.mkxpGame), REQUEST_MKXP_GAME);
        }
        else if (game.isKrkr()) {
            KrkrGameActivity.start(getContext(), game.krkrGame);
        }
        else if (game.isExternal()) {
            ExternalRuntimeLauncher.launch(getContext(), game.externalGame);
        }
        else {
            Html5GameActivity.start(getContext(), game.html5Game);
        }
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
        final Context context = getContext();
        PopupMenu listItemMenu = new PopupMenu(context, anchorView);
        Menu menu = listItemMenu.getMenu();
        menu.add(0, 1, 0, R.string.run);
        menu.add(0, 8, 0, R.string.native_game_select);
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
                KrkrPatchDialog.show(getActivity(), game.krkrGame);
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
                boolean saved = NativeCoverArt.saveCustomCover(appContext, game.getGamesDir(appContext), game.getId(), uri);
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
        NativeCoverArt.clearCustomCover(game.getGamesDir(context), game.getId());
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
            getString(R.string.krkr_show_fps),
            getString(R.string.krkr_force_default_font)
        };
        final boolean[] checked = {
            game.virtualMouse,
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
            game.showFps = listView.isItemChecked(1);
            game.forceDefaultFont = listView.isItemChecked(2);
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
            getString(R.string.html5_fullscreen),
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

    @Override
    protected String getHomeTitle() {
        return getString(R.string.html5_games);
    }

    private class GamesAdapter extends RecyclerView.Adapter<GamesAdapter.ViewHolder> {
        private final List<NativeGameEntry> data;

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
                runButton = view.findViewById(R.id.BTRun);
                menuButton = view.findViewById(R.id.BTMenu);
                item = view.findViewById(R.id.item_select);
            }
        }

        GamesAdapter(List<NativeGameEntry> data) {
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
                boolean darkMode = preferences.getInt("app_theme", SettingsFragment.APP_THEME_DARK) == SettingsFragment.APP_THEME_DARK;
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
            if (cached != null) {
                bindArt(holder.imageView, cached, isGridCard);
            }
            else {
                bindArt(holder.imageView, null, isGridCard);
                boolean knownMissing;
                synchronized (MISSING_ICONS) { knownMissing = MISSING_ICONS.contains(selectionKey); }
                if (!knownMissing) {
                    final Context context = holder.imageView.getContext().getApplicationContext();
                    iconLoader.execute(() -> {
                        NativeCoverArt.Result art = game.getCoverArt(context);
                        if (art == null || art.bitmap == null) {
                            synchronized (MISSING_ICONS) { MISSING_ICONS.add(selectionKey); }
                            return;
                        }
                        ICON_CACHE.put(selectionKey, art);
                        holder.imageView.post(() -> {
                            if (selectionKey.equals(holder.imageView.getTag())) {
                                bindArt(holder.imageView, art, isGridCard);
                            }
                        });
                    });
                }
            }

            holder.title.setText(game.getName());
            holder.subtitle.setText(game.getEngineTitle());
            holder.subtitle.setVisibility(View.VISIBLE);
            if (holder.missingBadge != null) {
                holder.missingBadge.setVisibility(game.exists() ? View.GONE : View.VISIBLE);
            }
            if (holder.runButton != null) {
                holder.runButton.setImageResource(R.drawable.icon_run);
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
                holder.cardView.setOnClickListener((v) -> {
                    int pos = holder.getBindingAdapterPosition();
                    if (pos != RecyclerView.NO_POSITION) toggleSelection(pos, data.get(pos));
                });
            }

            bindSelectionState(holder, selectionKey, isGridCard);
        }

        @Override
        public int getItemCount() {
            return data.size();
        }
    }
}
