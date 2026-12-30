package com.winlator.alsaserver;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRouting;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.winlator.contentdialog.AudioDriverConfigDialog;
import com.winlator.core.KeyValueSet;
import com.winlator.core.ProcessHelper;
import com.winlator.math.Mathf;
import com.winlator.sysvshm.SysVSharedMemory;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/* One ALSA playback stream of the guest. Wine's data goes into a ring buffer right away and a
 * writer thread feeds the AudioTrack, so requests never wait for the device. When playback runs
 * short repeatedly (the game's audio thread came late), the stream keeps more audio queued: the
 * reported hardware pointer runs up to extraFrames ahead of what was played, so Wine hands its
 * data over sooner. */
public class ALSAClient {
    public static final boolean USE_SHARED_MEMORY = true;
    public static final byte BUFFER_OFFSET = 4;
    /* Below this the ALSA buffer can't cover Wine's 10 ms period plus scheduling delays. */
    public static final byte MIN_LATENCY_MILLIS = 32;
    private static final int POINTER_UPDATE_INTERVAL_MILLIS = 2;
    /* extra buffering: grows in steps after UNDERRUN_COUNT underruns within UNDERRUN_WINDOW */
    private static final int MAX_EXTRA_MILLIS = 250;
    private static final int EXTRA_STEP_MILLIS = 20;
    private static final int UNDERRUN_COUNT = 2;
    private static final long UNDERRUN_WINDOW_NANOS = 5000000000L;
    /* what the streams of this session learned, new streams start with it */
    private static volatile int learnedExtraMillis = 0;
    public enum DataType {
        U8(1), S16LE(2), S16BE(2), FLOATLE(4), FLOATBE(4);
        public final byte byteCount;

        DataType(int byteCount) {
            this.byteCount = (byte)byteCount;
        }
    }
    private DataType dataType = DataType.U8;
    private volatile AudioTrack audioTrack = null;
    private byte channels = 2;
    private int sampleRate = 0;
    private int bufferSize;
    private byte frameBytes;
    private volatile ByteBuffer sharedBuffer;
    private Thread pointerThread;
    /* ring of frames accepted from Wine and not yet given to the track */
    private final Object ringLock = new Object();
    private ByteBuffer ring;
    private int ringFrames;
    private long framesAccepted;
    private long framesToTrack;
    private int generation;
    private Thread writerThread;
    private volatile int extraFrames;
    private int lastUnderrunCount;
    private int underrunsInWindow;
    private long underrunWindowStart;
    /* Statistics for the debug log */
    private long lastWriteTime;
    private volatile long maxWriteGapNanos;
    private volatile long maxWriteBlockNanos;
    private volatile int writeCount;
    private static final int DUMP_SECONDS = 30;
    private static int dumpCount = 0;
    private FileOutputStream dumpStream;
    private long dumpBytesLeft;
    private ByteBuffer auxBuffer;
    protected final Options options;
    private static short framesPerBuffer = 256;

    public static class Options {
        public short latencyMillis = AudioDriverConfigDialog.DEFAULT_LATENCY_MILLIS;
        public byte performanceMode = AudioTrack.PERFORMANCE_MODE_LOW_LATENCY;
        public volatile float volume = AudioDriverConfigDialog.DEFAULT_VOLUME;
        public volatile boolean muted = false;
        public volatile boolean lifecycleMuted = false;
        /* WINLUTUS_ALSA_DEBUG: 1 logs statistics, 2 also saves the audio of each stream */
        public byte debugLevel = 0;

        public float getEffectiveVolume() {
            return (muted || lifecycleMuted) ? 0.0f : volume;
        }

        public static Options fromKeyValueSet(KeyValueSet config) {
            if (config == null || config.isEmpty()) return new Options();
            Options options = new Options();
            switch (config.get("performanceMode")) {
                case "0" :
                    options.performanceMode = AudioTrack.PERFORMANCE_MODE_NONE;
                    break;
                case "1" :
                    options.performanceMode = AudioTrack.PERFORMANCE_MODE_LOW_LATENCY;
                    break;
                case "2" :
                    options.performanceMode = AudioTrack.PERFORMANCE_MODE_POWER_SAVING;
                    break;
            }

            options.volume = config.getFloat("volume", AudioDriverConfigDialog.DEFAULT_VOLUME);
            options.muted = config.getBoolean("muted", false);
            options.latencyMillis = (short)config.getInt("latencyMillis", AudioDriverConfigDialog.DEFAULT_LATENCY_MILLIS);
            return options;
        }
    }

