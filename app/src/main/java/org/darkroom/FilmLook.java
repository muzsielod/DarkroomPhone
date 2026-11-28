/* Darkroom - on-camera film "develop" app for old Sony Android cameras.
 * Copyright (C) 2026 Darkroom contributors
 * Licensed under the GNU General Public License version 3 or later. See LICENSE. */
package org.darkroom;

/**
 * The pixel maths of the film look. Pure Java (no Android classes) and strip-based, so it
 * works on a few rows at a time. Per pixel: colour-noise removal (chroma only, luminance and
 * detail untouched) -> optional infrared / full-spectrum stage -> stock-specific colour or
 * panchromatic response -> detail/sharpness -> highlight/shadow tone -> halation glow ->
 * density-aware grain. Monochrome colour filters are evaluated as linear-light exposure weights.
 * Grain combines fine noise with two correlated spatial bands, then perturbs linear-light exposure
 * before converting back to sRGB. Its spatial scale is relative to image dimensions.
 *
 * Colour denoise: chroma is averaged to half resolution, then filtered with a two-pass joint
 * bilateral filter guided by luminance and chroma difference (so real edges are kept), and put
 * back as a chroma-only correction. Half resolution makes it about 6x cheaper, and costs nothing
 * visible because the JPEG output stores chroma at half resolution anyway.
 */
public class FilmLook {
    private final int[] lutR = new int[256], lutG = new int[256], lutB = new int[256];
    private final boolean bw;
    private final int sat, grainAmt, seed, imgW, imgH, glowAmt, rh;
    private final GrainField grainMedium, grainCoarse;
    private final int[] grainTone = new int[256];
    private static final int GRAIN_GAIN_CENTER = 80; // covers the three-scale blend at maximum slider strength
    private static final int[] GRAIN_GAIN = makeGrainGainTable();
    private static final int[] SRGB_TO_LINEAR = makeSrgbToLinearTable();
    private static final int[] LINEAR_TO_SRGB = makeLinearToSrgbTable();
    private final int[] satTab = new int[256];
    private final int[] hueShiftTable = new int[1536];
    private final int[] hueSatTable = new int[1536];
    private final boolean hueResponse;
    private final int mrr, mrg, mrb, mgr, mgg, mgb, mbr, mbg, mbb;
    private final boolean mixing;
    private final boolean spectral;      // optional infrared / full-spectrum stage
    private final int irG, irB, irR;     // NIR-estimate gains, scaled by 256
    private final int[] irM = new int[12]; // rows R', G', B' over (R, G, B, NIR), scaled by 256
    private final int[] irScale = new int[256]; // 255 * 65536 / (luminance + 64): colour cast relative to brightness
    private final int grainColour, glowR, glowG, glowB, glowRadius;
    private final int halationThreshold, halationSoftness, halationBloom;
    private final int bwWeightR, bwWeightG, bwWeightB;
    private final int highlightTone, shadowTone, sharpAmt;
    private final int[] spat, wl, wc;
    private short[] lumH, cbH, crH, cbT, crT, cbF, crF;
    private final int[] xa, xb, xw;
    private int[] glow, lumBuf;
    private int gw, gh;
    private int[] gx1, gx2, gwx; // per-column glow sampling tables

