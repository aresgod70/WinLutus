package com.winlator.contentdialog;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.WindowManager;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.winlator.R;
import com.winlator.core.StringUtils;
import com.winlator.services.FileTransferService;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Progress of a File Manager transfer: percent, from/to, bytes, speed, items and elapsed time, with Hide and
 * Cancel. Hidden, it goes on in the bottom bar and the notification (FileTransferService keeps the app alive).
 * Every method may be called from any thread.
 */
public class TransferProgressDialog {
    private final Activity activity;
    private final Context appContext;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private View bar;
    private Dialog dialog;
    private Runnable onCancel;
    private final ArrayList<Runnable> onFinished = new ArrayList<>();
    private boolean active;
    private boolean hidden;
    private String title = "";
    private String from = "";
    private String to = "";
    private long done = -1;
    private long total;
    private int percent;
    private long filesDone;
    private long filesTotal;
    private long startTime;
    private long windowTime;
    private long windowBytes;
    private double speed;
    private long lastNotify;
    private boolean serviceStarted;
    private final Runnable startServiceRunnable;

    /** bar: the File Manager's bottom transfer bar (LLTransferBar), shown while the dialog is hidden. */
    public TransferProgressDialog(Activity activity, View bar) {
        this.activity = activity;
        this.appContext = activity.getApplicationContext();
        this.bar = bar;
        this.startServiceRunnable = () -> {
            if (active && !serviceStarted) {
                serviceStarted = true;
                FileTransferService.start(appContext, title);
            }
        };
        if (bar != null) bar.setOnClickListener((v) -> show());
    }

    /** A new File Manager view takes over a running transfer. */
    public void setBar(View bar) {
        handler.post(() -> {
            if (this.bar != null && this.bar != bar) this.bar.setVisibility(View.GONE);
            this.bar = bar;
            if (bar != null) bar.setOnClickListener((v) -> show());
            refresh();
        });
    }

    /** Runs once when the current transfer ends (main thread). */
    public void addOnFinished(Runnable runnable) {
        handler.post(() -> {
            if (active) onFinished.add(runnable);
            else runnable.run();
        });
    }

    public Activity getActivity() {
        return activity;
    }

    public boolean isActive() {
        return active;
    }

    public void start(String title, Runnable onCancel) {
        handler.post(() -> {
            this.title = title;
            this.onCancel = onCancel;
            from = to = "";
            done = -1;
            total = 0;
            percent = 0;
            filesDone = filesTotal = 0;
            speed = 0;
            startTime = windowTime = SystemClock.elapsedRealtime();
            windowBytes = 0;
            lastNotify = 0;
            active = true;
            hidden = false;
            serviceStarted = false;
            handler.removeCallbacks(startServiceRunnable);
            handler.postDelayed(startServiceRunnable, 500);
            show();
            handler.postDelayed(ticker, 1000);
        });
    }

    public void setPaths(String from, String to) {
        handler.post(() -> {
            this.from = from != null ? from : "";
            this.to = to != null ? to : "";
            refresh();
        });
    }

    /** done: files finished so far, of total. */
    public void setFiles(long done, long total) {
        handler.post(() -> {
            filesDone = Math.min(done, total);
            filesTotal = total;
            refresh();
        });
    }

    /** Bytes of the current part; a smaller value than before (next file) restarts the speed window. */
    public void setBytes(long done, long total) {
        handler.post(() -> {
            long now = SystemClock.elapsedRealtime();
            if (done < this.done || total != this.total) {
                windowTime = now;
                windowBytes = done;
            }
            else if (now - windowTime >= 1000) {
                double current = (done - windowBytes) * 1000.0 / (now - windowTime);
                speed = speed > 0 ? speed * 0.6 + current * 0.4 : current;
                windowTime = now;
                windowBytes = done;
            }
            this.done = done;
            this.total = total;
            percent = total > 0 ? (int)Math.min(10000, done * 10000 / total) : 0;
            refresh();
        });
    }

    /** For work without byte counts (7-Zip): 0..100. */
    public void setPercent(int value) {
        handler.post(() -> {
            done = -1;
            percent = Math.max(0, Math.min(100, value)) * 100;
            refresh();
        });
    }

    public void finish() {
        handler.post(() -> {
            if (!active) return;
            active = false;
            handler.removeCallbacks(startServiceRunnable);
            handler.removeCallbacks(ticker);
            if (dialog != null) {
                try {
                    dialog.dismiss();
                }
                catch (RuntimeException e) {}
            }
            if (bar != null) bar.setVisibility(View.GONE);
            if (serviceStarted) {
                serviceStarted = false;
                FileTransferService.stop(appContext);
            }
            ArrayList<Runnable> callbacks = new ArrayList<>(onFinished);
            onFinished.clear();
            for (Runnable callback : callbacks) callback.run();
        });
    }

