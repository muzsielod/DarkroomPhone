package com.example.redmirawinspector;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.Rect;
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
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import org.darkroom.DevelopSettings;
import org.darkroom.FilmCatalog;
import org.darkroom.FilmLook;
import org.darkroom.FilmStock;
import org.darkroom.Pipeline;
import org.darkroom.Prefs;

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
    private static final int IMPORT_PHOTO_REQUEST = 71;
    private static final int IMPORT_MODE_NORMAL = 0;
    private static final int IMPORT_MODE_HIGH_RES = 1;
    private static final int[] SLIDER_FIELDS = {0, 1, 2, 3, 4, 5, 6, 7};
    private static final String[] SLIDER_NAMES = {
            "Highlight tone", "Shadow tone", "Grain", "Detail",
            "Halation", "Contrast", "Saturation", "Highlight roll-off"
    };
    private static final int[] SHUTTER_OPTIONS = {0, 30, 60, 125, 250, 500};
    private static final String[] SHUTTER_LABELS = {
            "Auto", "1/30 s", "1/60 s", "1/125 s", "1/250 s", "1/500 s"
    };

    private ImageView previewView;
    private TextView status;
    private Button flashButton;
    private Button shutterButton;
    private Button filmButton;
    private Button adjustButton;
    private Button shutterSpeedButton;
    private Button importModeButton;
    private int importMode = IMPORT_MODE_NORMAL;

    private CameraManager cameraManager;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private CaptureRequest.Builder previewBuilder;
    private ImageReader jpegReader;
    private ImageReader yuvReader;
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
    private Size previewSize;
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
    private final AtomicBoolean previewFrameBusy = new AtomicBoolean(false);
    private final ExecutorService processingExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService previewExecutor = Executors.newSingleThreadExecutor();

    private List<FilmStock> filmStocks = new ArrayList<>();
    private volatile FilmStock selectedFilm;
    private volatile PreviewConfig previewConfig;
    private volatile Bitmap lastPreviewBitmap;
    private FilmLook previewLook;
    private PreviewConfig activePreviewConfig;
    private int previewLookWidth = 0;
    private int previewLookHeight = 0;

    private static final class PreviewConfig {
        final FilmStock film;
        final DevelopSettings settings;
        PreviewConfig(FilmStock film, DevelopSettings settings) {
            this.film = film;
            this.settings = settings;
        }
    }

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
        importMode = getSharedPreferences("camera_controls", MODE_PRIVATE)
                .getInt("import_mode", IMPORT_MODE_NORMAL);
        if (importMode != IMPORT_MODE_HIGH_RES) importMode = IMPORT_MODE_NORMAL;
        refreshPreviewConfig();
        orientationListener = new OrientationEventListener(this) {
            @Override public void onOrientationChanged(int orientation) {
                if (orientation == ORIENTATION_UNKNOWN) return;
                int rounded;
                if (orientation >= 315 || orientation < 45) rounded = 0;
                else if (orientation < 135) rounded = 90;
                else if (orientation < 225) rounded = 180;
                else rounded = 270;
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
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xff080808);

        previewView = new ImageView(this);
        previewView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        previewView.setBackgroundColor(0xff080808);
        root.addView(previewView, new FrameLayout.LayoutParams(-1, -1));

        TextView previewBadge = new TextView(this);
        previewBadge.setText("LIVE FILM PREVIEW  •  APPROXIMATE");
        previewBadge.setTextColor(0xffffffff);
        previewBadge.setTextSize(10);
        previewBadge.setPadding(12, 6, 12, 6);
        previewBadge.setBackgroundColor(0x77000000);
        FrameLayout.LayoutParams badgeParams = new FrameLayout.LayoutParams(
                -2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        badgeParams.topMargin = (int) (18 * getResources().getDisplayMetrics().density);
        root.addView(previewBadge, badgeParams);

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(12, 8, 12, 18);
        controls.setBackgroundColor(0xb8000000);

        status = new TextView(this);
        status.setText("DARKROOM PHONE  •  LIVE FILM PREVIEW");
        status.setTextColor(0xffffffff);
        status.setTextSize(11);
        status.setGravity(Gravity.CENTER);
        controls.addView(status, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout options = new LinearLayout(this);
        options.setGravity(Gravity.CENTER);
        filmButton = makeButton("Film: " + selectedFilm.name);
        filmButton.setOnClickListener(v -> chooseFilm());
        options.addView(filmButton, weightedButton());
        adjustButton = makeButton("Adjust");
        adjustButton.setOnClickListener(v -> showFilmSettings());
        options.addView(adjustButton, weightedButton());
        shutterSpeedButton = makeButton(shutterSpeedLabel());
        shutterSpeedButton.setOnClickListener(v -> chooseMinimumShutter());
        options.addView(shutterSpeedButton, weightedButton());
        controls.addView(options);

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER);
        flashButton = makeButton("Flash off");
        flashButton.setOnClickListener(v -> {
            flashEnabled = !flashEnabled;
            flashButton.setText(flashEnabled ? "Flash on" : "Flash off");
        });
        row.addView(flashButton, weightedButton());

        shutterButton = makeButton("●");
        shutterButton.setTextSize(30);
        shutterButton.setOnClickListener(v -> capturePhoto());
        row.addView(shutterButton, weightedButton());

        Button switchCamera = makeButton("Flip");
        switchCamera.setOnClickListener(v -> {
            if (captureBusy.get()) return;
            frontCamera = !frontCamera;
            closeCamera();
            if (previewView.isAttachedToWindow()) openCamera();
        });
        row.addView(switchCamera, weightedButton());

        Button photosButton = makeButton("Photos");
        photosButton.setOnClickListener(v ->
                startActivity(new android.content.Intent(this, GalleryActivity.class)));
        row.addView(photosButton, weightedButton());

        importModeButton = makeButton(importModeLabel());
        importModeButton.setOnClickListener(v -> chooseImportMode());
        row.addView(importModeButton, weightedButton());
        controls.addView(row);

        FrameLayout.LayoutParams controlsParams = new FrameLayout.LayoutParams(
                -1, -2, Gravity.BOTTOM);
        root.addView(controls, controlsParams);
        setContentView(root);
        updateShutterSpeedButton();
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
            names[i] = film.name + (film.description.isEmpty() ? "" : "\n" + film.description);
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
                        refreshPreviewConfig();
                        showStatus("Live preview: " + film.name);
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
                    setPreviewConfig(film, working[0]);
                }
                @Override public void onStartTrackingTouch(SeekBar bar) { }
                @Override public void onStopTrackingTouch(SeekBar bar) { }
            });
            content.addView(seek, new LinearLayout.LayoutParams(-1, -2));
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        TextView hint = new TextView(this);
        hint.setText("Changes update the live preview. Save to keep them for this film. Reset restores this film's profile defaults.");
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
                    refreshPreviewConfig();
                    showStatus("Saved adjustments for " + film.name);
                    dialog.dismiss();
                } catch (RuntimeException e) {
                    showStatus("Could not save adjustments: " + e.getMessage());
                }
            });
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
                refreshPreviewConfig();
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
                    setPreviewConfig(film, working[0]);
                    showStatus("Reset " + film.name + " to its profile defaults");
                } catch (RuntimeException e) {
                    showStatus("Could not reset film settings: " + e.getMessage());
                }
            });
        });
        dialog.setOnCancelListener(d -> refreshPreviewConfig());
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

    private void refreshPreviewConfig() {
        FilmStock film = selectedFilm == null
                ? new FilmStock("neutral", "Neutral", "No film look") : selectedFilm;
        setPreviewConfig(film, Prefs.settings(getApplicationContext(), film));
    }

    private void setPreviewConfig(FilmStock film, DevelopSettings settings) {
        previewConfig = new PreviewConfig(film, copySettings(settings));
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
        if (previewView != null && previewView.isAttachedToWindow()
                && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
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
        previewExecutor.shutdown();
        Bitmap previous = lastPreviewBitmap;
        lastPreviewBitmap = null;
        if (previous != null && !previous.isRecycled()) previous.recycle();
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
            previewSize = chooseYuvPreviewSize(map.getOutputSizes(ImageFormat.YUV_420_888));
            Size[] jpegSizes = map.getOutputSizes(ImageFormat.JPEG);
            Size jpegSize = choosePhotoSize(jpegSizes);

            if (jpegReader != null) jpegReader.close();
            if (yuvReader != null) yuvReader.close();
            jpegReader = ImageReader.newInstance(jpegSize.getWidth(), jpegSize.getHeight(),
                    ImageFormat.JPEG, 2);
            yuvReader = ImageReader.newInstance(previewSize.getWidth(), previewSize.getHeight(),
                    ImageFormat.YUV_420_888, 3);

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

            yuvReader.setOnImageAvailableListener(this::onPreviewImageAvailable, cameraHandler);
            lastAutoExposureNs = 0;
            lastAutoSensitivity = 0;

            opening = true;
            cameraManager.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice device) {
                    opening = false;
                    camera = device;
                    createPreviewSession();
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

    private Size chooseYuvPreviewSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return new Size(640, 480);
        Size best = sizes[0];
        double bestScore = Double.MAX_VALUE;
        double targetRatio = 4.0 / 3.0;
        for (Size s : sizes) {
            double ratio = s.getWidth() / (double) s.getHeight();
            double score = Math.abs(ratio - targetRatio) * 1000.0
                    + Math.abs((long) s.getWidth() * s.getHeight() - 640L * 480L) / 1000.0;
            if (score < bestScore && s.getWidth() <= 1280 && s.getHeight() <= 960) {
                best = s;
                bestScore = score;
            }
        }
        return best;
    }

    private Size choosePhotoSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return new Size(1920, 1080);
        Size best = sizes[0];
        for (Size s : sizes) {
            if ((long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight()) best = s;
        }
        return best;
    }

    private String findCameraId(boolean wantFront) throws CameraAccessException {
        for (String id : cameraManager.getCameraIdList()) {
            Integer facing = cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (wantFront && facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) return id;
            if (!wantFront && facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) return id;
        }
        return null;
    }

    private void createPreviewSession() {
        if (camera == null || yuvReader == null || jpegReader == null) return;
        try {
            previewBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            previewBuilder.addTarget(yuvReader.getSurface());
            previewBuilder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            previewBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            previewBuilder.set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            List<Surface> outputs = new ArrayList<>();
            outputs.add(yuvReader.getSurface());
            outputs.add(jpegReader.getSurface());
            if (rawReader != null) outputs.add(rawReader.getSurface());
            camera.createCaptureSession(outputs,
                    new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession configured) {
                    if (camera == null) { configured.close(); return; }
                    session = configured;
                    try {
                        session.setRepeatingRequest(previewBuilder.build(), new CameraCaptureSession.CaptureCallback() {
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
                        showStatus("Live preview  •  " + selectedFilm.name);
                    } catch (CameraAccessException e) {
                        showStatus("Preview error: " + e.getMessage());
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession failed) {
                    failed.close();
                    if (rawReader != null) {
                        showStatus("RAW stream configuration rejected; retrying JPEG camera mode…");
                        rawReader.close();
                        rawReader = null;
                        rawEnabled = false;
                        createPreviewSession();
                    } else {
                        showStatus("Preview configuration failed; this camera may not support the live film stream");
                    }
                }
            }, cameraHandler);
        } catch (Exception e) {
            if (rawReader != null) {
                showStatus("RAW stream setup failed; retrying JPEG camera mode…");
                rawReader.close();
                rawReader = null;
                rawEnabled = false;
                createPreviewSession();
            } else {
                showStatus("Preview setup failed: " + e.getMessage());
            }
        }
    }

    private void onPreviewImageAvailable(ImageReader reader) {
        Image image = null;
        if (!previewFrameBusy.compareAndSet(false, true)) {
            image = reader.acquireLatestImage();
            if (image != null) image.close();
            return;
        }
        try {
            image = reader.acquireLatestImage();
            if (image == null) {
                previewFrameBusy.set(false);
                return;
            }
            Rect crop = image.getCropRect();
            int width = crop.width();
            int height = crop.height();
            int[] rgb = convertYuvToRgb(image);
            image.close();
            image = null;
            final PreviewConfig config = previewConfig;
            final int frameWidth = width;
            final int frameHeight = height;
            previewExecutor.execute(() -> renderFilmPreview(rgb, frameWidth, frameHeight, config));
        } catch (Exception e) {
            if (image != null) image.close();
            previewFrameBusy.set(false);
        }
    }

    private int[] convertYuvToRgb(Image image) {
        Rect crop = image.getCropRect();
        int width = crop.width();
        int height = crop.height();
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yBuffer = planes[0].getBuffer();
        ByteBuffer uBuffer = planes[1].getBuffer();
        ByteBuffer vBuffer = planes[2].getBuffer();
        int yBase = yBuffer.position();
        int uBase = uBuffer.position();
        int vBase = vBuffer.position();
        int yRow = planes[0].getRowStride();
        int uRow = planes[1].getRowStride();
        int vRow = planes[2].getRowStride();
        int yPixel = planes[0].getPixelStride();
        int uPixel = planes[1].getPixelStride();
        int vPixel = planes[2].getPixelStride();
        int[] rgb = new int[width * height];
        for (int row = 0; row < height; row++) {
            int sourceY = crop.top + row;
            int yIndex = yBase + sourceY * yRow + crop.left * yPixel;
            int uIndex = uBase + (sourceY >> 1) * uRow + (crop.left >> 1) * uPixel;
            int vIndex = vBase + (sourceY >> 1) * vRow + (crop.left >> 1) * vPixel;
            for (int col = 0; col < width; col++) {
                int yy = yBuffer.get(yIndex + col * yPixel) & 0xff;
                int uu = (uBuffer.get(uIndex + (col >> 1) * uPixel) & 0xff) - 128;
                int vv = (vBuffer.get(vIndex + (col >> 1) * vPixel) & 0xff) - 128;
                int c = Math.max(0, yy - 16);
                int r = (298 * c + 409 * vv + 128) >> 8;
                int g = (298 * c - 100 * uu - 208 * vv + 128) >> 8;
                int b = (298 * c + 516 * uu + 128) >> 8;
                r = Math.max(0, Math.min(255, r));
                g = Math.max(0, Math.min(255, g));
                b = Math.max(0, Math.min(255, b));
                rgb[row * width + col] = 0xff000000 | (r << 16) | (g << 8) | b;
            }
        }
        return rgb;
    }

    private void renderFilmPreview(int[] rgb, int width, int height, PreviewConfig config) {
        try {
            if (config == null || config.film == null) return;
            if (previewLook == null || activePreviewConfig != config
                    || previewLookWidth != width || previewLookHeight != height) {
                previewLook = new FilmLook(config.film, config.settings, 12345, width, height);
                activePreviewConfig = config;
                previewLookWidth = width;
                previewLookHeight = height;
            }
            if (previewLook.wantsGlow()) previewLook.setGlow(rgb, width, height);
            int[] developed = new int[rgb.length];
            previewLook.process(rgb, width, height, 0, height, developed, 0);

            int rotation = previewRotation();
            Matrix matrix = new Matrix();
            if (rotation != 0) matrix.postRotate(rotation);
            if (frontCamera) matrix.postScale(-1f, 1f, width / 2f, height / 2f);
            Bitmap source = Bitmap.createBitmap(developed, width, height, Bitmap.Config.ARGB_8888);
            Bitmap display = rotation == 0 && !frontCamera
                    ? source : Bitmap.createBitmap(source, 0, 0, width, height, matrix, true);
            if (display != source) source.recycle();

            if (cameraActive) {
                runOnUiThread(() -> {
                    if (!cameraActive || previewView == null || display.isRecycled()) {
                        display.recycle();
                        return;
                    }
                    Bitmap old = lastPreviewBitmap;
                    lastPreviewBitmap = display;
                    previewView.setImageBitmap(display);
                    if (old != null && old != display && !old.isRecycled()) old.recycle();
                });
            } else if (!display.isRecycled()) {
                display.recycle();
            }
        } catch (OutOfMemoryError | RuntimeException e) {
            showStatus("Live film preview paused: " + e.getMessage());
        } finally {
            previewFrameBusy.set(false);
        }
    }

    private int previewRotation() {
        if (frontCamera) return (sensorOrientation + deviceOrientation) % 360;
        return (sensorOrientation - deviceOrientation + 360) % 360;
    }

    private String importModeLabel() {
        return importMode == IMPORT_MODE_HIGH_RES ? "High Res Mode" : "Normal Mode";
    }

    private void chooseImportMode() {
        if (captureBusy.get()) return;
        String[] modes = {"Normal — DNG / RAW", "High Res — 200 MP JPEG to 50 MP"};
        new AlertDialog.Builder(this)
                .setTitle("Import mode")
                .setSingleChoiceItems(modes, importMode, (dialog, which) -> {
                    importMode = which == IMPORT_MODE_HIGH_RES ? IMPORT_MODE_HIGH_RES : IMPORT_MODE_NORMAL;
                    getSharedPreferences("camera_controls", MODE_PRIVATE).edit()
                            .putInt("import_mode", importMode).apply();
                    if (importModeButton != null) importModeButton.setText(importModeLabel());
                    showStatus(importMode == IMPORT_MODE_NORMAL
                            ? "Normal mode: import a DNG / RAW file"
                            : "High Res mode: import a 200 MP JPEG");
                    dialog.dismiss();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void chooseImportPhoto() {
        if (captureBusy.get()) return;
        android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        intent.setType(importMode == IMPORT_MODE_NORMAL ? "image/x-adobe-dng" : "image/jpeg");
        try {
            startActivityForResult(intent, IMPORT_PHOTO_REQUEST);
        } catch (Exception e) {
            showStatus("Could not open photo picker: " + e.getMessage());
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode,
            android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != IMPORT_PHOTO_REQUEST) return;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            showStatus("Photo import cancelled");
            return;
        }
        importAndDevelop(data.getData());
    }

    private void importAndDevelop(Uri sourceUri) {
        if (!captureBusy.compareAndSet(false, true)) return;
        refreshShutterState();
        final FilmStock film = selectedFilm == null
                ? new FilmStock("neutral", "Neutral", "No film look") : selectedFilm;
        final DevelopSettings settings = Prefs.settings(getApplicationContext(), film);
        final String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        showStatus(importMode == IMPORT_MODE_NORMAL
                ? "Importing DNG / RAW…"
                : "Importing high-resolution JPEG…");
        try {
            processingExecutor.execute(() -> {
                File importedTemp = null;
                File developedTemp = null;
                try {
                    importedTemp = File.createTempFile("darkroom-import-",
                            importMode == IMPORT_MODE_NORMAL ? ".dng" : ".jpg", getCacheDir());
                    try (InputStream input = getContentResolver().openInputStream(sourceUri);
                         FileOutputStream output = new FileOutputStream(importedTemp)) {
                        if (input == null) throw new IOException("Cannot read selected photo");
                        byte[] buffer = new byte[128 * 1024];
                        int count;
                        while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                        output.flush();
                    }
                    if (importedTemp.length() <= 0) throw new IOException("Selected photo is empty");

                    File developmentSource = importedTemp;
                    if (importMode == IMPORT_MODE_NORMAL) {
                        File decodedRaw = File.createTempFile("darkroom-import-raw-decoded-", ".jpg", getCacheDir());
                        try {
                            showStatus("Developing…  •  demosaicing DNG with LibRaw");
                            RawDngDecoder.decodeToJpeg(importedTemp, decodedRaw);
                            developmentSource = decodedRaw;
                        } catch (Exception e) {
                            decodedRaw.delete();
                            throw e;
                        }
                    }
                    developedTemp = File.createTempFile("darkroom-import-developed-", ".jpg", getCacheDir());
                    File scratch = new File(getCacheDir(), "darkroom-work");
                    final File sourceForDevelopment = developmentSource;
                    showStatus("Developing…");
                    Pipeline.process(getApplicationContext(), sourceForDevelopment, developedTemp, scratch,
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
                    finishCapture(importMode == IMPORT_MODE_NORMAL
                            ? "DNG developed  •  " + film.name
                            : "High-resolution JPEG developed at approximately 50 MP  •  " + film.name);
                } catch (Exception e) {
                    if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                    finishCapture("Import/development failed — photo not saved: " + e.getMessage());
                } finally {
                    if (importedTemp != null && importedTemp.exists()) importedTemp.delete();
                    if (developedTemp != null && developedTemp.exists()) developedTemp.delete();
                    // The decoded RAW intermediate is also temporary; remove any remaining import decode.
                    File[] leftovers = getCacheDir().listFiles((dir, name) -> name.startsWith("darkroom-import-raw-decoded-"));
                    if (leftovers != null) for (File file : leftovers) file.delete();
                }
            });
        } catch (RuntimeException e) {
            finishCapture("Could not start photo import: " + e.getMessage());
        }
    }

    private void capturePhoto() {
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
                    try {
                        if (previewBuilder != null && session != null) {
                            previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER,
                                    CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                            session.setRepeatingRequest(previewBuilder.build(), new CameraCaptureSession.CaptureCallback() {
                                @Override public void onCaptureCompleted(CameraCaptureSession ps,
                                        CaptureRequest previewRequest, TotalCaptureResult previewResult) {
                                    Long exposure = previewResult.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                                    Integer sensitivity = previewResult.get(CaptureResult.SENSOR_SENSITIVITY);
                                    if (exposure != null && exposure > 0 && sensitivity != null && sensitivity > 0) {
                                        lastAutoExposureNs = exposure;
                                        lastAutoSensitivity = sensitivity;
                                    }
                                }
                            }, cameraHandler);
                        }
                    } catch (CameraAccessException ignored) { }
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
        final String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        showStatus("Writing DNG and developing " + film.name + "…");
        try {
            processingExecutor.execute(() -> {
                File dngTemp = null;
                File decodedJpeg = null;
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

                    decodedJpeg = File.createTempFile("darkroom-libraw-", ".jpg", getCacheDir());
                    showStatus("Demosaicing RAW with LibRaw…");
                    RawDngDecoder.decodeToJpeg(dngTemp, decodedJpeg);

                    developedTemp = File.createTempFile("darkroom-developed-", ".jpg", getCacheDir());
                    File scratch = new File(getCacheDir(), "darkroom-work");
                    Pipeline.process(getApplicationContext(), decodedJpeg, developedTemp, scratch,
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
                    finishCapture("Saved RAW-developed photo  •  " + film.name + captureNote);
                } catch (Exception | LinkageError | OutOfMemoryError e) {
                    captureJpegFallback("RAW development failed: " + e.getMessage());
                } finally {
                    try { rawImage.close(); } catch (Exception ignored) { }
                    releaseRetainedRawReader();
                    if (dngTemp != null && dngTemp.exists()) dngTemp.delete();
                    if (decodedJpeg != null && decodedJpeg.exists()) decodedJpeg.delete();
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
        if (frontCamera) return (sensorOrientation + deviceOrientation) % 360;
        return (sensorOrientation - deviceOrientation + 360) % 360;
    }

    private void enqueueFilmDevelopment(byte[] jpegBytes) {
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
        ContentResolver resolver = getContentResolver();
        String safeFilmId = film.id.replaceAll("[^A-Za-z0-9_-]", "");
        String fileName = "DRK_" + stamp + "_" + safeFilmId + ".jpg";
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
        values.put(MediaStore.Images.Media.TITLE, fileName);
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");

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
        if (camera != null) { camera.close(); camera = null; }
        if (jpegReader != null) { jpegReader.close(); jpegReader = null; }
        if (yuvReader != null) { yuvReader.close(); yuvReader = null; }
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
                if (previewView != null && previewView.isAttachedToWindow()) openCamera();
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
}
