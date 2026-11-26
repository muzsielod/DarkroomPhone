/* Darkroom - on-camera film "develop" app for old Sony Android cameras.
 * Copyright (C) 2026 Darkroom contributors
 * Licensed under the GNU General Public License version 2 or later. See LICENSE. */
package org.darkroom;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * A film look: tone curve, colour response, grain and halation parameters.
 * Profiles are loaded from built-in assets and optional files on the card.
 */
public class FilmStock {
    public final String id, name, description;
    public double contrast = 1.0, black = 0.0, white = 1.0, sat = 1.0;
    public double gammaR = 1.0, gammaG = 1.0, gammaB = 1.0;      // <1 brightens that channel
    public double shadowR, shadowG, shadowB;                       // tint added in shadows (0..1 scale)
    public double highR, highG, highB;                             // tint added in highlights
    public double mixRG, mixRB, mixGR, mixGB, mixBR, mixBG;        // share of one channel mixed into another
    public double satShadow, satHigh;                              // saturation change in shadows/highlights (-1..1)
    // Optional perceptual colour response, sampled around the hue wheel. Order: red, orange,
    // yellow, green, cyan, blue, purple, magenta. Missing keys preserve legacy custom looks.
    public final double[] hueShift = new double[8];                 // degrees, -30..30
    public final double[] hueSat = new double[8];                  // relative saturation change, -0.5..0.5
    public double toneToe;                                          // shadow lift/crush, -0.12..0.12
    public double toneShoulder;                                     // highlight compression, 0..0.8
    // Effective panchromatic RGB sensitivity for monochrome conversion. These are relative
    // sensor-band weights, not claims about laboratory-measured emulsion spectral curves.
    public double bwRedSensitivity = 0.299, bwGreenSensitivity = 0.587, bwBlueSensitivity = 0.114;
    public double grainFloor = 0.125;                              // grain left in shadows/highlights (0..1)
    public double grainColor;                                      // 0 mono grain .. 1 independent per-channel grain
    public double halationRadius = 0.033;                          // glow radius as a share of the image long edge
    public double halationR = 1.0, halationG = 0.35, halationB = 0.10; // glow colour / linear channel gains
    public double halationThreshold = 0.68;                         // linear-light highlight-key midpoint
    public double halationSoftness = 0.20;                          // linear-light soft-knee width
    public double halationBloom = 0.35;                             // broad diffusion contribution (0..1)
    public boolean bw;
    public boolean builtIn;
    public double grain = 0.4;       // 0..1 base strength
    public int grainSize = 1;        // grain scale; cell is 4 px at ~3MP working size
    public double halation = 0.3;    // 0..1 base strength
    public int highlightRolloff = 0; // 0..100; older custom films retain their existing look
    public int detail = 50;          // initial Detail slider 0..100; below 50 applies chroma noise reduction
    public int profileRevision = 1;
    public int order = 100;          // position in the film carousel
    public String logo;              // short text shown in the logo badge (1-3 characters)
    public String artwork;           // optional built-in card artwork
    public int accent = 0xFFC8A04A;  // colour of the film box card

    // Optional infrared / full-spectrum stage. It estimates how bright a surface would look in
    // near-infrared (NIR) from its visible colour, then builds each output channel from the
    // visible R, G, B and that estimate. See FilmLook.spectralPixel and the README.
    public boolean spectral;                                       // true when any ir* key is present
    public double irGreen = 1.8, irBlue = 1.8, irRed = 0.5;        // foliage lift, clear-sky/cool suppression, warm-material lift
    public double[] irOut = { 1, 0, 0, 0,  0, 1, 0, 0,  0, 0, 1, 0 }; // rows R', G', B' over (R, G, B, NIR)

    public FilmStock(String id, String name, String description) {
        this.id = id; this.name = name; this.description = description;
        this.logo = name.length() > 0 ? name.substring(name.length() - 1).toUpperCase() : "?";
    }

