/* Darkroom - 16-bit RAW film processing path.
 * Copyright (C) 2026 Darkroom contributors
 * Licensed under the GNU General Public License version 3 or later. See LICENSE. */
package org.darkroom;

/**
 * 16-bit sRGB film processor for LibRaw-developed RAW captures. It keeps interleaved unsigned
 * RGB samples at 16 bits through the complete film-effect chain. Existing 256-point profile
 * curves are piecewise-linearly interpolated to 65536 entries. Quantisation occurs only when
 * the completed pixels are handed to the 8-bit JPEG writer.
 *
 * The decoded source is kept in one short[] and processed in strips by Pipeline to bound peak
 * memory use on high-resolution captures.
 */
public final class FilmLook16 {
    private static final int MAX = 65535;
    private static final int[] SRGB_TO_LINEAR = makeSrgbToLinear();
    private static final int[] LINEAR_TO_SRGB = makeLinearToSrgb();
    private static final int GRAIN_GAIN_CENTER = 80;
    private static final int[] GRAIN_GAIN = makeGrainGainTable();

    private final int[] lutR = new int[65536], lutG = new int[65536], lutB = new int[65536];
    private final int[] satTab = new int[65536], grainTone = new int[256];
    private final int[] hueShiftTable = new int[1536], hueSatTable = new int[1536];
    private final int[] irM = new int[12], irScale = new int[256];
    private final int[] spat = new int[5], wl = new int[256], wc = new int[511];
    private final int[] xa, xb, xw;
    private final boolean bw, spectral, mixing, hueResponse;
    private final int bwWeightR, bwWeightG, bwWeightB;
    private final int seed, imgW, imgH, grainAmt, sharpAmt, shadowTone, highlightTone;
    private final int rh, mrr, mrg, mrb, mgr, mgg, mgb, mbr, mbg, mbb;
    private final int irG, irB, irR, grainColour, glowAmt, glowR, glowG, glowB;
    private final int glowRadius, halationThreshold, halationSoftness, halationBloom;
    private final GrainField grainMedium, grainCoarse;
    private int[] lumH, cbH, crH, cbT, crT, cbF, crF, lumBuf;
    private short[] glowR16, glowG16, glowB16;
    private int gw, gh;
    private int[] gx1, gx2, gwx;

    public FilmLook16(FilmStock stock, DevelopSettings settings, int seed, int width, int height) {
        if (stock == null || settings == null || width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Invalid 16-bit film processor configuration");
        }
        bw = stock.bw;
        spectral = stock.spectral;
        this.seed = seed;
        imgW = width;
        imgH = height;
        int[] bwWeights = FilmLook.monochromeWeights(stock, settings.bwFilter);
        bwWeightR = bwWeights[0]; bwWeightG = bwWeights[1]; bwWeightB = bwWeights[2];

        sharpAmt = Math.max(0, settings.detail - 50) * 2;
        shadowTone = settings.shadowTone;
        highlightTone = settings.highlightTone;
        int denoise = 24;
        rh = 1 + denoise * 3 / 100;
        double sigS = 0.5 + 0.6 * rh, sigL = 14 + denoise * 0.2, sigC = 8 + denoise * 0.3;
        for (int k = 0; k < spat.length; k++) spat[k] = (int) (256 * Math.exp(-k * k / (2 * sigS * sigS)));
        for (int i = 0; i < wl.length; i++) wl[i] = (int) (256 * Math.exp(-i * i / (2 * sigL * sigL)));
        for (int i = 0; i < wc.length; i++) wc[i] = (int) (256 * Math.exp(-i * i / (2 * sigC * sigC)));
        int halfWidth = (width + 1) >> 1;
        xa = new int[width]; xb = new int[width]; xw = new int[width];
        for (int x = 0; x < width; x++) {
            int a = (x - 1) >> 1;
            xa[x] = Math.max(0, Math.min(halfWidth - 1, a));
            xb[x] = Math.max(0, Math.min(halfWidth - 1, a + 1));
            xw[x] = (x & 1) == 0 ? 192 : 64;
        }

        grainAmt = settings.grain * 44 / 100;
        int mediumCell = FilmLook.grainCellForSize(width, height, stock.grainSize);
        grainMedium = grainAmt > 0
                ? new GrainField(width, mediumCell, seed ^ 0x6d2b79f5) : null;
        grainCoarse = grainAmt > 0
                ? new GrainField(width, Math.min(288, mediumCell * 3), seed ^ 0x4cf5ad43) : null;
        grainColour = (int) Math.round(256 * stock.grainColor);
        prepareGrainTone(stock);
        prepareColorTables(stock, settings);
        prepareSaturationTable(stock, settings);

        boolean hasHue = false;
        for (int i = 0; i < 8; i++) if (stock.hueShift[i] != 0 || stock.hueSat[i] != 0) hasHue = true;
        hueResponse = hasHue && !stock.bw;
        if (hueResponse) prepareHueResponse(stock);

        mrg = (int) Math.round(256 * stock.mixRG); mrb = (int) Math.round(256 * stock.mixRB);
        mgr = (int) Math.round(256 * stock.mixGR); mgb = (int) Math.round(256 * stock.mixGB);
        mbr = (int) Math.round(256 * stock.mixBR); mbg = (int) Math.round(256 * stock.mixBG);
        mrr = 256 - mrg - mrb; mgg = 256 - mgr - mgb; mbb = 256 - mbr - mbg;
        mixing = !stock.bw && (mrg != 0 || mrb != 0 || mgr != 0 || mgb != 0 || mbr != 0 || mbg != 0);

        irG = (int) Math.round(256 * stock.irGreen);
        irB = (int) Math.round(256 * stock.irBlue);
        irR = (int) Math.round(256 * stock.irRed);
        for (int i = 0; spectral && i < 256; i++) irScale[i] = (255 << 16) / (i + 64);
        for (int row = 0; row < 3; row++) {
            int sum = 0; double exact = 0;
            for (int i = 0; i < 4; i++) {
                irM[row * 4 + i] = (int) Math.round(256 * stock.irOut[row * 4 + i]);
                sum += irM[row * 4 + i]; exact += stock.irOut[row * 4 + i];
            }
            irM[row * 4 + 3] += (int) Math.round(256 * exact) - sum;
        }

        glowR = (int) Math.round(256 * stock.halationR);
        glowG = (int) Math.round(256 * stock.halationG);
        glowB = (int) Math.round(256 * stock.halationB);
        glowRadius = Math.max(1, (int) Math.round(stock.halationRadius * 800));
        halationThreshold = (int) Math.round(stock.halationThreshold * MAX);
        halationSoftness = (int) Math.round(stock.halationSoftness * MAX);
        halationBloom = (int) Math.round(stock.halationBloom * 256.0);
        glowAmt = settings.halation * 3000 / 100;
    }