    public FilmLook(FilmStock st, DevelopSettings s, int seed, int imgW, int imgH) {
        this.bw = st.bw;
        int[] bwWeights = monochromeWeights(st, s.bwFilter);
        this.bwWeightR = bwWeights[0]; this.bwWeightG = bwWeights[1]; this.bwWeightB = bwWeights[2];
        this.imgW = imgW; this.imgH = imgH; this.seed = seed;
        this.sat = s.saturation * 256 / 50;
        // Apply restrained chroma-noise reduction to every developed image.
        // Keep it independent of the Detail slider: Detail controls sharpening only.
        // A fixed strength of 24 gives a small half-resolution bilateral radius (1),
        // suppressing coloured speckles while preserving luminance texture and edges.
        int denoise = 24;
        this.sharpAmt = Math.max(0, s.detail - 50) * 2;
        this.rh = 1 + denoise * 3 / 100; // half-resolution radius; automatic chroma cleanup
        this.spat = new int[5]; this.wl = new int[256]; this.wc = new int[511];
        double sigS = 0.5 + 0.6 * rh, sigL = 14 + denoise * 0.2, sigC = 8 + denoise * 0.3;
        for (int k = 0; k < 5; k++) spat[k] = (int) (256 * Math.exp(-k * k / (2 * sigS * sigS)));
        for (int d = 0; d < 256; d++) wl[d] = (int) (256 * Math.exp(-d * d / (2 * sigL * sigL)));
        for (int d = 0; d < 511; d++) wc[d] = (int) (256 * Math.exp(-d * d / (2 * sigC * sigC)));
        int hwid = (imgW + 1) >> 1;
        this.xa = rh > 0 ? new int[imgW] : null;
        this.xb = rh > 0 ? new int[imgW] : null;
        this.xw = rh > 0 ? new int[imgW] : null;
        for (int x = 0; rh > 0 && x < imgW; x++) {
            int a = (x - 1) >> 1;
            xa[x] = Math.max(0, Math.min(hwid - 1, a)); xb[x] = Math.max(0, Math.min(hwid - 1, a + 1));
            xw[x] = (x & 1) == 0 ? 192 : 64;
        }
        this.highlightTone = s.highlightTone;
        this.shadowTone = s.shadowTone;
        this.grainAmt = s.grain * 44 / 100; // restrained three-scale grain; avoid a digital overlay
        if (grainAmt > 0) {
            int mediumCell = grainCellForSize(imgW, imgH, st.grainSize);
            this.grainMedium = new GrainField(imgW, mediumCell, seed ^ 0x6d2b79f5);
            this.grainCoarse = new GrainField(imgW, Math.min(288, mediumCell * 3),
                    seed ^ 0x4cf5ad43);
        } else {
            this.grainMedium = null;
            this.grainCoarse = null;
        }
        prepareGrainTone(st);
        this.grainColour = (int) Math.round(256 * st.grainColor);
        prepareSaturationTable(st, s);
        this.hueResponse = prepareHueResponse(st);
        this.mrg = (int) Math.round(256 * st.mixRG); this.mrb = (int) Math.round(256 * st.mixRB);
        this.mgr = (int) Math.round(256 * st.mixGR); this.mgb = (int) Math.round(256 * st.mixGB);
        this.mbr = (int) Math.round(256 * st.mixBR); this.mbg = (int) Math.round(256 * st.mixBG);
        this.mrr = 256 - mrg - mrb; this.mgg = 256 - mgr - mgb; this.mbb = 256 - mbr - mbg;
        this.mixing = !st.bw && (mrg != 0 || mrb != 0 || mgr != 0 || mgb != 0 || mbr != 0 || mbg != 0);
        this.spectral = st.spectral;
        this.irG = (int) Math.round(256 * st.irGreen);
        this.irB = (int) Math.round(256 * st.irBlue);
        this.irR = (int) Math.round(256 * st.irRed);
        for (int i = 0; spectral && i < 256; i++) irScale[i] = (255 << 16) / (i + 64);
        for (int row = 0; row < 3; row++) {
            int sum = 0;
            double exact = 0;
            for (int i = 0; i < 4; i++) {
                irM[row * 4 + i] = (int) Math.round(256 * st.irOut[row * 4 + i]);
                sum += irM[row * 4 + i];
                exact += st.irOut[row * 4 + i];
            }
            irM[row * 4 + 3] += (int) Math.round(256 * exact) - sum; // keep each row's total exact so greys stay grey
        }
        this.glowR = (int) Math.round(256 * st.halationR);
        this.glowG = (int) Math.round(256 * st.halationG);
        this.glowB = (int) Math.round(256 * st.halationB);
        this.glowRadius = Math.max(1, (int) Math.round(st.halationRadius * 800));
        this.halationThreshold = (int) Math.round(st.halationThreshold * 65535.0);
        this.halationSoftness = (int) Math.round(st.halationSoftness * 65535.0);
        this.halationBloom = (int) Math.round(st.halationBloom * 256.0);
        this.glowAmt = s.halation * 3000 / 100;
        prepareColorTables(st, s);
    }

    /**
     * Six practical colour-filter approximations. Values model relative RGB-band transmission;
     * they are multiplied by the stock response and normalised so neutral grey keeps its level.
     */
    private static final double[][] BW_FILTER_TRANSMISSION = {
        { 1.00, 1.00, 1.00 }, // neutral / no filter
        { 1.00, 0.96, 0.46 }, // yellow: gently darkens blue skies
        { 1.00, 0.76, 0.24 }, // orange: stronger sky separation, warm subjects lift
        { 1.00, 0.43, 0.10 }, // red: dramatic blue-sky and cyan darkening
        { 0.52, 1.00, 0.42 }, // green: foliage lift, red/magenta darkening
        { 0.30, 0.58, 1.00 }  // blue: brightens blue subjects, darkens warm subjects
    };

    /** Return fixed-point panchromatic weights that sum exactly to 65536. */
    static int[] monochromeWeights(FilmStock stock, int filter) {
        int selected = Math.max(0, Math.min(BW_FILTER_TRANSMISSION.length - 1, filter));
        double[] transmission = BW_FILTER_TRANSMISSION[selected];
        double r = Math.max(0, stock.bwRedSensitivity) * transmission[0];
        double g = Math.max(0, stock.bwGreenSensitivity) * transmission[1];
        double b = Math.max(0, stock.bwBlueSensitivity) * transmission[2];
        double total = r + g + b;
        if (!(total > 0)) { r = 0.299; g = 0.587; b = 0.114; total = 1.0; }
        int wr = (int) Math.round(r * 65536.0 / total);
        int wg = (int) Math.round(g * 65536.0 / total);
        wr = Math.max(0, Math.min(65536, wr));
        wg = Math.max(0, Math.min(65536 - wr, wg));
        return new int[] { wr, wg, 65536 - wr - wg };
    }

    /** Linear-light panchromatic exposure, returned as an sRGB grey code value. */
    static int monochromeLuma(int r, int g, int b, int wr, int wg, int wb) {
        int linear = (int) (((long) SRGB_TO_LINEAR[r] * wr
            + (long) SRGB_TO_LINEAR[g] * wg
            + (long) SRGB_TO_LINEAR[b] * wb + 32768L) >> 16);
        linear = Math.max(0, Math.min(65535, linear));
        int index = (linear * 4096 + 32767) / 65535;
        return LINEAR_TO_SRGB[index];
    }

    private void prepareGrainTone(FilmStock stock) {
        for (int i = 0; i < grainTone.length; i++) {
            int shadows = smoothWeight(i * 256 / 48);
            int highlights = smoothWeight((255 - i) * 256 / 48);
            int envelope = shadows * highlights >> 8;
            int floor = (int) Math.round(256 * stock.grainFloor);
            grainTone[i] = floor + ((256 - floor) * envelope >> 8);
        }
    }

