package org.darkroom;

/** Final developed-image formats supported by Darkroom Phone. */
public final class OutputFormat {
    public static final String JPEG = "jpeg";
    public static final String HEIF_10 = "heif10";
    public static final String LINEAR_DNG = "linear_dng";

    private OutputFormat() { }

    public static boolean isValid(String value) {
        return JPEG.equals(value) || HEIF_10.equals(value) || LINEAR_DNG.equals(value);
    }

    public static String title(String value) {
        if (HEIF_10.equals(value)) return "HEIF 10-bit";
        if (LINEAR_DNG.equals(value)) return "Linear DNG";
        return "JPEG";
    }

    public static String extension(String value) {
        if (HEIF_10.equals(value)) return "heic";
        if (LINEAR_DNG.equals(value)) return "dng";
        return "jpg";
    }

    public static String mimeType(String value) {
        if (HEIF_10.equals(value)) return "image/heic";
        if (LINEAR_DNG.equals(value)) return "image/x-adobe-dng";
        return "image/jpeg";
    }
}
