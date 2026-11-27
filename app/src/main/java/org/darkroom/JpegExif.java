/* Darkroom - on-camera film "develop" app for old Sony Android cameras.
 * Copyright (C) 2026 Darkroom contributors
 * Licensed under the GNU General Public License version 2 or later. See LICENSE. */
package org.darkroom;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.TreeMap;

/** Rebuilds a small EXIF block without copying camera-specific offsets or thumbnails. */
final class JpegExif {
    private static final int EXIF_POINTER = 0x8769;
    private static final int GPS_POINTER = 0x8825;
    private static final int TIFF_HEADER_SIZE = 8;
    private static final int JPEG_SEGMENT_MAX = 65533;
    private static final byte[] EXIF_SIGNATURE = { 'E', 'x', 'i', 'f', 0, 0 };
    private static final byte[] ASCII_COMMENT_PREFIX = { 'A', 'S', 'C', 'I', 'I', 0, 0, 0 };
    private static final int[] SIZES = { 0, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8 };
    private static final int[] IMAGE_TAGS = {
        0x010f, 0x0110, 0x0112, 0x011a, 0x011b, 0x0128, 0x0132, 0x013b, 0x8298
    };
    private static final int[] PHOTO_TAGS = {
        0x829a, 0x829d, 0x8822, 0x8824, 0x8827, 0x8830, 0x8831, 0x8832, 0x8833,
        0x9000, 0x9003, 0x9004, 0x9010, 0x9011, 0x9012, 0x9101, 0x9102, 0x9201,
        0x9202, 0x9203, 0x9204, 0x9205, 0x9206, 0x9207, 0x9208, 0x9209, 0x920a,
        0x9290, 0x9291, 0x9292, 0xa000, 0xa001, 0xa20b, 0xa20c, 0xa20e, 0xa20f,
        0xa210, 0xa214, 0xa215, 0xa217, 0xa300, 0xa301, 0xa401, 0xa402, 0xa403,
        0xa404, 0xa405, 0xa406, 0xa407, 0xa408, 0xa409, 0xa40a, 0xa40c, 0xa420,
        0xa430, 0xa431, 0xa432, 0xa433, 0xa434, 0xa435
    };

    private static final class Entry {
        final int type;
        final long count;
        final byte[] value;
        Entry(int type, long count, byte[] value) {
            this.type = type;
            this.count = count;
            this.value = value;
        }
    }

    static byte[] create(File source, String comment, int width, int height) throws IOException {
        TreeMap<Integer, Entry> image = new TreeMap<Integer, Entry>();
        TreeMap<Integer, Entry> photo = new TreeMap<Integer, Entry>();
        TreeMap<Integer, Entry> gps = new TreeMap<Integer, Entry>();
        ByteOrder order = copySourceMetadata(readExif(source), image, photo, gps);
        addDevelopedMetadata(image, photo, comment, width, height, order);
        return encodeExif(image, photo, gps, order);
    }

    /** Create EXIF metadata for an already-orientated LibRaw RGB16 development. */
    static byte[] createEmpty(String comment, int width, int height) throws IOException {
        TreeMap<Integer, Entry> image = new TreeMap<Integer, Entry>();
        TreeMap<Integer, Entry> photo = new TreeMap<Integer, Entry>();
        TreeMap<Integer, Entry> gps = new TreeMap<Integer, Entry>();
        ByteOrder order = ByteOrder.LITTLE_ENDIAN;
        addDevelopedMetadata(image, photo, comment, width, height, order);
        return encodeExif(image, photo, gps, order);
    }

    private static ByteOrder copySourceMetadata(byte[] sourceExif,
            TreeMap<Integer, Entry> image, TreeMap<Integer, Entry> photo,
            TreeMap<Integer, Entry> gps) throws IOException {
        if (sourceExif == null) return ByteOrder.LITTLE_ENDIAN;
        if (sourceExif.length < TIFF_HEADER_SIZE) throw new IOException("Invalid source EXIF header");
        ByteOrder order;
        if (sourceExif[0] == 'I' && sourceExif[1] == 'I') order = ByteOrder.LITTLE_ENDIAN;
        else if (sourceExif[0] == 'M' && sourceExif[1] == 'M') order = ByteOrder.BIG_ENDIAN;
        else throw new IOException("Invalid source EXIF byte order");

        ByteBuffer input = ByteBuffer.wrap(sourceExif).order(order);
        if (u16(input, 2) != 42) throw new IOException("Invalid source EXIF format");
        int imageIfd = offset(input, u32(input, 4), 2);
        long photoOffset = pointer(input, imageIfd, EXIF_POINTER);
        long gpsOffset = pointer(input, imageIfd, GPS_POINTER);
        copyIfd(input, imageIfd, image, IMAGE_TAGS, false);
        if (photoOffset != 0) copyIfd(input, offset(input, photoOffset, 2), photo, PHOTO_TAGS, false);
        if (gpsOffset != 0) copyIfd(input, offset(input, gpsOffset, 2), gps, null, true);
        return order;
    }