    private void prepareSaturationTable(FilmStock stock, DevelopSettings settings) {
        double satBase = settings.saturation / 50.0;
        for (int i = 0; i < 256; i++) {
            double shadows = smoothWeight((128 - i) * 2) / 256.0;
            double highlights = smoothWeight((i - 128) * 2) / 256.0;
            double factor = Math.max(0, 1 + stock.satShadow * shadows + stock.satHigh * highlights);
            satTab[i] = (int) Math.round(256 * satBase * factor);
        }
    }

    /**
     * Build smooth, circular lookup tables for the profile's optional eight-band hue response.
     * The profile values are deliberately small: shifts are degrees and saturation values are
     * relative changes (0.10 means +10%). Missing profile keys are exactly neutral.
     */
    private boolean prepareHueResponse(FilmStock stock) {
        boolean active = false;
        for (int i = 0; i < 8; i++)
            if (stock.hueShift[i] != 0 || stock.hueSat[i] != 0) active = true;
        if (!active || stock.bw) return false;
        for (int h = 0; h < 1536; h++) {
            // Eight control points spaced evenly around the 0..360 degree hue wheel.
            int position = h * 8 * 256 / 1536;
            int index = position >> 8;
            int fraction = position & 255;
            int next = (index + 1) & 7;
            double shift = stock.hueShift[index]
                + (stock.hueShift[next] - stock.hueShift[index]) * (fraction / 256.0);
            double sat = stock.hueSat[index]
                + (stock.hueSat[next] - stock.hueSat[index]) * (fraction / 256.0);
            hueShiftTable[h] = (int) Math.round(shift * (1536.0 / 360.0));
            hueSatTable[h] = (int) Math.round(256.0 * (1.0 + sat));
        }
        return true;
    }

    /**
     * Apply the profile's hue-local response in HSV while retaining the original value channel.
     * It is a light-weight, deterministic approximation intended for embedded CPUs; it avoids
     * global saturation shifts and leaves neutral pixels untouched.
     */
    static int applyHueResponse(int r, int g, int b, int[] shiftTable, int[] satTable) {
        int max = Math.max(r, Math.max(g, b));
        int min = Math.min(r, Math.min(g, b));
        int delta = max - min;
        if (delta < 3 || max == 0) return (r << 16) | (g << 8) | b;

        int hue;
        if (max == r) {
            hue = ((g - b) * 256) / delta;
            if (hue < 0) hue += 1536;
        } else if (max == g) {
            hue = 512 + ((b - r) * 256) / delta;
        } else {
            hue = 1024 + ((r - g) * 256) / delta;
        }
        hue %= 1536;
        if (hue < 0) hue += 1536;
        int adjustedHue = (hue + shiftTable[hue]) % 1536;
        if (adjustedHue < 0) adjustedHue += 1536;
        int adjustedDelta = (delta * satTable[hue] + 128) >> 8;
        adjustedDelta = Math.max(0, Math.min(max, adjustedDelta));
        int low = max - adjustedDelta;
        int sector = adjustedHue >> 8;
        int part = adjustedHue & 255;
        int rising = (adjustedDelta * ((sector & 1) == 0 ? part : 256 - part) + 128) >> 8;
        int rr, gg, bb;
        switch (sector) {
            case 0: rr = max; gg = low + rising; bb = low; break;
            case 1: rr = low + rising; gg = max; bb = low; break;
            case 2: rr = low; gg = max; bb = low + rising; break;
            case 3: rr = low; gg = low + rising; bb = max; break;
            case 4: rr = low + rising; gg = low; bb = max; break;
            default: rr = max; gg = low; bb = low + rising; break;
        }
        return (rr << 16) | (gg << 8) | bb;
    }

    private void prepareColorTables(FilmStock stock, DevelopSettings settings) {
        double[] gamma = { stock.gammaR, stock.gammaG, stock.gammaB };
        double[] shadow = { stock.shadowR, stock.shadowG, stock.shadowB };
        double[] highlight = { stock.highR, stock.highG, stock.highB };
        int[][] luts = { lutR, lutG, lutB };
        for (int c = 0; c < 3; c++) {
            for (int i = 0; i < 256; i++) {
                double t = i / 255.0;
                t = 0.5 + (t - 0.5) * (settings.contrast / 50.0);
                if (t > 0.65 && settings.highlightRolloff > 0) {
                    double bright = t - 0.65;
                    t = 0.65 + bright / (1 + bright * settings.highlightRolloff / 50.0);
                }
                t = Math.max(0, Math.min(1, t));
                t = stock.black + t * (stock.white - stock.black);
                // Negative stocks generally have a gentler toe and shoulder. Reversal stocks
                // can use less of either; zero keeps legacy/custom profiles unchanged.
                if (stock.toneToe != 0) {
                    double toePosition = Math.max(0.0, Math.min(1.0, 1.0 - t / 0.42));
                    double toeWeight = toePosition * toePosition * (3.0 - 2.0 * toePosition);
                    t += stock.toneToe * toeWeight;
                }
                if (stock.toneShoulder > 0 && t > 0.62) {
                    double bright = t - 0.62;
                    t -= stock.toneShoulder * bright * bright * 1.15;
                }
                t = Math.max(0, Math.min(1, t));
                double v = Math.pow(t, gamma[c]) + shadow[c] * (1 - t) + highlight[c] * t;
                luts[c][i] = (int) (Math.max(0, Math.min(1, v)) * 255 + 0.5);
            }
        }
    }

    public boolean wantsGlow() { return glowAmt > 0; }

