package com.example.redmirawinspector;

import android.graphics.Bitmap;

import com.tssystems.Libraw;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;

/**
 * DNG-to-sRGB-JPEG bridge used before the existing Darkroom JPEG film pipeline.
 *
 * LibRaw currently returns an 8-bit sRGB bitmap through its Android JNI bridge.
 * This is a functional first decoder integration, not the final high-bit-depth
 * RAW processing path; the latter needs a 16-bit/float pixel interface in the
 * film pipeline rather than routing through Android's 8-bit Bitmap/JPEG APIs.
 */
final class RawDngDecoder {
    private RawDngDecoder() { }

    static void decodeToJpeg(File dngFile, File jpegFile) throws IOException {
        if (dngFile == null || !dngFile.isFile() || dngFile.length() <= 0) {
            throw new IOException("DNG input is missing or empty");
        }

        Bitmap bitmap = null;
        int[] pixels = null;
        try {
            int openResult = Libraw.open(dngFile.getAbsolutePath());
            if (openResult != 0) {
                throw new IOException("LibRaw could not open DNG (code " + openResult + ")");
            }

            // Develop to sRGB using the camera white balance and camera matrix.
            Libraw.setHalfSize(false);
            Libraw.setOutputBps(8);
            Libraw.setOutputColorSpace(1); // LibRaw COLORSPACE_SRGB
            Libraw.setAutoWhitebalance(true);
            Libraw.setAutoBrightness(false);
            Libraw.setUseCameraMatrix(1);

            pixels = Libraw.getPixels8();
            if (pixels == null) {
                throw new IOException("LibRaw could not demosaic this DNG");
            }
            // The JNI bridge exposes dimensions through its decoded-image pointer.
            // Do not call these accessors unless getPixels8() succeeded.
            int width = Libraw.getBitmapWidth();
            int height = Libraw.getBitmapHeight();
            if (width <= 0 || height <= 0 || (long) width * height != pixels.length) {
                throw new IOException("LibRaw returned invalid decoded image dimensions");
            }

            bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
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
            if (pixels != null) Arrays.fill(pixels, 0);
            try {
                Libraw.cleanup();
            } catch (UnsatisfiedLinkError ignored) {
                // A failed library load is reported by the original call site.
            }
        }
    }
}
