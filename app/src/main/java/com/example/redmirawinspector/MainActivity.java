package com.example.redmirawinspector;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.os.Bundle;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class MainActivity extends Activity {
    private static final int CAMERA_PERMISSION_REQUEST = 41;
    private TextView reportView;
    private String latestReport = "";

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 24, 24, 24);

        TextView heading = new TextView(this);
        heading.setText("Redmi RAW Inspector");
        heading.setTextSize(24);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(heading);

        TextView intro = new TextView(this);
        intro.setText("Reads Camera2 sensor characteristics and advertised RAW stream sizes, and includes an experimental genuine RAW DNG capture test.");
        intro.setTextSize(14);
        intro.setPadding(0, 12, 0, 16);
        root.addView(intro);

        Button inspect = new Button(this);
        inspect.setText("Inspect cameras");
        inspect.setOnClickListener(v -> {
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION_REQUEST);
            } else {
                inspectCameras();
            }
        });
        root.addView(inspect);

        Button captureRaw = new Button(this);
        captureRaw.setText("Test RAW DNG capture");
        captureRaw.setOnClickListener(v ->
                startActivity(new android.content.Intent(this, RawCaptureActivity.class)));
        root.addView(captureRaw);

        Button share = new Button(this);
        share.setText("Share / export report");
        share.setOnClickListener(v -> shareReport());
        root.addView(share);

        reportView = new TextView(this);
        reportView.setTextSize(13);
        reportView.setTextIsSelectable(true);
        reportView.setPadding(0, 16, 0, 16);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(reportView);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        reportView.setText("Tap “Inspect cameras” to query the device.");
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == CAMERA_PERMISSION_REQUEST) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                inspectCameras();
            } else {
                Toast.makeText(this, "Camera permission is required to inspect Camera2 characteristics.", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void inspectCameras() {
        StringBuilder out = new StringBuilder();
        out.append("REDMI RAW INSPECTOR REPORT\n");
        out.append("Android release: ").append(Build.VERSION.RELEASE).append("\n");
        out.append("API level: ").append(Build.VERSION.SDK_INT).append("\n");
        out.append("Device: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\n");
        out.append("Build fingerprint: ").append(Build.FINGERPRINT).append("\n\n");

        try {
            CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);
            String[] ids = manager.getCameraIdList();
            out.append("Camera IDs: ").append(Arrays.toString(ids)).append("\n");
            for (String id : ids) {
                out.append("\n========================================\n");
                out.append("CAMERA ID: ").append(id).append("\n");
                CameraCharacteristics c = manager.getCameraCharacteristics(id);

                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                out.append("Lens facing: ").append(facingName(facing)).append(" (").append(facing).append(")\n");

                android.util.Size pixel = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
                out.append("Pixel array size: ").append(sizeText(pixel)).append("\n");

                android.util.Size active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) == null
                        ? null : new Size(
                        c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE).width(),
                        c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE).height());
                out.append("Active array size: ").append(sizeText(active)).append("\n");

                int[] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
                out.append("Available capabilities: ").append(capabilityNames(caps)).append("\n");
                boolean raw = contains(caps, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW);
                boolean ultra = Build.VERSION.SDK_INT >= 31 &&
                        contains(caps, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR);
                out.append("RAW capability advertised: ").append(raw).append("\n");
                out.append("Ultra-high-resolution capability advertised: ").append(ultra).append("\n");

                StreamConfigurationMap normal = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                out.append("\nRegular RAW_SENSOR output sizes:\n");
                appendSizes(out, normal == null ? null : normal.getOutputSizes(ImageFormat.RAW_SENSOR));
                out.append("Regular high-resolution RAW_SENSOR sizes:\n");
                appendSizes(out, normal == null ? null : normal.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR));

                if (Build.VERSION.SDK_INT >= 31) {
                    StreamConfigurationMap maximum = c.get(
                            CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION);
                    Size maxPixel = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION);
                    out.append("\nMaximum-resolution pixel array: ").append(sizeText(maxPixel)).append("\n");
                    out.append("Maximum-resolution RAW_SENSOR output sizes:\n");
                    appendSizes(out, maximum == null ? null : maximum.getOutputSizes(ImageFormat.RAW_SENSOR));
                    out.append("Maximum-resolution high-resolution RAW_SENSOR sizes:\n");
                    appendSizes(out, maximum == null ? null : maximum.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR));
                } else {
                    out.append("\nMaximum-resolution mode: unavailable on Android API below 31.\n");
                }

                Set<String> physical = c.getPhysicalCameraIds();
                out.append("\nPhysical camera IDs: ").append(physical == null ? "not exposed" : physical.toString()).append("\n");
                Float focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) == null
                        || c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS).length == 0
                        ? null : c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)[0];
                out.append("First focal length: ").append(focal == null ? "not reported" : focal + " mm").append("\n");
            }
        } catch (Exception e) {
            out.append("\nERROR while querying cameras: ").append(e.getClass().getSimpleName())
                    .append(": ").append(e.getMessage()).append("\n");
        }

        out.append("\nNOTES\n");
        out.append("- Advertised stream sizes are not proof that a capture session will succeed.\n");
        out.append("- This report does not prove 50 MP RAW capture; a real capture/session test is still required.\n");
        out.append("- Send the complete report when requesting help with the capture implementation.\n");

        latestReport = out.toString();
        reportView.setText(latestReport);
    }

    private void shareReport() {
        if (latestReport.isEmpty()) {
            Toast.makeText(this, "Run Inspect cameras first.", Toast.LENGTH_SHORT).show();
            return;
        }
        android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(android.content.Intent.EXTRA_SUBJECT, "Redmi RAW Inspector report");
        intent.putExtra(android.content.Intent.EXTRA_TEXT, latestReport);
        startActivity(android.content.Intent.createChooser(intent, "Share camera report"));
    }

    private static boolean contains(int[] values, int target) {
        if (values == null) return false;
        for (int value : values) if (value == target) return true;
        return false;
    }

    private static String capabilityNames(int[] caps) {
        if (caps == null) return "not reported";
        List<String> names = new ArrayList<>();
        for (int cap : caps) {
            String name;
            switch (cap) {
                case 0: name = "BACKWARD_COMPATIBLE"; break;
                case 1: name = "MANUAL_SENSOR"; break;
                case 2: name = "MANUAL_POST_PROCESSING"; break;
                case 3: name = "RAW"; break;
                case 4: name = "PRIVATE_REPROCESSING"; break;
                case 5: name = "READ_SENSOR_SETTINGS"; break;
                case 6: name = "BURST_CAPTURE"; break;
                case 7: name = "YUV_REPROCESSING"; break;
                case 8: name = "DEPTH_OUTPUT"; break;
                case 9: name = "CONSTRAINED_HIGH_SPEED_VIDEO"; break;
                case 10: name = "MOTION_TRACKING"; break;
                case 11: name = "LOGICAL_MULTI_CAMERA"; break;
                case 12: name = "MONOCHROME"; break;
                case 13: name = "SECURE_IMAGE_DATA"; break;
                case 14: name = "SYSTEM_CAMERA"; break;
                case 15: name = "OFFLINE_PROCESSING"; break;
                case 16: name = "ULTRA_HIGH_RESOLUTION_SENSOR"; break;
                case 17: name = "REMOSAIC_REPROCESSING"; break;
                default: name = "UNKNOWN(" + cap + ")";
            }
            names.add(name);
        }
        return names.toString();
    }

    private static String facingName(Integer facing) {
        if (facing == null) return "unknown";
        if (facing == CameraCharacteristics.LENS_FACING_BACK) return "BACK";
        if (facing == CameraCharacteristics.LENS_FACING_FRONT) return "FRONT";
        if (facing == CameraCharacteristics.LENS_FACING_EXTERNAL) return "EXTERNAL";
        return "unknown";
    }

    private static String sizeText(Size size) {
        return size == null ? "not reported" :
                size.getWidth() + " x " + size.getHeight() + " (" +
                        String.format(Locale.US, "%.2f", (size.getWidth() * (double) size.getHeight()) / 1_000_000.0) +
                        " MP)";
    }

    private static void appendSizes(StringBuilder out, Size[] sizes) {
        if (sizes == null || sizes.length == 0) {
            out.append("  none reported\n");
            return;
        }
        List<String> lines = new ArrayList<>();
        for (Size s : sizes) lines.add("  " + sizeText(s));
        Collections.sort(lines);
        for (String line : lines) out.append(line).append("\n");
    }
}
