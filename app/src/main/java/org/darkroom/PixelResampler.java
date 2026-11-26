/* Darkroom - on-camera film "develop" app for old Sony Android cameras.
 * Copyright (C) 2026 Darkroom contributors
 * Licensed under the GNU General Public License version 2 or later. See LICENSE. */
package org.darkroom;

/** Strip-based area resampling for reduced-pixel-count JPEG exports. */
final class PixelResampler {
    private static final double HALF_PIXEL_SCALE = 1.0 / Math.sqrt(2.0);
    private static final int[] SRGB_TO_LINEAR = new int[256];
    private static final int[] LINEAR_TO_SRGB = new int[65536];

    static {
        for (int i = 0; i < 256; i++) {
            double c = i / 255.0;
            double linear = c <= 0.04045 ? c / 12.92
                    : Math.pow((c + 0.055) / 1.055, 2.4);
            SRGB_TO_LINEAR[i] = (int) Math.round(linear * 65535.0);
        }
        for (int i = 0; i < 65536; i++) {
            double linear = i / 65535.0;
            double c = linear <= 0.0031308 ? linear * 12.92
                    : 1.055 * Math.pow(linear, 1.0 / 2.4) - 0.055;
            LINEAR_TO_SRGB[i] = clamp8((int) Math.round(c * 255.0));
        }
    }

    private PixelResampler() { }

    static int halfDimension(int sourceDimension) {
        if (sourceDimension <= 0) throw new IllegalArgumentException("Invalid source dimension");
        return Math.max(1, (int) Math.round(sourceDimension * HALF_PIXEL_SCALE));
    }

    static void resampleRows(int[] source, int sourceWidth, int sourceHeight, int sourceTop,
            int sourceRowCount, int[] output, int outputWidth, int outputTop, int outputRows,
            int outputHeight) {
        resampleRowsInternal(source, sourceWidth, sourceHeight, sourceTop, sourceRowCount,
                output, outputWidth, outputTop, outputRows, outputHeight, false);
    }

    /** Area-averages sRGB source pixels in linear light to avoid gamma-space darkening. */
    static void resampleRowsLinear(int[] source, int sourceWidth, int sourceHeight, int sourceTop,
            int sourceRowCount, int[] output, int outputWidth, int outputTop, int outputRows,
            int outputHeight) {
        resampleRowsInternal(source, sourceWidth, sourceHeight, sourceTop, sourceRowCount,
                output, outputWidth, outputTop, outputRows, outputHeight, true);
    }

