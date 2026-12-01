package com.example.redmirawinspector;

import android.graphics.Bitmap;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;

import com.tssystems.Libraw;

/**
 * LibRaw DNG decoder.
 *
 * The high-bit-depth API returns interleaved, unsigned 16-bit sRGB samples
 * (R,G,B,R,G,B...). The existing JPEG bridge remains temporarily for the
 * current 8-bit film pipeline; step 2 will connect the 16-bit samples directly
 * to the film processor so they are not quantized through an intermediate JPEG.
 */
final class RawDngDecoder {
    static final class DecodedRgb16 {
        final int width;
        final int height;
        /** Interleaved unsigned RGB samples; read each value with (sample & 0xffff). */
        final short[] pixels;

        DecodedRgb16(int width, int height, short[] pixels) {
            this.width = width;
            this.height = height;
            this.pixels = pixels;
        }
    }

    private RawDngDecoder() { }

    /**
     * Demosaics a DNG to 16-bit-per-channel sRGB.
     *
     * The returned short values are unsigned 16-bit code values stored in Java's
     * signed-short container. This method deliberately does not create a Bitmap
     * or JPEG, both of which would discard the extra precision.
     */
    static DecodedRgb16 decodeToRgb16(File dngFile) throws IOException {
        validateInput(dngFile);
        short[] pixels = null;
        try {
            int openResult = Libraw.open(dngFile.getAbsolutePath());
            if (openResult != 0) {
                throw new IOException("LibRaw could not open DNG (code " + openResult + ")");
            }

            configureOutput(16);
            pixels = Libraw.getPixels16();
            if (pixels == null) {
                throw new IOException("LibRaw could not produce 16-bit RGB output");
            }

            int width = Libraw.getBitmapWidth();
            int height = Libraw.getBitmapHeight();
            long expectedSamples = (long) width * height * 3L;
            if (width <= 0 || height <= 0 || expectedSamples != pixels.length) {
                throw new IOException("LibRaw returned invalid 16-bit RGB dimensions or sample count");
            }

            RawExposure.normalize(pixels);
            DecodedRgb16 result = new DecodedRgb16(width, height, pixels);
            pixels = null; // Ownership transfers to the caller.
            return result;
        } catch (OutOfMemoryError error) {
            throw new IOException("Not enough memory to decode 16-bit RAW pixels", error);
        } finally {
            if (pixels != null) Arrays.fill(pixels, (short) 0);
            cleanupLibraw();
        }
    }

    /**
     * Compatibility bridge for the current 8-bit film pipeline.
     * Step 2 will remove this intermediate JPEG when Pipeline accepts RGB16.
     */
    static void decodeToJpeg(File dngFile, File jpegFile) throws IOException {
        validateInput(dngFile);
        Bitmap bitmap = null;
        int[] pixels = null;
        try {
            int openResult = Libraw.open(dngFile.getAbsolutePath());
            if (openResult != 0) {
                throw new IOException("LibRaw could not open DNG (code " + openResult + ")");
            }

            configureOutput(8);
            int[] rgb = Libraw.getPixels8();
            if (rgb == null) {
                throw new IOException("LibRaw could not demosaic this DNG");
            }
            int width = Libraw.getBitmapWidth();
            int height = Libraw.getBitmapHeight();
            if (width <= 0 || height <= 0 || (long) width * height != rgb.length) {
                throw new IOException("LibRaw returned invalid decoded image dimensions");
            }

            bitmap = Bitmap.createBitmap(rgb, width, height, Bitmap.Config.ARGB_8888);
            File parent = jpegFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("Cannot create RAW decode working directory");
            }
            try (FileOutputStream output = new FileOutputStream(jpegFile)) {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 100, output)) {
                    throw new IOException("Could not encode LibRaw output as JPEG");
                }
                output.flush();
            }
            if (!jpegFile.isFile() || jpegFile.length() == 0) {
                throw new IOException("LibRaw JPEG output is empty");
            }
        } catch (OutOfMemoryError error) {
            throw new IOException("Not enough memory to decode full-resolution DNG", error);
        } finally {
            if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
            cleanupLibraw();
        }
    }

    private static void configureOutput(int bitsPerSample) {
        Libraw.setHalfSize(false);
        Libraw.setOutputBps(bitsPerSample);
        Libraw.setOutputColorSpace(1); // LibRaw COLORSPACE_SRGB
        Libraw.setAutoWhitebalance(true);
        Libraw.setAutoBrightness(false);
        Libraw.setUseCameraMatrix(1);
    }

    private static void validateInput(File dngFile) throws IOException {
        if (dngFile == null || !dngFile.isFile() || dngFile.length() <= 0) {
            throw new IOException("DNG input is missing or empty");
        }
    }

    private static void cleanupLibraw() {
        try {
            Libraw.cleanup();
        } catch (UnsatisfiedLinkError ignored) {
            // A failed library load is reported by the original call site.
        }
    }
}