    /** Brings the dialog back after Hide. */
    public void show() {
        handler.post(() -> {
            if (!active || activity.isFinishing()) return;
            hidden = false;
            if (dialog == null) create();
            if (bar != null) bar.setVisibility(View.GONE);
            refresh();
            try {
                dialog.show();
            }
            catch (RuntimeException e) {}
        });
    }

    private void hide() {
        hidden = true;
        if (dialog != null) dialog.dismiss();
        refresh();
    }

    private void create() {
        dialog = new Dialog(activity, R.style.ContentDialog);
        dialog.setContentView(R.layout.files_transfer_dialog);
        dialog.setCanceledOnTouchOutside(false);
        // Back hides it; the transfer goes on.
        dialog.setOnCancelListener((d) -> hide());
        if (dialog.getWindow() != null) {
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            // Phone width less a margin, at most 360dp.
            DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
            int width = Math.min(metrics.widthPixels - (int)(32 * metrics.density), (int)(360 * metrics.density));
            dialog.getWindow().setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
        }
        dialog.findViewById(R.id.BTHide).setOnClickListener((v) -> hide());
        dialog.findViewById(R.id.BTCancel).setOnClickListener((v) -> {
            Runnable cancel = onCancel;
            onCancel = null;
            if (cancel != null) cancel.run();
            ((TextView)dialog.findViewById(R.id.TVTitle)).setText(R.string.files_canceling);
        });
    }

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!active) return;
            refresh();
            handler.postDelayed(this, 1000);
        }
    };

    private String elapsed() {
        long seconds = (SystemClock.elapsedRealtime() - startTime) / 1000;
        return String.format(Locale.US, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
    }

    private String percentText() {
        return String.format(Locale.getDefault(), "%.2f%%", percent / 100.0);
    }

    private void refresh() {
        if (!active) return;
        String bytesText = done >= 0 ? StringUtils.formatBytes(done) + " / " + StringUtils.formatBytes(total) : "";
        String speedText = done >= 0 && speed > 0 ? StringUtils.formatBytes((long)speed) + "/s" : "";
        String itemsText = filesTotal > 1 ? activity.getString(R.string.files_transfer_items, filesDone, filesTotal) : "";
        String pendingText = filesTotal > 1 ? activity.getString(R.string.files_transfer_pending, filesTotal - filesDone) : "";

        if (dialog != null && dialog.isShowing()) {
            ((TextView)dialog.findViewById(R.id.TVTitle)).setText(onCancel != null ? title : activity.getString(R.string.files_canceling));
            ((TextView)dialog.findViewById(R.id.TVPercent)).setText(percentText());
            setLine(R.id.TVFrom, from.isEmpty() ? "" : activity.getString(R.string.files_transfer_from, from));
            setLine(R.id.TVTo, to.isEmpty() ? "" : activity.getString(R.string.files_transfer_to, to));
            dialog.findViewById(R.id.LLBytes).setVisibility(done >= 0 ? View.VISIBLE : View.GONE);
            ((TextView)dialog.findViewById(R.id.TVBytes)).setText(bytesText);
            ((TextView)dialog.findViewById(R.id.TVSpeed)).setText(speedText);
            ((ProgressBar)dialog.findViewById(R.id.PBProgress)).setProgress(percent);
            ((TextView)dialog.findViewById(R.id.TVItems)).setText(itemsText);
            ((TextView)dialog.findViewById(R.id.TVPending)).setText(pendingText);
            ((TextView)dialog.findViewById(R.id.TVElapsed)).setText(elapsed());
        }
        String summary = percentText() + (speedText.isEmpty() ? "" : " · " + speedText) + (itemsText.isEmpty() ? "" : " · " + itemsText);
        if (bar != null) {
            bar.setVisibility(hidden ? View.VISIBLE : View.GONE);
            ((TextView)bar.findViewById(R.id.TVTransfer)).setText(title + "  " + summary);
            ((ProgressBar)bar.findViewById(R.id.PBTransfer)).setProgress(percent);
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastNotify >= 1000) {
            lastNotify = now;
            String name = from.isEmpty() ? "" : from.substring(from.lastIndexOf('/') + 1);
            FileTransferService.update(appContext, title + (name.isEmpty() ? "" : " " + name), summary, percent);
        }
    }

    private void setLine(int id, String text) {
        TextView view = dialog.findViewById(id);
        view.setText(text);
        view.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }
}
