package com.example.redmirawinspector;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.GradientDrawable;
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
import org.darkroom.FilmCatalog;
import org.darkroom.FilmStock;
import org.darkroom.Pipeline;
import org.darkroom.Prefs;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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

    private CameraManager cameraManager;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader rawReader;
    private ImageReader retainedRawReader;
    private final Object rawCaptureLock = new Object();
    private Image pendingRawImage;
    private TotalCaptureResult pendingRawResult;
    private boolean rawDevelopmentStarted = false;
    private int rawCaptureOrientation = 0;
    private volatile boolean rawEnabled = false;
    private final AtomicBoolean rawFailureStarted = new AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicLong captureGeneration =
            new java.util.concurrent.atomic.AtomicLong();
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
        Diagnostics.log(this, "APP START | package=" + getPackageName()
                + " | device=" + Build.MANUFACTURER + " " + Build.MODEL + " | Android="
                + Build.VERSION.RELEASE + " SDK=" + Build.VERSION.SDK_INT);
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
        root.setBackgroundColor(0xff171713);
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
        int density = (int) getResources().getDisplayMetrics().density;
        controls.setPadding(16 * density, 12 * density, 16 * density, 16 * density);
        controls.setBackgroundColor(0xffd9cdb5);
        status = new TextView(this);
        status.setText("FILM  /  " + (selectedFilm == null ? "Neutral" : selectedFilm.name));
        status.setTextColor(0xff514638);
        status.setTextSize(10);
        status.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        status.setLetterSpacing(0.16f);
        status.setGravity(Gravity.CENTER);
        status.setPadding(4 * density, 2 * density, 4 * density, 12 * density);
        controls.addView(status, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER);
        LinearLayout leftControls = new LinearLayout(this);
        leftControls.setOrientation(LinearLayout.VERTICAL);
        leftControls.setGravity(Gravity.CENTER);
        int galleryHeight = 68 * density;
        filmButton = makeButton(selectedFilm == null ? "Neutral" : selectedFilm.name);
        filmButton.setTextColor(0xfff1e7d2);
        filmButton.setTextSize(11);
        filmButton.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        filmButton.setLetterSpacing(0.04f);
        filmButton.setMaxLines(1);
        filmButton.setEllipsize(android.text.TextUtils.TruncateAt.END);
        filmButton.setBackground(retroPanel(0xff405044, 0xff29372f, 9, 1));
        filmButton.setElevation(0);
        filmButton.setOnClickListener(v -> chooseFilm());
        filmButton.setOnLongClickListener(v -> {
            showSettingsMenu();
            return true;
        });
        filmButton.setContentDescription("Selected film. Tap to change film; long-press for settings.");
        leftControls.addView(filmButton, new LinearLayout.LayoutParams(-1, galleryHeight));
        row.addView(leftControls, new LinearLayout.LayoutParams(0, galleryHeight, 1.15f));
        shutterButton = makeButton("●");
        shutterButton.setTextSize(27);
        shutterButton.setTextColor(0xfffff1dc);
        shutterButton.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
        shutterButton.setBackground(retroShutter());
        shutterButton.setElevation(0);
        shutterButton.setMinHeight(galleryHeight);
        shutterButton.setOnClickListener(v -> capturePhoto());
        LinearLayout.LayoutParams shutterParams = new LinearLayout.LayoutParams(galleryHeight, galleryHeight);
        shutterParams.setMargins(12 * density, 0, 12 * density, 0);
        row.addView(shutterButton, shutterParams);
        galleryButton = new ImageView(this);
        galleryButton.setBackground(retroPanel(0xff76634d, 0xff514638, 9, 2));
        galleryButton.setPadding(2 * density, 2 * density, 2 * density, 2 * density);
        galleryButton.setScaleType(ImageView.ScaleType.FIT_CENTER);
        galleryButton.setContentDescription("Open latest photo in gallery");
        galleryButton.setOnClickListener(v -> openGalleryChooser());
        row.addView(galleryButton, new LinearLayout.LayoutParams(0, galleryHeight, 1.15f));
        controls.addView(row);
        root.addView(controls, new LinearLayout.LayoutParams(-1, -2));
        setContentView(root);
        refreshGalleryThumbnail();
        updateShutterSpeedButton();
    }

    private void showSettingsMenu() {
        if (captureBusy.get()) return;
        String[] options = {"Adjust", "Shutter"};
        TextView title = new TextView(this);
        title.setText("Settings");
        title.setTextColor(0xff202020);
        title.setTextSize(20);
        title.setPadding(24, 20, 24, 12);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setCustomTitle(title)
                .setItems(options, (ignored, which) -> {
                    if (which == 0) showFilmSettings();
                    else if (which == 1) chooseMinimumShutter();
                }).create();
        title.setOnLongClickListener(v -> {
            dialog.dismiss();
            showDiagnostics();
            return true;
        });
        dialog.show();
    }

    /** Hidden diagnostics: open by long-pressing the Settings dialog title. */
    private void showDiagnostics() {
        Diagnostics.log(this, "DIAGNOSTICS VIEW OPENED");
        TextView content = new TextView(this);
        content.setText(Diagnostics.read(this));
        content.setTextColor(0xff202020);
        content.setTextSize(11);
        content.setTypeface(android.graphics.Typeface.MONOSPACE);
        content.setTextIsSelectable(true);
        content.setPadding(18, 12, 18, 12);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Diagnostics")
                .setView(scroll)
                .setPositiveButton("Copy log", (d, which) -> {
                    ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText("Darkroom Phone diagnostics",
                                Diagnostics.read(this)));
                        showStatus("Diagnostics copied to clipboard");
                    }
                })
                .setNeutralButton("Share log", (d, which) -> {
                    android.content.Intent share = new android.content.Intent(android.content.Intent.ACTION_SEND);
                    share.setType("text/plain");
                    share.putExtra(android.content.Intent.EXTRA_SUBJECT, "Darkroom Phone diagnostics");
                    share.putExtra(android.content.Intent.EXTRA_TEXT, Diagnostics.read(this));
                    startActivity(android.content.Intent.createChooser(share, "Share diagnostics"));
                })
                .setNegativeButton("Close", null)
                .create();
        dialog.show();
        dialog.getWindow().setLayout(
                (int) (getResources().getDisplayMetrics().widthPixels * 0.94f),
                (int) (getResources().getDisplayMetrics().heightPixels * 0.78f));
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

        android.content.SharedPreferences prefs =
                getSharedPreferences("camera_controls", MODE_PRIVATE);
        String savedPackage = prefs.getString("gallery_package", null);
        if (savedPackage != null) {
            try {
                intent.setPackage(savedPackage);
                startActivity(intent);
                return;
            } catch (Exception e) {
                // The selected gallery may have been removed or disabled.
                prefs.edit().remove("gallery_package").apply();
                intent.setPackage(null);
            }
        }

        List<android.content.pm.ResolveInfo> handlers =
                getPackageManager().queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY);
        if (handlers == null || handlers.isEmpty()) {
            showStatus("No gallery app is available");
            return;
        }
        final List<android.content.pm.ResolveInfo> choices = handlers;
        CharSequence[] labels = new CharSequence[choices.size()];
        for (int i = 0; i < choices.size(); i++) {
            labels[i] = choices.get(i).loadLabel(getPackageManager());
        }
        new AlertDialog.Builder(this)
                .setTitle("Choose gallery")
                .setItems(labels, (dialog, which) -> {
                    String packageName = choices.get(which).activityInfo.packageName;
                    prefs.edit().putString("gallery_package", packageName).apply();
                    try {
                        intent.setPackage(packageName);
                        startActivity(intent);
                    } catch (Exception e) {
                        prefs.edit().remove("gallery_package").apply();
                        showStatus("Could not open gallery: " + e.getMessage());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void refreshGalleryThumbnail() {
        refreshGalleryThumbnail(findLatestDevelopedPhoto());
    }

    private void refreshGalleryThumbnail(Uri photoUri) {
        if (galleryButton == null) return;
        galleryButton.setImageDrawable(null);
        galleryButton.setBackground(retroPanel(0xff76634d, 0xff514638, 9, 2));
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
        String[] projection = {MediaStore.Images.Media._ID};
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
                while (cursor.moveToNext()) {
                    long id = cursor.getLong(idColumn);
                    return Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, Long.toString(id));
                }
            }
        } catch (Exception e) {
            showStatus("Could not find saved photos: " + e.getMessage());
        }
        return null;
    }


    private GradientDrawable retroPanel(int fill, int stroke, int radiusDp, int strokeDp) {
        float density = getResources().getDisplayMetrics().density;
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(radiusDp * density);
        drawable.setStroke(Math.max(1, (int) (strokeDp * density)), stroke);
        return drawable;
    }

    private GradientDrawable retroShutter() {
        float density = getResources().getDisplayMetrics().density;
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.OVAL);
        drawable.setColor(0xffb45f45);
        drawable.setStroke(Math.max(2, (int) (3 * density)), 0xfff1e5ce);
        return drawable;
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
                        filmButton.setText(film.name);
                        showSelectedFilmStatus();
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
            Size[] rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR);
            rawEnabled = !frontCamera && rawSizes != null && rawSizes.length > 0;
            if (!rawEnabled) {
                showStatus("This camera does not provide RAW_SENSOR capture");
                return;
            }
            Size rawSize = choosePhotoSize(rawSizes);
            Size sensorArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
            Diagnostics.log(this, "CAMERA CONFIGURED | id=" + cameraId
                    + " facing=" + (frontCamera ? "front" : "rear")
                    + " rawStream=" + rawSize.getWidth() + "x" + rawSize.getHeight()
                    + " sensorPixelArray=" + (sensorArray == null ? "unknown" : sensorArray.getWidth() + "x" + sensorArray.getHeight())
                    + " manualSensor=" + manualSensorSupported);
            Size[] previewSizes = map.getOutputSizes(SurfaceTexture.class);
            previewSize = choosePreviewSize(previewSizes, rawSize);
            updatePreviewAspect();

            if (rawReader != null) rawReader.close();
            rawReader = ImageReader.newInstance(rawSize.getWidth(), rawSize.getHeight(),
                    ImageFormat.RAW_SENSOR, 2);
            rawReader.setOnImageAvailableListener(this::onRawImageAvailable, cameraHandler);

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
            Diagnostics.log(this, "CAMERA OPEN FAILED", e);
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
        if (camera == null || rawReader == null || previewView == null || !previewView.isAvailable()) return;
        try {
            SurfaceTexture texture = previewView.getSurfaceTexture();
            if (texture == null) return;
            if (previewSize == null) previewSize = new Size(1280, 720);
            texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            if (previewSurface != null) previewSurface.release();
            previewSurface = new Surface(texture);
            List<Surface> outputs = new ArrayList<>();
            outputs.add(previewSurface);
            outputs.add(rawReader.getSurface());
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
                        showSelectedFilmStatus();
                    } catch (Exception e) {
                        showStatus("Preview could not start: " + e.getMessage());
                    }
                }

                @Override public void onConfigureFailed(CameraCaptureSession failed) {
                    failed.close();
                    showStatus("RAW capture session configuration failed");
                }
            }, cameraHandler);
        } catch (Exception e) {
            showStatus("RAW camera session setup failed: " + e.getMessage());
        }
    }

    private void capturePhoto() {
        if (camera == null || session == null || rawReader == null || !rawEnabled || frontCamera) {
            showStatus("RAW camera is not ready");
            return;
        }
        if (!captureBusy.compareAndSet(false, true)) return;
        final long captureId = captureGeneration.incrementAndGet();
        Diagnostics.log(this, "CAPTURE START | id=" + captureId + " cameraId=" + cameraId
                + " rawSize=" + (rawReader == null ? "none" : rawReader.getWidth() + "x" + rawReader.getHeight())
                + " orientation=" + rawCaptureOrientation + " film=" + (selectedFilm == null ? "neutral" : selectedFilm.id));
        cameraCapturePending = true;
        manualShutterIsoCapped = false;
        flashOverrodeMinShutter = false;
        refreshShutterState();
        try {
            CaptureRequest.Builder still = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            rawCaptureOrientation = jpegOrientation();
            rawFailureStarted.set(false);
            synchronized (rawCaptureLock) {
                rawDevelopmentStarted = false;
                pendingRawResult = null;
                if (pendingRawImage != null) { pendingRawImage.close(); pendingRawImage = null; }
            }
            still.addTarget(rawReader.getSurface());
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
                    if (captureGeneration.get() != captureId || !captureBusy.get()) return;
                    Long exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                    Diagnostics.log(CameraActivity.this, "CAPTURE RESULT | id=" + captureId
                            + " sensorTimestamp=" + result.get(CaptureResult.SENSOR_TIMESTAMP)
                            + " exposureNs=" + exposure + " iso=" + result.get(CaptureResult.SENSOR_SENSITIVITY));
                    // Keep the auto-metered preview values as the baseline for the next
                    // shot. A still result may contain a manually capped exposure (minimum
                    // shutter mode); feeding that back into the auto baseline would make
                    // subsequent shots inherit the previous shot's exposure.
                    synchronized (rawCaptureLock) { pendingRawResult = result; }
                    tryStartRawDevelopment();
                    cameraHandler.postDelayed(() -> {
                        boolean waiting;
                        synchronized (rawCaptureLock) { waiting = !rawDevelopmentStarted; }
                        if (captureGeneration.get() == captureId && captureBusy.get() && waiting) {
                            failRawCapture("Timed out waiting for the RAW image");
                        }
                    }, 30000);
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest request,
                        android.hardware.camera2.CaptureFailure failure) {
                    if (captureGeneration.get() != captureId || !captureBusy.get()) return;
                    Diagnostics.log(CameraActivity.this, "CAPTURE FAILURE | id=" + captureId + " reason=" + failure.getReason());
                    failRawCapture("RAW capture failed (reason " + failure.getReason() + ")");
                }
            }, cameraHandler);
            // Keep the selected film label visible while the camera captures RAW.
        } catch (CameraAccessException | IllegalArgumentException e) {
            failRawCapture("RAW capture request failed: " + e.getMessage());
        }
    }

    private void onRawImageAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireNextImage();
            if (image != null) {
                android.media.Image.Plane[] planes = image.getPlanes();
                String planeInfo = planes == null ? "none" : "count=" + planes.length
                        + (planes.length > 0 ? " rowStride=" + planes[0].getRowStride()
                        + " pixelStride=" + planes[0].getPixelStride()
                        + " bufferRemaining=" + planes[0].getBuffer().remaining() : "");
                Diagnostics.log(this, "RAW IMAGE RECEIVED | size=" + image.getWidth() + "x" + image.getHeight()
                        + " format=" + image.getFormat() + " timestamp=" + image.getTimestamp() + " " + planeInfo);
            }
            if (image == null) {
                failRawCapture("No RAW image was returned");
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
            failRawCapture("RAW image acquisition failed: " + e.getMessage());
        } finally {
            if (image != null) image.close();
        }
    }

    private void tryStartRawDevelopment() {
        Image image;
        TotalCaptureResult result;
        synchronized (rawCaptureLock) {
            if (rawDevelopmentStarted || pendingRawImage == null || pendingRawResult == null) return;
            Long resultTimestamp = pendingRawResult.get(CaptureResult.SENSOR_TIMESTAMP);
            if (resultTimestamp == null || pendingRawImage.getTimestamp() != resultTimestamp) {
                Diagnostics.log(this, "RAW/RESULT TIMESTAMP MISMATCH | image=" + pendingRawImage.getTimestamp()
                        + " result=" + resultTimestamp + " — dropping unmatched RAW frame");
                pendingRawImage.close();
                pendingRawImage = null;
                return;
            }
            rawDevelopmentStarted = true;
            image = pendingRawImage;
            result = pendingRawResult;
            pendingRawImage = null;
            pendingRawResult = null;
        }
        cameraCapturePending = false;
        enqueueRawFilmDevelopment(image, result, characteristics, rawCaptureOrientation);
    }

    private void failRawCapture(String reason) {
        if (!rawFailureStarted.compareAndSet(false, true)) return;
        Diagnostics.log(this, "CAPTURE/DEVELOPMENT FAILURE | " + reason);
        cameraCapturePending = false;
        Image stale = null;
        synchronized (rawCaptureLock) {
            rawDevelopmentStarted = true;
            stale = pendingRawImage;
            pendingRawImage = null;
            pendingRawResult = null;
        }
        if (stale != null) stale.close();
        finishCapture(reason + " — no second capture was taken");
    }

    private void enqueueRawFilmDevelopment(Image rawImage, TotalCaptureResult result,
            CameraCharacteristics captureCharacteristics, int captureOrientation) {
        final FilmStock film = selectedFilm == null
                ? new FilmStock("neutral", "Neutral", "No film look") : selectedFilm;
        final DevelopSettings settings = Prefs.settings(getApplicationContext(), film);
        final String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        showDevelopingProgress(0);
        Diagnostics.log(this, "RAW DEVELOPMENT QUEUED | image=" + rawImage.getWidth() + "x" + rawImage.getHeight()
                + " timestamp=" + rawImage.getTimestamp() + " resultTimestamp=" + result.get(CaptureResult.SENSOR_TIMESTAMP)
                + " exposureNs=" + result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                + " iso=" + result.get(CaptureResult.SENSOR_SENSITIVITY)
                + " film=" + film.id + " settings=" + settings);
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
                    Size sensorArray = captureCharacteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
                    Diagnostics.log(CameraActivity.this, "DNG WRITTEN | path=" + dngTemp.getAbsolutePath()
                            + " bytes=" + dngTemp.length() + " imageSize=" + rawReaderSizeText()
                            + " sensorPixelArray=" + (sensorArray == null ? "unknown" : sensorArray.getWidth() + "x" + sensorArray.getHeight())
                            + " resultTimestamp=" + result.get(CaptureResult.SENSOR_TIMESTAMP));

                    showDevelopingProgress(0);
                    Diagnostics.log(CameraActivity.this, "LIBRAW DECODE START | dngBytes=" + dngTemp.length());
                    RawDngDecoder.DecodedRgb16 decoded = RawDngDecoder.decodeToRgb16(dngTemp);
                    Diagnostics.log(CameraActivity.this, "LIBRAW DECODE SUCCESS | rgb=" + decoded.width + "x" + decoded.height
                            + " samples=" + decoded.pixels.length + " expectedSamples=" + ((long) decoded.width * decoded.height * 3L));
                    try {
                        developedTemp = File.createTempFile("darkroom-developed-", ".jpg", getCacheDir());
                        File scratch = new File(getCacheDir(), "darkroom-work");
                        Pipeline.processRawRgb16(getApplicationContext(), decoded.pixels,
                                decoded.width, decoded.height, developedTemp, scratch,
                                film, settings, new Pipeline.Progress() {
                            private int lastPercent = -1;
                            @Override public void onStage(String stage, int percent) {
                                if (percent == lastPercent) return;
                                lastPercent = percent;
                                if (percent == 100 || percent % 10 == 0) {
                                    Diagnostics.log(CameraActivity.this, "FILM PIPELINE | " + stage + " " + percent + "%");
                                }
                                showDevelopingProgress(percent);
                            }
                            @Override public boolean isCancelled() { return false; }
                        });
                    } finally {
                        Arrays.fill(decoded.pixels, (short) 0);
                    }

                    publishDevelopedPhoto(developedTemp, stamp, film);
                    String captureNote = flashOverrodeMinShutter
                            ? "  •  flash may override min shutter"
                            : manualShutterIsoCapped ? "  •  ISO limit reached" : "";
                    finishCapture("Saved RAW-developed JPEG • " + film.name + captureNote);
                } catch (Exception | LinkageError | OutOfMemoryError e) {
                    Diagnostics.log(CameraActivity.this, "RAW DEVELOPMENT EXCEPTION", e);
                    failRawCapture("RAW development failed: " + e.getMessage());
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
            failRawCapture("Could not start RAW development: " + e.getMessage());
        }
    }

    private String rawReaderSizeText() {
        ImageReader reader = rawReader;
        return reader == null ? "reader-closed" : reader.getWidth() + "x" + reader.getHeight();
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

    private Uri publishDevelopedPhoto(File developed, String stamp, FilmStock film) throws IOException {
        ContentResolver resolver = getContentResolver();
        String safeFilmId = film.id.replaceAll("[^A-Za-z0-9_-]", "");
        String extension = "jpg";
        String mimeType = "image/jpeg";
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
            runOnUiThread(() -> refreshGalleryThumbnail(uri));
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
            if (message.startsWith("Saved RAW-developed JPEG")) {
                showSelectedFilmStatus();
            } else {
                showStatus(message);
            }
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

    private void showSelectedFilmStatus() {
        String filmName = selectedFilm == null ? "Neutral" : selectedFilm.name;
        showStatus("FILM  /  " + filmName);
    }

    private void showDevelopingProgress(int percent) {
        int safePercent = Math.max(0, Math.min(100, percent));
        showStatus("DEVELOPING  ·  " + safePercent + "%");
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
