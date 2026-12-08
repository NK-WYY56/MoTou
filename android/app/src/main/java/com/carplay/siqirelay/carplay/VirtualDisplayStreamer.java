package com.carplay.siqirelay.carplay;

import android.app.Presentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.PixelFormat;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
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
import com.carplay.siqirelay.kove.KoveEryaClient;
import com.carplay.siqirelay.kove.KoveJpegClusterClient;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Offscreen VirtualDisplay streamer driving local Android CarLife onto motorcycle clusters:
 *  - ThinkerRide (450RR / 450 Rally / 800X): H.264 TCP 15456
 *  - EasyConn (450RR 亿联 / generic PXC): H.264 PXC
 *  - Kove Erya (450RR 曼岛二代 & 凯越 App 投屏): H.264 (TCP/UDP) OR JPEG 420/422 (dynamic per OK reply)
 *  - Yunmo (625X): JPEG TCP 8200
 */
public class VirtualDisplayStreamer implements KoveClusterServer.VideoControlCallback {
    private static final String TAG = "VirtualDisplayStreamer";
    private static final int VIRTUAL_DPI = 240;

    private final Context context;
    private final KoveClusterServer clusterServer;
    private final CarPlayVirtualPipeline virtualPipeline;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile CarLifeLocalReceiver carLifeReceiver;
    private volatile KoveJpegClusterClient jpegClusterClient;
    private volatile KoveEasyConnServer easyConnServer;
    private volatile KoveEryaClient eryaClient;

    private volatile boolean isEnabled = false;
    private volatile int sessionGen = 0;
    private long lastKeyframeRequestMs = 0L;
    private int activeStreamWidth = CarPlayVirtualPipeline.WIDTH;
    private int activeStreamHeight = CarPlayVirtualPipeline.HEIGHT;
    private boolean activeJpegMode = false;
    private int activeTransport = DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE;

    private VirtualDisplay virtualDisplay;
    private VirtualCarLifePresentation presentation;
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

    public void setEryaClient(KoveEryaClient client) {
        if (this.eryaClient != null) {
            this.eryaClient.removeListener(eryaListener);
        }
        this.eryaClient = client;
        if (client != null) {
            client.addListener(eryaListener);
            if (isEnabled && client.isConnected()) {
                final int gen = ++sessionGen;
                mainHandler.post(() -> startVirtualScreenOnMain(gen));
            }
        }
    }

    private final KoveEryaClient.Listener eryaListener = new KoveEryaClient.Listener() {
        @Override
        public void onEryaConnected(int width, int height, int fps, int bitrateBps, boolean isH264, boolean preferVbr, String label) {
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            if (preset.transport != DiPlayConfigOptimizer.TRANSPORT_ERYA || !isEnabled) return;
            final int gen = ++sessionGen;
            Log.i(TAG, "Erya connected (" + label + " " + width + "x" + height + "@" + fps + " h264=" + isH264 + ") -> starting VirtualDisplay gen=" + gen);
            mainHandler.post(() -> startVirtualScreenOnMain(gen));
        }

        @Override
        public void onEryaDisconnected(String reason) {
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            if (preset.transport != DiPlayConfigOptimizer.TRANSPORT_ERYA) return;
            final int gen = ++sessionGen;
            mainHandler.post(() -> teardownIfCurrentGen(gen));
        }

        @Override
        public void onEryaStatusChanged(String status) {}

        @Override
        public void onEryaNeedKeyframe() {
            onCongestionNeedKeyframe();
        }
    };