    public boolean wantsGlow() { return glowAmt > 0; }
    public int margin() { return Math.max(2 * (rh + 1), sharpAmt > 0 ? 1 : 0); }

    /** Create the low-resolution secondary halation mask directly from the RGB16 source. */
    public void setGlowFromSource(short[] source, int width, int height) {
        if (glowAmt <= 0 || source == null || width != imgW || height != imgH
                || (long) width * height * 3L != source.length) return;
        int sample = 1, longSide = Math.max(width, height);
        while (longSide > 800L * sample && sample < (1 << 29)) sample <<= 1;
        gw = Math.max(1, (width + sample - 1) / sample);
        gh = Math.max(1, (height + sample - 1) / sample);
        int[] mask = new int[gw * gh];
        int low = Math.max(0, halationThreshold - halationSoftness / 2);
        int high = Math.min(MAX, halationThreshold + halationSoftness / 2);
        int span = Math.max(1, high - low);
        for (int y = 0; y < gh; y++) {
            int sy = Math.min(height - 1, y * sample + sample / 2);
            for (int x = 0; x < gw; x++) {
                int sx = Math.min(width - 1, x * sample + sample / 2);
                int p = (sy * width + sx) * 3;
                int r = u16(source[p]), g = u16(source[p + 1]), b = u16(source[p + 2]);
                if (spectral) {
                    long q = spectralPixel(r, g, b);
                    r = red(q); g = green(q); b = blue(q);
                }
                int lr = SRGB_TO_LINEAR[r], lg = SRGB_TO_LINEAR[g], lb = SRGB_TO_LINEAR[b];
                int lum = (int) (((long) 13933 * lr + (long) 46871 * lg + (long) 4732 * lb + 32768L) >> 16);
                int signal = (lum * 112 + Math.max(lr, Math.max(lg, lb)) * 144 + 128) >> 8;
                int t = clamp16((int) (((long) (signal - low) * MAX) / span));
                int smooth = (int) (((long) t * t * (3L * MAX - 2L * t) + 2147418112L) / 4294836225L);
                int energy = (int) (((long) smooth * signal + 32767L) / MAX);
                mask[y * gw + x] = (int) (((long) energy * 255L * 256L + 32767L) / MAX);
            }
        }
        int radius = Math.max(1, (int) Math.round(glowRadius * Math.max(gw, gh) / 800.0));
        int coreRadius = Math.max(1, Math.round(radius * 0.22f));
        int diffusionRadius = Math.max(coreRadius + 1,
                Math.round(radius * (0.55f + 0.35f * halationBloom / 256.0f)));
        int[] core = mask.clone();
        blur(core, gw, gh, coreRadius, 2);
        glowR16 = new short[mask.length]; glowG16 = new short[mask.length]; glowB16 = new short[mask.length];
        int diffusionWeight = halationBloom * 72 / 256;
        if (diffusionWeight > 0) blur(mask, gw, gh, diffusionRadius, 3);
        for (int i = 0; i < mask.length; i++) {
            int combinedQ8 = (core[i] * 184 + mask[i] * diffusionWeight + 128) >> 8;
            int energy = Math.min(MAX, (int) (((long) combinedQ8 * 257L * glowAmt + 32768L) >> 16));
            glowR16[i] = (short) LINEAR_TO_SRGB[clamp16((int) (((long) energy * glowR + 128) >> 8))];
            glowG16[i] = (short) LINEAR_TO_SRGB[clamp16((int) (((long) energy * glowG + 128) >> 8))];
            glowB16[i] = (short) LINEAR_TO_SRGB[clamp16((int) (((long) energy * glowB + 128) >> 8))];
        }
        prepareGlowSampling();
    }

