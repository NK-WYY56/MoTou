package com.carplay.siqirelay.carplay;

import android.app.Presentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.PixelFormat;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.carplay.siqirelay.carlife.CarLifeLocalReceiver;
import com.carplay.siqirelay.kove.KoveClusterServer;
import com.carplay.siqirelay.kove.KoveEasyConnServer;
import com.carplay.siqirelay.kove.KoveJpegClusterClient;
import com.shilapi.xcertplay.SiQiRelayBridge;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Scheme A Virtual Display Streamer for Kove 450RR cluster.
 * Creates a private offscreen Android VirtualDisplay (1280x640) backed by hardware AVC encoder
 * [CarPlayVirtualPipeline], hosts a Presentation SurfaceView for embedded DiPlay, and streams H.264
 * directly to TCP 15456 — leaving the physical phone display completely free or turned off.
 */
public class VirtualDisplayStreamer implements KoveClusterServer.VideoControlCallback, SiQiRelayBridge.VirtualRelayListener {
    private static final String TAG = "VirtualDisplayStreamer";
    private static final int VIRTUAL_DPI = 240;

    private final Context context;
    private final KoveClusterServer clusterServer;
    private final CarPlayVirtualPipeline virtualPipeline;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile CarLifeLocalReceiver carLifeReceiver;
    private volatile KoveJpegClusterClient jpegClusterClient;
    private volatile KoveEasyConnServer easyConnServer;

    private volatile boolean isEnabled = false;
    private volatile int sessionGen = 0;
    private long lastKeyframeRequestMs = 0L;
    private int activeStreamWidth = CarPlayVirtualPipeline.WIDTH;
    private int activeStreamHeight = CarPlayVirtualPipeline.HEIGHT;
    private boolean activeJpegMode = false;

    private VirtualDisplay virtualDisplay;
    private VirtualCarPlayPresentation presentation;
    private ImageReader jpegImageReader;
    private HandlerThread jpegEncoderThread;
    private Handler jpegEncoderHandler;
    private Bitmap jpegReusableBitmap;
    private volatile long lastJpegEncodedMs = 0L;

    public VirtualDisplayStreamer(Context context, KoveClusterServer clusterServer) {
        this.context = context.getApplicationContext();
        this.clusterServer = clusterServer;
        this.virtualPipeline = new CarPlayVirtualPipeline(clusterServer);
    }

    public void setJpegClusterClient(KoveJpegClusterClient client) {
        if (this.jpegClusterClient != null) {
            this.jpegClusterClient.removeListener(jpegClientListener);
        }
        this.jpegClusterClient = client;
        if (client != null) {
            client.addListener(jpegClientListener);
            if (isEnabled && client.isConnected()) {
                final int gen = ++sessionGen;
                mainHandler.post(() -> startVirtualScreenOnMain(gen));
            }
        }
    }

    public void setEasyConnServer(KoveEasyConnServer server) {
        if (this.easyConnServer != null) {
            this.easyConnServer.removeListener(easyConnListener);
        }
        this.easyConnServer = server;
        if (server != null) {
            server.addListener(easyConnListener);
            if (isEnabled && server.isConnected()) {
                final int gen = ++sessionGen;
                mainHandler.post(() -> startVirtualScreenOnMain(gen));
            }
        }
    }

    private final KoveEasyConnServer.Listener easyConnListener = new KoveEasyConnServer.Listener() {
        @Override
        public void onEasyConnConnected(int width, int height, int fps, String label) {
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            if (preset.transport != DiPlayConfigOptimizer.TRANSPORT_EASYCONN || !isEnabled) {
                return;
            }
            final int gen = ++sessionGen;
            Log.i(TAG, "EasyConn connected (" + label + " " + width + "x" + height + "@" + fps + ") -> starting VirtualDisplay gen=" + gen);
            mainHandler.post(() -> startVirtualScreenOnMain(gen));
        }

        @Override
        public void onEasyConnDisconnected(String reason) {
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            if (preset.transport != DiPlayConfigOptimizer.TRANSPORT_EASYCONN) {
                return;
            }
            final int gen = ++sessionGen;
            mainHandler.post(() -> teardownIfCurrentGen(gen));
        }

        @Override
        public void onEasyConnNeedKeyframe() {
            onCongestionNeedKeyframe();
        }

        @Override
        public void onEasyConnStatus(String status) {}
    };

