package com.example.redmirawinspector;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.ClipboardManager;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.util.Size;
import android.view.ViewGroup;
import android.widget.*;
import java.io.OutputStream;
import java.lang.reflect.Array;
import java.text.SimpleDateFormat;
import java.util.*;

public class RawCaptureActivity extends Activity {
    private static final int CAMERA_PERMISSION = 52;
    private static final int EXPORT_LOG_REQUEST = 53;
    private String pendingExportText;
    private TextView status;
    private CameraManager manager;
    private HandlerThread thread;
    private Handler handler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private CameraCharacteristics characteristics;
    private TotalCaptureResult result;
    private Image pendingImage;
    private boolean busy = false;
    private boolean experimentalRun = false;
    private boolean experimentSummaryWritten = false;
    private final StringBuilder experimentLog = new StringBuilder();

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        manager = (CameraManager)getSystemService(CAMERA_SERVICE);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24,24,24,24);
        TextView title = new TextView(this);
        title.setText("RAW DNG Capture Test");
        title.setTextSize(22);
        root.addView(title);
        status = new TextView(this);
        status.setText("This test captures the largest standard Camera2 RAW_SENSOR stream advertised by the rear camera. It does not upscale RAW data.");
        ScrollView scroll = new ScrollView(this);
        scroll.addView(status);
        root.addView(scroll, new LinearLayout.LayoutParams(-1,0,1));
        Button capture = new Button(this);
        capture.setText("Capture largest RAW DNG");
        capture.setOnClickListener(v -> beginCapture());
        root.addView(capture);
        Button idealRaw = new Button(this);
        idealRaw.setText("Test EnableIdealRAW (experimental)");
        idealRaw.setOnClickListener(v -> beginCapture(true));
        root.addView(idealRaw);
        Button copy = new Button(this);
        copy.setText("Copy diagnostics");
        copy.setOnClickListener(v -> copyDiagnostics());
        root.addView(copy);
        Button copyExperiment = new Button(this);
        copyExperiment.setText("Copy relevant experiment results");
        copyExperiment.setOnClickListener(v -> copyExperimentResults());
        root.addView(copyExperiment);
        Button export = new Button(this);
        export.setText("Export diagnostics as .txt");
        export.setOnClickListener(v -> exportDiagnostics());
        root.addView(export);
        Button close = new Button(this);
        close.setText("Back to inspector");
        close.setOnClickListener(v -> finish());
        root.addView(close);
        setContentView(root);
    }

    private String sizeText(Size s) {
        return s.getWidth()+" x "+s.getHeight()+" ("+
            String.format(Locale.US,"%.2f MP",s.getWidth()*(double)s.getHeight()/1_000_000.0)+")";
    }

    private void log(String message) {
        runOnUiThread(() -> status.append("\n\n"+message));
    }

    private void copyDiagnostics() {
        String diagnostics = status.getText().toString();
        ClipboardManager clipboard = (ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
        if (clipboard == null) {
            Toast.makeText(this, "Clipboard service unavailable.", Toast.LENGTH_LONG).show();
            return;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("RedmiRawInspector diagnostics", diagnostics));
        Toast.makeText(this, "Diagnostics copied. Paste them into this chat.", Toast.LENGTH_LONG).show();
    }

    private void exportDiagnostics() {
        launchTextExport(status.getText().toString(), "RedmiRawInspector_diagnostics_");
    }

    private void launchTextExport(String content, String prefix) {
        pendingExportText = content;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TITLE,
            prefix +
            new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".txt");
        try {
            startActivityForResult(intent, EXPORT_LOG_REQUEST);
        } catch (Exception e) {
            Toast.makeText(this, "Could not open file picker: " + e.getMessage(),
                Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != EXPORT_LOG_REQUEST) return;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            Toast.makeText(this, "Log export cancelled.", Toast.LENGTH_SHORT).show();
            return;
        }
        try (OutputStream stream = getContentResolver().openOutputStream(data.getData())) {
            if (stream == null) throw new Exception("Could not open the selected file.");
            stream.write((pendingExportText == null ? "" : pendingExportText)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Toast.makeText(this, "Diagnostics .txt file exported successfully.",
                Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "Log export failed: " + e.getMessage(),
                Toast.LENGTH_LONG).show();
        } finally {
            pendingExportText = null;
        }
    }

    private static final String IDEAL_RAW_KEY_NAME = "org.codeaurora.qcamera3.sessionParameters.EnableIdealRAW";
    private static final String RAW_CB_SOURCE_KEY_NAME = "org.codeaurora.qcamera3.sessionParameters.RawCbSourceType";

    private synchronized void recordExperiment(String line) {
        if (!experimentalRun) return;
        experimentLog.append(line).append("\n");
    }

    private synchronized String getExperimentReport() {
        if (experimentLog.length() == 0) return "No experimental capture has been run in this app session.";
        return "RELEVANT EXPERIMENT RESULTS\n" + experimentLog.toString();
    }

    private void copyExperimentResults() {
        String report = getExperimentReport();
        ClipboardManager clipboard = (ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
        if (clipboard == null) {
            Toast.makeText(this, "Clipboard service unavailable.", Toast.LENGTH_LONG).show();
            return;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("RAW experiment results", report));
        Toast.makeText(this, "Relevant experiment results copied.", Toast.LENGTH_LONG).show();
    }

    private void beginCapture() { beginCapture(false); }

    private void beginCapture(boolean idealRawTest) {
        if (busy) return;
        experimentalRun = idealRawTest;
        experimentSummaryWritten = false;
        synchronized (this) { experimentLog.setLength(0); }
        if (idealRawTest) recordExperiment("Test: Qualcomm EnableIdealRAW experimental capture");
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA},CAMERA_PERMISSION);
            return;
        }
        try {
            String rearId = null;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    rearId=id; characteristics=c; break;
                }
            }
            if (rearId == null) { log("No public rear camera was found."); return; }
            log("Camera ID: "+rearId+". Inspecting advertised HP3 modes and Xiaomi metadata…");
            final CaptureRequest.Key<byte[]> idealRawKey = idealRawTest ? findIdealRawRequestKey(characteristics) : null;
            if (idealRawTest) {
                boolean rawCbAdvertised = isRequestKeyAdvertised(characteristics, RAW_CB_SOURCE_KEY_NAME);
                recordExperiment("RawCbSourceType key: " + (rawCbAdvertised ? "advertised" : "not advertised") + ".");
                recordExperiment("RawCbSourceType: NOT SET; valid enum values have not been verified for this firmware, so no guessed value was written.");
            }
            if (idealRawTest && idealRawKey == null) {
                recordExperiment("EnableIdealRAW key: NOT ADVERTISED; test aborted.");
                log("IDEAL RAW TEST NOT RUN: EnableIdealRAW was not found in the advertised capture-request keys.");
                return;
            }
            if (idealRawTest) {
                recordExperiment("EnableIdealRAW key: found in advertised capture-request keys.");
                recordExperiment("Requested value: byte[1] = {1}.");
                log("EXPERIMENT: EnableIdealRAW = byte[1] {1}. This is an opt-in test; baseline capture remains unchanged.");
            }
            dumpMetadataKeys("CHARACTERISTICS", characteristics.getKeys(), characteristics);
            dumpAvailableRequestKeys(characteristics);
            StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.RAW_SENSOR);
            Size[] highResolutionSizes = map == null ? null : map.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR);
            logSizes("STANDARD RAW_SENSOR outputs", sizes);
            logSizes("HIGH-RESOLUTION RAW_SENSOR outputs", highResolutionSizes);
            if (sizes == null || sizes.length == 0) {
                log("The public Camera2 API advertises no RAW_SENSOR stream. No DNG was created.");
                return;
            }
            Arrays.sort(sizes,(a,b)->Long.compare((long)b.getWidth()*b.getHeight(),(long)a.getWidth()*a.getHeight()));
            Size selected=sizes[0];
            busy=true; result=null; pendingImage=null;
            thread=new HandlerThread("RawDngCapture"); thread.start(); handler=new Handler(thread.getLooper());
            reader=ImageReader.newInstance(selected.getWidth(),selected.getHeight(),ImageFormat.RAW_SENSOR,2);
            reader.setOnImageAvailableListener(r -> {
                Image image=null;
                try { image=r.acquireNextImage(); }
                catch(Exception e) { log("RAW image acquisition failed: "+e); finishCapture(); return; }
                if(image!=null) {
                    if(pendingImage!=null) pendingImage.close();
                    pendingImage=image;
                    writeIfReady();
                }
            },handler);
            log("Requested rear-camera RAW stream: "+sizeText(selected)+". Opening camera…");
            manager.openCamera(rearId,new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice opened) {
                    camera=opened;
                    try {
                        CameraCaptureSession.StateCallback sessionCallback = new CameraCaptureSession.StateCallback() {
                            @Override public void onConfigured(CameraCaptureSession configured) {
                                session=configured;
                                if (idealRawTest) recordExperiment("Camera session: onConfigured received.");
                                try {
                                    CaptureRequest.Builder request=camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                                    request.addTarget(reader.getSurface());
                                    request.set(CaptureRequest.CONTROL_MODE,CaptureRequest.CONTROL_MODE_AUTO);
                                    request.set(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_ON);
                                    if (idealRawTest) {
                                        request.set(idealRawKey, new byte[]{(byte) 1});
                                        recordExperiment("Capture request: EnableIdealRAW=1 set without a Java exception.");
                                    }
                                    configured.capture(request.build(),new CameraCaptureSession.CaptureCallback() {
                                        @Override public void onCaptureCompleted(CameraCaptureSession s,CaptureRequest q,TotalCaptureResult metadata) {
                                            result=metadata;
                                            if (idealRawTest) recordRelevantCaptureMetadata(metadata);
                                            dumpMetadataKeys("CAPTURE RESULT", metadata.getKeys(), metadata);
                                            log("Capture metadata received; waiting for RAW pixels…");
                                            writeIfReady();
                                        }
                                        @Override public void onCaptureFailed(CameraCaptureSession s,CaptureRequest q,CaptureFailure failure) {
                                            if (idealRawTest) recordExperiment("Capture callback: FAILED; Camera2 reason=" + failure.getReason());
                                            log("Capture failed. Camera2 reason code: "+failure.getReason());
                                            finishCapture();
                                        }
                                    },handler);
                                } catch(Exception e) { log("Could not submit RAW request: "+e); finishCapture(); }
                            }
                            @Override public void onConfigureFailed(CameraCaptureSession failed) {
                                if (idealRawTest) recordExperiment("Camera session: onConfigureFailed; HAL rejected session configuration.");
                                log("Camera HAL rejected the RAW capture session configuration for "+sizeText(selected)+".");
                                finishCapture();
                            }
                        };
                        if (idealRawTest && Build.VERSION.SDK_INT >= 28) {
                            try {
                                CaptureRequest.Builder sessionParameters = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                sessionParameters.set(idealRawKey, new byte[]{(byte) 1});
                                SessionConfiguration config = new SessionConfiguration(
                                    SessionConfiguration.SESSION_REGULAR,
                                    Collections.singletonList(new OutputConfiguration(reader.getSurface())),
                                    handler::post,
                                    sessionCallback);
                                config.setSessionParameters(sessionParameters.build());
                                recordExperiment("Session parameters: EnableIdealRAW=1 inserted into SessionConfiguration.");
                                camera.createCaptureSession(config);
                                recordExperiment("Session creation: request submitted; awaiting HAL onConfigured callback.");
                                log("EnableIdealRAW=1 supplied as a session parameter and capture-request value.");
                            } catch (Exception e) {
                                recordExperiment("Session setup ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                                log("IDEAL RAW SESSION TEST FAILED before capture: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                                finishCapture();
                            }
                        } else {
                            if (idealRawTest) log("API below 28: testing EnableIdealRAW as a capture-request value only.");
                            camera.createCaptureSession(Collections.singletonList(reader.getSurface()), sessionCallback, handler);
                        }
                    } catch(Exception e) { log("Could not configure RAW session: "+e); finishCapture(); }
                }
                @Override public void onDisconnected(CameraDevice disconnected) {
                    log("Camera disconnected."); disconnected.close(); finishCapture();
                }
                @Override public void onError(CameraDevice failed,int error) {
                    log("Camera open error code: "+error); failed.close(); finishCapture();
                }
            },handler);
        } catch(Exception e) {
            if (idealRawTest) recordExperiment("Capture startup ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            log("RAW capture could not start: "+e.getClass().getSimpleName()+": "+e.getMessage());
            finishCapture();
        }
    }


    private void logSizes(String label, Size[] sizes) {
        if (sizes == null || sizes.length == 0) {
            log(label + ": none advertised");
            return;
        }
        StringBuilder out = new StringBuilder(label + ":");
        for (Size size : sizes) out.append("\\n  ").append(sizeText(size));
        log(out.toString());
    }

    private boolean isRequestKeyAdvertised(CameraCharacteristics c, String name) {
        List<CaptureRequest.Key<?>> keys = c.getAvailableCaptureRequestKeys();
        if (keys == null) return false;
        for (CaptureRequest.Key<?> key : keys) if (name.equals(key.getName())) return true;
        return false;
    }

    @SuppressWarnings("unchecked")
    private CaptureRequest.Key<byte[]> findIdealRawRequestKey(CameraCharacteristics c) {
        List<CaptureRequest.Key<?>> keys = c.getAvailableCaptureRequestKeys();
        if (keys == null) return null;
        for (CaptureRequest.Key<?> key : keys) {
            if (IDEAL_RAW_KEY_NAME.equals(key.getName())) {
                return (CaptureRequest.Key<byte[]>) key;
            }
        }
        return null;
    }

    private void dumpAvailableRequestKeys(CameraCharacteristics c) {
        StringBuilder out = new StringBuilder("AVAILABLE VENDOR CAPTURE REQUEST KEYS");
        int found = 0;
        List<CaptureRequest.Key<?>> requestKeys = c.getAvailableCaptureRequestKeys();
        if (requestKeys != null) {
            for (CaptureRequest.Key<?> key : requestKeys) {
                String name = key.getName();
                if (!isInterestingKey(name)) continue;
                out.append("\\n  ").append(name);
                found++;
            }
        }
        if (found == 0) out.append("\\n  No matching vendor/high-resolution request keys are advertised.");
        log(out.toString());

        if (Build.VERSION.SDK_INT >= 28) {
            StringBuilder sessionOut = new StringBuilder("AVAILABLE VENDOR SESSION PARAMETER KEYS");
            int sessionFound = 0;
            List<CaptureRequest.Key<?>> sessionKeys = c.getAvailableSessionKeys();
            if (sessionKeys != null) {
                for (CaptureRequest.Key<?> key : sessionKeys) {
                    String name = key.getName();
                    if (!isInterestingKey(name)) continue;
                    sessionOut.append("\\n  ").append(name);
                    sessionFound++;
                }
            }
            if (sessionFound == 0) sessionOut.append("\\n  No matching vendor/high-resolution session keys are advertised.");
            log(sessionOut.toString());
        }
        log("SAFETY: This test only enumerates keys advertised by Camera2. It does not write guessed Xiaomi vendor values or change capture mode.");
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void dumpMetadataKeys(String label, List<CameraCharacteristics.Key<?>> keys, CameraCharacteristics metadata) {
        StringBuilder out = new StringBuilder(label + " — Xiaomi / high-resolution related keys:");
        int found = 0;
        for (CameraCharacteristics.Key<?> key : keys) {
            String name = key.getName();
            if (!isInterestingKey(name)) continue;
            Object value = metadata.get((CameraCharacteristics.Key) key);
            out.append("\\n  ").append(name).append(" = ").append(formatValue(value));
            found++;
        }
        if (found == 0) out.append("\\n  No matching keys are exposed through the public Camera2 metadata list.");
        log(out.toString());
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void dumpMetadataKeys(String label, List<CaptureResult.Key<?>> keys, CaptureResult metadata) {
        StringBuilder out = new StringBuilder(label + " — Xiaomi / high-resolution related keys:");
        int found = 0;
        for (CaptureResult.Key<?> key : keys) {
            String name = key.getName();
            if (!isInterestingKey(name)) continue;
            Object value = metadata.get((CaptureResult.Key) key);
            out.append("\\n  ").append(name).append(" = ").append(formatValue(value));
            found++;
        }
        if (found == 0) out.append("\\n  No matching keys are exposed through the public Camera2 metadata list.");
        log(out.toString());
    }

    private boolean isInterestingKey(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("xiaomi") || lower.contains("ultra") ||
               lower.contains("raw") || lower.contains("remosaic") ||
               lower.contains("superresolution") || lower.contains("super_resolution") ||
               lower.contains("pixelarray") || lower.contains("availablecapabilities") ||
               lower.contains("scaler");
    }

    private String formatValue(Object value) {
        if (value == null) return "null";
        Class<?> type = value.getClass();
        if (!type.isArray()) return String.valueOf(value);
        int length = Array.getLength(value);
        StringBuilder out = new StringBuilder("[");
        int limit = Math.min(length, 32);
        for (int i = 0; i < limit; i++) {
            if (i > 0) out.append(", ");
            out.append(String.valueOf(Array.get(value, i)));
        }
        if (length > limit) out.append(", … ").append(length - limit).append(" more");
        return out.append("] (length=").append(length).append(")").toString();
    }

    private void recordRelevantCaptureMetadata(TotalCaptureResult metadata) {
        String[] wanted = {
            "android.sensor.rawBinningFactorUsed",
            "xiaomi.bokeh.triggerRemosaic",
            "xiaomi.ai.asd.UltraRawChecker",
            "xiaomi.operationmode.value",
            "xiaomi.thirdparty.isThirdParty",
            "xiaomi.snapshot.cropRegion",
            "xiaomi.snapshot.physCameraId"
        };
        recordExperiment("Capture result metadata (selected fields):");
        for (CaptureResult.Key<?> key : metadata.getKeys()) {
            for (String name : wanted) {
                if (name.equals(key.getName())) {
                    Object value = getCaptureValue(metadata, key);
                    recordExperiment("  " + name + " = " + formatValue(value));
                    break;
                }
            }
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private Object getCaptureValue(CaptureResult metadata, CaptureResult.Key key) {
        return metadata.get(key);
    }

    private void writeIfReady() {
        if(pendingImage==null || result==null) return;
        Image image=pendingImage; pendingImage=null;
        try {
            String name="Redmi_RAW_"+new SimpleDateFormat("yyyyMMdd_HHmmss",Locale.US).format(new Date())+".dng";
            ContentValues values=new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME,name);
            values.put(MediaStore.Images.Media.MIME_TYPE,"image/x-adobe-dng");
            if(Build.VERSION.SDK_INT>=29) values.put(MediaStore.Images.Media.RELATIVE_PATH,"Pictures/RedmiRawInspector");
            Uri uri=getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values);
            if(uri==null) throw new Exception("MediaStore could not create the DNG destination.");
            try(OutputStream stream=getContentResolver().openOutputStream(uri)) {
                if(stream==null) throw new Exception("Could not open DNG output stream.");
                DngCreator dng=new DngCreator(characteristics,result);
                try { dng.writeImage(stream,image); } finally { dng.close(); }
            }
            if (experimentalRun) recordExperiment("DNG saved: " + image.getWidth() + " x " + image.getHeight() + " (" + String.format(Locale.US,"%.2f MP",image.getWidth()*(double)image.getHeight()/1_000_000.0) + ").");
            log("DNG SAVED successfully: "+name+
                "\nActual RAW image dimensions: "+image.getWidth()+" x "+image.getHeight()+
                " ("+String.format(Locale.US,"%.2f MP",image.getWidth()*(double)image.getHeight()/1_000_000.0)+")"+
                "\nFolder: Pictures/RedmiRawInspector"+
                "\nThis is the pixel size of the captured RAW_SENSOR image, not an upscaled estimate.");
        } catch(Exception e) {
            log("DNG creation failed: "+e.getClass().getSimpleName()+": "+e.getMessage());
        } finally {
            image.close();
            finishCapture();
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode,String[] permissions,int[] grants) {
        super.onRequestPermissionsResult(requestCode,permissions,grants);
        if(requestCode==CAMERA_PERMISSION) {
            if(grants.length>0 && grants[0]==PackageManager.PERMISSION_GRANTED) beginCapture();
            else log("Camera permission was denied.");
        }
    }

    private void finishCapture() {
        runOnUiThread(() -> {
            busy=false;
            if (experimentalRun && !experimentSummaryWritten) {
                experimentSummaryWritten = true;
                status.append("\n\n==============================\n" + getExperimentReport() + "\n==============================\n");
            }
            try { if(pendingImage!=null) { pendingImage.close(); pendingImage=null; } } catch(Exception ignored) {}
            try { if(session!=null) { session.close(); session=null; } } catch(Exception ignored) {}
            try { if(camera!=null) { camera.close(); camera=null; } } catch(Exception ignored) {}
            try { if(reader!=null) { reader.close(); reader=null; } } catch(Exception ignored) {}
            try { if(thread!=null) { thread.quitSafely(); thread=null; } } catch(Exception ignored) {}
        });
    }

    @Override protected void onDestroy() {
        finishCapture();
        super.onDestroy();
    }
}
