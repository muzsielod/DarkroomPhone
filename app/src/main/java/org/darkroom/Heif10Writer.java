/*
 * Darkroom Phone software HEIF writer using bundled libheif + x265 Main 10.
 * Copyright (C) 2026 Darkroom contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package org.darkroom;

import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.os.Build;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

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

    private static volatile String lastVerification = "No HEIF output verified in this app session";

    private long nativeHandle;
    private static volatile String lastStage = "not started";
    private final int width;
    private final int height;
    private int sampledInputMax;
    private long sampledInputSum;
    private long sampledInputCount;

    public static boolean isEncoderAvailable() {
        return NATIVE_AVAILABLE;
    }

    /** Result of the most recent on-device HEIF decode verification. */
    public static String getLastVerification() {
        return lastVerification;
    }

    /** Preserve failures from film processing that occur between HEIF row writes. */
    public static void recordPipelineFailure(Throwable error) {
        if (error == null || !lastVerification.startsWith("HEIF encoding in progress")) return;
        lastVerification = "FAILED outside HEIF encoder after " + lastStage + ": "
                + error.getClass().getSimpleName() + ": " + error.getMessage();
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
        this.width = width;
        this.height = height;
        sampledInputMax = 0;
        sampledInputSum = 0;
        sampledInputCount = 0;
        lastStage = "native encoder initialized";
        lastVerification = "HEIF encoding in progress (" + width + "x" + height + "): " + lastStage;
        nativeHandle = nativeCreate(output.getAbsolutePath(), width, height);
        if (nativeHandle == 0) throw new IOException("Could not initialize x265 HEIF encoder");
    }

    /** Feed consecutive rows of interleaved unsigned RGB16 sRGB samples. */
    public void writeRows(short[] rgb, int offset, int rows, int y0) throws IOException {
        if (nativeHandle == 0) throw new IOException("HEIF writer is closed");
        if (rgb == null || rows <= 0 || (rows & 1) != 0 || (y0 & 1) != 0 || offset < 0) {
            throw new IOException("Invalid HEIF RGB16 rows");
        }
        // Keep a sparse reference sample of the actual developed RGB16 pixels.
        // The post-encode decoder check uses this to distinguish a black HEIF
        // result from an intentionally dark source image.
        int pixels = rows * width;
        for (int pixel = 0; pixel < pixels; pixel += 32) {
            int p = offset + pixel * 3;
            int r = rgb[p] & 0xffff;
            int g = rgb[p + 1] & 0xffff;
            int b = rgb[p + 2] & 0xffff;
            sampledInputMax = Math.max(sampledInputMax, Math.max(r, Math.max(g, b)));
            sampledInputSum += (long) r + g + b;
            sampledInputCount += 3;
        }
        lastStage = "encoding rows " + y0 + "-" + (y0 + rows);
        lastVerification = "HEIF encoding in progress (" + width + "x" + height + "): " + lastStage;
        try {
            String error = nativeWriteRows(nativeHandle, rgb, offset, rows, y0);
            if (error != null) {
                lastVerification = "FAILED during " + lastStage + ": " + error;
                throw new IOException(error);
            }
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException | LinkageError e) {
            lastVerification = "FAILED during " + lastStage + ": "
                    + e.getClass().getSimpleName() + ": " + e.getMessage();
            throw new IOException("HEIF native row encoding failed: " + e.getMessage(), e);
        }
    }

    public void finish() throws IOException {
        if (nativeHandle == 0) throw new IOException("HEIF writer is closed");
        long handle = nativeHandle;
        nativeHandle = 0;
        String error;
        lastStage = "finalizing HEVC bitstream and HEIF container";
        lastVerification = "HEIF encoding in progress (" + width + "x" + height + "): " + lastStage;
        try {
            error = nativeFinish(handle);
        } catch (RuntimeException | LinkageError e) {
            lastVerification = "FAILED during " + lastStage + ": "
                    + e.getClass().getSimpleName() + ": " + e.getMessage();
            throw new IOException("HEIF native finalization failed: " + e.getMessage(), e);
        } finally {
            nativeDestroy(handle);
        }
        if (error != null) {
            lastVerification = "FAILED during " + lastStage + ": " + error;
            throw new IOException(error);
        }
        lastStage = "container finalized; Android decode verification pending";
        lastVerification = "HEIF encoded; awaiting Android decode verification (" + width + "x" + height + ")";
    }


    /**
     * Decode the finished HEIF with Android's own image decoder before publishing it.
     * This catches the failure mode where libheif/x265 writes a file successfully
     * but Android decodes its pixels as black.
     */
    public void verifyOutput(File output) throws IOException {
        lastStage = "Android ImageDecoder verification";
        lastVerification = "HEIF verification in progress (" + width + "x" + height + ")";
        if (Build.VERSION.SDK_INT < 28) {
            lastVerification = "SKIPPED: Android ImageDecoder requires API 28+";
            return;
        }
        Bitmap bitmap = null;
        try {
            if (output == null || !output.isFile() || output.length() < 128) {
                throw new IOException("HEIF writer produced a missing or empty file");
            }
            ImageDecoder.Source source = ImageDecoder.createSource(output);
            bitmap = ImageDecoder.decodeBitmap(source, (decoder, info, ignored) -> {
                int sourceWidth = info.getSize().getWidth();
                int sourceHeight = info.getSize().getHeight();
                double scale = Math.min(1.0, 384.0 / Math.max(sourceWidth, sourceHeight));
                int targetWidth = Math.max(1, (int) Math.round(sourceWidth * scale));
                int targetHeight = Math.max(1, (int) Math.round(sourceHeight * scale));
                decoder.setTargetSize(targetWidth, targetHeight);
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            });

            // ImageDecoder may return a 10-bit/wide-gamut bitmap whose native
            // pixel-read path is not accepted by Bitmap.getPixel/getPixels on some
            // vendor Android builds. Normalize to ordinary software ARGB_8888 before
            // inspecting pixels; this is verification only and does not alter output.
            Bitmap argbBitmap = bitmap.copy(Bitmap.Config.ARGB_8888, false);
            if (argbBitmap == null) {
                throw new IOException("Android decoded HEIF but could not convert its bitmap to ARGB_8888");
            }
            int decodedMax = 0;
            long decodedLumaSum = 0;
            long decodedCount = 0;
            try {
                int bitmapWidth = argbBitmap.getWidth();
                int bitmapHeight = argbBitmap.getHeight();
                int rowBytes = argbBitmap.getRowBytes();
                if (argbBitmap.getConfig() != Bitmap.Config.ARGB_8888 || (rowBytes & 3) != 0
                        || rowBytes < bitmapWidth * 4) {
                    throw new IOException("Android returned an unexpected verification bitmap layout");
                }
                // Avoid Bitmap.getPixels(): some Xiaomi Android 16 bitmap paths
                // reject that JNI readback even after an ARGB_8888 copy. Read the
                // software bitmap's native pixel buffer instead, respecting stride.
                ByteBuffer pixelBuffer = ByteBuffer.allocate(
                        Math.multiplyExact(rowBytes, bitmapHeight)).order(ByteOrder.nativeOrder());
                argbBitmap.copyPixelsToBuffer(pixelBuffer);
                pixelBuffer.rewind();
                int rowStrideInts = rowBytes / 4;
                for (int y = 0; y < bitmapHeight; y++) {
                    for (int x = 0; x < bitmapWidth; x++) {
                        int color = pixelBuffer.getInt((y * rowStrideInts + x) * 4);
                        int r = (color >>> 16) & 0xff;
                        int g = (color >>> 8) & 0xff;
                        int b = color & 0xff;
                        decodedMax = Math.max(decodedMax, Math.max(r, Math.max(g, b)));
                        decodedLumaSum += (77L * r + 150L * g + 29L * b + 128L) >> 8;
                        decodedCount++;
                    }
                }
            } catch (ArithmeticException e) {
                throw new IOException("Decoded HEIF bitmap dimensions overflow pixel buffer", e);
            } finally {
                argbBitmap.recycle();
            }

            double inputMean8 = sampledInputCount == 0
                    ? 0.0 : sampledInputSum / (double) sampledInputCount / 257.0;
            double decodedMean = decodedCount == 0
                    ? 0.0 : decodedLumaSum / (double) decodedCount;
            String result = String.format(java.util.Locale.US,
                    "PASSED: %dx%d HEIF decoded to %dx%d; input RGB16 max=%d mean=%.1f/255; decoded max=%d mean=%.2f/255; file=%d bytes",
                    width, height, bitmap.getWidth(), bitmap.getHeight(),
                    sampledInputMax, inputMean8, decodedMax, decodedMean, output.length());

            if (sampledInputMax > 2048 && inputMean8 >= 4.0
                    && decodedMax <= 3 && decodedMean < 0.5) {
                lastVerification = "FAILED: " + result
                        + " — decoded image is black although the developed RGB16 input is not";
                throw new IOException("HEIF post-encode verification decoded a black image "
                        + "(input RGB16 mean=" + String.format(java.util.Locale.US, "%.1f", inputMean8)
                        + "/255, decoded mean=" + String.format(java.util.Locale.US, "%.2f", decodedMean)
                        + "/255, decoded max=" + decodedMax + ")");
            }
            lastStage = "Android ImageDecoder verification passed";
            lastVerification = result;
        } catch (IOException e) {
            lastStage = "Android ImageDecoder verification failed";
            lastVerification = "FAILED: Android could not verify HEIF output: " + e.getMessage();
            throw e;
        } catch (RuntimeException e) {
            lastStage = "Android ImageDecoder verification failed";
            lastVerification = "FAILED: Android HEIF decode error: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage();
            throw new IOException("Android could not decode the generated HEIF: "
                    + e.getMessage(), e);
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }

    /** Release native buffers after cancellation or an earlier pipeline failure. */
    @Override
    public void close() {
        long handle = nativeHandle;
        nativeHandle = 0;
        if (handle != 0) {
            if (lastVerification.startsWith("HEIF encoding in progress")) {
                lastVerification = "FAILED: HEIF writer closed before finish; last stage: " + lastStage;
            }
            nativeDestroy(handle);
        }
    }

    private static native boolean nativeIsAvailable();
    private static native long nativeCreate(String outputPath, int width, int height) throws IOException;
    private static native String nativeWriteRows(long handle, short[] rgb, int offset, int rows, int y0);
    private static native String nativeFinish(long handle);
    private static native void nativeDestroy(long handle);
}
