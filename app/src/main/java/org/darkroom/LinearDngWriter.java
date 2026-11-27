package org.darkroom;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Minimal TIFF/DNG writer for a developed three-channel LinearRaw image.
 * Samples are linear-light sRGB (16 bits per channel), not a Bayer sensor mosaic.
 */
public final class LinearDngWriter {
    private static final int TIFF_SHORT = 3, TIFF_LONG = 4, TIFF_RATIONAL = 5;
    private static final int TIFF_ASCII = 2, TIFF_BYTE = 1, TIFF_SRATIONAL = 10;
    private static final int[] SRGB_TO_LINEAR = makeSrgbToLinear();

    private static final class Entry {
        final int type;
        final long count;
        byte[] data;
        int offset;
        Entry(int type, long count, byte[] data) {
            this.type = type; this.count = count; this.data = data;
        }
    }

    private final OutputStream output;
    private final int width;
    private final int height;
    private final byte[] rowBytes;
    private int nextRow;

    public LinearDngWriter(OutputStream output, int width, int height, String description)
            throws IOException {
        if (output == null || width <= 0 || height <= 0) throw new IOException("Invalid Linear DNG output");
        long pixelBytes = (long) width * height * 6L;
        if (pixelBytes <= 0 || pixelBytes > 0xffffffffL) throw new IOException("Linear DNG is too large");
        this.output = output;
        this.width = width;
        this.height = height;
        try {
            rowBytes = new byte[Math.multiplyExact(width, 6)];
        } catch (ArithmeticException | OutOfMemoryError e) {
            throw new IOException("Not enough memory to write Linear DNG rows", e);
        }
        writeHeader(description == null ? "Darkroom Phone linear sRGB" : description,
                (int) pixelBytes);
    }

    /** Feed consecutive rows of interleaved unsigned RGB16 sRGB film-processed pixels. */
    public void writeRows(short[] rgb, int offset, int rows, int y0) throws IOException {
        if (rgb == null || rows < 0 || y0 != nextRow || y0 + rows > height || offset < 0
                || (long) offset + (long) rows * width * 3L > rgb.length) {
            throw new IOException("Invalid or out-of-order Linear DNG RGB16 rows");
        }
        for (int y = 0; y < rows; y++) {
            int p = offset + y * width * 3;
            int q = 0;
            for (int x = 0; x < width; x++) {
                rowBytes[q++] = (byte) SRGB_TO_LINEAR[rgb[p] & 0xffff];
                rowBytes[q++] = (byte) (SRGB_TO_LINEAR[rgb[p] & 0xffff] >>> 8);
                rowBytes[q++] = (byte) SRGB_TO_LINEAR[rgb[p + 1] & 0xffff];
                rowBytes[q++] = (byte) (SRGB_TO_LINEAR[rgb[p + 1] & 0xffff] >>> 8);
                rowBytes[q++] = (byte) SRGB_TO_LINEAR[rgb[p + 2] & 0xffff];
                rowBytes[q++] = (byte) (SRGB_TO_LINEAR[rgb[p + 2] & 0xffff] >>> 8);
                p += 3;
            }
            output.write(rowBytes, 0, q);
        }
        nextRow += rows;
    }

    public void finish() throws IOException {
        if (nextRow != height) throw new IOException("Linear DNG pixel data is incomplete");
        output.flush();
    }

    private void writeHeader(String description, int pixelBytes) throws IOException {
        TreeMap<Integer, Entry> tags = new TreeMap<Integer, Entry>();
        addLong(tags, 254, 0);
        addLong(tags, 256, width);
        addLong(tags, 257, height);
        addShorts(tags, 258, new int[] {16, 16, 16});
        addShort(tags, 259, 1);
        addShort(tags, 262, 34892); // DNG PhotometricInterpretation: LinearRaw.
        addLong(tags, 273, 0); // StripOffsets is filled after external tag data is laid out.
        addShort(tags, 274, 1);
        addShort(tags, 277, 3);
        addLong(tags, 278, height);
        addLong(tags, 279, pixelBytes);
        addShort(tags, 284, 1);
        addShort(tags, 296, 2);
        addRational(tags, 282, 72, 1);
        addRational(tags, 283, 72, 1);
        addAscii(tags, 270, description);
        addAscii(tags, 271, "Darkroom Phone");
        addAscii(tags, 272, "Linear sRGB");
        addAscii(tags, 305, "Darkroom Phone");
        addAscii(tags, 306, new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(new Date()));
        addBytes(tags, 50706, new byte[] {1, 4, 0, 0});
        addBytes(tags, 50707, new byte[] {1, 1, 0, 0});
        addAscii(tags, 50708, "Darkroom Phone - Linear sRGB");
        addRationals(tags, 50714, new int[][] {{0,1}, {0,1}, {0,1}});
        addLongs(tags, 50717, new int[] {65535, 65535, 65535});
        addSRationals(tags, 50721, new int[][] {
                {32406,10000}, {-15372,10000}, {-4986,10000},
                {-9689,10000}, {18758,10000}, {415,10000},
                {557,10000}, {-2040,10000}, {10570,10000}
        });
        addRationals(tags, 50728, new int[][] {{1,1}, {1,1}, {1,1}});
        addShort(tags, 50778, 21); // D65.

        int ifdSize = 2 + tags.size() * 12 + 4;
        long cursor = 8L + ifdSize;
        for (Entry entry : tags.values()) {
            if (entry.data.length > 4) {
                if (cursor > 0xffffffffL) throw new IOException("Linear DNG metadata is too large");
                entry.offset = (int) cursor;
                cursor += (entry.data.length + 1L) & ~1L;
            }
        }
        if (cursor > 0xffffffffL) throw new IOException("Linear DNG strip offset is too large");
        tags.get(273).data = longBytes((int) cursor);

        writeByte('I'); writeByte('I'); writeShort(42); writeLong(8);
        writeShort(tags.size());
        for (Map.Entry<Integer, Entry> item : tags.entrySet()) {
            Entry entry = item.getValue();
            writeShort(item.getKey());
            writeShort(entry.type);
            writeLong((int) entry.count);
            if (entry.data.length <= 4) {
                output.write(entry.data);
                for (int i = entry.data.length; i < 4; i++) writeByte(0);
            } else {
                writeLong(entry.offset);
            }
        }
        writeLong(0); // No next IFD.
        for (Entry entry : tags.values()) {
            if (entry.data.length > 4) {
                output.write(entry.data);
                if ((entry.data.length & 1) != 0) writeByte(0);
            }
        }
        if (cursor != 8L + ifdSize + externalDataSize(tags)) {
            throw new IOException("Linear DNG metadata offset calculation failed");
        }
    }

