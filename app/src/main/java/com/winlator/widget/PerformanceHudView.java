package com.winlator.widget;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PointF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.opengl.GLES20;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.preference.PreferenceManager;

import com.winlator.core.CPUStatus;
import com.winlator.math.Mathf;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Draggable Modern Performance HUD overlay for Wine (XServerDisplayActivity).
 * Supports Modern (horizontal bar), Compact (2-line), and Classic (vertical) styles.
 */
public final class PerformanceHudView extends FrameLayout {
    public static final int STYLE_MODERN = 0;
    public static final int STYLE_COMPACT = 1;
    public static final int STYLE_CLASSIC = 2;

    public static final String PREF_ENABLED = "hud_enabled";
    public static final String PREF_STYLE = "hud_style";
    public static final String PREF_FPS = "hud_fps";
    public static final String PREF_RENDERER = "hud_renderer";
    public static final String PREF_GPU_USAGE = "hud_gpu_usage";
    public static final String PREF_GPU_NAME = "hud_gpu_name";
    public static final String PREF_CPU_USAGE = "hud_cpu_usage";
    public static final String PREF_CPU_TEMP = "hud_cpu_temp";
    public static final String PREF_RAM = "hud_ram";
    public static final String PREF_POWER = "hud_power";
    public static final String PREF_BAT_TEMP = "hud_bat_temp";
    public static final String PREF_CHARGE_STATE = "hud_charge_state";
    public static final String PREF_DUAL_CELL = "hud_dual_cell";
    public static final String PREF_SIZE = "hud_size";       // 50..150 (%)
    public static final String PREF_OPACITY = "hud_opacity"; // 10..100 (%)
    public static final String PREF_POS_X = "hud_pos_x";
    public static final String PREF_POS_Y = "hud_pos_y";

    private final SharedPreferences prefs;
    private final TextView textView;
    private final GradientDrawable bgDrawable;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ActivityManager activityManager;
    private final ActivityManager.MemoryInfo memoryInfo = new ActivityManager.MemoryInfo();
    private final BatteryManager batteryManager;

