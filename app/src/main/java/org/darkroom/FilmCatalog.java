/* Darkroom - GPL-2.0-or-later. */
package org.darkroom;

import android.content.Context;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public final class FilmCatalog {
    private static List<FilmStock> cache;

    public static synchronized List<FilmStock> all(Context c) {
        if (cache != null) return cache;
        List<FilmStock> films = new ArrayList<FilmStock>();
        loadBuiltInFilms(c, films);
        if (films.isEmpty()) {
            Log.e("Darkroom", "No film profiles could be loaded; using neutral fallback");
            films.add(new FilmStock("neutral", "Neutral", "No film look"));
        }
        sortFilms(films);
        cache = films;
        return films;
    }

    private static void loadBuiltInFilms(Context context, List<FilmStock> films) {
        try {
            String[] names = context.getAssets().list("films");
            for (int i = 0; names != null && i < names.length; i++) {
                if (!names[i].endsWith(".film")) continue;
                InputStream in = context.getAssets().open("films/" + names[i]);
                try { add(films, names[i], in, true); } finally { in.close(); }
            }
        } catch (IOException e) {
            Log.e("Darkroom", "Could not load built-in films", e);
        }
    }

    static void sortFilms(List<FilmStock> films) {
        Collections.sort(films, new Comparator<FilmStock>() {
            public int compare(FilmStock a, FilmStock b) {
                if (a.bw != b.bw) return a.bw ? 1 : -1;
                if (a.order != b.order) return a.order < b.order ? -1 : 1;
                int name = a.name.compareToIgnoreCase(b.name);
                if (name != 0) return name;
                name = a.name.compareTo(b.name);
                return name != 0 ? name : a.id.compareTo(b.id);
            }
        });
    }

    private static void add(List<FilmStock> films, String file, InputStream in, boolean builtIn) {
        try {
            FilmStock stock = FilmStock.read(file, in, builtIn);
            for (int i = 0; i < films.size(); i++) if (films.get(i).id.equals(stock.id)) films.remove(i--);
            films.add(stock);
        } catch (IOException e) {
            Log.w("Darkroom", "Could not read film profile: " + file, e);
        } catch (IllegalArgumentException e) {
            Log.w("Darkroom", "Invalid film profile: " + file, e);
        }
    }
}
