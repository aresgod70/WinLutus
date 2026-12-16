package com.winlator.core;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;

/**
 * Temporary statistics of which threads use the CPU, for this app and the programs it runs,
 * written to the logs every few seconds. Only collected when logs are enabled in the settings.
 */
public abstract class ThreadCpuUsage {
    private static final int REPORT_INTERVAL = 5000;
    private static final int MAX_THREADS = 16;
    private static final int MAX_PROCESSES = 6;
    private static final float CLOCK_TICKS = 100.0f;
    private static Thread worker;

    private static class Usage {
        private String name;
        private int threads = 1;
        private int cpu;
        private long user;
        private long system;

        private long total() {
            return user + system;
        }
    }

    public static synchronized void setEnabled(boolean enabled) {
        if (worker != null) worker.interrupt();
        worker = null;
        if (!enabled) return;

        worker = new Thread(ThreadCpuUsage::run, "ThreadCpuUsage");
        worker.setDaemon(true);
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
    }

    private static void run() {
        HashMap<String, Usage> previous = readThreads();
        long previousTime = System.nanoTime();
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Thread.sleep(REPORT_INTERVAL);
                HashMap<String, Usage> current = readThreads();
                long now = System.nanoTime();
                for (String line : createReport(previous, current, (now - previousTime) / 1e9f)) ProcessHelper.debugLog(line);
                previous = current;
                previousTime = now;
            }
        }
        catch (InterruptedException ignored) {}
    }

    private static HashMap<String, Usage> readThreads() {
        HashMap<String, Usage> result = new HashMap<>();
        String[] pids = new File("/proc").list((dir, name) -> Character.isDigit(name.charAt(0)));
        if (pids == null) return result;

        for (String pid : pids) {
            String[] tids = new File("/proc/"+pid+"/task").list();
            if (tids == null) continue;
            for (String tid : tids) {
                Usage usage = parseStat(readLine("/proc/"+pid+"/task/"+tid+"/stat"));
                if (usage != null) result.put(pid+"/"+tid, usage);
            }
        }
        return result;
    }

    private static Usage parseStat(String line) {
        /* the name is in parentheses and can contain spaces and parentheses */
        int start = line != null ? line.indexOf('(') : -1;
        int end = line != null ? line.lastIndexOf(')') : -1;
        if (start == -1 || end < start) return null;

        String[] fields = line.substring(end + 1).trim().split(" ");
        if (fields.length < 37) return null;
        try {
            Usage usage = new Usage();
            usage.name = line.substring(start + 1, end);
            usage.user = Long.parseLong(fields[11]);
            usage.system = Long.parseLong(fields[12]);
            usage.cpu = Integer.parseInt(fields[36]);
            return usage;
        }
        catch (NumberFormatException e) {
            return null;
        }
    }

    private static ArrayList<String> createReport(HashMap<String, Usage> previous, HashMap<String, Usage> current, float seconds) {
        ArrayList<Usage> threads = new ArrayList<>();
        HashMap<String, Usage> processes = new HashMap<>();
        Usage all = new Usage();

        for (String key : current.keySet()) {
            Usage now = current.get(key);
            Usage before = previous.get(key);
            String pid = key.substring(0, key.indexOf('/'));
            Usage process = processes.get(pid);
            if (process == null) {
                processes.put(pid, process = new Usage());
                Usage mainThread = current.get(pid+"/"+pid);
                process.name = pid+" "+(mainThread != null ? mainThread.name : "?");
                process.threads = 0;
            }
            process.threads++;

            Usage used = new Usage();
            used.name = key+" "+now.name;
            used.cpu = now.cpu;
            used.user = now.user - (before != null ? before.user : 0);
            used.system = now.system - (before != null ? before.system : 0);
            if (used.user < 0 || used.system < 0 || used.total() == 0) continue;

            threads.add(used);
            process.user += used.user;
            process.system += used.system;
            all.user += used.user;
            all.system += used.system;
        }

        ArrayList<String> report = new ArrayList<>();
        report.add("cpu-dbg: "+format(all, seconds)+" of one core in total, clocks (MHz) "+getClockSpeeds()+", "+CPUStatus.getTemperature()+" C");

        ArrayList<Usage> sorted = new ArrayList<>(processes.values());
        Collections.sort(sorted, (a, b) -> Long.compare(b.total(), a.total()));
        for (Usage process : sorted.subList(0, Math.min(sorted.size(), MAX_PROCESSES))) {
            if (process.total() > 0) report.add("cpu-dbg:   process "+process.name+": "+format(process, seconds)+", "+process.threads+" threads");
        }

        Collections.sort(threads, (a, b) -> Long.compare(b.total(), a.total()));
        for (Usage thread : threads.subList(0, Math.min(threads.size(), MAX_THREADS))) {
            report.add("cpu-dbg:   thread "+thread.name+": "+format(thread, seconds)+", cpu"+thread.cpu);
        }
        return report;
    }

    private static String format(Usage usage, float seconds) {
        float scale = 100 / (CLOCK_TICKS * seconds);
        return String.format(Locale.ENGLISH, "%.0f%% (system %.0f%%)", usage.total() * scale, usage.system * scale);
    }

    private static String getClockSpeeds() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Runtime.getRuntime().availableProcessors(); i++) {
            String path = "/sys/devices/system/cpu/cpu"+i+"/cpufreq/";
            if (i > 0) sb.append(' ');
            sb.append(toMHz(readLine(path+"scaling_cur_freq"))).append('/').append(toMHz(readLine(path+"cpuinfo_max_freq")));
        }
        return sb.toString();
    }

    private static String toMHz(String value) {
        try {
            return value != null ? String.valueOf(Integer.parseInt(value.trim()) / 1000) : "?";
        }
        catch (NumberFormatException e) {
            return "?";
        }
    }

    private static String readLine(String path) {
        try (BufferedReader reader = new BufferedReader(new FileReader(path))) {
            return reader.readLine();
        }
        catch (Exception e) {
            return null;
        }
    }
}
