package com.winlator.core;

import android.os.Process;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Locale;
import java.util.TreeMap;

/**
 * Temporary statistics of how long each frame takes on its way to the screen, written to the
 * logs every few seconds. Only collected when logs are enabled in the settings.
 */
public abstract class FrameTiming {
    private static final long REPORT_INTERVAL = 3000000000L;
    /* smaller images are parts of windows, not frames */
    private static final int MIN_PIXELS = 320 * 200;
    private static final int MAX_ENTRIES = 32;
    public static volatile boolean enabled = false;
    private static final TreeMap<String, Entry> entries = new TreeMap<>();
    private static long startTime;
    private static long startCpuTime;

    private static class Entry {
        private int count;
        private long time;
        private long maxTime;
        private long receiveTime;
        private long maxReceiveTime;
    }

    public static synchronized void setEnabled(boolean enabled) {
        entries.clear();
        startTime = 0;
        FrameTiming.enabled = enabled;
    }

    /** Start time of a measurement, 0 when nothing is collected. */
    public static long begin() {
        return enabled ? System.nanoTime() : 0;
    }

    public static void end(long beginTime, String name, int width, int height) {
        end(beginTime, name, width, height, 0);
    }

    /** receiveTime is how long the image took to arrive through the socket, in nanoseconds. */
    public static void end(long beginTime, String name, int width, int height, long receiveTime) {
        if (beginTime == 0 || width * height < MIN_PIXELS) return;
        long now = System.nanoTime();
        ArrayList<String> report;
        synchronized (FrameTiming.class) {
            report = startTime != 0 && now - startTime >= REPORT_INTERVAL ? createReport(now) : null;
            if (startTime == 0 || report != null) {
                startTime = now;
                startCpuTime = Process.getElapsedCpuTime();
                entries.clear();
            }

            String key = name+" "+width+"x"+height;
            Entry entry = entries.get(key);
            if (entry == null && entries.size() < MAX_ENTRIES) entries.put(key, entry = new Entry());
            if (entry != null) {
                long time = now - beginTime;
                entry.count++;
                entry.time += time;
                entry.maxTime = Math.max(entry.maxTime, time);
                entry.receiveTime += receiveTime;
                entry.maxReceiveTime = Math.max(entry.maxReceiveTime, receiveTime);
            }
        }

        if (report != null) for (String line : report) ProcessHelper.debugLog(line);
    }

    private static ArrayList<String> createReport(long now) {
        ArrayList<String> report = new ArrayList<>();
        float seconds = (now - startTime) / 1e9f;
        float cpuUsage = (Process.getElapsedCpuTime() - startCpuTime) / (seconds * 10);
        report.add(String.format(Locale.ENGLISH, "frame-dbg: %d, %.1f s, app CPU %.0f%% of one core",
                   SystemClock.uptimeMillis(), seconds, cpuUsage));
        for (java.util.Map.Entry<String, Entry> item : entries.entrySet()) {
            Entry entry = item.getValue();
            String line = String.format(Locale.ENGLISH, "frame-dbg:   %s: %.1f/s, %.2f ms (max %.2f)", item.getKey(),
                          entry.count / seconds, entry.time / (entry.count * 1e6f), entry.maxTime / 1e6f);
            if (entry.receiveTime > 0) line += String.format(Locale.ENGLISH, ", receive %.2f ms (max %.2f)",
                          entry.receiveTime / (entry.count * 1e6f), entry.maxReceiveTime / 1e6f);
            report.add(line);
        }
        return report;
    }
}