    public static FilmStock read(String file, InputStream in, boolean builtIn) throws IOException {
        Properties p = new Properties();
        p.load(in);
        String id = file.substring(0, file.length() - 5);
        String name = p.getProperty("name", id).trim();
        FilmStock s = new FilmStock(id, name, p.getProperty("description", "").trim());
        s.builtIn = builtIn;
        s.order = (int) num(p, "order", 100);
        readToneAndEffects(p, s);
        readHueResponse(p, s);
        readMonochromeResponse(p, s);
        s.toneToe = bounded(p, "toneToe", 0, -0.12, 0.12);
        s.toneShoulder = bounded(p, "toneShoulder", 0, 0, 0.8);
        readProfileRevisionAndRolloff(p, s);
        readDetail(p, s);
        readArtwork(p, s);
        readSpectral(p, s);
        return s;
    }

    private static void readToneAndEffects(Properties p, FilmStock s) {
        s.contrast = num(p, "contrast", s.contrast); s.black = num(p, "black", s.black);
        s.white = num(p, "white", s.white); s.sat = num(p, "sat", s.sat);
        s.gammaR = num(p, "gammaR", 1); s.gammaG = num(p, "gammaG", 1); s.gammaB = num(p, "gammaB", 1);
        s.shadowR = num(p, "shadowR", 0); s.shadowG = num(p, "shadowG", 0); s.shadowB = num(p, "shadowB", 0);
        s.highR = num(p, "highR", 0); s.highG = num(p, "highG", 0); s.highB = num(p, "highB", 0);
        s.bw = "true".equalsIgnoreCase(p.getProperty("bw", "false").trim());
        s.grain = num(p, "grain", s.grain); s.grainSize = (int) num(p, "grainSize", s.grainSize);
        s.halation = num(p, "halation", s.halation);
        s.mixRG = num(p, "mixRG", 0); s.mixRB = num(p, "mixRB", 0); s.mixGR = num(p, "mixGR", 0);
        s.mixGB = num(p, "mixGB", 0); s.mixBR = num(p, "mixBR", 0); s.mixBG = num(p, "mixBG", 0);
        s.satShadow = num(p, "satShadow", 0); s.satHigh = num(p, "satHigh", 0);
        s.grainFloor = Math.max(0, Math.min(1, num(p, "grainFloor", s.grainFloor)));
        s.grainColor = Math.max(0, Math.min(1, num(p, "grainColor", 0)));
        s.halationRadius = Math.max(0.005, Math.min(0.08, num(p, "halationRadius", s.halationRadius)));
        s.halationR = Math.max(0, Math.min(1, num(p, "halationR", s.halationR)));
        s.halationG = Math.max(0, Math.min(1, num(p, "halationG", s.halationG)));
        s.halationB = Math.max(0, Math.min(1, num(p, "halationB", s.halationB)));
        s.halationThreshold = bounded(p, "halationThreshold", s.halationThreshold, 0.25, 0.98);
        s.halationSoftness = bounded(p, "halationSoftness", s.halationSoftness, 0.02, 0.60);
        s.halationBloom = bounded(p, "halationBloom", s.halationBloom, 0, 1);
    }

    private static final String[] HUE_NAMES = {
        "Red", "Orange", "Yellow", "Green", "Cyan", "Blue", "Purple", "Magenta"
    };

    private static void readHueResponse(Properties p, FilmStock s) {
        for (int i = 0; i < HUE_NAMES.length; i++) {
            String shiftKey = "hueShift" + HUE_NAMES[i];
            String satKey = "hueSat" + HUE_NAMES[i];
            s.hueShift[i] = bounded(p, shiftKey, 0, -30, 30);
            s.hueSat[i] = bounded(p, satKey, 0, -0.5, 0.5);
        }
    }

    private static void readMonochromeResponse(Properties p, FilmStock s) {
        s.bwRedSensitivity = bounded(p, "bwRed", 0.299, 0, 4);
        s.bwGreenSensitivity = bounded(p, "bwGreen", 0.587, 0, 4);
        s.bwBlueSensitivity = bounded(p, "bwBlue", 0.114, 0, 4);
        if (s.bwRedSensitivity + s.bwGreenSensitivity + s.bwBlueSensitivity <= 0) {
            throw new IllegalArgumentException("A profile needs at least one positive bwRed/bwGreen/bwBlue sensitivity");
        }
    }