    /** Process RGB16 strip data and emit final 8-bit ARGB rows for JPEG encoding. */
    /** Process RGB16 sRGB strips to the existing 8-bit ARGB JPEG path. */
    public void process(short[] input, int width, int inputRows, int topRows,
            int rows, int[] output, int y0) {
        processInternal(input, width, inputRows, topRows, rows, output, null, y0);
    }

    /** Process RGB16 sRGB strips and preserve all 16 output bits per colour channel. */
    public void processToRgb16(short[] input, int width, int inputRows, int topRows,
            int rows, short[] output, int y0) {
        processInternal(input, width, inputRows, topRows, rows, null, output, y0);
    }

    private void processInternal(short[] input, int width, int inputRows, int topRows,
            int rows, int[] output, short[] outputRgb16, int y0) {
        boolean argbOutput = output != null;
        if (input == null || width != imgW || inputRows <= 0 || topRows < 0 || rows < 0
                || topRows + rows > inputRows
                || input.length < (long) width * inputRows * 3L
                || (argbOutput && output.length < (long) width * rows)
                || (!argbOutput && (outputRgb16 == null
                        || outputRgb16.length < (long) width * rows * 3L))) {
            throw new IllegalArgumentException("Invalid RGB16 film strip");
        }
        chromaDenoise(input, width, inputRows);
        int[] lumIn = prepareLuminance(input, width, inputRows);
        int hw = (width + 1) >> 1, hr = (inputRows + 1) >> 1;

        for (int j = 0; j < rows; j++) {
            int ri = j + topRows, gy = y0 + j;
            if (grainAmt > 0) {
                grainMedium.prepareRow(gy);
                grainCoarse.prepareRow(gy);
            }
            int ca = Math.max(0, Math.min(hr - 1, (ri - 1) >> 1));
            int cb2 = Math.max(0, Math.min(hr - 1, ((ri - 1) >> 1) + 1));
            int cwy = (ri & 1) == 0 ? 192 : 64;
            int y1 = 0, y2 = 0, wy = 0;
            if (glowR16 != null) {
                int f = imgH > 1 ? (int) ((long) gy * (gh - 1) * 256 / (imgH - 1)) : 0;
                y1 = f >> 8; y2 = Math.min(y1 + 1, gh - 1); wy = f & 255;
            }
            for (int x = 0; x < width; x++) {
                int pos = (ri * width + x) * 3;
                int r = u16(input[pos]), g = u16(input[pos + 1]), b = u16(input[pos + 2]);
                int cb0 = ((-43 * r - 85 * g + 128 * b) >> 8) + 32768;
                int cr0 = ((128 * r - 107 * g - 21 * b) >> 8) + 32768;
                int x0 = xa[x], x1 = xb[x], wx = xw[x];
                int t0 = (cbF[ca * hw + x0] * (256 - wx) + cbF[ca * hw + x1] * wx) >> 8;
                int t1 = (cbF[cb2 * hw + x0] * (256 - wx) + cbF[cb2 * hw + x1] * wx) >> 8;
                int u0 = (crF[ca * hw + x0] * (256 - wx) + crF[ca * hw + x1] * wx) >> 8;
                int u1 = (crF[cb2 * hw + x0] * (256 - wx) + crF[cb2 * hw + x1] * wx) >> 8;
                int dcb = ((t0 * (256 - cwy) + t1 * cwy) >> 8) - cb0;
                int dcr = ((u0 * (256 - cwy) + u1 * cwy) >> 8) - cr0;
                r = clamp16(r + (359 * dcr >> 8));
                g = clamp16(g - ((88 * dcb + 183 * dcr) >> 8));
                b = clamp16(b + (454 * dcb >> 8));

                if (spectral) {
                    long q = spectralPixel(r, g, b);
                    r = red(q); g = green(q); b = blue(q);
                }
                if (mixing) {
                    int nr = (r * mrr + g * mrg + b * mrb) >> 8;
                    int ng = (r * mgr + g * mgg + b * mgb) >> 8;
                    int nb = (r * mbr + g * mbg + b * mbb) >> 8;
                    r = clamp16(nr); g = clamp16(ng); b = clamp16(nb);
                }

                int rr, gg, bb;
                if (bw) {
                    int l = monochromeLuma16(r, g, b);
                    rr = gg = bb = (lutR[l] + lutG[l] + lutB[l] + 1) / 3;
                } else {
                    rr = lutR[r]; gg = lutG[g]; bb = lutB[b];
                    int l = (77 * rr + 151 * gg + 28 * bb) >> 8;
                    int sv = satTab[l];
                    rr = clamp16(l + (((rr - l) * sv) >> 8));
                    gg = clamp16(l + (((gg - l) * sv) >> 8));
                    bb = clamp16(l + (((bb - l) * sv) >> 8));
                }
                r = rr; g = gg; b = bb;

                if (hueResponse) {
                    long q = applyHueResponse16(r, g, b);
                    r = red(q); g = green(q); b = blue(q);
                }

                int lum = (77 * r + 151 * g + 28 * b) >> 8;
                if (sharpAmt > 0) {
                    int blurred = (lumIn[Math.max(0, ri - 1) * width + x]
                            + lumIn[Math.min(inputRows - 1, ri + 1) * width + x]
                            + lumIn[ri * width + Math.max(0, x - 1)]
                            + lumIn[ri * width + Math.min(width - 1, x + 1)]) >> 2;
                    int delta = (lum - blurred) * sharpAmt / 100;
                    r = clamp16(r + delta); g = clamp16(g + delta); b = clamp16(b + delta);
                }

                if (shadowTone != 50 || highlightTone != 50) {
                    int lum8 = to8((77 * r + 151 * g + 28 * b) >> 8);
                    int shadow = shadowTone == 50 ? 0 : toneWeight(160 - lum8);
                    int highlight = highlightTone == 50 ? 0 : toneWeight(lum8 - 64);
                    int delta = (((shadowTone - 50) * 160 * shadow
                            + (highlightTone - 50) * 160 * highlight) >> 16) * 257;
                    r = clamp16(r + delta); g = clamp16(g + delta); b = clamp16(b + delta);
                }

                if (glowR16 != null) {
                    int xa0 = gx1[x], xb0 = gx2[x], glowWx = gwx[x];
                    int i00 = y1 * gw + xa0, i01 = y1 * gw + xb0;
                    int i10 = y2 * gw + xa0, i11 = y2 * gw + xb0;
                    int gr = lerp(u16(glowR16[i00]), u16(glowR16[i01]),
                            u16(glowR16[i10]), u16(glowR16[i11]), glowWx, wy);
                    int glowGreen = lerp(u16(glowG16[i00]), u16(glowG16[i01]),
                            u16(glowG16[i10]), u16(glowG16[i11]), glowWx, wy);
                    int gb = lerp(u16(glowB16[i00]), u16(glowB16[i01]),
                            u16(glowB16[i10]), u16(glowB16[i11]), glowWx, wy);
                    r = screenLinear16(r, gr);
                    g = screenLinear16(g, bw ? gr : glowGreen);
                    b = screenLinear16(b, bw ? gr : gb);
                }

                if (grainAmt > 0) {
                    int lum8 = to8((77 * r + 151 * g + 28 * b) >> 8);
                    int medium = grainMedium.sample(x, gy);
                    int coarse = grainCoarse.sample(x, gy);
                    int baseNoise = compositeGrainNoise(noise(x, gy, seed), medium, coarse);
                    int scale = grainAmt * grainTone[lum8];
                    int delta = (baseNoise * scale) >> 16;
                    int gain = GRAIN_GAIN[clamp8(delta + GRAIN_GAIN_CENTER)];
                    if (grainColour > 0 && !bw) {
                        int rn = compositeGrainNoise(
                                noise(x, gy, seed ^ 0x5bd1e995), medium, coarse);
                        int bn = compositeGrainNoise(
                                noise(x, gy, seed ^ 0x1b873593), medium, coarse);
                        int rd = (rn * scale) >> 16, bd = (bn * scale) >> 16;
                        rd = (delta * (256 - grainColour) + rd * grainColour) >> 8;
                        bd = (delta * (256 - grainColour) + bd * grainColour) >> 8;
                        r = applyDensityGrain16(r, GRAIN_GAIN[clamp8(rd + GRAIN_GAIN_CENTER)]);
                        g = applyDensityGrain16(g, gain);
                        b = applyDensityGrain16(b, GRAIN_GAIN[clamp8(bd + GRAIN_GAIN_CENTER)]);
                    } else {
                        r = applyDensityGrain16(r, gain);
                        g = applyDensityGrain16(g, gain);
                        b = applyDensityGrain16(b, gain);
                    }
                }
                if (argbOutput) {
                    output[j * width + x] = 0xff000000 | (to8(r) << 16) | (to8(g) << 8) | to8(b);
                } else {
                    int outPos = (j * width + x) * 3;
                    outputRgb16[outPos] = (short) r;
                    outputRgb16[outPos + 1] = (short) g;
                    outputRgb16[outPos + 2] = (short) b;
                }
            }
        }
    }