    public ALSAClient(Options options) {
        this.options = options;
    }

    /* A new session (container start) learns its buffering anew. */
    public static void resetLearnedBuffering() {
        learnedExtraMillis = 0;
    }

    public void release() {
        stopPointerUpdates();
        stopWriter();
        closeDump();

        if (sharedBuffer != null) {
            SysVSharedMemory.unmapSHMSegment(sharedBuffer, sharedBuffer.capacity());
            sharedBuffer = null;
        }

        if (audioTrack != null) {
            audioTrack.pause();
            audioTrack.flush();
            audioTrack.release();
            audioTrack = null;
        }
    }

    public static int getPCMEncoding(DataType dataType) {
        switch (dataType) {
            case U8:
                return AudioFormat.ENCODING_PCM_8BIT;
            case S16LE:
            case S16BE:
                return AudioFormat.ENCODING_PCM_16BIT;
            case FLOATLE:
            case FLOATBE:
                return AudioFormat.ENCODING_PCM_FLOAT;
            default:
                return AudioFormat.ENCODING_DEFAULT;
        }
    }

    public static int getChannelConfig(int channels) {
        return channels <= 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
    }

    public void setVolume(float volume) {
        if (audioTrack != null) audioTrack.setVolume(volume);
    }

    private int millisToFrames(int millis) {
        return (int)((long)sampleRate * millis / 1000);
    }

    public void prepare() {
        frameBytes = (byte)(channels * dataType.byteCount);
        release();

        if (!isValidBufferSize()) return;

        int maxExtraFrames = millisToFrames(MAX_EXTRA_MILLIS);
        extraFrames = Math.min(millisToFrames(learnedExtraMillis), maxExtraFrames);
        synchronized (ringLock) {
            ringFrames = bufferSize + maxExtraFrames;
            ring = ByteBuffer.allocateDirect(ringFrames * frameBytes).order(ByteOrder.LITTLE_ENDIAN);
            framesAccepted = 0;
            framesToTrack = 0;
            generation++;
        }

        AudioFormat format = new AudioFormat.Builder()
            .setEncoding(getPCMEncoding(dataType))
            .setSampleRate(sampleRate)
            .setChannelMask(getChannelConfig(channels))
            .build();

        /* room for the largest buffering, used as it grows */
        final AudioTrack track = new AudioTrack.Builder()
            .setPerformanceMode(options.performanceMode)
            .setAudioFormat(format)
            .setBufferSizeInBytes((bufferSize + maxExtraFrames) * frameBytes)
            .build();

        int trackBufferSize = track.setBufferSizeInFrames(bufferSize + extraFrames);
        /* The track must start once the ALSA buffer is full, so its start
         * threshold can't be more than the ALSA buffer. */
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            track.setStartThresholdInFrames(Math.min(bufferSize, trackBufferSize));
        }
        lastUnderrunCount = track.getUnderrunCount();
        underrunsInWindow = 0;

        /* a new output device (e.g. Bluetooth) may bring other buffer sizes: keep ours */
        track.addOnRoutingChangedListener((AudioRouting router) -> {
            if (audioTrack != track) return;
            int size = track.setBufferSizeInFrames(bufferSize + extraFrames);
            ProcessHelper.debugLog("ALSAClient: output route changed, track buffer "+size+" capacity "+track.getBufferCapacityInFrames());
        }, new Handler(Looper.getMainLooper()));

        float effectiveVolume = options.getEffectiveVolume();
        if (effectiveVolume != 1.0f) track.setVolume(effectiveVolume);
        audioTrack = track;
        track.play();
        startWriter();