    private static void addDevelopedMetadata(TreeMap<Integer, Entry> image,
            TreeMap<Integer, Entry> photo, String comment, int width, int height,
            ByteOrder order) throws IOException {
        String asciiComment = comment.replaceAll("[^\\x20-\\x7e]", "?");
        image.put(0x010e, ascii(asciiComment));
        image.put(0x0131, ascii("Darkroom"));
        byte[] windowsComment = (comment + "\0").getBytes("UTF-16LE");
        image.put(0x9c9c, new Entry(1, windowsComment.length, windowsComment));
        byte[] text = asciiComment.getBytes("US-ASCII");
        byte[] userComment = new byte[ASCII_COMMENT_PREFIX.length + text.length];
        System.arraycopy(ASCII_COMMENT_PREFIX, 0, userComment, 0, ASCII_COMMENT_PREFIX.length);
        System.arraycopy(text, 0, userComment, ASCII_COMMENT_PREFIX.length, text.length);
        photo.put(0x9286, new Entry(7, userComment.length, userComment));
        photo.put(0xa002, number(width, order));
        photo.put(0xa003, number(height, order));
        image.put(0x0100, number(width, order));
        image.put(0x0101, number(height, order));
    }

    private static byte[] encodeExif(TreeMap<Integer, Entry> image, TreeMap<Integer, Entry> photo,
            TreeMap<Integer, Entry> gps, ByteOrder order) throws IOException {
        image.put(EXIF_POINTER, number(0, order));
        if (!gps.isEmpty()) image.put(GPS_POINTER, number(0, order));
        int imageOffset = TIFF_HEADER_SIZE;
        int photoIfdOffset = imageOffset + ifdSize(image);
        int gpsIfdOffset = photoIfdOffset + ifdSize(photo);
        int dataOffset = gpsIfdOffset + (gps.isEmpty() ? 0 : ifdSize(gps));
        image.put(EXIF_POINTER, number(photoIfdOffset, order));
        if (!gps.isEmpty()) image.put(GPS_POINTER, number(gpsIfdOffset, order));
        long length = dataOffset + dataSize(image) + dataSize(photo) + dataSize(gps);
        if (length + EXIF_SIGNATURE.length > JPEG_SEGMENT_MAX)
            throw new IOException("Source EXIF is too large to preserve");
        ByteBuffer out = ByteBuffer.allocate((int) length).order(order);
        out.put((byte) (order == ByteOrder.LITTLE_ENDIAN ? 'I' : 'M'));
        out.put((byte) (order == ByteOrder.LITTLE_ENDIAN ? 'I' : 'M'));
        out.putShort((short) 42);
        out.putInt(imageOffset);
        dataOffset = writeIfd(out, imageOffset, dataOffset, image);
        dataOffset = writeIfd(out, photoIfdOffset, dataOffset, photo);
        if (!gps.isEmpty()) writeIfd(out, gpsIfdOffset, dataOffset, gps);
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        result.write(EXIF_SIGNATURE);
        result.write(out.array());
        return result.toByteArray();
    }

    private static byte[] readExif(File source) throws IOException {
        DataInputStream in = new DataInputStream(new FileInputStream(source));
        try {
            if (in.readUnsignedShort() != 0xffd8) throw new IOException("Source is not a JPEG");
            while (true) {
                if (in.readUnsignedByte() != 0xff) throw new IOException("Invalid JPEG marker");
                int marker;
                do { marker = in.readUnsignedByte(); } while (marker == 0xff);
                if (marker == 0xda || marker == 0xd9) return null;
                if (marker == 0x01 || (marker >= 0xd0 && marker <= 0xd7)) continue;
                int length = in.readUnsignedShort() - 2;
                if (length < 0) throw new IOException("Invalid JPEG segment length");
                byte[] segment = new byte[length];
                in.readFully(segment);
                if (marker == 0xe1 && length >= 6 && segment[0] == 'E' && segment[1] == 'x'
                        && segment[2] == 'i' && segment[3] == 'f' && segment[4] == 0 && segment[5] == 0) {
                    byte[] tiff = new byte[length - 6];
                    System.arraycopy(segment, 6, tiff, 0, tiff.length);
                    return tiff;
                }
            }
        } finally { in.close(); }
    }

