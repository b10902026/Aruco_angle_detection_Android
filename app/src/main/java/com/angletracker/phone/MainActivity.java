package com.angletracker.phone;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.annotation.NonNull;
import androidx.camera.camera2.interop.Camera2CameraInfo;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.core.UseCaseGroup;
import androidx.camera.core.ViewPort;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.camera.view.transform.CoordinateTransform;
import androidx.camera.view.transform.ImageProxyTransformFactory;
import androidx.camera.view.transform.OutputTransform;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.common.util.concurrent.ListenableFuture;

import org.opencv.core.Point;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Android phone camera app for measuring a turntable with top ArUco IDs 0-5. */
public final class MainActivity extends ComponentActivity {
    private static final int CAMERA_PERMISSION_REQUEST = 41;
    private final Object stateLock = new Object();
    private final AngleCalibrator calibrator = new AngleCalibrator();
    private final AxisEstimator axisEstimator = new AxisEstimator();
    private final ExecutorService cameraExecutor = Executors.newSingleThreadExecutor();

    private PreviewView previewView;
    private DetectionOverlay overlay;
    private TextView statusView;
    private Button startButton;
    private ProcessCameraProvider cameraProvider;
    private Camera camera;
    private ImageAnalysis imageAnalysis;
    private ImageProxyTransformFactory imageTransformFactory;
    private volatile OutputTransform previewOutputTransform;
    private volatile int previewWidth, previewHeight;
    private ArucoProcessor processor;
    private CameraCharacteristics cameraCharacteristics;
    private byte[] grayBuffer;
    private boolean measuring;
    private Double previousAngle, initialAngle;
    private double accumulatedAngle;
    private int rotationDirection;
    private boolean wasLost;
    private long lastFrameNs;
    private long lastUiUpdateMs;
    private long measurementStartNs;
    private long previousMeasurementTimestampNs;
    private volatile long latestFrameTimestampNs;
    private String lastLoggedFrameGeometry;
    private double angularVelocityDegreesPerSecond = Double.NaN;
    private double fps;
    private int viewPortWaitAttempts;
    private volatile String startupMessage = "Starting camera…";
    private final AtomicBoolean searching = new AtomicBoolean();
    private volatile String receiverUrl; // null while disconnected
    private volatile String lastHost;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        try {
            processor = new ArucoProcessor();
        } catch (RuntimeException exception) {
            startupMessage = "OpenCV failed: " + exception.getMessage();
            statusView.setText(startupMessage);
            return;
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        } else {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION_REQUEST);
        }
    }

    private void buildUi() {
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        previewView = new PreviewView(this);
        previewView.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        previewView.getPreviewStreamState().observe(this, state -> {
            if (state == PreviewView.StreamState.STREAMING) refreshPreviewOutputTransform();
        });
        previewView.addOnLayoutChangeListener((view, left, top, right, bottom,
                                               oldLeft, oldTop, oldRight, oldBottom) -> refreshPreviewOutputTransform());
        root.addView(previewView, new android.widget.FrameLayout.LayoutParams(-1, -1));
        overlay = new DetectionOverlay(this);
        root.addView(overlay, new android.widget.FrameLayout.LayoutParams(-1, -1));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(16), dp(12), dp(16), dp(12));
        panel.setBackgroundColor(0xD9000000);
        android.widget.FrameLayout.LayoutParams panelParams = new android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);

        TextView title = new TextView(this);
        title.setText("TURNTABLE ARUCO · DICT_4X4_50 · TOP IDs 0–5");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(17);
        title.setGravity(Gravity.CENTER_VERTICAL);
        panel.addView(title);

        statusView = new TextView(this);
        statusView.setText(startupMessage + "\nRotate the turntable slowly; keep the phone still during angle calibration.");
        statusView.setTextColor(0xFFFFFFFF);
        statusView.setTextSize(14);
        statusView.setPadding(0, dp(8), 0, dp(8));
        panel.addView(statusView);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        startButton = new Button(this);
        startButton.setText("Start measuring");
        startButton.setOnClickListener(v -> startMeasurement());
        Button resetButton = new Button(this);
        resetButton.setText("Reset / recalibrate");
        resetButton.setOnClickListener(v -> resetCalibration());
        buttons.addView(startButton, new LinearLayout.LayoutParams(0, dp(54), 1f));
        buttons.addView(resetButton, new LinearLayout.LayoutParams(0, dp(54), 1f));
        panel.addView(buttons);

        TextView tip = new TextView(this);
        tip.setText("Angle is measured from the first valid frame. Time and angular speed are measured during rotation.");
        tip.setTextColor(0xFFDDDDDD);
        tip.setTextSize(12);
        tip.setPadding(0, dp(5), 0, 0);
        panel.addView(tip);
        root.addView(panel, panelParams);
        setContentView(root);
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private void startCamera() {
        ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            try {
                cameraProvider = future.get();
                previewView.post(this::bindCameraUseCases);
            } catch (Exception exception) {
                startupMessage = "Camera failed: " + exception.getMessage();
                runOnUiThread(() -> statusView.setText(startupMessage));
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void bindCameraUseCases() {
        try {
            ViewPort viewPort = previewView.getViewPort();
            if (viewPort == null) {
                if (viewPortWaitAttempts++ < 30) {
                    previewView.postDelayed(this::bindCameraUseCases, 50);
                } else {
                    startupMessage = "Camera preview is not ready; reopen the app.";
                    statusView.setText(startupMessage);
                }
                return;
            }
            Preview preview = new Preview.Builder().build();
            preview.setSurfaceProvider(previewView.getSurfaceProvider());
            imageAnalysis = new ImageAnalysis.Builder()
                    .setTargetResolution(new Size(640, 480))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .build();
            imageAnalysis.setAnalyzer(cameraExecutor, this::analyzeFrame);
            imageTransformFactory = new ImageProxyTransformFactory();
            // ArUco corners are in full ImageProxy buffer coordinates, not
            // cropRect-relative coordinates. Including cropRect here shifts
            // every corner by the viewport crop a second time.
            imageTransformFactory.setUsingCropRect(false);
            // On this device the ImageProxy buffer is already in the preview's
            // displayed orientation even though CameraX reports rotation=90
            // for the square stream. Applying that metadata rotated all overlay
            // points a second time. Keep coordinates in the delivered buffer's
            // orientation and let PreviewView's output transform map them.
            imageTransformFactory.setUsingRotationDegrees(false);

            UseCaseGroup group = new UseCaseGroup.Builder()
                    .setViewPort(viewPort)
                    .addUseCase(preview)
                    .addUseCase(imageAnalysis)
                    .build();
            cameraProvider.unbindAll();
            camera = cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, group);
            readCameraCharacteristics();
            startupMessage = "Camera live; reading ArUco markers…";
        } catch (Exception exception) {
            startupMessage = "Camera failed: " + exception.getMessage();
            statusView.setText(startupMessage);
        }
    }

    private void readCameraCharacteristics() {
        try {
            CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            String id = Camera2CameraInfo.from(camera.getCameraInfo()).getCameraId();
            cameraCharacteristics = manager.getCameraCharacteristics(id);
        } catch (Exception exception) {
            cameraCharacteristics = null;
            startupMessage = "Camera live; using approximate lens calibration.";
        }
    }

    /** PreviewView exposes its output transform on the main/UI thread only. */
    private void refreshPreviewOutputTransform() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            previewView.post(this::refreshPreviewOutputTransform);
            return;
        }
        previewOutputTransform = previewView.getOutputTransform();
        previewWidth = previewView.getWidth();
        previewHeight = previewView.getHeight();
    }

    private void analyzeFrame(ImageProxy image) {
        long started = System.nanoTime();
        long frameTimestampNs = SystemClock.elapsedRealtimeNanos();
        latestFrameTimestampNs = frameTimestampNs;
        try {
            int width = image.getWidth(), height = image.getHeight();
            String geometry = width + "x" + height + " rotation=" + image.getImageInfo().getRotationDegrees()
                    + " crop=" + image.getCropRect() + " preview=" + previewWidth + "x" + previewHeight;
            if (!geometry.equals(lastLoggedFrameGeometry)) {
                lastLoggedFrameGeometry = geometry;
                Log.i("ArucoCameraGeometry", geometry);
            }
            int pixelCount = width * height;
            if (grayBuffer == null || grayBuffer.length != pixelCount) grayBuffer = new byte[pixelCount];
            copyLumaPlane(image, grayBuffer, width, height);
            ArucoProcessor.CameraModel model = cameraModel(width, height);
            ArucoProcessor.FrameResult result = processor.detect(grayBuffer, width, height, model);
            Map<Integer, Double> angles = new HashMap<>();
            List<Integer> ids = new ArrayList<>();
            synchronized (stateLock) {
                for (ArucoProcessor.Observation observation : result.markers) {
                    angles.put(observation.id, observation.angleDegrees);
                    ids.add(observation.id);
                }
                axisEstimator.addFrame(result.markers);
                if (!measuring) calibrator.addFrame(angles);
                else updateMeasurement(angles, frameTimestampNs);
            }

            long nowNs = System.nanoTime();
            if (lastFrameNs != 0) {
                double instant = 1e9 / Math.max(1, nowNs - lastFrameNs);
                fps = fps == 0 ? instant : fps * 0.85 + instant * 0.15;
            }
            lastFrameNs = nowNs;
            double processingMs = (nowNs - started) / 1e6;
            Point centerPoint = null, axisTipPoint = null;
            synchronized (stateLock) {
                if (axisEstimator.isReady()) {
                    centerPoint = project(axisEstimator.center(), model);
                    AxisEstimator.Vec3 tip = axisEstimator.center().add(axisEstimator.axis().mul(0.15));
                    axisTipPoint = project(tip, model);
                }
            }
            Matrix imageToView = imageToPreviewTransform(image);
            overlay.setFrame(result, width, height, imageToView, centerPoint, axisTipPoint);
            long nowMs = SystemClock.elapsedRealtime();
            if (nowMs - lastUiUpdateMs > 200) {
                lastUiUpdateMs = nowMs;
                String status = buildStatus(ids, result.rejectedSquares, processingMs, model.calibrated);
                runOnUiThread(() -> {
                    statusView.setText(status);
                    synchronized (stateLock) {
                        startButton.setEnabled(!measuring && calibrator.isReady() && axisEstimator.isReady());
                        startButton.setText(measuring ? "Measuring…" : "Start measuring");
                    }
                });
            }
        } catch (Exception exception) {
            String message = "Detection error: " + exception.getClass().getSimpleName() + ": " + exception.getMessage();
            runOnUiThread(() -> statusView.setText(message));
        } finally {
            image.close();
        }
    }

    private Matrix imageToPreviewTransform(ImageProxy image) {
        try {
            OutputTransform target = previewOutputTransform;
            if (target == null || imageTransformFactory == null) return null;
            OutputTransform source = imageTransformFactory.getOutputTransform(image);
            CoordinateTransform coordinateTransform = new CoordinateTransform(source, target);
            Matrix matrix = new Matrix();
            coordinateTransform.transform(matrix);
            return matrix;
        } catch (RuntimeException exception) {
            // This can happen briefly while the preview is changing display
            // orientation or the cached transform is not ready. Skip only
            // this overlay frame; marker analysis must continue running.
            return null;
        }
    }

    private static void copyLumaPlane(ImageProxy image, byte[] output, int width, int height) {
        ImageProxy.PlaneProxy plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int rowStride = plane.getRowStride(), pixelStride = plane.getPixelStride();
        int base = buffer.position();
        for (int y = 0; y < height; y++) {
            int row = y * rowStride;
            int target = y * width;
            for (int x = 0; x < width; x++) output[target + x] = buffer.get(base + row + x * pixelStride);
        }
    }

    private ArucoProcessor.CameraModel cameraModel(int width, int height) {
        if (cameraCharacteristics == null) return fallbackModel(width, height);
        Size sensorSize = cameraCharacteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        if (sensorSize == null) {
            Rect active = cameraCharacteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            if (active != null) sensorSize = new Size(active.width(), active.height());
        }
        if (sensorSize == null || sensorSize.getWidth() <= 0 || sensorSize.getHeight() <= 0) return fallbackModel(width, height);

        float[] intrinsics = cameraCharacteristics.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION);
        double fx, fy, cx, cy;
        boolean calibrated = intrinsics != null && intrinsics.length >= 4;
        if (calibrated) {
            fx = intrinsics[0]; fy = intrinsics[1]; cx = intrinsics[2]; cy = intrinsics[3];
        } else {
            android.util.SizeF physical = cameraCharacteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            float[] focal = cameraCharacteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            if (physical == null || focal == null || focal.length == 0) return fallbackModel(width, height);
            fx = focal[0] / physical.getWidth() * sensorSize.getWidth();
            fy = focal[0] / physical.getHeight() * sensorSize.getHeight();
            cx = sensorSize.getWidth() * 0.5;
            cy = sensorSize.getHeight() * 0.5;
        }

        double scale = Math.max(width / (double)sensorSize.getWidth(), height / (double)sensorSize.getHeight());
        double cropX = (sensorSize.getWidth() * scale - width) * 0.5;
        double cropY = (sensorSize.getHeight() * scale - height) * 0.5;
        fx *= scale; fy *= scale;
        cx = cx * scale - cropX;
        cy = cy * scale - cropY;

        double[] distortion = new double[5];
        if (Build.VERSION.SDK_INT >= 28) {
            float[] androidDistortion = cameraCharacteristics.get(CameraCharacteristics.LENS_DISTORTION);
            if (androidDistortion != null && androidDistortion.length >= 5) {
                distortion = new double[]{androidDistortion[0], androidDistortion[1],
                        androidDistortion[3], androidDistortion[4], androidDistortion[2]};
            }
        }
        return new ArucoProcessor.CameraModel(fx, fy, cx, cy, distortion, calibrated);
    }

    private static ArucoProcessor.CameraModel fallbackModel(int width, int height) {
        double focal = width / (2.0 * Math.tan(Math.toRadians(35)));
        return new ArucoProcessor.CameraModel(focal, focal, width * 0.5, height * 0.5, new double[5], false);
    }

    private static Point project(AxisEstimator.Vec3 point, ArucoProcessor.CameraModel model) {
        if (point.z <= 0.01) return null;
        double x = model.fx * point.x / point.z + model.cx;
        double y = model.fy * point.y / point.z + model.cy;
        return new Point(x, y);
    }

    private String buildStatus(List<Integer> ids, int rejected, double processingMs, boolean calibratedIntrinsics) {
        StringBuilder idText = new StringBuilder();
        for (int id = 0; id < 6; id++) if (ids.contains(id)) {
            if (idText.length() > 0) idText.append(", ");
            idText.append(id);
        }
        if (idText.length() == 0) idText.append("none");
        synchronized (stateLock) {
            String stage = measuring ? "MEASURING" : calibrator.isReady() && axisEstimator.isReady()
                    ? "CALIBRATION READY" : "CALIBRATING";
            String angle = measuring
                    ? String.format(Locale.US, "Angle from start: %s | Accumulated: %+.1f°\nElapsed: %s | Angular speed: %s",
                    initialAngle == null || previousAngle == null ? "--" : formatAngle(AngleCalibrator.wrap(previousAngle - initialAngle)),
                    accumulatedAngle, formatElapsed(measurementStartNs == 0 ? 0 : Math.max(0, latestFrameTimestampNs - measurementStartNs)),
                    formatAngularVelocity(angularVelocityDegreesPerSecond))
                    : String.format(Locale.US, "Calibration: %d/6 IDs, %d/6 linked (%s) | %s",
                    calibrator.seenCount(), calibrator.linkedCount(), calibrator.linkStatus(), axisEstimator.status());
            String center;
            if (axisEstimator.isReady()) {
                AxisEstimator.Vec3 c = axisEstimator.center(), a = axisEstimator.axis();
                center = String.format(Locale.US, "Center(current camera frame): %.3f, %.3f, %.3f m | Axis: %.3f, %.3f, %.3f",
                        c.x, c.y, c.z, a.x, a.y, a.z);
            } else {
                center = "Center/axis: waiting for 3+ well-spread markers in the same frame";
            }
            final String url = receiverUrl;
            if (url == null) searchForReceiver();
            // Copilot POST hook
            if (url != null && axisEstimator.isReady()) {
                AxisEstimator.Vec3 c0 = axisEstimator.center(), a0 = axisEstimator.axis();
                final String json = String.format(Locale.US,
                    "{\"measuring\":%b,\"accumulated_deg\":%.3f,\"speed_deg_s\":%s,\"center\":[%.4f,%.4f,%.4f],\"axis\":[%.4f,%.4f,%.4f],\"t_ns\":%d}",
                    measuring, accumulatedAngle, Double.isFinite(angularVelocityDegreesPerSecond) ? String.valueOf(angularVelocityDegreesPerSecond) : "null",
                    c0.x, c0.y, c0.z, a0.x, a0.y, a0.z, latestFrameTimestampNs);
                new Thread(() -> { try {
                    java.net.HttpURLConnection h = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                    h.setRequestMethod("POST"); h.setDoOutput(true); h.setConnectTimeout(500);
                    h.getOutputStream().write(json.getBytes()); h.getResponseCode(); h.disconnect();
                } catch (Exception e) {
                    Log.w("ReceiverFinder", "Lost receiver " + url, e);
                    receiverUrl = null;
                } }).start();
            }
            String calibration = calibratedIntrinsics ? "Camera intrinsics: device-calibrated" : "Camera intrinsics: approximate; center scale may be inaccurate";
            String receiver = url == null ? "searching…" : lastHost;
            return String.format(Locale.US, "%s\nReceiver: %s\n%s\nVisible IDs: %s | rejected squares: %d\n%s\n%.1f FPS | processing %.0f ms\n%s",
                    stage, receiver, angle, idText, rejected, center, fps, processingMs, calibration);
        }
    }

    /** Starts one background LAN search; does nothing while another is still running. */
    private void searchForReceiver() {
        if (!searching.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                String found = ReceiverFinder.find(lastHost);
                if (found != null) {
                    lastHost = new java.net.URL(found).getHost();
                    receiverUrl = found;
                    Log.i("ReceiverFinder", "Found receiver " + found);
                } else {
                    Thread.sleep(3000);
                }
            } catch (Exception exception) {
                Log.w("ReceiverFinder", "Receiver search failed", exception);
            } finally {
                searching.set(false);
            }
        }).start();
    }

    private static String formatAngle(double angle) { return String.format(Locale.US, "%+.1f°", angle); }

    private static String formatElapsed(long elapsedNs) {
        long hundredths = elapsedNs / 10_000_000L;
        return String.format(Locale.US, "%02d:%02d.%02d", hundredths / 6000,
                (hundredths / 100) % 60, hundredths % 100);
    }

    private static String formatAngularVelocity(double degreesPerSecond) {
        if (!Double.isFinite(degreesPerSecond)) return "--";
        return String.format(Locale.US, "%+.1f°/s (%+.2f RPM)",
                degreesPerSecond, degreesPerSecond / 6.0);
    }

    private void updateMeasurement(Map<Integer, Double> rawAngles, long frameTimestampNs) {
        List<Double> normalized = calibrator.normalize(rawAngles);
        if (normalized.isEmpty()) {
            wasLost = previousAngle != null;
            angularVelocityDegreesPerSecond = Double.NaN;
            return;
        }
        double angle = AngleCalibrator.circularMean(normalized);
        if (previousAngle != null) {
            double delta = AngleCalibrator.wrap(angle - previousAngle);
            boolean reacquired = wasLost;
            if (wasLost && rotationDirection != 0) {
                if (rotationDirection > 0 && delta < 0) delta += 360;
                else if (rotationDirection < 0 && delta > 0) delta -= 360;
            }
            double dt = Math.max(0, (frameTimestampNs - previousMeasurementTimestampNs) / 1e9);
            double jumpLimit = Math.max(20, 720 * dt);
            if (!wasLost && Math.abs(delta) > jumpLimit) {
                wasLost = true;
                angularVelocityDegreesPerSecond = Double.NaN;
                return;
            }
            accumulatedAngle += delta;
            if (Math.abs(delta) > 0.2) rotationDirection = delta > 0 ? 1 : -1;
            if (!reacquired && dt > 0 && dt <= 2.0) {
                double instantVelocity = delta / dt;
                angularVelocityDegreesPerSecond = Double.isFinite(angularVelocityDegreesPerSecond)
                        ? angularVelocityDegreesPerSecond * 0.65 + instantVelocity * 0.35
                        : instantVelocity;
            } else {
                angularVelocityDegreesPerSecond = Double.NaN;
            }
        }
        if (initialAngle == null) initialAngle = angle;
        previousAngle = angle;
        previousMeasurementTimestampNs = frameTimestampNs;
        wasLost = false;
    }

    private void startMeasurement() {
        synchronized (stateLock) {
            if (!calibrator.isReady() || !axisEstimator.isReady()) {
                Toast.makeText(this, "Rotate the table through one full turn first.", Toast.LENGTH_SHORT).show();
                return;
            }
            measuring = true;
            previousAngle = null;
            initialAngle = null;
            measurementStartNs = SystemClock.elapsedRealtimeNanos();
            previousMeasurementTimestampNs = 0;
            angularVelocityDegreesPerSecond = Double.NaN;
            accumulatedAngle = 0;
            rotationDirection = 0;
            wasLost = false;
        }
    }

    private void resetCalibration() {
        synchronized (stateLock) {
            calibrator.reset();
            axisEstimator.reset();
            measuring = false;
            previousAngle = null;
            initialAngle = null;
            measurementStartNs = 0;
            previousMeasurementTimestampNs = 0;
            angularVelocityDegreesPerSecond = Double.NaN;
            accumulatedAngle = 0;
            rotationDirection = 0;
            wasLost = false;
        }
        startButton.setEnabled(false);
        startButton.setText("Start measuring");
        Toast.makeText(this, "Calibration reset. Rotate the table one full turn.", Toast.LENGTH_SHORT).show();
    }

    @Override public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                                       @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == CAMERA_PERMISSION_REQUEST && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        } else {
            statusView.setText("Camera permission is required to detect ArUco markers.");
        }
    }

    @Override protected void onDestroy() {
        if (cameraProvider != null) cameraProvider.unbindAll();
        cameraExecutor.shutdown();
        super.onDestroy();
    }
}