    private static void resampleRowsInternal(int[] source, int sourceWidth, int sourceHeight,
            int sourceTop, int sourceRowCount, int[] output, int outputWidth, int outputTop,
            int outputRows, int outputHeight, boolean linearLight) {
        if (source == null || output == null || sourceWidth <= 0 || sourceHeight <= 0
                || outputWidth <= 0 || outputHeight <= 0 || sourceTop < 0
                || outputTop < 0 || outputRows < 0 || outputTop + outputRows > outputHeight
                || sourceRowCount < 0 || sourceTop + sourceRowCount > sourceHeight
                || (long) source.length < (long) sourceWidth * sourceRowCount
                || (long) output.length < (long) outputWidth * outputRows) {
            throw new IllegalArgumentException("Invalid resampling arguments");
        }
        if (linearLight && sourceWidth == outputWidth * 2
                && sourceHeight == outputHeight * 2) {
            for (int oy = outputTop; oy < outputTop + outputRows; oy++) {
                int sourceY = (oy * 2) - sourceTop;
                if (sourceY < 0 || sourceY + 1 >= sourceRowCount) {
                    throw new IllegalArgumentException("Source row window does not cover 2x2 output");
                }
                int row0 = sourceY * sourceWidth;
                int row1 = row0 + sourceWidth;
                int outputRow = (oy - outputTop) * outputWidth;
                for (int ox = 0; ox < outputWidth; ox++) {
                    int sx = ox * 2;
                    int p0 = source[row0 + sx], p1 = source[row0 + sx + 1];
                    int p2 = source[row1 + sx], p3 = source[row1 + sx + 1];
                    int r = LINEAR_TO_SRGB[clamp16((SRGB_TO_LINEAR[(p0 >>> 16) & 255]
                            + SRGB_TO_LINEAR[(p1 >>> 16) & 255]
                            + SRGB_TO_LINEAR[(p2 >>> 16) & 255]
                            + SRGB_TO_LINEAR[(p3 >>> 16) & 255] + 2) / 4)];
                    int g = LINEAR_TO_SRGB[clamp16((SRGB_TO_LINEAR[(p0 >>> 8) & 255]
                            + SRGB_TO_LINEAR[(p1 >>> 8) & 255]
                            + SRGB_TO_LINEAR[(p2 >>> 8) & 255]
                            + SRGB_TO_LINEAR[(p3 >>> 8) & 255] + 2) / 4)];
                    int b = LINEAR_TO_SRGB[clamp16((SRGB_TO_LINEAR[p0 & 255]
                            + SRGB_TO_LINEAR[p1 & 255]
                            + SRGB_TO_LINEAR[p2 & 255]
                            + SRGB_TO_LINEAR[p3 & 255] + 2) / 4)];
                    output[outputRow + ox] = 0xff000000 | (r << 16) | (g << 8) | b;
                }
            }
            return;
        }

        double xScale = sourceWidth / (double) outputWidth;
        double yScale = sourceHeight / (double) outputHeight;

        for (int oy = outputTop; oy < outputTop + outputRows; oy++) {
            double y0 = oy * yScale;
            double y1 = (oy + 1) * yScale;
            int sy0 = (int) Math.floor(y0);
            int sy1 = Math.min(sourceHeight, (int) Math.ceil(y1));
            int outRow = (oy - outputTop) * outputWidth;
            for (int ox = 0; ox < outputWidth; ox++) {
                double x0 = ox * xScale;
                double x1 = (ox + 1) * xScale;
                int sx0 = (int) Math.floor(x0);
                int sx1 = Math.min(sourceWidth, (int) Math.ceil(x1));
                double red = 0.0, green = 0.0, blue = 0.0, total = 0.0;
                for (int sy = sy0; sy < sy1; sy++) {
                    double wy = Math.min(y1, sy + 1.0) - Math.max(y0, sy);
                    int localY = sy - sourceTop;
                    if (localY < 0 || localY >= sourceRowCount) {
                        throw new IllegalArgumentException("Source row window does not cover requested output");
                    }
                    int sourceRow = localY * sourceWidth;
                    for (int sx = sx0; sx < sx1; sx++) {
                        double wx = Math.min(x1, sx + 1.0) - Math.max(x0, sx);
                        double weight = wx * wy;
                        int pixel = source[sourceRow + sx];
                        int r = (pixel >>> 16) & 255;
                        int g = (pixel >>> 8) & 255;
                        int b = pixel & 255;
                        if (linearLight) {
                            red += SRGB_TO_LINEAR[r] * weight;
                            green += SRGB_TO_LINEAR[g] * weight;
                            blue += SRGB_TO_LINEAR[b] * weight;
                        } else {
                            red += r * weight;
                            green += g * weight;
                            blue += b * weight;
                        }
                        total += weight;
                    }
                }
                int r, g, b;
                if (linearLight) {
                    r = LINEAR_TO_SRGB[clamp16((int) Math.round(red / total))];
                    g = LINEAR_TO_SRGB[clamp16((int) Math.round(green / total))];
                    b = LINEAR_TO_SRGB[clamp16((int) Math.round(blue / total))];
                } else {
                    r = clamp8((int) Math.round(red / total));
                    g = clamp8((int) Math.round(green / total));
                    b = clamp8((int) Math.round(blue / total));
                }
                output[outRow + ox] = 0xff000000 | (r << 16) | (g << 8) | b;
            }
        }
    }

    private static int clamp8(int value) {
        return Math.max(0, Math.min(255, value));
    }

    private static int clamp16(int value) {
        return Math.max(0, Math.min(65535, value));
    }
}
