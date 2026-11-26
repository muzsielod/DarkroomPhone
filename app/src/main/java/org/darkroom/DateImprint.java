/* Darkroom - GPL-2.0-or-later. */
package org.darkroom;

import java.io.IOException;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.TimeZone;

/** Small seven-segment imprint drawn directly into output strips. */
final class DateImprint {
    private static final int[] SEGMENTS = {
        0x3f, 0x06, 0x5b, 0x4f, 0x66, 0x6d, 0x7d, 0x07, 0x7f, 0x6f
    };
    private final String text;
    private final int scale, left, top;

    static String format(String original, String dateTime) throws IOException {
        String value = valid(original) ? original : valid(dateTime) ? dateTime : null;
        if (value == null) throw new IOException("Cannot imprint date: original JPEG has no valid EXIF capture date");
        return value.substring(2, 4) + "-" + value.substring(5, 7) + "-" + value.substring(8, 10)
            + " " + value.substring(11, 16);
    }

    private static boolean valid(String value) {
        if (value == null || value.length() != 19) return false;
        for (int i = 0; i < value.length(); i++) {
            char expected = i == 4 || i == 7 || i == 13 || i == 16 ? ':' : i == 10 ? ' ' : 0;
            char actual = value.charAt(i);
            if (expected != 0 ? actual != expected : actual < '0' || actual > '9') return false;
        }
        SimpleDateFormat format = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US);
        format.setLenient(false);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        ParsePosition position = new ParsePosition(0);
        return format.parse(value, position) != null && position.getIndex() == value.length();
    }

    DateImprint(String text, int width, int height) throws IOException {
        this.text = text;
        int margin = Math.max(2, Math.min(width, height) / 40);
        int unitWidth = text.length() * 6 - 1;
        int maxScale = Math.min((width - 2 * margin) / unitWidth, (height - 2 * margin) / 9);
        if (maxScale < 1) throw new IOException("Image is too small for the date imprint");
        scale = Math.min(maxScale, Math.max(1, width / 500));
        left = width - margin - unitWidth * scale;
        top = height - margin - 9 * scale;
    }

    void draw(int[] pixels, int width, int y, int rows) {
        int end = Math.min(y + rows, top + 9 * scale);
        for (int py = Math.max(y, top); py < end; py++) {
            int gy = (py - top) / scale;
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                for (int gx = 0; gx < 5; gx++) {
                    if (!lit(ch, gx, gy)) continue;
                    int x = left + (i * 6 + gx) * scale;
                    for (int dx = 0; dx < scale; dx++) pixels[(py - y) * width + x + dx] = 0xffffa032;
                }
            }
        }
    }

    private static boolean lit(char c, int x, int y) {
        if (c == '-') return y == 4 && x > 0 && x < 4;
        if (c == ':') return x == 2 && (y == 2 || y == 6);
        if (c < '0' || c > '9') return false;
        int bits = SEGMENTS[c - '0'];
        return (y == 0 && x > 0 && x < 4 && (bits & 1) != 0)
            || (x == 4 && y > 0 && y < 4 && (bits & 2) != 0)
            || (x == 4 && y > 4 && y < 8 && (bits & 4) != 0)
            || (y == 8 && x > 0 && x < 4 && (bits & 8) != 0)
            || (x == 0 && y > 4 && y < 8 && (bits & 16) != 0)
            || (x == 0 && y > 0 && y < 4 && (bits & 32) != 0)
            || (y == 4 && x > 0 && x < 4 && (bits & 64) != 0);
    }
}