    private boolean running = false;
    private long lastFpsTime = 0;
    private int frameCount = 0;
    private float currentFps = 0f;
    private String rendererName = "Vulkan";
    private String gpuName = "";
    private long prevCpuTotal = 0;
    private long prevCpuIdle = 0;
    private int cachedCpuUsage = 0;
    private String cachedThermalPath = null;
    private boolean thermalSearched = false;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            long now = SystemClock.elapsedRealtime();
            if (lastFpsTime > 0 && now - lastFpsTime >= 1500) {
                currentFps = 0f;
                frameCount = 0;
                lastFpsTime = now;
            }
            refreshDisplay();
            handler.postDelayed(this, 1000L);
        }
    };

    public PerformanceHudView(Context context) {
        super(context);
        this.prefs = PreferenceManager.getDefaultSharedPreferences(context);
        this.activityManager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        this.batteryManager = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);

        bgDrawable = new GradientDrawable();
        bgDrawable.setColor(0xCC0D1014);
        bgDrawable.setCornerRadius(dp(10));
        bgDrawable.setStroke(dp(1), 0x44FFFFFF);
        setBackground(bgDrawable);

        textView = new TextView(context);
        textView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        textView.setTextColor(Color.WHITE);
        textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        textView.setIncludeFontPadding(false);
        int hPad = dp(10);
        int vPad = dp(6);
        textView.setPadding(hPad, vPad, hPad, vPad);
        addView(textView, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setupDrag();
        applyConfig();
    }

    private void setupDrag() {
        final PointF offset = new PointF();
        final boolean[] dragging = {false};
        setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    offset.x = event.getRawX() - getX();
                    offset.y = event.getRawY() - getY();
                    dragging[0] = true;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (dragging[0] && getParent() instanceof ViewGroup) {
                        ViewGroup parent = (ViewGroup) getParent();
                        int pad = dp(6);
                        float nx = Mathf.clamp(event.getRawX() - offset.x, pad, Math.max(pad, parent.getWidth() - pad - getWidth()));
                        float ny = Mathf.clamp(event.getRawY() - offset.y, pad, Math.max(pad, parent.getHeight() - pad - getHeight()));
                        setX(nx);
                        setY(ny);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (dragging[0]) {
                        dragging[0] = false;
                        prefs.edit().putFloat(PREF_POS_X, getX()).putFloat(PREF_POS_Y, getY()).apply();
                    }
                    return true;
            }
            return false;
        });
    }

    public void setRendererInfo(String renderer, String gpu) {
        if (renderer != null && !renderer.trim().isEmpty()) this.rendererName = renderer.trim();
        if (gpu != null && !gpu.trim().isEmpty()) this.gpuName = gpu.trim();
    }

    public void onFrame() {
        if (!running) return;
        long now = SystemClock.elapsedRealtime();
        frameCount++;
        if (lastFpsTime == 0) {
            lastFpsTime = now;
        } else if (now - lastFpsTime >= 500) {
            currentFps = (frameCount * 1000f) / (now - lastFpsTime);
            frameCount = 0;
            lastFpsTime = now;
        }
    }

    public void resetFps() {
        frameCount = 0;
        currentFps = 0f;
        lastFpsTime = SystemClock.elapsedRealtime();
    }

    public void applyConfig() {
        boolean enabled = prefs.getBoolean(PREF_ENABLED, false);
        int sizePct = prefs.getInt(PREF_SIZE, 100);
        int opacityPct = prefs.getInt(PREF_OPACITY, 85);

        float sp = 12f * (Math.max(50, Math.min(160, sizePct)) / 100f);
        textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);

        int bgAlpha = Math.round(Math.max(10, Math.min(100, opacityPct)) * 2.3f);
        bgDrawable.setColor(Color.argb(Math.min(245, bgAlpha), 13, 16, 20));

        if (enabled) {
            setVisibility(VISIBLE);
            bringToFront();
            if (prefs.contains(PREF_POS_X) && prefs.contains(PREF_POS_Y)) {
                post(() -> {
                    if (getParent() instanceof ViewGroup) {
                        ViewGroup p = (ViewGroup) getParent();
                        float px = prefs.getFloat(PREF_POS_X, dp(16));
                        float py = prefs.getFloat(PREF_POS_Y, dp(16));
                        if (p.getWidth() > 0 && p.getHeight() > 0) {
                            setX(Mathf.clamp(px, dp(4), Math.max(dp(4), p.getWidth() - dp(4) - getWidth())));
                            setY(Mathf.clamp(py, dp(4), Math.max(dp(4), p.getHeight() - dp(4) - getHeight())));
                        }
                    }
                });
            }
            if (!running) {
                running = true;
                resetFps();
                handler.removeCallbacks(pollTask);
                handler.post(pollTask);
            } else {
                refreshDisplay();
            }
        } else {
            running = false;
            handler.removeCallbacks(pollTask);
            setVisibility(GONE);
        }
    }

    public void resetDefaults() {
        prefs.edit()
            .putInt(PREF_STYLE, STYLE_MODERN)
            .putBoolean(PREF_FPS, true)
            .putBoolean(PREF_RENDERER, true)
            .putBoolean(PREF_GPU_USAGE, true)
            .putBoolean(PREF_GPU_NAME, true)
            .putBoolean(PREF_CPU_USAGE, true)
            .putBoolean(PREF_CPU_TEMP, true)
            .putBoolean(PREF_RAM, true)
            .putBoolean(PREF_POWER, true)
            .putBoolean(PREF_BAT_TEMP, true)
            .putBoolean(PREF_CHARGE_STATE, false)
            .putBoolean(PREF_DUAL_CELL, false)
            .putInt(PREF_SIZE, 100)
            .putInt(PREF_OPACITY, 85)
            .remove(PREF_POS_X)
            .remove(PREF_POS_Y)
            .apply();
        setX(dp(16));
        setY(dp(16));
        applyConfig();
    }

    public void release() {
        running = false;
        handler.removeCallbacks(pollTask);
    }

    private void refreshDisplay() {
        int style = prefs.getInt(PREF_STYLE, STYLE_MODERN);
        boolean showRenderer = prefs.getBoolean(PREF_RENDERER, true);
        boolean showGpuName = prefs.getBoolean(PREF_GPU_NAME, true);
        boolean showGpuUsage = prefs.getBoolean(PREF_GPU_USAGE, true);
        boolean showCpuUsage = prefs.getBoolean(PREF_CPU_USAGE, true);
        boolean showCpuTemp = prefs.getBoolean(PREF_CPU_TEMP, true);
        boolean showRam = prefs.getBoolean(PREF_RAM, true);
        boolean showPower = prefs.getBoolean(PREF_POWER, true);
        boolean showBatTemp = prefs.getBoolean(PREF_BAT_TEMP, true);
        boolean showCharge = prefs.getBoolean(PREF_CHARGE_STATE, false);
        boolean showFps = prefs.getBoolean(PREF_FPS, true);
        boolean dualCell = prefs.getBoolean(PREF_DUAL_CELL, false);

        List<SpannableStringBuilder> segments = new ArrayList<>();

        if (showRenderer) {
            segments.add(colored(rendererName, 0xFFF5D547));
        }

        if (showGpuName) {
            String g = resolveGpuName();
            if (!g.isEmpty()) segments.add(colored(g, 0xFF9CC2FF));
        }

        if (showGpuUsage) {
            int gpuPct = readGpuUsage();
            SpannableStringBuilder s = new SpannableStringBuilder();
            appendColored(s, "GPU ", 0xFFC678DD);
            appendColored(s, gpuPct + "%", Color.WHITE);
            segments.add(s);
        }

        if (showCpuUsage || showCpuTemp) {
            SpannableStringBuilder s = new SpannableStringBuilder();
            appendColored(s, "CPU", 0xFF56B6C2);
            if (showCpuUsage) {
                appendColored(s, " " + readCpuUsage() + "%", Color.WHITE);
            }
            if (showCpuTemp) {
                int cTemp = readCpuTempC();
                if (cTemp > 0) appendColored(s, " " + cTemp + "°C", Color.WHITE);
            }
            segments.add(s);
        }

        if (showRam && activityManager != null) {
            activityManager.getMemoryInfo(memoryInfo);
            long usedBytes = Math.max(0L, memoryInfo.totalMem - memoryInfo.availMem);
            long usedMb = usedBytes / (1024L * 1024L);
            int ramPct = memoryInfo.totalMem > 0
                ? (int) Math.round((usedBytes * 100.0) / memoryInfo.totalMem)
                : 0;
            SpannableStringBuilder s = new SpannableStringBuilder();
            appendColored(s, "RAM ", 0xFF98C379);
            appendColored(s, ramPct + "% (" + usedMb + "MB)", Color.WHITE);
            segments.add(s);
        }

        Intent batIntent = (showPower || showBatTemp || showCharge)
            ? getContext().registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            : null;

        if (showPower) {
            float watts = readPowerWatts(batIntent, dualCell);
            SpannableStringBuilder s = new SpannableStringBuilder();
            appendColored(s, "PWR ", 0xFFE5A04B);
            appendColored(s, String.format(Locale.ENGLISH, "%.1fW", watts), Color.WHITE);
            segments.add(s);
        }

        if (showBatTemp || showCharge) {
            SpannableStringBuilder s = new SpannableStringBuilder();
            appendColored(s, "BAT", 0xFFE06C75);
            if (showBatTemp && batIntent != null) {
                int t10 = batIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
                if (t10 > 0) appendColored(s, " " + Math.round(t10 / 10f) + "°C", Color.WHITE);
            }
            if (showCharge && batIntent != null) {
                int status = batIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                int level = batIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = batIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int pct = (level >= 0 && scale > 0) ? (level * 100 / scale) : -1;
                boolean charging = (status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL);
                String chg = (pct >= 0 ? (" " + pct + "%") : "") + (charging ? " ⚡" : "");
                if (!chg.isEmpty()) appendColored(s, chg, Color.WHITE);
            }
            segments.add(s);
        }

        if (showFps) {
            SpannableStringBuilder s = new SpannableStringBuilder();
            appendColored(s, "FPS ", 0xFF98C379);
            appendColored(s, String.format(Locale.ENGLISH, "%.0f", currentFps), Color.WHITE);
            segments.add(s);
        }

        SpannableStringBuilder out = new SpannableStringBuilder();
        if (segments.isEmpty()) {
            appendColored(out, "HUD", 0xFF9AA3B2);
        } else if (style == STYLE_CLASSIC) {
            for (int i = 0; i < segments.size(); i++) {
                if (i > 0) out.append('\n');
                out.append(segments.get(i));
            }
        } else if (style == STYLE_COMPACT) {
            int split = (segments.size() + 1) / 2;
            for (int i = 0; i < segments.size(); i++) {
                if (i == split) out.append('\n');
                else if (i > 0) appendColored(out, "  |  ", 0xFF5C6472);
                out.append(segments.get(i));
            }
        } else {
            // STYLE_MODERN
            for (int i = 0; i < segments.size(); i++) {
                if (i > 0) appendColored(out, "  |  ", 0xFF5C6472);
                out.append(segments.get(i));
            }
        }

        textView.setText(out);
    }

    private String resolveGpuName() {
        if (gpuName != null && !gpuName.isEmpty()) return gpuName;
        try {
            String gl = GLES20.glGetString(GLES20.GL_RENDERER);
            if (gl != null && !gl.trim().isEmpty()) {
                gpuName = gl.trim();
                return gpuName;
            }
        } catch (Throwable ignored) {}
        return Build.HARDWARE != null ? Build.HARDWARE : "";
    }

    private int readGpuUsage() {
        String[] paths = {
            "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
            "/sys/class/kgsl/kgsl-3d0/gpubusy",
            "/sys/class/misc/mali0/device/utilisation"
        };
        for (String p : paths) {
            String line = readFirstLine(p);
            if (line == null) continue;
            line = line.trim();
            if (line.endsWith("%")) {
                try { return Math.max(0, Math.min(100, Integer.parseInt(line.replace("%", "").trim()))); }
                catch (NumberFormatException ignored) {}
            } else if (p.endsWith("gpubusy")) {
                String[] parts = line.split("\\s+");
                if (parts.length >= 2) {
                    try {
                        long busy = Long.parseLong(parts[0]);
                        long total = Long.parseLong(parts[1]);
                        if (total > 0) return (int) Math.max(0, Math.min(100, (busy * 100L) / total));
                    } catch (NumberFormatException ignored) {}
                }
            } else {
                try { return Math.max(0, Math.min(100, Integer.parseInt(line))); }
                catch (NumberFormatException ignored) {}
            }
        }
        return 0;
    }

    private int readCpuUsage() {
        String line = readFirstLine("/proc/stat");
        if (line != null && line.startsWith("cpu ")) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length >= 5) {
                try {
                    long user = Long.parseLong(parts[1]);
                    long nice = Long.parseLong(parts[2]);
                    long sys = Long.parseLong(parts[3]);
                    long idle = Long.parseLong(parts[4]);
                    long iowait = parts.length > 5 ? Long.parseLong(parts[5]) : 0;
                    long irq = parts.length > 6 ? Long.parseLong(parts[6]) : 0;
                    long softirq = parts.length > 7 ? Long.parseLong(parts[7]) : 0;
                    long total = user + nice + sys + idle + iowait + irq + softirq;
                    long idleAll = idle + iowait;
                    if (prevCpuTotal > 0 && total > prevCpuTotal) {
                        long dt = total - prevCpuTotal;
                        long di = idleAll - prevCpuIdle;
                        cachedCpuUsage = (int) Math.max(0, Math.min(100, ((dt - di) * 100L) / dt));
                    }
                    prevCpuTotal = total;
                    prevCpuIdle = idleAll;
                    return cachedCpuUsage;
                } catch (NumberFormatException ignored) {}
            }
        }
        // Fallback: estimate load from current vs max CPU clock speeds
        try {
            short[] clocks = CPUStatus.getCurrentClockSpeeds();
            if (clocks != null && clocks.length > 0) {
                long sumCur = 0;
                long sumMax = 0;
                for (int i = 0; i < clocks.length; i++) {
                    short max = CPUStatus.getMaxClockSpeed(i);
                    if (max > 0) {
                        sumCur += Math.min(clocks[i], max);
                        sumMax += max;
                    }
                }
                if (sumMax > 0) return (int) Math.max(0, Math.min(100, (sumCur * 100L) / sumMax));
            }
        } catch (Throwable ignored) {}
        return cachedCpuUsage;
    }

    private int readCpuTempC() {
        if (!thermalSearched) {
            thermalSearched = true;
            File dir = new File("/sys/class/thermal");
            File[] zones = dir.listFiles((d, name) -> name.startsWith("thermal_zone"));
            if (zones != null) {
                for (File z : zones) {
                    String type = readFirstLine(new File(z, "type").getAbsolutePath());
                    if (type == null) continue;
                    String low = type.toLowerCase(Locale.ENGLISH);
                    if (low.contains("cpu") || low.contains("tsens") || low.contains("soc") || low.contains("ap")) {
                        String temp = readFirstLine(new File(z, "temp").getAbsolutePath());
                        if (parseTempC(temp) > 0) {
                            cachedThermalPath = new File(z, "temp").getAbsolutePath();
                            break;
                        }
                    }
                }
                if (cachedThermalPath == null) {
                    for (File z : zones) {
                        String temp = readFirstLine(new File(z, "temp").getAbsolutePath());
                        if (parseTempC(temp) > 0) {
                            cachedThermalPath = new File(z, "temp").getAbsolutePath();
                            break;
                        }
                    }
                }
            }
        }
        return cachedThermalPath != null ? parseTempC(readFirstLine(cachedThermalPath)) : 0;
    }

    private static int parseTempC(String raw) {
        if (raw == null) return 0;
        try {
            float v = Float.parseFloat(raw.trim());
            if (v > 1000f) v /= 1000f;
            else if (v > 150f) v /= 10f;
            if (v >= 10f && v <= 125f) return Math.round(v);
        } catch (NumberFormatException ignored) {}
        return 0;
    }

    private float readPowerWatts(Intent batIntent, boolean dualCell) {
        if (batteryManager == null || batIntent == null) return 0f;
        int currentUa = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
        int voltageMv = batIntent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
        if (voltageMv <= 0 || currentUa == Integer.MIN_VALUE) return 0f;
        float currentA = Math.abs(currentUa) / 1_000_000f;
        // Some devices report mA instead of uA
        if (Math.abs(currentUa) > 0 && Math.abs(currentUa) < 10_000) {
            currentA = Math.abs(currentUa) / 1_000f;
        }
        float voltageV = voltageMv > 1000 ? (voltageMv / 1000f) : (float) voltageMv;
        float watts = currentA * voltageV;
        if (dualCell) watts *= 2f;
        return Math.min(99.9f, watts);
    }

    private static String readFirstLine(String path) {
        try (BufferedReader br = new BufferedReader(new FileReader(path))) {
            return br.readLine();
        } catch (Exception e) {
            return null;
        }
    }

    private static SpannableStringBuilder colored(String text, int color) {
        SpannableStringBuilder sb = new SpannableStringBuilder(text);
        sb.setSpan(new ForegroundColorSpan(color), 0, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb;
    }

    private static void appendColored(SpannableStringBuilder sb, String text, int color) {
        int start = sb.length();
        sb.append(text);
        sb.setSpan(new ForegroundColorSpan(color), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
