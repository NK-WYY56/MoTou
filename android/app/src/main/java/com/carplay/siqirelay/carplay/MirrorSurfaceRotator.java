package com.carplay.siqirelay.carplay;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Hardware-accelerated EGL14 + GLES 2.0 OES SurfaceTexture rotator that sits between
 * MediaProjection's VirtualDisplay and MediaCodec's input Surface when the user selects
 * a custom 90° / 180° / 270° mirror rotation. Zero-copy GPU blit (~0.5ms/frame).
 */
public final class MirrorSurfaceRotator implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "MirrorSurfaceRotator";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private static final String VERTEX_SHADER =
            "uniform mat4 uTexMatrix;\n" +
            "attribute vec4 aPosition;\n" +
            "attribute vec4 aTexCoord;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "    gl_Position = aPosition;\n" +
            "    vTexCoord = (uTexMatrix * aTexCoord).xy;\n" +
            "}\n";

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vTexCoord;\n" +
            "uniform samplerExternalOES sTexture;\n" +
            "void main() {\n" +
            "    gl_FragColor = texture2D(sTexture, vTexCoord);\n" +
            "}\n";

    // Full-screen quad in NDC (GL_TRIANGLE_STRIP): BL, BR, TL, TR
    private static final float[] QUAD_POSITIONS = {
            -1.0f, -1.0f,
             1.0f, -1.0f,
            -1.0f,  1.0f,
             1.0f,  1.0f
    };

    private final int outputWidth;
    private final int outputHeight;
    private final AtomicInteger rotationDegrees;
    private final AtomicBoolean released = new AtomicBoolean(false);

    private HandlerThread glThread;
    private Handler glHandler;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private int program = 0;
    private int oesTexId = 0;
    private int aPositionLoc = -1;
    private int aTexCoordLoc = -1;
    private int uTexMatrixLoc = -1;

    private FloatBuffer posBuffer;
    private FloatBuffer texBuffer;
    private int bufferedRotation = -1;
    private final float[] stMatrix = new float[16];

    private SurfaceTexture surfaceTexture;
    private Surface inputSurface;

    /**
     * Returns GL_TRIANGLE_STRIP texture coordinates (BL, BR, TL, TR) for the requested clockwise
     * rotation in degrees (0 / 90 / 180 / 270), matching SurfaceTexture.getTransformMatrix space
     * where (0,0) is image bottom-left and (0,1) is image top-left.
     */
    public static float[] texCoordsForRotation(int degrees) {
        int norm = ((degrees % 360) + 360) % 360;
        if (norm == 90) {
            return new float[]{
                    1.0f, 0.0f, // BL <- Image BR
                    1.0f, 1.0f, // BR <- Image TR
                    0.0f, 0.0f, // TL <- Image BL
                    0.0f, 1.0f  // TR <- Image TL
            };
        } else if (norm == 180) {
            return new float[]{
                    1.0f, 1.0f, // BL <- Image TR
                    0.0f, 1.0f, // BR <- Image TL
                    1.0f, 0.0f, // TL <- Image BR
                    0.0f, 0.0f  // TR <- Image BL
            };
        } else if (norm == 270) {
            return new float[]{
                    0.0f, 1.0f, // BL <- Image TL
                    0.0f, 0.0f, // BR <- Image BL
                    1.0f, 1.0f, // TL <- Image TR
                    1.0f, 0.0f  // TR <- Image BR
            };
        }
        return new float[]{
                0.0f, 0.0f, // BL <- Image BL
                1.0f, 0.0f, // BR <- Image BR
                0.0f, 1.0f, // TL <- Image TL
                1.0f, 1.0f  // TR <- Image TR
        };
    }

    public MirrorSurfaceRotator(
            Surface encoderInputSurface,
            int inputWidth,
            int inputHeight,
            int outputWidth,
            int outputHeight,
            int rotationDegrees
    ) throws Exception {
        this.outputWidth = Math.max(2, outputWidth);
        this.outputHeight = Math.max(2, outputHeight);
        this.rotationDegrees = new AtomicInteger(((rotationDegrees % 360) + 360) % 360);

        glThread = new HandlerThread("MoTouMirrorGL");
        glThread.start();
        glHandler = new Handler(glThread.getLooper());

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Throwable> initErr = new AtomicReference<>();
        glHandler.post(() -> {
            try {
                initOnGlThread(encoderInputSurface, Math.max(2, inputWidth), Math.max(2, inputHeight));
            } catch (Throwable t) {
                initErr.set(t);
                releaseOnGlThread();
            } finally {
                latch.countDown();
            }
        });

        if (!latch.await(3, TimeUnit.SECONDS)) {
            release();
            throw new IllegalStateException("MirrorSurfaceRotator EGL init timeout");
        }
        Throwable err = initErr.get();
        if (err != null) {
            release();
            if (err instanceof Exception) throw (Exception) err;
            throw new RuntimeException(err);
        }
    }

    public Surface getInputSurface() {
        return inputSurface;
    }

    public void setRotationDegrees(int degrees) {
        rotationDegrees.set(((degrees % 360) + 360) % 360);
    }

    private void initOnGlThread(Surface encoderSurface, int inputW, int inputH) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new IllegalStateException("eglGetDisplay failed");
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw new IllegalStateException("eglInitialize failed");
        }

        EGLConfig config = chooseEglConfig(true);
        if (config == null) {
            config = chooseEglConfig(false);
        }
        if (config == null) {
            throw new IllegalStateException("No suitable EGLConfig found");
        }

        int[] ctxAttribs = {
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
        };
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
        if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) {
            throw new IllegalStateException("eglCreateContext failed");
        }

        int[] surfAttribs = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, encoderSurface, surfAttribs, 0);
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            throw new IllegalStateException("eglCreateWindowSurface failed");
        }

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw new IllegalStateException("eglMakeCurrent failed");
        }

        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition");
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord");
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix");

        int[] texIds = new int[1];
        GLES20.glGenTextures(1, texIds, 0);
        oesTexId = texIds[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        posBuffer = toFloatBuffer(QUAD_POSITIONS);
        updateTexBufferIfNeeded(rotationDegrees.get());

        surfaceTexture = new SurfaceTexture(oesTexId);
        surfaceTexture.setDefaultBufferSize(inputW, inputH);
        surfaceTexture.setOnFrameAvailableListener(this, glHandler);
        inputSurface = new Surface(surfaceTexture);
        Log.i(TAG, "MirrorSurfaceRotator ready: in=" + inputW + "x" + inputH
                + " -> out=" + outputWidth + "x" + outputHeight + " rot=" + rotationDegrees.get() + "deg");
    }

    private EGLConfig chooseEglConfig(boolean requireRecordable) {
        int[] attribs = requireRecordable
                ? new int[]{
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL_RECORDABLE_ANDROID, 1,
                        EGL14.EGL_NONE
                }
                : new int[]{
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_NONE
                };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
            return configs[0];
        }
        return null;
    }

    private void updateTexBufferIfNeeded(int degrees) {
        if (texBuffer == null || bufferedRotation != degrees) {
            texBuffer = toFloatBuffer(texCoordsForRotation(degrees));
            bufferedRotation = degrees;
        }
    }

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
        if (released.get() || eglDisplay == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) {
            return;
        }
        try {
            st.updateTexImage();
            st.getTransformMatrix(stMatrix);

            updateTexBufferIfNeeded(rotationDegrees.get());

            GLES20.glViewport(0, 0, outputWidth, outputHeight);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            GLES20.glUseProgram(program);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
            GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, stMatrix, 0);

            posBuffer.position(0);
            GLES20.glEnableVertexAttribArray(aPositionLoc);
            GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, posBuffer);

            texBuffer.position(0);
            GLES20.glEnableVertexAttribArray(aTexCoordLoc);
            GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texBuffer);

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

            GLES20.glDisableVertexAttribArray(aPositionLoc);
            GLES20.glDisableVertexAttribArray(aTexCoordLoc);

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, st.getTimestamp());
            EGL14.eglSwapBuffers(eglDisplay, eglSurface);
        } catch (Throwable t) {
            Log.w(TAG, "GLES mirror frame render notice: " + t.getMessage());
        }
    }

    public void release() {
        if (!released.compareAndSet(false, true)) {
            return;
        }
        Handler h = glHandler;
        HandlerThread t = glThread;
        if (h != null && t != null && t.isAlive()) {
            if (Thread.currentThread() == t) {
                releaseOnGlThread();
            } else {
                CountDownLatch latch = new CountDownLatch(1);
                h.post(() -> {
                    try {
                        releaseOnGlThread();
                    } finally {
                        latch.countDown();
                    }
                });
                try {
                    latch.await(1500, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            try {
                t.quitSafely();
            } catch (Exception ignored) {}
        }
        glHandler = null;
        glThread = null;
    }

    private void releaseOnGlThread() {
        if (surfaceTexture != null) {
            try { surfaceTexture.setOnFrameAvailableListener(null); } catch (Exception ignored) {}
        }
        if (inputSurface != null) {
            try { inputSurface.release(); } catch (Exception ignored) {}
            inputSurface = null;
        }
        if (surfaceTexture != null) {
            try { surfaceTexture.release(); } catch (Exception ignored) {}
            surfaceTexture = null;
        }
        if (program != 0) {
            try { GLES20.glDeleteProgram(program); } catch (Exception ignored) {}
            program = 0;
        }
        if (oesTexId != 0) {
            try { GLES20.glDeleteTextures(1, new int[]{oesTexId}, 0); } catch (Exception ignored) {}
            oesTexId = 0;
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            } catch (Exception ignored) {}
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                try { EGL14.eglDestroySurface(eglDisplay, eglSurface); } catch (Exception ignored) {}
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                try { EGL14.eglDestroyContext(eglDisplay, eglContext); } catch (Exception ignored) {}
                eglContext = EGL14.EGL_NO_CONTEXT;
            }
            try { EGL14.eglTerminate(eglDisplay); } catch (Exception ignored) {}
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
    }

    private static FloatBuffer toFloatBuffer(float[] data) {
        FloatBuffer buf = ByteBuffer.allocateDirect(data.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        buf.put(data);
        buf.position(0);
        return buf;
    }

    private static int createProgram(String vertexSrc, String fragmentSrc) {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc);
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc);
        int prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, vs);
        GLES20.glAttachShader(prog, fs);
        GLES20.glLinkProgram(prog);
        int[] linkStatus = new int[1];
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        if (linkStatus[0] != GLES20.GL_TRUE) {
            String log = GLES20.glGetProgramInfoLog(prog);
            GLES20.glDeleteProgram(prog);
            throw new IllegalStateException("GLES program link failed: " + log);
        }
        return prog;
    }

    private static int compileShader(int type, String src) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, src);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IllegalStateException("GLES shader compile failed: " + log);
        }
        return shader;
    }
}
