package com.winlutus.translator;

import android.util.Log;

/**
 * Minimal JNI wrapper around MNN's Transformer::Llm engine compiled into libmnn_meiki.so.
 * Used for on-device offline LLM translation (HY-MT2 1.8B, Qwen 3.5 2B, Gemma 4 E2B).
 */
public final class MnnLlm {
    private static final String TAG = "MnnLlm";
    private static volatile boolean loaded = false;
    private static volatile boolean available = false;
    private static volatile String loadError = null;

    private static synchronized void ensureLibraryLoaded() {
        if (loaded) return;
        loaded = true;
        try {
            System.loadLibrary("MNN");
            System.loadLibrary("MNN_Express");
            System.loadLibrary("llm");
            System.loadLibrary("mnn_meiki");
            available = true;
        }
        catch (Throwable t) {
            available = false;
            loadError = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            Log.e(TAG, "Failed to load MNN LLM native libraries", t);
        }
    }

    public static boolean isNativeAvailable() {
        ensureLibraryLoaded();
        return available;
    }

    public static String getLoadError() {
        ensureLibraryLoaded();
        return loadError;
    }

    public static int load(String configPath, String mmapDir) {
        ensureLibraryLoaded();
        if (!available) return -1;
        return nativeLoad(configPath, mmapDir != null ? mmapDir : "");
    }

    public static void unload() {
        if (!available) return;
        nativeUnload();
    }

    public static int setSystemPrompt(String systemPrompt) {
        if (!available) return -1;
        return nativeSetSystemPrompt(systemPrompt != null ? systemPrompt : "");
    }

    public static String generate(String userPrompt, int maxTokens) {
        if (!available) return "";
        return nativeGenerate(userPrompt != null ? userPrompt : "", maxTokens);
    }

    private static native int nativeLoad(String configPath, String mmapDir);
    private static native void nativeUnload();
    private static native int nativeSetSystemPrompt(String systemPrompt);
    private static native String nativeGenerate(String userPrompt, int maxTokens);
}
