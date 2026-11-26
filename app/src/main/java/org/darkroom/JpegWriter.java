/* Darkroom - on-camera film "develop" app for old Sony Android cameras.
 * Copyright (C) 2026 Darkroom contributors
 * Licensed under the GNU General Public License version 2 or later. See LICENSE. */
package org.darkroom;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Streaming baseline JPEG encoder (4:2:0). Rows are fed a few at a time, so a full-size
 * image never has to be held in memory. Pure Java.
 */
public class JpegWriter {
    private static final int[] ZZ = { 0,1,5,6,14,15,27,28, 2,4,7,13,16,26,29,42, 3,8,12,17,25,30,41,43, 9,11,18,24,31,40,44,53,
        10,19,23,32,39,45,52,54, 20,22,33,38,46,51,55,60, 21,34,37,47,50,56,59,61, 35,36,48,49,57,58,62,63 };
    private static final int[] QY = { 16,11,10,16,24,40,51,61, 12,12,14,19,26,58,60,55, 14,13,16,24,40,57,69,56, 14,17,22,29,51,87,80,62,
        18,22,37,56,68,109,103,77, 24,35,55,64,81,104,113,92, 49,64,78,87,103,121,120,101, 72,92,95,98,112,100,103,99 };
    private static final int[] QC = { 17,18,24,47,99,99,99,99, 18,21,26,66,99,99,99,99, 24,26,56,99,99,99,99,99, 47,66,99,99,99,99,99,99,
        99,99,99,99,99,99,99,99, 99,99,99,99,99,99,99,99, 99,99,99,99,99,99,99,99, 99,99,99,99,99,99,99,99 };
    private static final double[] AASF = { 1.0, 1.387039845, 1.306562965, 1.175875602, 1.0, 0.785694958, 0.541196100, 0.275899379 };

    private static final int[] DC_L_BITS = { 0,0,1,5,1,1,1,1,1,1,0,0,0,0,0,0,0 };
    private static final int[] DC_C_BITS = { 0,0,3,1,1,1,1,1,1,1,1,1,0,0,0,0,0 };
    private static final int[] DC_VALS = { 0,1,2,3,4,5,6,7,8,9,10,11 };
    private static final int[] AC_L_BITS = { 0,0,2,1,3,3,2,4,3,5,5,4,4,0,0,1,0x7d };
    private static final int[] AC_L_VALS = {
        0x01,0x02,0x03,0x00,0x04,0x11,0x05,0x12,0x21,0x31,0x41,0x06,0x13,0x51,0x61,0x07,0x22,0x71,0x14,0x32,0x81,0x91,0xa1,0x08,
        0x23,0x42,0xb1,0xc1,0x15,0x52,0xd1,0xf0,0x24,0x33,0x62,0x72,0x82,0x09,0x0a,0x16,0x17,0x18,0x19,0x1a,0x25,0x26,0x27,0x28,
        0x29,0x2a,0x34,0x35,0x36,0x37,0x38,0x39,0x3a,0x43,0x44,0x45,0x46,0x47,0x48,0x49,0x4a,0x53,0x54,0x55,0x56,0x57,0x58,0x59,
        0x5a,0x63,0x64,0x65,0x66,0x67,0x68,0x69,0x6a,0x73,0x74,0x75,0x76,0x77,0x78,0x79,0x7a,0x83,0x84,0x85,0x86,0x87,0x88,0x89,
        0x8a,0x92,0x93,0x94,0x95,0x96,0x97,0x98,0x99,0x9a,0xa2,0xa3,0xa4,0xa5,0xa6,0xa7,0xa8,0xa9,0xaa,0xb2,0xb3,0xb4,0xb5,0xb6,
        0xb7,0xb8,0xb9,0xba,0xc2,0xc3,0xc4,0xc5,0xc6,0xc7,0xc8,0xc9,0xca,0xd2,0xd3,0xd4,0xd5,0xd6,0xd7,0xd8,0xd9,0xda,0xe1,0xe2,
        0xe3,0xe4,0xe5,0xe6,0xe7,0xe8,0xe9,0xea,0xf1,0xf2,0xf3,0xf4,0xf5,0xf6,0xf7,0xf8,0xf9,0xfa };
    private static final int[] AC_C_BITS = { 0,0,2,1,2,4,4,3,4,7,5,4,4,0,1,2,0x77 };
    private static final int[] AC_C_VALS = {
        0x00,0x01,0x02,0x03,0x11,0x04,0x05,0x21,0x31,0x06,0x12,0x41,0x51,0x07,0x61,0x71,0x13,0x22,0x32,0x81,0x08,0x14,0x42,0x91,
        0xa1,0xb1,0xc1,0x09,0x23,0x33,0x52,0xf0,0x15,0x62,0x72,0xd1,0x0a,0x16,0x24,0x34,0xe1,0x25,0xf1,0x17,0x18,0x19,0x1a,0x26,
        0x27,0x28,0x29,0x2a,0x35,0x36,0x37,0x38,0x39,0x3a,0x43,0x44,0x45,0x46,0x47,0x48,0x49,0x4a,0x53,0x54,0x55,0x56,0x57,0x58,
        0x59,0x5a,0x63,0x64,0x65,0x66,0x67,0x68,0x69,0x6a,0x73,0x74,0x75,0x76,0x77,0x78,0x79,0x7a,0x82,0x83,0x84,0x85,0x86,0x87,
        0x88,0x89,0x8a,0x92,0x93,0x94,0x95,0x96,0x97,0x98,0x99,0x9a,0xa2,0xa3,0xa4,0xa5,0xa6,0xa7,0xa8,0xa9,0xaa,0xb2,0xb3,0xb4,
        0xb5,0xb6,0xb7,0xb8,0xb9,0xba,0xc2,0xc3,0xc4,0xc5,0xc6,0xc7,0xc8,0xc9,0xca,0xd2,0xd3,0xd4,0xd5,0xd6,0xd7,0xd8,0xd9,0xda,
        0xe2,0xe3,0xe4,0xe5,0xe6,0xe7,0xe8,0xe9,0xea,0xf2,0xf3,0xf4,0xf5,0xf6,0xf7,0xf8,0xf9,0xfa };

