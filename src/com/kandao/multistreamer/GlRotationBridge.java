package com.kandao.multistreamer;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Puente hardware en GPU (OpenGL ES 2.0 + EGL_ANDROID_presentation_time) entre
 * Camera2 (SurfaceTexture OES) y MediaCodec (createInputSurface).
 *
 * Permite rotar cada stream (0 / 90 / 180 / 270 grados) en caliente con 0% CPU
 * y sin reiniciar la sesión de Camera2 ni el encoder H.264.
 */
public class GlRotationBridge {

    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private static final String VERTEX_SHADER =
            "uniform mat4 uMVPMatrix;\n" +
            "uniform mat4 uSTMatrix;\n" +
            "attribute vec4 aPosition;\n" +
            "attribute vec4 aTextureCoord;\n" +
            "varying vec2 vTextureCoord;\n" +
            "void main() {\n" +
            "  gl_Position = uMVPMatrix * aPosition;\n" +
            "  vTextureCoord = (uSTMatrix * aTextureCoord).xy;\n" +
            "}\n";

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vTextureCoord;\n" +
            "uniform samplerExternalOES sTexture;\n" +
            "void main() {\n" +
            "  gl_FragColor = texture2D(sTexture, vTextureCoord);\n" +
            "}\n";

    private static final float[] QUAD_POS = {
            -1.0f, -1.0f,
             1.0f, -1.0f,
            -1.0f,  1.0f,
             1.0f,  1.0f,
    };

    private static final float[] QUAD_UV = {
            0.0f, 0.0f,
            1.0f, 0.0f,
            0.0f, 1.0f,
            1.0f, 1.0f,
    };

    private final Surface mEncoderSurface;
    private final int mWidth;
    private final int mHeight;
    private volatile int mRotationDeg = 0;
    private volatile boolean mReleased = false;

    private HandlerThread mThread;
    private Handler mHandler;

    private EGLDisplay mEglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext mEglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface mEglSurface = EGL14.EGL_NO_SURFACE;

    private int mProgram = 0;
    private int mTextureId = 0;
    private int muMVPMatrixHandle = -1;
    private int muSTMatrixHandle = -1;
    private int maPositionHandle = -1;
    private int maTextureHandle = -1;

    private final FloatBuffer mPosBuffer;
    private final FloatBuffer mUvBuffer;
    private final float[] mStMatrix = new float[16];
    private final float[] mMvpMatrix = new float[16];

    private SurfaceTexture mSurfaceTexture;
    private Surface mCameraInputSurface;

