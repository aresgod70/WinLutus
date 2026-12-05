package com.winlator.runtime.controls;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** The few file helpers the controls need. */
final class FileUtils {
    private FileUtils() {}

    static String readString(File file) {
        try (InputStream in = new FileInputStream(file)) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        }
        catch (IOException e) {
            return "";
        }
    }

    static boolean writeString(File file, String data) {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        // write to a temporary file first so a crash never leaves half a profile
        File tmp = new File(file.getPath() + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(data.getBytes(StandardCharsets.UTF_8));
        }
        catch (IOException e) {
            tmp.delete();
            return false;
        }
        return tmp.renameTo(file) || (file.delete() && tmp.renameTo(file));
    }

    static boolean copy(File src, File dst) {
        try (InputStream in = new FileInputStream(src)) {
            return write(in, dst);
        }
        catch (IOException e) {
            return false;
        }
    }

    /** copies an asset file */
    static boolean copy(Context context, String assetPath, File dst) {
        try (InputStream in = context.getAssets().open(assetPath)) {
            return write(in, dst);
        }
        catch (IOException e) {
            return false;
        }
    }

    private static boolean write(InputStream in, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        try (OutputStream out = new FileOutputStream(dst)) {
            out.write(readAll(in));
        }
        return true;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[16384];
        int n;
        while ((n = in.read(chunk)) > 0) buffer.write(chunk, 0, n);
        return buffer.toByteArray();
    }
}