    private static double bounded(Properties p, String key, double def, double min, double max) {
        double value = num(p, key, def);
        if (Double.isNaN(value) || Double.isInfinite(value) || value < min || value > max) {
            throw new IllegalArgumentException(key + " must be between " + min + " and " + max);
        }
        return value;
    }

    private static void readProfileRevisionAndRolloff(Properties p, FilmStock s) {
        double revision = num(p, "profileRevision", 1);
        if (Double.isNaN(revision) || Double.isInfinite(revision)
                || revision < 1 || revision > Integer.MAX_VALUE || revision != Math.floor(revision)) {
            throw new IllegalArgumentException("profileRevision must be a positive integer");
        }
        s.profileRevision = (int) revision;
        double rolloff = num(p, "highlightRolloff", 0);
        if (Double.isNaN(rolloff) || Double.isInfinite(rolloff)
                || rolloff < 0 || rolloff > 100 || rolloff != Math.floor(rolloff)) {
            throw new IllegalArgumentException("highlightRolloff must be an integer from 0 to 100");
        }
        s.highlightRolloff = (int) rolloff;
    }

    private static void readDetail(Properties p, FilmStock s) {
        double detail = num(p, "detail", 50);
        if (Double.isNaN(detail) || Double.isInfinite(detail)
                || detail < 0 || detail > 100 || detail != Math.floor(detail)) {
            throw new IllegalArgumentException("detail must be an integer from 0 to 100");
        }
        s.detail = (int) detail;
    }

    private static void readArtwork(Properties p, FilmStock s) {
        String logo = p.getProperty("logo");
        if (logo != null && logo.trim().length() > 0) s.logo = logo.trim();
        s.artwork = p.getProperty("artwork", "").trim();
        String accent = p.getProperty("accent");
        if (accent != null) s.accent = 0xFF000000 | (int) Long.parseLong(accent.trim(), 16);
    }

    private static final String[] IR_OUT_KEYS = { "irOutR", "irOutG", "irOutB" };

    private static void readSpectral(Properties p, FilmStock s) {
        String[] keys = { "irGreen", "irBlue", "irRed", "irOutR", "irOutG", "irOutB" };
        boolean any = false;
        for (int i = 0; i < keys.length; i++) if (p.getProperty(keys[i]) != null) any = true;
        if (!any) return;
        s.spectral = true;
        s.irGreen = irGain(p, "irGreen", s.irGreen);
        s.irBlue = irGain(p, "irBlue", s.irBlue);
        s.irRed = irGain(p, "irRed", s.irRed);
        for (int row = 0; row < 3; row++) {
            String value = p.getProperty(IR_OUT_KEYS[row]);
            if (value == null) continue; // that row stays an identity row
            String[] parts = value.split(",");
            if (parts.length != 4) {
                throw new IllegalArgumentException(IR_OUT_KEYS[row] + " needs four comma-separated values (R, G, B, NIR)");
            }
            for (int i = 0; i < 4; i++) {
                double v = Double.parseDouble(parts[i].trim());
                if (Double.isNaN(v) || Double.isInfinite(v) || v < -4 || v > 4) {
                    throw new IllegalArgumentException(IR_OUT_KEYS[row] + " values must be between -4 and 4");
                }
                s.irOut[row * 4 + i] = v;
            }
        }
    }

    private static double irGain(Properties p, String key, double def) {
        double v = num(p, key, def);
        if (Double.isNaN(v) || Double.isInfinite(v) || v < 0 || v > 4) {
            throw new IllegalArgumentException(key + " must be between 0 and 4");
        }
        return v;
    }

    private static double num(Properties p, String key, double def) {
        String v = p.getProperty(key);
        return v == null ? def : Double.parseDouble(v.trim());
    }
}