    private boolean isJpegTransport(DiPlayConfigOptimizer.BikePresetSpec preset) {
        return preset.transport == DiPlayConfigOptimizer.TRANSPORT_YUNMO
                || preset.transport == DiPlayConfigOptimizer.TRANSPORT_ERYA;
    }

    private final KoveJpegClusterClient.Listener jpegClientListener = new KoveJpegClusterClient.Listener() {
        @Override
        public void onJpegClusterConnected(int width, int height, int fps, String label) {
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            if (!isJpegTransport(preset) || !isEnabled) {
                return;
            }
            final int gen = ++sessionGen;
            Log.i(TAG, "JPEG cluster connected (" + label + " " + width + "x" + height + "@" + fps + ") -> starting VirtualDisplay JPEG pipeline gen=" + gen);
            mainHandler.post(() -> startVirtualScreenOnMain(gen));
        }

        @Override
        public void onJpegClusterDisconnected(String reason) {
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            if (!isJpegTransport(preset)) {
                return;
            }
            final int gen = ++sessionGen;
            Log.i(TAG, "JPEG cluster disconnected (" + reason + ") -> tearing down VirtualDisplay gen=" + gen);
            mainHandler.post(() -> teardownIfCurrentGen(gen));
        }

        @Override
        public void onJpegStatusChanged(String status) {}
    };

    public void setCarLifeReceiver(CarLifeLocalReceiver receiver) {
        if (this.carLifeReceiver != null) {
            this.carLifeReceiver.removeListener(carLifeStateListener);
        }
        this.carLifeReceiver = receiver;
        if (receiver != null) {
            receiver.addListener(carLifeStateListener);
        }
    }

    private final CarLifeLocalReceiver.Listener carLifeStateListener = new CarLifeLocalReceiver.Listener() {
        @Override
        public void onStateChanged(CarLifeLocalReceiver.State state, String detail) {
            mainHandler.post(() -> {
                if (presentation != null && isCarLifeMode()) {
                    presentation.updateStatus(detail);
                    presentation.setVideoActive(state == CarLifeLocalReceiver.State.STREAMING);
                }
            });
        }

        @Override
        public void onVideoFrame(long frameCount, int width, int height) {
            if (frameCount == 1) {
                mainHandler.post(() -> {
                    if (presentation != null && isCarLifeMode()) {
                        presentation.setVideoActive(true);
                    }
                });
            }
        }
    };

    private boolean isCarLifeMode() {
        return DiPlayConfigOptimizer.getProjectionSourceMode(context) == DiPlayConfigOptimizer.SOURCE_MODE_CARLIFE;
    }

    public void notifySourceModeChanged() {
        mainHandler.post(() -> {
            if (presentation != null) {
                presentation.rebindActiveSurface();
            }
        });
    }

    public synchronized void start() {
        if (isEnabled) return;
        isEnabled = true;
        SiQiRelayBridge.addVirtualRelayListener(this);
        if (clusterServer != null) {
            clusterServer.setVideoControlCallback(this);
            if (clusterServer.isVideoStreamingActive()) {
                onVideoClientConnected();
            }
        }
        Log.i(TAG, "VirtualDisplayStreamer armed (idle until cluster 15456 connects).");
    }

    public synchronized void stop() {
        isEnabled = false;
        sessionGen++;
        SiQiRelayBridge.removeVirtualRelayListener(this);
        if (clusterServer != null) {
            clusterServer.setVideoControlCallback(null);
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            teardownVirtualScreenOnMain();
        } else {
            mainHandler.post(this::teardownVirtualScreenOnMain);
        }
        Log.i(TAG, "VirtualDisplayStreamer stopped.");
    }

    public CarPlayVirtualPipeline getPipeline() {
        return virtualPipeline;
    }

    public boolean isVirtualScreenStreaming() {
        return isEnabled && virtualDisplay != null && (virtualPipeline.isRunning() || activeJpegMode);
    }