    private static long pointer(ByteBuffer input, int directoryOffset, int tag) throws IOException {
        int count = u16(input, directoryOffset);
        offset(input, directoryOffset + 2L, count * 12L + 4);
        for (int i = 0; i < count; i++) {
            int entryOffset = directoryOffset + 2 + i * 12;
            if (u16(input, entryOffset) == tag) {
                if (u16(input, entryOffset + 2) != 4 || u32(input, entryOffset + 4) != 1)
                    throw new IOException("Invalid source EXIF directory pointer");
                return u32(input, entryOffset + 8);
            }
        }
        return 0;
    }

    private static void copyIfd(ByteBuffer input, int directoryOffset, TreeMap<Integer, Entry> destination,
            int[] allowedTags, boolean gps) throws IOException {
        int count = u16(input, directoryOffset);
        offset(input, directoryOffset + 2L, count * 12L + 4);
        for (int i = 0; i < count; i++) {
            int entryOffset = directoryOffset + 2 + i * 12;
            int tag = u16(input, entryOffset);
            int type = u16(input, entryOffset + 2);
            if (!shouldCopyTag(tag, allowedTags, gps)) continue;
            if (type <= 0 || type >= SIZES.length) throw new IOException("Unsupported source EXIF field type");
            long elements = u32(input, entryOffset + 4);
            long size = elements * SIZES[type];
            int start = size <= 4 ? entryOffset + 8 : offset(input, u32(input, entryOffset + 8), size);
            offset(input, start, size);
            byte[] value = new byte[(int) size];
            for (int j = 0; j < value.length; j++) value[j] = input.get(start + j);
            destination.put(tag, new Entry(type, elements, value));
        }
    }

    private static boolean shouldCopyTag(int tag, int[] allowedTags, boolean gps) {
        if (gps && tag <= 0x001f) return true;
        if (allowedTags != null) {
            for (int candidate : allowedTags) if (tag == candidate) return true;
        }
        return false;
    }

    private static int offset(ByteBuffer in, long start, long size) throws IOException {
        if (start < 0 || size < 0 || start > in.limit() || size > in.limit() - start)
            throw new IOException("Invalid source EXIF offset");
        return (int) start;
    }
    private static int u16(ByteBuffer buffer, int position) throws IOException {
        offset(buffer, position, 2);
        return buffer.getShort(position) & 0xffff;
    }
    private static long u32(ByteBuffer buffer, int position) throws IOException {
        offset(buffer, position, 4);
        return buffer.getInt(position) & 0xffffffffL;
    }
    private static Entry ascii(String value) throws IOException {
        byte[] data = (value + "\0").getBytes("US-ASCII");
        return new Entry(2, data.length, data);
    }
    private static Entry number(int value, ByteOrder order) {
        byte[] data = ByteBuffer.allocate(4).order(order).putInt(value).array();
        return new Entry(4, 1, data);
    }
    private static int ifdSize(TreeMap<Integer, Entry> directory) {
        return 2 + directory.size() * 12 + 4;
    }
    private static long dataSize(TreeMap<Integer, Entry> directory) {
        long length = 0;
        for (Entry entry : directory.values()) {
            if (entry.value.length > 4) length += (entry.value.length + 1L) & ~1L;
        }
        return length;
    }
    private static int writeIfd(ByteBuffer output, int directoryOffset, int dataOffset,
            TreeMap<Integer, Entry> directory) {
        output.position(directoryOffset);
        output.putShort((short) directory.size());
        for (Map.Entry<Integer, Entry> item : directory.entrySet()) {
            Entry entry = item.getValue();
            output.putShort((short) (int) item.getKey());
            output.putShort((short) entry.type);
            output.putInt((int) entry.count);
            if (entry.value.length <= 4) {
                output.put(entry.value);
                for (int i = entry.value.length; i < 4; i++) output.put((byte) 0);
            } else {
                output.putInt(dataOffset);
                int nextEntry = output.position();
                output.position(dataOffset);
                output.put(entry.value);
                dataOffset += (entry.value.length + 1) & ~1;
                output.position(nextEntry);
            }
        }
        output.putInt(0);
        return dataOffset;
    }
}
