package com.example.redmirawinspector;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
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
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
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

    private TextureView preview;
    private TextView status;
    private Button flashButton;
    private Button shutterButton;
    private Button filmButton;
    private CameraManager cameraManager;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private CaptureRequest.Builder previewBuilder;
    private ImageReader imageReader;
    private Surface previewSurface;
    private String cameraId;
    private CameraCharacteristics characteristics;
    private Size previewSize;
    private boolean frontCamera = false;
    private boolean flashEnabled = false;
    private boolean opening = false;
    private int sensorOrientation = 0;

    private final AtomicBoolean captureBusy = new AtomicBoolean(false);
    private final ExecutorService processingExecutor = Executors.newSingleThreadExecutor();
    private List<FilmStock> filmStocks = new ArrayList<>();
    private FilmStock selectedFilm;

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

        preview = new TextureView(this);
        root.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        preview.setSurfaceTextureListener(textureListener);

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(18, 12, 18, 24);
        controls.setBackgroundColor(0x99000000);

        status = new TextView(this);
        status.setText("DARKROOM PHONE  •  CAMERA");
        status.setTextColor(0xffffffff);
        status.setTextSize(12);
        status.setGravity(Gravity.CENTER);
        controls.addView(status, new LinearLayout.LayoutParams(-1, -2));

        filmButton = makeButton("Film: " + selectedFilm.name);
        filmButton.setOnClickListener(v -> chooseFilm());
        controls.addView(filmButton, new LinearLayout.LayoutParams(-1, -2));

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
            if (preview.isAvailable()) openCamera();
        });
        row.addView(switchCamera, weightedButton());
        controls.addView(row);

        Button diagnostics = makeButton("Camera diagnostics");
        diagnostics.setOnClickListener(v ->
                startActivity(new android.content.Intent(this, MainActivity.class)));
        controls.addView(diagnostics, new LinearLayout.LayoutParams(-1, -2));

        FrameLayout.LayoutParams controlsParams = new FrameLayout.LayoutParams(
                -1, -2, Gravity.BOTTOM);
        root.addView(controls, controlsParams);
        setContentView(root);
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
                        showStatus("Film selected: " + film.name);
                    } catch (RuntimeException e) {
                        showStatus("Could not save film choice: " + e.getMessage());
                    }
                    dialog.dismiss();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private Button makeButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        return b;
    }

    private LinearLayout.LayoutParams weightedButton() {
        return new LinearLayout.LayoutParams(0, -2, 1f);
    }

    private final TextureView.SurfaceTextureListener textureListener =
            new TextureView.SurfaceTextureListener() {
        @Override public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
            openCamera();
        }
        @Override public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) { }
        @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) { return true; }
        @Override public void onSurfaceTextureUpdated(SurfaceTexture surface) { }
    };

    @Override protected void onResume() {
        super.onResume();
        startCameraThread();
        if (preview != null && preview.isAvailable()
                && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera();
        }
    }

    @Override protected void onPause() {
        closeCamera();
        stopCameraThread();
        super.onPause();
    }

    @Override protected void onDestroy() {
        processingExecutor.shutdown();
        super.onDestroy();
    }

    private void startCameraThread() {
        if (cameraThread != null) return;
        cameraThread = new HandlerThread("DarkroomCamera");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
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
            StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) throw new CameraAccessException(CameraAccessException.CAMERA_ERROR);
            previewSize = choosePreviewSize(map.getOutputSizes(SurfaceTexture.class));
            Size[] jpegSizes = map.getOutputSizes(ImageFormat.JPEG);
            Size jpegSize = choosePhotoSize(jpegSizes);
            if (imageReader != null) imageReader.close();
            imageReader = ImageReader.newInstance(jpegSize.getWidth(), jpegSize.getHeight(),
                    ImageFormat.JPEG, 2);
            imageReader.setOnImageAvailableListener(reader -> {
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
                    enqueueFilmDevelopment(bytes);
                } catch (Exception e) {
                    finishCapture("Photo capture failed: " + e.getMessage());
                } finally {
                    if (image != null) image.close();
                }
            }, cameraHandler);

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

    private String findCameraId(boolean wantFront) throws CameraAccessException {
        for (String id : cameraManager.getCameraIdList()) {
            Integer facing = cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (wantFront && facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) return id;
            if (!wantFront && facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) return id;
        }
        return null;
    }

    private Size choosePreviewSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return new Size(1280, 960);
        Size best = sizes[0];
        long bestScore = Long.MAX_VALUE;
        for (Size s : sizes) {
            long score = Math.abs((long) s.getWidth() - 1280)
                    + Math.abs((long) s.getHeight() - 960);
            if (score < bestScore && s.getWidth() <= 1920 && s.getHeight() <= 1440) {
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

    private void createPreviewSession() {
        if (camera == null || !preview.isAvailable() || imageReader == null) return;
        try {
            SurfaceTexture texture = preview.getSurfaceTexture();
            texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            previewSurface = new Surface(texture);
            previewBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            previewBuilder.addTarget(previewSurface);
            camera.createCaptureSession(Arrays.asList(previewSurface, imageReader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession configured) {
                    if (camera == null) { configured.close(); return; }
                    session = configured;
                    try {
                        previewBuilder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                        previewBuilder.set(CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                        session.setRepeatingRequest(previewBuilder.build(), null, cameraHandler);
                        showStatus(frontCamera ? "Front camera ready" : "Rear camera ready");
                    } catch (CameraAccessException e) {
                        showStatus("Preview error: " + e.getMessage());
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession failed) {
                    showStatus("Camera preview configuration failed");
                }
            }, cameraHandler);
        } catch (Exception e) {
            showStatus("Preview setup failed: " + e.getMessage());
        }
    }

    private void capturePhoto() {
        if (camera == null || session == null || imageReader == null) {
            showStatus("Camera is not ready");
            return;
        }
        if (!captureBusy.compareAndSet(false, true)) return;
        refreshShutterState();
        try {
            CaptureRequest.Builder still = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            still.addTarget(imageReader.getSurface());
            still.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            still.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            still.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
            still.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation());
            if (flashEnabled && !frontCamera) {
                still.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH);
            } else {
                still.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            }
            session.capture(still.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureCompleted(CameraCaptureSession s,
                        CaptureRequest request, android.hardware.camera2.TotalCaptureResult result) {
                    try {
                        if (previewBuilder != null && session != null) {
                            previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER,
                                    CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                            session.setRepeatingRequest(previewBuilder.build(), null, cameraHandler);
                        }
                    } catch (CameraAccessException ignored) { }
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest request,
                        android.hardware.camera2.CaptureFailure failure) {
                    finishCapture("Camera capture failed");
                }
            }, cameraHandler);
            showStatus("Capturing…");
        } catch (CameraAccessException e) {
            finishCapture("Capture failed: " + e.getMessage());
        }
    }

    private int jpegOrientation() {
        int rotation = getWindowManager().getDefaultDisplay().getRotation();
        int degrees = rotation == Surface.ROTATION_90 ? 90
                : rotation == Surface.ROTATION_180 ? 180
                : rotation == Surface.ROTATION_270 ? 270 : 0;
        Integer facing = characteristics == null ? null
                : characteristics.get(CameraCharacteristics.LENS_FACING);
        if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
            return (sensorOrientation + degrees) % 360;
        }
        return (sensorOrientation - degrees + 360) % 360;
    }

    private void enqueueFilmDevelopment(byte[] jpegBytes) {
        final FilmStock film = selectedFilm == null
                ? new FilmStock("neutral", "Neutral", "No film look") : selectedFilm;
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
                    DevelopSettings settings = Prefs.settings(getApplicationContext(), film);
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
                    finishCapture("Saved developed photo  •  " + film.name);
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
        if (imageReader != null) { imageReader.close(); imageReader = null; }
        if (previewSurface != null) {
            previewSurface.release();
            previewSurface = null;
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
                if (preview != null && preview.isAvailable()) openCamera();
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
