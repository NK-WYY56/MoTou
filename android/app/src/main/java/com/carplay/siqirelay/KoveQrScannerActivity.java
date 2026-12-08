package com.carplay.siqirelay;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight zero-bloat Camera2 + ZXing-core QR code scanner for Kove Erya & EasyConn cluster QR codes.
 */
public class KoveQrScannerActivity extends Activity {
    public static final String EXTRA_QR_TEXT = "qr_text";
    private static final int REQ_CAMERA = 2001;

    private TextureView previewView;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private HandlerThread bgThread;
    private Handler bgHandler;
    private MultiFormatReader qrReader;
    private final AtomicBoolean decoded = new AtomicBoolean(false);
    private volatile long lastDecodeMs = 0L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        qrReader = new MultiFormatReader();
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
        qrReader.setHints(hints);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        previewView = new TextureView(this);
        root.addView(previewView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setGravity(Gravity.CENTER_HORIZONTAL);
        overlay.setPadding(48, 88, 48, 64);

        TextView tvTitle = new TextView(this);
        tvTitle.setText("扫描凯越仪表投屏二维码");
        tvTitle.setTextColor(Color.WHITE);
        tvTitle.setTextSize(18f);
        tvTitle.setGravity(Gravity.CENTER);
        tvTitle.setShadowLayer(4f, 0f, 1f, Color.BLACK);
        overlay.addView(tvTitle);

        TextView tvSub = new TextView(this);
        tvSub.setText("将镜头对准仪表上的二维码（支持 450RR 曼岛二代 / 凯越 App 投屏 / 亿联）");
        tvSub.setTextColor(Color.parseColor("#D8E2F0"));
        tvSub.setTextSize(13f);
        tvSub.setGravity(Gravity.CENTER);
        tvSub.setPadding(0, 14, 0, 0);
        tvSub.setShadowLayer(4f, 0f, 1f, Color.BLACK);
        overlay.addView(tvSub);

        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        root.addView(overlay, topLp);

        Button btnCancel = new Button(this);
        btnCancel.setText("取消扫码");
        btnCancel.setAllCaps(false);
        btnCancel.setOnClickListener(v -> finish());
        FrameLayout.LayoutParams botLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        botLp.bottomMargin = 72;
        root.addView(btnCancel, botLp);

        setContentView(root);

        previewView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                startCameraIfPermitted();
            }

            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {}
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                closeCamera();
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture surface) {}
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        startBgThread();
        if (previewView.isAvailable()) {
            startCameraIfPermitted();
        }
    }

    @Override
    protected void onPause() {
        closeCamera();
        stopBgThread();
        super.onPause();
    }

    private void startCameraIfPermitted() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            return;
        }
        openBackCamera();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (previewView.isAvailable()) openBackCamera();
            } else {
                Toast.makeText(this, "未授予相机权限，可使用粘贴二维码链接功能", Toast.LENGTH_LONG).show();
                finish();
            }
        }
    }

    private void startBgThread() {
        if (bgThread != null) return;
        bgThread = new HandlerThread("KoveQrScanner");
        bgThread.start();
        bgHandler = new Handler(bgThread.getLooper());
    }

    private void stopBgThread() {
        if (bgThread != null) {
            bgThread.quitSafely();
            try { bgThread.join(400); } catch (InterruptedException ignored) {}
            bgThread = null;
            bgHandler = null;
        }
    }

    @SuppressLint("MissingPermission")
    private void openBackCamera() {
        if (cameraDevice != null) return;
        CameraManager cm = (CameraManager) getSystemService(CAMERA_SERVICE);
        if (cm == null) return;
        try {
            String backId = null;
            Size chosenSize = new Size(1280, 720);
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    backId = id;
                    StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    if (map != null) {
                        Size[] yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888);
                        if (yuvSizes != null && yuvSizes.length > 0) {
                            chosenSize = pickReasonableSize(yuvSizes);
                        }
                    }
                    break;
                }
            }
            if (backId == null) {
                Toast.makeText(this, "未检测到后置摄像头", Toast.LENGTH_SHORT).show();
                finish();
                return;
            }
            final Size targetSize = chosenSize;
            cm.openCamera(backId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    cameraDevice = camera;
                    startPreviewSession(targetSize);
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    closeCamera();
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    closeCamera();
                    runOnUiThread(() -> {
                        Toast.makeText(KoveQrScannerActivity.this, "相机启动失败 (" + error + ")", Toast.LENGTH_SHORT).show();
                        finish();
                    });
                }
            }, bgHandler);
        } catch (Exception e) {
            Toast.makeText(this, "打开相机失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    private Size pickReasonableSize(Size[] sizes) {
        Size best = sizes[0];
        int bestDiff = Integer.MAX_VALUE;
        for (Size s : sizes) {
            if (s.getWidth() < 480 || s.getHeight() < 360 || s.getWidth() > 1920) continue;
            int diff = Math.abs(s.getWidth() - 960) + Math.abs(s.getHeight() - 720);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best;
    }

    private void startPreviewSession(Size size) {
        if (cameraDevice == null || !previewView.isAvailable()) return;
        try {
            SurfaceTexture st = previewView.getSurfaceTexture();
            st.setDefaultBufferSize(size.getWidth(), size.getHeight());
            Surface previewSurface = new Surface(st);

            imageReader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
            imageReader.setOnImageAvailableListener(this::onFrameAvailable, bgHandler);
            Surface readerSurface = imageReader.getSurface();

            CaptureRequest.Builder req = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            req.addTarget(previewSurface);
            req.addTarget(readerSurface);
            req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);

            cameraDevice.createCaptureSession(Arrays.asList(previewSurface, readerSurface),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession session) {
                            if (cameraDevice == null) return;
                            captureSession = session;
                            try {
                                session.setRepeatingRequest(req.build(), null, bgHandler);
                            } catch (Exception ignored) {}
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {}
                    }, bgHandler);
        } catch (Exception ignored) {}
    }

    private void onFrameAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null || decoded.get()) return;
            long now = System.currentTimeMillis();
            if (now - lastDecodeMs < 180L) return;
            lastDecodeMs = now;

            Image.Plane yPlane = image.getPlanes()[0];
            ByteBuffer buf = yPlane.getBuffer();
            int w = image.getWidth();
            int h = image.getHeight();
            int rowStride = yPlane.getRowStride();
            byte[] data = new byte[w * h];
            if (rowStride == w) {
                buf.get(data);
            } else {
                for (int r = 0; r < h; r++) {
                    buf.position(r * rowStride);
                    buf.get(data, r * w, w);
                }
            }
            PlanarYUVLuminanceSource source = new PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false);
            BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(source));
            Result res = qrReader.decodeWithState(bitmap);
            if (res != null && res.getText() != null && !res.getText().trim().isEmpty()) {
                if (decoded.compareAndSet(false, true)) {
                    final String text = res.getText().trim();
                    runOnUiThread(() -> {
                        Intent out = new Intent();
                        out.putExtra(EXTRA_QR_TEXT, text);
                        setResult(RESULT_OK, out);
                        finish();
                    });
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (qrReader != null) qrReader.reset();
            if (image != null) {
                try { image.close(); } catch (Exception ignored) {}
            }
        }
    }

    private void closeCamera() {
        if (captureSession != null) {
            try { captureSession.close(); } catch (Exception ignored) {}
            captureSession = null;
        }
        if (cameraDevice != null) {
            try { cameraDevice.close(); } catch (Exception ignored) {}
            cameraDevice = null;
        }
        if (imageReader != null) {
            try { imageReader.close(); } catch (Exception ignored) {}
            imageReader = null;
        }
    }
}
