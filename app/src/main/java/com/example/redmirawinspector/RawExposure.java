package com.example.redmirawinspector;

/**
 * Scene-referred exposure normalisation for LibRaw RGB16 sRGB output.
 *
 * Phone DNGs carry no baseline exposure or tone curve, so the straight LibRaw
 * decode is typically 2-3 stops darker than the phone's own JPEG. This applies one
 * linear-light gain (chosen from the log-average luminance) followed by a soft
 * highlight shoulder, so brightened highlights roll off instead of clipping.
 */
final class RawExposure {
    private static final double TARGET_KEY = 0.10;
    private static final double MIN_GAIN = 1.0;
    private static final double MAX_GAIN = 8.0;
    private static final double SHOULDER_START = 0.55;
    private static final int MAX = 65535;

    private RawExposure() { }

    /** Brightens the interleaved RGB16 buffer in place; returns the gain applied. */
    static double normalize(short[] rgb16) {
        if (rgb16 == null || rgb16.length < 3) return 1.0;
        double[] linear = new double[MAX + 1];
        for (int i = 0; i <= MAX; i++) linear[i] = srgbToLinear(i / (double) MAX);

        int step = Math.max(1, rgb16.length / 3 / 400000) * 3;
        double logSum = 0;
        long count = 0;
        for (int p = 0; p + 2 < rgb16.length; p += step) {
            double lum = 0.2126 * linear[rgb16[p] & 0xffff]
                    + 0.7152 * linear[rgb16[p + 1] & 0xffff]
                    + 0.0722 * linear[rgb16[p + 2] & 0xffff];
            logSum += Math.log(Math.max(lum, 1e-4));
            count++;
        }
        if (count == 0) return 1.0;
        double gain = Math.max(MIN_GAIN, Math.min(MAX_GAIN, TARGET_KEY / Math.exp(logSum / count)));
        if (gain < 1.05) return 1.0;

        short[] lut = new short[MAX + 1];
        for (int i = 0; i <= MAX; i++) {
            double v = shoulder(linear[i] * gain);
            lut[i] = (short) Math.round(linearToSrgb(v) * MAX);
        }
        for (int i = 0; i < rgb16.length; i++) rgb16[i] = lut[rgb16[i] & 0xffff];
        return gain;
    }

    private static double shoulder(double x) {
        if (x <= SHOULDER_START) return x;
        double room = 1.0 - SHOULDER_START;
        return SHOULDER_START + room * (1.0 - Math.exp(-(x - SHOULDER_START) / room));
    }

    private static double srgbToLinear(double s) {
        return s <= 0.04045 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
    }

    private static double linearToSrgb(double v) {
        v = Math.max(0, Math.min(1, v));
        return v <= 0.0031308 ? 12.92 * v : 1.055 * Math.pow(v, 1.0 / 2.4) - 0.055;
    }
}