    private void chromaDenoise(short[] input, int width, int rows) {
        int hw = (width + 1) >> 1, hr = (rows + 1) >> 1, count = hw * hr;
        if (lumH == null || lumH.length < count) {
            lumH = new int[count]; cbH = new int[count]; crH = new int[count];
            cbT = new int[count]; crT = new int[count]; cbF = new int[count]; crF = new int[count];
        }
        for (int hy = 0; hy < hr; hy++) {
            int ya = hy * 2, yb = Math.min(ya + 1, rows - 1);
            for (int hx = 0; hx < hw; hx++) {
                int xa0 = hx * 2, xb0 = Math.min(xa0 + 1, width - 1);
                long sl = 0, sb = 0, sr = 0;
                for (int q = 0; q < 4; q++) {
                    int p = (((q & 2) == 0 ? ya : yb) * width + ((q & 1) == 0 ? xa0 : xb0)) * 3;
                    int r = u16(input[p]), g = u16(input[p + 1]), b = u16(input[p + 2]);
                    sl += (77L * r + 151L * g + 28L * b) >> 8;
                    sb += ((-43L * r - 85L * g + 128L * b) >> 8) + 32768;
                    sr += ((128L * r - 107L * g - 21L * b) >> 8) + 32768;
                }
                int i = hy * hw + hx;
                lumH[i] = (int) (sl >> 2); cbH[i] = (int) (sb >> 2); crH[i] = (int) (sr >> 2);
            }
        }
        for (int hy = 0; hy < hr; hy++) for (int hx = 0; hx < hw; hx++) {
            int i = hy * hw + hx, l = lumH[i], cb = cbH[i], cr = crH[i], sw = 0;
            long sb = 0, sr = 0;
            for (int k = -rh; k <= rh; k++) {
                int xx = hx + k;
                if (xx < 0 || xx >= hw) continue;
                int j = hy * hw + xx;
                int wt = (((spat[Math.abs(k)] * wl[Math.min(255, Math.abs(l - lumH[j]) / 257)]) >> 8)
                        * wc[Math.min(510, (Math.abs(cb - cbH[j]) + Math.abs(cr - crH[j])) / 257)]) >> 8;
                sw += wt; sb += (long) wt * cbH[j]; sr += (long) wt * crH[j];
            }
            cbT[i] = (int) ((sb + sw / 2) / Math.max(1, sw));
            crT[i] = (int) ((sr + sw / 2) / Math.max(1, sw));
        }
        for (int hy = 0; hy < hr; hy++) for (int hx = 0; hx < hw; hx++) {
            int i = hy * hw + hx, l = lumH[i], cb = cbT[i], cr = crT[i], sw = 0;
            long sb = 0, sr = 0;
            for (int k = -rh; k <= rh; k++) {
                int yy = hy + k;
                if (yy < 0 || yy >= hr) continue;
                int j = yy * hw + hx;
                int wt = (((spat[Math.abs(k)] * wl[Math.min(255, Math.abs(l - lumH[j]) / 257)]) >> 8)
                        * wc[Math.min(510, (Math.abs(cb - cbT[j]) + Math.abs(cr - crT[j])) / 257)]) >> 8;
                sw += wt; sb += (long) wt * cbT[j]; sr += (long) wt * crT[j];
            }
            cbF[i] = (int) ((sb + sw / 2) / Math.max(1, sw));
            crF[i] = (int) ((sr + sw / 2) / Math.max(1, sw));
        }
    }

