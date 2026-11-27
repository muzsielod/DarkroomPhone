/* Darkroom - on-camera film "develop" app for old Sony Android cameras.
 * Copyright (C) 2026 Darkroom contributors
 * Licensed under the GNU General Public License version 2 or later. See LICENSE. */
package org.darkroom;

import android.content.Context;
import android.content.SharedPreferences;

/** Saved choices, shared by the UI and the background service. */
public class Prefs {
    private static SharedPreferences sp(Context c) { return c.getSharedPreferences("darkroom", Context.MODE_PRIVATE); }

    public static FilmStock stock(Context c) {
        String id = sp(c).getString("stock", "gold200");
        for (FilmStock s : FilmCatalog.all(c)) if (s.id.equals(id)) return s;
        return FilmCatalog.all(c).get(0);
    }
    public static void setStock(Context c, String id) {
        if (!sp(c).edit().putString("stock", id).commit())
            throw new IllegalStateException("Could not save selected film");
    }

    public static DevelopSettings settings(Context c) {
        return settings(c, stock(c));
    }

    public static DevelopSettings settings(Context c, FilmStock stock) {
        return settings(sp(c), stock);
    }

    static synchronized DevelopSettings settings(SharedPreferences p, FilmStock stock) {
        DevelopSettings s = DevelopSettings.forStock(stock);
        String prefix = "film." + stock.id + ".";
        if (p.getInt(prefix + "profileRevision", 0) != stock.profileRevision) {
            save(p, stock, s);
            return s;
        }
        s.highlightTone = p.getInt(prefix + "highlightTone", s.highlightTone);
        s.shadowTone = p.getInt(prefix + "shadowTone", s.shadowTone);
        s.grain = p.getInt(prefix + "grain", s.grain);
        s.detail = p.getInt(prefix + "detail", s.detail);
        s.halation = p.getInt(prefix + "halation", s.halation);
        s.contrast = p.getInt(prefix + "contrast", s.contrast);
        s.saturation = p.getInt(prefix + "saturation", s.saturation);
        s.highlightRolloff = p.getInt(prefix + "highlightRolloff", s.highlightRolloff);
        s.bwFilter = Math.max(0, Math.min(5, p.getInt(prefix + "bwFilter", s.bwFilter)));
        return s;
    }
    public static void save(Context c, DevelopSettings s) {
        save(sp(c), stock(c), s);
    }

    /** Save edits for the specified film, without depending on whichever profile is selected later. */
    public static void saveForStock(Context c, FilmStock stock, DevelopSettings s) {
        if (stock == null || s == null) throw new IllegalArgumentException("Film and settings are required");
        save(sp(c), stock, s);
    }

    static synchronized void save(SharedPreferences p, FilmStock stock, DevelopSettings s) {
        String prefix = "film." + stock.id + ".";
        boolean saved = p.edit().putInt(prefix + "profileRevision", stock.profileRevision)
            .putInt(prefix + "highlightTone", s.highlightTone)
            .putInt(prefix + "shadowTone", s.shadowTone).putInt(prefix + "grain", s.grain)
            .putInt(prefix + "detail", s.detail).putInt(prefix + "halation", s.halation)
            .putInt(prefix + "contrast", s.contrast).putInt(prefix + "saturation", s.saturation)
            .putInt(prefix + "highlightRolloff", s.highlightRolloff)
            .putInt(prefix + "bwFilter", Math.max(0, Math.min(5, s.bwFilter))).commit();
        if (!saved) throw new IllegalStateException("Could not save film settings for " + stock.id);
    }

    public static String outputFormat(Context c) {
        String value = sp(c).getString("output_format", OutputFormat.JPEG);
        return OutputFormat.isValid(value) ? value : OutputFormat.JPEG;
    }

    public static void setOutputFormat(Context c, String value) {
        if (!OutputFormat.isValid(value)) throw new IllegalArgumentException("Invalid output format");
        if (!sp(c).edit().putString("output_format", value).commit())
            throw new IllegalStateException("Could not save output format");
    }

    public static boolean fullRes(Context c) { return sp(c).getBoolean("fullres", false); }
    public static void setFullRes(Context c, boolean v) { sp(c).edit().putBoolean("fullres", v).commit(); }
    public static boolean dateImprint(Context c) { return dateImprint(sp(c)); }
    static boolean dateImprint(SharedPreferences p) { return p.getBoolean("dateImprint", false); }
    public static boolean diagnosticLogging(Context c) { return sp(c).getBoolean("diagnosticLogging", false); }
    public static void setDiagnosticLogging(Context c, boolean enabled) {
        if (!sp(c).edit().putBoolean("diagnosticLogging", enabled).commit())
            throw new IllegalStateException("Could not save diagnostic logging preference");
    }
    public static void setDateImprint(Context c, boolean v) {
        if (!sp(c).edit().putBoolean("dateImprint", v).commit()) {
            throw new IllegalStateException("Could not save date imprint preference");
        }
    }
}
