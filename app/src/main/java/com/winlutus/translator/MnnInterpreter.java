package com.winlutus.translator;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal JNI wrapper around libmnn_meiki.so for Meiki OCR multi-IO MNN models.
 */
public final class MnnInterpreter implements Closeable {
    private static volatile boolean libraryLoaded = false;

    public static final class NamedTensor {
        public final String name;
        public final int[] shape;
        public final float[] floats;
        public final int[] ints;

        public NamedTensor(String name, int[] shape, float[] floats) {
            this.name = name;
            this.shape = shape;
            this.floats = floats;
            this.ints = null;
        }

        public NamedTensor(String name, int[] shape, int[] ints) {
            this.name = name;
            this.shape = shape;
            this.floats = null;
            this.ints = ints;
        }

        public boolean isInt() {
            return ints != null;
        }
    }

    private long handle;

    private MnnInterpreter(long handle) {
        this.handle = handle;
    }

    public static boolean isNativeAvailable() {
        if (libraryLoaded) return true;
        synchronized (MnnInterpreter.class) {
            if (!libraryLoaded) {
                try {
                    System.loadLibrary("MNN");
                    System.loadLibrary("MNN_Express");
                    System.loadLibrary("llm");
                    System.loadLibrary("mnn_meiki");
                    libraryLoaded = true;
                }
                catch (Throwable t) {
                    return false;
                }
            }
            return libraryLoaded;
        }
    }

    public static MnnInterpreter fromFile(String modelPath, int numThreads, int precision) {
        if (!isNativeAvailable()) {
            throw new IllegalStateException("libmnn_meiki.so failed to load");
        }
        long h = nativeCreate(modelPath, numThreads, precision);
        if (h == 0L) {
            throw new IllegalStateException("Failed to load MNN model: " + modelPath);
        }
        return new MnnInterpreter(h);
    }

    public synchronized List<NamedTensor> runMulti(List<NamedTensor> inputs) {
        if (handle == 0L) throw new IllegalStateException("MnnInterpreter already closed");
        int n = inputs.size();
        String[] names = new String[n];
        int[][] shapes = new int[n][];
        int[] dtypes = new int[n];
        Object[] data = new Object[n];
        for (int i = 0; i < n; i++) {
            NamedTensor t = inputs.get(i);
            names[i] = t.name;
            shapes[i] = t.shape;
            dtypes[i] = t.isInt() ? 1 : 0;
            data[i] = t.isInt() ? t.ints : t.floats;
        }

        Object[] raw = nativeRunMulti(handle, names, shapes, dtypes, data);
        if (raw == null || raw.length < 4) {
            throw new IllegalStateException("MNN nativeRunMulti failed");
        }
        String[] outNames = (String[]) raw[0];
        int[] outDtypes = (int[]) raw[1];
        Object[] outShapes = (Object[]) raw[2];
        Object[] outData = (Object[]) raw[3];

        List<NamedTensor> out = new ArrayList<>(outNames.length);
        for (int i = 0; i < outNames.length; i++) {
            int[] shp = (int[]) outShapes[i];
            if (outDtypes[i] == 1) {
                out.add(new NamedTensor(outNames[i], shp, (int[]) outData[i]));
            }
            else {
                out.add(new NamedTensor(outNames[i], shp, (float[]) outData[i]));
            }
        }
        return out;
    }

    @Override
    public synchronized void close() {
        if (handle != 0L) {
            nativeDestroy(handle);
            handle = 0L;
        }
    }

    private static native long nativeCreate(String path, int numThreads, int precision);
    private static native Object[] nativeRunMulti(long handle, String[] names, int[][] shapes, int[] dtypes, Object[] data);
    private static native void nativeDestroy(long handle);
}
