package com.example.redmirawinspector;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;

import com.tssystems.Libraw;

/**
 * LibRaw DNG decoder.
 *
 * The high-bit-depth API returns interleaved, unsigned 16-bit sRGB samples
 * (R,G,B,R,G,B...). These samples are passed directly to the existing 16-bit
 * film processor; no intermediate Bitmap or JPEG is created.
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

    private static void configureOutput(int bitsPerSample) {
        Libraw.setHalfSize(false);
        Libraw.setFbddNoiseReduction(0); // Disabled for the detail-preservation baseline.
        Libraw.setOutputBps(bitsPerSample);
        Libraw.setOutputColorSpace(1); // LibRaw COLORSPACE_SRGB
        Libraw.setAutoWhitebalance(false); // Use the camera's recorded white balance, like dcraw -w.
        // Match Darkroom-Windows' dcraw default: keep histogram auto-brightening enabled.
        Libraw.setAutoBrightness(true);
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
