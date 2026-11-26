/* Darkroom - on-camera film "develop" app for old Sony Android cameras.
 * Copyright (C) 2026 Darkroom contributors
 * Licensed under the GNU General Public License version 2 or later. See LICENSE. */
package org.darkroom;

/**
 * Area resampling helpers used by the strip-based half-pixel-count export path.
 * The output dimensions are scaled by sqrt(1/2), preserving aspect ratio while
 * reducing total pixels by 50% rather than reducing each dimension by 50%.
 */
final class PixelResampler {
    private static final double HALF_PIXEL_SCALE = 1.0 / Math.sqrt(2.0);

    private PixelResampler() { }

    static int halfDimension(int sourceDimension) {
        if (sourceDimension <= 0) throw new IllegalArgumentException("Invalid source dimension");
        return Math.max(1, (int) Math.round(sourceDimension * HALF_PIXEL_SCALE));
    }

    /**
     * Area-averages a strip of output rows from a source image. Source pixels outside the
     * supplied source-row window are never accessed. The horizontal and vertical mappings
     * use the exact source/output dimension ratios, so odd dimensions and strip boundaries
     * do not accumulate rounding errors.
     */
    static void resampleRows(int[] source, int sourceWidth, int sourceHeight, int sourceTop,
            int sourceRowCount, int[] output, int outputWidth, int outputTop, int outputRows,
            int outputHeight) {
        if (source == null || output == null || sourceWidth <= 0 || sourceHeight <= 0
                || outputWidth <= 0 || outputHeight <= 0 || sourceTop < 0
                || outputTop < 0 || outputRows < 0 || outputTop + outputRows > outputHeight
                || sourceRowCount < 0 || sourceTop + sourceRowCount > sourceHeight
                || (long) source.length < (long) sourceWidth * sourceRowCount
                || (long) output.length < (long) outputWidth * outputRows) {
            throw new IllegalArgumentException("Invalid resampling arguments");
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
                        red += ((pixel >>> 16) & 255) * weight;
                        green += ((pixel >>> 8) & 255) * weight;
                        blue += (pixel & 255) * weight;
                        total += weight;
                    }
                }
                int r = clamp((int) Math.round(red / total));
                int g = clamp((int) Math.round(green / total));
                int b = clamp((int) Math.round(blue / total));
                output[outRow + ox] = 0xff000000 | (r << 16) | (g << 8) | b;
            }
        }
    }

    private static int clamp(int value) {
        return Math.max(0, Math.min(255, value));
    }
}