    private final OutputStream os;
    private final String comment;
    private final byte[] exif;
    private final int w, h, pw;
    private final int[] qYz = new int[64], qCz = new int[64];
    private final float[] fqY = new float[64], fqC = new float[64];
    private final int[] dcLCode = new int[256], dcLLen = new int[256], dcCCode = new int[256], dcCLen = new int[256];
    private final int[] acLCode = new int[256], acLLen = new int[256], acCCode = new int[256], acCLen = new int[256];
    private final float[][] yP = new float[16][], cbP = new float[16][], crP = new float[16][];
    private final float[] blk = new float[64];
    private final int[] zz = new int[64];
    private int filled, bitBuf, bitCnt, prevY, prevCb, prevCr;

    public JpegWriter(OutputStream os, int w, int h, int quality) throws IOException {
        this(os, w, h, quality, null);
    }

    public JpegWriter(OutputStream os, int w, int h, int quality, String comment) throws IOException {
        this(os, w, h, quality, comment, null);
    }

    public JpegWriter(OutputStream os, int w, int h, int quality, String comment, byte[] exif) throws IOException {
        this.os = os; this.w = w; this.h = h; this.pw = (w + 15) & ~15;
        this.comment = comment;
        this.exif = exif;
        for (int i = 0; i < 16; i++) { yP[i] = new float[pw]; cbP[i] = new float[pw]; crP[i] = new float[pw]; }
        prepareQuantization(quality);
        build(DC_L_BITS, DC_VALS, dcLCode, dcLLen); build(DC_C_BITS, DC_VALS, dcCCode, dcCLen);
        build(AC_L_BITS, AC_L_VALS, acLCode, acLLen); build(AC_C_BITS, AC_C_VALS, acCCode, acCLen);
        header();
    }

    private void prepareQuantization(int quality) {
        int sf = quality < 50 ? 5000 / Math.max(1, quality) : 200 - quality * 2;
        for (int i = 0; i < 64; i++) {
            int y = Math.max(1, Math.min(255, (QY[i] * sf + 50) / 100));
            int c = Math.max(1, Math.min(255, (QC[i] * sf + 50) / 100));
            qYz[ZZ[i]] = y; qCz[ZZ[i]] = c;
            double s = AASF[i >> 3] * AASF[i & 7] * 8.0;
            fqY[i] = (float) (1.0 / (y * s)); fqC[i] = (float) (1.0 / (c * s));
        }
    }

    private static void build(int[] bits, int[] vals, int[] code, int[] len) {
        int c = 0, k = 0;
        for (int l = 1; l <= 16; l++) {
            for (int i = 0; i < bits[l]; i++) { int v = vals[k++]; code[v] = c; len[v] = l; c++; }
            c <<= 1;
        }
    }