    /** Extra rows needed above and below each strip (even number, 0 when denoise is off). */
    public int margin() { return Math.max(rh > 0 ? 2 * (rh + 1) : 0, sharpAmt > 0 ? 1 : 0); }

    private void chromaDenoise(int[] in, int w, int inRows) {
        int hw = (w + 1) >> 1, hr = (inRows + 1) >> 1, n = hw * hr;
        if (lumH == null || lumH.length < n) {
            lumH = new short[n]; cbH = new short[n]; crH = new short[n];
            cbT = new short[n]; crT = new short[n]; cbF = new short[n]; crF = new short[n];
        }
        for (int hy = 0; hy < hr; hy++) {
            int ya = hy * 2, yb = Math.min(ya + 1, inRows - 1);
            for (int hx = 0; hx < hw; hx++) {
                int xa0 = hx * 2, xb0 = Math.min(xa0 + 1, w - 1);
                int sl = 0, sb = 0, sr = 0;
                for (int q = 0; q < 4; q++) {
                    int p = in[((q & 2) == 0 ? ya : yb) * w + ((q & 1) == 0 ? xa0 : xb0)];
                    int r = p >> 16 & 255, g = p >> 8 & 255, b = p & 255;
                    sl += (77 * r + 151 * g + 28 * b) >> 8;
                    sb += ((-43 * r - 85 * g + 128 * b) >> 8) + 128;
                    sr += ((128 * r - 107 * g - 21 * b) >> 8) + 128;
                }
                int i = hy * hw + hx;
                lumH[i] = (short) (sl >> 2); cbH[i] = (short) (sb >> 2); crH[i] = (short) (sr >> 2);
            }
        }
        for (int hy = 0; hy < hr; hy++)          // horizontal pass
            for (int hx = 0; hx < hw; hx++) {
                int i = hy * hw + hx, L = lumH[i], B = cbH[i], R = crH[i], sw = 0, sb = 0, sr = 0;
                for (int k = -rh; k <= rh; k++) {
                    int xx = hx + k;
                    if (xx < 0 || xx >= hw) continue;
                    int j = hy * hw + xx;
                    int wt = (((spat[Math.abs(k)] * wl[Math.abs(L - lumH[j])]) >> 8) * wc[Math.abs(B - cbH[j]) + Math.abs(R - crH[j])]) >> 8;
                    sw += wt; sb += wt * cbH[j]; sr += wt * crH[j];
                }
                cbT[i] = (short) ((sb + sw / 2) / sw); crT[i] = (short) ((sr + sw / 2) / sw);
            }
        for (int hy = 0; hy < hr; hy++)          // vertical pass
            for (int hx = 0; hx < hw; hx++) {
                int i = hy * hw + hx, L = lumH[i], B = cbT[i], R = crT[i], sw = 0, sb = 0, sr = 0;
                for (int k = -rh; k <= rh; k++) {
                    int yy = hy + k;
                    if (yy < 0 || yy >= hr) continue;
                    int j = yy * hw + hx;
                    int wt = (((spat[Math.abs(k)] * wl[Math.abs(L - lumH[j])]) >> 8) * wc[Math.abs(B - cbT[j]) + Math.abs(R - crT[j])]) >> 8;
                    sw += wt; sb += wt * cbT[j]; sr += wt * crT[j];
                }
                cbF[i] = (short) ((sb + sw / 2) / sw); crF[i] = (short) ((sr + sw / 2) / sw);
            }
    }

    /**
     * Build a scene-referred highlight mask from the small source preview. The mask uses a
     * soft-knee key in linear light, with a modest peak-channel contribution so saturated
     * practicals (notably red/tungsten signs) can trigger halation without making ordinary
     * coloured midtones glow. A tight core and a lower-energy broad diffusion are blurred
     * separately, approximating the localized red halo plus softer base reflection.
     */
    public void setGlow(int[] px, int w, int h) {
        if (glowAmt <= 0 || px == null || w <= 0 || h <= 0 || px.length < w * h) return;
        int count = w * h;
        int[] mask = new int[count];
        int low = Math.max(0, halationThreshold - halationSoftness / 2);
        int high = Math.min(65535, halationThreshold + halationSoftness / 2);
        int span = Math.max(1, high - low);
        for (int i = 0; i < count; i++) {
            int p = px[i];
            if (spectral) p = spectralPixel(p >> 16 & 255, p >> 8 & 255, p & 255);
            int r = SRGB_TO_LINEAR[p >> 16 & 255];
            int g = SRGB_TO_LINEAR[p >> 8 & 255];
            int b = SRGB_TO_LINEAR[p & 255];
            int luminance = (int) (((long) 13933 * r + (long) 46871 * g + (long) 4732 * b + 32768L) >> 16);
            int peak = Math.max(r, Math.max(g, b));
            int signal = (luminance * 112 + peak * 144 + 128) >> 8; // 43.75% luma, 56.25% peak
            int t = Math.max(0, Math.min(65535, ((signal - low) * 65535) / span));
            int smooth = (int) (((long) t * t * (3L * 65535L - 2L * t) + 2147418112L) / 4294836225L);
            int energy = (int) (((long) smooth * signal + 32767L) / 65535L);
            // Keep the mask in 8.8 fixed point through the blur passes. A byte mask loses
            // most of a small point-light's energy after repeated wide box blurs, which makes
            // the broad bloom disappear or become dependent on integer truncation.
            mask[i] = (int) (((long) energy * 255L * 256L + 32767L) / 65535L);
        }

        int longSide = Math.max(w, h);
        int baseRadius = scaledHalationRadius(glowRadius, longSide);
        int coreRadius = Math.max(1, Math.round(baseRadius * 0.22f));
        int diffusionRadius = Math.max(coreRadius + 1,
            Math.round(baseRadius * (0.55f + 0.35f * halationBloom / 256.0f)));

        int[] core = mask.clone();
        blurGaussianApproximation(core, w, h, coreRadius, 2);

        glow = new int[count];
        int coreWeight = 184; // tight halo / local reflection
        int diffusionWeight = halationBloom * 72 / 256;
        if (diffusionWeight > 0) blurGaussianApproximation(mask, w, h, diffusionRadius, 3);
        for (int i = 0; i < count; i++) {
            // core/mask remain 8.8 fixed point; keep that precision until after applying
            // the glow strength so faint broad diffusion is not rounded away prematurely.
            int combinedQ8 = (core[i] * coreWeight + mask[i] * diffusionWeight + 128) >> 8;
            int linearEnergy = Math.min(65535,
                (int) (((long) combinedQ8 * 257L * glowAmt + 32768L) >> 16));
            int red = linearToSrgb((int) (((long) linearEnergy * glowR + 128) >> 8));
            int green = bw ? red : linearToSrgb((int) (((long) linearEnergy * glowG + 128) >> 8));
            int blue = bw ? red : linearToSrgb((int) (((long) linearEnergy * glowB + 128) >> 8));
            glow[i] = (red << 16) | (green << 8) | blue;
        }
        gw = w; gh = h;
        prepareGlowSampling();
    }

