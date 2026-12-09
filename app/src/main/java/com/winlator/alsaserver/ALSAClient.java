package com.winlator.alsaserver;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;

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

public class ALSAClient {
    public static final boolean USE_SHARED_MEMORY = true;
    public static final byte BUFFER_OFFSET = 4;
    /* Below this the ALSA buffer can't cover Wine's 10 ms period plus scheduling delays. */
    public static final byte MIN_LATENCY_MILLIS = 32;
    private static final int POINTER_UPDATE_INTERVAL_MILLIS = 2;
    public enum DataType {
        U8(1), S16LE(2), S16BE(2), FLOATLE(4), FLOATBE(4);
        public final byte byteCount;

        DataType(int byteCount) {
            this.byteCount = (byte)byteCount;
        }
    }
    private DataType dataType = DataType.U8;
    private AudioTrack audioTrack = null;
    private byte channels = 2;
    private int sampleRate = 0;
    private volatile long framesWritten;
    private int bufferSize;
    private byte frameBytes;
    private volatile ByteBuffer sharedBuffer;
    private Thread pointerThread;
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
        public float volume = AudioDriverConfigDialog.DEFAULT_VOLUME;
        /* WINLUTUS_ALSA_DEBUG: 1 logs statistics, 2 also saves the audio of each stream */
        public byte debugLevel = 0;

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
            options.latencyMillis = (short)config.getInt("latencyMillis", AudioDriverConfigDialog.DEFAULT_LATENCY_MILLIS);
            return options;
        }
    }

    public ALSAClient(Options options) {
        this.options = options;
    }

    public void release() {
        stopPointerUpdates();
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

    public void prepare() {
        framesWritten = 0;
        frameBytes = (byte)(channels * dataType.byteCount);
        release();

        if (!isValidBufferSize()) return;

        AudioFormat format = new AudioFormat.Builder()
            .setEncoding(getPCMEncoding(dataType))
            .setSampleRate(sampleRate)
            .setChannelMask(getChannelConfig(channels))
            .build();

        audioTrack = new AudioTrack.Builder()
            .setPerformanceMode(options.performanceMode)
            .setAudioFormat(format)
            .setBufferSizeInBytes(getBufferSizeInBytes())
            .build();

        /* The track must start once the ALSA buffer is full, so its start
         * threshold can't be more than the ALSA buffer. */
        int trackBufferSize = audioTrack.setBufferSizeInFrames(bufferSize);
        if (trackBufferSize > bufferSize && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioTrack.setStartThresholdInFrames(bufferSize);
        }

        if (options.volume != 1.0f) audioTrack.setVolume(options.volume);
        audioTrack.play();

        if (options.debugLevel >= 2) openDump();
        if (options.debugLevel >= 1) {
            ProcessHelper.debugLog("ALSAClient: prepare rate="+sampleRate+" channels="+channels+" format="+dataType+" alsaBuffer="+bufferSize+
                " trackBuffer="+trackBufferSize+" capacity="+audioTrack.getBufferCapacityInFrames()+
                " performanceMode="+audioTrack.getPerformanceMode()+" framesPerBuffer="+framesPerBuffer);
        }
    }

    public void start() {
        if (audioTrack != null && audioTrack.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
            audioTrack.play();
        }
    }

    public void stop() {
        if (audioTrack != null) {
            audioTrack.stop();
            audioTrack.flush();
        }
    }

    public void pause() {
        if (audioTrack != null) audioTrack.pause();
    }

    public void drain() {
        /* stop() plays out what is still queued; flush() would discard it */
        if (audioTrack != null) audioTrack.stop();
    }

    public void writeDataToTrack(ByteBuffer data) {
        if (dataType == DataType.S16LE || dataType == DataType.FLOATLE) {
            data.order(ByteOrder.LITTLE_ENDIAN);
        }
        else if (dataType == DataType.S16BE || dataType == DataType.FLOATBE) {
            data.order(ByteOrder.BIG_ENDIAN);
        }

        if (audioTrack != null) {
            int bytesWritten;
            data.position(0);
            if (dumpStream != null) writeDump(data);
            long startTime = System.nanoTime();
            if (lastWriteTime != 0) maxWriteGapNanos = Math.max(maxWriteGapNanos, startTime - lastWriteTime);
            lastWriteTime = startTime;

            do {
                try {
                    bytesWritten = audioTrack.write(data, data.remaining(), AudioTrack.WRITE_BLOCKING);
                    if (bytesWritten < 0) break;
                }
                catch (Exception e) {
                    break;
                }
            }
            while (data.position() != data.limit());

            framesWritten += data.position() / frameBytes;
            maxWriteBlockNanos = Math.max(maxWriteBlockNanos, System.nanoTime() - startTime);
            writeCount++;
            data.rewind();
        }
    }

    /* The ALSA hardware pointer is the number of frames the track has played,
     * not written: reporting written frames makes the buffer look empty all the
     * time, so Wine writes everything at once and stalls in the blocking write
     * while holding its stream lock, which breaks sound in streaming games. */
    public int pointer() {
        AudioTrack track = audioTrack;
        if (track == null) return 0;
        long played = track.getPlaybackHeadPosition() & 0xffffffffL;
        return (int)Math.min(played, framesWritten);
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
                        ProcessHelper.debugLog("ALSAClient: writes="+writeCount+" maxWriteGap="+(maxWriteGapNanos / 1000000)+"ms maxWriteBlock="+
                            (maxWriteBlockNanos / 1000000)+"ms maxPointerStep="+maxPointerStep+" queued="+(framesWritten - pointer)+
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