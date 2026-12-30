package com.winlator.xenvironment.components;

import android.content.Context;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import com.winlator.contentdialog.AudioDriverConfigDialog;
import com.winlator.core.EnvVars;
import com.winlator.core.FileUtils;
import com.winlator.core.ProcessHelper;
import com.winlator.core.TarCompressorUtils;
import com.winlator.xconnector.UnixSocketConfig;
import com.winlator.xenvironment.EnvironmentComponent;

import java.io.File;

import androidx.preference.PreferenceManager;
import android.content.SharedPreferences;

public class PulseAudioComponent extends EnvironmentComponent {
    private final UnixSocketConfig socketConfig;
    private static int pid = -1;
    private volatile float volume = AudioDriverConfigDialog.DEFAULT_VOLUME;
    private volatile boolean userMuted = false;
    private volatile boolean lifecycleMuted = false;
    private byte performanceMode = AudioDriverConfigDialog.DEFAULT_PERFORMANCE_MODE;
    private int latencyMillis = AudioDriverConfigDialog.DEFAULT_LATENCY_MILLIS;
    /* bump when assets/pulseaudio.tzst changes, so installed copies are replaced */
    private static final String PACKAGE_VERSION = "2";
    private static final Object lock = new Object();
    private final Object volumeLock = new Object();
    private boolean volumeUpdatePending = false;
    private boolean volumeUpdateRerun = false;
    private boolean volumeDirtyWhilePaused = false;
    private static final int ROUTE_CHANGE_DELAY = 1000;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private AudioDeviceCallback audioDeviceCallback;
    private boolean paused = false;
    private boolean routeChangePending = false;
    private int sinkGeneration = 0;
    private String sinkName = "AAudioSink";

    static {
        System.loadLibrary("pulsectl");
    }

    private static native boolean recreateSink(String server, String moduleArgs);

    private static native boolean reopenSink(String server, String sinkName);

    private static native boolean setSinkVolumeAndMute(String server, String sinkName, float volume, boolean muted);

    public PulseAudioComponent(UnixSocketConfig socketConfig) {
        this.socketConfig = socketConfig;
    }

    @Override
    public void start() {
        synchronized (lock) {
            stop();
            sinkGeneration = 0;
            sinkName = "AAudioSink";
            paused = false;
            volumeDirtyWhilePaused = false;
            pid = execPulseAudio();
        }
        registerAudioDeviceCallback();
    }

    @Override
    public void stop() {
        unregisterAudioDeviceCallback();
        synchronized (lock) {
            if (pid != -1) {
                Process.killProcess(pid);
                pid = -1;
            }
        }
    }

    public float getVolume() {
        return volume;
    }

    public void setVolume(float volume) {
        this.volume = volume;
    }

    public void setLiveVolume(float volume) {
        this.volume = volume;
        scheduleVolumeApply();
    }

    public void setUserMuted(boolean muted) {
        this.userMuted = muted;
        scheduleVolumeApply();
    }

    public int getPerformanceMode() {
        return performanceMode;
    }

    public void setPerformanceMode(int performanceMode) {
        this.performanceMode = (byte)performanceMode;
    }

    public void setLatencyMillis(int latencyMillis) {
        this.latencyMillis = latencyMillis;
    }

    private String getSinkArgs(String sinkName) {
        return "sink_name="+sinkName+" volume=1.0 performance_mode="+performanceMode+" latency_msec="+latencyMillis;
    }

    private static int toPulseVolume(float v) {
        if (v <= 0.0f) return 0;
        return (int)Math.round(Math.cbrt(v) * 65536.0);
    }

    /* On an output route change (Bluetooth, USB or wired headset) the sink's AAudio stream
     * may be disconnected, or kept with the buffer sizes of the old device. Suspending and
     * resuming the sink makes the module open a stream on the new route while the game's
     * stream stays connected; recreating the sink is the fallback. */
    private void registerAudioDeviceCallback() {
        AudioManager audioManager = (AudioManager)environment.getContext().getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null || audioDeviceCallback != null) return;

