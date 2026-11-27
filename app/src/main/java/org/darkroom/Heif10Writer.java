/*
 * Darkroom Phone software HEIF writer using bundled libheif + x265 Main 10.
 * Copyright (C) 2026 Darkroom contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package org.darkroom;

import java.io.File;
import java.io.IOException;

/**
 * Streaming 10-bit HEIC writer. Film-processed 16-bit sRGB rows are converted
 * natively to 10-bit BT.709 YCbCr and encoded by the bundled software x265 encoder.
 */
public final class Heif10Writer implements AutoCloseable {
    private static final boolean NATIVE_AVAILABLE;

    static {
        boolean available = false;
        try {
            System.loadLibrary("darkroom_heif");
            available = nativeIsAvailable();
        } catch (LinkageError | RuntimeException ignored) {
            available = false;
        }
        NATIVE_AVAILABLE = available;
    }

    private long nativeHandle;

    public static boolean isEncoderAvailable() {
        return NATIVE_AVAILABLE;
    }

    /** x265 has no device-codec size restriction; HEVC dimensions must be even. */
    public static boolean isEncoderAvailable(int width, int height) {
        return NATIVE_AVAILABLE && width >= 16 && height >= 16
                && (width & 1) == 0 && (height & 1) == 0;
    }

    public Heif10Writer(File output, int width, int height) throws IOException {
        if (output == null) throw new IOException("HEIF output file is unavailable");
        if (!isEncoderAvailable(width, height)) {
            throw new IOException("Bundled x265 HEVC Main 10 encoder is unavailable for "
                    + width + "x" + height);
        }
        nativeHandle = nativeCreate(output.getAbsolutePath(), width, height);
        if (nativeHandle == 0) throw new IOException("Could not initialize x265 HEIF encoder");
    }

    /** Feed consecutive rows of interleaved unsigned RGB16 sRGB samples. */
    public void writeRows(short[] rgb, int offset, int rows, int y0) throws IOException {
        if (nativeHandle == 0) throw new IOException("HEIF writer is closed");
        if (rgb == null || rows <= 0 || (rows & 1) != 0 || (y0 & 1) != 0 || offset < 0) {
            throw new IOException("Invalid HEIF RGB16 rows");
        }
        String error = nativeWriteRows(nativeHandle, rgb, offset, rows, y0);
        if (error != null) throw new IOException(error);
    }

    public void finish() throws IOException {
        if (nativeHandle == 0) throw new IOException("HEIF writer is closed");
        long handle = nativeHandle;
        nativeHandle = 0;
        String error;
        try {
            error = nativeFinish(handle);
        } finally {
            nativeDestroy(handle);
        }
        if (error != null) throw new IOException(error);
    }

    /** Release native buffers after cancellation or an earlier pipeline failure. */
    @Override
    public void close() {
        long handle = nativeHandle;
        nativeHandle = 0;
        if (handle != 0) nativeDestroy(handle);
    }

    private static native boolean nativeIsAvailable();
    private static native long nativeCreate(String outputPath, int width, int height) throws IOException;
    private static native String nativeWriteRows(long handle, short[] rgb, int offset, int rows, int y0);
    private static native String nativeFinish(long handle);
    private static native void nativeDestroy(long handle);
}
