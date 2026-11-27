/* Darkroom - on-camera film "develop" app for old Sony Android cameras.
 * Copyright (C) 2026 Darkroom contributors
 * Licensed under the GNU General Public License version 3 or later. See LICENSE. */
package org.darkroom;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.net.Uri;
import android.media.ExifInterface;
import android.graphics.Rect;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public class Pipeline {
    public static final class MemoryException extends IOException {
        MemoryException(OutOfMemoryError cause) {
            super("Not enough memory to develop this photo", cause);
        }
    }

    public interface Progress {
        void onStage(String stage, int percent);
        boolean isCancelled();
    }
    public static final String PREFIX = "DRK";
    private static final long PROCESSING_PAUSE_MS = 0; // No artificial pauses on modern phones; runs on a dedicated worker thread.
    private static final int FULL_RES_PAUSES = 3;
    private static final int HALF_RES_PAUSES = 2;

    // The camera card rejects long filenames, so outputs use 8.3 names such as DRK00123.JPG.
    public static File outputFor(File in) {
        String n = in.getName();
        int d = n.lastIndexOf('.');
        String stem = (d > 0 ? n.substring(0, d) : n).replaceAll("[^A-Za-z0-9_]", "");
        if (stem.length() > 5) stem = stem.substring(stem.length() - 5);
        while (stem.length() < 5) stem = "0" + stem;
        return new File(in.getParentFile(), PREFIX + stem.toUpperCase() + ".JPG");
    }

    public static boolean isOutputName(String name) {
        String n = name.toLowerCase();
        return n.startsWith("dark_") || n.startsWith(PREFIX.toLowerCase());
    }

    static boolean hasJpegExtension(String lowercaseName) {
        return lowercaseName.endsWith(".jpg") || lowercaseName.endsWith(".jpeg");
    }

    /** Pick a fresh 8.3 name, preserving any earlier complete or interrupted output. */
    public static File unusedOutputFor(File in) throws IOException {
        File parent = in.getParentFile();
        String[] files = parent == null ? null : parent.list();
        if (files == null) {
            throw new IOException("Cannot read photo folder: " + parent);
        }
        Set<String> names = new HashSet<String>();
        for (String file : files) names.add(file.toUpperCase(Locale.US));
        File preferred = outputFor(in);
        if (!names.contains(preferred.getName().toUpperCase(Locale.US))) return preferred;
        for (int i = 1; i <= 99999; i++) {
            String n = Integer.toString(i);
            while (n.length() < 5) n = "0" + n;
            File candidate = new File(parent, PREFIX + n + ".JPG");
            if (!names.contains(candidate.getName())) return candidate;
        }
        throw new IOException("No free DRK output name in " + parent);
    }

    /** Develops a JPEG into the film look. Half mode outputs 50% of source pixels, not 50% per side. */
    public static synchronized void process(Context context, File in, File out, File scratchDir, FilmStock stock,
            DevelopSettings s, Progress p)
            throws InterruptedException, IOException {
        process(context, in, out, scratchDir, stock, s, p,
            context == null || Prefs.fullRes(context), context != null && Prefs.dateImprint(context));
    }

    public static synchronized void process(Context context, File in, File out, File scratchDir, FilmStock stock,
            DevelopSettings s, Progress p, boolean fullRes, boolean dateImprint)
            throws InterruptedException, IOException {
        if (scratchDir != null) ensureScratchDirectory(scratchDir);
        checkCancelled(p);
        p.onStage("Reading JPEG", 2);
        try {
            develop(context, in, out, scratchDir, stock, s, p, out.getName().hashCode(), fullRes, dateImprint);
        } catch (OutOfMemoryError e) {
            throw new MemoryException(e);
        }
    }

    private static void develop(Context context, final File src, File out, File scratchDir, FilmStock st,
            DevelopSettings s, Progress p, int seed, final boolean fullRes, boolean dateImprint)
            throws IOException, InterruptedException {
        final BitmapRegionDecoder dec = BitmapRegionDecoder.newInstance(src.getAbsolutePath(), false);
        final int sourceWidth = dec.getWidth(), sourceHeight = dec.getHeight();
        final BitmapFactory.Options opts = new BitmapFactory.Options();
        // Decode source rows at native resolution. The half-resolution output is exactly
        // half the source pixel count, not half of each dimension (which would be 25%).
        opts.inSampleSize = 1;
        try {
            PixelSource decoded = new PixelSource() {
                public int width() { return sourceWidth; }
                public int height() { return sourceHeight; }
                public void readRows(int top, int rows, int[] pixels) throws IOException {
                    Rect rect = new Rect(0, top, sourceWidth, top + rows);
                    Bitmap strip = dec.decodeRegion(rect, opts);
                    if (strip == null || strip.getWidth() != sourceWidth || strip.getHeight() != rows) {
                        if (strip != null) strip.recycle();
                        throw new IOException("Decode failed");
                    }
                    try {
                        strip.getPixels(pixels, 0, sourceWidth, 0, 0, sourceWidth, rows);
                    } finally {
                        strip.recycle();
                    }
                }
            };
            // The Redmi's 200 MP JPEG mode produces 16,320 x 12,240 pixels. Develop
            // those files at half width and half height (about 50 MP) to keep memory and
            // processing time bounded. This is a true 2x2 area reduction, averaged in linear
            // light; it is distinct from the ordinary half-total-pixel export mode.
            boolean highResolutionSource = (long) sourceWidth * sourceHeight >= 150_000_000L;
            PixelSource output;
            if (highResolutionSource) {
                output = new ResampledPixelSource(decoded,
                        Math.max(1, (sourceWidth + 1) / 2),
                        Math.max(1, (sourceHeight + 1) / 2), true);
            } else if (fullRes) {
                output = decoded;
            } else {
                output = new ResampledPixelSource(decoded,
                        PixelResampler.halfDimension(sourceWidth),
                        PixelResampler.halfDimension(sourceHeight));
            }
            developRows(context, src, out, scratchDir, st, s, p, seed, dateImprint,
                processingPauses(fullRes && !highResolutionSource), output);
        } finally {
            dec.recycle();
        }
    }

    private interface PixelSource {
        int width();
        int height();
        void readRows(int top, int rows, int[] pixels) throws IOException;
    }

    static int processingPauses(boolean fullRes) {
        return fullRes ? FULL_RES_PAUSES : HALF_RES_PAUSES;
    }

    /** Converts native decoded rows into a lower pixel-count output without throwing away
     * half of each dimension. It holds only the source rows needed by the current strip. */
    private static final class ResampledPixelSource implements PixelSource {
        private final PixelSource source;
        private final int width, height;
        private final boolean linearLight;
        private int[] sourceRows = new int[0];

        ResampledPixelSource(PixelSource source, int width, int height) {
            this(source, width, height, false);
        }

        ResampledPixelSource(PixelSource source, int width, int height, boolean linearLight) {
            if (source == null || width <= 0 || height <= 0
                    || width > source.width() || height > source.height()) {
                throw new IllegalArgumentException("Invalid resampled image dimensions");
            }
            this.source = source;
            this.width = width;
            this.height = height;
            this.linearLight = linearLight;
        }
        public int width() { return width; }
        public int height() { return height; }
        public void readRows(int top, int rows, int[] pixels) throws IOException {
            if (top < 0 || rows < 0 || top + rows > height || pixels == null
                    || pixels.length < width * rows) {
                throw new IllegalArgumentException("Invalid output row range");
            }
            if (rows == 0) return;
            double yScale = source.height() / (double) height;
            int sourceTop = (int) Math.floor(top * yScale);
            int sourceBottom = (int) Math.ceil((top + rows) * yScale);
            sourceBottom = Math.min(source.height(), sourceBottom);
            int neededRows = sourceBottom - sourceTop;
            int neededPixels = source.width() * neededRows;
            if (sourceRows.length < neededPixels) sourceRows = new int[neededPixels];
            source.readRows(sourceTop, neededRows, sourceRows);
            if (linearLight) {
                PixelResampler.resampleRowsLinear(sourceRows, source.width(), source.height(), sourceTop,
                        neededRows, pixels, width, top, rows, height);
            } else {
                PixelResampler.resampleRows(sourceRows, source.width(), source.height(), sourceTop,
                        neededRows, pixels, width, top, rows, height);
            }
        }
    }

    private static void developRows(Context context, File glowFile, File out,
            File scratchDir, FilmStock st, DevelopSettings s, Progress p, int seed, boolean dateImprint,
            int pauseCount, PixelSource source)
            throws IOException, InterruptedException {
        boolean directOutput = scratchDir == null;
        File tmp = out;
        if (!directOutput) {
            try {
                tmp = File.createTempFile("darkroom-output-", ".jpg", scratchDir);
            } catch (IOException e) {
                throw scratchSpaceError(scratchDir, e);
            }
        }
        OutputStream fo = null;
        OutputTarget target = null;
        try {
            int W = source.width(), H = source.height();
            if (W <= 0 || H <= 0) throw new IOException("Invalid image dimensions");
            DateImprint imprint = prepareDateImprint(context, glowFile, dateImprint, W, H);
            FilmLook look = new FilmLook(st, s, seed, W, H);
            if (look.wantsGlow()) prepareHalation(glowFile, look, p);
            checkCancelled(p);
            String comment = filmComment(st, s, W, H);
            byte[] exif = JpegExif.create(glowFile, comment, W, H);
            target = openOutput(context, tmp);
            fo = new BufferedOutputStream(target.stream, 1 << 16);
            JpegWriter jw = new JpegWriter(fo, W, H, 92, comment, exif);
            writeDevelopedRows(source, look, imprint, jw, p, pauseCount);

            p.onStage("Saving", 97);
            checkCancelled(p);
            jw.finish();
            fo.close();
            fo = null;
            if (!directOutput) copyOutput(context, tmp, out, p);
            target.complete = true;
            p.onStage("Saving", 100);
        } finally {
            if (fo != null) { try { fo.close(); } catch (IOException e) { /* ignore */ } }
            if (!directOutput) tmp.delete();
            if (target != null) target.cleanup();
        }
    }

    /**
     * Develop LibRaw's RGB16 sRGB output directly. No Bitmap or JPEG intermediate is made;
     * FilmLook16 retains 16-bit channel values until completed rows enter the JPEG encoder.
     */
    public static synchronized void processRawRgb16(Context context, short[] rgb16,
            int width, int height, File out, File scratchDir, FilmStock stock,
            DevelopSettings settings, Progress progress) throws IOException, InterruptedException {
        processRawRgb16(context, rgb16, width, height, out, scratchDir, stock,
                settings, progress, OutputFormat.JPEG);
    }

    /** Develop a LibRaw RGB16 frame directly to the selected high-bit-depth output format. */
    public static synchronized void processRawRgb16(Context context, short[] rgb16,
            int width, int height, File out, File scratchDir, FilmStock stock,
            DevelopSettings settings, Progress progress, String outputFormat)
            throws IOException, InterruptedException {
        if (rgb16 == null || width <= 0 || height <= 0 || out == null || stock == null
                || settings == null || progress == null
                || (long) width * height * 3L != rgb16.length) {
            throw new IOException("Invalid decoded RGB16 RAW buffer");
        }
        if (!OutputFormat.isValid(outputFormat)) throw new IOException("Unknown output format");
        if (scratchDir != null) ensureScratchDirectory(scratchDir);
        checkCancelled(progress);
        progress.onStage("16-bit RAW film processing", 4);
        try {
            developRawRgb16(context, rgb16, width, height, out, scratchDir, stock,
                    settings, progress, out.getName().hashCode(), outputFormat);
        } catch (OutOfMemoryError e) {
            throw new MemoryException(e);
        }
    }

    private static void developRawRgb16(Context context, short[] rgb16, int width, int height,
            File out, File scratchDir, FilmStock stock, DevelopSettings settings,
            Progress progress, int seed, String outputFormat) throws IOException, InterruptedException {
        if (width <= 0 || height <= 0 || width > 65535 || height > 65535) {
            throw new IOException("Unsupported RGB16 image dimensions");
        }
        boolean directOutput = scratchDir == null;
        File tmp = out;
        if (!directOutput) {
            try {
                tmp = File.createTempFile("darkroom-raw16-", "." + OutputFormat.extension(outputFormat), scratchDir);
            } catch (IOException e) {
                throw scratchSpaceError(scratchDir, e);
            }
        }

        OutputStream stream = null;
        JpegWriter jpegWriter = null;
        LinearDngWriter dngWriter = null;
        Heif10Writer heifWriter = null;
        try {
            FilmLook16 look = new FilmLook16(stock, settings, seed, width, height);
            if (look.wantsGlow()) {
                checkCancelled(progress);
                progress.onStage("16-bit halation", 6);
                look.setGlowFromSource(rgb16, width, height);
            }
            String filmComment = filmComment(stock, settings, width, height);
            String sourceComment = filmComment + "; source=LibRaw RGB16 sRGB";

            if (OutputFormat.JPEG.equals(outputFormat)) {
                byte[] exif = JpegExif.createEmpty(sourceComment, width, height);
                stream = new BufferedOutputStream(new FileOutputStream(tmp), 1 << 16);
                jpegWriter = new JpegWriter(stream, width, height, 92, sourceComment, exif);
            } else if (OutputFormat.HEIF_10.equals(outputFormat)) {
                progress.onStage("Preparing HEVC Main 10 encoder", 7);
                heifWriter = new Heif10Writer(tmp, width, height);
            } else if (OutputFormat.LINEAR_DNG.equals(outputFormat)) {
                stream = new BufferedOutputStream(new FileOutputStream(tmp), 1 << 16);
                dngWriter = new LinearDngWriter(stream, width, height,
                        filmComment + "; developed linear-light sRGB; source=LibRaw RGB16 sRGB");
            } else {
                throw new IOException("Unsupported output format: " + outputFormat);
            }

            int stripRows = Math.max(8, Math.min(32, 100000 / width)) & ~1;
            short[] input = null;
            int[] outputArgb = null;
            short[] outputRgb16 = null;
            int row = 0;
            while (row < height) {
                checkCancelled(progress);
                int rows = Math.min(stripRows, height - row);
                int margin = look.margin();
                int top = Math.max(0, row - margin);
                int bottom = Math.min(height, row + rows + margin);
                int inputRows = bottom - top;
                try {
                    int sampleCount = Math.multiplyExact(Math.multiplyExact(width, inputRows), 3);
                    int outputCount = Math.multiplyExact(width, rows);
                    if (input == null || input.length < sampleCount) input = new short[sampleCount];
                    if (jpegWriter != null) {
                        if (outputArgb == null || outputArgb.length < outputCount) outputArgb = new int[outputCount];
                    } else {
                        int rgbOutputCount = Math.multiplyExact(outputCount, 3);
                        if (outputRgb16 == null || outputRgb16.length < rgbOutputCount) {
                            outputRgb16 = new short[rgbOutputCount];
                        }
                    }
                    int sourceOffset = Math.multiplyExact(Math.multiplyExact(top, width), 3);
                    System.arraycopy(rgb16, sourceOffset, input, 0, sampleCount);
                } catch (OutOfMemoryError e) {
                    if (stripRows <= 8) throw new MemoryException(e);
                    stripRows = Math.max(8, stripRows / 2) & ~1;
                    input = null;
                    outputArgb = null;
                    outputRgb16 = null;
                    continue;
                } catch (ArithmeticException e) {
                    throw new IOException("RGB16 strip dimensions overflow", e);
                }

                if (jpegWriter != null) {
                    look.process(input, width, inputRows, row - top, rows, outputArgb, row);
                    jpegWriter.writeRows(outputArgb, 0, width, rows);
                } else {
                    look.processToRgb16(input, width, inputRows, row - top, rows, outputRgb16, row);
                    if (heifWriter != null) heifWriter.writeRows(outputRgb16, 0, rows, row);
                    else dngWriter.writeRows(outputRgb16, 0, rows, row);
                }

                checkCancelled(progress);
                row += rows;
                progress.onStage(OutputFormat.title(outputFormat) + " film look " + width + "x" + height,
                        10 + (int) ((long) row * 84 / height));
            }

            progress.onStage("Writing " + OutputFormat.title(outputFormat), 97);
            checkCancelled(progress);
            if (jpegWriter != null) {
                jpegWriter.finish();
            } else if (heifWriter != null) {
                heifWriter.finish();
                heifWriter.verifyOutput(tmp);
            } else {
                dngWriter.finish();
            }

            if (stream != null) {
                stream.flush();
                stream.close();
                stream = null;
            }
            if (!directOutput) copyOutput(context, tmp, out, progress);
            progress.onStage("Saving", 100);
        } catch (IOException | InterruptedException | RuntimeException | Error e) {
            if (heifWriter != null) Heif10Writer.recordPipelineFailure(e);
            throw e;
        } finally {
            if (stream != null) {
                try { stream.close(); } catch (IOException ignored) { }
            }
            if (heifWriter != null) heifWriter.close();
            if (!directOutput && tmp.exists()) tmp.delete();
        }
    }

    private static DateImprint prepareDateImprint(Context context, File source, boolean enabled,
            int width, int height) throws IOException {
        if (context == null || !enabled) return null;
        ExifInterface exif = new ExifInterface(source.getAbsolutePath());
        String date = DateImprint.format(exif.getAttribute("DateTimeOriginal"),
            exif.getAttribute(ExifInterface.TAG_DATETIME));
        return new DateImprint(date, width, height);
    }

    private static void prepareHalation(File source, FilmLook look, Progress progress)
            throws IOException, InterruptedException {
        checkCancelled(progress);
        progress.onStage("Halation", 6);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(source.getAbsolutePath(), bounds);
        BitmapFactory.Options options = new BitmapFactory.Options();
        // Bound the longest edge, not only the width: portrait photos can have a much
        // taller preview, and the halo radius is defined relative to the preview long edge.
        options.inSampleSize = FilmLook.halationPreviewSampleSize(bounds.outWidth, bounds.outHeight);
        Bitmap preview = BitmapFactory.decodeFile(source.getAbsolutePath(), options);
        if (preview == null) throw new IOException("Could not decode halation preview");
        int width = preview.getWidth(), height = preview.getHeight();
        int[] pixels;
        try {
            checkCancelled(progress);
            pixels = new int[width * height];
            preview.getPixels(pixels, 0, width, 0, 0, width, height);
        } finally {
            preview.recycle();
        }
        checkCancelled(progress);
        look.setGlow(pixels, width, height);
    }

    private static void writeDevelopedRows(PixelSource source, FilmLook look, DateImprint imprint,
            JpegWriter writer, Progress progress, int pauseCount) throws IOException, InterruptedException {
        int width = source.width(), height = source.height(), margin = look.margin();
        int stripRows = Math.max(8, Math.min(32, 100000 / width)) & ~1; // must stay even
        int[] input = null, output = null;
        int row = 0;
        int nextPause = 1;
        while (row < height) {
            checkCancelled(progress);
            int rows = Math.min(stripRows, height - row);
            int top = Math.max(0, row - margin), bottom = Math.min(height, row + rows + margin);
            int inputRows = bottom - top;
            try {
                if (input == null || input.length < width * inputRows) {
                    input = new int[width * inputRows];
                    output = new int[width * rows];
                }
                source.readRows(top, inputRows, input);
            } catch (OutOfMemoryError e) {
                if (stripRows <= 8) throw new MemoryException(e);
                stripRows = Math.max(8, stripRows / 2) & ~1;
                input = null;
                output = null;
                continue;
            }
            look.process(input, width, inputRows, row - top, rows, output, row);
            if (imprint != null) imprint.draw(output, width, row, rows);
            checkCancelled(progress);
            writer.writeRows(output, 0, width, rows);
            row += rows;
            progress.onStage("Film look " + width + "x" + height, 10 + (int) ((long) row * 85 / height));
            if (row < height && nextPause <= pauseCount
                    && (long) row * (pauseCount + 1) >= (long) height * nextPause) {
                nextPause++;
                progress.onStage("Processing pause", 10 + (int) ((long) row * 85 / height));
                pauseProcessing(progress);
            }
        }
    }

    private static void pauseProcessing(Progress progress) throws InterruptedException {
        for (int elapsed = 0; elapsed < PROCESSING_PAUSE_MS; elapsed += 100) {
            if (progress.isCancelled()) throw new InterruptedException("Development cancelled");
            Thread.sleep(100);
        }
    }

    private static void ensureScratchDirectory(File dir) throws IOException {
        if (!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) {
            throw new IOException("External storage is not mounted; insert or mount the SD card");
        }
        if (dir == null) throw new IOException("External-storage cache is unavailable");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Could not create external-storage cache: " + dir.getAbsolutePath());
        }
        if (!dir.canWrite()) {
            throw new IOException("External-storage cache is not writable: " + dir.getAbsolutePath());
        }
    }

    private static IOException scratchSpaceError(File dir, IOException cause) {
        long free = dir == null ? 0 : dir.getUsableSpace();
        return new IOException("Development scratch storage (" + (dir == null ? "unavailable" : dir.getAbsolutePath())
                + ", " + free / (1024 * 1024) + " MiB free): " + cause.getMessage(), cause);
    }

    private static void checkCancelled(Progress progress) throws InterruptedException {
        if (progress.isCancelled()) throw new InterruptedException("Development paused or cancelled");
    }

    static String filmComment(FilmStock stock, DevelopSettings s, int width, int height) {
        return "Darkroom film=" + stock.id.replaceAll("[^A-Za-z0-9_.-]", "_")
                + "; name=" + stock.name.replaceAll("[\\p{Cntrl};]", " ")
                + "; revision=" + stock.profileRevision
                + "; highlightTone=" + s.highlightTone + "; shadowTone=" + s.shadowTone
                + "; grain=" + s.grain + "; detail=" + s.detail + "; halation=" + s.halation
                + "; contrast=" + s.contrast + "; saturation=" + s.saturation
                + "; highlightRolloff=" + s.highlightRolloff + "; size=" + width + "x" + height;
    }

    private static void copyOutput(Context context, File staged, File out, Progress progress)
            throws IOException, InterruptedException {
        File parent = out.getParentFile();
        if (parent == null || !parent.isDirectory()) {
            throw new IOException("Output folder is unavailable: " + parent);
        }
        InputStream in = new BufferedInputStream(new FileInputStream(staged), 1 << 16);
        OutputTarget target = null;
        OutputStream output = null;
        try {
            target = openOutput(context, out);
            output = new BufferedOutputStream(target.stream, 1 << 16);
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) != -1) {
                checkCancelled(progress);
                output.write(buf, 0, n);
            }
            checkCancelled(progress);
            output.flush();
            output.close();
            output = null;
            target.complete = true;
        } catch (IOException e) {
            throw new IOException("Could not write output " + out.getAbsolutePath()
                    + ": " + e.getMessage(), e);
        } finally {
            try {
                in.close();
            } finally {
                try {
                    if (output != null) output.close();
                } finally {
                    if (target != null) target.cleanup();
                }
            }
        }
    }

    private static final class OutputTarget {
        final OutputStream stream;
        final ContentResolver resolver;
        final Uri uri;
        final File file;
        boolean complete;

        OutputTarget(OutputStream stream, ContentResolver resolver, Uri uri, File file) {
            this.stream = stream;
            this.resolver = resolver;
            this.uri = uri;
            this.file = file;
        }

        void cleanup() {
            if (!complete) {
                if (uri != null) resolver.delete(uri, null, null);
                if (file.exists()) file.delete();
            }
        }
    }

    private static OutputTarget openOutput(Context context, File file) throws IOException {
        try {
            return new OutputTarget(new FileOutputStream(file), null, null, file);
        } catch (IOException fileError) {
            if (context == null) throw fileError;
            ContentResolver resolver = context.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DATA, file.getAbsolutePath());
            values.put(MediaStore.Images.Media.TITLE, file.getName());
            values.put(MediaStore.Images.Media.DISPLAY_NAME, file.getName());
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new IOException("File output failed (" + fileError.getMessage()
                        + ") and MediaStore could not create " + file.getAbsolutePath(), fileError);
            }
            try {
                OutputStream stream = resolver.openOutputStream(uri);
                if (stream == null) throw new IOException("MediaStore returned no output stream");
                return new OutputTarget(stream, resolver, uri, file);
            } catch (IOException e) {
                resolver.delete(uri, null, null);
                throw new IOException("File output failed (" + fileError.getMessage()
                        + ") and MediaStore could not write " + file.getAbsolutePath()
                        + ": " + e.getMessage(), e);
            } catch (RuntimeException e) {
                resolver.delete(uri, null, null);
                throw new IOException("File output failed (" + fileError.getMessage()
                        + ") and MediaStore could not write " + file.getAbsolutePath()
                        + ": " + e.getMessage(), e);
            }
        } catch (RuntimeException e) {
            throw new IOException("Could not open output " + file.getAbsolutePath()
                    + " through File or MediaStore: " + e.getMessage(), e);
        }
    }
}