    private static long externalDataSize(TreeMap<Integer, Entry> tags) {
        long size = 0;
        for (Entry entry : tags.values()) if (entry.data.length > 4) size += (entry.data.length + 1L) & ~1L;
        return size;
    }

    private static void addAscii(TreeMap<Integer, Entry> t, int tag, String value) {
        byte[] raw = (value == null ? "" : value).replaceAll("[\\p{Cntrl}]", " ")
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] data = new byte[raw.length + 1];
        System.arraycopy(raw, 0, data, 0, raw.length);
        t.put(tag, new Entry(TIFF_ASCII, data.length, data));
    }
    private static void addBytes(TreeMap<Integer, Entry> t, int tag, byte[] values) {
        t.put(tag, new Entry(TIFF_BYTE, values.length, values));
    }
    private static void addShort(TreeMap<Integer, Entry> t, int tag, int value) {
        addShorts(t, tag, new int[] {value});
    }
    private static void addShorts(TreeMap<Integer, Entry> t, int tag, int[] values) {
        ByteBuffer b = ByteBuffer.allocate(values.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int value : values) b.putShort((short) value);
        t.put(tag, new Entry(TIFF_SHORT, values.length, b.array()));
    }
    private static void addLong(TreeMap<Integer, Entry> t, int tag, int value) {
        addLongs(t, tag, new int[] {value});
    }
    private static void addLongs(TreeMap<Integer, Entry> t, int tag, int[] values) {
        ByteBuffer b = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int value : values) b.putInt(value);
        t.put(tag, new Entry(TIFF_LONG, values.length, b.array()));
    }
    private static void addRational(TreeMap<Integer, Entry> t, int tag, int n, int d) {
        addRationals(t, tag, new int[][] {{n,d}});
    }
    private static void addRationals(TreeMap<Integer, Entry> t, int tag, int[][] values) {
        ByteBuffer b = ByteBuffer.allocate(values.length * 8).order(ByteOrder.LITTLE_ENDIAN);
        for (int[] value : values) { b.putInt(value[0]); b.putInt(value[1]); }
        t.put(tag, new Entry(TIFF_RATIONAL, values.length, b.array()));
    }
    private static void addSRationals(TreeMap<Integer, Entry> t, int tag, int[][] values) {
        ByteBuffer b = ByteBuffer.allocate(values.length * 8).order(ByteOrder.LITTLE_ENDIAN);
        for (int[] value : values) { b.putInt(value[0]); b.putInt(value[1]); }
        t.put(tag, new Entry(TIFF_SRATIONAL, values.length, b.array()));
    }
    private void writeByte(int value) throws IOException { output.write(value & 255); }
    private void writeShort(int value) throws IOException {
        output.write(value & 255); output.write((value >>> 8) & 255);
    }
    private void writeLong(int value) throws IOException {
        output.write(value & 255); output.write((value >>> 8) & 255);
        output.write((value >>> 16) & 255); output.write((value >>> 24) & 255);
    }
    private static byte[] longBytes(int value) {
        return new byte[] {(byte)value, (byte)(value >>> 8), (byte)(value >>> 16), (byte)(value >>> 24)};
    }
    private static int[] makeSrgbToLinear() {
        int[] table = new int[65536];
        for (int i = 0; i < table.length; i++) {
            double s = i / 65535.0;
            double linear = s <= 0.04045 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
            table[i] = (int) Math.round(linear * 65535.0);
        }
        return table;
    }
}
