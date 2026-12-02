package com.winlator;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.FragmentActivity;
import androidx.recyclerview.widget.RecyclerView;

import com.winlator.contentdialog.ContentDialog;
import com.winlator.core.AppUtils;
import com.winlator.core.FileUtils;
import com.winlator.html5.Html5Game;
import com.winlator.html5.Html5GameActivity;
import com.winlator.html5.Html5GameScanner;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Games run by the HTML5 runtime (RPG Maker MV/MZ, NW.js); separate from containers and Wine. */
public class Html5GamesFragment extends BaseFileManagerFragment<Html5Game> {
    private final ExecutorService iconLoader = Executors.newSingleThreadExecutor();
    /** ids of the selected games (entries are reloaded on every refresh) */
    private final HashSet<String> selectedIds = new HashSet<>();
    private List<Html5Game> games = new ArrayList<>();
    private View selectionOptions;

    @Override
    public void onDestroy() {
        super.onDestroy();
        iconLoader.shutdownNow();
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        viewStyle = ViewStyle.valueOf(preferences.getString("html5_games_view_style", "GRID"));
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        selectionOptions = view.findViewById(R.id.LLSelectionOptions);
        View filter = view.findViewById(R.id.LLFilter);
        if (filter != null) filter.setVisibility(View.GONE);
        View exportAll = view.findViewById(R.id.BTExportAll);
        if (exportAll != null) exportAll.setVisibility(View.GONE);

        view.findViewById(R.id.BTCancelSelection).setOnClickListener((v) -> {
            selectedIds.clear();
            updateSelection();
        });

        view.findViewById(R.id.BTSelectAll).setOnClickListener((v) -> {
            boolean allSelected = true;
            for (Html5Game game : games) if (!selectedIds.contains(game.id)) allSelected = false;
            if (allSelected) {
                selectedIds.clear();
            }
            else for (Html5Game game : games) selectedIds.add(game.id);
            updateSelection();
        });

        view.findViewById(R.id.BTRemoveSelected).setOnClickListener((v) -> {
            if (selectedIds.isEmpty()) return;
            final Context context = getContext();
            ContentDialog.confirm(context, R.string.html5_remove_selected_games, () -> {
                for (Html5Game game : games) {
                    if (selectedIds.contains(game.id)) game.remove(context);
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
        games = Html5Game.loadAll(getContext());
        HashSet<String> ids = new HashSet<>();
        for (Html5Game game : games) ids.add(game.id);
        selectedIds.retainAll(ids);
        recyclerView.setAdapter(new GamesAdapter(games));
        updateSelectionBar();
        emptyTextView.setText(R.string.html5_no_games);
        emptyTextView.setVisibility(games.isEmpty() ? View.VISIBLE : View.GONE);
    }

    @Override
    public void onCreateOptionsMenu(@NonNull Menu menu, @NonNull MenuInflater menuInflater) {
        menuInflater.inflate(R.menu.html5_games_menu, menu);
        refreshViewStyleMenuItem(menu.findItem(R.id.menu_item_view_style));
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem menuItem) {
        int itemId = menuItem.getItemId();
        if (itemId == R.id.menu_item_view_style) {
            setViewStyle(viewStyle == ViewStyle.GRID ? ViewStyle.LIST : ViewStyle.GRID);
            preferences.edit().putString("html5_games_view_style", viewStyle.name()).apply();
            refreshViewStyleMenuItem(menuItem);
            return true;
        }
        else if (itemId == R.id.menu_item_add_html5_games) {
            pickFolderToScan();
            return true;
        }
        return super.onOptionsItemSelected(menuItem);
    }

    private void toggleSelection(Html5Game game) {
        if (!selectedIds.remove(game.id)) selectedIds.add(game.id);
        updateSelection();
    }

    private void updateSelection() {
        RecyclerView.Adapter<?> adapter = recyclerView.getAdapter();
        if (adapter != null) adapter.notifyDataSetChanged();
        updateSelectionBar();
    }

    private void updateSelectionBar() {
        if (selectionOptions != null) selectionOptions.setVisibility(selectedIds.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void pickFolderToScan() {
        MainActivity activity = (MainActivity)getActivity();
        if (activity == null) return;
        activity.setOpenFileCallback((uri) -> {
            if (uri != null) scanFolder(uri);
        });
        activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), MainActivity.OPEN_FILE_REQUEST_CODE);
    }

    private void scanFolder(Uri uri) {
        String path = FileUtils.getFilePathFromUri(uri);
        if (path == null || path.isEmpty()) {
            AppUtils.showToast(getContext(), R.string.html5_folder_not_readable);
            return;
        }

        final File root = new File(path);
        final FragmentActivity activity = getActivity();
        final HashSet<String> existing = new HashSet<>();
        for (Html5Game game : Html5Game.loadAll(activity)) existing.add(new File(game.gameDir, game.entry).getAbsolutePath());

        preloaderDialog.show(R.string.html5_scanning);
        Executors.newSingleThreadExecutor().execute(() -> {
            List<Html5GameScanner.Candidate> candidates = Html5GameScanner.scan(root, existing);
            activity.runOnUiThread(() -> {
                preloaderDialog.close();
                showScanResults(candidates);
            });
        });
    }

    private void showScanResults(List<Html5GameScanner.Candidate> candidates) {
        final Context context = getContext();
        final ArrayList<Html5GameScanner.Candidate> newGames = new ArrayList<>();
        for (Html5GameScanner.Candidate candidate : candidates) {
            if (!candidate.alreadyAdded) newGames.add(candidate);
        }

        if (newGames.isEmpty()) {
            AppUtils.showToast(context, candidates.isEmpty() ? R.string.html5_no_games_found : R.string.html5_games_already_added);
            return;
        }

        String[] labels = new String[newGames.size()];
        final boolean[] checked = new boolean[newGames.size()];
        for (int i = 0; i < labels.length; i++) {
            Html5GameScanner.Candidate candidate = newGames.get(i);
            labels[i] = candidate.name + "  (" + candidate.engine.title + ")";
            checked[i] = true;
        }

        new AlertDialog.Builder(context)
            .setTitle(R.string.html5_games_found)
            .setMultiChoiceItems(labels, checked, (dialog, which, isChecked) -> checked[which] = isChecked)
            .setPositiveButton(R.string.add, (dialog, which) -> {
                int added = 0;
                for (int i = 0; i < checked.length; i++) {
                    if (!checked[i]) continue;
                    Html5Game.create(newGames.get(i)).save(context);
                    added++;
                }
                if (added > 0) refreshContent();
            })
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    private void runGame(Html5Game game) {
        if (!game.exists()) {
            AppUtils.showToast(getContext(), R.string.html5_game_not_found);
            return;
        }
        Html5GameActivity.start(getContext(), game);
    }

    private void showListItemMenu(View anchorView, final Html5Game game) {
        final Context context = getContext();
        PopupMenu listItemMenu = new PopupMenu(context, anchorView);
        Menu menu = listItemMenu.getMenu();
        menu.add(0, 1, 0, R.string.run);
        menu.add(0, 2, 0, R.string.html5_orientation);
        menu.add(0, 3, 0, R.string.remove);

        listItemMenu.setOnMenuItemClickListener((menuItem) -> {
            int itemId = menuItem.getItemId();
            if (itemId == 1) {
                runGame(game);
            }
            else if (itemId == 2) {
                showOrientationDialog(game);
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

    private void showOrientationDialog(final Html5Game game) {
        final String[] values = {"landscape", "portrait", "auto"};
        String[] labels = {getString(R.string.html5_landscape), getString(R.string.html5_portrait), getString(R.string.html5_auto)};
        int selected = 0;
        for (int i = 0; i < values.length; i++) if (values[i].equals(game.orientation)) selected = i;

        new AlertDialog.Builder(getContext())
            .setTitle(R.string.html5_orientation)
            .setSingleChoiceItems(labels, selected, (dialog, which) -> {
                game.orientation = values[which];
                game.save(getContext());
                dialog.dismiss();
            })
            .show();
    }

    @Override
    protected String getHomeTitle() {
        return getString(R.string.html5_games);
    }

    private class GamesAdapter extends RecyclerView.Adapter<GamesAdapter.ViewHolder> {
        private final List<Html5Game> data;

        private class ViewHolder extends RecyclerView.ViewHolder {
            private final ImageView runButton;
            private final ImageView menuButton;
            private final ImageView imageView;
            private final TextView title;
            private final TextView subtitle;
            private final TextView extra;
            private final View item;

            private ViewHolder(View view) {
                super(view);
                imageView = view.findViewById(R.id.ImageView);
                title = view.findViewById(R.id.TVTitle);
                subtitle = view.findViewById(R.id.TVSubtitle);
                extra = view.findViewById(R.id.TVWineVersion);
                runButton = view.findViewById(R.id.BTRun);
                menuButton = view.findViewById(R.id.BTMenu);
                item = view.findViewById(R.id.item_select);
            }
        }

        GamesAdapter(List<Html5Game> data) {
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
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            final Html5Game game = data.get(position);
            holder.imageView.setImageResource(R.drawable.icon_html5_game_default);
            holder.imageView.setTag(game.id);
            final Context context = holder.imageView.getContext().getApplicationContext();
            iconLoader.execute(() -> {
                Bitmap icon = game.getIcon(context);
                if (icon == null) return;
                holder.imageView.post(() -> {
                    if (game.id.equals(holder.imageView.getTag())) holder.imageView.setImageBitmap(icon);
                });
            });

            holder.title.setText(game.name);
            holder.subtitle.setText(game.exists() ? game.engine.title : getString(R.string.html5_missing));
            if (holder.extra != null) holder.extra.setText("");
            holder.runButton.setImageResource(R.drawable.icon_run);

            holder.imageView.setOnClickListener((v) -> runGame(data.get(holder.getBindingAdapterPosition())));
            holder.runButton.setOnClickListener((v) -> runGame(data.get(holder.getBindingAdapterPosition())));
            holder.menuButton.setOnClickListener((v) -> showListItemMenu(v, data.get(holder.getBindingAdapterPosition())));
            if (holder.item != null) {
                holder.item.setSelected(selectedIds.contains(game.id));
                holder.item.setOnClickListener((v) -> toggleSelection(data.get(holder.getBindingAdapterPosition())));
                holder.item.setOnLongClickListener((v) -> {
                    showListItemMenu(holder.menuButton, data.get(holder.getBindingAdapterPosition()));
                    return true;
                });
            }
        }

        @Override
        public int getItemCount() {
            return data.size();
        }
    }
}
