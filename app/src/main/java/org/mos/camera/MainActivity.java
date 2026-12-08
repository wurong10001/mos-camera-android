package org.mos.camera;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.widget.Button;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;

import com.google.common.util.concurrent.ListenableFuture;

import java.io.File;
import java.util.concurrent.Executor;

public class MainActivity extends ComponentActivity {
    private static final int REQUEST_CAMERA = 1001;
    private static final int REQUEST_RECORD_AUDIO = 1002;

    private final Executor mainExecutor = command ->
            new Handler(Looper.getMainLooper()).post(command);
    private GlPreviewView previewView;
    private Button slowMotionButton;
    private ListenableFuture<ProcessCameraProvider> cameraProviderFuture;
    private ProcessCameraProvider cameraProvider;
    private SlowMotionRecorder slowMotionRecorder;
    private boolean cameraPermissionGranted;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        previewView = findViewById(R.id.camera_preview);
        slowMotionButton = findViewById(R.id.slow_motion_button);
        slowMotionButton.setOnClickListener(ignored -> toggleSlowMotion());

        if (checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            cameraPermissionGranted = true;
            startCamera();
        } else {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST_CAMERA);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (previewView != null) {
            previewView.onResume();
        }
    }

    @Override
    protected void onPause() {
        if (previewView != null) {
            previewView.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (slowMotionRecorder != null) {
            slowMotionRecorder.release();
            slowMotionRecorder = null;
        }
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_CAMERA) {
            return;
        }

        cameraPermissionGranted = grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (cameraPermissionGranted) {
            startCamera();
        } else {
            Toast.makeText(this, "相机权限被拒绝", Toast.LENGTH_SHORT).show();
        }
    }

    private void toggleSlowMotion() {
        if (slowMotionRecorder != null && slowMotionRecorder.isRecording()) {
            slowMotionButton.setEnabled(false);
            slowMotionRecorder.stop();
            return;
        }
        if (!cameraPermissionGranted) {
            Toast.makeText(this, "需要相机权限", Toast.LENGTH_SHORT).show();
            return;
        }
        // The slow motion pipeline owns the camera, so CameraX has to let go of it.
        if (cameraProvider != null) {
            cameraProvider.unbindAll();
        }
        cameraProviderFuture = null;
        File directory = getExternalFilesDir(null);
        if (directory == null) {
            directory = getFilesDir();
        }
        if (slowMotionRecorder == null) {
            slowMotionRecorder = new SlowMotionRecorder(this, previewView, directory,
                    slowMotionListener);
        }
        slowMotionButton.setEnabled(false);
        slowMotionRecorder.start();
    }

    private final SlowMotionRecorder.Listener slowMotionListener =
            new SlowMotionRecorder.Listener() {
                @Override
                public void onStarted(SlowMotionCapabilities capabilities) {
                    slowMotionButton.setEnabled(true);
                    slowMotionButton.setText("停止慢动作");
                    Toast.makeText(MainActivity.this, capabilities.describe(),
                            Toast.LENGTH_LONG).show();
                }

                @Override
                public void onFailed(String message) {
                    slowMotionButton.setEnabled(true);
                    slowMotionButton.setText("慢动作");
                    Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
                    // Hand the camera back to the normal preview.
                    startCamera();
                }

                @Override
                public void onFinished(File file, int slowFactor) {
                    slowMotionButton.setEnabled(true);
                    slowMotionButton.setText("慢动作");
                    Toast.makeText(MainActivity.this,
                            "已保存 " + slowFactor + "x 慢动作: " + file.getName(),
                            Toast.LENGTH_LONG).show();
                    startCamera();
                }
            };

    private void startCamera() {
        if (!cameraPermissionGranted || cameraProviderFuture != null) {
            return;
        }

        cameraProviderFuture = ProcessCameraProvider.getInstance(this);
        cameraProviderFuture.addListener(() -> {
            try {
                cameraProvider = cameraProviderFuture.get();
                Preview preview = new Preview.Builder()
                        .setTargetRotation(previewView.getDisplay() == null
                                ? Surface.ROTATION_0
                                : previewView.getDisplay().getRotation())
                        .build();
                preview.setSurfaceProvider(mainExecutor, previewView);
                cameraProvider.unbindAll();
                cameraProvider.bindToLifecycle(
                        this, CameraSelector.DEFAULT_BACK_CAMERA, preview);
            } catch (Exception exception) {
                cameraProviderFuture = null;
                Toast.makeText(this, "启动相机失败: " + exception.getMessage(),
                        Toast.LENGTH_LONG).show();
            }
        }, mainExecutor);
    }
}