    private final KoveEasyConnServer.Listener easyConnListener = new KoveEasyConnServer.Listener() {
        @Override
        public void onEasyConnConnected(int width, int height, int fps, String label) {
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            if (preset.transport != DiPlayConfigOptimizer.TRANSPORT_EASYCONN || !isEnabled) return;
            final int gen = ++sessionGen;
            Log.i(TAG, "EasyConn connected (" + label + " " + width + "x" + height + "@" + fps + ") -> starting VirtualDisplay gen=" + gen);
            mainHandler.post(() -> startVirtualScreenOnMain(gen));
        }

        @Override
        public void onEasyConnDisconnected(String reason) {
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            if (preset.transport != DiPlayConfigOptimizer.TRANSPORT_EASYCONN) return;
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

    private final KoveJpegClusterClient.Listener jpegClientListener = new KoveJpegClusterClient.Listener() {
        @Override
        public void onJpegClusterConnected(int width, int height, int fps, String label) {
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            if (preset.transport != DiPlayConfigOptimizer.TRANSPORT_YUNMO || !isEnabled) return;
            final int gen = ++sessionGen;
            Log.i(TAG, "Yunmo JPEG cluster connected (" + label + " " + width + "x" + height + "@" + fps + ") -> starting VirtualDisplay gen=" + gen);
            mainHandler.post(() -> startVirtualScreenOnMain(gen));
        }

        @Override
        public void onJpegClusterDisconnected(String reason) {
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            if (preset.transport != DiPlayConfigOptimizer.TRANSPORT_YUNMO) return;
            final int gen = ++sessionGen;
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
                if (presentation != null) {
                    presentation.updateStatus(detail);
                    presentation.setVideoActive(state == CarLifeLocalReceiver.State.STREAMING);
                }
            });
        }

        private int lastCarLifeW = 0;
        private int lastCarLifeH = 0;

        @Override
        public void onVideoFrame(long frameCount, int width, int height) {
            boolean dimsChanged = width > 0 && height > 0 && (width != lastCarLifeW || height != lastCarLifeH);
            if (dimsChanged) {
                lastCarLifeW = width;
                lastCarLifeH = height;
            }
            if (frameCount == 1 || dimsChanged) {
                mainHandler.post(() -> {
                    if (presentation != null) {
                        presentation.setVideoActive(true);
                        if (dimsChanged) {
                            presentation.applyBorderLayout();
                        }
                    }
                });
            }
        }
    };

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
        if (clusterServer != null) {
            clusterServer.setVideoControlCallback(this);
            if (clusterServer.isVideoStreamingActive()) {
                onVideoClientConnected();
            }
        }
        if (eryaClient != null && eryaClient.isConnected()) {
            final int gen = ++sessionGen;
            mainHandler.post(() -> startVirtualScreenOnMain(gen));
        } else if (easyConnServer != null && easyConnServer.isConnected()) {
            final int gen = ++sessionGen;
            mainHandler.post(() -> startVirtualScreenOnMain(gen));
        } else if (jpegClusterClient != null && jpegClusterClient.isConnected()) {
            final int gen = ++sessionGen;
            mainHandler.post(() -> startVirtualScreenOnMain(gen));
        }
        Log.i(TAG, "VirtualDisplayStreamer armed (idle until cluster connects).");
    }

    public synchronized void stop() {
        isEnabled = false;
        sessionGen++;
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
            boolean wantEryaJpeg = preset.transport == DiPlayConfigOptimizer.TRANSPORT_ERYA
                    && eryaClient != null && eryaClient.isJpegMode();
            boolean wantYunmoJpeg = preset.transport == DiPlayConfigOptimizer.TRANSPORT_YUNMO;
            boolean wantJpeg = wantYunmoJpeg || wantEryaJpeg;
            int[] target = resolveTargetDimensions(preset, lockCustom);
            if (clusterServer != null) {
                clusterServer.setVideoOutputSize(target[0], target[1]);
            }
            if (virtualDisplay != null && (target[0] != activeStreamWidth
                    || target[1] != activeStreamHeight
                    || wantJpeg != activeJpegMode
                    || preset.transport != activeTransport)) {
                final int gen = ++sessionGen;
                startVirtualScreenOnMain(gen);
                return;
            }
            if (presentation != null) {
                presentation.applyBorderLayout();
            }
        });
    }

    private int[] resolveTargetDimensions(DiPlayConfigOptimizer.BikePresetSpec preset, boolean lockCustom) {
        if (lockCustom) {
            return new int[]{preset.streamWidth, preset.streamHeight};
        }
        if (preset.transport == DiPlayConfigOptimizer.TRANSPORT_ERYA && eryaClient != null
                && eryaClient.getNegotiatedWidth() > 0 && eryaClient.getNegotiatedHeight() > 0) {
            return new int[]{eryaClient.getNegotiatedWidth(), eryaClient.getNegotiatedHeight()};
        }
        if (preset.transport == DiPlayConfigOptimizer.TRANSPORT_YUNMO && jpegClusterClient != null
                && jpegClusterClient.getNegotiatedWidth() > 0 && jpegClusterClient.getNegotiatedHeight() > 0) {
            return new int[]{jpegClusterClient.getNegotiatedWidth(), jpegClusterClient.getNegotiatedHeight()};
        }
        if (preset.transport == DiPlayConfigOptimizer.TRANSPORT_EASYCONN && easyConnServer != null
                && easyConnServer.getNegotiatedWidth() > 0 && easyConnServer.getNegotiatedHeight() > 0) {
            return new int[]{easyConnServer.getNegotiatedWidth(), easyConnServer.getNegotiatedHeight()};
        }
        return new int[]{preset.streamWidth, preset.streamHeight};
    }

    @Override
    public void onVideoClientConnected() {
        if (!isEnabled) return;
        final int gen = ++sessionGen;
        Log.i(TAG, "Cluster 15456 connected -> starting VirtualDisplay pipeline gen=" + gen);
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
        long now = SystemClock.elapsedRealtime();
        if (now - lastKeyframeRequestMs < 800L) {
            return;
        }
        lastKeyframeRequestMs = now;
        virtualPipeline.requestKeyframe();
        if (carLifeReceiver != null) {
            carLifeReceiver.requestKeyframe();
        }
    }

    private void startVirtualScreenOnMain(int expectedGen) {
        if (!isEnabled || expectedGen != sessionGen) return;
        teardownVirtualScreenOnMain();

        try {
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            boolean lockCustom = DiPlayConfigOptimizer.isCustomResolutionEnabled(context);
            boolean useYunmo = preset.transport == DiPlayConfigOptimizer.TRANSPORT_YUNMO && jpegClusterClient != null;
            boolean useEasyConn = preset.transport == DiPlayConfigOptimizer.TRANSPORT_EASYCONN && easyConnServer != null;
            boolean useErya = preset.transport == DiPlayConfigOptimizer.TRANSPORT_ERYA && eryaClient != null;
            boolean useEryaJpeg = useErya && eryaClient.isJpegMode();
            boolean useJpeg = useYunmo || useEryaJpeg;

            activeTransport = preset.transport;
            activeJpegMode = useJpeg;
            int[] dims = resolveTargetDimensions(preset, lockCustom);
            activeStreamWidth = dims[0];
            activeStreamHeight = dims[1];
            if (clusterServer != null) {
                clusterServer.setVideoOutputSize(activeStreamWidth, activeStreamHeight);
            }

            Surface encoderSurface;
            if (useYunmo) {
                virtualPipeline.setCustomSink(null);
                int fps = jpegClusterClient.getTargetFps() > 0 ? jpegClusterClient.getTargetFps() : 10;
                encoderSurface = startJpegCaptureSurface(activeStreamWidth, activeStreamHeight, fps, true);
            } else if (useEryaJpeg) {
                virtualPipeline.setCustomSink(null);
                int fps = eryaClient.getTargetFps() > 0 ? eryaClient.getTargetFps() : 15;
                encoderSurface = startJpegCaptureSurface(activeStreamWidth, activeStreamHeight, fps, false);
            } else if (useErya) {
                virtualPipeline.setCustomSink(eryaClient::enqueueH264Frame);
                int fps = eryaClient.getTargetFps() > 0 ? eryaClient.getTargetFps() : 30;
                int bps = eryaClient.getH264BitrateBps() > 0 ? eryaClient.getH264BitrateBps() : 2_000_000;
                // Spec: CBR normally, 1280x640 uses VBR, KEY_I_FRAME_INTERVAL = 2s
                encoderSurface = virtualPipeline.start(activeStreamWidth, activeStreamHeight, fps, bps, eryaClient.isPreferVbr(), 2);
            } else if (useEasyConn) {
                virtualPipeline.setCustomSink(easyConnServer::enqueueH264Frame);
                int ecFps = Math.max(15, Math.min(30, easyConnServer.getTargetFps() > 0 ? easyConnServer.getTargetFps() : 25));
                int ecBitrate = KoveEasyConnServer.recommendedBitrate(activeStreamWidth, activeStreamHeight, ecFps);
                encoderSurface = virtualPipeline.start(activeStreamWidth, activeStreamHeight, ecFps, ecBitrate, true, 1);
            } else {
                virtualPipeline.setCustomSink(null);
                if (activeStreamWidth < activeStreamHeight) {
                    int portraitBitrate = Math.max(1_200_000, Math.min(2_500_000, activeStreamWidth * activeStreamHeight * 3));
                    encoderSurface = virtualPipeline.start(activeStreamWidth, activeStreamHeight, 30, portraitBitrate, false, 1);
                } else {
                    encoderSurface = virtualPipeline.start(activeStreamWidth, activeStreamHeight);
                }
            }

            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) {
                Log.e(TAG, "DisplayManager unavailable!");
                return;
            }
            virtualDisplay = dm.createVirtualDisplay(
                    "MoTouVirtualDisplay",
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
            presentation = new VirtualCarLifePresentation(displayCtx, vd);
            presentation.show();
            Log.i(TAG, "VirtualDisplay + Presentation active displayId=" + vd.getDisplayId() + " ("
                    + activeStreamWidth + "x" + activeStreamHeight + ", transport=" + activeTransport
                    + ", jpeg=" + useJpeg + ")");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start VirtualDisplay pipeline: " + t.getMessage(), t);
            teardownVirtualScreenOnMain();
        }
    }

    private Surface startJpegCaptureSurface(int width, int height, int fps, boolean yunmo) {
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
                if (yunmo) {
                    KoveJpegClusterClient client = jpegClusterClient;
                    if (client == null || !client.isConnected() || !client.canSendNextFrame()) return;
                } else {
                    KoveEryaClient ec = eryaClient;
                    if (ec == null || !ec.isConnected() || !ec.canSendNextJpeg()) return;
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

                Bitmap cropped = (bmpW != width)
                        ? Bitmap.createBitmap(rawBmp, 0, 0, width, height)
                        : rawBmp;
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
                if (cropped != rawBmp) cropped.recycle();

                byte[] jpeg = baos.toByteArray();
                if (yunmo) {
                    if (jpegClusterClient != null) jpegClusterClient.sendJpegFrame(jpeg);
                } else {
                    if (eryaClient != null) eryaClient.sendJpegFrame(jpeg);
                }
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

    private class VirtualCarLifePresentation extends Presentation {
        private final Handler pulseHandler = new Handler(Looper.getMainLooper());
        private final SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
        private TextureView videoTextureView;
        private Surface videoSurface;
        private LinearLayout waitingOverlay;
        private TextView tvStage;
        private TextView tvClock;
        private boolean videoActive = computeInitialVideoActive();

        private boolean computeInitialVideoActive() {
            return carLifeReceiver != null && carLifeReceiver.getState() == CarLifeLocalReceiver.State.STREAMING;
        }

        private final Runnable pulseRunnable = new Runnable() {
            @Override
            public void run() {
                if (!isShowing() || videoActive) return;
                if (tvClock != null) {
                    tvClock.setText("等待本机车联（CarLife 通道） · " + sdf.format(new Date()));
                }
                if (tvStage != null) {
                    tvStage.setText(formatStageLine());
                }
                pulseHandler.postDelayed(this, 750);
            }
        };

        VirtualCarLifePresentation(Context outerContext, Display display) {
            super(outerContext, display);
        }

        @Override
        protected void onCreate(Bundle savedInstanceState) {
            requestWindowFeature(Window.FEATURE_NO_TITLE);
            super.onCreate(savedInstanceState);
            Window w = getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(Color.BLACK));
                w.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
                w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            }

            FrameLayout root = new FrameLayout(getContext());
            root.setBackgroundColor(Color.BLACK);

            videoTextureView = new TextureView(getContext());
            videoTextureView.setOpaque(true);
            videoTextureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(SurfaceTexture surfaceTexture, int width, int height) {
                    releaseVideoSurface();
                    applyVideoTransform(width, height);
                    videoSurface = new Surface(surfaceTexture);
                    attachSurfaceToActiveSource();
                    virtualPipeline.requestKeyframe();
                }

                @Override
                public void onSurfaceTextureSizeChanged(SurfaceTexture surfaceTexture, int width, int height) {
                    applyVideoTransform(width, height);
                }

                @Override
                public boolean onSurfaceTextureDestroyed(SurfaceTexture surfaceTexture) {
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
            LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(64, 64);
            spLp.bottomMargin = 16;
            waitingOverlay.addView(spinner, spLp);

            TextView tvTitle = new TextView(getContext());
            tvTitle.setText("摩投 · 等待车联画面");
            tvTitle.setTextColor(Color.parseColor("#F1F5FC"));
            tvTitle.setTextSize(20f);
            tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
            tvTitle.setGravity(Gravity.CENTER);
            waitingOverlay.addView(tvTitle);

            tvStage = new TextView(getContext());
            tvStage.setText(formatStageLine());
            tvStage.setTextColor(Color.parseColor("#A6C8FF"));
            tvStage.setTextSize(14f);
            tvStage.setGravity(Gravity.CENTER);
            tvStage.setMaxLines(3);
            tvStage.setPadding(24, 10, 24, 6);
            waitingOverlay.addView(tvStage);

            tvClock = new TextView(getContext());
            tvClock.setText("请打开系统自带车联（CarLife 通道）或切至手机镜像");
            tvClock.setTextColor(Color.parseColor("#A8B6CA"));
            tvClock.setTextSize(12f);
            tvClock.setGravity(Gravity.CENTER);
            waitingOverlay.addView(tvClock);

            root.addView(waitingOverlay, new FrameLayout.LayoutParams(-1, -1));
            setContentView(root, new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT));
            if (w != null) {
                w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            }
            setVideoActive(videoActive);
        }

        private void attachSurfaceToActiveSource() {
            if (videoSurface == null || !videoSurface.isValid()) return;
            if (carLifeReceiver != null) {
                carLifeReceiver.attachOutputSurface(videoSurface);
            }
        }

        void rebindActiveSurface() {
            attachSurfaceToActiveSource();
            setVideoActive(computeInitialVideoActive());
            updateStatus(null);
            virtualPipeline.requestKeyframe();
        }

        private void releaseVideoSurface() {
            if (carLifeReceiver != null) {
                carLifeReceiver.attachOutputSurface(null);
            }
            if (videoSurface != null) {
                try { videoSurface.release(); } catch (Exception ignored) {}
                videoSurface = null;
            }
        }

        private FrameLayout.LayoutParams buildTextureParams() {
            DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(context);
            boolean lockCustom = DiPlayConfigOptimizer.isCustomResolutionEnabled(context);
            int targetTop;
            int targetH;
            if (!lockCustom && preset.transport != DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE) {
                targetTop = 0;
                targetH = activeStreamHeight;
            } else {
                targetTop = Math.max(0, Math.min(preset.viewportTop, activeStreamHeight - 64));
                targetH = Math.max(64, Math.min(preset.viewportHeight, activeStreamHeight - targetTop));
            }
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
            int h = viewH > 0 ? viewH : activeStreamHeight;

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
            return carLifeReceiver != null
                    ? carLifeReceiver.getStatusText() + "\n请打开系统自带车联（CarLife 通道）"
                    : "本机 CarLife 通道待启动";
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
