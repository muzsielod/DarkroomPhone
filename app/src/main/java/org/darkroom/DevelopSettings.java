/* Darkroom - on-camera film "develop" app for old Sony Android cameras.
 * Copyright (C) 2026 Darkroom contributors
 * Licensed under the GNU General Public License version 2 or later. See LICENSE. */
package org.darkroom;

/** General sliders are 0..100; bwFilter is a preset index from 0..5. */
public class DevelopSettings {
    public int highlightTone = 50;
    public int shadowTone = 50;
    public int grain = 50;
    public int detail = 50;
    public int halation = 0;
    public int contrast = 50;
    public int saturation = 50;
    public int highlightRolloff = 0;
    /** 0 neutral, 1 yellow, 2 orange, 3 red, 4 green, 5 blue. */
    public int bwFilter = 0;

    void setSliderValue(int index, int value) {
        switch (index) {
            case 0: highlightTone = value; break;
            case 1: shadowTone = value; break;
            case 2: grain = value; break;
            case 3: detail = value; break;
            case 4: halation = value; break;
            case 5: contrast = value; break;
            case 6: saturation = value; break;
            case 7: highlightRolloff = value; break;
            case 8: bwFilter = Math.max(0, Math.min(5, value)); break;
            default: throw new IllegalArgumentException("Invalid settings slider: " + index);
        }
    }

    public static DevelopSettings forStock(FilmStock stock) {
        DevelopSettings s = new DevelopSettings();
        s.grain = clamp((int) Math.round(stock.grain * 50));
        s.halation = clamp((int) Math.round(stock.halation * 10));
        s.contrast = clamp((int) Math.round(stock.contrast * 50));
        s.saturation = clamp((int) Math.round(stock.sat * 50));
        s.highlightRolloff = clamp(stock.highlightRolloff);
        s.detail = clamp(stock.detail);
        return s;
    }

    private static int clamp(int value) { return Math.max(0, Math.min(100, value)); }
}
