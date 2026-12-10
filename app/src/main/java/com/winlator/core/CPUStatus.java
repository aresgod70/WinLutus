package com.winlator.core;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Locale;

public abstract class CPUStatus {
    private static long prevCpuTotal = 0;
    private static long prevCpuIdle = 0;
    private static int cachedCpuUsage = 0;
    private static String cachedThermalPath = null;
    private static boolean thermalSearched = false;
    public static short[] getCurrentClockSpeeds() {
        int numProcessors = Runtime.getRuntime().availableProcessors();
        short[] clockSpeeds = new short[numProcessors];
        for (int i = 0; i < numProcessors; i++) {
            int currFreq = FileUtils.readInt("/sys/devices/system/cpu/cpu"+i+"/cpufreq/scaling_cur_freq");
            clockSpeeds[i] = (short)(currFreq / 1000);
        }
        return clockSpeeds;
    }

    public static short getMaxClockSpeed(int cpuIndex) {
        int maxFreq = FileUtils.readInt("/sys/devices/system/cpu/cpu"+cpuIndex+"/cpufreq/cpuinfo_max_freq");
        return (short)(maxFreq / 1000);
    }

    public static int getCpuUsagePercent() {
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/stat"))) {
            String line = br.readLine();
            if (line != null && line.startsWith("cpu ")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 5) {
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
                        cachedCpuUsage = (int) Math.max(0, Math.min(100, Math.round(((dt - di) * 100.0) / dt)));
                    }
                    prevCpuTotal = total;
                    prevCpuIdle = idleAll;
                    return cachedCpuUsage;
                }
            }
        } catch (Exception ignored) {}

        // Fallback when /proc/stat is SELinux-blocked: per-core current/max frequency ratio
        short[] clocks = getCurrentClockSpeeds();
        long sumCur = 0;
        long sumMax = 0;
        for (int i = 0; i < clocks.length; i++) {
            short max = getMaxClockSpeed(i);
            if (max > 0) {
                sumCur += Math.min(clocks[i], max);
                sumMax += max;
            }
        }
        return sumMax > 0 ? (int) Math.max(0, Math.min(100, Math.round((sumCur * 100.0) / sumMax))) : cachedCpuUsage;
    }

    public static int getTemperature() {
        if (!thermalSearched) {
            thermalSearched = true;
            File dir = new File("/sys/class/thermal");
            File[] zones = dir.listFiles((d, name) -> name.startsWith("thermal_zone"));
            if (zones != null) {
                for (File z : zones) {
                    String type = readLine(new File(z, "type"));
                    if (type == null) continue;
                    String low = type.toLowerCase(Locale.ENGLISH);
                    if (low.contains("cpu") || low.contains("tsens") || low.contains("soc") || low.contains("ap")) {
                        File tempFile = new File(z, "temp");
                        if (parseTempC(readLine(tempFile)) > 0) {
                            cachedThermalPath = tempFile.getAbsolutePath();
                            break;
                        }
                    }
                }
            }
        }
        if (cachedThermalPath != null) {
            int t = parseTempC(readLine(new File(cachedThermalPath)));
            if (t > 0) return t;
        }

        final String[] sensorFiles = {
            "/sys/devices/system/cpu/cpu0/cpufreq/cpu_temp",
            "/sys/devices/system/cpu/cpu0/cpufreq/FakeShmoo_cpu_temp",
            "/sys/devices/platform/tegra-i2c.3/i2c-4/4-004c/temperature",
            "/sys/devices/platform/omap/omap_temp_sensor.0/temperature",
            "/sys/devices/platform/tegra_tmon/temp1_input",
            "/sys/devices/platform/s5p-tmu/temperature",
            "/sys/devices/platform/s5p-tmu/curr_temp",
            "/sys/devices/virtual/thermal/thermal_zone10/temp",
            "/sys/devices/virtual/thermal/thermal_zone1/temp",
            "/sys/devices/virtual/thermal/thermal_zone0/temp",
            "/sys/class/thermal/thermal_zone0/temp",
            "/sys/class/thermal/thermal_zone1/temp",
            "/sys/class/thermal/thermal_zone3/temp",
            "/sys/class/thermal/thermal_zone4/temp",
            "/sys/class/hwmon/hwmon0/device/temp1_input",
            "/sys/class/hwmon/hwmonX/temp1_input",
            "/sys/class/i2c-adapter/i2c-4/4-004c/temperature",
            "/sys/kernel/debug/tegra_thermal/temp_tj",
            "/sys/htc/cpu_temp",
            "/sys/devices/platform/tegra-i2c.3/i2c-4/4-004c/ext_temperature",
            "/sys/devices/platform/tegra-tsensor/tsensor_temperature",
            "/sys/devices/virtual/sec/sec-lp-thermistor/temperature"
        };

        for (String path : sensorFiles) {
            File file = new File(path);
            if (file.exists()) {
                try (RandomAccessFile reader = new RandomAccessFile(file , "r")) {
                    String value = reader.readLine();
                    int temperature = value != null ? Integer.parseInt(value) : 0;
                    if (temperature > 100 && temperature <= 1000) {
                        return (int)(temperature / 10.0f);
                    }
                    else if (temperature > 1000 && temperature <= 10000) {
                        return (int)(temperature / 100.0f);
                    }
                    else if (temperature > 10000) {
                        return (int)(temperature / 1000.0f);
                    }
                }
                catch (IOException | NumberFormatException e) {}
            }
        }

        return 0;
    }

    private static String readLine(File file) {
        if (file == null || !file.exists()) return null;
        try (BufferedReader br = new BufferedReader(new FileReader(file))) {
            return br.readLine();
        } catch (Exception e) {
            return null;
        }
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

    public static String formatClockSpeed(int clockSpeed) {
        return clockSpeed >= 1000 ? String.format(Locale.ENGLISH, "%.2f", clockSpeed / 1000.0f)+" GHz" : clockSpeed+" MHz";
    }
}