    private void w16(int v) throws IOException { os.write(v >> 8); os.write(v & 255); }

    private void dht(int tcth, int[] bits, int[] vals) throws IOException {
        w16(0xFFC4); w16(19 + vals.length); os.write(tcth);
        for (int i = 1; i <= 16; i++) os.write(bits[i]);
        for (int v : vals) os.write(v);
    }

    private void header() throws IOException {
        w16(0xFFD8);
        w16(0xFFE0); w16(16); os.write(new byte[] { 'J','F','I','F',0, 1,1, 0, 0,1, 0,1, 0,0 });
        writeMetadata();
        writeQuantizationTables();
        writeFrameAndScanHeaders();
    }

    private void writeMetadata() throws IOException {
        if (exif != null) {
            if (exif.length > 65533) throw new IOException("JPEG EXIF too long");
            w16(0xFFE1); w16(exif.length + 2); os.write(exif);
        }
        if (comment != null) {
            byte[] data = comment.getBytes("UTF-8");
            if (data.length > 65533) throw new IOException("JPEG comment too long");
            w16(0xFFFE); w16(data.length + 2); os.write(data);
        }
    }

    private void writeQuantizationTables() throws IOException {
        w16(0xFFDB); w16(67); os.write(0); for (int i = 0; i < 64; i++) os.write(qYz[i]);
        w16(0xFFDB); w16(67); os.write(1); for (int i = 0; i < 64; i++) os.write(qCz[i]);
    }

    private void writeFrameAndScanHeaders() throws IOException {
        w16(0xFFC0); w16(17); os.write(8); w16(h); w16(w); os.write(3);
        os.write(1); os.write(0x22); os.write(0); os.write(2); os.write(0x11); os.write(1); os.write(3); os.write(0x11); os.write(1);
        dht(0x00, DC_L_BITS, DC_VALS); dht(0x10, AC_L_BITS, AC_L_VALS);
        dht(0x01, DC_C_BITS, DC_VALS); dht(0x11, AC_C_BITS, AC_C_VALS);
        w16(0xFFDA); w16(12); os.write(3); os.write(1); os.write(0); os.write(2); os.write(0x11); os.write(3); os.write(0x11);
        os.write(0); os.write(63); os.write(0);
    }

    /** Adds 'rows' rows (ARGB ints) from px. Any number of rows per call. */
    public void writeRows(int[] px, int off, int stride, int rows) throws IOException {
        for (int r = 0; r < rows; r++) {
            int base = off + r * stride, row = filled;
            float[] y = yP[row], cb = cbP[row], cr = crP[row];
            for (int x = 0; x < w; x++) {
                int p = px[base + x];
                float R = p >> 16 & 255, G = p >> 8 & 255, B = p & 255;
                y[x] = 0.299f * R + 0.587f * G + 0.114f * B;
                cb[x] = -0.168736f * R - 0.331264f * G + 0.5f * B + 128f;
                cr[x] = 0.5f * R - 0.418688f * G - 0.081312f * B + 128f;
            }
            for (int x = w; x < pw; x++) { y[x] = y[w - 1]; cb[x] = cb[w - 1]; cr[x] = cr[w - 1]; }
            if (++filled == 16) { mcuRow(); filled = 0; }
        }
    }

    public void finish() throws IOException {
        if (filled > 0) {
            for (int r = filled; r < 16; r++) {
                System.arraycopy(yP[filled - 1], 0, yP[r], 0, pw);
                System.arraycopy(cbP[filled - 1], 0, cbP[r], 0, pw);
                System.arraycopy(crP[filled - 1], 0, crP[r], 0, pw);
            }
            mcuRow(); filled = 0;
        }
        if (bitCnt > 0) bits((1 << (8 - bitCnt)) - 1, 8 - bitCnt);
        w16(0xFFD9);
        os.flush();
    }