        if (options.debugLevel >= 2) openDump();
        if (options.debugLevel >= 1) {
            ProcessHelper.debugLog("ALSAClient: prepare rate="+sampleRate+" channels="+channels+" format="+dataType+" alsaBuffer="+bufferSize+
                " trackBuffer="+trackBufferSize+" capacity="+track.getBufferCapacityInFrames()+" extra="+extraFrames+
                " performanceMode="+track.getPerformanceMode()+" framesPerBuffer="+framesPerBuffer);
        }
    }

    public void start() {
        if (audioTrack != null && audioTrack.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
            audioTrack.play();
        }
    }

    public void stop() {
        synchronized (ringLock) {
            generation++;
            framesToTrack = framesAccepted;
            ringLock.notifyAll();
        }
        if (audioTrack != null) {
            audioTrack.stop();
            audioTrack.flush();
        }
    }

    public void pause() {
        if (audioTrack != null) audioTrack.pause();
    }

    public void drain() {
        /* play out what is still queued: wait for the ring to empty (a second at most),
         * then stop() plays out the track; flush() would discard it */
        long deadline = System.currentTimeMillis() + 1000;
        synchronized (ringLock) {
            while (framesToTrack < framesAccepted && writerThread != null) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                try {
                    ringLock.wait(left);
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (audioTrack != null) audioTrack.stop();
    }

    /* Takes Wine's data into the ring; the writer thread gives it to the track. */
    public void writeDataToTrack(ByteBuffer data) {
        if (audioTrack == null || ring == null) return;

        data.position(0);
        if (dumpStream != null) writeDump(data);
        long startTime = System.nanoTime();
        if (lastWriteTime != 0) maxWriteGapNanos = Math.max(maxWriteGapNanos, startTime - lastWriteTime);
        lastWriteTime = startTime;

        int frames = data.limit() / frameBytes;
        int done = 0;
        synchronized (ringLock) {
            while (done < frames) {
                int free = ringFrames - (int)(framesAccepted - framesToTrack);
                if (free == 0) {
                    /* only if Wine queues more than it may: wait a little for the writer */
                    try {
                        ringLock.wait(20);
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    if (ringFrames - (int)(framesAccepted - framesToTrack) == 0) break;
                    continue;
                }
                int index = (int)(framesAccepted % ringFrames);
                int count = Math.min(Math.min(frames - done, free), ringFrames - index);
                ByteBuffer src = data.duplicate();
                src.limit((done + count) * frameBytes).position(done * frameBytes);
                ByteBuffer dst = ring.duplicate();
                dst.position(index * frameBytes);
                dst.put(src);
                done += count;
                framesAccepted += count;
                ringLock.notifyAll();
            }
        }

        maxWriteBlockNanos = Math.max(maxWriteBlockNanos, System.nanoTime() - startTime);
        writeCount++;
        data.rewind();
    }

    private void startWriter() {
        stopWriter();
        final AudioTrack track = audioTrack;
        final int chunkFrames = Math.max(framesPerBuffer, 64);
        writerThread = new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
            while (!Thread.currentThread().isInterrupted()) {
                ByteBuffer chunk;
                int gen, count;
                synchronized (ringLock) {
                    while (framesToTrack >= framesAccepted) {
                        try {
                            ringLock.wait(50);
                        }
                        catch (InterruptedException e) {
                            return;
                        }
                    }
                    int index = (int)(framesToTrack % ringFrames);
                    count = (int)Math.min(Math.min(framesAccepted - framesToTrack, chunkFrames), ringFrames - index);
                    chunk = ring.duplicate();
                    chunk.limit((index + count) * frameBytes).position(index * frameBytes);
                    gen = generation;
                }

                /* blocks while the track is full, outside of the lock */
                while (chunk.hasRemaining()) {
                    int written;
                    try {
                        written = track.write(chunk, chunk.remaining(), AudioTrack.WRITE_BLOCKING);
                    }
                    catch (Exception e) {
                        written = -1;
                    }
                    if (written <= 0 || Thread.currentThread().isInterrupted()) break;
                }

                synchronized (ringLock) {
                    /* stop() dropped the queued data in the meantime */
                    if (gen == generation) framesToTrack += count;
                    ringLock.notifyAll();
                }
                checkUnderruns(track);
            }
        }, "ALSAClientWriter");
        writerThread.start();
    }

    private void stopWriter() {
        Thread thread = writerThread;
        if (thread == null) return;
        thread.interrupt();
        AudioTrack track = audioTrack;
        /* a blocking write returns once the track is paused and flushed */
        if (track != null) {
            track.pause();
            track.flush();
        }
        try {
            thread.join(1000);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        writerThread = null;
    }

    /* The track ran dry: after repeated underruns keep more audio queued. */
    private void checkUnderruns(AudioTrack track) {
        int underruns = track.getUnderrunCount();
        if (underruns == lastUnderrunCount) return;
        lastUnderrunCount = underruns;
        /* the very start (track not filled yet) doesn't count */
        if (track.getPlaybackHeadPosition() == 0) return;

        long now = System.nanoTime();
        if (now - underrunWindowStart > UNDERRUN_WINDOW_NANOS) {
            underrunWindowStart = now;
            underrunsInWindow = 0;
        }
        if (++underrunsInWindow < UNDERRUN_COUNT) return;
        underrunsInWindow = 0;

        int maxExtraFrames = millisToFrames(MAX_EXTRA_MILLIS);
        if (extraFrames >= maxExtraFrames) return;
        extraFrames = Math.min(extraFrames + millisToFrames(EXTRA_STEP_MILLIS), maxExtraFrames);
        int size = track.setBufferSizeInFrames(bufferSize + extraFrames);
        int extraMillis = (int)((long)extraFrames * 1000 / sampleRate);
        if (extraMillis > learnedExtraMillis) learnedExtraMillis = extraMillis;
        ProcessHelper.debugLog("ALSAClient: underruns, keeping "+extraMillis+" ms more queued (track buffer "+size+")");
    }

    /* The ALSA hardware pointer: the frames the track has played, plus the extra buffering
     * (see the class comment), never more than Wine has written. Reporting all written frames
     * as played would make Wine write everything at once. */
    public int pointer() {
        AudioTrack track = audioTrack;
        if (track == null) return 0;
        long played = track.getPlaybackHeadPosition() & 0xffffffffL;
        long accepted;
        synchronized (ringLock) {
            accepted = framesAccepted;
        }
        return (int)Math.min(played + extraFrames, accepted);
    }

    /* With WINLUTUS_ALSA_DEBUG=2, the first seconds of each stream are saved
     * next to the log file as raw PCM, to check the audio Wine sends. */
    private void openDump() {
        closeDump();
        File dir = com.winlator.widget.LogView.getLogFile().getParentFile();
        File file = new File(dir, "alsa-"+(++dumpCount)+"-"+sampleRate+"Hz-"+channels+"ch-"+dataType+".raw");
        try {
            dumpStream = new FileOutputStream(file);
            dumpBytesLeft = (long)DUMP_SECONDS * sampleRate * frameBytes;
        }
        catch (IOException e) {
            dumpStream = null;
        }
    }

    private void writeDump(ByteBuffer data) {
        int length = (int)Math.min(data.limit(), dumpBytesLeft);
        try {
            if (data.hasArray()) dumpStream.write(data.array(), data.arrayOffset(), length);
            else {
                byte[] bytes = new byte[length];
                data.position(0);
                data.get(bytes, 0, length);
                dumpStream.write(bytes);
            }
            dumpBytesLeft -= length;
        }
        catch (IOException e) {
            dumpBytesLeft = 0;
        }
        data.position(0);
        if (dumpBytesLeft <= 0) closeDump();
    }

    private void closeDump() {
        if (dumpStream == null) return;
        try {
            dumpStream.close();
        }
        catch (IOException e) {}
        dumpStream = null;
    }

    private void startPointerUpdates() {
        stopPointerUpdates();
        final boolean debugLog = options.debugLevel >= 1;
        pointerThread = new Thread(() -> {
            long lastLogTime = System.nanoTime();
            int lastPointer = 0, maxPointerStep = 0, lastUnderruns = 0;
            while (!Thread.currentThread().isInterrupted()) {
                ByteBuffer buffer = sharedBuffer;
                int pointer = pointer();
                if (buffer != null) buffer.putInt(0, pointer);

                if (debugLog) {
                    maxPointerStep = Math.max(maxPointerStep, pointer - lastPointer);
                    lastPointer = pointer;
                    long now = System.nanoTime();
                    if (now - lastLogTime >= 1000000000L) {
                        AudioTrack track = audioTrack;
                        int underruns = track != null ? track.getUnderrunCount() : 0;
                        long accepted, inRing;
                        synchronized (ringLock) {
                            accepted = framesAccepted;
                            inRing = framesAccepted - framesToTrack;
                        }
                        ProcessHelper.debugLog("ALSAClient: writes="+writeCount+" maxWriteGap="+(maxWriteGapNanos / 1000000)+"ms maxWriteBlock="+
                            (maxWriteBlockNanos / 1000000)+"ms maxPointerStep="+maxPointerStep+" queued="+(accepted - pointer)+
                            " inRing="+inRing+" extra="+extraFrames+
                            " underruns="+underruns+(underruns != lastUnderruns ? " (+"+(underruns - lastUnderruns)+")" : ""));
                        lastUnderruns = underruns;
                        lastLogTime = now;
                        maxPointerStep = 0;
                        writeCount = 0;
                        maxWriteGapNanos = 0;
                        maxWriteBlockNanos = 0;
                    }
                }
                try {
                    Thread.sleep(POINTER_UPDATE_INTERVAL_MILLIS);
                }
                catch (InterruptedException e) {
                    break;
                }
            }
        }, "ALSAClientPointer");
        pointerThread.start();
    }

    private void stopPointerUpdates() {
        if (pointerThread == null) return;
        pointerThread.interrupt();
        try {
            pointerThread.join();
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        pointerThread = null;
    }

    public void setDataType(DataType dataType) {
        this.dataType = dataType;
    }

    public void setChannels(int channels) {
        this.channels = (byte)channels;
    }

    public void setSampleRate(int sampleRate) {
        this.sampleRate = sampleRate;
    }

    public void setBufferSize(int bufferSize) {
        this.bufferSize = bufferSize;
    }

    public ByteBuffer getSharedBuffer() {
        return sharedBuffer;
    }

    public void setSharedBuffer(ByteBuffer sharedBuffer) {
        if (sharedBuffer != null) {
            auxBuffer = ByteBuffer.allocateDirect(getBufferSizeInBytes()).order(ByteOrder.LITTLE_ENDIAN);
            this.sharedBuffer = sharedBuffer.order(ByteOrder.LITTLE_ENDIAN);
            startPointerUpdates();
        }
        else {
            stopPointerUpdates();
            auxBuffer = null;
            this.sharedBuffer = null;
        }
    }

    public ByteBuffer getAuxBuffer() {
        return auxBuffer;
    }

    public DataType getDataType() {
        return dataType;
    }

    public byte getChannels() {
        return channels;
    }

    public int getSampleRate() {
        return sampleRate;
    }

    public int getBufferSize() {
        return bufferSize;
    }

    public int getBufferSizeInBytes() {
        return bufferSize * frameBytes;
    }

    public static int bufferSizeToLatencyMillis(int bufferSizeInBytes, int channels, DataType dataType, int sampleRate) {
        byte frameBytes = (byte)(channels * dataType.byteCount);
        float bufferSize = (float)bufferSizeInBytes / frameBytes;
        return (int)((bufferSize / sampleRate) * 1000);
    }

    public static int latencyMillisToBufferSize(int latencyMillis, int channels, DataType dataType, int sampleRate) {
        byte frameBytes = (byte)(channels * dataType.byteCount);
        int bufferSize = (int)Mathf.roundTo((latencyMillis * sampleRate) / 1000.0f, framesPerBuffer, false);
        return bufferSize * frameBytes;
    }

    private boolean isValidBufferSize() {
        return ((bufferSize % frameBytes) == 0) && bufferSize > 0;
    }

    public static void assignFramesPerBuffer(Context context) {
        try {
            AudioManager am = (AudioManager)context.getSystemService(Context.AUDIO_SERVICE);
            String framesPerBufferStr = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER);
            framesPerBuffer = Short.parseShort(framesPerBufferStr);
            if (framesPerBuffer == 0) framesPerBuffer = 256;
        }
        catch (Exception e) {
            framesPerBuffer = 256;
        }
    }
}
