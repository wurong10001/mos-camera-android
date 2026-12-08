package org.mos.camera;

import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CameraMetadata;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/**
 * Records the best slow motion profile this device offers.
 *
 * <p>The high speed path talks to Camera2 directly: CameraX exposes neither
 * {@code createConstrainedHighSpeedCaptureSession} nor
 * {@code createHighSpeedRequestList}, and a high speed session has to be fed with
 * {@code setRepeatingBurst(requestList)} instead of {@code setRepeatingRequest}.
 * Devices without the capability fall back to a normal session and the encoded file is
 * still slowed down by re-timing its samples.
 */
public final class SlowMotionRecorder {
    private static final String TAG = "MosCameraSM";

    public interface Listener {
        void onStarted(SlowMotionCapabilities capabilities);

        void onFailed(String message);

        void onFinished(File file, int slowFactor);
    }

    private final CameraManager cameraManager;
    private final GlPreviewView previewView;
    private final File outputDirectory;
    private final Listener listener;
    private final HandlerThread thread;
    private final Handler handler;

    private CameraDevice cameraDevice;
    private CameraCaptureSession session;
    private SlowMotionEncoder encoder;
    private SlowMotionCapabilities capabilities;
    private Surface previewSurface;
    private Surface recordingSurface;
    private int sensorOrientation;
    private boolean recording;

    public SlowMotionRecorder(android.content.Context context, GlPreviewView previewView,
                              File outputDirectory, Listener listener) {
        this.cameraManager = (CameraManager) context.getSystemService(
                android.content.Context.CAMERA_SERVICE);
        this.previewView = previewView;
        this.outputDirectory = outputDirectory;
        this.listener = listener;
        this.thread = new HandlerThread("slow-motion-camera");
        this.thread.start();
        this.handler = new Handler(thread.getLooper());
    }

    public boolean isRecording() {
        return recording;
    }

    public void start() {
        handler.post(this::openCamera);
    }

    public void stop() {
        handler.post(() -> {
            recording = false;
            stopSession();
            if (encoder != null) {
                SlowMotionEncoder finished = encoder;
                encoder = null;
                File file = finished.finish();
                int factor = capabilities == null ? 1 : capabilities.slowFactor;
                if (listener != null) {
                    listener.onFinished(file, factor);
                }
            }
        });
    }

    public void release() {
        handler.post(() -> {
            recording = false;
            stopSession();
            if (encoder != null) {
                encoder.cancel();
                encoder = null;
            }
            thread.quitSafely();
        });
    }