    private int[] prepareLuminance(short[] input, int width, int rows) {
        if (sharpAmt <= 0) return null;
        int count = width * rows;
        if (lumBuf == null || lumBuf.length < count) lumBuf = new int[count];
        for (int i = 0; i < count; i++) {
            int p = i * 3, r = u16(input[p]), g = u16(input[p + 1]), b = u16(input[p + 2]);
            if (spectral) {
                long q = spectralPixel(r, g, b);
                r = red(q); g = green(q); b = blue(q);
            }
            lumBuf[i] = bw ? monochromeLuma16(r, g, b) : (77 * r + 151 * g + 28 * b) >> 8;
        }
        return lumBuf;
    }

    private int monochromeLuma16(int r, int g, int b) {
        int linear = clamp16((int) (((long) SRGB_TO_LINEAR[r] * bwWeightR
                + (long) SRGB_TO_LINEAR[g] * bwWeightG
                + (long) SRGB_TO_LINEAR[b] * bwWeightB + 32768L) >> 16));
        return LINEAR_TO_SRGB[linear];
    }

    private void prepareColorTables(FilmStock stock, DevelopSettings settings) {
        double[] gamma = { stock.gammaR, stock.gammaG, stock.gammaB };
        double[] shadow = { stock.shadowR, stock.shadowG, stock.shadowB };
        double[] highlight = { stock.highR, stock.highG, stock.highB };
        int[][] base = new int[3][256];
        for (int c = 0; c < 3; c++) for (int i = 0; i < 256; i++) {
            double t = i / 255.0;
            t = 0.5 + (t - 0.5) * (settings.contrast / 50.0);
            if (t > 0.65 && settings.highlightRolloff > 0) {
                double bright = t - 0.65;
                t = 0.65 + bright / (1 + bright * settings.highlightRolloff / 50.0);
            }
            t = Math.max(0, Math.min(1, t));
            t = stock.black + t * (stock.white - stock.black);
            if (stock.toneToe != 0) {
                double toe = Math.max(0, Math.min(1, 1.0 - t / 0.42));
                double weight = toe * toe * (3.0 - 2.0 * toe);
                t += stock.toneToe * weight;
            }
            if (stock.toneShoulder > 0 && t > 0.62) {
                double bright = t - 0.62;
                t -= stock.toneShoulder * bright * bright * 1.15;
            }
            t = Math.max(0, Math.min(1, t));
            double value = Math.pow(t, gamma[c]) + shadow[c] * (1 - t) + highlight[c] * t;
            base[c][i] = (int) Math.round(Math.max(0, Math.min(1, value)) * MAX);
        }
        interpolateTable(base[0], lutR); interpolateTable(base[1], lutG); interpolateTable(base[2], lutB);
    }