    public void updateBorderLayout() {
        mainHandler.post(() -> {
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            boolean lockCustom = DiPlayConfigOptimizer.isCustomResolutionEnabled(context);
            boolean wantJpeg = isJpegTransport(preset);
            boolean wantEasyConn = preset.transport == DiPlayConfigOptimizer.TRANSPORT_EASYCONN && easyConnServer != null;
            int targetW;
            int targetH;
            if (lockCustom) {
                targetW = preset.streamWidth;
                targetH = preset.streamHeight;
            } else if (wantJpeg && jpegClusterClient != null && jpegClusterClient.getNegotiatedWidth() > 0 && jpegClusterClient.getNegotiatedHeight() > 0) {
                targetW = jpegClusterClient.getNegotiatedWidth();
                targetH = jpegClusterClient.getNegotiatedHeight();
            } else if (wantEasyConn && easyConnServer.getNegotiatedWidth() > 0 && easyConnServer.getNegotiatedHeight() > 0) {
                targetW = easyConnServer.getNegotiatedWidth();
                targetH = easyConnServer.getNegotiatedHeight();
            } else {
                targetW = preset.streamWidth;
                targetH = preset.streamHeight;
            }
            if (clusterServer != null) {
                clusterServer.setVideoOutputSize(targetW, targetH);
            }
            if (virtualDisplay != null && (targetW != activeStreamWidth
                    || targetH != activeStreamHeight
                    || wantJpeg != activeJpegMode)) {
                final int gen = ++sessionGen;
                Log.i(TAG, "Stream config changed (" + activeStreamWidth + "x" + activeStreamHeight
                        + " jpeg=" + activeJpegMode + " -> " + targetW + "x" + targetH
                        + " jpeg=" + wantJpeg + "), restarting VirtualDisplay");
                startVirtualScreenOnMain(gen);
                return;
            }
            if (presentation != null) {
                presentation.applyBorderLayout();
            }
        });
    }

    @Override
    public void onVideoClientConnected() {
        if (!isEnabled) return;
        final int gen = ++sessionGen;
        Log.i(TAG, "Cluster 15456 connected -> starting VirtualDisplay 1280x640 offscreen pipeline gen=" + gen);
        mainHandler.post(() -> startVirtualScreenOnMain(gen));
    }

    @Override
    public void onVideoClientDisconnected() {
        final int gen = ++sessionGen;
        Log.i(TAG, "Cluster 15456 disconnected -> tearing down VirtualDisplay pipeline gen=" + gen);
        mainHandler.post(() -> teardownIfCurrentGen(gen));
    }

