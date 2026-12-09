package com.kandao.multistreamer;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.util.Range;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * ForegroundService para streaming multi-cámara simultáneo (TCP H.264 / HTTP MJPEG)
 * en la Kandao Meeting Pro (3 canales en puertos consecutivos, defecto 5600..5602).
 */
public class MultiStreamService extends Service implements WebServer.Controller, RtspServer.StreamProvider {

    private static final String TAG = "KandaoMultiStreamer";

    public static final String ACTION_START = "com.kandao.multistreamer.ACTION_START";
    public static final String ACTION_STOP = "com.kandao.multistreamer.ACTION_STOP";

    public static final String EXTRA_CAMERAS = "cameras";
    public static final String EXTRA_BASE_PORT = "basePort";
    public static final String EXTRA_WIDTH = "width";
    public static final String EXTRA_HEIGHT = "height";
    public static final String EXTRA_STRATEGY = "strategy";
    public static final String EXTRA_FORMAT = "format";
    public static final String EXTRA_DELAY_MS = "delayMs";

    private static final String CHANNEL_ID = "kandao_multistreamer_channel";
    private static final int NOTIFICATION_ID = 1001;
    private static final int MAX_LOG_LINES = 300;

    public interface StatusListener {
        void onLog(String line);
        void onStateChanged(boolean running, List<String> streamUrls, String summary);
    }

    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());
    private static final Deque<String> sLogHistory = new ArrayDeque<>(MAX_LOG_LINES);
    private static final List<StatusListener> sListeners = new CopyOnWriteArrayList<>();

    private static volatile boolean sIsRunning = false;
    private static volatile List<String> sActiveUrls = Collections.emptyList();
    private static volatile String sStatusSummary = "Detenido";

    private final Object mLifecycleLock = new Object();
    private volatile boolean mStreamingActive = false;

    private HandlerThread mBackgroundThread;
    private Handler mBackgroundHandler;
    private PowerManager.WakeLock mWakeLock;
    private int mWorkMode = -1;

    private final List<CameraDevice> mOpenCameras = new CopyOnWriteArrayList<>();
    private final List<CameraCaptureSession> mOpenSessions = new CopyOnWriteArrayList<>();
    private final List<StreamChannel> mChannels = new CopyOnWriteArrayList<>();

    private StreamerConfig mConfig;
    private WebServer mWebServer;
    private SsdpResponder mSsdpResponder;
    private RtspServer mRtspServer;
    private OnvifServer mOnvifServer;
    private PresetStore mPresetStore;
    private NtpClockSync mNtpClock;
    private AudioEncoder mAudioEncoder;
    private OscOmniClient mOmniClient;
    private final KandaoHidlSensorBridge mHidlBridge = new KandaoHidlSensorBridge();
    private NsdManager mNsdManager;
    private NsdManager.RegistrationListener mNsdListener;
    // Second announcement with its own type, so clients (obs-network-device) find the Kandao
    // without probing every _http._tcp device of the LAN.
    private NsdManager.RegistrationListener mNsdKandaoListener;
    private static final String KANDAO_SERVICE_TYPE = "_kandao._tcp.";
    private volatile boolean mMdnsRegistered = false;
    private volatile String mMdnsRegisteredName = "";

    public static void addListener(StatusListener listener) {
        if (listener == null) return;
        sListeners.add(listener);
        final List<String> historyCopy;
        synchronized (sLogHistory) {
            historyCopy = new ArrayList<>(sLogHistory);
        }
        final boolean running = sIsRunning;
        final List<String> urls = new ArrayList<>(sActiveUrls);
        final String summary = sStatusSummary;
        sMainHandler.post(() -> {
            for (String line : historyCopy) {
                listener.onLog(line);
            }
            listener.onStateChanged(running, urls, summary);
        });
    }

    public static void removeListener(StatusListener listener) {
        if (listener != null) {
            sListeners.remove(listener);
        }
    }

    public static boolean isRunning() {
        return sIsRunning;
    }

    public static void clearLogs() {
        synchronized (sLogHistory) {
            sLogHistory.clear();
        }
    }

    private static void emitLog(String message) {
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        String line = "[" + ts + "] " + message;
        Log.i(TAG, message);
        synchronized (sLogHistory) {
            if (sLogHistory.size() >= MAX_LOG_LINES) {
                sLogHistory.removeFirst();
            }
            sLogHistory.addLast(line);
        }
        sMainHandler.post(() -> {
            for (StatusListener l : sListeners) {
                l.onLog(line);
            }
        });
    }

    private static void emitState(boolean running, List<String> urls, String summary) {
        sIsRunning = running;
        sActiveUrls = urls != null ? new ArrayList<>(urls) : Collections.emptyList();
        sStatusSummary = summary != null ? summary : (running ? "Activo" : "Detenido");
        final List<String> urlsCopy = new ArrayList<>(sActiveUrls);
        final String summaryCopy = sStatusSummary;
        sMainHandler.post(() -> {
            for (StatusListener l : sListeners) {
                l.onStateChanged(running, urlsCopy, summaryCopy);
            }
        });
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        mHidlBridge.attachContext(this);
        mHidlBridge.configureEvents(true, true, 300);
        mPresetStore = new PresetStore(this);
        mConfig = StreamerConfig.load(this);
        mNtpClock = new NtpClockSync(MultiStreamService::emitLog);
        mOmniClient = new OscOmniClient(MultiStreamService::emitLog);
        if (mConfig.ntpEnabled) {
            mNtpClock.start(mConfig.ntpServer, mConfig.ntpSyncIntervalSec);
        }
        mWebServer = new WebServer(mConfig.webPort, this);
        mWebServer.start();
        mSsdpResponder = new SsdpResponder(this, mConfig.webPort, this);
        mSsdpResponder.start();
        mRtspServer = new RtspServer(mConfig.rtspPort, this);
        mRtspServer.start();
        if (mConfig.onvifEnabled) {
            mOnvifServer = new OnvifServer(mConfig.webPort, mConfig.rtspPort, this);
            mOnvifServer.start();
        }
        registerMdns();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;

        if (ACTION_STOP.equals(action)) {
            emitLog("[*] Solicitud de detención recibida.");
            stopStreamingInternal();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (mConfig == null) {
            mConfig = StreamerConfig.load(this);
        }

        boolean hasOverrides = false;
        if (intent != null) {
            if (intent.getStringExtra(EXTRA_CAMERAS) != null) {
                mConfig.cameras = intent.getStringExtra(EXTRA_CAMERAS);
                hasOverrides = true;
            }
            if (intent.hasExtra(EXTRA_BASE_PORT)) {
                mConfig.basePort = intent.getIntExtra(EXTRA_BASE_PORT, mConfig.basePort);
                hasOverrides = true;
            }
            if (intent.hasExtra(EXTRA_WIDTH)) {
                mConfig.width = intent.getIntExtra(EXTRA_WIDTH, mConfig.width);
                hasOverrides = true;
            }
            if (intent.hasExtra(EXTRA_HEIGHT)) {
                mConfig.height = intent.getIntExtra(EXTRA_HEIGHT, mConfig.height);
                hasOverrides = true;
            }
            if (intent.getStringExtra(EXTRA_STRATEGY) != null) {
                mConfig.strategy = intent.getStringExtra(EXTRA_STRATEGY);
                hasOverrides = true;
            }
            if (intent.getStringExtra(EXTRA_FORMAT) != null) {
                mConfig.format = intent.getStringExtra(EXTRA_FORMAT);
                hasOverrides = true;
            }
            if (hasOverrides) {
                mConfig.save(this);
            }
        }

        final String camerasRaw = mConfig.cameras;
        final int basePort = mConfig.basePort;
        final int width = mConfig.width;
        final int height = mConfig.height;
        final String strategy = mConfig.strategy;
        final String format = mConfig.format;
        int delayMs = intent != null ? intent.getIntExtra(EXTRA_DELAY_MS, 0) : 0;

        if (delayMs > 0 && mConfig.autoRestartAdbOnBoot) {
            new Thread(() -> {
                try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
                restartAdbDaemon();
            }, "AdbBootRestarter").start();
        }

        startForeground(NOTIFICATION_ID, buildNotification("Web :" + mConfig.webPort + " | Iniciando streams..."));

        new Thread(() -> {
            if (delayMs > 0) {
                emitLog("[*] Esperando " + (delayMs / 1000) + "s tras el arranque del sistema antes de abrir las cámaras...");
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException ignored) {
                    return;
                }
                registerMdns();
            }
            startStreamingInternal(camerasRaw, basePort, width, height, strategy, format);
        }, "MultiStreamStarter").start();

        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        unregisterMdns();
        if (mOmniClient != null) {
            mOmniClient.shutdown();
            mOmniClient = null;
        }
        if (mNtpClock != null) {
            mNtpClock.stop();
            mNtpClock = null;
        }
        mHidlBridge.stopAudioPolling();
        if (mOnvifServer != null) {
            mOnvifServer.stop();
            mOnvifServer = null;
        }
        if (mRtspServer != null) {
            mRtspServer.stop();
            mRtspServer = null;
        }
        if (mSsdpResponder != null) {
            mSsdpResponder.stop();
            mSsdpResponder = null;
        }
        if (mWebServer != null) {
            mWebServer.stop();
            mWebServer = null;
        }
        stopStreamingInternal();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createNotificationChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Kandao Multi-Camera Streaming",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Mantiene activos los servidores TCP/HTTP de las cámaras");
            nm.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPending = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, MultiStreamService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(
                this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Kandao MultiStreamer")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setOngoing(true)
                .setContentIntent(contentPending)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_pause, "Detener", stopPending).build())
                .build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildNotification(text));
        }
    }

    private void acquireWakeLock() {
        if (mWakeLock == null) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        "KandaoMultiStreamer::StreamWakeLock");
                mWakeLock.setReferenceCounted(false);
            }
        }
        if (mWakeLock != null && !mWakeLock.isHeld()) {
            mWakeLock.acquire();
            emitLog("[+] WakeLock parcial adquirido.");
        }
    }

    private void releaseWakeLock() {
        if (mWakeLock != null && mWakeLock.isHeld()) {
            try {
                mWakeLock.release();
                emitLog("[*] WakeLock liberado.");
            } catch (Exception ignored) {}
        }
    }

    private void startStreamingInternal(String camerasRaw, int basePort, int width, int height,
                                        String strategy, String format) {
        synchronized (mLifecycleLock) {
            if (mStreamingActive) {
                emitLog("[*] Reiniciando sesión previa...");
                stopStreamingLocked();
            }

            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                emitLog("[-] Error: falta permiso CAMERA. Concede el permiso desde la app.");
                emitState(false, Collections.emptyList(), "Error: permiso CAMERA denegado");
                stopForeground(true);
                stopSelf();
                return;
            }

            List<String> camList = parseCameraIds(camerasRaw);
            if (camList.isEmpty()) {
                camList.add("0");
                camList.add("2");
                camList.add("3");
            }

            boolean useMjpeg = "mjpeg".equalsIgnoreCase(format);
            boolean useLogical = "logical".equalsIgnoreCase(strategy) && camList.size() > 1;

            mWorkMode = -1;
            for (String id : camList) {
                if ("2".equals(id)) {
                    mWorkMode = 1;
                    break;
                } else if ("3".equals(id)) {
                    mWorkMode = 3;
                    break;
                }
            }

            CameraManager cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            if (cameraManager == null) {
                emitLog("[-] Error crítico: no se pudo obtener CameraManager.");
                emitState(false, Collections.emptyList(), "Error: CameraManager nulo");
                stopForeground(true);
                stopSelf();
                return;
            }

            try {
                acquireWakeLock();
                mStreamingActive = true;

                emitLog("============================================");
                emitLog("Iniciando MultiStreamService");
                emitLog("  Cámaras:    " + String.join(", ", camList));
                emitLog("  Puerto base:" + basePort + ".." + (basePort + camList.size() - 1));
                emitLog("  Resolución: " + width + "x" + height + " (" + (useMjpeg ? "HTTP MJPEG" : "TCP H.264") + ")");
                emitLog("  Estrategia: " + (useLogical ? "logical" : "separate"));
                emitLog("============================================");

                if (mWorkMode != -1) {
                    setKandaoHidlWorkMode(mWorkMode);
                }

                mBackgroundThread = new HandlerThread("MultiStreamCameraBg");
                mBackgroundThread.start();
                mBackgroundHandler = new Handler(mBackgroundThread.getLooper());

                String localIp = getLocalIpAddress();
                List<String> urls = new ArrayList<>();

                for (int i = 0; i < camList.size(); i++) {
                    String id = camList.get(i);
                    String physId = (useLogical && i > 0) ? id : null;
                    int port = basePort + i;
                    StreamChannel ch = new StreamChannel(id, physId, port, width, height, useMjpeg);
                    ch.initPipeline();
                    mChannels.add(ch);
                    String url = (useMjpeg ? "http://" : "tcp://") + localIp + ":" + port;
                    urls.add("Cam " + id + " -> " + url);
                    emitLog("[*] Servidor listo: Cam " + id + " en " + url);
                }

                String summary = "Activo (" + camList.size() + " streams, "
                        + width + "x" + height + ", " + (useMjpeg ? "MJPEG" : "H.264")
                        + ", " + (useLogical ? "logical" : "separate") + ")";
                updateNotification(localIp + ":" + basePort + "-" + (basePort + camList.size() - 1));
                emitState(true, urls, summary);

                if (useLogical) {
                    openLogicalMultiCamera(cameraManager, camList.get(0), mChannels);
                } else {
                    for (StreamChannel ch : mChannels) {
                        openSeparateCamera(cameraManager, ch);
                    }
                }

                if (mConfig != null && mConfig.audioEnabled && !useMjpeg) {
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        mAudioEncoder = new AudioEncoder(
                                mConfig.audioSampleRate,
                                mConfig.audioChannels,
                                mConfig.audioBitrateKbps,
                                new AudioEncoder.Callback() {
                                    @Override
                                    public void onAacFrame(byte[] aacAu, long presentationTimeUs) {
                                        if (mRtspServer != null) {
                                            mRtspServer.onAacFrame(aacAu, presentationTimeUs);
                                        }
                                    }

                                    @Override
                                    public void log(String msg) {
                                        emitLog(msg);
                                    }
                                });
                        if (!mAudioEncoder.start()) {
                            mAudioEncoder = null;
                        }
                    } else {
                        emitLog("[*] Audio AAC desactivado: falta permiso RECORD_AUDIO.");
                    }
                }
            } catch (Exception e) {
                emitLog("[-] Error iniciando streaming: " + e.getMessage());
                Log.e(TAG, "Error iniciando streaming", e);
                stopStreamingLocked();
                emitState(false, Collections.emptyList(), "Error: " + e.getMessage());
                stopForeground(true);
                stopSelf();
            }
        }
    }

    private void stopStreamingInternal() {
        synchronized (mLifecycleLock) {
            stopStreamingLocked();
            emitState(false, Collections.emptyList(), "Detenido");
        }
    }

    private void stopStreamingLocked() {
        boolean wasActive = mStreamingActive || !mChannels.isEmpty() || !mOpenCameras.isEmpty();
        mStreamingActive = false;

        if (mWorkMode != -1) {
            setKandaoHidlWorkMode(0);
            mWorkMode = -1;
        }

        for (CameraCaptureSession session : mOpenSessions) {
            try { session.stopRepeating(); } catch (Exception ignored) {}
            try { session.close(); } catch (Exception ignored) {}
        }
        mOpenSessions.clear();

        for (CameraDevice cam : mOpenCameras) {
            try { cam.close(); } catch (Exception ignored) {}
        }
        mOpenCameras.clear();

        for (StreamChannel ch : mChannels) {
            ch.closeAll();
        }
        mChannels.clear();

        if (mAudioEncoder != null) {
            mAudioEncoder.stop();
            mAudioEncoder = null;
        }

        if (mBackgroundThread != null) {
            try { mBackgroundThread.quitSafely(); } catch (Exception ignored) {}
            mBackgroundThread = null;
            mBackgroundHandler = null;
        }

        releaseWakeLock();

        if (wasActive) {
            emitLog("[+] Streaming detenido limpiamente.");
        }
    }

    private List<String> parseCameraIds(String raw) {
        List<String> result = new ArrayList<>();
        if (raw == null) return result;
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    /**
     * Abre la Logical Multi-Camera (ej. "0") y configura en una sola sesión tanto el stream lógico
     * como los streams físicos ("2", "3") usando OutputConfiguration.setPhysicalCameraId().
     */
    private void openLogicalMultiCamera(CameraManager cameraManager, String logicalId, List<StreamChannel> channels)
            throws CameraAccessException {
        emitLog("[*] Abriendo Logical Multi-Camera " + logicalId + " con " + channels.size() + " streams...");
        cameraManager.openCamera(logicalId, new CameraDevice.StateCallback() {
            @Override
            public void onOpened(CameraDevice camera) {
                if (!mStreamingActive) {
                    try { camera.close(); } catch (Exception ignored) {}
                    return;
                }
                emitLog("[+] Logical Multi-Camera " + camera.getId() + " abierta.");
                mOpenCameras.add(camera);
                try {
                    List<OutputConfiguration> outputConfigs = new ArrayList<>();
                    for (StreamChannel ch : channels) {
                        OutputConfiguration oc = new OutputConfiguration(ch.inputSurface);
                        if (ch.physicalCameraId != null) {
                            oc.setPhysicalCameraId(ch.physicalCameraId);
                            emitLog(ch.tag() + " OutputConfiguration -> physicalCameraId=" + ch.physicalCameraId);
                        } else {
                            emitLog(ch.tag() + " OutputConfiguration -> logical stream (" + logicalId + ")");
                        }
                        outputConfigs.add(oc);
                    }

                    Executor executor = command -> {
                        Handler h = mBackgroundHandler;
                        if (h != null) h.post(command);
                    };

                    SessionConfiguration sessionConfig = new SessionConfiguration(
                            SessionConfiguration.SESSION_REGULAR,
                            outputConfigs,
                            executor,
                            new CameraCaptureSession.StateCallback() {
                                @Override
                                public void onConfigured(CameraCaptureSession session) {
                                    if (!mStreamingActive) {
                                        try { session.close(); } catch (Exception ignored) {}
                                        return;
                                    }
                                    emitLog("[+] Sesión multi-cámara configurada (" + channels.size() + " streams).");
                                    mOpenSessions.add(session);
                                    try {
                                        CaptureRequest.Builder builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                                        applyLowLatencyCaptureOptions(builder, cameraManager, logicalId);
                                        for (StreamChannel ch : channels) {
                                            builder.addTarget(ch.inputSurface);
                                        }
                                        session.setRepeatingRequest(builder.build(), new CameraCaptureSession.CaptureCallback() {
                                            private long count = 0;

                                            @Override
                                            public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult res) {
                                                count++;
                                                if (count % 150 == 0) {
                                                    emitLog("[*] Multi-stream capturando (frame #" + count + ")");
                                                }
                                            }

                                            @Override
                                            public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req, CaptureFailure failure) {
                                                emitLog("[-] Fallo captura multi-stream: razón=" + failure.getReason());
                                            }
                                        }, mBackgroundHandler);
                                    } catch (CameraAccessException e) {
                                        emitLog("[-] Error en repeating request multi-stream: " + e.getMessage());
                                    }
                                }

                                @Override
                                public void onConfigureFailed(CameraCaptureSession session) {
                                    emitLog("[-] Falló configuración de sesión multi-cámara (SessionConfiguration).");
                                }
                            });

                    camera.createCaptureSession(sessionConfig);
                } catch (Exception e) {
                    emitLog("[-] Error creando SessionConfiguration multi-cámara: " + e.getMessage());
                }
            }

            @Override
            public void onDisconnected(CameraDevice camera) {
                emitLog("[-] Logical Multi-Camera desconectada.");
            }

            @Override
            public void onError(CameraDevice camera, int error) {
                emitLog("[-] Error en Logical Multi-Camera (código: " + error + ")");
            }
        }, mBackgroundHandler);
    }

    /**
     * Abre un CameraDevice individual y configura su propia sesión de captura.
     */
    private void openSeparateCamera(CameraManager cameraManager, StreamChannel ch) throws CameraAccessException {
        emitLog(ch.tag() + " Abriendo cámara individual " + ch.cameraId + "...");
        cameraManager.openCamera(ch.cameraId, new CameraDevice.StateCallback() {
            @Override
            public void onOpened(CameraDevice camera) {
                if (!mStreamingActive) {
                    try { camera.close(); } catch (Exception ignored) {}
                    return;
                }
                emitLog(ch.tag() + " Cámara " + camera.getId() + " abierta.");
                mOpenCameras.add(camera);
                try {
                    List<OutputConfiguration> configs = Collections.singletonList(new OutputConfiguration(ch.inputSurface));
                    Executor executor = command -> {
                        Handler h = mBackgroundHandler;
                        if (h != null) h.post(command);
                    };
                    SessionConfiguration sessionConfig = new SessionConfiguration(
                            SessionConfiguration.SESSION_REGULAR,
                            configs,
                            executor,
                            new CameraCaptureSession.StateCallback() {
                                @Override
                                public void onConfigured(CameraCaptureSession session) {
                                    if (!mStreamingActive) {
                                        try { session.close(); } catch (Exception ignored) {}
                                        return;
                                    }
                                    emitLog(ch.tag() + " Sesión configurada.");
                                    mOpenSessions.add(session);
                                    try {
                                        CaptureRequest.Builder builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                                        applyLowLatencyCaptureOptions(builder, cameraManager, ch.cameraId);
                                        builder.addTarget(ch.inputSurface);
                                        session.setRepeatingRequest(builder.build(), new CameraCaptureSession.CaptureCallback() {
                                            private long count = 0;

                                            @Override
                                            public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult res) {
                                                count++;
                                                if (count % 150 == 0) {
                                                    emitLog(ch.tag() + " Capturando frame #" + count);
                                                }
                                            }

                                            @Override
                                            public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req, CaptureFailure failure) {
                                                emitLog(ch.tag() + " Fallo de captura: razón=" + failure.getReason());
                                            }
                                        }, mBackgroundHandler);
                                    } catch (CameraAccessException e) {
                                        emitLog(ch.tag() + " Error en repeating request: " + e.getMessage());
                                    }
                                }

                                @Override
                                public void onConfigureFailed(CameraCaptureSession session) {
                                    emitLog(ch.tag() + " Falló configuración de sesión.");
                                }
                            });
                    camera.createCaptureSession(sessionConfig);
                } catch (CameraAccessException e) {
                    emitLog(ch.tag() + " Error al crear sesión: " + e.getMessage());
                }
            }

            @Override
            public void onDisconnected(CameraDevice camera) {
                emitLog(ch.tag() + " Cámara desconectada.");
            }

            @Override
            public void onError(CameraDevice camera, int error) {
                emitLog(ch.tag() + " Error de cámara (código: " + error + ")");
            }
        }, mBackgroundHandler);
    }

    private void applyLowLatencyCaptureOptions(CaptureRequest.Builder builder, CameraManager cm, String camId) {
        boolean disableStab = mConfig == null || mConfig.disableStabilization;
        boolean lockFps = mConfig == null || mConfig.lockFpsRange;
        if (disableStab) {
            try {
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            } catch (Throwable ignored) {}
            try {
                builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
            } catch (Throwable ignored) {}
            try {
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST);
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST);
            } catch (Throwable ignored) {}
        }
        if (lockFps) {
            try {
                int targetFps = mConfig != null ? mConfig.fps : 25;
                CameraCharacteristics cc = cm.getCameraCharacteristics(camId);
                Range<Integer>[] ranges = cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                if (ranges != null && ranges.length > 0) {
                    Range<Integer> best = null;
                    int bestScore = Integer.MAX_VALUE;
                    for (Range<Integer> r : ranges) {
                        if (r.getUpper() < targetFps) continue;
                        int spread = r.getUpper() - r.getLower();
                        int diff = Math.abs(r.getUpper() - targetFps) * 10 + spread;
                        if (diff < bestScore) {
                            bestScore = diff;
                            best = r;
                        }
                    }
                    if (best != null) {
                        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, best);
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private void setKandaoHidlWorkMode(int mode) {
        if (mHidlBridge.setWorkMode(mode)) {
            emitLog("[+] HIDL WorkMode configurado a " + mode);
        } else {
            emitLog("[*] HIDL WorkMode omitido (servicio no accesible desde sandbox)");
        }
    }

    private synchronized void registerMdns() {
        unregisterMdns();
        try {
            mNsdManager = (NsdManager) getSystemService(Context.NSD_SERVICE);
            if (mNsdManager == null) {
                emitLog("[-] NsdManager no disponible para mDNS.");
                return;
            }
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName(mConfig.serviceName);
            info.setServiceType("_http._tcp.");
            info.setPort(mConfig.webPort);
            info.setAttribute("cameras", mConfig.cameras);
            info.setAttribute("basePort", String.valueOf(mConfig.basePort));
            info.setAttribute("res", mConfig.width + "x" + mConfig.height);
            info.setAttribute("format", mConfig.format);

            mNsdListener = new NsdManager.RegistrationListener() {
                @Override
                public void onServiceRegistered(NsdServiceInfo serviceInfo) {
                    mMdnsRegistered = true;
                    mMdnsRegisteredName = serviceInfo.getServiceName();
                    emitLog("[+] mDNS registrado: " + mMdnsRegisteredName + "._http._tcp.local (puerto " + mConfig.webPort + ")");
                }

                @Override
                public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    mMdnsRegistered = false;
                    emitLog("[-] Falló registro mDNS (código: " + errorCode + ")");
                }

                @Override
                public void onServiceUnregistered(NsdServiceInfo serviceInfo) {
                    mMdnsRegistered = false;
                }

                @Override
                public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    mMdnsRegistered = false;
                }
            };
            mNsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, mNsdListener);
            registerKandaoType();
        } catch (Throwable t) {
            emitLog("[-] Error iniciando mDNS: " + t.getMessage());
        }
    }

    /**
     * _kandao._tcp: same name and web port as the _http._tcp announcement, plus where the
     * API and the ONVIF device service are. A failure here leaves _http._tcp working.
     */
    private void registerKandaoType() {
        try {
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName(mConfig.serviceName);
            info.setServiceType(KANDAO_SERVICE_TYPE);
            info.setPort(mConfig.webPort);
            info.setAttribute("model", "MeetingPro");
            info.setAttribute("api", "/api/status");
            info.setAttribute("events", "/api/kandao/events/stream");
            if (mConfig.onvifEnabled) {
                info.setAttribute("onvif", "/onvif/device_service");
            }
            info.setAttribute("cameras", mConfig.cameras);
            info.setAttribute("basePort", String.valueOf(mConfig.basePort));
            info.setAttribute("res", mConfig.width + "x" + mConfig.height);
            info.setAttribute("format", mConfig.format);

            mNsdKandaoListener = new NsdManager.RegistrationListener() {
                @Override
                public void onServiceRegistered(NsdServiceInfo serviceInfo) {
                    emitLog("[+] mDNS registrado: " + serviceInfo.getServiceName() + "._kandao._tcp.local (puerto " + mConfig.webPort + ")");
                }

                @Override
                public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    emitLog("[-] Falló registro mDNS _kandao._tcp (código: " + errorCode + ")");
                }

                @Override
                public void onServiceUnregistered(NsdServiceInfo serviceInfo) {}

                @Override
                public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {}
            };
            mNsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, mNsdKandaoListener);
        } catch (Throwable t) {
            mNsdKandaoListener = null;
            emitLog("[-] Error registrando _kandao._tcp: " + t.getMessage());
        }
    }

    private synchronized void unregisterMdns() {
        if (mNsdManager != null && mNsdListener != null) {
            try {
                mNsdManager.unregisterService(mNsdListener);
            } catch (Exception ignored) {}
        }
        if (mNsdManager != null && mNsdKandaoListener != null) {
            try {
                mNsdManager.unregisterService(mNsdKandaoListener);
            } catch (Exception ignored) {}
        }
        mNsdKandaoListener = null;
        mNsdListener = null;
        mMdnsRegistered = false;
    }

    // --- WebServer.Controller ---

    @Override
    public String getUpnpDeviceXml() {
        if (mSsdpResponder == null) return "";
        String name = mConfig != null ? mConfig.serviceName : "Kandao-MultiStreamer";
        return mSsdpResponder.buildDeviceXml(name, getLocalIpAddress());
    }

    @Override
    public String handleOnvifSoap(String path, String soapXml) {
        if (mOnvifServer == null) {
            mOnvifServer = new OnvifServer(mConfig.webPort, mConfig.rtspPort, this);
        }
        return mOnvifServer.handleSoapRequest(path, soapXml, mConfig);
    }

    @Override
    public JSONObject getSensorsJson() {
        return mHidlBridge.readSensorsJson();
    }

    @Override
    public JSONObject getKandaoControlState() {
        return mHidlBridge.readControlStateJson();
    }

    @Override
    public JSONObject applyKandaoParams(JSONObject body) {
        return mHidlBridge.applyParams(body);
    }

    @Override
    public JSONObject invokeKandaoMethod(String method, JSONArray args) {
        return mHidlBridge.invokeDynamic(method, args);
    }

    @Override
    public JSONObject configureKandaoEvents(boolean subCb, boolean pollAudio, int intervalMs) {
        return mHidlBridge.configureEvents(subCb, pollAudio, intervalMs);
    }

    @Override
    public List<JSONObject> getKandaoEvents() {
        return mHidlBridge.getEventHistorySnapshot();
    }

    @Override
    public void serveKandaoEventStream(Socket socket, OutputStream out) {
        final ArrayBlockingQueue<String> queue = new ArrayBlockingQueue<>(64);
        KandaoHidlSensorBridge.EventListener listener = ev -> {
            try {
                ev.put("ntpTsMs", getNtpTimeMs());
            } catch (Exception ignored) {}
            String line = "data: " + ev.toString() + "\n\n";
            if (!queue.offer(line)) {
                queue.poll();
                queue.offer(line);
            }
        };
        mHidlBridge.addEventListener(listener);
        try {
            socket.setSoTimeout(0);
            socket.setTcpNoDelay(true);
            String hdr = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/event-stream; charset=utf-8\r\n" +
                    "Cache-Control: no-cache\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Connection: keep-alive\r\n\r\n";
            out.write(hdr.getBytes());
            // Enviar últimos eventos existentes
            for (JSONObject prev : mHidlBridge.getEventHistorySnapshot()) {
                out.write(("data: " + prev.toString() + "\n\n").getBytes());
            }
            out.flush();
            while (!socket.isClosed()) {
                String msg = queue.poll(15, TimeUnit.SECONDS);
                if (msg == null) {
                    out.write(": ping\n\n".getBytes());
                } else {
                    out.write(msg.getBytes());
                }
                out.flush();
            }
        } catch (Exception ignored) {
        } finally {
            mHidlBridge.removeEventListener(listener);
        }
    }

    @Override
    public byte[] getSnapshotJpeg(String cameraId) {
        StreamChannel ch = findChannel(cameraId);
        return ch != null ? ch.getSnapshotJpeg() : null;
    }

    @Override
    public JSONArray listPresets() {
        return mPresetStore != null ? mPresetStore.listPresets() : new JSONArray();
    }

    @Override
    public JSONObject savePreset(JSONObject body) {
        if (mPresetStore == null) return new JSONObject();
        String id = body.optString("id", "");
        String name = body.optString("name", "");
        boolean captureCurrent = body.optBoolean("captureCurrent", false);
        JSONObject params = body.optJSONObject("params");
        if (params == null) params = new JSONObject();

        if (captureCurrent) {
            try {
                JSONObject state = mHidlBridge.readControlStateJson();
                JSONObject curParams = state.optJSONObject("params");
                if (curParams != null) {
                    String[] keys = new String[]{
                            "workMode", "evValue", "fovLock", "muteState", "mirrorState",
                            "panoramaState", "rotationState", "aiSensitivityState", "focus"
                    };
                    for (String k : keys) {
                        if (curParams.has(k) && !curParams.isNull(k) && !params.has(k)) {
                            Object v = curParams.get(k);
                            if (!(v instanceof String && ((String) v).startsWith("err:"))) {
                                params.put(k, v);
                            }
                        }
                    }
                    String cvTxt = curParams.optString("cvDataText", "");
                    if (!cvTxt.isEmpty() && !params.has("cvCommand")) {
                        params.put("cvCommand", cvTxt);
                    }
                }
                JSONObject sysAudio = state.optJSONObject("systemAudio");
                if (sysAudio != null && sysAudio.has("volume") && !params.has("volume")) {
                    params.put("volume", sysAudio.getInt("volume"));
                }
            } catch (Exception ignored) {}
        }

        JSONObject saved = mPresetStore.savePreset(id, name, params);
        mHidlBridge.emitEvent("PRESET_SAVED", saved.optString("name") + " (" + saved.optString("id") + ")");
        return saved;
    }

    @Override
    public JSONObject applyPreset(String id) {
        JSONObject resp = new JSONObject();
        try {
            JSONObject preset = mPresetStore != null ? mPresetStore.findById(id) : null;
            if (preset == null) {
                resp.put("error", "Preset no encontrado: " + id);
                return resp;
            }
            JSONObject params = preset.optJSONObject("params");
            JSONObject res = params != null ? mHidlBridge.applyParams(params) : new JSONObject();
            mHidlBridge.emitEvent("PRESET_APPLIED", preset.optString("name") + " (" + id + ")");
            resp.put("ok", true);
            resp.put("preset", preset);
            resp.put("applied", res.optJSONObject("applied"));
        } catch (Exception e) {
            try { resp.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return resp;
    }

    @Override
    public JSONObject deletePreset(String id) {
        JSONObject resp = new JSONObject();
        try {
            boolean ok = mPresetStore != null && mPresetStore.deletePreset(id);
            resp.put("ok", ok);
            if (ok) mHidlBridge.emitEvent("PRESET_DELETED", id);
        } catch (Exception ignored) {}
        return resp;
    }

    // --- RtspServer.StreamProvider ---

    private StreamChannel findChannel(String cameraId) {
        for (StreamChannel ch : mChannels) {
            if (ch.cameraId.equals(cameraId)) return ch;
        }
        return null;
    }

    @Override
    public Fmp4Muxer.SpsPps getSpsPps(String cameraId) {
        StreamChannel ch = findChannel(cameraId);
        return ch != null ? ch.spsPps : null;
    }

    @Override
    public int getWidth(String cameraId) {
        StreamChannel ch = findChannel(cameraId);
        return ch != null ? ch.width : (mConfig != null ? mConfig.width : 1920);
    }

    @Override
    public int getHeight(String cameraId) {
        StreamChannel ch = findChannel(cameraId);
        return ch != null ? ch.height : (mConfig != null ? mConfig.height : 1080);
    }

    @Override
    public int getFps() {
        return mConfig != null ? mConfig.fps : 25;
    }

    @Override
    public boolean hasCamera(String cameraId) {
        return findChannel(cameraId) != null;
    }

    @Override
    public void requestSyncFrame(String cameraId) {
        StreamChannel ch = findChannel(cameraId);
        if (ch != null) ch.requestSyncFrame();
    }

    @Override
    public long getNtpTimeUs() {
        return mNtpClock != null ? mNtpClock.currentUnixTimeUs() : (System.currentTimeMillis() * 1000L);
    }

    @Override
    public long getNtpTimeMs() {
        return mNtpClock != null ? mNtpClock.currentUnixTimeMs() : System.currentTimeMillis();
    }

    @Override
    public JSONObject getClockJson(Long clientSendMs) {
        return mNtpClock != null ? mNtpClock.toJson(clientSendMs) : new JSONObject();
    }

    @Override
    public boolean triggerNtpSync() {
        return mNtpClock != null && mNtpClock.syncOnceSafe();
    }

    @Override
    public JSONObject getOmniStatus() {
        return mOmniClient != null ? mOmniClient.getStatusJson(getLocalIpAddress()) : new JSONObject();
    }

    @Override
    public JSONObject startOmniMode(JSONObject body) {
        if (mOmniClient == null) {
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", "OscOmniClient no inicializado"); } catch (Exception ignored) {}
            return err;
        }
        int streamMode = body != null ? body.optInt("streamMode", 1) : 1;
        int bitrate = body != null ? body.optInt("bitrate", 4000000) : 4000000;
        boolean hostTimeForPts = body != null && body.optBoolean("hostTimeForPts", false);

        // Liberar cámaras Camera2 y puerto RTSP :8554 para que MeetingHost los tome sin conflicto
        stopStreamingInternal();
        if (mRtspServer != null) {
            mRtspServer.stop();
        }
        try { Thread.sleep(300); } catch (InterruptedException ignored) {}

        JSONObject res = mOmniClient.startOmniRtsp(streamMode, bitrate, hostTimeForPts, getLocalIpAddress());
        if (res.optBoolean("ok", false)) {
            String rtsp = res.optString("rtspUrl", "");
            emitState(false, Collections.singletonList("Omni -> " + rtsp), "Modo Omni activo (MeetingHost RTSP)");
            updateNotification("Modo Omni activo: " + rtsp);
        } else {
            // Si falló (ej. MeetingHost no responde en :8080), restaurar nuestro RtspServer
            if (mRtspServer != null) {
                mRtspServer.start();
            }
        }
        return res;
    }

    @Override
    public JSONObject stopOmniMode(JSONObject body) {
        JSONObject res = mOmniClient != null ? mOmniClient.stopOmniRtsp() : new JSONObject();
        if (mRtspServer != null) {
            mRtspServer.start();
        }
        boolean resumeLocal = body == null || body.optBoolean("resumeLocal", true);
        if (resumeLocal) {
            requestStart();
        } else {
            emitState(false, Collections.emptyList(), "Detenido");
        }
        return res;
    }

    @Override
    public JSONObject omniExecCv(String command) {
        return mOmniClient != null ? mOmniClient.execCvCommand(command) : new JSONObject();
    }

    @Override
    public JSONObject omniBeep(int type) {
        return mOmniClient != null ? mOmniClient.beep(type) : new JSONObject();
    }

    @Override
    public JSONObject restartAdbDaemon() {
        JSONObject out = new JSONObject();
        try {
            Settings.Global.putInt(getContentResolver(), Settings.Global.ADB_ENABLED, 0);
            Thread.sleep(700);
            Settings.Global.putInt(getContentResolver(), Settings.Global.ADB_ENABLED, 1);
            emitLog("[+] ADB reactivado vía Settings.Global.ADB_ENABLED (puerto :5555)");
            out.put("ok", true);
            out.put("message", "ADB reiniciado (Settings.Global.ADB_ENABLED)");
        } catch (SecurityException se) {
            emitLog("[!] Sin permiso WRITE_SECURE_SETTINGS para reiniciar ADB (otorgalo con: adb shell pm grant com.kandao.multistreamer android.permission.WRITE_SECURE_SETTINGS)");
            try {
                out.put("ok", false);
                out.put("error", "Falta permiso WRITE_SECURE_SETTINGS");
            } catch (Exception ignored) {}
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", t.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    @Override
    public JSONObject rotateChannel(String cameraId, Integer absoluteRotation, Integer deltaRotation) {
        JSONObject out = new JSONObject();
        try {
            if (mConfig == null) mConfig = StreamerConfig.load(this);
            boolean all = cameraId == null || cameraId.trim().isEmpty() || "all".equalsIgnoreCase(cameraId.trim());
            JSONObject updated = new JSONObject();
            boolean needsRestart = false;
            for (StreamChannel ch : mChannels) {
                if (!all && !ch.cameraId.equals(cameraId.trim())) continue;
                int cur = ch.rotationDeg;
                int next = absoluteRotation != null
                        ? GlRotationBridge.normalizeRotation(absoluteRotation)
                        : GlRotationBridge.normalizeRotation(cur + (deltaRotation != null ? deltaRotation : 90));
                ch.rotationDeg = next;
                if (next != 0 && ch.glBridge == null) {
                    needsRestart = true;
                } else if (next == 0 && ch.glBridge != null) {
                    needsRestart = true;
                } else if (ch.glBridge != null) {
                    ch.glBridge.setRotationDegrees(next);
                    ch.requestSyncFrame();
                }
                mConfig.setChannelRotation(ch.cameraId, next);
                updated.put(ch.cameraId, next);
                emitLog(ch.tag() + " Rotación actualizada -> " + next + "°" + (needsRestart ? " (reiniciando pipeline)" : ""));
            }
            mConfig.save(this);
            if (needsRestart) {
                requestStart();
            }
            out.put("ok", true);
            out.put("restarted", needsRestart);
            out.put("rotations", updated);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    @Override
    public JSONObject getFactoryCalibrationJson() {
        JSONObject out = new JSONObject();
        final String calibPath = "/vendor/etc/kandaocv/refined.txt";
        try {
            java.io.File f = new java.io.File(calibPath);
            if (!f.exists() || !f.canRead()) {
                out.put("ok", false);
                out.put("error", "No se encontró " + calibPath);
                return out;
            }
            java.util.List<String> lines = new java.util.ArrayList<>();
            try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(f))) {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.length() > 80) lines.add(line);
                }
            }
            JSONArray lenses = new JSONArray();
            double cx1 = 0.5, cy1 = 0.5, roll1 = 0.0, f1 = 870.0;
            double cx2 = 0.5, cy2 = 0.5, roll2 = 0.0, f2 = 870.0;
            int sensorW = 5632, sensorH = 2112;

            for (int i = 0; i < lines.size(); i++) {
                String hex = lines.get(i).substring(1); // skip leading '1'/'2'
                int len = hex.length() / 2;
                byte[] raw = new byte[len];
                for (int b = 0; b < len; b++) {
                    raw[b] = (byte) Integer.parseInt(hex.substring(b * 2, b * 2 + 2), 16);
                }
                if (raw.length < 96) continue;
                java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                int camIdx = raw[15] & 0xFF;
                sensorW = bb.getInt(16);
                sensorH = bb.getInt(20);
                double lensW = sensorW / 2.0;
                double lensH = sensorH;
                float focal = bb.getFloat(24);
                float cxRaw = bb.getFloat(28);
                float cyRaw = bb.getFloat(32);
                float k1 = bb.getFloat(36);
                float k2 = bb.getFloat(40);
                float r00 = bb.getFloat(52);
                float r01 = bb.getFloat(56);
                float r10 = bb.getFloat(64);
                float r11 = bb.getFloat(68);
                double cxLocal = (camIdx == 0) ? cxRaw : (cxRaw - lensW);
                double cxNorm = cxLocal / lensW;
                double cyNorm43 = cyRaw / lensH;
                // Sensor 4:3 (2816x2112) recortado centrado a 16:9 (2816x1584)
                double cyNorm169 = 0.5 + (cyNorm43 - 0.5) * (lensH / (lensW * 9.0 / 16.0));
                double rollDeg = Math.toDegrees(Math.atan2(r01, Math.abs(r00) > 1e-4 ? Math.abs(r00) : 1.0));

                JSONObject lo = new JSONObject();
                lo.put("index", camIdx);
                lo.put("focalPx", Math.round(focal * 100.0) / 100.0);
                lo.put("cxPx", Math.round(cxLocal * 100.0) / 100.0);
                lo.put("cyPx", Math.round(cyRaw * 100.0) / 100.0);
                lo.put("cxNorm", Math.round(cxNorm * 10000.0) / 10000.0);
                lo.put("cyNorm", Math.round(cyNorm169 * 10000.0) / 10000.0);
                lo.put("k1", Math.round(k1 * 100000.0) / 100000.0);
                lo.put("k2", Math.round(k2 * 100000.0) / 100000.0);
                lo.put("rollDeg", Math.round(rollDeg * 100.0) / 100.0);
                lenses.put(lo);

                if (camIdx == 0) {
                    cx1 = cxNorm; cy1 = cyNorm169; roll1 = rollDeg; f1 = focal;
                } else if (camIdx == 1) {
                    cx2 = cxNorm; cy2 = cyNorm169; roll2 = rollDeg; f2 = focal;
                }
            }

            // Radio normalizado al ancho (1920) y FOV recomendado para las dos lentes de fábrica
            double r1 = 0.485;
            double r2 = 0.485 * (f2 / Math.max(100.0, f1));
            r2 = Math.max(0.40, Math.min(0.55, r2));

            JSONObject rec = new JSONObject();
            rec.put("cx1", Math.round(cx1 * 10000.0) / 10000.0);
            rec.put("cy1", Math.round(cy1 * 10000.0) / 10000.0);
            rec.put("r1", Math.round(r1 * 10000.0) / 10000.0);
            rec.put("roll1Deg", Math.round(roll1 * 100.0) / 100.0);
            rec.put("cx2", Math.round(cx2 * 10000.0) / 10000.0);
            rec.put("cy2", Math.round(cy2 * 10000.0) / 10000.0);
            rec.put("r2", Math.round(r2 * 10000.0) / 10000.0);
            rec.put("roll2Deg", Math.round(roll2 * 100.0) / 100.0);
            rec.put("fovDeg", 205.0);
            rec.put("cropTop", 0.28);
            rec.put("cropBottom", 0.28);
            rec.put("outWidth", 1920);
            rec.put("outHeight", 540);

            out.put("ok", lenses.length() >= 2);
            out.put("source", calibPath);
            out.put("sensorWidth", sensorW);
            out.put("sensorHeight", sensorH);
            out.put("lenses", lenses);
            out.put("recommended", rec);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    @Override
    public int getRtspQueueSize() {
        return mConfig != null ? mConfig.rtspQueueSize : 3;
    }

    @Override
    public boolean isRtcpSrEnabled() {
        return mConfig == null || mConfig.rtcpSrEnabled;
    }

    @Override
    public boolean isAudioEnabled() {
        return mAudioEncoder != null;
    }

    @Override
    public int getAudioSampleRate() {
        return mAudioEncoder != null ? mAudioEncoder.getSampleRate() : (mConfig != null ? mConfig.audioSampleRate : 48000);
    }

    @Override
    public int getAudioChannels() {
        return mAudioEncoder != null ? mAudioEncoder.getChannels() : (mConfig != null ? mConfig.audioChannels : 1);
    }

    @Override
    public String getAudioConfigHex() {
        return mAudioEncoder != null ? mAudioEncoder.getConfigHex() : "1188";
    }

    @Override
    public boolean attachWebVideoClient(String cameraId, Socket socket, OutputStream out) {
        StreamChannel target = null;
        for (StreamChannel ch : mChannels) {
            if (ch.cameraId.equals(cameraId)) {
                target = ch;
                break;
            }
        }
        if (target == null) return false;
        target.serveWebClient(socket, out);
        return true;
    }

    private JSONArray buildAvailableCamerasJson() {
        JSONArray arr = new JSONArray();
        try {
            CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return arr;

            TreeMap<Integer, JSONObject> ordered = new TreeMap<>();
            String[] topIds = cm.getCameraIdList();
            for (String id : topIds) {
                addCameraInfo(cm, id, false, ordered);
                try {
                    CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                    Set<String> phys = cc.getPhysicalCameraIds();
                    if (phys != null) {
                        for (String pid : phys) {
                            addCameraInfo(cm, pid, true, ordered);
                        }
                    }
                } catch (Throwable ignored) {}
            }
            for (JSONObject obj : ordered.values()) {
                arr.put(obj);
            }
        } catch (Throwable t) {
            emitLog("[-] Error listando cámaras: " + t.getMessage());
        }
        return arr;
    }

    private void addCameraInfo(CameraManager cm, String id, boolean isPhysicalChild, TreeMap<Integer, JSONObject> map) {
        int sortKey;
        try { sortKey = Integer.parseInt(id); } catch (Exception e) { sortKey = 100 + id.hashCode(); }
        if (map.containsKey(sortKey)) return;
        try {
            CameraCharacteristics cc = cm.getCameraCharacteristics(id);
            Integer facingInt = cc.get(CameraCharacteristics.LENS_FACING);
            String facing = "UNKNOWN";
            if (facingInt != null) {
                if (facingInt == CameraCharacteristics.LENS_FACING_BACK) facing = "BACK";
                else if (facingInt == CameraCharacteristics.LENS_FACING_FRONT) facing = "FRONT";
                else if (facingInt == CameraCharacteristics.LENS_FACING_EXTERNAL) facing = "EXTERNAL";
            }
            Set<String> phys = cc.getPhysicalCameraIds();
            boolean isLogical = phys != null && !phys.isEmpty();
            String label;
            if (isLogical) {
                label = "Cámara " + id + " (Lógica " + facing + ", físicas: " + String.join(",", phys) + ")";
            } else if (isPhysicalChild) {
                label = "Cámara " + id + " (Sensor físico " + facing + ")";
            } else {
                label = "Cámara " + id + " (" + facing + ")";
            }
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("facing", facing);
            o.put("isLogical", isLogical);
            o.put("label", label);
            JSONArray pArr = new JSONArray();
            if (phys != null) {
                for (String p : phys) pArr.put(p);
            }
            o.put("physicalIds", pArr);
            map.put(sortKey, o);
        } catch (Throwable ignored) {}
    }

    @Override
    public JSONObject getStatusJson() {
        JSONObject obj = new JSONObject();
        try {
            String ip = getLocalIpAddress();
            int webPort = mConfig != null ? mConfig.webPort : 8088;
            int rtspPort = mConfig != null ? mConfig.rtspPort : 8554;
            obj.put("running", mStreamingActive);
            obj.put("ip", ip);
            obj.put("webPort", webPort);
            obj.put("rtspPort", rtspPort);
            obj.put("onvifEnabled", mConfig != null && mConfig.onvifEnabled);
            obj.put("onvifUrl", "http://" + ip + ":" + webPort + "/onvif/device_service");
            obj.put("mdnsRegistered", mMdnsRegistered);
            obj.put("mdnsName", mMdnsRegisteredName);
            obj.put("upnpActive", mSsdpResponder != null);
            obj.put("summary", sStatusSummary);
            if (mNtpClock != null) {
                obj.put("clock", mNtpClock.toJson(null));
            }
            if (mOmniClient != null) {
                obj.put("omni", mOmniClient.getStatusJson(ip));
            }
            obj.put("availableCameras", buildAvailableCamerasJson());
            if (mConfig != null) {
                obj.put("config", mConfig.toJson());
            }
            JSONArray chans = new JSONArray();
            for (StreamChannel ch : mChannels) {
                JSONObject c = new JSONObject();
                String url = (ch.useMjpeg ? "http://" : "tcp://") + ip + ":" + ch.port;
                String ffplay = ch.useMjpeg
                        ? "ffplay " + url
                        : "ffplay -f h264 " + url + " -fflags nobuffer -flags low_delay";
                c.put("cameraId", ch.cameraId);
                c.put("port", ch.port);
                c.put("useMjpeg", ch.useMjpeg);
                c.put("url", url);
                c.put("ffplay", ffplay);
                c.put("watchUrl", "/watch/" + ch.cameraId);
                c.put("streamUrl", "/stream/" + ch.cameraId + (ch.useMjpeg ? ".mjpeg" : ".mp4"));
                c.put("snapshotUrl", "/snapshot/" + ch.cameraId + ".jpg");
                c.put("rtspUrl", "rtsp://" + ip + ":" + rtspPort + "/cam" + ch.cameraId);
                c.put("codec", ch.spsPps != null ? ch.spsPps.codecString : "avc1.42e028");
                int rtspClients = mRtspServer != null ? mRtspServer.getClientCount(ch.cameraId) : 0;
                c.put("clientConnected", (ch.clientSocket != null && !ch.clientSocket.isClosed()) || !ch.webClients.isEmpty() || rtspClients > 0);
                c.put("webClients", ch.webClients.size());
                c.put("rtspClients", rtspClients);
                c.put("rotation", ch.rotationDeg);
                chans.put(c);
            }
            obj.put("channels", chans);
        } catch (Exception ignored) {}
        return obj;
    }

    @Override
    public List<String> getLogsSnapshot() {
        synchronized (sLogHistory) {
            return new ArrayList<>(sLogHistory);
        }
    }

    @Override
    public JSONObject updateConfig(JSONObject body, boolean applyNow) {
        JSONObject resp = new JSONObject();
        try {
            String oldName = mConfig.serviceName;
            String oldNtp = mConfig.ntpServer;
            boolean oldNtpEn = mConfig.ntpEnabled;
            int oldNtpInt = mConfig.ntpSyncIntervalSec;
            mConfig.applyJson(body);
            mConfig.save(this);
            if (mNtpClock != null) {
                if (!mConfig.ntpEnabled) {
                    mNtpClock.stop();
                } else if (!oldNtpEn || !oldNtp.equals(mConfig.ntpServer) || oldNtpInt != mConfig.ntpSyncIntervalSec) {
                    mNtpClock.start(mConfig.ntpServer, mConfig.ntpSyncIntervalSec);
                }
            }
            emitLog("[+] Configuración guardada vía Web: cams=" + mConfig.cameras
                    + " basePort=" + mConfig.basePort
                    + " " + mConfig.width + "x" + mConfig.height
                    + " " + mConfig.format + " " + mConfig.strategy
                    + " " + mConfig.bitrateMbps + "Mbps@" + mConfig.fps + "fps");

            if (!oldName.equals(mConfig.serviceName) || applyNow) {
                registerMdns();
            }
            if (applyNow) {
                new Thread(() -> startStreamingInternal(
                        mConfig.cameras, mConfig.basePort, mConfig.width, mConfig.height,
                        mConfig.strategy, mConfig.format), "WebConfigApply").start();
            }
            resp.put("ok", true);
            resp.put("config", mConfig.toJson());
        } catch (Exception e) {
            try { resp.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return resp;
    }

    @Override
    public void requestStart() {
        new Thread(() -> startStreamingInternal(
                mConfig.cameras, mConfig.basePort, mConfig.width, mConfig.height,
                mConfig.strategy, mConfig.format), "WebStart").start();
    }

    @Override
    public void requestStop() {
        new Thread(() -> {
            stopStreamingInternal();
            updateNotification("Web :" + mConfig.webPort + " | Streams detenidos");
        }, "WebStop").start();
    }

    @Override
    public void log(String msg) {
        emitLog(msg);
    }

    public static String getLocalIpAddress() {
        String bestFallback = null;
        try {
            for (Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces(); en.hasMoreElements(); ) {
                NetworkInterface intf = en.nextElement();
                if (!intf.isUp() || intf.isLoopback()) continue;
                String name = intf.getName() != null ? intf.getName().toLowerCase(Locale.US) : "";
                if (name.startsWith("p2p") || name.startsWith("dummy") || name.startsWith("rmnet") || name.startsWith("lo")) {
                    continue;
                }
                for (Enumeration<InetAddress> enumIpAddr = intf.getInetAddresses(); enumIpAddr.hasMoreElements(); ) {
                    InetAddress inetAddress = enumIpAddr.nextElement();
                    if (!inetAddress.isLoopbackAddress() && inetAddress instanceof Inet4Address) {
                        String ip = inetAddress.getHostAddress();
                        if (name.startsWith("eth")) {
                            return ip;
                        }
                        if (name.startsWith("wlan")) {
                            bestFallback = ip;
                        } else if (bestFallback == null) {
                            bestFallback = ip;
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return bestFallback != null ? bestFallback : "0.0.0.0";
    }

    /**
     * Canal independiente de streaming (1 Surface + MediaCodec H.264 o ImageReader MJPEG + ServerSocket).
     */
    private class StreamChannel {
        final String cameraId;
        final String physicalCameraId;
        final int port;
        final int width;
        final int height;
        final boolean useMjpeg;

        MediaCodec encoder;
        ImageReader imageReader;
        Surface inputSurface;
        Surface encoderInputSurface;
        GlRotationBridge glBridge;
        volatile int rotationDeg = 0;

        ServerSocket serverSocket;
        final Object clientLock = new Object();
        volatile Socket clientSocket;
        volatile OutputStream outputStream;
        volatile boolean clientHttpReady = false;
        volatile byte[] codecConfig;
        volatile byte[] lastKeyframe;
        volatile byte[] lastJpeg;
        volatile byte[] cachedSnapshotJpeg;
        volatile long cachedSnapshotTs = 0;
        final Object snapshotLock = new Object();
        final ArrayBlockingQueue<byte[]> rawTcpQueue = new ArrayBlockingQueue<>(3);
        volatile Thread rawTcpWriterThread;
        volatile Fmp4Muxer.SpsPps spsPps;
        volatile byte[] fmp4InitSegment;
        final List<WebVideoClient> webClients = new CopyOnWriteArrayList<>();

        byte[] getSnapshotJpeg() {
            if (useMjpeg) {
                return lastJpeg;
            }
            synchronized (snapshotLock) {
                long now = System.currentTimeMillis();
                if (cachedSnapshotJpeg != null && (now - cachedSnapshotTs) < 250) {
                    return cachedSnapshotJpeg;
                }
                byte[] cfg = codecConfig;
                byte[] kf = lastKeyframe;
                if (cfg == null || kf == null) return cachedSnapshotJpeg;
                byte[] jpg = SnapshotGenerator.decodeH264KeyframeToJpeg(cfg, kf, width, height);
                if (jpg != null) {
                    cachedSnapshotJpeg = jpg;
                    cachedSnapshotTs = now;
                }
                return cachedSnapshotJpeg;
            }
        }

        private class WebVideoClient {
            final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(4);
            volatile boolean active = true;
            volatile boolean waitingForKeyframe = true;
            int seqNum = 1;
            long decodeTime = 0;

            boolean offerFrame(byte[] payload, boolean isKey) {
                if (!active || payload == null) return false;
                if (!queue.offer(payload)) {
                    queue.clear();
                    if (isKey || useMjpeg) {
                        queue.offer(payload);
                        return false;
                    } else {
                        waitingForKeyframe = true;
                        return true;
                    }
                }
                return false;
            }
        }

        void serveWebClient(Socket socket, OutputStream out) {
            WebVideoClient wvc = new WebVideoClient();
            webClients.add(wvc);
            emitLog(tag() + " Viewer web conectado desde " + socket.getRemoteSocketAddress());
            try {
                socket.setSoTimeout(0);
                socket.setTcpNoDelay(true);
                if (useMjpeg) {
                    String hdr = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: multipart/x-mixed-replace; boundary=--frame\r\n" +
                            "Cache-Control: no-store\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Connection: close\r\n\r\n";
                    out.write(hdr.getBytes());
                    out.flush();
                    while (mStreamingActive && wvc.active && !socket.isClosed()) {
                        byte[] jpeg = wvc.queue.poll(2, TimeUnit.SECONDS);
                        if (jpeg == null) continue;
                        String fh = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + jpeg.length + "\r\n\r\n";
                        out.write(fh.getBytes());
                        out.write(jpeg);
                        out.write("\r\n".getBytes());
                        out.flush();
                    }
                } else {
                    // Esperar brevemente por el segmento init fMP4 (SPS/PPS)
                    int waits = 0;
                    while (fmp4InitSegment == null && waits < 30 && mStreamingActive) {
                        Thread.sleep(100);
                        waits++;
                    }
                    byte[] init = fmp4InitSegment;
                    if (init == null) {
                        String err = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                        out.write(err.getBytes());
                        out.flush();
                        return;
                    }
                    String hdr = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: video/mp4\r\n" +
                            "Cache-Control: no-store\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Connection: close\r\n\r\n";
                    out.write(hdr.getBytes());
                    out.write(init);
                    out.flush();
                    requestSyncFrame();
                    while (mStreamingActive && wvc.active && !socket.isClosed()) {
                        byte[] chunk = wvc.queue.poll(2, TimeUnit.SECONDS);
                        if (chunk == null) continue;
                        out.write(chunk);
                        out.flush();
                    }
                }
            } catch (Exception ignored) {
            } finally {
                wvc.active = false;
                webClients.remove(wvc);
                emitLog(tag() + " Viewer web desconectado.");
            }
        }

        StreamChannel(String cameraId, String physicalCameraId, int port, int width, int height, boolean useMjpeg) {
            this.cameraId = cameraId;
            this.physicalCameraId = physicalCameraId;
            this.port = port;
            this.width = width;
            this.height = height;
            this.useMjpeg = useMjpeg;
        }

        String tag() {
            return "[Cam " + cameraId + " :" + port + "]";
        }

        void initPipeline() throws Exception {
            serverSocket = new ServerSocket(port);
            serverSocket.setReuseAddress(true);

            if (useMjpeg) {
                emitLog(tag() + " Inicializando ImageReader JPEG (" + width + "x" + height + ")...");
                imageReader = ImageReader.newInstance(width, height, ImageFormat.JPEG, 2);
                inputSurface = imageReader.getSurface();
                imageReader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                    private long frameCount = 0;

                    @Override
                    public void onImageAvailable(ImageReader reader) {
                        Image image = null;
                        try {
                            image = reader.acquireLatestImage();
                            if (image == null) return;

                            Image.Plane[] planes = image.getPlanes();
                            if (planes.length > 0) {
                                ByteBuffer buffer = planes[0].getBuffer();
                                int size = buffer.remaining();
                                byte[] jpegData = new byte[size];
                                buffer.get(jpegData);
                                lastJpeg = jpegData;

                                OutputStream os = outputStream;
                                if ((os == null || !clientHttpReady) && webClients.isEmpty()) return;

                                if (!webClients.isEmpty()) {
                                    for (WebVideoClient wvc : webClients) {
                                        wvc.offerFrame(jpegData, true);
                                    }
                                }

                                if (outputStream != null && clientHttpReady) {
                                    synchronized (clientLock) {
                                        if (outputStream != null && clientHttpReady) {
                                            String frameHeader = "--frame\r\n" +
                                                    "Content-Type: image/jpeg\r\n" +
                                                    "Content-Length: " + jpegData.length + "\r\n\r\n";
                                            outputStream.write(frameHeader.getBytes());
                                            outputStream.write(jpegData);
                                            outputStream.write("\r\n".getBytes());
                                            outputStream.flush();
                                        }
                                    }
                                }
                                frameCount++;
                                if (frameCount % 60 == 0) {
                                    emitLog(tag() + " JPEG frame #" + frameCount + " (" + (size / 1024) + " KB)");
                                }
                            }
                        } catch (Exception e) {
                            emitLog(tag() + " Cliente MJPEG desconectado: " + e.getMessage());
                            closeClient();
                        } finally {
                            if (image != null) {
                                image.close();
                            }
                        }
                    }
                }, mBackgroundHandler);
            } else {
                emitLog(tag() + " Inicializando MediaCodec H.264 (" + width + "x" + height + ")...");
                int bitrate = (mConfig != null ? mConfig.bitrateMbps : 3) * 1000000;
                int fps = mConfig != null ? mConfig.fps : 25;
                int iFrameSec = mConfig != null ? mConfig.iFrameIntervalSec : 1;
                boolean lowLat = mConfig == null || mConfig.lowLatencyMode;
                int brMode = (mConfig != null && "vbr".equalsIgnoreCase(mConfig.bitrateMode))
                        ? MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                        : MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR;
                int avcProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline;
                if (mConfig != null && "main".equalsIgnoreCase(mConfig.h264Profile)) {
                    avcProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileMain;
                } else if (mConfig != null && "high".equalsIgnoreCase(mConfig.h264Profile)) {
                    avcProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh;
                }

                encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                boolean configured = false;
                // Tier 1: Perfil H.264 configurado + baja latencia completa
                try {
                    MediaFormat f1 = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
                    f1.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                    f1.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
                    f1.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                    f1.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSec);
                    f1.setInteger(MediaFormat.KEY_PROFILE, avcProfile);
                    f1.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel4);
                    f1.setInteger(MediaFormat.KEY_BITRATE_MODE, brMode);
                    if (lowLat) {
                        f1.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                        f1.setInteger(MediaFormat.KEY_OPERATING_RATE, Math.max(60, fps * 2));
                        f1.setInteger(MediaFormat.KEY_LATENCY, 0);
                        f1.setInteger(MediaFormat.KEY_PRIORITY, 0);
                    }
                    f1.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
                    encoder.configure(f1, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    configured = true;
                    emitLog(tag() + " MediaCodec configurado (" + (mConfig != null ? mConfig.h264Profile : "baseline")
                            + ", " + (mConfig != null ? mConfig.bitrateMode : "cbr")
                            + ", GOP=" + iFrameSec + "s, lowLatency=" + lowLat + ")");
                } catch (IllegalArgumentException ignored) {
                    try { encoder.reset(); } catch (Exception ignored2) {}
                }

                // Tier 2: Sin profile/B-frames explícitos, manteniendo bitrateMode/lowLatency
                if (!configured) {
                    try {
                        MediaFormat f2 = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
                        f2.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                        f2.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
                        f2.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                        f2.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSec);
                        f2.setInteger(MediaFormat.KEY_BITRATE_MODE, brMode);
                        if (lowLat) {
                            f2.setInteger(MediaFormat.KEY_LATENCY, 0);
                            f2.setInteger(MediaFormat.KEY_PRIORITY, 0);
                        }
                        f2.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
                        encoder.configure(f2, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                        configured = true;
                        emitLog(tag() + " MediaCodec en modo compatible (GOP=" + iFrameSec + "s, lowLatency=" + lowLat + ")");
                    } catch (IllegalArgumentException ignored) {
                        try { encoder.reset(); } catch (Exception ignored2) {}
                    }
                }

                // Tier 3: Fallback compatible (emuladores / encoders software)
                if (!configured) {
                    emitLog(tag() + " Reintentando MediaCodec con perfil estándar compatible...");
                    MediaFormat basic = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
                    basic.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                    basic.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
                    basic.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                    basic.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSec);
                    encoder.configure(basic, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                }
                encoderInputSurface = encoder.createInputSurface();
                rotationDeg = mConfig != null ? mConfig.getChannelRotation(cameraId) : 0;
                if (rotationDeg != 0) {
                    try {
                        glBridge = new GlRotationBridge(encoderInputSurface, width, height, rotationDeg);
                        inputSurface = glBridge.startAndGetCameraSurface(cameraId);
                        emitLog(tag() + " Rotación GPU OpenGL ES activa (" + rotationDeg + "°)");
                    } catch (Throwable glErr) {
                        emitLog(tag() + " [!] OpenGL ES rotación no disponible, usando Surface directo: " + glErr.getMessage());
                        glBridge = null;
                        inputSurface = encoderInputSurface;
                    }
                } else {
                    glBridge = null;
                    inputSurface = encoderInputSurface;
                    emitLog(tag() + " Surface hardware directo al encoder (0°, zero-copy)");
                }
                encoder.start();

                Thread pollThread = new Thread(this::pollEncoder, "Encoder-" + cameraId + "-" + port);
                pollThread.start();
                rawTcpWriterThread = new Thread(this::rawTcpWriterLoop, "TcpOut-" + cameraId + "-" + port);
                rawTcpWriterThread.start();
            }

            Thread acceptThread = new Thread(this::acceptLoop, "Accept-" + cameraId + "-" + port);
            acceptThread.start();
        }

        private void acceptLoop() {
            while (mStreamingActive && serverSocket != null && !serverSocket.isClosed()) {
                try {
                    Socket s = serverSocket.accept();
                    s.setTcpNoDelay(true);
                    s.setSendBufferSize(128 * 1024);
                    OutputStream os = s.getOutputStream();

                    closeClient();

                    if (useMjpeg) {
                        boolean isHttp = false;
                        try {
                            s.setSoTimeout(1500);
                            InputStream is = s.getInputStream();
                            byte[] reqBuffer = new byte[1024];
                            int bytesRead = is.read(reqBuffer);
                            if (bytesRead > 0) {
                                String req = new String(reqBuffer, 0, bytesRead);
                                if (req.startsWith("GET")) {
                                    isHttp = true;
                                    String httpResponse = "HTTP/1.1 200 OK\r\n" +
                                            "Content-Type: multipart/x-mixed-replace; boundary=--frame\r\n" +
                                            "Connection: keep-alive\r\n" +
                                            "Access-Control-Allow-Origin: *\r\n\r\n";
                                    os.write(httpResponse.getBytes());
                                    os.flush();
                                }
                            }
                            s.setSoTimeout(0);
                        } catch (Exception ignored) {
                            try { s.setSoTimeout(0); } catch (Exception ignored2) {}
                        }
                        synchronized (clientLock) {
                            clientSocket = s;
                            outputStream = os;
                            clientHttpReady = true;
                        }
                        emitLog(tag() + " Cliente MJPEG conectado desde " + s.getRemoteSocketAddress()
                                + (isHttp ? " (HTTP)" : " (RAW)"));
                    } else {
                        synchronized (clientLock) {
                            clientSocket = s;
                            outputStream = os;
                            if (codecConfig != null) {
                                os.write(codecConfig);
                                os.flush();
                            }
                        }
                        requestSyncFrame();
                        emitLog(tag() + " Cliente H.264 conectado desde " + s.getRemoteSocketAddress());
                    }
                } catch (Exception e) {
                    if (mStreamingActive) {
                        emitLog(tag() + " Error aceptando cliente: " + e.getMessage());
                    }
                }
            }
        }

        private void requestSyncFrame() {
            try {
                if (encoder != null) {
                    Bundle params = new Bundle();
                    params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    encoder.setParameters(params);
                }
            } catch (Exception ignored) {}
        }

        private void rawTcpWriterLoop() {
            long frameCount = 0;
            while (mStreamingActive && encoder != null) {
                try {
                    byte[] data = rawTcpQueue.poll(1, TimeUnit.SECONDS);
                    if (data == null || outputStream == null) continue;
                    try {
                        synchronized (clientLock) {
                            if (outputStream != null) {
                                outputStream.write(data);
                                outputStream.flush();
                            }
                        }
                        frameCount++;
                        if (frameCount % 150 == 0) {
                            emitLog(tag() + " Enviado TCP frame #" + frameCount + " (" + data.length + " bytes)");
                        }
                    } catch (Exception writeEx) {
                        emitLog(tag() + " Cliente H.264 desconectado.");
                        closeClient();
                    }
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        }

        private void pollEncoder() {
            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            while (mStreamingActive && encoder != null) {
                try {
                    int idx = encoder.dequeueOutputBuffer(bufferInfo, 5000);
                    if (idx >= 0) {
                        ByteBuffer buf = encoder.getOutputBuffer(idx);
                        if (buf != null && bufferInfo.size > 0) {
                            buf.position(bufferInfo.offset);
                            buf.limit(bufferInfo.offset + bufferInfo.size);
                            byte[] outData = new byte[bufferInfo.size];
                            buf.get(outData);

                            boolean isConfig = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                            boolean isKeyFrame = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                            if (isConfig) {
                                codecConfig = outData;
                                try {
                                    Fmp4Muxer.SpsPps parsed = Fmp4Muxer.extractSpsPps(outData);
                                    if (parsed != null) {
                                        spsPps = parsed;
                                        fmp4InitSegment = Fmp4Muxer.buildInitSegment(parsed, width, height);
                                    }
                                } catch (Exception ignored) {}
                            } else {
                                if (isKeyFrame) {
                                    lastKeyframe = outData;
                                }
                                if (mRtspServer != null) {
                                    mRtspServer.onH264Frame(cameraId, outData, isKeyFrame, bufferInfo.presentationTimeUs);
                                }
                                if (!webClients.isEmpty() && fmp4InitSegment != null) {
                                    int dur = Fmp4Muxer.TIMESCALE / (mConfig != null ? mConfig.fps : 25);
                                    boolean needSync = false;
                                    for (WebVideoClient wvc : webClients) {
                                        if (!wvc.active) continue;
                                        if (wvc.waitingForKeyframe) {
                                            if (!isKeyFrame) continue;
                                            wvc.waitingForKeyframe = false;
                                        }
                                        try {
                                            byte[] frag = Fmp4Muxer.buildMediaSegment(
                                                    wvc.seqNum++, wvc.decodeTime, dur, outData, isKeyFrame);
                                            wvc.decodeTime += dur;
                                            if (frag != null && wvc.offerFrame(frag, isKeyFrame)) {
                                                needSync = true;
                                            }
                                        } catch (Exception ignored) {}
                                    }
                                    if (needSync) requestSyncFrame();
                                }
                            }

                            if (outputStream != null) {
                                if (!rawTcpQueue.offer(outData)) {
                                    rawTcpQueue.clear();
                                    rawTcpQueue.offer(outData);
                                }
                            }
                        }
                        encoder.releaseOutputBuffer(idx, false);
                    }
                } catch (Exception e) {
                    if (mStreamingActive) {
                        emitLog(tag() + " Error en encoder: " + e.getMessage());
                    }
                    break;
                }
            }
        }

        void closeClient() {
            synchronized (clientLock) {
                clientHttpReady = false;
                if (outputStream != null) {
                    try { outputStream.close(); } catch (Exception ignored) {}
                    outputStream = null;
                }
                if (clientSocket != null) {
                    try { clientSocket.close(); } catch (Exception ignored) {}
                    clientSocket = null;
                }
            }
        }

        void closeAll() {
            closeClient();
            if (serverSocket != null) {
                try { serverSocket.close(); } catch (Exception ignored) {}
                serverSocket = null;
            }
            if (glBridge != null) {
                try { glBridge.release(); } catch (Exception ignored) {}
                glBridge = null;
            }
            if (encoderInputSurface != null) {
                try { encoderInputSurface.release(); } catch (Exception ignored) {}
                encoderInputSurface = null;
            }
            if (encoder != null) {
                try { encoder.stop(); } catch (Exception ignored) {}
                try { encoder.release(); } catch (Exception ignored) {}
                encoder = null;
            }
            if (imageReader != null) {
                try { imageReader.close(); } catch (Exception ignored) {}
                imageReader = null;
            }
        }
    }
}
