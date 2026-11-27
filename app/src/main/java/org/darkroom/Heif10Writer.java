package org.darkroom;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.Image;
import android.graphics.ImageFormat;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.Image;
import android.graphics.ImageFormat;
import android.os.Build;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Single-image HEIF writer using an explicitly selected HEVC Main 10 encoder and P010 input.
 * The encoder is not allowed to silently fall back to an 8-bit profile or pixel format.
 */
public final class Heif10Writer {
    private static final String MIME_HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC;
    private static final int P010 = 0x36; // COLOR_FormatYUVP010 (API 33).
    private static final int MAIN10 = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10;
    private static final int[] SRGB_TO_BT709_10 = makeSrgbToBt709();

    private final File output;
    private final int width;
    private final int height;
    private final int frameBytes;
    private final MediaCodecInfo encoderInfo;
    private final MediaFormat encoderFormat;
    private final ByteBuffer p010;
    private final int[] previousU;
    private final int[] previousV;
    private final int[] currentU;
    private final int[] currentV;
    private int nextRow;

    /** Exact preflight for the requested image dimensions, not merely a codec-profile check. */
    public static boolean isEncoderAvailable(int width, int height) {
        return findEncoder(width, height) != null;
    }

    public static boolean isEncoderAvailable() {
        if (Build.VERSION.SDK_INT < 33) return false;
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos()) {
                if (!info.isEncoder()) continue;
                for (String type : info.getSupportedTypes()) {
                    if (!MIME_HEVC.equalsIgnoreCase(type)) continue;
                    if (supportsMain10P010(info.getCapabilitiesForType(type))) return true;
                }
            }
        } catch (RuntimeException ignored) { }
        return false;
    }

    private static MediaCodecInfo findEncoder(int width, int height) {
        if (Build.VERSION.SDK_INT < 33 || width <= 0 || height <= 0
                || (width & 1) != 0 || (height & 1) != 0) return null;
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos()) {
                if (!info.isEncoder()) continue;
                for (String type : info.getSupportedTypes()) {
                    if (!MIME_HEVC.equalsIgnoreCase(type)) continue;
                    MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
                    if (!supportsMain10P010(caps)) continue;
                    MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
                    if (video == null || width % video.getWidthAlignment() != 0
                            || height % video.getHeightAlignment() != 0
                            || !video.areSizeAndRateSupported(width, height, 1.0)) continue;
                    if (caps.isFormatSupported(buildFormat(width, height, video))) return info;
                }
            }
        } catch (RuntimeException ignored) { }
        return null;
    }

    public Heif10Writer(File output, int width, int height) throws IOException {
        if (output == null || width <= 0 || height <= 0 || (width & 1) != 0 || (height & 1) != 0) {
            throw new IOException("HEIF 10-bit requires an even, non-empty image size");
        }
        if (Build.VERSION.SDK_INT < 33 || Build.VERSION.SDK_INT < 28) {
            throw new IOException("This Android version does not expose P010 input and HEIF muxing");
        }
        long bytes = (long) width * height * 3L;
        if (bytes <= 0 || bytes > Integer.MAX_VALUE) throw new IOException("HEIF image is too large");
        MediaCodecInfo selected = findEncoder(width, height);
        if (selected == null) {
            throw new IOException("No HEVC Main 10 encoder accepts P010 at " + width + "x" + height
                    + "; choose JPEG or Linear DNG");
        }
        MediaFormat selectedFormat = buildFormatFor(selected, width, height);
        this.output = output;
        this.width = width;
        this.height = height;
        this.frameBytes = (int) bytes;
        this.encoderInfo = selected;
        this.encoderFormat = selectedFormat;
        try {
            p010 = ByteBuffer.allocateDirect(frameBytes).order(ByteOrder.LITTLE_ENDIAN);
            previousU = new int[width];
            previousV = new int[width];
            currentU = new int[width];
            currentV = new int[width];
        } catch (OutOfMemoryError e) {
            throw new IOException("Not enough memory to prepare 10-bit HEIF input", e);
        }
    }

    private static boolean supportsMain10P010(MediaCodecInfo.CodecCapabilities caps) {
        boolean main10 = false, p010 = false;
        for (MediaCodecInfo.CodecProfileLevel level : caps.profileLevels) {
            if (level.profile == MAIN10) main10 = true;
        }
        for (int color : caps.colorFormats) if (color == P010) p010 = true;
        return main10 && p010;
    }

    private static MediaFormat buildFormatFor(MediaCodecInfo info, int width, int height) {
        MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(MIME_HEVC);
        MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
        return buildFormat(width, height, video);
    }

    private static MediaFormat buildFormat(int width, int height,
            MediaCodecInfo.VideoCapabilities video) {
        MediaFormat format = MediaFormat.createVideoFormat(MIME_HEVC, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, P010);
        format.setInteger(MediaFormat.KEY_PROFILE, MAIN10);
        format.setInteger(MediaFormat.KEY_BIT_RATE,
                Math.max(video.getBitrateRange().getLower(),
                        Math.min(video.getBitrateRange().getUpper(),
                                (int) Math.min(Integer.MAX_VALUE, Math.max(8_000_000L,
                                        (long) width * height * 2L)))));
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 1);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0);
        format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
        format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL);
        return format;
    }

    /** Feed consecutive rows of interleaved unsigned RGB16 sRGB samples. */
    public void writeRows(short[] rgb, int offset, int rows, int y0) throws IOException {
        if (rgb == null || rows < 0 || y0 != nextRow || y0 + rows > height
                || offset < 0 || (long) offset + (long) rows * width * 3L > rgb.length) {
            throw new IOException("Invalid or out-of-order HEIF RGB16 rows");
        }
        int uvBase = width * height * 2;
        for (int localY = 0; localY < rows; localY++) {
            int y = y0 + localY;
            int yBase = y * width * 2;
            int rowSamples = offset + localY * width * 3;
            for (int x = 0; x < width; x++) {
                int p = rowSamples + x * 3;
                int r = SRGB_TO_BT709_10[rgb[p] & 0xffff];
                int g = SRGB_TO_BT709_10[rgb[p + 1] & 0xffff];
                int b = SRGB_TO_BT709_10[rgb[p + 2] & 0xffff];
                double yy = 0.2126 * r + 0.7152 * g + 0.0722 * b;
                int y10 = clamp10((int) Math.round(yy));
                int u10 = clamp10((int) Math.round(512.0 + (b - yy) / 1.8556));
                int v10 = clamp10((int) Math.round(512.0 + (r - yy) / 1.5748));
                p010.putShort(yBase + x * 2, (short) (y10 << 6));
                currentU[x] = u10;
                currentV[x] = v10;
            }
            if ((y & 1) == 0) {
                System.arraycopy(currentU, 0, previousU, 0, width);
                System.arraycopy(currentV, 0, previousV, 0, width);
            } else {
                int chromaRow = uvBase + (y >> 1) * width * 2;
                for (int x = 0; x < width; x += 2) {
                    int u = (previousU[x] + previousU[x + 1]
                            + currentU[x] + currentU[x + 1] + 2) >> 2;
                    int v = (previousV[x] + previousV[x + 1]
                            + currentV[x] + currentV[x + 1] + 2) >> 2;
                    int pos = chromaRow + x * 2;
                    p010.putShort(pos, (short) (u << 6));
                    p010.putShort(pos + 2, (short) (v << 6));
                }
            }
        }
        nextRow += rows;
    }

    public void finish() throws IOException {
        if (nextRow != height) throw new IOException("HEIF input is incomplete");
        p010.position(0);
        p010.limit(frameBytes);
        encodeSingleFrame();
    }

    private void encodeSingleFrame() throws IOException {
        MediaCodec codec = null;
        MediaMuxer muxer = null;
        boolean codecStarted = false, muxerStarted = false;
        boolean success = false;
        try {
            codec = MediaCodec.createByCodecName(encoderInfo.getName());
            muxer = new MediaMuxer(output.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_HEIF);
            codec.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            codecStarted = true;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int track = -1;
            boolean inputQueued = false, outputDone = false;
            long deadline = SystemClock.elapsedRealtime() + 180_000L;
            while (!outputDone) {
                if (SystemClock.elapsedRealtime() > deadline) {
                    throw new IOException("HEIF encoder timed out");
                }
                if (!inputQueued) {
                    int inputIndex = codec.dequeueInputBuffer(10_000);
                    if (inputIndex >= 0) {
                        ByteBuffer inputBuffer = codec.getInputBuffer(inputIndex);
                        if (inputBuffer == null) {
                            throw new IOException("HEIF encoder did not expose its input buffer");
                        }
                        int inputSize = inputBuffer.capacity();
                        Image inputImage = codec.getInputImage(inputIndex);
                        if (inputImage == null) {
                            throw new IOException("HEIF encoder did not expose a P010 input Image");
                        }
                        try {
                            copyP010ToImage(inputImage);
                        } finally {
                            inputImage.close();
                        }
                        codec.queueInputBuffer(inputIndex, 0, inputSize, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputQueued = true;
                    }
                }
                int outputIndex = codec.dequeueOutputBuffer(info, 10_000);
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat actual = codec.getOutputFormat();
                    if (!actual.containsKey(MediaFormat.KEY_PROFILE)
                            || actual.getInteger(MediaFormat.KEY_PROFILE) != MAIN10) {
                        throw new IOException("Encoder did not confirm an HEVC Main 10 output profile");
                    }
                    track = muxer.addTrack(actual);
                    muxer.start();
                    muxerStarted = true;
                } else if (outputIndex >= 0) {
                    ByteBuffer encoded = codec.getOutputBuffer(outputIndex);
                    if (info.size > 0) {
                        if (!muxerStarted || encoded == null) {
                            codec.releaseOutputBuffer(outputIndex, false);
                            throw new IOException("HEIF encoder produced data before its output format");
                        }
                        encoded.position(info.offset);
                        encoded.limit(info.offset + info.size);
                        muxer.writeSampleData(track, encoded, info);
                    }
                    outputDone = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    codec.releaseOutputBuffer(outputIndex, false);
                }
            }
            if (!muxerStarted) throw new IOException("HEIF encoder returned no output format");
            muxer.stop();
            muxerStarted = false;
            success = output.isFile() && output.length() > 0;
            if (!success) throw new IOException("HEIF muxer produced an empty file");
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("10-bit HEIF encoding failed: " + e.getMessage(), e);
        } finally {
            if (codec != null) {
                if (codecStarted) {
                    try { codec.stop(); } catch (RuntimeException ignored) { }
                }
                codec.release();
            }
            if (muxer != null) {
                if (muxerStarted) {
                    try { muxer.stop(); } catch (RuntimeException ignored) { }
                }
                muxer.release();
            }
            if (!success && output.exists()) output.delete();
        }
    }

    /** P010 is semiplanar: one 16-bit Y plane and one interleaved 16-bit CbCr plane. */
    private void copyP010ToImage(Image image) throws IOException {
        if (image.getFormat() != ImageFormat.YCBCR_P010
                || image.getWidth() != width || image.getHeight() != height) {
            throw new IOException("HEIF encoder input Image is not the expected P010 size and format");
        }
        Image.Plane[] planes = image.getPlanes();
        if (planes == null || planes.length != 3) {
            throw new IOException("P010 input Image must expose three plane views");
        }
        ByteBuffer source = p010.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        copyLumaPlane(source, planes[0]);
        // P010 exposes separate Cb and Cr plane views over interleaved storage.
        // Each view starts at its component offset and uses a 4-byte chroma pixel stride.
        copyChromaComponent(source, planes[1], 0);
        copyChromaComponent(source, planes[2], 2);
    }

    private void copyLumaPlane(ByteBuffer source, Image.Plane plane) throws IOException {
        ByteBuffer destination = plane.getBuffer().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int base = destination.position(), rowStride = plane.getRowStride(), pixelStride = plane.getPixelStride();
        if (rowStride < width * 2 || pixelStride < 2
                || (long) base + (long) (height - 1) * rowStride + (long) (width - 1) * pixelStride + 2
                        > destination.limit()) {
            throw new IOException("HEIF encoder returned an invalid P010 luma plane");
        }
        for (int y = 0; y < height; y++) {
            int srcRow = y * width * 2, dstRow = base + y * rowStride;
            for (int x = 0; x < width; x++) {
                destination.putShort(dstRow + x * pixelStride, source.getShort(srcRow + x * 2));
            }
        }
    }

    private void copyChromaComponent(ByteBuffer source, Image.Plane plane,
            int sourceComponentOffset) throws IOException {
        ByteBuffer destination = plane.getBuffer().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int chromaWidth = width / 2, chromaHeight = height / 2;
        int base = destination.position(), rowStride = plane.getRowStride(), pixelStride = plane.getPixelStride();
        if (rowStride < width * 2 || pixelStride < 4
                || (long) base + (long) (chromaHeight - 1) * rowStride
                        + (long) (chromaWidth - 1) * pixelStride + 2 > destination.limit()) {
            throw new IOException("HEIF encoder returned an invalid P010 chroma plane");
        }
        int sourceBase = width * height * 2;
        for (int y = 0; y < chromaHeight; y++) {
            int srcRow = sourceBase + y * width * 2, dstRow = base + y * rowStride;
            for (int x = 0; x < chromaWidth; x++) {
                int src = srcRow + x * 4 + sourceComponentOffset;
                destination.putShort(dstRow + x * pixelStride, source.getShort(src));
            }
        }
    }

    private static int[] makeSrgbToBt709() {
        int[] values = new int[65536];
        for (int i = 0; i < values.length; i++) {
            double s = i / 65535.0;
            double linear = s <= 0.04045 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
            double video = linear < 0.018 ? 4.5 * linear
                    : 1.099 * Math.pow(linear, 0.45) - 0.099;
            values[i] = clamp10((int) Math.round(video * 1023.0));
        }
        return values;
    }

    private static int clamp10(int value) {
        return value < 0 ? 0 : Math.min(1023, value);
    }
}