    private static void interpolateTable(int[] source, int[] destination) {
        for (int v = 0; v <= MAX; v++) {
            int position = v * 255, index = position / MAX, fraction = position - index * MAX;
            int next = Math.min(255, index + 1);
            destination[v] = source[index]
                    + (int) (((long) (source[next] - source[index]) * fraction + MAX / 2) / MAX);
        }
    }

    private void prepareSaturationTable(FilmStock stock, DevelopSettings settings) {
        double base = settings.saturation / 50.0;
        for (int i = 0; i <= MAX; i++) {
            int v = to8(i);
            double shadows = smoothWeight((128 - v) * 2) / 256.0;
            double highlights = smoothWeight((v - 128) * 2) / 256.0;
            double factor = Math.max(0, 1 + stock.satShadow * shadows + stock.satHigh * highlights);
            satTab[i] = (int) Math.round(256 * base * factor);
        }
    }

    private void prepareHueResponse(FilmStock stock) {
        for (int h = 0; h < 1536; h++) {
            int position = h * 8 * 256 / 1536, index = position >> 8;
            int fraction = position & 255, next = (index + 1) & 7;
            double shift = stock.hueShift[index]
                    + (stock.hueShift[next] - stock.hueShift[index]) * (fraction / 256.0);
            double satValue = stock.hueSat[index]
                    + (stock.hueSat[next] - stock.hueSat[index]) * (fraction / 256.0);
            hueShiftTable[h] = (int) Math.round(shift * (1536.0 / 360.0));
            hueSatTable[h] = (int) Math.round(256.0 * (1.0 + satValue));
        }
    }

