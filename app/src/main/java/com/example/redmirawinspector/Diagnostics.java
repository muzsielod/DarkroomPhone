package com.example.redmirawinspector;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Persistent, private diagnostic journal for camera capture and RAW development. */
final class Diagnostics {
    private static final String TAG = "DarkroomDiagnostics";
    private static final String FILE_NAME = "darkroom-diagnostics.log";
    private static final int MAX_BYTES = 1024 * 1024;

    private Diagnostics() { }

    static synchronized void log(Context context, String message) {
        if (context == null || message == null) return;
        String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date()) + " | " + message + "\n";
        append(context, line);
        Log.i(TAG, message);
    }

    static synchronized void log(Context context, String message, Throwable error) {
        if (context == null) return;
        StringWriter trace = new StringWriter();
        if (error != null) error.printStackTrace(new PrintWriter(trace));
        String full = message + (error == null ? "" : "\n" + trace);
        String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date()) + " | " + full + "\n";
        append(context, line);
        Log.e(TAG, message, error);
    }

    private static void append(Context context, String text) {
        try {
            File file = new File(context.getFilesDir(), FILE_NAME);
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write(bytes);
                out.flush();
            }
            if (file.length() > MAX_BYTES) {
                byte[] all;
                try (FileInputStream in = new FileInputStream(file)) {
                    all = new byte[(int) Math.min(file.length(), MAX_BYTES)];
                    int offset = 0, count;
                    while (offset < all.length && (count = in.read(all, offset, all.length - offset)) > 0) {
                        offset += count;
                    }
                    if (offset < all.length) all = java.util.Arrays.copyOf(all, offset);
                }
                int start = 0;
                while (start < all.length && all[start] != '\n') start++;
                if (start < all.length) start++;
                try (FileOutputStream out = new FileOutputStream(file, false)) {
                    out.write(all, start, all.length - start);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Could not persist diagnostic entry", e);
        }
    }

    static synchronized String read(Context context) {
        File file = new File(context.getFilesDir(), FILE_NAME);
        if (!file.isFile()) return "No diagnostic events recorded yet.";
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] data = new byte[(int) Math.min(file.length(), MAX_BYTES)];
            int offset = 0, count;
            while (offset < data.length && (count = in.read(data, offset, data.length - offset)) > 0) {
                offset += count;
            }
            return new String(data, 0, offset, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "Could not read diagnostic log: " + e;
        }
    }
}
