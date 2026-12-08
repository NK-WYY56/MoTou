package com.carplay.siqirelay.carplay;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import com.carplay.siqirelay.kove.KoveClusterServer;
import com.carplay.siqirelay.kove.KoveEasyConnServer;
import com.carplay.siqirelay.kove.KoveEryaClient;
import com.carplay.siqirelay.kove.KoveJpegClusterClient;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Zero-root Android Phone Screen Mirroring streamer powered by MediaProjection + VirtualDisplay.
 * Supports ThinkerRide H.264, EasyConn H.264, Kove Erya (dynamic H.264 & JPEG 420/422), and Yunmo JPEG.
 */
public class PhoneScreenMirrorStreamer implements
        KoveClusterServer.VideoControlCallback,
        KoveJpegClusterClient.Listener,
        KoveEasyConnServer.Listener,
        KoveEryaClient.Listener {
    private static final String TAG = "PhoneMirrorStreamer";
    private static final int MIRROR_DPI = 240;

    public interface Listener {
        void onMirrorStateChanged(boolean mirroring, String statusText);
    }

    private final Context context;
    private final KoveClusterServer clusterServer;
    private final KoveJpegClusterClient jpegClusterClient;
    private final KoveEasyConnServer easyConnServer;
    private final KoveEryaClient eryaClient;
    private final CarPlayVirtualPipeline mirrorPipeline;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private volatile boolean mirroring = false;
    private volatile boolean stopping = false;
    private volatile String statusText = "未开启手机镜像";
    private int activeWidth = CarPlayVirtualPipeline.WIDTH;
    private int activeHeight = CarPlayVirtualPipeline.HEIGHT;
    private int activeFps = CarPlayVirtualPipeline.FPS;
    private int activeRotationDegrees = 0;
    private boolean activeJpegMode = false;
    private int activeTransport = DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE;

    private MediaProjection mediaProjection;
    private MediaProjection.Callback projectionCallback;
    private VirtualDisplay virtualDisplay;
    private MirrorSurfaceRotator surfaceRotator;
    private ImageReader jpegImageReader;
    private HandlerThread jpegEncoderThread;
    private Handler jpegEncoderHandler;
    private Bitmap jpegReusableBitmap;
    private volatile long lastJpegEncodedMs = 0L;

    public PhoneScreenMirrorStreamer(
            Context context,
            KoveClusterServer clusterServer,
            KoveJpegClusterClient jpegClusterClient,
            KoveEasyConnServer easyConnServer,
            KoveEryaClient eryaClient
    ) {
        this.context = context.getApplicationContext();
        this.clusterServer = clusterServer;
        this.jpegClusterClient = jpegClusterClient;
        this.easyConnServer = easyConnServer;
        this.eryaClient = eryaClient;
        this.mirrorPipeline = new CarPlayVirtualPipeline(clusterServer);
    }

    public void addListener(Listener l) {
        if (l != null) listeners.addIfAbsent(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    public boolean isMirroring() {
        return mirroring;
    }

    public String getStatusText() {
        return statusText;
    }

    public synchronized void start(int resultCode, Intent data) {
        if (data == null) {
            updateState(false, "未获得系统录屏授权");
            return;
        }
        stop();

        MediaProjectionManager mpm = (MediaProjectionManager) context.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            updateState(false, "系统不支持 MediaProjection 屏幕镜像");
            return;
        }
        try {
            stopping = false;
            MediaProjection mp = mpm.getMediaProjection(resultCode, data);
            if (mp == null) {
                updateState(false, "无法获取录屏会话，请重新授权");
                return;
            }
            mediaProjection = mp;
            projectionCallback = new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    if (!stopping) {
                        Log.i(TAG, "System stopped MediaProjection -> stopping mirror");
                        mainHandler.post(() -> stopFromCallback());
                    }
                }
            };
            mp.registerCallback(projectionCallback, mainHandler);

            if (clusterServer != null) clusterServer.setVideoControlCallback(this);
            if (jpegClusterClient != null) jpegClusterClient.addListener(this);
            if (easyConnServer != null) easyConnServer.addListener(this);
            if (eryaClient != null) eryaClient.addListener(this);

            mirroring = true;
            buildVirtualDisplayLocked();
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start phone mirror: " + t.getMessage(), t);
            stop();
            updateState(false, "手机镜像启动失败: " + t.getMessage());
        }
    }

    public synchronized void updateRotationIfRunning() {
        updateResolutionIfRunning();
    }

    public synchronized void updateResolutionIfRunning() {
        if (!mirroring || mediaProjection == null) return;
        DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
        boolean lockCustom = DiPlayConfigOptimizer.isCustomResolutionEnabled(context);
        boolean wantYunmo = preset.transport == DiPlayConfigOptimizer.TRANSPORT_YUNMO && jpegClusterClient != null;
        boolean wantErya = preset.transport == DiPlayConfigOptimizer.TRANSPORT_ERYA && eryaClient != null;
        boolean wantEasyConn = preset.transport == DiPlayConfigOptimizer.TRANSPORT_EASYCONN && easyConnServer != null;
        boolean wantJpeg = wantYunmo || (wantErya && eryaClient.isJpegMode());

        int w = lockCustom ? preset.streamWidth
                : (wantErya && eryaClient.getNegotiatedWidth() > 0 ? eryaClient.getNegotiatedWidth()
                : (wantYunmo && jpegClusterClient.getNegotiatedWidth() > 0 ? jpegClusterClient.getNegotiatedWidth()
                : (wantEasyConn && easyConnServer.getNegotiatedWidth() > 0 ? easyConnServer.getNegotiatedWidth()
                : preset.streamWidth)));
        int h = lockCustom ? preset.streamHeight
                : (wantErya && eryaClient.getNegotiatedHeight() > 0 ? eryaClient.getNegotiatedHeight()
                : (wantYunmo && jpegClusterClient.getNegotiatedHeight() > 0 ? jpegClusterClient.getNegotiatedHeight()
                : (wantEasyConn && easyConnServer.getNegotiatedHeight() > 0 ? easyConnServer.getNegotiatedHeight()
                : preset.streamHeight)));
        int fps = wantErya && eryaClient.getTargetFps() > 0 ? eryaClient.getTargetFps()
                : (wantEasyConn && easyConnServer.getTargetFps() > 0
                ? Math.max(15, Math.min(30, easyConnServer.getTargetFps()))
                : preset.targetFps);
        int rotDegrees = DiPlayConfigOptimizer.getMirrorRotationDegrees(DiPlayConfigOptimizer.getMirrorRotationMode(context));
        if (w == activeWidth && h == activeHeight && fps == activeFps
                && wantJpeg == activeJpegMode && preset.transport == activeTransport
                && rotDegrees == activeRotationDegrees) {
            return;
        }
        mainHandler.post(() -> {
            synchronized (PhoneScreenMirrorStreamer.this) {
                if (!mirroring || mediaProjection == null) return;
                try {
                    buildVirtualDisplayLocked();
                } catch (Throwable t) {
                    Log.e(TAG, "Restart mirror display failed: " + t.getMessage(), t);
                }
            }
        });
    }

    private void buildVirtualDisplayLocked() throws Exception {
        if (virtualDisplay != null) {
            try { virtualDisplay.setSurface(null); } catch (Exception ignored) {}
        }
        teardownOutputSurfacesOnlyLocked();

        DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
        boolean lockCustom = DiPlayConfigOptimizer.isCustomResolutionEnabled(context);
        boolean useYunmo = preset.transport == DiPlayConfigOptimizer.TRANSPORT_YUNMO && jpegClusterClient != null;
        boolean useErya = preset.transport == DiPlayConfigOptimizer.TRANSPORT_ERYA && eryaClient != null;
        boolean useEasyConn = preset.transport == DiPlayConfigOptimizer.TRANSPORT_EASYCONN && easyConnServer != null;
        boolean useEryaJpeg = useErya && eryaClient.isJpegMode();
        boolean useJpeg = useYunmo || useEryaJpeg;

        int rotMode = DiPlayConfigOptimizer.getMirrorRotationMode(context);
        int rotDegrees = DiPlayConfigOptimizer.getMirrorRotationDegrees(rotMode);
        activeTransport = preset.transport;
        activeJpegMode = useJpeg;
        activeRotationDegrees = rotDegrees;

        if (lockCustom) {
            activeWidth = preset.streamWidth;
            activeHeight = preset.streamHeight;
        } else if (useErya && eryaClient.getNegotiatedWidth() > 0 && eryaClient.getNegotiatedHeight() > 0) {
            activeWidth = eryaClient.getNegotiatedWidth();
            activeHeight = eryaClient.getNegotiatedHeight();
        } else if (useYunmo && jpegClusterClient.getNegotiatedWidth() > 0 && jpegClusterClient.getNegotiatedHeight() > 0) {
            activeWidth = jpegClusterClient.getNegotiatedWidth();
            activeHeight = jpegClusterClient.getNegotiatedHeight();
        } else if (useEasyConn && easyConnServer.getNegotiatedWidth() > 0 && easyConnServer.getNegotiatedHeight() > 0) {
            activeWidth = easyConnServer.getNegotiatedWidth();
            activeHeight = easyConnServer.getNegotiatedHeight();
        } else {
            activeWidth = preset.streamWidth;
            activeHeight = preset.streamHeight;
        }
        if (clusterServer != null) {
            clusterServer.setVideoOutputSize(activeWidth, activeHeight);
        }

        boolean swapCaptureDims = (rotDegrees == 90 || rotDegrees == 270);
        int captureWidth = swapCaptureDims ? activeHeight : activeWidth;
        int captureHeight = swapCaptureDims ? activeWidth : activeHeight;

        Surface captureSurface;
        if (useJpeg) {
            mirrorPipeline.setCustomSink(null);
            int fps = useYunmo
                    ? (jpegClusterClient.getTargetFps() > 0 ? jpegClusterClient.getTargetFps() : 15)
                    : (eryaClient.getTargetFps() > 0 ? eryaClient.getTargetFps() : 15);
            activeFps = fps;
            captureSurface = startJpegCaptureSurface(captureWidth, captureHeight, rotDegrees, fps, useYunmo);
        } else {
            Surface encoderSurface;
            if (useErya) {
                mirrorPipeline.setCustomSink(eryaClient::enqueueH264Frame);
                int eFps = eryaClient.getTargetFps() > 0 ? eryaClient.getTargetFps() : 30;
                activeFps = eFps;
                int eBps = eryaClient.getH264BitrateBps() > 0 ? eryaClient.getH264BitrateBps() : 2_000_000;
                encoderSurface = mirrorPipeline.start(activeWidth, activeHeight, eFps, eBps, eryaClient.isPreferVbr(), 2);
            } else if (useEasyConn) {
                mirrorPipeline.setCustomSink(easyConnServer::enqueueH264Frame);
                int ecFps = Math.max(15, Math.min(30, easyConnServer.getTargetFps() > 0 ? easyConnServer.getTargetFps() : 25));
                activeFps = ecFps;
                int ecBitrate = KoveEasyConnServer.recommendedBitrate(activeWidth, activeHeight, ecFps);
                encoderSurface = mirrorPipeline.start(activeWidth, activeHeight, ecFps, ecBitrate, true, 1);
            } else {
                mirrorPipeline.setCustomSink(null);
                activeFps = CarPlayVirtualPipeline.FPS;
                encoderSurface = mirrorPipeline.start(activeWidth, activeHeight);
            }
            if (rotDegrees != 0) {
                try {
                    surfaceRotator = new MirrorSurfaceRotator(
                            encoderSurface,
                            captureWidth,
                            captureHeight,
                            activeWidth,
                            activeHeight,
                            rotDegrees
                    );
                    captureSurface = surfaceRotator.getInputSurface();
                } catch (Throwable glErr) {
                    Log.w(TAG, "GLES rotator unavailable, falling back to 0deg direct surface: " + glErr.getMessage());
                    captureWidth = activeWidth;
                    captureHeight = activeHeight;
                    activeRotationDegrees = 0;
                    captureSurface = encoderSurface;
                }
            } else {
                captureSurface = encoderSurface;
            }
        }

        if (virtualDisplay != null) {
            virtualDisplay.resize(captureWidth, captureHeight, MIRROR_DPI);
            virtualDisplay.setSurface(captureSurface);
        } else {
            virtualDisplay = mediaProjection.createVirtualDisplay(
                    "MoTouPhoneMirror",
                    captureWidth,
                    captureHeight,
                    MIRROR_DPI,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    captureSurface,
                    null,
                    mainHandler
            );
        }
        String rotSuffix = activeRotationDegrees == 0 ? "" : (" · " + DiPlayConfigOptimizer.getMirrorRotationLabel(rotMode));
        updateState(true, "手机整屏镜像运行中 (" + activeWidth + "×" + activeHeight + (useJpeg ? " JPEG" : " H.264") + rotSuffix + ")");
    }

    private Surface startJpegCaptureSurface(int width, int height, int rotationDegrees, int fps, boolean yunmo) {
        stopJpegCaptureSurface();
        jpegEncoderThread = new HandlerThread("MoTouMirrorJpeg");
        jpegEncoderThread.start();
        jpegEncoderHandler = new Handler(jpegEncoderThread.getLooper());
        jpegImageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        final long minIntervalMs = Math.max(33L, 1000L / Math.max(1, fps));
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(48 * 1024);
        final int[] adaptiveQuality = new int[]{55};
        final Matrix rotMatrix = rotationDegrees != 0 ? new Matrix() : null;
        if (rotMatrix != null) {
            rotMatrix.postRotate(rotationDegrees);
        }

        jpegImageReader.setOnImageAvailableListener(reader -> {
            Image image = null;
            try {
                image = reader.acquireLatestImage();
                if (image == null) return;
                if (yunmo) {
                    if (jpegClusterClient == null || !jpegClusterClient.isConnected() || !jpegClusterClient.canSendNextFrame()) return;
                } else {
                    if (eryaClient == null || !eryaClient.isConnected() || !eryaClient.canSendNextJpeg()) return;
                }
                long now = SystemClock.elapsedRealtime();
                if (now - lastJpegEncodedMs < minIntervalMs) return;
                lastJpegEncodedMs = now;

                Image.Plane[] planes = image.getPlanes();
                if (planes == null || planes.length == 0) return;
                Image.Plane plane = planes[0];
                ByteBuffer buffer = plane.getBuffer();
                int pixelStride = plane.getPixelStride();
                int rowStride = plane.getRowStride();
                int rowPadding = Math.max(0, rowStride - pixelStride * width);
                int bmpW = width + rowPadding / Math.max(1, pixelStride);

                Bitmap rawBmp = jpegReusableBitmap;
                if (rawBmp == null || rawBmp.getWidth() != bmpW || rawBmp.getHeight() != height) {
                    if (rawBmp != null) rawBmp.recycle();
                    rawBmp = Bitmap.createBitmap(bmpW, height, Bitmap.Config.ARGB_8888);
                    jpegReusableBitmap = rawBmp;
                }
                buffer.rewind();
                rawBmp.copyPixelsFromBuffer(buffer);

                Bitmap prepared;
                if (rotMatrix != null) {
                    prepared = Bitmap.createBitmap(rawBmp, 0, 0, width, height, rotMatrix, true);
                } else if (bmpW != width) {
                    prepared = Bitmap.createBitmap(rawBmp, 0, 0, width, height);
                } else {
                    prepared = rawBmp;
                }
                int softBudget = yunmo ? 36 * 1024 : 48 * 1024;
                int hardCeiling = yunmo ? 50 * 1024 : 68 * 1024;
                int minQ = yunmo ? 38 : 42;
                int maxQ = 65;

                baos.reset();
                prepared.compress(Bitmap.CompressFormat.JPEG, adaptiveQuality[0], baos);
                if (baos.size() > hardCeiling && adaptiveQuality[0] > minQ) {
                    adaptiveQuality[0] = minQ;
                    baos.reset();
                    prepared.compress(Bitmap.CompressFormat.JPEG, adaptiveQuality[0], baos);
                } else if (baos.size() > softBudget) {
                    adaptiveQuality[0] = Math.max(minQ, adaptiveQuality[0] - 5);
                } else if (baos.size() < 20 * 1024) {
                    adaptiveQuality[0] = Math.min(maxQ, adaptiveQuality[0] + 2);
                }
                if (prepared != rawBmp) prepared.recycle();

                byte[] jpeg = baos.toByteArray();
                if (yunmo) {
                    if (jpegClusterClient != null) jpegClusterClient.sendJpegFrame(jpeg);
                } else {
                    if (eryaClient != null) eryaClient.sendJpegFrame(jpeg);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Mirror JPEG encode notice: " + t.getMessage());
            } finally {
                if (image != null) {
                    try { image.close(); } catch (Exception ignored) {}
                }
            }
        }, jpegEncoderHandler);
        return jpegImageReader.getSurface();
    }

    private void stopJpegCaptureSurface() {
        if (jpegImageReader != null) {
            try { jpegImageReader.setOnImageAvailableListener(null, null); } catch (Exception ignored) {}
            try { jpegImageReader.close(); } catch (Exception ignored) {}
            jpegImageReader = null;
        }
        if (jpegEncoderThread != null) {
            try { jpegEncoderThread.quitSafely(); } catch (Exception ignored) {}
            jpegEncoderThread = null;
            jpegEncoderHandler = null;
        }
        if (jpegReusableBitmap != null) {
            try { jpegReusableBitmap.recycle(); } catch (Exception ignored) {}
            jpegReusableBitmap = null;
        }
    }

    private void teardownOutputSurfacesOnlyLocked() {
        if (surfaceRotator != null) {
            try { surfaceRotator.release(); } catch (Exception ignored) {}
            surfaceRotator = null;
        }
        stopJpegCaptureSurface();
        mirrorPipeline.stop();
    }

    private void teardownDisplayOnlyLocked() {
        if (virtualDisplay != null) {
            try { virtualDisplay.setSurface(null); } catch (Exception ignored) {}
            try { virtualDisplay.release(); } catch (Exception ignored) {}
            virtualDisplay = null;
        }
        teardownOutputSurfacesOnlyLocked();
    }

    private void stopFromCallback() {
        com.carplay.siqirelay.BridgeService svc = com.carplay.siqirelay.BridgeService.getInstance();
        if (svc != null) {
            svc.stopPhoneMirror();
        } else {
            stop();
        }
    }

    public synchronized void stop() {
        stopping = true;
        mirroring = false;
        if (clusterServer != null) clusterServer.setVideoControlCallback(null);
        if (jpegClusterClient != null) jpegClusterClient.removeListener(this);
        if (easyConnServer != null) easyConnServer.removeListener(this);
        if (eryaClient != null) eryaClient.removeListener(this);
        teardownDisplayOnlyLocked();
        if (mediaProjection != null) {
            try {
                if (projectionCallback != null) mediaProjection.unregisterCallback(projectionCallback);
            } catch (Exception ignored) {}
            try { mediaProjection.stop(); } catch (Exception ignored) {}
            mediaProjection = null;
            projectionCallback = null;
        }
        updateState(false, "手机镜像已停止");
    }

    public void forceKeyframe() {
        mirrorPipeline.requestKeyframe();
    }

    @Override
    public void onVideoClientConnected() {
        mirrorPipeline.requestKeyframe();
    }

    @Override
    public void onVideoClientDisconnected() {}

    @Override
    public void onCongestionNeedKeyframe() {
        mirrorPipeline.requestKeyframe();
    }

    @Override
    public void onJpegClusterConnected(int width, int height, int fps, String label) {
        updateResolutionIfRunning();
    }

    @Override
    public void onJpegClusterDisconnected(String reason) {}

    @Override
    public void onJpegStatusChanged(String status) {}

    @Override
    public void onEasyConnConnected(int width, int height, int fps, String label) {
        updateResolutionIfRunning();
        mirrorPipeline.requestKeyframe();
    }

    @Override
    public void onEasyConnDisconnected(String reason) {}

    @Override
    public void onEasyConnNeedKeyframe() {
        mirrorPipeline.requestKeyframe();
    }

    @Override
    public void onEasyConnStatus(String status) {}

    @Override
    public void onEryaConnected(int width, int height, int fps, int bitrateBps, boolean isH264, boolean preferVbr, String label) {
        updateResolutionIfRunning();
        mirrorPipeline.requestKeyframe();
    }

    @Override
    public void onEryaDisconnected(String reason) {}

    @Override
    public void onEryaStatusChanged(String status) {}

    @Override
    public void onEryaNeedKeyframe() {
        mirrorPipeline.requestKeyframe();
    }

    private void updateState(boolean active, String msg) {
        this.mirroring = active;
        this.statusText = msg;
        for (Listener l : listeners) {
            mainHandler.post(() -> l.onMirrorStateChanged(active, msg));
        }
    }
}