    @Override
    public synchronized void onCongestionNeedKeyframe() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastKeyframeRequestMs < 1000L) {
            return;
        }
        lastKeyframeRequestMs = now;
        virtualPipeline.requestKeyframe();
        if (isCarLifeMode() && carLifeReceiver != null) {
            carLifeReceiver.requestKeyframe();
        }
    }

    @Override
    public void onSessionStageChanged(String stage, boolean active) {
        mainHandler.post(() -> {
            if (presentation != null) {
                presentation.updateStatus(stage);
            }
        });
    }

    @Override
    public void onMainVideoStreamChanged(boolean active) {
        mainHandler.post(() -> {
            if (presentation != null) {
                presentation.setVideoActive(active);
            }
        });
    }

    private void startVirtualScreenOnMain(int expectedGen) {
        if (!isEnabled || expectedGen != sessionGen) return;
        teardownVirtualScreenOnMain();

        try {
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            boolean lockCustom = DiPlayConfigOptimizer.isCustomResolutionEnabled(context);
            boolean useJpeg = isJpegTransport(preset) && jpegClusterClient != null;
            boolean useEasyConn = preset.transport == DiPlayConfigOptimizer.TRANSPORT_EASYCONN && easyConnServer != null;
            activeJpegMode = useJpeg;
            if (lockCustom) {
                activeStreamWidth = preset.streamWidth;
                activeStreamHeight = preset.streamHeight;
            } else if (useJpeg && jpegClusterClient.getNegotiatedWidth() > 0 && jpegClusterClient.getNegotiatedHeight() > 0) {
                activeStreamWidth = jpegClusterClient.getNegotiatedWidth();
                activeStreamHeight = jpegClusterClient.getNegotiatedHeight();
            } else if (useEasyConn && easyConnServer.getNegotiatedWidth() > 0 && easyConnServer.getNegotiatedHeight() > 0) {
                activeStreamWidth = easyConnServer.getNegotiatedWidth();
                activeStreamHeight = easyConnServer.getNegotiatedHeight();
            } else {
                activeStreamWidth = preset.streamWidth;
                activeStreamHeight = preset.streamHeight;
            }
            if (clusterServer != null) {
                clusterServer.setVideoOutputSize(activeStreamWidth, activeStreamHeight);
            }
            android.view.Surface encoderSurface;
            if (useJpeg) {
                virtualPipeline.setCustomSink(null);
                encoderSurface = startJpegCaptureSurface(activeStreamWidth, activeStreamHeight,
                        jpegClusterClient.getTargetFps() > 0 ? jpegClusterClient.getTargetFps() : 10);
            } else if (useEasyConn) {
                virtualPipeline.setCustomSink(easyConnServer::enqueueH264Frame);
                int ecFps = Math.max(15, Math.min(30, easyConnServer.getTargetFps() > 0 ? easyConnServer.getTargetFps() : 25));
                int ecBitrate = KoveEasyConnServer.recommendedBitrate(activeStreamWidth, activeStreamHeight, ecFps);
                encoderSurface = virtualPipeline.start(activeStreamWidth, activeStreamHeight, ecFps, ecBitrate, true);
            } else {
                virtualPipeline.setCustomSink(null);
                encoderSurface = virtualPipeline.start(activeStreamWidth, activeStreamHeight);
            }
            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) {
                Log.e(TAG, "DisplayManager unavailable!");
                return;
            }
            virtualDisplay = dm.createVirtualDisplay(
                    "KoveCarPlayVirtual",
                    activeStreamWidth,
                    activeStreamHeight,
                    VIRTUAL_DPI,
                    encoderSurface,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                    null,
                    mainHandler
            );
            Display vd = virtualDisplay.getDisplay();
            Context displayCtx = context.createDisplayContext(vd);
            presentation = new VirtualCarPlayPresentation(displayCtx, vd);
            presentation.show();
            Log.i(TAG, "VirtualDisplay + Presentation active displayId=" + vd.getDisplayId() + " (" +
                    activeStreamWidth + "x" + activeStreamHeight + ", jpeg=" + useJpeg + ")");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start VirtualDisplay pipeline: " + t.getMessage(), t);
            teardownVirtualScreenOnMain();
        }
    }

    private android.view.Surface startJpegCaptureSurface(int width, int height, int fps) {
        stopJpegCaptureSurface();
        jpegEncoderThread = new HandlerThread("KoveJpegEncoder");
        jpegEncoderThread.start();
        jpegEncoderHandler = new Handler(jpegEncoderThread.getLooper());
        jpegImageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        final long minIntervalMs = Math.max(33L, 1000L / Math.max(1, fps));
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(48 * 1024);
        final int[] adaptiveQuality = new int[]{55};

        jpegImageReader.setOnImageAvailableListener(reader -> {
            Image image = null;
            try {
                image = reader.acquireLatestImage();
                if (image == null) return;
                KoveJpegClusterClient client = jpegClusterClient;
                if (client == null || !client.isConnected() || !client.canSendNextFrame()) {
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                if (now - lastJpegEncodedMs < minIntervalMs) {
                    return;
                }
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

                Bitmap cropped = (bmpW != width)
                        ? Bitmap.createBitmap(rawBmp, 0, 0, width, height)
                        : rawBmp;
                boolean yunmo = client.isYunmoTransport();
                int softBudget = yunmo ? 36 * 1024 : 48 * 1024;
                int hardCeiling = yunmo ? 50 * 1024 : 68 * 1024;
                int minQ = yunmo ? 38 : 42;
                int maxQ = 65;

                baos.reset();
                cropped.compress(Bitmap.CompressFormat.JPEG, adaptiveQuality[0], baos);
                if (baos.size() > hardCeiling && adaptiveQuality[0] > minQ) {
                    adaptiveQuality[0] = minQ;
                    baos.reset();
                    cropped.compress(Bitmap.CompressFormat.JPEG, adaptiveQuality[0], baos);
                } else if (baos.size() > softBudget) {
                    adaptiveQuality[0] = Math.max(minQ, adaptiveQuality[0] - 5);
                } else if (baos.size() < 20 * 1024) {
                    adaptiveQuality[0] = Math.min(maxQ, adaptiveQuality[0] + 2);
                }
                if (cropped != rawBmp) {
                    cropped.recycle();
                }
                client.sendJpegFrame(baos.toByteArray());
            } catch (Throwable t) {
                Log.w(TAG, "JPEG frame encode error: " + t.getMessage());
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

    private void teardownIfCurrentGen(int expectedGen) {
        if (expectedGen != sessionGen) return;
        teardownVirtualScreenOnMain();
    }

    private void teardownVirtualScreenOnMain() {
        SiQiRelayBridge.setVirtualMainSurface(null);
        if (presentation != null) {
            try { presentation.dismiss(); } catch (Exception ignored) {}
            presentation = null;
        }
        if (virtualDisplay != null) {
            try { virtualDisplay.release(); } catch (Exception ignored) {}
            virtualDisplay = null;
        }
        activeJpegMode = false;
        stopJpegCaptureSurface();
        virtualPipeline.stop();
    }

    private class VirtualCarPlayPresentation extends Presentation {
        private final Handler pulseHandler = new Handler(Looper.getMainLooper());
        private final SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
        private TextureView videoTextureView;
        private Surface videoSurface;
        private LinearLayout waitingOverlay;
        private TextView tvStage;
        private TextView tvClock;
        private boolean videoActive = computeInitialVideoActive();

        private boolean computeInitialVideoActive() {
            if (isCarLifeMode()) {
                return carLifeReceiver != null && carLifeReceiver.getState() == CarLifeLocalReceiver.State.STREAMING;
            }
            return SiQiRelayBridge.isMainVideoActive();
        }

        private final Runnable pulseRunnable = new Runnable() {
            @Override
            public void run() {
                if (!isShowing() || videoActive) return;
                if (tvClock != null) {
                    String prefix = isCarLifeMode() ? "等待本机车联（CarLife 通道） · " : "等待 iPhone 连接 · ";
                    tvClock.setText(prefix + sdf.format(new Date()));
                }
                if (tvStage != null) {
                    tvStage.setText(formatStageLine());
                }
                pulseHandler.postDelayed(this, 750);
            }
        };

        VirtualCarPlayPresentation(Context outerContext, Display display) {
            super(outerContext, display);
        }

        @Override
        protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            Window w = getWindow();
            if (w != null) {
                w.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
            }

            FrameLayout root = new FrameLayout(getContext());
            root.setBackgroundColor(Color.BLACK);

            videoTextureView = new TextureView(getContext());
            videoTextureView.setOpaque(true);
            videoTextureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(SurfaceTexture surfaceTexture, int width, int height) {
                    Log.i(TAG, "VirtualDisplay TextureView ready size=" + width + "x" + height + " -> attaching CarPlay 110 mirror!");
                    releaseVideoSurface();
                    applyVideoTransform(width, height);
                    videoSurface = new Surface(surfaceTexture);
                    attachSurfaceToActiveSource();
                    virtualPipeline.requestKeyframe();
                }

                @Override
                public void onSurfaceTextureSizeChanged(SurfaceTexture surfaceTexture, int width, int height) {
                    Log.i(TAG, "VirtualDisplay TextureView size=" + width + "x" + height);
                    applyVideoTransform(width, height);
                }

                @Override
                public boolean onSurfaceTextureDestroyed(SurfaceTexture surfaceTexture) {
                    Log.i(TAG, "VirtualDisplay TextureView destroyed -> detaching CarPlay mirror");
                    releaseVideoSurface();
                    return true;
                }

                @Override
                public void onSurfaceTextureUpdated(SurfaceTexture surfaceTexture) {}
            });
            root.addView(videoTextureView, buildTextureParams());

            waitingOverlay = new LinearLayout(getContext());
            waitingOverlay.setOrientation(LinearLayout.VERTICAL);
            waitingOverlay.setGravity(Gravity.CENTER);
            waitingOverlay.setBackgroundColor(Color.parseColor("#0C111B"));

            ProgressBar spinner = new ProgressBar(getContext());
            spinner.setIndeterminate(true);
            LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(72, 72);
            spLp.bottomMargin = 24;
            waitingOverlay.addView(spinner, spLp);

            TextView tvTitle = new TextView(getContext());
            tvTitle.setText("摩投 · 等待连接");
            tvTitle.setTextColor(Color.parseColor("#F1F5FC"));
            tvTitle.setTextSize(22f);
            tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
            tvTitle.setGravity(Gravity.CENTER);
            waitingOverlay.addView(tvTitle);

            tvStage = new TextView(getContext());
            tvStage.setText(formatStageLine());
            tvStage.setTextColor(Color.parseColor("#A6C8FF"));
            tvStage.setTextSize(15f);
            tvStage.setGravity(Gravity.CENTER);
            tvStage.setMaxLines(3);
            tvStage.setPadding(36, 14, 36, 8);
            waitingOverlay.addView(tvStage);

            tvClock = new TextView(getContext());
            tvClock.setText("手机可直接锁屏或切换其他应用");
            tvClock.setTextColor(Color.parseColor("#A8B6CA"));
            tvClock.setTextSize(13f);
            tvClock.setGravity(Gravity.CENTER);
            waitingOverlay.addView(tvClock);

            root.addView(waitingOverlay, new FrameLayout.LayoutParams(-1, -1));
            setContentView(root);
            setVideoActive(videoActive);
        }

        private void attachSurfaceToActiveSource() {
            if (videoSurface == null || !videoSurface.isValid()) return;
            if (isCarLifeMode()) {
                SiQiRelayBridge.setVirtualMainSurface(null);
                if (carLifeReceiver != null) {
                    carLifeReceiver.attachOutputSurface(videoSurface);
                }
            } else {
                if (carLifeReceiver != null) {
                    carLifeReceiver.attachOutputSurface(null);
                }
                SiQiRelayBridge.setVirtualMainSurface(videoSurface);
            }
        }

        void rebindActiveSurface() {
            attachSurfaceToActiveSource();
            setVideoActive(computeInitialVideoActive());
            updateStatus(null);
            virtualPipeline.requestKeyframe();
        }

        private void releaseVideoSurface() {
            SiQiRelayBridge.setVirtualMainSurface(null);
            if (carLifeReceiver != null) {
                carLifeReceiver.attachOutputSurface(null);
            }
            if (videoSurface != null) {
                try {
                    videoSurface.release();
                } catch (Exception ignored) {}
                videoSurface = null;
            }
        }

        private FrameLayout.LayoutParams buildTextureParams() {
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            int targetTop = Math.max(0, Math.min(preset.viewportTop, activeStreamHeight - 64));
            int targetH = Math.max(64, Math.min(preset.viewportHeight, activeStreamHeight - targetTop));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    activeStreamWidth,
                    targetH,
                    Gravity.TOP | Gravity.CENTER_HORIZONTAL
            );
            lp.topMargin = targetTop;
            return lp;
        }

        private void applyVideoTransform(int viewW, int viewH) {
            if (videoTextureView == null) return;
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            int w = viewW > 0 ? viewW : activeStreamWidth;
            int h = viewH > 0 ? viewH : preset.viewportHeight;

            Matrix matrix = new Matrix();
            matrix.setScale(preset.overscanX, 1.0f, w * 0.5f, h * 0.5f);
            videoTextureView.setTransform(matrix);
        }

        void applyBorderLayout() {
            if (videoTextureView != null) {
                FrameLayout.LayoutParams target = buildTextureParams();
                android.view.ViewGroup.LayoutParams cur = videoTextureView.getLayoutParams();
                boolean changed = !(cur instanceof FrameLayout.LayoutParams)
                        || cur.width != target.width
                        || cur.height != target.height
                        || ((FrameLayout.LayoutParams) cur).topMargin != target.topMargin;
                if (changed) {
                    videoTextureView.setLayoutParams(target);
                }
                applyVideoTransform(target.width, target.height);
            }
        }

        private String formatStageLine() {
            if (isCarLifeMode()) {
                return carLifeReceiver != null
                        ? carLifeReceiver.getStatusText() + "\n请打开系统自带车联（CarLife 通道）"
                        : "本机 CarLife 通道待启动";
            }
            String stage = SiQiRelayBridge.getSessionStage();
            String hint = SiQiRelayBridge.getLastDiagnosticHint();
            if (!SiQiRelayBridge.hasSession() && hint != null && !hint.isEmpty() && !stage.contains(hint)) {
                return "状态: " + stage + "\n" + hint;
            }
            return "状态: " + stage;
        }

        void updateStatus(String stage) {
            if (tvStage != null && !videoActive) {
                tvStage.setText(formatStageLine());
            }
        }

        void setVideoActive(boolean active) {
            this.videoActive = active;
            if (waitingOverlay != null) {
                waitingOverlay.setVisibility(active ? View.GONE : View.VISIBLE);
            }
            pulseHandler.removeCallbacks(pulseRunnable);
            if (!active && isShowing()) {
                pulseHandler.post(pulseRunnable);
            }
            if (active) {
                virtualPipeline.requestKeyframe();
            }
        }

        @Override
        public void dismiss() {
            pulseHandler.removeCallbacks(pulseRunnable);
            releaseVideoSurface();
            super.dismiss();
        }
    }
}