    private long applyHueResponse16(int r, int g, int b) {
        int max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b)), delta = max - min;
        if (delta < 3 * 257 || max == 0) return pack(r, g, b);
        int hue;
        if (max == r) { hue = ((g - b) * 256) / delta; if (hue < 0) hue += 1536; }
        else if (max == g) hue = 512 + ((b - r) * 256) / delta;
        else hue = 1024 + ((r - g) * 256) / delta;
        hue %= 1536; if (hue < 0) hue += 1536;
        int adjustedHue = (hue + hueShiftTable[hue]) % 1536;
        if (adjustedHue < 0) adjustedHue += 1536;
        int adjustedDelta = Math.max(0, Math.min(max, (delta * hueSatTable[hue] + 128) >> 8));
        int low = max - adjustedDelta, sector = adjustedHue >> 8, part = adjustedHue & 255;
        int rising = (adjustedDelta * ((sector & 1) == 0 ? part : 256 - part) + 128) >> 8;
        switch (sector) {
            case 0: return pack(max, low + rising, low);
            case 1: return pack(low + rising, max, low);
            case 2: return pack(low, max, low + rising);
            case 3: return pack(low, low + rising, max);
            case 4: return pack(low + rising, low, max);
            default: return pack(max, low, low + rising);
        }
    }

    private long spectralPixel(int r, int g, int b) {
        int r8 = to8(r), g8 = to8(g), b8 = to8(b);
        int lum8 = (77 * r8 + 151 * g8 + 28 * b8) >> 8, scale = irScale[lum8];
        int greenSep = Math.min(g8 - r8, g8 - b8);
        int green = ((Math.max(0, greenSep - 3) * scale) >> 16)
                * smoothWeight((greenSep - 3) * 256 / 34) >> 8;
        int yellowSep = Math.min(r8 - b8, g8 - b8);
        int yellow = (((Math.max(0, yellowSep - 16) * scale) >> 16)
                * smoothWeight((g8 - r8 + 28) * 256 / 40) >> 8) * 112 >> 8;
        int foliage = Math.max(green, yellow);
        int warmSep = Math.min(r8 - g8, g8 - b8 + 8);
        int warm = (((Math.max(0, warmSep - 4) * scale) >> 16)
                * smoothWeight((warmSep - 4) * 256 / 34)) >> 8;
        int skySep = Math.min(b8 - g8, g8 - r8);
        int skyGate = smoothWeight((skySep - 5) * 256 / 42);
        int sky = (((Math.max(0, skySep - 5) * scale) >> 16) * skyGate) >> 8;
        sky = (sky * smoothWeight((lum8 - 55) * 256 / 130)) >> 8;
        int coolSep = Math.min(g8 - r8, b8 - r8);
        int cool = (((Math.max(0, coolSep - 6) * scale) >> 16)
                * smoothWeight((coolSep - 6) * 256 / 40)) >> 8;
        cool = cool * (256 - skyGate) >> 8;
        int coolPenalty = Math.min(80, cool) * 38 >> 8;
        int lum16 = (77 * r + 151 * g + 28 * b) >> 8;
        int nir = clamp16(lum16 + (((irG * foliage + irR * warm - irB * (sky + coolPenalty)) >> 8) * 257));
        return pack(clamp16((irM[0] * r + irM[1] * g + irM[2] * b + irM[3] * nir) >> 8),
                clamp16((irM[4] * r + irM[5] * g + irM[6] * b + irM[7] * nir) >> 8),
                clamp16((irM[8] * r + irM[9] * g + irM[10] * b + irM[11] * nir) >> 8));
    }

    private static int screenLinear16(int source, int glow) {
        int a = SRGB_TO_LINEAR[source], b = SRGB_TO_LINEAR[glow];
        return LINEAR_TO_SRGB[clamp16(a + (int) (((long) (MAX - a) * b + 32767L) / MAX))];
    }
    private static int applyDensityGrain16(int value, int gain) {
        if (gain == 256) return value;
        int linear = (int) (((long) SRGB_TO_LINEAR[value] * gain + 128) >> 8);
        return LINEAR_TO_SRGB[clamp16(linear)];
    }
    private void prepareGrainTone(FilmStock stock) {
        for (int i = 0; i < 256; i++) {
            int a = smoothWeight(i * 256 / 48), b = smoothWeight((255 - i) * 256 / 48);
            int floor = (int) Math.round(256 * stock.grainFloor);
            grainTone[i] = floor + ((256 - floor) * (a * b >> 8) >> 8);
        }
    }
    private void prepareGlowSampling() {
        gx1 = new int[imgW]; gx2 = new int[imgW]; gwx = new int[imgW];
        for (int x = 0; x < imgW; x++) {
            int f = imgW > 1 ? (int) ((long) x * (gw - 1) * 256 / (imgW - 1)) : 0;
            gx1[x] = f >> 8; gx2[x] = Math.min((f >> 8) + 1, gw - 1); gwx[x] = f & 255;
        }
    }
    private static void blur(int[] pixels, int width, int height, int radius, int passes) {
        for (int pass = 0; pass < passes; pass++) {
            int r = Math.max(1, radius);
            int[] tmp = new int[pixels.length];
            for (int y = 0; y < height; y++) {
                int sum = 0, n = 0;
                for (int k = 0; k <= Math.min(r, width - 1); k++) { sum += pixels[y * width + k]; n++; }
                for (int x = 0; x < width; x++) {
                    tmp[y * width + x] = sum / n;
                    int add = x + r + 1, drop = x - r;
                    if (add < width) { sum += pixels[y * width + add]; n++; }
                    if (drop >= 0) { sum -= pixels[y * width + drop]; n--; }
                }
            }
            for (int x = 0; x < width; x++) {
                int sum = 0, n = 0;
                for (int k = 0; k <= Math.min(r, height - 1); k++) { sum += tmp[k * width + x]; n++; }
                for (int y = 0; y < height; y++) {
                    pixels[y * width + x] = sum / n;
                    int add = y + r + 1, drop = y - r;
                    if (add < height) { sum += tmp[add * width + x]; n++; }
                    if (drop >= 0) { sum -= tmp[drop * width + x]; n--; }
                }
            }
        }
    }
    private static int[] makeSrgbToLinear() {
        int[] table = new int[65536];
        for (int i = 0; i <= MAX; i++) {
            double s = i / 65535.0;
            table[i] = (int) Math.round((s <= 0.04045 ? s / 12.92
                    : Math.pow((s + 0.055) / 1.055, 2.4)) * MAX);
        }
        return table;
    }
    private static int[] makeLinearToSrgb() {
        int[] table = new int[65536];
        for (int i = 0; i <= MAX; i++) {
            double v = i / 65535.0;
            double s = v <= 0.0031308 ? 12.92 * v : 1.055 * Math.pow(v, 1.0 / 2.4) - 0.055;
            table[i] = clamp16((int) Math.round(s * MAX));
        }
        return table;
    }
    private static int[] makeGrainGainTable() {
        int[] table = new int[GRAIN_GAIN_CENTER * 2 + 1];
        for (int d = -GRAIN_GAIN_CENTER; d <= GRAIN_GAIN_CENTER; d++)
            table[d + GRAIN_GAIN_CENTER] = (int) Math.round(256.0 * Math.pow(2.0, d / 48.0));
        return table;
    }
    private static int compositeGrainNoise(int fine, int medium, int coarse) {
        // Three zero-centred bands: pixel-scale texture, emulsion clumping, and broad density
        // variation. The weights sum to 256; the final scale keeps the former grain strength.
        return (fine * 120 + medium * 96 + coarse * 40) * 168 >> 16;
    }
    private static int noise(int x, int y, int seed) {
        // Four independent uniform samples form a smoother, near-Gaussian distribution than
        // the old two-sample triangular noise. The symmetric rounding keeps its mean at zero.
        int centered = (hash(x, y, seed) & 255)
                + (hash(x + 977, y + 313, seed) & 255)
                + (hash(x + 1999, y + 811, seed) & 255)
                + (hash(x + 3253, y + 1877, seed) & 255) - 510;
        return centered < 0 ? -((-centered + 1) >> 1) : (centered + 1) >> 1;
    }
    private static int hash(int x, int y, int seed) {
        int h = x * 0x27d4eb2d ^ y * 0x165667b1 ^ seed;
        h = (h ^ (h >>> 15)) * 0x85ebca6b;
        h ^= h >>> 13; h *= 0xc2b2ae35;
        return h ^ (h >>> 16);
    }
    private static int toneWeight(int v) {
        int t = Math.max(0, Math.min(256, v * 256 / 128));
        return t * t * (768 - 2 * t) >> 16;
    }
    private static int smoothWeight(int v) {
        int t = Math.max(0, Math.min(256, v));
        return t * t * (768 - 2 * t) >> 16;
    }
    private static int lerp(int a, int b, int c, int d, int wx, int wy) {
        // RGB16 interpolation can exceed Integer.MAX_VALUE before the final >> 16.
        // Promote the weighted sums before multiplying so bright glow samples cannot
        // wrap negative and become invalid SRGB_TO_LINEAR lookup-table indices.
        long top = (long) a * (256 - wx) + (long) b * wx;
        long bottom = (long) c * (256 - wx) + (long) d * wx;
        long value = top * (256 - wy) + bottom * wy;
        return (int) ((value + 32768L) >> 16);
    }
    private static long pack(int r, int g, int b) {
        return ((long) r << 32) | ((long) g << 16) | (long) b;
    }
    private static int red(long rgb) { return (int) ((rgb >>> 32) & 0xffff); }
    private static int green(long rgb) { return (int) ((rgb >>> 16) & 0xffff); }
    private static int blue(long rgb) { return (int) (rgb & 0xffff); }
    private static int clamp8(int value) { return value < 0 ? 0 : Math.min(255, value); }
    private static int u16(short value) { return value & 0xffff; }
    private static int to8(int value) { return (clamp16(value) + 128) / 257; }
    private static int clamp16(int value) { return value < 0 ? 0 : Math.min(MAX, value); }

    private static final class GrainField {
        final int cell, seed;
        final int[] cellX, weightX, weights;
        int[] row0, row1;
        int latticeY = Integer.MIN_VALUE;
        GrainField(int width, int cell, int seed) {
            this.cell = cell; this.seed = seed;
            int gridWidth = (width + cell - 1) / cell + 1;
            cellX = new int[width]; weightX = new int[width]; weights = new int[cell];
            row0 = new int[gridWidth]; row1 = new int[gridWidth];
            for (int i = 0; i < cell; i++) weights[i] = smoothWeight(i * 256 / cell);
            for (int x = 0; x < width; x++) {
                cellX[x] = x / cell; weightX[x] = weights[x % cell];
            }
        }
        void prepareRow(int y) {
            int row = y / cell;
            if (row == latticeY) return;
            if (row == latticeY + 1) {
                int[] prev = row0; row0 = row1; row1 = prev; fill(row + 1, row1);
            } else { fill(row, row0); fill(row + 1, row1); }
            latticeY = row;
        }
        private void fill(int y, int[] values) {
            for (int x = 0; x < values.length; x++) values[x] = noise(x, y, seed);
        }
        int sample(int x, int y) {
            int cx = cellX[x];
            return lerp(row0[cx], row0[cx + 1], row1[cx], row1[cx + 1],
                    weightX[x], weights[y % cell]);
        }
    }
}