    public GlRotationBridge(Surface encoderSurface, int width, int height, int initialRotationDeg) {
        this.mEncoderSurface = encoderSurface;
        this.mWidth = width;
        this.mHeight = height;
        this.mRotationDeg = normalizeRotation(initialRotationDeg);

        mPosBuffer = ByteBuffer.allocateDirect(QUAD_POS.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        mPosBuffer.put(QUAD_POS).position(0);

        mUvBuffer = ByteBuffer.allocateDirect(QUAD_UV.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        mUvBuffer.put(QUAD_UV).position(0);
    }

    public static int normalizeRotation(int deg) {
        int r = ((deg % 360) + 360) % 360;
        if (r >= 45 && r < 135) return 90;
        if (r >= 135 && r < 225) return 180;
        if (r >= 225 && r < 315) return 270;
        return 0;
    }

    public void setRotationDegrees(int deg) {
        this.mRotationDeg = normalizeRotation(deg);
    }

    public int getRotationDegrees() {
        return mRotationDeg;
    }

    public Surface startAndGetCameraSurface(String name) throws Exception {
        mThread = new HandlerThread("GlRot-" + name);
        mThread.start();
        mHandler = new Handler(mThread.getLooper());

        final CountDownLatch latch = new CountDownLatch(1);
        final Exception[] initErr = new Exception[1];

        mHandler.post(() -> {
            try {
                initEglAndGl();
            } catch (Exception e) {
                initErr[0] = e;
            } finally {
                latch.countDown();
            }
        });

        if (!latch.await(5, TimeUnit.SECONDS)) {
            release();
            throw new RuntimeException("Timeout inicializando GlRotationBridge");
        }
        if (initErr[0] != null) {
            release();
            throw initErr[0];
        }
        return mCameraInputSurface;
    }

    private void initEglAndGl() {
        mEglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (mEglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new RuntimeException("eglGetDisplay failed");
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(mEglDisplay, version, 0, version, 1)) {
            throw new RuntimeException("eglInitialize failed");
        }

        int[] attribList = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(mEglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            throw new RuntimeException("eglChooseConfig failed");
        }

        int[] ctxAttribs = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
        mEglContext = EGL14.eglCreateContext(mEglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
        if (mEglContext == EGL14.EGL_NO_CONTEXT) {
            throw new RuntimeException("eglCreateContext failed");
        }

        int[] surfaceAttribs = { EGL14.EGL_NONE };
        mEglSurface = EGL14.eglCreateWindowSurface(mEglDisplay, configs[0], mEncoderSurface, surfaceAttribs, 0);
        if (mEglSurface == EGL14.EGL_NO_SURFACE) {
            throw new RuntimeException("eglCreateWindowSurface failed");
        }

        if (!EGL14.eglMakeCurrent(mEglDisplay, mEglSurface, mEglSurface, mEglContext)) {
            throw new RuntimeException("eglMakeCurrent failed");
        }

        mProgram = createProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        maPositionHandle = GLES20.glGetAttribLocation(mProgram, "aPosition");
        maTextureHandle = GLES20.glGetAttribLocation(mProgram, "aTextureCoord");
        muMVPMatrixHandle = GLES20.glGetUniformLocation(mProgram, "uMVPMatrix");
        muSTMatrixHandle = GLES20.glGetUniformLocation(mProgram, "uSTMatrix");

        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        mTextureId = textures[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTextureId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        mSurfaceTexture = new SurfaceTexture(mTextureId);
        mSurfaceTexture.setDefaultBufferSize(mWidth, mHeight);
        mSurfaceTexture.setOnFrameAvailableListener(st -> onFrameAvailable(), mHandler);
        mCameraInputSurface = new Surface(mSurfaceTexture);
    }

    private void onFrameAvailable() {
        if (mReleased || mSurfaceTexture == null) return;
        try {
            if (!EGL14.eglMakeCurrent(mEglDisplay, mEglSurface, mEglSurface, mEglContext)) {
                android.util.Log.e("GlRotationBridge", "eglMakeCurrent failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
                return;
            }
            mSurfaceTexture.updateTexImage();
            mSurfaceTexture.getTransformMatrix(mStMatrix);

            GLES20.glViewport(0, 0, mWidth, mHeight);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            Matrix.setIdentityM(mMvpMatrix, 0);
            int rot = mRotationDeg;
            if (rot != 0) {
                // Rotación horaria visual (90° = -90° en coordenadas OpenGL Z)
                Matrix.rotateM(mMvpMatrix, 0, -rot, 0f, 0f, 1f);
            }

            GLES20.glUseProgram(mProgram);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTextureId);

            mPosBuffer.position(0);
            GLES20.glVertexAttribPointer(maPositionHandle, 2, GLES20.GL_FLOAT, false, 0, mPosBuffer);
            GLES20.glEnableVertexAttribArray(maPositionHandle);

            mUvBuffer.position(0);
            GLES20.glVertexAttribPointer(maTextureHandle, 2, GLES20.GL_FLOAT, false, 0, mUvBuffer);
            GLES20.glEnableVertexAttribArray(maTextureHandle);

            GLES20.glUniformMatrix4fv(muMVPMatrixHandle, 1, false, mMvpMatrix, 0);
            GLES20.glUniformMatrix4fv(muSTMatrixHandle, 1, false, mStMatrix, 0);

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

            EGLExt.eglPresentationTimeANDROID(mEglDisplay, mEglSurface, mSurfaceTexture.getTimestamp());
            if (!EGL14.eglSwapBuffers(mEglDisplay, mEglSurface)) {
                android.util.Log.e("GlRotationBridge", "eglSwapBuffers failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
            }
        } catch (Throwable t) {
            android.util.Log.e("GlRotationBridge", "onFrameAvailable error", t);
        }
    }

    public void release() {
        if (mReleased) return;
        mReleased = true;
        Handler h = mHandler;
        HandlerThread t = mThread;
        if (h != null && t != null && t.isAlive()) {
            CountDownLatch latch = new CountDownLatch(1);
            h.post(() -> {
                releaseGlOnThread();
                latch.countDown();
            });
            try { latch.await(1500, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
            t.quitSafely();
        } else {
            releaseGlOnThread();
        }
        mHandler = null;
        mThread = null;
    }

    private void releaseGlOnThread() {
        try {
            if (mCameraInputSurface != null) {
                mCameraInputSurface.release();
                mCameraInputSurface = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (mSurfaceTexture != null) {
                mSurfaceTexture.setOnFrameAvailableListener(null);
                mSurfaceTexture.release();
                mSurfaceTexture = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (mTextureId != 0) {
                GLES20.glDeleteTextures(1, new int[]{mTextureId}, 0);
                mTextureId = 0;
            }
            if (mProgram != 0) {
                GLES20.glDeleteProgram(mProgram);
                mProgram = 0;
            }
        } catch (Throwable ignored) {}
        try {
            if (mEglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(mEglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (mEglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(mEglDisplay, mEglSurface);
                    mEglSurface = EGL14.EGL_NO_SURFACE;
                }
                if (mEglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(mEglDisplay, mEglContext);
                    mEglContext = EGL14.EGL_NO_CONTEXT;
                }
                // Nota: NO llamar eglTerminate(EGL_DEFAULT_DISPLAY), es compartido por todos los canales del proceso.
                mEglDisplay = EGL14.EGL_NO_DISPLAY;
            }
        } catch (Throwable ignored) {}
    }

    private static int loadShader(int type, String src) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, src);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            String err = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new RuntimeException("Shader compile error: " + err);
        }
        return shader;
    }

    private static int createProgram(String vSrc, String fSrc) {
        int vs = loadShader(GLES20.GL_VERTEX_SHADER, vSrc);
        int fs = loadShader(GLES20.GL_FRAGMENT_SHADER, fSrc);
        int prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, vs);
        GLES20.glAttachShader(prog, fs);
        GLES20.glLinkProgram(prog);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linked, 0);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        if (linked[0] == 0) {
            String err = GLES20.glGetProgramInfoLog(prog);
            GLES20.glDeleteProgram(prog);
            throw new RuntimeException("Program link error: " + err);
        }
        return prog;
    }
}