    static int halationPreviewSampleSize(int width, int height) {
        int longSide = Math.max(1, Math.max(width, height));
        int sampleSize = 1;
        while (longSide > 800L * sampleSize && sampleSize < (1 << 29)) sampleSize <<= 1;
        return sampleSize;
    }

    static int scaledHalationRadius(int radiusAt800, int longSide) {
        return Math.max(1, (int) Math.round(Math.max(1, radiusAt800) * Math.max(1, longSide) / 800.0));
    }

    private static void blurGaussianApproximation(int[] pixels, int w, int h, int radius, int passes) {
        for (int i = 0; i < passes; i++) blur(pixels, w, h, Math.max(1, radius));
    }

    private static int linearToSrgb(int linear) {
        int v = Math.max(0, Math.min(65535, linear));
        int index = (v * 4096 + 32767) / 65535;
        return LINEAR_TO_SRGB[index];
    }

    private static int screenLinear(int sourceSrgb, int glowSrgb) {
        int source = SRGB_TO_LINEAR[clamp(sourceSrgb)];
        int light = SRGB_TO_LINEAR[clamp(glowSrgb)];
        int result = source + (int) (((long) (65535 - source) * light + 32767L) / 65535L);
        return linearToSrgb(result);
    }

    private void prepareGlowSampling() {
        gx1 = new int[imgW]; gx2 = new int[imgW]; gwx = new int[imgW];
        for (int x = 0; x < imgW; x++) {
            int f = imgW > 1 ? x * (gw - 1) * 256 / (imgW - 1) : 0;
            gx1[x] = f >> 8; gx2[x] = Math.min((f >> 8) + 1, gw - 1); gwx[x] = f & 255;
        }
    }

    private static void blur(int[] a, int w, int h, int r) {
        int[] t = new int[a.length];
        for (int y = 0; y < h; y++) { // sliding-window mean over in-bounds samples
            int s = 0, n = 0;
            for (int k = 0; k <= Math.min(r, w - 1); k++) { s += a[y * w + k]; n++; }
            for (int x = 0; x < w; x++) {
                t[y * w + x] = s / n;
                int add = x + r + 1, drop = x - r;
                if (add < w) { s += a[y * w + add]; n++; }
                if (drop >= 0) { s -= a[y * w + drop]; n--; }
            }
        }
        for (int x = 0; x < w; x++) {
            int s = 0, n = 0;
            for (int k = 0; k <= Math.min(r, h - 1); k++) { s += t[k * w + x]; n++; }
            for (int y = 0; y < h; y++) {
                a[y * w + x] = s / n;
                int add = y + r + 1, drop = y - r;
                if (add < h) { s += t[add * w + x]; n++; }
                if (drop >= 0) { s -= t[drop * w + x]; n--; }
            }
        }
    }