    private void mcuRow() throws IOException {
        for (int mx = 0; mx < pw; mx += 16) {
            for (int by = 0; by < 2; by++)
                for (int bx = 0; bx < 2; bx++) {
                    for (int i = 0; i < 8; i++)
                        for (int j = 0; j < 8; j++) blk[i * 8 + j] = yP[by * 8 + i][mx + bx * 8 + j] - 128f;
                    prevY = block(fqY, prevY, dcLCode, dcLLen, acLCode, acLLen);
                }
            for (int i = 0; i < 8; i++)
                for (int j = 0; j < 8; j++) {
                    int x = mx + 2 * j;
                    blk[i * 8 + j] = (cbP[2 * i][x] + cbP[2 * i][x + 1] + cbP[2 * i + 1][x] + cbP[2 * i + 1][x + 1]) * 0.25f - 128f;
                }
            prevCb = block(fqC, prevCb, dcCCode, dcCLen, acCCode, acCLen);
            for (int i = 0; i < 8; i++)
                for (int j = 0; j < 8; j++) {
                    int x = mx + 2 * j;
                    blk[i * 8 + j] = (crP[2 * i][x] + crP[2 * i][x + 1] + crP[2 * i + 1][x] + crP[2 * i + 1][x + 1]) * 0.25f - 128f;
                }
            prevCr = block(fqC, prevCr, dcCCode, dcCLen, acCCode, acCLen);
        }
    }

    private void bits(int code, int len) throws IOException {
        bitBuf = (bitBuf << len) | (code & ((1 << len) - 1));
        bitCnt += len;
        while (bitCnt >= 8) {
            int b = (bitBuf >> (bitCnt - 8)) & 255;
            os.write(b);
            if (b == 255) os.write(0);
            bitCnt -= 8;
        }
        bitBuf &= (1 << bitCnt) - 1;
    }

    private int block(float[] fq, int prevDC, int[] dcC, int[] dcL, int[] acC, int[] acL) throws IOException {
        fdct();
        for (int i = 0; i < 64; i++) {
            float v = blk[i] * fq[i];
            zz[ZZ[i]] = (int) (v > 0 ? v + 0.5f : v - 0.5f);
        }
        int diff = zz[0] - prevDC;
        int a = Math.abs(diff), cat = 32 - Integer.numberOfLeadingZeros(a);
        bits(dcC[cat], dcL[cat]);
        if (cat > 0) bits(diff < 0 ? diff - 1 : diff, cat);
        int run = 0;
        for (int k = 1; k < 64; k++) {
            int v = zz[k];
            if (v == 0) { run++; continue; }
            while (run > 15) { bits(acC[0xF0], acL[0xF0]); run -= 16; }
            int c = 32 - Integer.numberOfLeadingZeros(Math.abs(v));
            int sym = (run << 4) | c;
            bits(acC[sym], acL[sym]);
            bits(v < 0 ? v - 1 : v, c);
            run = 0;
        }
        if (run > 0) bits(acC[0], acL[0]);
        return zz[0];
    }

    /** AAN float DCT, in place on blk (scaled; the scale is folded into fq). */
    private void fdct() {
        float[] d = blk;
        for (int pass = 0; pass < 2; pass++) {
            int step = pass == 0 ? 1 : 8, lines = pass == 0 ? 8 : 1, lineStep = pass == 0 ? 8 : 1;
            for (int i = 0; i < 8; i++) {
                int o = i * lineStep;
                float d0 = d[o], d1 = d[o + step], d2 = d[o + 2 * step], d3 = d[o + 3 * step];
                float d4 = d[o + 4 * step], d5 = d[o + 5 * step], d6 = d[o + 6 * step], d7 = d[o + 7 * step];
                float t0 = d0 + d7, t7 = d0 - d7, t1 = d1 + d6, t6 = d1 - d6, t2 = d2 + d5, t5 = d2 - d5, t3 = d3 + d4, t4 = d3 - d4;
                float t10 = t0 + t3, t13 = t0 - t3, t11 = t1 + t2, t12 = t1 - t2;
                d[o] = t10 + t11; d[o + 4 * step] = t10 - t11;
                float z1 = (t12 + t13) * 0.707106781f;
                d[o + 2 * step] = t13 + z1; d[o + 6 * step] = t13 - z1;
                t10 = t4 + t5; t11 = t5 + t6; t12 = t6 + t7;
                float z5 = (t10 - t12) * 0.382683433f;
                float z2 = 0.541196100f * t10 + z5, z4 = 1.306562965f * t12 + z5, z3 = t11 * 0.707106781f;
                float z11 = t7 + z3, z13 = t7 - z3;
                d[o + 5 * step] = z13 + z2; d[o + 3 * step] = z13 - z2;
                d[o + step] = z11 + z4; d[o + 7 * step] = z11 - z4;
            }
        }
    }
}
