package com.example.redmirawinspector;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.RectF;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.DngCreator;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.graphics.SurfaceTexture;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.util.Range;
import android.util.Size;
import android.view.Gravity;
import android.view.OrientationEventListener;
import android.view.Surface;
import android.view.TextureView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import org.darkroom.DevelopSettings;
import org.darkroom.Heif10Writer;
import org.darkroom.FilmCatalog;
import org.darkroom.FilmStock;
import org.darkroom.Pipeline;
import org.darkroom.Prefs;
import org.darkroom.OutputFormat;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class CameraActivity extends Activity {
    private static final int CAMERA_PERMISSION = 70;
    private static final int HIGH_RES_CAPTURE_REQUEST = 72;
    private static final int DIAGNOSTICS_EXPORT_REQUEST = 73;
    private static final int CAPTURE_MODE_NORMAL = 0;
    private static final int CAPTURE_MODE_HIGH_RES = 1;
    private static final int[] SLIDER_FIELDS = {0, 1, 2, 3, 4, 5, 6, 7};
    private static final String[] SLIDER_NAMES = {
            "Highlight tone", "Shadow tone", "Grain", "Detail",
            "Halation", "Contrast", "Saturation", "Highlight roll-off"
    };
    private static final int[] SHUTTER_OPTIONS = {0, 30, 60, 125, 250, 500};
    private static final String[] SHUTTER_LABELS = {
            "Auto", "1/30 s", "1/60 s", "1/125 s", "1/250 s", "1/500 s"
    };

    private TextView status;
    private Button shutterButton;
    private Button filmButton;
    private Button adjustButton;
    private Button shutterSpeedButton;
    private ImageView galleryButton;
    private TextureView previewView;
    private AspectRatioFrameLayout pictureArea;
    private Surface previewSurface;
    private Size previewSize;
    private int captureMode = CAPTURE_MODE_NORMAL;
    private Uri pendingHighResUri;
    private String pendingDiagnosticsExport;

    private CameraManager cameraManager;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader jpegReader;
    private ImageReader rawReader;
    private ImageReader retainedRawReader;
    private final Object rawCaptureLock = new Object();
    private Image pendingRawImage;
    private TotalCaptureResult pendingRawResult;
    private boolean rawDevelopmentStarted = false;
    private int rawCaptureOrientation = 0;
    private volatile boolean rawEnabled = false;
    private final AtomicBoolean rawFallbackStarted = new AtomicBoolean(false);
    private volatile String captureFallbackNote = "";
    private volatile boolean cameraCapturePending = false;
    private String cameraId;
    private CameraCharacteristics characteristics;
    private boolean frontCamera = false;
    private boolean flashEnabled = false;
    private boolean opening = false;
    private boolean cameraActive = false;
    private boolean manualSensorSupported = false;
    private int sensorOrientation = 0;
    private volatile int deviceOrientation = 0;
    private OrientationEventListener orientationListener;

    private volatile long lastAutoExposureNs = 0;
    private volatile int lastAutoSensitivity = 0;
    private long minExposureTimeNs = 0;
    private long maxExposureTimeNs = 0;
    private int minSensitivity = 100;
    private int maxSensitivity = 800;
    private long maxFrameDurationNs = 0;
    private volatile int minShutterDenominator = 0;
    private volatile boolean manualShutterIsoCapped = false;
    private volatile boolean flashOverrodeMinShutter = false;

    private final AtomicBoolean captureBusy = new AtomicBoolean(false);
    private final ExecutorService processingExecutor = Executors.newSingleThreadExecutor();

    private List<FilmStock> filmStocks = new ArrayList<>();
    private volatile FilmStock selectedFilm;
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        cameraManager = (CameraManager) getSystemService(CAMERA_SERVICE);
        try {
            filmStocks = FilmCatalog.all(getApplicationContext());
            selectedFilm = Prefs.stock(getApplicationContext());
        } catch (RuntimeException e) {
            selectedFilm = new FilmStock("neutral", "Neutral", "No film look");
            filmStocks.clear();
            filmStocks.add(selectedFilm);
        }
        minShutterDenominator = getSharedPreferences("camera_controls", MODE_PRIVATE)
                .getInt("min_shutter_denominator", 0);
        captureMode = getSharedPreferences("camera_controls", MODE_PRIVATE)
                .getInt("capture_mode", CAPTURE_MODE_NORMAL);
        if (captureMode != CAPTURE_MODE_HIGH_RES) captureMode = CAPTURE_MODE_NORMAL;
        orientationListener = new OrientationEventListener(this) {
            @Override public void onOrientationChanged(int orientation) {
                if (orientation == ORIENTATION_UNKNOWN) return;
                int rounded;
                if (orientation >= 315 || orientation < 45) rounded = 0;
                else if (orientation < 135) rounded = 90;
                else if (orientation < 225) rounded = 180;
                else rounded = 270;
                // Physical rotation is used only for saved-photo orientation.
                // Do not rotate the TextureView: doing so rotates an already
                // oriented camera stream a second time.
                deviceOrientation = rounded;
            }
        };
        buildInterface();

        List<String> permissions = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.CAMERA);
        }
        if (Build.VERSION.SDK_INT <= 28
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        if (!permissions.isEmpty()) {
            requestPermissions(permissions.toArray(new String[0]), CAMERA_PERMISSION);
        }
    }

    private void buildInterface() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff080808);
        pictureArea = new AspectRatioFrameLayout(this);
        pictureArea.setBackgroundColor(0xff101010);
        previewView = new TextureView(this);
        previewView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                if (camera != null && session == null) createCaptureSession();
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) { }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                if (previewSurface != null) {
                    previewSurface.release();
                    previewSurface = null;
                }
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture surface) { }
        });
        pictureArea.addView(previewView, new FrameLayout.LayoutParams(-1, -1));
        root.addView(pictureArea, new LinearLayout.LayoutParams(-1, 0, 1f));
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(10, 8, 10, 14);
        controls.setBackgroundColor(0xff080808);
        status = new TextView(this);
        status.setText("DARKROOM PHONE  •  NORMAL MODE");
        status.setTextColor(0xffeeeeee);
        status.setTextSize(11);
        status.setGravity(Gravity.CENTER);
        status.setPadding(4, 4, 4, 10);
        controls.addView(status, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER);
        LinearLayout leftControls = new LinearLayout(this);
        leftControls.setOrientation(LinearLayout.VERTICAL);
        leftControls.setGravity(Gravity.CENTER);
        filmButton = makeButton("Film: " + (selectedFilm == null ? "Neutral" : selectedFilm.name));
        filmButton.setOnClickListener(v -> chooseFilm());
        leftControls.addView(filmButton, new LinearLayout.LayoutParams(-1, -2));
        Button settingsButton = makeButton("Settings");
        settingsButton.setOnClickListener(v -> showSettingsMenu());
        leftControls.addView(settingsButton, new LinearLayout.LayoutParams(-1, -2));
        row.addView(leftControls, new LinearLayout.LayoutParams(0, -2, 1.15f));
        shutterButton = makeButton("●");
        shutterButton.setTextSize(30);
        shutterButton.setMinHeight((int) (68 * getResources().getDisplayMetrics().density));
        shutterButton.setOnClickListener(v -> capturePhoto());
        LinearLayout.LayoutParams shutterParams = new LinearLayout.LayoutParams(0, -2, 1f);
        shutterParams.setMargins(8, 0, 8, 0);
        row.addView(shutterButton, shutterParams);
        galleryButton = new ImageView(this);
        galleryButton.setBackgroundColor(0xff000000);
        galleryButton.setScaleType(ImageView.ScaleType.CENTER_CROP);
        galleryButton.setContentDescription("Open latest photo in gallery");
        galleryButton.setOnClickListener(v -> openGalleryChooser());
        int galleryHeight = (int) (68 * getResources().getDisplayMetrics().density);
        row.addView(galleryButton, new LinearLayout.LayoutParams(0, galleryHeight, 1.15f));
        controls.addView(row);
        root.addView(controls, new LinearLayout.LayoutParams(-1, -2));
        setContentView(root);
        refreshGalleryThumbnail();
        updateShutterSpeedButton();
        updateCaptureModeStatus();
    }

    private void showSettingsMenu() {
        if (captureBusy.get()) return;
        String[] options = {"Adjust", "Shutter", "Capture Mode", "Output Format", "Diagnostics"};
        new AlertDialog.Builder(this).setTitle("Settings")
                .setItems(options, (dialog, which) -> {
                    if (which == 0) showFilmSettings();
                    else if (which == 1) chooseMinimumShutter();
                    else if (which == 2) chooseCaptureMode();
                    else if (which == 3) chooseOutputFormat();
                    else if (which == 4) showDiagnostics();
                }).show();
    }

    private void showDiagnostics() {
        if (captureBusy.get()) return;
        String report = buildDiagnosticsReport();
        TextView content = new TextView(this);
        content.setText(report);
        content.setTextIsSelectable(true);
        content.setTextSize(12);
        content.setTextColor(0xffeeeeee);
        content.setPadding(20, 12, 20, 12);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xff151515);
        scroll.addView(content);
        new AlertDialog.Builder(this).setTitle("Device diagnostics")
                .setView(scroll)
                .setPositiveButton("Export .txt", (dialog, which) -> {
                    pendingDiagnosticsExport = report;
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("text/plain");
                    intent.putExtra(Intent.EXTRA_TITLE, "DarkroomPhone_Diagnostics.txt");
                    try {
                        startActivityForResult(intent, DIAGNOSTICS_EXPORT_REQUEST);
                    } catch (Exception e) {
                        showStatus("Could not open document picker: " + e.getMessage());
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private String buildDiagnosticsReport() {
        StringBuilder out = new StringBuilder(12000);
        out.append("DARKROOM PHONE DIAGNOSTICS\n");
        out.append("Generated: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US)
                .format(new Date())).append("\n\n");
        out.append("[DEVICE]\n");
        out.append("Manufacturer: ").append(Build.MANUFACTURER).append('\n');
        out.append("Brand: ").append(Build.BRAND).append('\n');
        out.append("Model: ").append(Build.MODEL).append('\n');
        out.append("Device: ").append(Build.DEVICE).append('\n');
        out.append("Product: ").append(Build.PRODUCT).append('\n');
        out.append("Android: ").append(Build.VERSION.RELEASE).append('\n');
        out.append("SDK: ").append(Build.VERSION.SDK_INT).append('\n');
        out.append("Build ID: ").append(Build.DISPLAY).append('\n');
        try {
            android.content.pm.PackageInfo packageInfo =
                    getPackageManager().getPackageInfo(getPackageName(), 0);
            out.append("App version: ").append(packageInfo.versionName)
                    .append(" (").append(packageInfo.versionCode).append(')').append('\n');
        } catch (PackageManager.NameNotFoundException e) {
            out.append("App version: unavailable (").append(e.getMessage()).append(')').append('\n');
        }
        out.append("Selected output: ").append(Prefs.outputFormat(getApplicationContext())).append("\n\n");

        out.append("[CAMERA / RAW STREAMS]\n");
        out.append("Active camera ID: ").append(cameraId == null ? "(not open)" : cameraId).append('\n');
        out.append("RAW reader active: ").append(rawReader != null).append('\n');
        if (characteristics != null) {
            try {
                android.util.Size pixelArray = characteristics.get(
                        CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
                out.append("Sensor pixel array: ").append(pixelArray).append('\n');
                StreamConfigurationMap map = characteristics.get(
                        CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                Size[] rawSizes = map == null ? null : map.getOutputSizes(ImageFormat.RAW_SENSOR);
                out.append("Advertised RAW_SENSOR sizes: ");
                appendDiagnosticSizes(out, rawSizes);
                out.append('\n');
                if (Build.VERSION.SDK_INT >= 29) {
                    out.append("HEIC format constant: ").append(ImageFormat.HEIC).append('\n');
                    Size[] heicSizes = map == null ? null : map.getOutputSizes(ImageFormat.HEIC);
                    out.append("Advertised HEIC output sizes: ");
                    appendDiagnosticSizes(out, heicSizes);
                    out.append('\n');
                    Size[] highResHeic = map == null ? null : map.getHighResolutionOutputSizes(ImageFormat.HEIC);
                    out.append("High-resolution HEIC output sizes: ");
                    appendDiagnosticSizes(out, highResHeic);
                    out.append('\n');
                    appendHeicStreamDurations(out, map, heicSizes, "HEIC");
                } else {
                    out.append("HEIC camera output query requires Android 10/API 29 or newer.\n");
                }
                int[] capabilities = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
                boolean rawCapability = false;
                if (capabilities != null) {
                    for (int capability : capabilities) {
                        if (capability == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) {
                            rawCapability = true;
                            break;
                        }
                    }
                }
                out.append("Camera advertises RAW capability: ").append(rawCapability).append('\n');
            } catch (Exception e) {
                out.append("Camera metadata error: ").append(e).append('\n');
            }
        } else {
            out.append("Camera characteristics: unavailable (camera not initialized)\n");
        }
        out.append("\n[HEVC ENCODERS]\n");
        out.append("Bundled software HEVC Main 10 encoder (x265): ")
                .append(Heif10Writer.isEncoderAvailable() ? "available" : "unavailable").append('\n');
        out.append("Last HEIF post-encode verification: ")
                .append(Heif10Writer.getLastVerification()).append('\n');
        out.append("Required HEVC Main 10 profile ID: ")
                .append(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10).append('\n');
        out.append("P010 color format ID: 54 (0x36)\n");
        if (Build.VERSION.SDK_INT < 21) {
            out.append("MediaCodec enumeration unavailable on this Android version.\n");
            return out.toString();
        }
        try {
            MediaCodecInfo[] codecs = new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos();
            int hevcEncoders = 0;
            for (MediaCodecInfo info : codecs) {
                if (!info.isEncoder()) continue;
                for (String type : info.getSupportedTypes()) {
                    if (!MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(type)) continue;
                    hevcEncoders++;
                    out.append("\nEncoder: ").append(info.getName()).append('\n');
                    out.append("  Hardware accelerated: ");
                    if (Build.VERSION.SDK_INT >= 29) out.append(info.isHardwareAccelerated());
                    else out.append("(API 29+ only)");
                    out.append('\n');
                    out.append("  Vendor codec: ");
                    if (Build.VERSION.SDK_INT >= 29) out.append(info.isVendor());
                    else out.append("(API 29+ only)");
                    out.append('\n');
                    try {
                        MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
                        boolean main10 = false, p010 = false;
                        out.append("  Profiles: ");
                        if (caps.profileLevels == null || caps.profileLevels.length == 0) out.append("(none listed)");
                        else for (int i = 0; i < caps.profileLevels.length; i++) {
                            MediaCodecInfo.CodecProfileLevel level = caps.profileLevels[i];
                            if (i > 0) out.append(", ");
                            out.append(level.profile).append("/level ").append(level.level);
                            if (level.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10) main10 = true;
                        }
                        out.append('\n');
                        out.append("  Color formats: ");
                        if (caps.colorFormats == null || caps.colorFormats.length == 0) out.append("(none listed)");
                        else for (int i = 0; i < caps.colorFormats.length; i++) {
                            int color = caps.colorFormats[i];
                            if (i > 0) out.append(", ");
                            out.append(color);
                            if (color == 0x36) { out.append(" (P010)"); p010 = true; }
                        }
                        out.append('\n');
                        out.append("  Advertises Main 10: ").append(main10).append('\n');
                        out.append("  Advertises P010: ").append(p010).append('\n');
                        MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
                        if (video != null) {
                            out.append("  Width range: ").append(video.getSupportedWidths()).append('\n');
                            out.append("  Height range: ").append(video.getSupportedHeights()).append('\n');
                            out.append("  Width alignment: ").append(video.getWidthAlignment()).append('\n');
                            out.append("  Height alignment: ").append(video.getHeightAlignment()).append('\n');
                            out.append("  Bitrate range: ").append(video.getBitrateRange()).append('\n');
                            out.append("  Supports 4080x3060 @ 1fps: ")
                                    .append(video.areSizeAndRateSupported(4080, 3060, 1.0)).append('\n');
                            out.append("  Supports 1920x1080 @ 1fps: ")
                                    .append(video.areSizeAndRateSupported(1920, 1080, 1.0)).append('\n');
                        } else out.append("  Video capabilities: unavailable\n");
                    } catch (Exception e) {
                        out.append("  Capability query failed: ").append(e).append('\n');
                    }
                }
            }
            out.append("\nHEVC encoder count: ").append(hevcEncoders).append('\n');
            if (hevcEncoders == 0) out.append("No HEVC encoder is exposed by MediaCodec.\n");
        } catch (Exception e) {
            out.append("Codec enumeration failed: ").append(e).append('\n');
        }
        out.append("\n[NOTES]\n");
        out.append("The capability listing is descriptive. Actual configure/input/muxer acceptance can still fail at capture time.\n");
        out.append("P010 is reported as color format integer 54 (0x36).\n");
        return out.toString();
    }

    private static void appendDiagnosticSizes(StringBuilder out, Size[] sizes) {
        if (sizes == null || sizes.length == 0) {
            out.append("(none)");
            return;
        }
        for (int i = 0; i < sizes.length; i++) {
            if (i > 0) out.append(", ");
            out.append(sizes[i].getWidth()).append('x').append(sizes[i].getHeight());
        }
    }

    private static void appendHeicStreamDurations(StringBuilder out,
            StreamConfigurationMap map, Size[] sizes, String label) {
        if (map == null || sizes == null || sizes.length == 0) return;
        out.append(label).append(" stream durations (ns):\n");
        for (Size size : sizes) {
            try {
                long min = map.getOutputMinFrameDuration(ImageFormat.HEIC, size);
                long stall = map.getOutputStallDuration(ImageFormat.HEIC, size);
                out.append("  ").append(size.getWidth()).append('x')
                        .append(size.getHeight()).append(": minFrame=")
                        .append(min).append(", stall=").append(stall).append('\n');
            } catch (IllegalArgumentException e) {
                out.append("  ").append(size).append(": duration unavailable (")
                        .append(e.getMessage()).append(")\n");
            }
        }
    }

    private void chooseOutputFormat() {
        if (captureBusy.get()) return;
        String[] labels = {"JPEG  •  8-bit", "HEIF  •  10-bit", "Linear DNG  •  16-bit"};
        String[] values = {OutputFormat.JPEG, OutputFormat.HEIF_10, OutputFormat.LINEAR_DNG};
        String selectedValue = Prefs.outputFormat(getApplicationContext());
        int selected = 0;
        for (int i = 0; i < values.length; i++) if (values[i].equals(selectedValue)) selected = i;
        new AlertDialog.Builder(this).setTitle("Developed output format")
                .setSingleChoiceItems(labels, selected, (dialog, which) -> {
                    String chosen = values[which];
                    if (!OutputFormat.JPEG.equals(chosen) && rawReader == null) {
                        showStatus("HEIF and Linear DNG require the rear camera's RAW stream");
                        dialog.dismiss();
                        return;
                    }
                    // Save the user's selection even if this device's HEVC Main 10 encoder
                    // has not yet been proven usable. The capture path performs the real
                    // encode attempt and reports a JPEG fallback reason if it fails.
                    try {
                        Prefs.setOutputFormat(getApplicationContext(), chosen);
                        showStatus("Output format: " + OutputFormat.title(chosen));
                    } catch (RuntimeException e) {
                        showStatus("Could not save output format: " + e.getMessage());
                    }
                    dialog.dismiss();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void openGalleryChooser() {
        Uri latestPhoto = findLatestDevelopedPhoto();
        if (latestPhoto == null) {
            showStatus("No developed photos yet. Capture a photo first.");
            return;
        }
        android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
        intent.setDataAndType(latestPhoto, "image/*");
        intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(android.content.Intent.createChooser(intent, "Open photo with"));
        } catch (Exception e) {
            showStatus("No gallery app is available: " + e.getMessage());
        }
    }

    private void refreshGalleryThumbnail() {
        refreshGalleryThumbnail(findLatestDevelopedPhoto());
    }

    private void refreshGalleryThumbnail(Uri photoUri) {
        if (galleryButton == null) return;
        galleryButton.setImageDrawable(null);
        galleryButton.setBackgroundColor(0xff000000);
        if (photoUri == null) {
            galleryButton.setContentDescription("No photos yet");
            return;
        }
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream boundsInput = getContentResolver().openInputStream(photoUri)) {
                if (boundsInput == null) throw new IOException("Photo cannot be opened");
                BitmapFactory.decodeStream(boundsInput, null, bounds);
            }
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= 240
                    || bounds.outHeight / (sample * 2) >= 180) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            Bitmap bitmap;
            try (InputStream input = getContentResolver().openInputStream(photoUri)) {
                if (input == null) throw new IOException("Photo cannot be opened");
                bitmap = BitmapFactory.decodeStream(input, null, options);
            }
            if (bitmap == null) throw new IOException("Photo thumbnail could not be decoded");
            galleryButton.setImageBitmap(bitmap);
            galleryButton.setContentDescription("Open latest developed photo");
        } catch (Exception e) {
            galleryButton.setImageDrawable(null);
            galleryButton.setContentDescription("Latest photo thumbnail unavailable");
        }
    }

    private Uri findLatestDevelopedPhoto() {
        String[] projection = {MediaStore.Images.Media._ID, MediaStore.Images.Media.MIME_TYPE};
        String selection = null;
        String[] selectionArgs = null;
        if (Build.VERSION.SDK_INT >= 29) {
            selection = MediaStore.Images.Media.RELATIVE_PATH + "=?";
            selectionArgs = new String[]{"DCIM/Darkroom Phone/"};
        }
        try (android.database.Cursor cursor = getContentResolver().query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, selection, selectionArgs,
                MediaStore.Images.Media.DATE_ADDED + " DESC")) {
            if (cursor != null) {
                int idColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID);
                int mimeColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE);
                while (cursor.moveToNext()) {
                    String mime = cursor.getString(mimeColumn);
                    if (OutputFormat.mimeType(OutputFormat.LINEAR_DNG).equalsIgnoreCase(mime)) continue;
                    long id = cursor.getLong(idColumn);
                    return Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, Long.toString(id));
                }
            }
        } catch (Exception e) {
            showStatus("Could not find saved photos: " + e.getMessage());
        }
        return null;
    }

    private void updateCaptureModeStatus() {
        if (status != null && !captureBusy.get()) {
            status.setText("DARKROOM PHONE  •  " + (captureMode == CAPTURE_MODE_HIGH_RES
                    ? "HIGH RES MODE" : "NORMAL MODE"));
        }
    }

    private Button makeButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setMinHeight((int) (44 * getResources().getDisplayMetrics().density));
        return b;
    }

    private LinearLayout.LayoutParams weightedButton() {
        return new LinearLayout.LayoutParams(0, -2, 1f);
    }

    private void chooseFilm() {
        if (captureBusy.get() || filmStocks.isEmpty()) return;
        String[] names = new String[filmStocks.size()];
        int selected = 0;
        for (int i = 0; i < filmStocks.size(); i++) {
            FilmStock film = filmStocks.get(i);
            names[i] = film.name;
            if (selectedFilm != null && selectedFilm.id.equals(film.id)) selected = i;
        }
        new AlertDialog.Builder(this)
                .setTitle("Choose film look")
                .setSingleChoiceItems(names, selected, (dialog, which) -> {
                    FilmStock film = filmStocks.get(which);
                    try {
                        Prefs.setStock(getApplicationContext(), film.id);
                        selectedFilm = film;
                        filmButton.setText("Film: " + film.name);
                                        showStatus("Film selected: " + film.name);
                    } catch (RuntimeException e) {
                        showStatus("Could not save film choice: " + e.getMessage());
                    }
                    dialog.dismiss();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showFilmSettings() {
        if (captureBusy.get() || selectedFilm == null) return;
        final FilmStock film = selectedFilm;
        final DevelopSettings[] working = {Prefs.settings(getApplicationContext(), film)};
        final LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(18, 8, 18, 8);
        final SeekBar[] bars = new SeekBar[SLIDER_FIELDS.length];
        final TextView[] labels = new TextView[SLIDER_FIELDS.length];

        for (int i = 0; i < SLIDER_FIELDS.length; i++) {
            final int field = SLIDER_FIELDS[i];
            TextView label = new TextView(this);
            label.setText(sliderLabel(field, getSettingValue(working[0], field)));
            label.setTextColor(0xff202020);
            labels[i] = label;
            content.addView(label, new LinearLayout.LayoutParams(-1, -2));

            SeekBar seek = new SeekBar(this);
            seek.setMax(100);
            seek.setProgress(getSettingValue(working[0], field));
            bars[i] = seek;
            seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                    setSettingValue(working[0], field, value);
                    int index = indexForField(field);
                    labels[index].setText(sliderLabel(field, value));

                }
                @Override public void onStartTrackingTouch(SeekBar bar) { }
                @Override public void onStopTrackingTouch(SeekBar bar) { }
            });
            content.addView(seek, new LinearLayout.LayoutParams(-1, -2));
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        TextView hint = new TextView(this);
        hint.setText("Changes apply to the next developed photo. Save to keep them for this film. Reset restores this film's profile defaults.");
        hint.setTextColor(0xff555555);
        hint.setPadding(18, 8, 18, 4);
        content.addView(hint, 0);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(film.name + " adjustments")
                .setView(scroll)
                .setPositiveButton("Save", null)
                .setNegativeButton("Cancel", null)
                .setNeutralButton("Reset defaults", null)
                .create();
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                try {
                    Prefs.saveForStock(getApplicationContext(), film, working[0]);
                                showStatus("Saved adjustments for " + film.name);
                    dialog.dismiss();
                } catch (RuntimeException e) {
                    showStatus("Could not save adjustments: " + e.getMessage());
                }
            });
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
                        dialog.dismiss();
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                working[0] = DevelopSettings.forStock(film);
                for (int i = 0; i < SLIDER_FIELDS.length; i++) {
                    int value = getSettingValue(working[0], SLIDER_FIELDS[i]);
                    labels[i].setText(sliderLabel(SLIDER_FIELDS[i], value));
                    bars[i].setProgress(value);
                }
                try {
                    Prefs.saveForStock(getApplicationContext(), film, working[0]);

                    showStatus("Reset " + film.name + " to its profile defaults");
                } catch (RuntimeException e) {
                    showStatus("Could not reset film settings: " + e.getMessage());
                }
            });
        });

        dialog.show();
    }

    private int indexForField(int field) {
        for (int i = 0; i < SLIDER_FIELDS.length; i++) if (SLIDER_FIELDS[i] == field) return i;
        return 0;
    }

    private String sliderLabel(int field, int value) {
        return SLIDER_NAMES[indexForField(field)] + "  " + value;
    }

    private int getSettingValue(DevelopSettings s, int field) {
        switch (field) {
            case 0: return s.highlightTone;
            case 1: return s.shadowTone;
            case 2: return s.grain;
            case 3: return s.detail;
            case 4: return s.halation;
            case 5: return s.contrast;
            case 6: return s.saturation;
            case 7: return s.highlightRolloff;
            default: return 50;
        }
    }

    private void setSettingValue(DevelopSettings s, int field, int value) {
        value = Math.max(0, Math.min(100, value));
        switch (field) {
            case 0: s.highlightTone = value; break;
            case 1: s.shadowTone = value; break;
            case 2: s.grain = value; break;
            case 3: s.detail = value; break;
            case 4: s.halation = value; break;
            case 5: s.contrast = value; break;
            case 6: s.saturation = value; break;
            case 7: s.highlightRolloff = value; break;
            default: break;
        }
    }

    private DevelopSettings copySettings(DevelopSettings source) {
        DevelopSettings copy = new DevelopSettings();
        copy.highlightTone = source.highlightTone;
        copy.shadowTone = source.shadowTone;
        copy.grain = source.grain;
        copy.detail = source.detail;
        copy.halation = source.halation;
        copy.contrast = source.contrast;
        copy.saturation = source.saturation;
        copy.highlightRolloff = source.highlightRolloff;
        copy.bwFilter = source.bwFilter;
        return copy;
    }

    private void chooseMinimumShutter() {
        if (!manualSensorSupported) {
            new AlertDialog.Builder(this)
                    .setTitle("Minimum shutter speed unavailable")
                    .setMessage("This camera does not advertise manual sensor exposure controls. Auto exposure remains available.")
                    .setPositiveButton("OK", null)
                    .show();
            return;
        }
        int selected = 0;
        for (int i = 0; i < SHUTTER_OPTIONS.length; i++) {
            if (SHUTTER_OPTIONS[i] == minShutterDenominator) selected = i;
        }
        new AlertDialog.Builder(this)
                .setTitle("Minimum shutter speed")
                .setSingleChoiceItems(SHUTTER_LABELS, selected, (dialog, which) -> {
                    int chosen = SHUTTER_OPTIONS[which];
                    if (chosen > 0) {
                        long maxAllowed = 1_000_000_000L / chosen;
                        if (minExposureTimeNs > maxAllowed) {
                            showStatus(SHUTTER_LABELS[which] + " is outside this camera's exposure range");
                            dialog.dismiss();
                            return;
                        }
                    }
                    minShutterDenominator = chosen;
                    getSharedPreferences("camera_controls", MODE_PRIVATE).edit()
                            .putInt("min_shutter_denominator", chosen).apply();
                    updateShutterSpeedButton();
                    showStatus(chosen == 0 ? "Minimum shutter: Auto"
                            : "Minimum shutter: " + SHUTTER_LABELS[which]);
                    dialog.dismiss();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private String shutterSpeedLabel() {
        for (int i = 0; i < SHUTTER_OPTIONS.length; i++) {
            if (SHUTTER_OPTIONS[i] == minShutterDenominator) {
                return minShutterDenominator == 0 ? "Shutter: Auto" : "Min " + SHUTTER_LABELS[i];
            }
        }
        return "Shutter: Auto";
    }

    private void updateShutterSpeedButton() {
        if (shutterSpeedButton == null) return;
        shutterSpeedButton.setText(manualSensorSupported || minShutterDenominator == 0
                ? shutterSpeedLabel() : "Shutter: Auto*");
        shutterSpeedButton.setEnabled(true);
    }

    private void startCameraThread() {
        if (cameraThread != null) return;
        cameraThread = new HandlerThread("DarkroomCamera");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
    }

    @Override protected void onResume() {
        super.onResume();
        cameraActive = true;
        if (orientationListener != null && orientationListener.canDetectOrientation()) {
            orientationListener.enable();
        }
        startCameraThread();
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera();
        }
    }

    @Override protected void onPause() {
        cameraActive = false;
        if (orientationListener != null) orientationListener.disable();
        closeCamera();
        stopCameraThread();
        super.onPause();
    }

    @Override protected void onDestroy() {
        processingExecutor.shutdown();
super.onDestroy();
    }

    private void stopCameraThread() {
        if (cameraThread == null) return;
        cameraThread.quitSafely();
        try { cameraThread.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        cameraThread = null;
        cameraHandler = null;
    }

    private void openCamera() {
        if (opening || camera != null || cameraHandler == null
                || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        try {
            cameraId = findCameraId(frontCamera);
            if (cameraId == null) {
                showStatus("Requested camera is unavailable");
                return;
            }
            characteristics = cameraManager.getCameraCharacteristics(cameraId);
            Integer orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation == null ? 0 : orientation;

            int[] capabilities = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
            manualSensorSupported = false;
            if (capabilities != null) {
                for (int capability : capabilities) {
                    if (capability == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) {
                        manualSensorSupported = true;
                        break;
                    }
                }
            }
            Range<Long> exposureRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            Range<Integer> sensitivityRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            Long maxFrame = characteristics.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION);
            minExposureTimeNs = exposureRange == null ? 0 : exposureRange.getLower();
            maxExposureTimeNs = exposureRange == null ? 0 : exposureRange.getUpper();
            minSensitivity = sensitivityRange == null ? 100 : sensitivityRange.getLower();
            maxSensitivity = sensitivityRange == null ? 800 : sensitivityRange.getUpper();
            maxFrameDurationNs = maxFrame == null ? 0 : maxFrame;
            if (exposureRange == null || sensitivityRange == null) manualSensorSupported = false;
            updateShutterSpeedButton();

            StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) throw new CameraAccessException(CameraAccessException.CAMERA_ERROR);
Size[] jpegSizes = map.getOutputSizes(ImageFormat.JPEG);
            Size jpegSize = choosePhotoSize(jpegSizes);
            Size[] previewSizes = map.getOutputSizes(SurfaceTexture.class);
            previewSize = choosePreviewSize(previewSizes, jpegSize);
            updatePreviewAspect();

            if (jpegReader != null) jpegReader.close();
jpegReader = ImageReader.newInstance(jpegSize.getWidth(), jpegSize.getHeight(),
                    ImageFormat.JPEG, 2);
Size[] rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR);
            rawEnabled = !frontCamera && rawSizes != null && rawSizes.length > 0;
            if (rawEnabled) {
                Size rawSize = choosePhotoSize(rawSizes);
                if (rawReader != null) rawReader.close();
                rawReader = ImageReader.newInstance(rawSize.getWidth(), rawSize.getHeight(), ImageFormat.RAW_SENSOR, 2);
                rawReader.setOnImageAvailableListener(this::onRawImageAvailable, cameraHandler);
            } else {
                if (rawReader != null) { rawReader.close(); rawReader = null; }
            }

            jpegReader.setOnImageAvailableListener(reader -> {
                Image image = null;
                try {
                    image = reader.acquireNextImage();
                    if (image == null) {
                        finishCapture("No image received from camera");
                        return;
                    }
                    ByteBuffer buffer = image.getPlanes()[0].getBuffer();
                    byte[] bytes = new byte[buffer.remaining()];
                    buffer.get(bytes);
                    cameraCapturePending = false;
                    enqueueFilmDevelopment(bytes);
                } catch (Exception e) {
                    finishCapture("Photo capture failed: " + e.getMessage());
                } finally {
                    if (image != null) image.close();
                }
            }, cameraHandler);

lastAutoExposureNs = 0;
            lastAutoSensitivity = 0;

            opening = true;
            cameraManager.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice device) {
                    opening = false;
                    camera = device;
                    createCaptureSession();
                }
                @Override public void onDisconnected(CameraDevice device) {
                    opening = false;
                    device.close();
                    if (camera == device) camera = null;
                }
                @Override public void onError(CameraDevice device, int error) {
                    opening = false;
                    device.close();
                    if (camera == device) camera = null;
                    showStatus("Camera error " + error);
                }
            }, cameraHandler);
        } catch (Exception e) {
            opening = false;
            showStatus("Cannot open camera: " + e.getMessage());
        }
    }

    private Size choosePhotoSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return new Size(1920, 1080);
        Size best = sizes[0];
        for (Size s : sizes) {
            if ((long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight()) best = s;
        }
        return best;
    }

    private Size choosePreviewSize(Size[] sizes, Size photoSize) {
        if (sizes == null || sizes.length == 0) return new Size(1920, 1440);
        double targetRatio = Math.max(photoSize.getWidth(), photoSize.getHeight())
                / (double) Math.min(photoSize.getWidth(), photoSize.getHeight());
        Size best = sizes[0];
        double bestScore = Double.MAX_VALUE;
        // A 1080p-class preview is sufficient for this display. Prefer the
        // highest-resolution stream up to this limit, not the smallest stream.
        final double preferredArea = 1920.0 * 1440.0;
        for (Size size : sizes) {
            double ratio = Math.max(size.getWidth(), size.getHeight())
                    / (double) Math.min(size.getWidth(), size.getHeight());
            double ratioError = Math.abs(ratio - targetRatio);
            long area = (long) size.getWidth() * size.getHeight();
            double resolutionReward = Math.min(area, (long) preferredArea) / preferredArea;
            double oversizePenalty = area > preferredArea ? 0.05 : 0.0;
            double score = ratioError * 10.0 - resolutionReward + oversizePenalty;
            if (score < bestScore) { best = size; bestScore = score; }
        }
        return best;
    }

    /**
     * Shapes the preview frame like the image Camera2 delivers to the
     * TextureView. For a 90/270 degree sensor, the displayed buffer shape is
     * height x width (for example 3:4 from a 4:3 stream). The preview is fitted
     * without an additional rotation or scaling transform.
     */
    private void updatePreviewAspect() {
        if (pictureArea == null || previewSize == null) return;
        boolean quarterTurn = sensorOrientation % 180 != 0;
        int shownWidth = quarterTurn ? previewSize.getHeight() : previewSize.getWidth();
        int shownHeight = quarterTurn ? previewSize.getWidth() : previewSize.getHeight();
        pictureArea.setAspectRatio(shownWidth, shownHeight);
    }

    private String findCameraId(boolean wantFront) throws CameraAccessException {
        for (String id : cameraManager.getCameraIdList()) {
            Integer facing = cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (wantFront && facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) return id;
            if (!wantFront && facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) return id;
        }
        return null;
    }

    private void createCaptureSession() {
        if (camera == null || jpegReader == null || previewView == null || !previewView.isAvailable()) return;
        try {
            SurfaceTexture texture = previewView.getSurfaceTexture();
            if (texture == null) return;
            if (previewSize == null) previewSize = new Size(1280, 720);
            texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            if (previewSurface != null) previewSurface.release();
            previewSurface = new Surface(texture);
            List<Surface> outputs = new ArrayList<>();
            outputs.add(previewSurface);
            outputs.add(jpegReader.getSurface());
            if (rawReader != null) outputs.add(rawReader.getSurface());
            camera.createCaptureSession(outputs, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession configured) {
                    if (camera == null) {
                        configured.close();
                        return;
                    }
                    session = configured;
                    try {
                        CaptureRequest.Builder previewRequest = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                        previewRequest.addTarget(previewSurface);
                        previewRequest.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                        previewRequest.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                        previewRequest.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                        configured.setRepeatingRequest(previewRequest.build(), new CameraCaptureSession.CaptureCallback() {
                            @Override public void onCaptureCompleted(CameraCaptureSession s,
                                    CaptureRequest request, TotalCaptureResult result) {
                                Long exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                                Integer sensitivity = result.get(CaptureResult.SENSOR_SENSITIVITY);
                                if (exposure != null && exposure > 0 && sensitivity != null && sensitivity > 0) {
                                    lastAutoExposureNs = exposure;
                                    lastAutoSensitivity = sensitivity;
                                }
                            }
                        }, cameraHandler);
                        showStatus(rawEnabled ? "Ready • RAW capture" : "Ready • JPEG capture");
                    } catch (Exception e) {
                        showStatus("Preview could not start: " + e.getMessage());
                    }
                }

                @Override public void onConfigureFailed(CameraCaptureSession failed) {
                    failed.close();
                    if (rawReader != null) {
                        rawReader.close();
                        rawReader = null;
                        rawEnabled = false;
                        showStatus("RAW session unavailable; retrying JPEG capture…");
                        createCaptureSession();
                    } else {
                        showStatus("Camera capture session configuration failed");
                    }
                }
            }, cameraHandler);
        } catch (Exception e) {
            if (rawReader != null) {
                rawReader.close();
                rawReader = null;
                rawEnabled = false;
                showStatus("RAW session setup failed; retrying JPEG capture…");
                createCaptureSession();
            } else {
                showStatus("Camera session setup failed: " + e.getMessage());
            }
        }
    }

    private void chooseCaptureMode() {
        if (captureBusy.get()) return;
        String[] modes = {"Normal — DNG / RAW", "High Res — Xiaomi 200 MP JPEG to 50 MP"};
        new AlertDialog.Builder(this)
                .setTitle("Capture mode")
                .setSingleChoiceItems(modes, captureMode, (dialog, which) -> {
                    captureMode = which == CAPTURE_MODE_HIGH_RES
                            ? CAPTURE_MODE_HIGH_RES : CAPTURE_MODE_NORMAL;
                    getSharedPreferences("camera_controls", MODE_PRIVATE).edit()
                            .putInt("capture_mode", captureMode).apply();
                    dialog.dismiss();
                    updateCaptureModeStatus();
                    showStatus(captureMode == CAPTURE_MODE_NORMAL
                            ? "Normal mode • Darkroom Phone captures DNG"
                            : "High Res mode • Xiaomi Camera will capture the JPEG");
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void launchXiaomiHighResCamera() {
        if (!captureBusy.compareAndSet(false, true)) return;
        refreshShutterState();
        cameraCapturePending = false;
        ContentValues values = new ContentValues();
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        values.put(MediaStore.Images.Media.DISPLAY_NAME, "DRK_HIRES_SOURCE_" + stamp + ".jpg");
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        if (Build.VERSION.SDK_INT >= 29) {
            values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Darkroom Phone Temp");
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
        }
        try {
            pendingHighResUri = getContentResolver().insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (pendingHighResUri == null) throw new IOException("Could not create temporary camera output");
            android.content.Intent intent = new android.content.Intent(
                    android.provider.MediaStore.ACTION_IMAGE_CAPTURE);
            intent.setPackage("com.android.camera");
            intent.putExtra(MediaStore.EXTRA_OUTPUT, pendingHighResUri);
            intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            showStatus("Xiaomi Camera • select 200 MP / Ultra HD, then take your photo");
            startActivityForResult(intent, HIGH_RES_CAPTURE_REQUEST);
        } catch (Exception e) {
            if (pendingHighResUri != null) {
                getContentResolver().delete(pendingHighResUri, null, null);
                pendingHighResUri = null;
            }
            finishCapture("Could not launch Xiaomi Camera: " + e.getMessage());
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode,
            android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == DIAGNOSTICS_EXPORT_REQUEST) {
            String report = pendingDiagnosticsExport;
            pendingDiagnosticsExport = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null && report != null) {
                try (OutputStream output = getContentResolver().openOutputStream(data.getData())) {
                    if (output == null) throw new IOException("Cannot open selected diagnostics file");
                    output.write(report.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    output.flush();
                    showStatus("Diagnostics exported successfully");
                } catch (Exception e) {
                    showStatus("Diagnostics export failed: " + e.getMessage());
                }
            } else {
                showStatus("Diagnostics export cancelled");
            }
            return;
        }
        if (requestCode != HIGH_RES_CAPTURE_REQUEST) return;
        Uri source = pendingHighResUri;
        pendingHighResUri = null;
        if (resultCode != RESULT_OK || source == null) {
            if (source != null) getContentResolver().delete(source, null, null);
            finishCapture("High Res capture cancelled");
            return;
        }
        developCapturedHighResJpeg(source);
    }

    private void developCapturedHighResJpeg(Uri sourceUri) {
        final FilmStock film = selectedFilm == null
                ? new FilmStock("neutral", "Neutral", "No film look") : selectedFilm;
        final DevelopSettings settings = Prefs.settings(getApplicationContext(), film);
        final String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        showStatus("Developing… • importing Xiaomi high-resolution JPEG");
        try {
            processingExecutor.execute(() -> {
                File sourceTemp = null;
                File developedTemp = null;
                try {
                    sourceTemp = File.createTempFile("darkroom-hires-source-", ".jpg", getCacheDir());
                    try (InputStream input = getContentResolver().openInputStream(sourceUri);
                         FileOutputStream output = new FileOutputStream(sourceTemp)) {
                        if (input == null) throw new IOException("Xiaomi Camera did not provide the captured JPEG");
                        byte[] buffer = new byte[128 * 1024];
                        int count;
                        while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                        output.flush();
                    }
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(sourceTemp.getAbsolutePath(), bounds);
                    long pixels = (long) bounds.outWidth * (long) bounds.outHeight;
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || pixels < 150_000_000L) {
                        throw new IOException("Xiaomi Camera returned " + bounds.outWidth + " × "
                                + bounds.outHeight + " (" + (pixels / 1_000_000L)
                                + " MP). Select 200 MP / Ultra HD mode and capture again.");
                    }
                    developedTemp = File.createTempFile("darkroom-hires-developed-", ".jpg", getCacheDir());
                    File scratch = new File(getCacheDir(), "darkroom-work");
                    showStatus("Developing… • downsampling 200 MP to approximately 50 MP");
                    Pipeline.process(getApplicationContext(), sourceTemp, developedTemp, scratch,
                            film, settings, new Pipeline.Progress() {
                        private int lastPercent = -1;
                        @Override public void onStage(String stage, int percent) {
                            if (percent == lastPercent) return;
                            lastPercent = percent;
                            showStatus(film.name + " • " + stage + " " + percent + "%");
                        }
                        @Override public boolean isCancelled() { return false; }
                    }, true, false);
                    publishDevelopedPhoto(developedTemp, stamp, film);
                    finishCapture("High Res photo developed • approximately 50 MP • " + film.name);
                } catch (Exception e) {
                    finishCapture("High Res development failed: " + e.getMessage());
                } finally {
                    getContentResolver().delete(sourceUri, null, null);
                    if (sourceTemp != null && sourceTemp.exists()) sourceTemp.delete();
                    if (developedTemp != null && developedTemp.exists()) developedTemp.delete();
                }
            });
        } catch (RuntimeException e) {
            getContentResolver().delete(sourceUri, null, null);
            finishCapture("Could not start High Res development: " + e.getMessage());
        }
    }

    private void capturePhoto() {
        String requestedOutput = Prefs.outputFormat(getApplicationContext());
        if (!OutputFormat.JPEG.equals(requestedOutput) && (frontCamera || rawReader == null)) {
            showStatus("HEIF and Linear DNG require a successful rear-camera RAW capture");
            return;
        }
        if (captureMode == CAPTURE_MODE_HIGH_RES && !OutputFormat.JPEG.equals(requestedOutput)) {
            showStatus("High Res Mode uses the Xiaomi camera directly. Switch to Normal Mode for " +
                    OutputFormat.title(requestedOutput) + " output.");
            return;
        }
        if (captureMode == CAPTURE_MODE_HIGH_RES) {
            launchXiaomiHighResCamera();
            return;
        }
        if (camera == null || session == null || jpegReader == null) {
            showStatus("Camera is not ready");
            return;
        }
        if (!captureBusy.compareAndSet(false, true)) return;
        cameraCapturePending = true;
        manualShutterIsoCapped = false;
        flashOverrodeMinShutter = false;
        refreshShutterState();
        try {
            CaptureRequest.Builder still = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            final boolean useRaw = rawEnabled && !frontCamera && rawReader != null;
            rawCaptureOrientation = jpegOrientation();
            rawFallbackStarted.set(false);
            captureFallbackNote = "";
            synchronized (rawCaptureLock) {
                rawDevelopmentStarted = false;
                pendingRawResult = null;
                if (pendingRawImage != null) { pendingRawImage.close(); pendingRawImage = null; }
            }
            still.addTarget(useRaw ? rawReader.getSurface() : jpegReader.getSurface());
            still.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            still.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            still.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
            still.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation());

            if (flashEnabled && !frontCamera) {
                flashOverrodeMinShutter = minShutterDenominator > 0;
                still.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH);
            } else if (minShutterDenominator > 0 && manualSensorSupported) {
                if (!applyMinimumShutter(still)) {
                    finishCapture("Waiting for camera exposure metering. Try again.");
                    return;
                }
            } else {
                still.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            }

            session.capture(still.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureCompleted(CameraCaptureSession s,
                        CaptureRequest request, TotalCaptureResult result) {
                    Long exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                    Integer sensitivity = result.get(CaptureResult.SENSOR_SENSITIVITY);
                    if (exposure != null && exposure > 0 && sensitivity != null && sensitivity > 0) {
                        lastAutoExposureNs = exposure;
                        lastAutoSensitivity = sensitivity;
                    }
if (useRaw) {
                        synchronized (rawCaptureLock) { pendingRawResult = result; }
                        tryStartRawDevelopment();
                        cameraHandler.postDelayed(() -> {
                            boolean waiting;
                            synchronized (rawCaptureLock) { waiting = !rawDevelopmentStarted; }
                            if (captureBusy.get() && waiting) {
                                captureJpegFallback("Timed out waiting for the RAW image");
                            }
                        }, 10000);
                    }
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest request,
                        android.hardware.camera2.CaptureFailure failure) {
                    if (useRaw) captureJpegFallback("RAW capture failed (reason " + failure.getReason() + ")");
                    else finishCapture("Camera capture failed");
                }
            }, cameraHandler);
            showStatus(useRaw ? "Capturing RAW…" : "Capturing JPEG…");
        } catch (CameraAccessException | IllegalArgumentException e) {
            if (rawEnabled && !frontCamera) captureJpegFallback("RAW capture request failed: " + e.getMessage());
            else finishCapture("Capture failed: " + e.getMessage());
        }
    }

    private void onRawImageAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireNextImage();
            if (image == null) {
                captureJpegFallback("No RAW image was returned");
                return;
            }
            synchronized (rawCaptureLock) {
                if (!captureBusy.get() || rawDevelopmentStarted) {
                    image.close();
                    return;
                }
                if (pendingRawImage != null) pendingRawImage.close();
                pendingRawImage = image;
                image = null;
            }
            tryStartRawDevelopment();
        } catch (Exception e) {
            captureJpegFallback("RAW image acquisition failed: " + e.getMessage());
        } finally {
            if (image != null) image.close();
        }
    }

    private void tryStartRawDevelopment() {
        Image image;
        TotalCaptureResult result;
        synchronized (rawCaptureLock) {
            if (rawDevelopmentStarted || pendingRawImage == null || pendingRawResult == null) return;
            rawDevelopmentStarted = true;
            image = pendingRawImage;
            result = pendingRawResult;
            pendingRawImage = null;
            pendingRawResult = null;
        }
        cameraCapturePending = false;
        enqueueRawFilmDevelopment(image, result, characteristics, rawCaptureOrientation);
    }

    private void captureJpegFallback(String reason) {
        if (!rawFallbackStarted.compareAndSet(false, true)) return;
        if (OutputFormat.LINEAR_DNG.equals(Prefs.outputFormat(getApplicationContext()))) {
            cameraCapturePending = false;
            finishCapture(reason + " — Linear DNG requires a successful RAW capture; no JPEG fallback was saved");
            return;
        }
        cameraCapturePending = true;
        Image stale = null;
        synchronized (rawCaptureLock) {
            rawDevelopmentStarted = true;
            stale = pendingRawImage;
            pendingRawImage = null;
            pendingRawResult = null;
        }
        if (stale != null) stale.close();
        captureFallbackNote = "  •  JPEG fallback used";
        showStatus(reason + " — capturing JPEG fallback…");
        if (camera == null || session == null || jpegReader == null) {
            finishCapture("RAW failed and JPEG fallback is unavailable");
            return;
        }
        try {
            CaptureRequest.Builder fallback = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            fallback.addTarget(jpegReader.getSurface());
            fallback.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            fallback.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            fallback.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation());
            if (flashEnabled && !frontCamera) {
                fallback.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH);
            } else if (minShutterDenominator > 0 && manualSensorSupported) {
                if (!applyMinimumShutter(fallback)) {
                    finishCapture("RAW failed; JPEG fallback could not use the selected minimum shutter");
                    return;
                }
            } else {
                fallback.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            }
            session.capture(fallback.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest request,
                        android.hardware.camera2.CaptureFailure failure) {
                    finishCapture("RAW and JPEG fallback captures failed");
                }
            }, cameraHandler);
        } catch (Exception e) {
            finishCapture("RAW failed; JPEG fallback failed: " + e.getMessage());
        }
    }

    private void enqueueRawFilmDevelopment(Image rawImage, TotalCaptureResult result,
            CameraCharacteristics captureCharacteristics, int captureOrientation) {
        final FilmStock film = selectedFilm == null
                ? new FilmStock("neutral", "Neutral", "No film look") : selectedFilm;
        final DevelopSettings settings = Prefs.settings(getApplicationContext(), film);
        final String outputFormat = Prefs.outputFormat(getApplicationContext());
        final String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        showStatus("Writing DNG and developing " + film.name + " as " + OutputFormat.title(outputFormat) + "…");
        try {
            processingExecutor.execute(() -> {
                File dngTemp = null;
                File developedTemp = null;
                try {
                    dngTemp = File.createTempFile("darkroom-raw-", ".dng", getCacheDir());
                    try (FileOutputStream output = new FileOutputStream(dngTemp)) {
                        DngCreator creator = new DngCreator(captureCharacteristics, result);
                        int rotation = captureOrientation;
                        int exifOrientation = rotation == 90 ? 6 : rotation == 180 ? 3 : rotation == 270 ? 8 : 1;
                        try {
                            creator.setOrientation(exifOrientation);
                            creator.writeImage(output, rawImage);
                        } finally {
                            creator.close();
                        }
                        output.flush();
                    } finally {
                        rawImage.close();
                    }

                    showStatus("Demosaicing RAW to 16-bit RGB with LibRaw…");
                    RawDngDecoder.DecodedRgb16 decoded = RawDngDecoder.decodeToRgb16(dngTemp);
                    String savedFormat = outputFormat;
                    String heifFallbackReason = null;
                    try {
                        developedTemp = File.createTempFile("darkroom-developed-",
                                "." + OutputFormat.extension(outputFormat), getCacheDir());
                        File scratch = new File(getCacheDir(), "darkroom-work");
                        try {
                            Pipeline.processRawRgb16(getApplicationContext(), decoded.pixels,
                                    decoded.width, decoded.height, developedTemp, scratch,
                                    film, settings, new Pipeline.Progress() {
                                private int lastPercent = -1;
                                @Override public void onStage(String stage, int percent) {
                                    if (percent == lastPercent) return;
                                    lastPercent = percent;
                                    showStatus(film.name + "  •  " + stage + " " + percent + "%");
                                }
                                @Override public boolean isCancelled() { return false; }
                            }, outputFormat);
                        } catch (IOException heifError) {
                            if (!OutputFormat.HEIF_10.equals(outputFormat)) throw heifError;
                            heifFallbackReason = heifError.getMessage();
                            if (developedTemp.exists()) developedTemp.delete();
                            developedTemp = File.createTempFile("darkroom-developed-fallback-", ".jpg", getCacheDir());
                            showStatus("10-bit HEIF could not be encoded; developing JPEG fallback…");
                            Pipeline.processRawRgb16(getApplicationContext(), decoded.pixels,
                                    decoded.width, decoded.height, developedTemp, scratch,
                                    film, settings, new Pipeline.Progress() {
                                private int lastPercent = -1;
                                @Override public void onStage(String stage, int percent) {
                                    if (percent == lastPercent) return;
                                    lastPercent = percent;
                                    showStatus("JPEG fallback  •  " + stage + " " + percent + "%");
                                }
                                @Override public boolean isCancelled() { return false; }
                            }, OutputFormat.JPEG);
                            savedFormat = OutputFormat.JPEG;
                        }
                    } finally {
                        Arrays.fill(decoded.pixels, (short) 0);
                    }

                    publishDevelopedPhoto(developedTemp, stamp, film, savedFormat);
                    String captureNote = flashOverrodeMinShutter
                            ? "  •  flash may override min shutter"
                            : manualShutterIsoCapped ? "  •  ISO limit reached" : "";
                    if (heifFallbackReason != null) {
                        finishCapture("HEIF 10-bit unavailable (" + heifFallbackReason
                                + "). Saved JPEG fallback  •  " + film.name + captureNote);
                    } else {
                        finishCapture("Saved " + OutputFormat.title(savedFormat) +
                                " RAW-developed photo  •  " + film.name + captureNote);
                    }
                } catch (Exception | LinkageError | OutOfMemoryError e) {
                    captureJpegFallback("RAW development failed: " + e.getMessage());
                } finally {
                    try { rawImage.close(); } catch (Exception ignored) { }
                    releaseRetainedRawReader();
                    if (dngTemp != null && dngTemp.exists()) dngTemp.delete();
                    if (developedTemp != null && developedTemp.exists()) developedTemp.delete();
                }
            });
        } catch (RuntimeException e) {
            rawImage.close();
            releaseRetainedRawReader();
            captureJpegFallback("Could not start RAW development: " + e.getMessage());
        }
    }

    private void releaseRetainedRawReader() {
        ImageReader reader;
        synchronized (rawCaptureLock) {
            reader = retainedRawReader;
            retainedRawReader = null;
        }
        if (reader != null) reader.close();
    }

    private boolean applyMinimumShutter(CaptureRequest.Builder request) {
        long autoExposure = lastAutoExposureNs;
        int autoIso = lastAutoSensitivity;
        if (autoExposure <= 0 || autoIso <= 0) return false;

        long exposureCeilingNs = 1_000_000_000L / minShutterDenominator;
        long exposureNs = Math.min(autoExposure, exposureCeilingNs);
        exposureNs = Math.max(minExposureTimeNs, exposureNs);
        if (exposureNs > exposureCeilingNs) return false;

        double targetIso = autoIso * (autoExposure / (double) exposureNs);
        manualShutterIsoCapped = targetIso > maxSensitivity;
        int iso = (int) Math.ceil(targetIso);
        iso = Math.max(minSensitivity, Math.min(maxSensitivity, iso));

        request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
        request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs);
        request.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
        long frameDuration = Math.max(exposureNs, 33_333_333L);
        if (maxFrameDurationNs > 0) frameDuration = Math.min(frameDuration, maxFrameDurationNs);
        if (frameDuration < exposureNs) frameDuration = exposureNs;
        request.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDuration);
        return true;
    }

    private int jpegOrientation() {
        if (frontCamera) return (sensorOrientation - deviceOrientation + 360) % 360;
        return (sensorOrientation + deviceOrientation) % 360;
    }

    private void enqueueFilmDevelopment(byte[] jpegBytes) {
        final String outputFormat = Prefs.outputFormat(getApplicationContext());
        if (!OutputFormat.JPEG.equals(outputFormat) && captureFallbackNote.isEmpty()) {
            Arrays.fill(jpegBytes, (byte) 0);
            finishCapture("This capture was delivered as JPEG rather than RAW. " +
                    OutputFormat.title(outputFormat) + " output requires a successful RAW capture.");
            return;
        }
        final FilmStock film = selectedFilm == null
                ? new FilmStock("neutral", "Neutral", "No film look") : selectedFilm;
        final DevelopSettings settings = Prefs.settings(getApplicationContext(), film);
        final String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        showStatus("Developing with " + film.name + "…");

        try {
            processingExecutor.execute(() -> {
                File originalTemp = null;
                File developedTemp = null;
                try {
                    originalTemp = File.createTempFile("darkroom-capture-", ".jpg", getCacheDir());
                    try (FileOutputStream out = new FileOutputStream(originalTemp)) {
                        out.write(jpegBytes);
                        out.flush();
                    } finally {
                        Arrays.fill(jpegBytes, (byte) 0);
                    }

                    developedTemp = File.createTempFile("darkroom-developed-", ".jpg", getCacheDir());
                    File scratch = new File(getCacheDir(), "darkroom-work");
                    Pipeline.process(getApplicationContext(), originalTemp, developedTemp, scratch,
                            film, settings, new Pipeline.Progress() {
                        private int lastPercent = -1;
                        @Override public void onStage(String stage, int percent) {
                            if (percent == lastPercent) return;
                            lastPercent = percent;
                            showStatus(film.name + "  •  " + stage + " " + percent + "%");
                        }
                        @Override public boolean isCancelled() { return false; }
                    }, true, false);

                    publishDevelopedPhoto(developedTemp, stamp, film);
                    String captureNote = flashOverrodeMinShutter
                            ? "  •  flash may override min shutter"
                            : manualShutterIsoCapped ? "  •  ISO limit reached" : "";
                    finishCapture("Saved developed photo  •  " + film.name + captureNote + captureFallbackNote);
                } catch (Exception e) {
                    finishCapture("Development failed — photo not saved: " + e.getMessage());
                } finally {
                    if (originalTemp != null && originalTemp.exists()) originalTemp.delete();
                    if (developedTemp != null && developedTemp.exists()) developedTemp.delete();
                }
            });
        } catch (RuntimeException e) {
            Arrays.fill(jpegBytes, (byte) 0);
            finishCapture("Could not start film processing: " + e.getMessage());
        }
    }

    private Uri publishDevelopedPhoto(File developed, String stamp, FilmStock film) throws IOException {
        return publishDevelopedPhoto(developed, stamp, film, OutputFormat.JPEG);
    }

    private Uri publishDevelopedPhoto(File developed, String stamp, FilmStock film, String outputFormat)
            throws IOException {
        ContentResolver resolver = getContentResolver();
        String safeFilmId = film.id.replaceAll("[^A-Za-z0-9_-]", "");
        String extension = OutputFormat.extension(outputFormat);
        String mimeType = OutputFormat.mimeType(outputFormat);
        String fileName = "DRK_" + stamp + "_" + safeFilmId + "." + extension;
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
        values.put(MediaStore.Images.Media.TITLE, fileName);
        values.put(MediaStore.Images.Media.MIME_TYPE, mimeType);

        File legacyFile = null;
        if (Build.VERSION.SDK_INT >= 29) {
            values.put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Darkroom Phone");
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
        } else {
            File directory = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DCIM), "Darkroom Phone");
            if (!directory.exists() && !directory.mkdirs()) {
                throw new IOException("Cannot create DCIM/Darkroom Phone");
            }
            legacyFile = new File(directory, fileName);
            values.put(MediaStore.Images.Media.DATA, legacyFile.getAbsolutePath());
        }

        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("MediaStore did not create an image");
        try {
            try (InputStream in = new FileInputStream(developed);
                 OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) throw new IOException("Cannot open final photo output");
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
                out.flush();
            }
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues ready = new ContentValues();
                ready.put(MediaStore.Images.Media.IS_PENDING, 0);
                if (resolver.update(uri, ready, null, null) <= 0) {
                    throw new IOException("Could not publish developed photo");
                }
            }
            if (!OutputFormat.LINEAR_DNG.equals(outputFormat)) {
                runOnUiThread(() -> refreshGalleryThumbnail(uri));
            }
            return uri;
        } catch (IOException | RuntimeException e) {
            resolver.delete(uri, null, null);
            if (legacyFile != null && legacyFile.exists()) legacyFile.delete();
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("Could not save developed photo: " + e.getMessage(), e);
        }
    }

    private void finishCapture(String message) {
        cameraCapturePending = false;
        captureBusy.set(false);
        runOnUiThread(() -> {
            refreshShutterState();
            showStatus(message);
        });
    }

    private void refreshShutterState() {
        if (shutterButton != null) shutterButton.setEnabled(!captureBusy.get());
    }

    private void closeCamera() {
        opening = false;
        if (session != null) { session.close(); session = null; }
        if (previewSurface != null) { previewSurface.release(); previewSurface = null; }
        if (camera != null) { camera.close(); camera = null; }
        if (jpegReader != null) { jpegReader.close(); jpegReader = null; }
if (rawReader != null) {
            if (rawDevelopmentStarted && captureBusy.get()) {
                synchronized (rawCaptureLock) {
                    if (retainedRawReader == null) retainedRawReader = rawReader;
                    else rawReader.close();
                }
            } else {
                rawReader.close();
            }
            rawReader = null;
        }
        rawEnabled = false;
        synchronized (rawCaptureLock) {
            if (pendingRawImage != null) { pendingRawImage.close(); pendingRawImage = null; }
            pendingRawResult = null;
            if (cameraCapturePending) {
                finishCapture("Capture interrupted before RAW data was received");
            }
        }
    }

    private void showStatus(String message) {
        runOnUiThread(() -> {
            if (status != null) status.setText(message);
        });
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == CAMERA_PERMISSION) {
            boolean cameraGranted = checkSelfPermission(Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED;
            if (cameraGranted) {
                openCamera();
                if (Build.VERSION.SDK_INT <= 28
                        && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
                    showStatus("Storage permission is required to save photos on this Android version");
                }
            } else {
                showStatus("Camera permission is required");
            }
        }
    }

    /**
     * Fits the preview at the shape of the camera stream after accounting for
     * the fixed sensor-to-device quarter-turn. Unused space is letterboxed.
     */
    private static final class AspectRatioFrameLayout extends FrameLayout {
        private float aspectRatio = 3f / 4f;

        AspectRatioFrameLayout(Activity context) {
            super(context);
            setClipChildren(true);
        }

        void setAspectRatio(int width, int height) {
            if (width <= 0 || height <= 0) return;
            float ratio = width / (float) height;
            if (Math.abs(ratio - aspectRatio) < 0.0005f) return;
            aspectRatio = ratio;
            requestLayout();
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int height = MeasureSpec.getSize(heightMeasureSpec);
            setMeasuredDimension(width, height);

            int childWidth = width;
            int childHeight = height;
            if (height > 0 && width / (float) height > aspectRatio) {
                childWidth = Math.round(height * aspectRatio);
            } else if (width > 0) {
                childHeight = Math.round(width / aspectRatio);
            }
            int childWidthSpec = MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY);
            int childHeightSpec = MeasureSpec.makeMeasureSpec(childHeight, MeasureSpec.EXACTLY);
            for (int i = 0; i < getChildCount(); i++) {
                getChildAt(i).measure(childWidthSpec, childHeightSpec);
            }
        }

        @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            int width = right - left;
            int height = bottom - top;
            for (int i = 0; i < getChildCount(); i++) {
                android.view.View child = getChildAt(i);
                int childWidth = child.getMeasuredWidth();
                int childHeight = child.getMeasuredHeight();
                int childLeft = (width - childWidth) / 2;
                int childTop = (height - childHeight) / 2;
                child.layout(childLeft, childTop, childLeft + childWidth, childTop + childHeight);
            }
        }
    }
}