    private void stopSession() {
        try {
            if (session != null) {
                session.stopRepeating();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    session.close();
                }
            }
        } catch (CameraAccessException | IllegalStateException exception) {
            Log.w(TAG, "Could not stop the session", exception);
        }
        session = null;
        if (cameraDevice != null) {
            cameraDevice.close();
            cameraDevice = null;
        }
        previewSurface = null;
    }

    private void openCamera() {
        try {
            String cameraId = findBackCamera();
            if (cameraId == null) {
                fail("没有找到可用的后置相机");
                return;
            }
            CameraCharacteristics characteristics =
                    cameraManager.getCameraCharacteristics(cameraId);
            capabilities = SlowMotionCapabilities.probe(characteristics);
            Integer orientation = characteristics.get(
                    CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation == null ? 0 : orientation;
            Log.i(TAG, "Slow motion profile: " + capabilities.describe());
            if (capabilities.size == null) {
                fail(capabilities.describe());
                return;
            }
            cameraManager.openCamera(cameraId, deviceCallback, handler);
        } catch (CameraAccessException | SecurityException | IllegalArgumentException exception) {
            fail("打开相机失败: " + exception.getMessage());
        }
    }

    private String findBackCamera() throws CameraAccessException {
        for (String id : cameraManager.getCameraIdList()) {
            CameraCharacteristics characteristics = cameraManager.getCameraCharacteristics(id);
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                return id;
            }
        }
        return null;
    }

    private final CameraDevice.StateCallback deviceCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice camera) {
            cameraDevice = camera;
            prepareEncoderAndPreview();
        }

        @Override
        public void onDisconnected(CameraDevice camera) {
            camera.close();
            cameraDevice = null;
            fail("相机被其它应用占用");
        }

        @Override
        public void onError(CameraDevice camera, int error) {
            camera.close();
            cameraDevice = null;
            fail("相机错误: " + error);
        }
    };

    private void prepareEncoderAndPreview() {
        Size size = capabilities.size;
        File file = new File(outputDirectory, "slowmo-" + System.currentTimeMillis() + ".mp4");
        encoder = new SlowMotionEncoder(file, size.getWidth(), size.getHeight(),
                capabilities.slowFactor);
        try {
            recordingSurface = encoder.prepare();
        } catch (IOException exception) {
            fail("创建编码器失败: " + exception.getMessage());
            return;
        }
        int width = size.getWidth();
        int height = size.getHeight();
        previewView.requestCameraTwoSurface(width, height, sensorOrientation, surface -> {
            if (surface == null) {
                fail("预览 Surface 还不可用，请稍后重试");
                return;
            }
            previewSurface = surface;
            handler.post(this::createSession);
        });
    }

    private void createSession() {
        if (cameraDevice == null || previewSurface == null || recordingSurface == null) {
            return;
        }
        List<Surface> surfaces = Arrays.asList(previewSurface, recordingSurface);
        try {
            if (capabilities.highSpeed) {
                cameraDevice.createConstrainedHighSpeedCaptureSession(surfaces,
                        highSpeedCallback, handler);
            } else {
                cameraDevice.createCaptureSession(surfaces, normalCallback, handler);
            }
        } catch (CameraAccessException | IllegalArgumentException exception) {
            // Some devices advertise the capability and then refuse the session.
            fail("创建会话失败: " + exception.getMessage() + "（可能是 HAL 声明支持但实际不支持）");
        }
    }

    private final CameraCaptureSession.StateCallback highSpeedCallback =
            new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession captureSession) {
                    session = captureSession;
                    try {
                        CameraConstrainedHighSpeedCaptureSession highSpeedSession =
                                (CameraConstrainedHighSpeedCaptureSession) captureSession;
                        CaptureRequest request = buildRequest(cameraDevice);
                        highSpeedSession.setRepeatingBurst(
                                highSpeedSession.createHighSpeedRequestList(request),
                                null, handler);
                        started();
                    } catch (CameraAccessException | IllegalStateException exception) {
                        fail("下发高速请求失败: " + exception.getMessage());
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession captureSession) {
                    fail("高速会话配置失败，这台设备的高速档位不可用");
                }
            };

    private final CameraCaptureSession.StateCallback normalCallback =
            new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession captureSession) {
                    session = captureSession;
                    try {
                        captureSession.setRepeatingRequest(buildRequest(cameraDevice),
                                null, handler);
                        started();
                    } catch (CameraAccessException | IllegalStateException exception) {
                        fail("下发请求失败: " + exception.getMessage());
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession captureSession) {
                    fail("会话配置失败");
                }
            };

    private CaptureRequest buildRequest(CameraDevice device) throws CameraAccessException {
        CaptureRequest.Builder builder = device.createCaptureRequest(
                CameraDevice.TEMPLATE_RECORD);
        builder.addTarget(previewSurface);
        builder.addTarget(recordingSurface);
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                new Range<>(capabilities.captureFps, capabilities.captureFps));
        // A high speed session cannot reconfigure exposure or white balance while it
        // runs, and unlocked AE is the usual reason for unstable frame rates.
        builder.set(CaptureRequest.CONTROL_AE_LOCK, true);
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, true);
        return builder.build();
    }

    private void started() {
        recording = true;
        if (listener != null) {
            listener.onStarted(capabilities);
        }
    }

    private void fail(String message) {
        Log.e(TAG, message);
        recording = false;
        if (encoder != null) {
            encoder.cancel();
            encoder = null;
        }
        if (session != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                session.close();
            }
            session = null;
        }
        if (cameraDevice != null) {
            cameraDevice.close();
            cameraDevice = null;
        }
        if (listener != null) {
            listener.onFailed(message);
        }
    }
}