        audioDeviceCallback = new AudioDeviceCallback() {
            private boolean initial = true;

            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] devices) {
                /* The first call lists the devices present at registration. */
                if (initial) {
                    initial = false;
                    return;
                }
                if (hasOutputDevice(devices)) scheduleSinkRecreation();
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] devices) {
                if (hasOutputDevice(devices)) scheduleSinkRecreation();
            }
        };
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, handler);
    }

    private void unregisterAudioDeviceCallback() {
        handler.removeCallbacksAndMessages(null);
        if (audioDeviceCallback == null) return;
        AudioManager audioManager = (AudioManager)environment.getContext().getSystemService(Context.AUDIO_SERVICE);
        if (audioManager != null) audioManager.unregisterAudioDeviceCallback(audioDeviceCallback);
        audioDeviceCallback = null;
    }

    private static boolean hasOutputDevice(AudioDeviceInfo[] devices) {
        for (AudioDeviceInfo device : devices) {
            if (device.isSink()) return true;
        }
        return false;
    }

    private void scheduleSinkRecreation() {
        handler.removeCallbacksAndMessages(null);
        handler.postDelayed(() -> {
            if (paused) {
                routeChangePending = true;
                return;
            }
            final String currentSink = sinkName;
            final String newSink = "AAudioSink_"+(sinkGeneration + 1);
            final String sinkArgs = getSinkArgs(newSink);
            final String server = "unix:"+socketConfig.path;
            new Thread(() -> {
                if (pid == -1 || reopenSink(server, currentSink)) return;
                if (recreateSink(server, sinkArgs)) {
                    synchronized (lock) {
                        sinkGeneration++;
                        sinkName = newSink;
                    }
                    scheduleVolumeApply();
                }
                else Log.w("PulseAudioComponent", "Failed to recreate the AAudio sink");
            }).start();
        }, ROUTE_CHANGE_DELAY);
    }

    private int execPulseAudio() {
        Context context = environment.getContext();
        String nativeLibraryDir = context.getApplicationInfo().nativeLibraryDir;
        File workingDir = new File(context.getFilesDir(), "/pulseaudio");
        if (!workingDir.isDirectory()) {
            workingDir.mkdirs();
            FileUtils.chmod(workingDir, 0771);
        }

        File packageVersionFile = new File(workingDir, ".package-version");
        if (!packageVersionFile.isFile() || !PACKAGE_VERSION.equals(FileUtils.readString(packageVersionFile).trim())) {
            TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, context, "pulseaudio.tzst", workingDir);
            FileUtils.writeString(packageVersionFile, PACKAGE_VERSION);
        }

        File configFile = new File(workingDir, "default.pa");
        int paVolume = toPulseVolume(volume);
        boolean effectiveMuted = userMuted || lifecycleMuted;
        FileUtils.writeString(configFile, String.join("\n",
            "load-module module-native-protocol-unix auth-anonymous=1 auth-cookie-enabled=0 socket=\""+socketConfig.path+"\"",
            "load-module module-aaudio-sink "+getSinkArgs("AAudioSink"),
            "set-default-sink AAudioSink",
            "set-sink-volume AAudioSink "+paVolume,
            "set-sink-mute AAudioSink "+(effectiveMuted ? "1" : "0")
        ));

        File modulesDir = new File(workingDir, "modules");
        EnvVars envVars = new EnvVars();
        envVars.put("LD_LIBRARY_PATH", "/system/lib64:"+nativeLibraryDir+":"+modulesDir);
        envVars.put("HOME", workingDir);
        envVars.put("TMPDIR", environment.getTmpDir());

        String command = nativeLibraryDir+"/libpulseaudio.so";
        command += " --system=false";
        command += " --disable-shm=true";
        command += " --fail=false";
        command += " -n --file=default.pa";
        command += " --daemonize=false";
        command += " --use-pid-file=false";
        command += " --exit-idle-time=-1";

        return ProcessHelper.exec(command, envVars, workingDir);
    }

    @Override
    public void onPause() {
        Context context = environment.getContext();
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        if (preferences.getBoolean("enable_background_protection", false)) return;

        synchronized (lock) {
            if (pid != -1) ProcessHelper.suspendProcess(pid);
            paused = true;
        }
    }

    @Override
    public void onResume() {
        Context context = environment.getContext();
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        if (preferences.getBoolean("enable_background_protection", false)) return;

        boolean applyAfterResume = false;
        synchronized (lock) {
            if (pid != -1) ProcessHelper.resumeProcess(pid);
            paused = false;
            if (volumeDirtyWhilePaused) {
                volumeDirtyWhilePaused = false;
                applyAfterResume = true;
            }
        }
        if (applyAfterResume) scheduleVolumeApply();
        if (routeChangePending) {
            routeChangePending = false;
            scheduleSinkRecreation();
        }
    }

    @Override
    public void setMuted(boolean muted) {
        this.lifecycleMuted = muted;
        scheduleVolumeApply();
    }

    private void scheduleVolumeApply() {
        synchronized (lock) {
            if (pid == -1) return;
            if (paused) {
                volumeDirtyWhilePaused = true;
                return;
            }
        }
        synchronized (volumeLock) {
            if (volumeUpdatePending) {
                volumeUpdateRerun = true;
                return;
            }
            volumeUpdatePending = true;
        }
        new Thread(this::runVolumeLoop, "PulseCtlVolume").start();
    }

    private void runVolumeLoop() {
        while (true) {
            final float targetVol;
            final boolean targetMute;
            final String currentSink;
            synchronized (lock) {
                if (pid == -1 || paused) {
                    if (paused) volumeDirtyWhilePaused = true;
                    synchronized (volumeLock) {
                        volumeUpdatePending = false;
                        volumeUpdateRerun = false;
                    }
                    return;
                }
                targetVol = this.volume;
                targetMute = this.userMuted || this.lifecycleMuted;
                currentSink = this.sinkName;
            }
            setSinkVolumeAndMute("unix:"+socketConfig.path, currentSink, targetVol, targetMute);
            synchronized (volumeLock) {
                if (volumeUpdateRerun) {
                    volumeUpdateRerun = false;
                    continue;
                }
                volumeUpdatePending = false;
                return;
            }
        }
    }
}