    private static int hash(int x, int y, int seed) {
        int h = x * 0x27d4eb2d ^ y * 0x165667b1 ^ seed;
        h = (h ^ (h >>> 15)) * 0x85ebca6b;
        h ^= h >>> 13;
        h *= 0xc2b2ae35;
        return h ^ (h >>> 16);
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

    /**
     * grainSize is defined at a 3 MP working size (long side about 1732 px). Scale the
     * spatial cell with the decoded output dimensions so full- and half-resolution exports
     * retain the same grain size relative to the photograph.
     */
    static int grainCellForSize(int width, int height, int grainSize) {
        int longSide = Math.max(1, Math.max(width, height));
        long size = Math.max(1, grainSize);
        long scaled = (4L * size * longSide + 866L) / 1732L;
        return (int) Math.max(2L, Math.min(96L, scaled));
    }

    /** A deterministic, cached 2-D value-noise layer. Rows are keyed by absolute image y. */
    private static final class GrainField {
        final int cell;
        final int seed;
        final int[] cellX;
        final int[] weightX;
        final int[] weights;
        int[] row0;
        int[] row1;
        int latticeY = Integer.MIN_VALUE;

        GrainField(int width, int cell, int seed) {
            this.cell = cell;
            this.seed = seed;
            int gridWidth = (width + cell - 1) / cell + 1;
            this.cellX = new int[width];
            this.weightX = new int[width];
            this.weights = new int[cell];
            this.row0 = new int[gridWidth];
            this.row1 = new int[gridWidth];
            for (int i = 0; i < cell; i++) weights[i] = smoothWeight(i * 256 / cell);
            for (int x = 0; x < width; x++) {
                cellX[x] = x / cell;
                weightX[x] = weights[x % cell];
            }
        }

        void prepareRow(int y) {
            int row = y / cell;
            if (row == latticeY) return;
            if (row == latticeY + 1) {
                int[] previous = row0;
                row0 = row1;
                row1 = previous;
                fill(row + 1, row1);
            } else {
                fill(row, row0);
                fill(row + 1, row1);
            }
            latticeY = row;
        }

        private void fill(int y, int[] row) {
            for (int x = 0; x < row.length; x++) row[x] = noise(x, y, seed);
        }

        int sample(int x, int y) {
            int cx = cellX[x];
            int wy = weights[y % cell];
            return lerp(row0[cx], row0[cx + 1], row1[cx], row1[cx + 1], weightX[x], wy);
        }
    }

    private static int[] makeGrainGainTable() {
        int[] table = new int[GRAIN_GAIN_CENTER * 2 + 1];
        for (int delta = -GRAIN_GAIN_CENTER; delta <= GRAIN_GAIN_CENTER; delta++) {
            // A code-value-equivalent exposure perturbation, expressed in stops. At middle
            // grey, 48 code values are approximately one stop in sRGB.
            table[delta + GRAIN_GAIN_CENTER] = (int) Math.round(256.0 * Math.pow(2.0, delta / 48.0));
        }
        return table;
    }

    private static int[] makeSrgbToLinearTable() {
        int[] table = new int[256];
        for (int i = 0; i < table.length; i++) {
            double s = i / 255.0;
            double linear = s <= 0.04045 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
            table[i] = (int) Math.round(linear * 65535.0);
        }
        return table;
    }

    private static int[] makeLinearToSrgbTable() {
        int[] table = new int[4097];
        for (int i = 0; i < table.length; i++) {
            double linear = i / 4096.0;
            double s = linear <= 0.0031308 ? 12.92 * linear
                : 1.055 * Math.pow(linear, 1.0 / 2.4) - 0.055;
            table[i] = clamp((int) Math.round(s * 255.0));
        }
        return table;
    }

    private static int applyDensityGrain(int value, int gain) {
        if (gain == 256) return value;
        int linear = (SRGB_TO_LINEAR[value] * gain + 128) >> 8;
        if (linear > 65535) linear = 65535;
        int index = (linear * 4096 + 32767) / 65535;
        return LINEAR_TO_SRGB[index];
    }

    private static int compositeGrainNoise(int fine, int medium, int coarse) {
        // Three zero-centred bands: pixel-scale texture, emulsion clumping, and broad density
        // variation. The weights sum to 256; the final scale keeps the former grain strength.
        return (fine * 120 + medium * 96 + coarse * 40) * 168 >> 16;
    }

    /**
     * in: inRows rows of w ARGB pixels; the first topRows (0 or 1) are context only.
     * Writes 'rows' processed rows into out. y0 = global y of the first output row.
     */
    public void process(int[] in, int w, int inRows, int topRows, int rows, int[] out, int y0) {
        if (rh > 0) chromaDenoise(in, w, inRows);
        int[] lumIn = prepareLuminance(in, w, inRows);
        for (int j = 0; j < rows; j++) {
            int ri = j + topRows, gy = y0 + j;
            if (grainAmt > 0) {
                grainMedium.prepareRow(gy);
                grainCoarse.prepareRow(gy);
            }
            int hwC = (w + 1) >> 1, hrC = (inRows + 1) >> 1;
            int ca = Math.max(0, Math.min(hrC - 1, (ri - 1) >> 1)), cb2 = Math.max(0, Math.min(hrC - 1, ((ri - 1) >> 1) + 1));
            int cwy = (ri & 1) == 0 ? 192 : 64;
            int y1 = 0, y2 = 0, wy = 0;
            if (glow != null) {
                int f = imgH > 1 ? gy * (gh - 1) * 256 / (imgH - 1) : 0;
                y1 = f >> 8; y2 = Math.min(y1 + 1, gh - 1); wy = f & 255;
            }
            for (int x = 0; x < w; x++) {
                int p = in[ri * w + x];
                int r = p >> 16 & 255, g = p >> 8 & 255, b = p & 255;

                if (rh > 0) { // replace chroma with the filtered chroma; luminance is left exactly as it was
                    int cb0 = ((-43 * r - 85 * g + 128 * b) >> 8) + 128, cr0 = ((128 * r - 107 * g - 21 * b) >> 8) + 128;
                    int x0 = xa[x], x1 = xb[x], wx = xw[x];
                    int t = ((cbF[ca * hwC + x0] * (256 - wx) + cbF[ca * hwC + x1] * wx) >> 8) * (256 - cwy)
                          + ((cbF[cb2 * hwC + x0] * (256 - wx) + cbF[cb2 * hwC + x1] * wx) >> 8) * cwy;
                    int u = ((crF[ca * hwC + x0] * (256 - wx) + crF[ca * hwC + x1] * wx) >> 8) * (256 - cwy)
                          + ((crF[cb2 * hwC + x0] * (256 - wx) + crF[cb2 * hwC + x1] * wx) >> 8) * cwy;
                    int dcb = (t >> 8) - cb0, dcr = (u >> 8) - cr0;
                    r = clamp(r + ((359 * dcr) >> 8));
                    g = clamp(g - ((88 * dcb + 183 * dcr) >> 8));
                    b = clamp(b + ((454 * dcb) >> 8));
                }

                if (spectral) {
                    int q = spectralPixel(r, g, b);
                    r = q >> 16 & 255; g = q >> 8 & 255; b = q & 255;
                }

                if (mixing) {
                    int mr = (r * mrr + g * mrg + b * mrb) >> 8;
                    int mg = (r * mgr + g * mgg + b * mgb) >> 8;
                    int mb = (r * mbr + g * mbg + b * mbb) >> 8;
                    r = clamp(mr); g = clamp(mg); b = clamp(mb);
                }

                int gr, gg, gb;
                if (bw) {
                    int l = monochromeLuma(r, g, b, bwWeightR, bwWeightG, bwWeightB);
                    // A monochrome stock must remain neutral even if a legacy profile contains
                    // slightly different per-channel gamma/tint values. Average the three tone
                    // LUTs into one shared density curve rather than tinting the grey output.
                    int mono = (lutR[l] + lutG[l] + lutB[l] + 1) / 3;
                    gr = gg = gb = mono;
                } else {
                    gr = lutR[r]; gg = lutG[g]; gb = lutB[b];
                    int l = (77 * gr + 151 * gg + 28 * gb) >> 8;
                    int sv = satTab[l];
                    gr = clamp(l + (((gr - l) * sv) >> 8));
                    gg = clamp(l + (((gg - l) * sv) >> 8));
                    gb = clamp(l + (((gb - l) * sv) >> 8));
                }
                r = gr; g = gg; b = gb;
                if (hueResponse) {
                    int q = applyHueResponse(r, g, b, hueShiftTable, hueSatTable);
                    r = q >> 16 & 255; g = q >> 8 & 255; b = q & 255;
                }

                int lum = (77 * r + 151 * g + 28 * b) >> 8;
                if (sharpAmt > 0) {
                    int blur = (lumIn[Math.max(0, ri - 1) * w + x] + lumIn[Math.min(inRows - 1, ri + 1) * w + x]
                            + lumIn[ri * w + Math.max(0, x - 1)] + lumIn[ri * w + Math.min(w - 1, x + 1)]) >> 2;
                    int delta = (lum - blur) * sharpAmt / 100;
                    r = clamp(r + delta); g = clamp(g + delta); b = clamp(b + delta);
                }

                if (shadowTone != 50 || highlightTone != 50) {
                    lum = (77 * r + 151 * g + 28 * b) >> 8;
                    int shadow = shadowTone == 50 ? 0 : toneWeight(160 - lum);
                    int highlight = highlightTone == 50 ? 0 : toneWeight(lum - 64);
                    int toneDelta = ((shadowTone - 50) * 160 * shadow
                            + (highlightTone - 50) * 160 * highlight) >> 16;
                    r = clamp(r + toneDelta); g = clamp(g + toneDelta); b = clamp(b + toneDelta);
                }

                if (glow != null) {
                    int xa = gx1[x], xb = gx2[x], wx = gwx[x];
                    int p00 = glow[y1 * gw + xa], p01 = glow[y1 * gw + xb];
                    int p10 = glow[y2 * gw + xa], p11 = glow[y2 * gw + xb];
                    int hr = lerp(p00 >> 16 & 255, p01 >> 16 & 255, p10 >> 16 & 255, p11 >> 16 & 255, wx, wy);
                    int hg = lerp(p00 >> 8 & 255, p01 >> 8 & 255, p10 >> 8 & 255, p11 >> 8 & 255, wx, wy);
                    int hb = lerp(p00 & 255, p01 & 255, p10 & 255, p11 & 255, wx, wy);
                    r = screenLinear(r, hr);
                    g = screenLinear(g, hg);
                    b = screenLinear(b, hb);
                }

                if (grainAmt > 0) {
                    int l = (77 * r + 151 * g + 28 * b) >> 8;
                    int medium = grainMedium.sample(x, gy);
                    int coarse = grainCoarse.sample(x, gy);
                    int fine = noise(x, gy, seed);
                    int baseNoise = compositeGrainNoise(fine, medium, coarse);
                    int scale = grainAmt * grainTone[l];
                    int delta = (baseNoise * scale) >> 16;
                    int gain = GRAIN_GAIN[clamp(delta + GRAIN_GAIN_CENTER)];
                    if (grainColour > 0 && !bw) {
                        // Keep the medium/coarse structure correlated between dye layers while
                        // allowing each layer its own fine-grain placement.
                        int redNoise = compositeGrainNoise(
                            noise(x, gy, seed ^ 0x5bd1e995), medium, coarse);
                        int blueNoise = compositeGrainNoise(
                            noise(x, gy, seed ^ 0x1b873593), medium, coarse);
                        int redDelta = (redNoise * scale) >> 16;
                        int blueDelta = (blueNoise * scale) >> 16;
                        redDelta = (delta * (256 - grainColour) + redDelta * grainColour) >> 8;
                        blueDelta = (delta * (256 - grainColour) + blueDelta * grainColour) >> 8;
                        int redGain = GRAIN_GAIN[clamp(redDelta + GRAIN_GAIN_CENTER)];
                        int blueGain = GRAIN_GAIN[clamp(blueDelta + GRAIN_GAIN_CENTER)];
                        r = applyDensityGrain(r, redGain);
                        g = applyDensityGrain(g, gain);
                        b = applyDensityGrain(b, blueGain);
                    } else {
                        r = applyDensityGrain(r, gain);
                        g = applyDensityGrain(g, gain);
                        b = applyDensityGrain(b, gain);
                    }
                }
                out[j * w + x] = 0xFF000000 | clamp(r) << 16 | clamp(g) << 8 | clamp(b);
            }
        }
    }

    private int[] prepareLuminance(int[] input, int width, int rows) {
        if (sharpAmt <= 0) return null;
        int count = width * rows;
        if (lumBuf == null || lumBuf.length < count) lumBuf = new int[count];
        for (int i = 0; i < count; i++) {
            int pixel = input[i];
            if (spectral) pixel = spectralPixel(pixel >> 16 & 255, pixel >> 8 & 255, pixel & 255);
            int r = pixel >> 16 & 255, g = pixel >> 8 & 255, b = pixel & 255;
            lumBuf[i] = bw ? monochromeLuma(r, g, b, bwWeightR, bwWeightG, bwWeightB)
                : (77 * r + 151 * g + 28 * b) >> 8;
        }
        return lumBuf;
    }

    /**
     * Estimates a near-infrared response from visible colour. This is deliberately a material
     * heuristic, not a claim to recover sensor data: the source JPEG contains no NIR channel.
     *
     * The old estimator used broad red/green/blue differences directly. That made every green cast
     * look like foliage, overreacted to broad blue/cyan casts, and could crush dark water. The
     * revised estimator uses soft hue gates and a luminance-aware confidence term instead:
     *   - green-dominant and yellow-green colours raise the foliage estimate;
     *   - red-over-green-over-blue colours give skin/brick only a restrained lift;
     *   - blue-over-green-over-red colours darken progressively as they become brighter, which
     *     favours open sky over dark blue objects and water;
     *   - cyan/cold colours receive only a small residual penalty;
     *   - neutral, purple and magenta colours remain close to their visible luminance.
     *
     * All gates are smooth to avoid hard posterisation at hue boundaries. The feature strength is
     * normalised to the pixel's own luminance, so shaded foliage can still lift. Finally, the
     * profile's positive, row-sum-one matrix mixes visible RGB with the estimated NIR response.
     * Returns packed 0xRRGGBB.
     */
    private int spectralPixel(int r, int g, int b) {
        int lum = (77 * r + 151 * g + 28 * b) >> 8;
        int scale = irScale[lum];

        // Foliage: strict green dominance, plus a softer yellow-green shoulder for sunlit leaves.
        int greenSep = Math.min(g - r, g - b);
        int greenGate = smoothWeight((greenSep - 3) * 256 / 34);
        int greenSignal = Math.max(0, greenSep - 3);
        int green = ((greenSignal * scale) >> 16) * greenGate >> 8;

        int yellowSep = Math.min(r - b, g - b);
        int yellowGate = smoothWeight((g - r + 28) * 256 / 40);
        int yellowSignal = Math.max(0, yellowSep - 16);
        int yellow = (((yellowSignal * scale) >> 16) * yellowGate >> 8) * 112 >> 8;
        int foliage = Math.max(green, yellow);

        // Warm objects (skin, sandstone, brick) can be slightly more reflective, but less than leaves.
        // Requiring green to remain above blue keeps pink and purple objects out of this class.
        int warmSep = Math.min(r - g, g - b + 8);
        int warmGate = smoothWeight((warmSep - 4) * 256 / 34);
        int warmSignal = Math.max(0, warmSep - 4);
        int warm = (((warmSignal * scale) >> 16) * warmGate) >> 8;

        // A clear-sky hue order (B > G > R), attenuated in darker pixels to spare water and clothing.
        int skySep = Math.min(b - g, g - r);
        int skyGate = smoothWeight((skySep - 5) * 256 / 42);
        int skySignal = Math.max(0, skySep - 5);
        int sky = (((skySignal * scale) >> 16) * skyGate) >> 8;
        int skyBrightness = smoothWeight((lum - 55) * 256 / 130);
        sky = sky * skyBrightness >> 8;

        // Cyan water and cold shade are only a secondary clue; avoid counting it again as sky.
        int coolSep = Math.min(g - r, b - r);
        int coolGate = smoothWeight((coolSep - 6) * 256 / 40);
        int coolSignal = Math.max(0, coolSep - 6);
        int cool = (((coolSignal * scale) >> 16) * coolGate) >> 8;
        cool = cool * (256 - skyGate) >> 8;
        int coolPenalty = Math.min(80, cool) * 38 >> 8; // at most 15% of the full sky penalty

        int nir = clamp(lum + ((irG * foliage + irR * warm
                - irB * (sky + coolPenalty)) >> 8));
        int nr = (irM[0] * r + irM[1] * g + irM[2] * b + irM[3] * nir) >> 8;
        int ng = (irM[4] * r + irM[5] * g + irM[6] * b + irM[7] * nir) >> 8;
        int nb = (irM[8] * r + irM[9] * g + irM[10] * b + irM[11] * nir) >> 8;
        return clamp(nr) << 16 | clamp(ng) << 8 | clamp(nb);
    }

    private static int lerp(int a, int b, int c, int d, int wx, int wy) {
        return (((a * (256 - wx) + b * wx) * (256 - wy)) + ((c * (256 - wx) + d * wx) * wy)) >> 16;
    }

    private static int toneWeight(int value) {
        int t = Math.max(0, Math.min(256, value * 256 / 128));
        return t * t * (768 - 2 * t) >> 16;
    }

    private static int smoothWeight(int value) {
        int t = Math.max(0, Math.min(256, value));
        return t * t * (768 - 2 * t) >> 16;
    }

    private static int clamp(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }
}
