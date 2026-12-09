package com.kandao.multistreamer;

import android.content.Context;
import android.media.AudioManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Control API completa para la Kandao Meeting Pro sobre vendor.mediatek.hardware.kandaohidl@1.0
 * + AudioManager del sistema + bus de eventos en tiempo real (HAL / SEI / CV / Audio DOA).
 */
public class KandaoHidlSensorBridge {

    private static final String HIDL_CLASS = "vendor.mediatek.hardware.kandaohidl.V1_0.IKandaohidl";
    private static final String CALLBACK_CLASS = "vendor.mediatek.hardware.kandaohidl.V1_0.IKandaoCallback";
    private static final int MAX_EVENTS = 120;

    public interface EventListener {
        void onEvent(JSONObject event);
    }

    private Context mContext;
    private volatile Object mService;
    private volatile Class<?> mHidlClass;
    private volatile String mLastError = "";
    private volatile boolean mCallbacksSubscribed = false;
    private volatile boolean mAudioPolling = false;
    private volatile String mAudioSource = "none";
    private volatile JSONObject mLastAudioDoa = null;
    private volatile Process mLogcatProc = null;
    private Thread mAudioPollThread;

    private static final Pattern LOGCAT_DOA_PATTERN = Pattern.compile(
            "setKandaoHidlAudioValue::.*?u64TimeStamp\\s*=\\s*(\\d+).*?doa\\s*=\\s*([-\\d.]+).*?VadFlag\\s*=\\s*(\\d+).*?signalLevel\\s*=\\s*([-\\d.]+)");

    private final Deque<JSONObject> mEventHistory = new ArrayDeque<>(MAX_EVENTS);
    private final List<EventListener> mEventListeners = new CopyOnWriteArrayList<>();

    public void attachContext(Context ctx) {
        if (ctx != null) {
            this.mContext = ctx.getApplicationContext();
        }
    }

    public void addEventListener(EventListener listener) {
        if (listener != null) mEventListeners.add(listener);
    }

    public void removeEventListener(EventListener listener) {
        if (listener != null) mEventListeners.remove(listener);
    }

    public List<JSONObject> getEventHistorySnapshot() {
        synchronized (mEventHistory) {
            return new ArrayList<>(mEventHistory);
        }
    }

    public void emitEvent(String type, Object payload) {
        try {
            JSONObject ev = new JSONObject();
            ev.put("ts", new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date()));
            ev.put("epochMs", System.currentTimeMillis());
            ev.put("type", type);
            ev.put("data", payload != null ? payload : JSONObject.NULL);
            synchronized (mEventHistory) {
                if (mEventHistory.size() >= MAX_EVENTS) {
                    mEventHistory.removeFirst();
                }
                mEventHistory.addLast(ev);
            }
            for (EventListener l : mEventListeners) {
                try { l.onEvent(ev); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    public synchronized boolean connect() {
        if (mService != null) return true;
        try {
            mHidlClass = Class.forName(HIDL_CLASS);
            Method m = findMethod(mHidlClass, "getService", 0);
            if (m != null) {
                mService = m.invoke(null);
            } else {
                m = findMethod(mHidlClass, "getService", 1);
                if (m != null) {
                    Class<?> p0 = m.getParameterTypes()[0];
                    mService = (p0 == boolean.class) ? m.invoke(null, false) : m.invoke(null, "default");
                } else {
                    m = findMethod(mHidlClass, "getService", 2);
                    if (m != null) {
                        mService = m.invoke(null, "default", false);
                    }
                }
            }
            if (mService != null) {
                mLastError = "";
                return true;
            }
            mLastError = "IKandaohidl.getService() retornó null";
        } catch (Throwable t) {
            mLastError = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
        return false;
    }

    public boolean setWorkMode(int mode) {
        return invokeSetter("setKandaoHidlWorkMode", mode);
    }

    /**
     * Intenta suscribir callbacks HIDL (setCallback, setCallbackSei, setCallbackCvData)
     * y opcionalmente iniciar polling periódico de KandaoAudio (micrófonos / DOA).
     */
    public synchronized JSONObject configureEvents(boolean subscribeCallbacks, boolean pollAudio, int pollIntervalMs) {
        JSONObject res = new JSONObject();
        try {
            if (subscribeCallbacks && !mCallbacksSubscribed && connect()) {
                JSONObject cbStatus = new JSONObject();
                cbStatus.put("hal", tryRegisterCallback("setCallback", "HAL_EVENT"));
                cbStatus.put("sei", tryRegisterCallback("setCallbackSei", "SEI_EVENT"));
                cbStatus.put("cv", tryRegisterCallback("setCallbackCvData", "CV_EVENT"));
                mCallbacksSubscribed = true;
                res.put("callbacks", cbStatus);
                emitEvent("SYSTEM", "Suscripción a callbacks HIDL intentada: " + cbStatus.toString());
            }

            if (pollAudio) {
                startAudioPolling(Math.max(200, Math.min(5000, pollIntervalMs)));
            } else {
                stopAudioPolling();
            }
            res.put("ok", true);
            res.put("callbacksSubscribed", mCallbacksSubscribed);
            res.put("audioPolling", mAudioPolling);
        } catch (Exception e) {
            try { res.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return res;
    }

    private String tryRegisterCallback(String setterName, final String eventType) {
        try {
            Class<?> cbInterface = Class.forName(CALLBACK_CLASS);
            Method setter = null;
            for (Method m : mService.getClass().getMethods()) {
                if (setterName.equals(m.getName()) && m.getParameterTypes().length == 1) {
                    setter = m;
                    break;
                }
            }
            if (setter == null) return "method_not_found";

            Object proxy = Proxy.newProxyInstance(
                    cbInterface.getClassLoader(),
                    new Class<?>[]{cbInterface},
                    (p, method, args) -> {
                        if ("onNotify".equals(method.getName()) && args != null && args.length > 0) {
                            emitEvent(eventType, summarizeObjectFields(args[0]));
                        }
                        return null;
                    });
            setter.invoke(mService, proxy);
            return "subscribed";
        } catch (Throwable t) {
            return "err:" + t.getClass().getSimpleName() + ":" + t.getMessage();
        }
    }

    private synchronized void startAudioPolling(final int intervalMs) {
        if (mAudioPolling) return;
        mAudioPolling = true;
        mAudioPollThread = new Thread(() -> {
            if (connect()) {
                mAudioSource = "hidl";
                while (mAudioPolling) {
                    try {
                        Object audioVal = readAudioValue();
                        Object payload = summarizeObjectFields(audioVal);
                        if (payload instanceof JSONObject) {
                            mLastAudioDoa = (JSONObject) payload;
                        }
                        emitEvent("AUDIO_DOA", payload);
                        Thread.sleep(intervalMs);
                    } catch (InterruptedException e) {
                        break;
                    } catch (Throwable ignored) {}
                }
                return;
            }

            // Fallback estándar vía permiso android.permission.READ_LOGS:
            // El HAL nativo Kandaohidl emite doa, VadFlag y signalLevel en logcat (~30 Hz).
            mAudioSource = "logcat_hal";
            long lastEmitMs = 0L;
            int lastVad = -1;
            while (mAudioPolling) {
                Process proc = null;
                try {
                    proc = new ProcessBuilder("logcat", "-v", "raw", "-T", "1").redirectErrorStream(true).start();
                    mLogcatProc = proc;
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                        String line;
                        while (mAudioPolling && (line = br.readLine()) != null) {
                            if (!line.contains("setKandaoHidlAudioValue::")) continue;
                            Matcher m = LOGCAT_DOA_PATTERN.matcher(line);
                            if (!m.find()) continue;

                            long ts = Long.parseLong(m.group(1));
                            double doa = Double.parseDouble(m.group(2));
                            int vad = Integer.parseInt(m.group(3));
                            double level = Double.parseDouble(m.group(4));

                            JSONObject payload = new JSONObject();
                            payload.put("doa", doa);
                            payload.put("angleDeg", doa);
                            payload.put("vad", vad);
                            payload.put("speaking", vad != 0);
                            payload.put("level", level);
                            payload.put("u64TimeStamp", ts);
                            payload.put("source", "logcat_hal");
                            mLastAudioDoa = payload;

                            long now = System.currentTimeMillis();
                            boolean vadChanged = (lastVad != -1 && vad != lastVad);
                            if (vadChanged || (now - lastEmitMs) >= intervalMs) {
                                lastEmitMs = now;
                                lastVad = vad;
                                emitEvent("AUDIO_DOA", payload);
                            }
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (proc != null) {
                        try { proc.destroy(); } catch (Throwable ignored) {}
                    }
                    mLogcatProc = null;
                }
                if (mAudioPolling) {
                    try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
                }
            }
        }, "KandaoAudioPoller");
        mAudioPollThread.start();
    }

    public synchronized void stopAudioPolling() {
        mAudioPolling = false;
        Process p = mLogcatProc;
        if (p != null) {
            try { p.destroy(); } catch (Throwable ignored) {}
            mLogcatProc = null;
        }
        if (mAudioPollThread != null) {
            mAudioPollThread.interrupt();
            mAudioPollThread = null;
        }
    }

    /**
     * Lee el estado completo de control de la Kandao (parámetros HIDL + AudioManager + métodos disponibles).
     */
    public JSONObject readControlStateJson() {
        JSONObject out = new JSONObject();
        try {
            boolean ok = connect();
            out.put("hidlConnected", ok);
            out.put("hidlError", mLastError);
            out.put("callbacksSubscribed", mCallbacksSubscribed);
            out.put("audioPolling", mAudioPolling);
            out.put("audioSource", mAudioSource);
            if (mLastAudioDoa != null) {
                out.put("audioDoa", mLastAudioDoa);
            }

            // Parámetros de AudioManager del sistema (siempre disponibles sin HIDL)
            JSONObject sysAudio = new JSONObject();
            if (mContext != null) {
                AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    sysAudio.put("volume", am.getStreamVolume(AudioManager.STREAM_MUSIC));
                    sysAudio.put("maxVolume", am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                    sysAudio.put("micMuted", am.isMicrophoneMute());
                }
            }
            out.put("systemAudio", sysAudio);

            JSONObject params = new JSONObject();
            if (ok && mService != null) {
                params.put("workMode", safeInvokeZeroArg("getKandaoHidlWorkMode"));
                params.put("evValue", safeInvokeZeroArg("getKandaoHidlEvValue"));
                params.put("fovLock", safeInvokeZeroArg("getKandaoHidlFovLock"));
                params.put("muteState", safeInvokeZeroArg("getKandaoHidlMuteState"));
                params.put("mirrorState", safeInvokeZeroArg("getKandaoHidlMirrorState"));
                params.put("panoramaState", safeInvokeZeroArg("getKandaoHidlPanoramaState"));
                params.put("rotationState", safeInvokeZeroArg("getKandaoHidlRotationState"));
                params.put("aiSensitivityState", safeInvokeZeroArg("getKandaoHidlAiSensitvityState"));
                params.put("hdmiModeEnableSwitch", safeInvokeZeroArg("getKandaoHidlHdmiModeEnableSwitch"));
                params.put("hdmiResolution", safeInvokeZeroArg("getKandaoHidlHdmiResolution"));
                params.put("homeKeyEnable", safeInvokeZeroArg("getKandaoHidlHomeKeyEnable"));
                params.put("focus", safeInvokeZeroArg("getKandaoHidlFocus"));
                params.put("modeValue", safeInvokeZeroArg("getKandaoHidlModeValue"));
                params.put("cvExternalMode", safeInvokeZeroArg("getKandaoHidlCvExternalMode"));
                params.put("deviceState", safeInvokeZeroArg("getKandaoHidlDeviceState"));
                params.put("audioTimestamp", safeInvokeZeroArg("getKandaoHidlAudioTimeStamp"));
                params.put("nextAudioCaptureTs", safeInvokeZeroArg("getKandaoHidlNextAudioCaptureTs"));
                Object rawCv = safeInvokeZeroArg("getKandaoHidlCvData");
                params.put("cvData", summarizeValue(rawCv));
                params.put("cvDataText", bytesListToUtf8(rawCv));
                params.put("seiInfo", summarizeValue(safeInvokeZeroArg("getKandaoHidlSeiInfo")));
                params.put("audioValue", summarizeObjectFields(readAudioValue()));

                JSONArray methods = new JSONArray();
                for (Method m : mHidlClass.getDeclaredMethods()) {
                    String name = m.getName();
                    if (name.contains("Kandao") || name.contains("Audio") || name.contains("Callback") || name.contains("Service")) {
                        StringBuilder sig = new StringBuilder(name).append("(");
                        Class<?>[] pts = m.getParameterTypes();
                        for (int i = 0; i < pts.length; i++) {
                            if (i > 0) sig.append(", ");
                            sig.append(pts[i].getSimpleName());
                        }
                        sig.append(") -> ").append(m.getReturnType().getSimpleName());
                        methods.put(sig.toString());
                    }
                }
                out.put("hidlMethods", methods);
            }
            out.put("params", params);
        } catch (Throwable t) {
            try { out.put("error", t.getClass().getSimpleName() + ": " + t.getMessage()); } catch (Exception ignored) {}
        }
        return out;
    }

    /**
     * Alias compatible con /api/sensors.
     */
    public JSONObject readSensorsJson() {
        return readControlStateJson();
    }

    /**
     * Aplica uno o varios parámetros de control enviados vía POST /api/kandao/param.
     */
    public JSONObject applyParams(JSONObject body) {
        JSONObject results = new JSONObject();
        JSONObject applied = new JSONObject();
        try {
            Iterator<String> keys = body.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                Object val = body.get(k);
                String status;
                switch (k) {
                    case "volume":
                        status = setSystemVolume(((Number) val).intValue()) ? "ok" : "failed";
                        break;
                    case "sysMicMute":
                        status = setSystemMicMute(toBoolean(val)) ? "ok" : "failed";
                        break;
                    case "workMode":
                        status = invokeSetter("setKandaoHidlWorkMode", val) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    case "evValue":
                        status = invokeSetter("setKandaoHidlEvValue", val) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    case "fovLock":
                        status = invokeSetter("setKandaoHidlFovLock", val) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    case "muteState":
                        status = invokeSetter("setKandaoHidlMuteState", val) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    case "mirrorState":
                        status = invokeSetter("setKandaoHidlMirrorState", val) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    case "panoramaState":
                        status = invokeSetter("setKandaoHidlPanoramaState", val) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    case "rotationState":
                        status = invokeSetter("setKandaoHidlRotationState", val) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    case "aiSensitivityState":
                        status = invokeSetter("setKandaoHidlAiSensitvityState", val) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    case "hdmiModeEnableSwitch":
                        status = invokeSetter("setKandaoHidlHdmiModeEnableSwitch", val) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    case "hdmiResolution":
                        status = invokeSetter("setKandaoHidlHdmiResolution", val) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    case "homeKeyEnable":
                        status = invokeSetter("setKandaoHidlHomeKeyEnable", val) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    case "keyLed":
                        status = invokeSetter("setKandaoHidlKeyLed", val) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    case "focus":
                        status = invokeSetter("setKandaoHidlFocus", val) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    case "modeValue":
                        status = invokeSetter("setKandaoHidlModeValue", val) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    case "cvExternalMode":
                        status = invokeSetter("setKandaoHidlCvExternalMode", val) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    case "cvCommand":
                        status = sendCvCommandUtf8(String.valueOf(val)) ? "ok" : "hidl_err:" + mLastError;
                        break;
                    default:
                        status = "unknown_param";
                        break;
                }
                applied.put(k, status);
                emitEvent("PARAM_SET", k + "=" + val + " -> " + status);
            }
            results.put("ok", true);
            results.put("applied", applied);
        } catch (Exception e) {
            try { results.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return results;
    }

    /**
     * Invoca cualquier método de IKandaohidl por nombre y argumentos JSON (POST /api/kandao/invoke).
     */
    public JSONObject invokeDynamic(String methodName, JSONArray argsArr) {
        JSONObject out = new JSONObject();
        try {
            if (!connect()) {
                out.put("error", "HIDL no conectado: " + mLastError);
                return out;
            }
            int argCount = argsArr != null ? argsArr.length() : 0;
            for (Method m : mService.getClass().getMethods()) {
                if (!m.getName().equals(methodName)) continue;
                Class<?>[] pts = m.getParameterTypes();
                if (pts.length != argCount) continue;
                Object[] converted = new Object[argCount];
                for (int i = 0; i < argCount; i++) {
                    converted[i] = coerceArg(argsArr.get(i), pts[i]);
                }
                Object ret = m.invoke(mService, converted);
                out.put("ok", true);
                out.put("method", methodName);
                out.put("result", summarizeObjectFields(ret));
                emitEvent("HIDL_INVOKE", methodName + " -> " + String.valueOf(ret));
                return out;
            }
            out.put("error", "Método no encontrado o firma incompatible: " + methodName + "(" + argCount + " args)");
        } catch (Throwable t) {
            try { out.put("error", t.getClass().getSimpleName() + ": " + t.getMessage()); } catch (Exception ignored) {}
        }
        return out;
    }

    private boolean sendCvCommandUtf8(String cmd) {
        if (!connect() || cmd == null) return false;
        try {
            ArrayList<Byte> bytes = new ArrayList<>();
            for (byte b : cmd.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
                bytes.add(b);
            }
            for (Method m : mService.getClass().getMethods()) {
                if ("setKandaoHidlCvData".equals(m.getName()) && m.getParameterTypes().length == 1) {
                    m.invoke(mService, bytes);
                    mLastError = "";
                    return true;
                }
            }
            mLastError = "method_not_found:setKandaoHidlCvData";
        } catch (Throwable t) {
            mLastError = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
        return false;
    }

    private static String bytesListToUtf8(Object v) {
        try {
            if (v instanceof List) {
                List<?> list = (List<?>) v;
                byte[] b = new byte[list.size()];
                for (int i = 0; i < list.size(); i++) {
                    Object o = list.get(i);
                    b[i] = (o instanceof Number) ? ((Number) o).byteValue() : 0;
                }
                return new String(b, java.nio.charset.StandardCharsets.UTF_8);
            }
            if (v instanceof byte[]) {
                return new String((byte[]) v, java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {}
        return "";
    }

    private boolean invokeSetter(String methodName, Object rawVal) {
        if (!connect()) return false;
        try {
            for (Method m : mService.getClass().getMethods()) {
                if (!methodName.equals(m.getName()) || m.getParameterTypes().length != 1) continue;
                Object converted = coerceArg(rawVal, m.getParameterTypes()[0]);
                m.invoke(mService, converted);
                mLastError = "";
                return true;
            }
            mLastError = "method_not_found:" + methodName;
        } catch (Throwable t) {
            mLastError = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
        return false;
    }

    private boolean setSystemVolume(int vol) {
        if (mContext == null) return false;
        try {
            AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int clamped = Math.max(0, Math.min(max, vol));
            am.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean setSystemMicMute(boolean mute) {
        if (mContext == null) return false;
        try {
            AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;
            am.setMicrophoneMute(mute);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean toBoolean(Object val) {
        if (val instanceof Boolean) return (Boolean) val;
        if (val instanceof Number) return ((Number) val).intValue() != 0;
        return "true".equalsIgnoreCase(String.valueOf(val)) || "1".equals(String.valueOf(val));
    }

    private static Object coerceArg(Object raw, Class<?> target) {
        if (target == boolean.class || target == Boolean.class) return toBoolean(raw);
        if (target == byte.class || target == Byte.class) {
            if (raw instanceof Boolean) return (byte) (((Boolean) raw) ? 1 : 0);
            return (byte) Integer.parseInt(String.valueOf(raw));
        }
        if (target == short.class || target == Short.class) return (short) Integer.parseInt(String.valueOf(raw));
        if (target == int.class || target == Integer.class) {
            if (raw instanceof Boolean) return ((Boolean) raw) ? 1 : 0;
            return Integer.parseInt(String.valueOf(raw));
        }
        if (target == long.class || target == Long.class) return Long.parseLong(String.valueOf(raw));
        if (target == float.class || target == Float.class) return Float.parseFloat(String.valueOf(raw));
        if (target == double.class || target == Double.class) return Double.parseDouble(String.valueOf(raw));
        if (target == String.class) return String.valueOf(raw);
        return raw;
    }

    private Object readAudioValue() {
        try {
            Object tsObj = safeInvokeZeroArg("getKandaoHidlAudioTimeStamp");
            long ts = (tsObj instanceof Number) ? ((Number) tsObj).longValue() : 0L;
            for (Method m : mService.getClass().getMethods()) {
                if (!"getKandaoHidlAudioValue".equals(m.getName())) continue;
                Class<?>[] pts = m.getParameterTypes();
                if (pts.length == 0) {
                    return m.invoke(mService);
                } else if (pts.length == 1 && (pts[0] == long.class || pts[0] == Long.class)) {
                    return m.invoke(mService, ts);
                }
            }
        } catch (Throwable t) {
            return "error: " + t.getClass().getSimpleName() + ": " + t.getMessage();
        }
        return null;
    }

    private Object safeInvokeZeroArg(String methodName) {
        try {
            Method m = findMethod(mService.getClass(), methodName, 0);
            if (m != null) {
                return m.invoke(mService);
            }
        } catch (Throwable t) {
            return "err:" + t.getClass().getSimpleName();
        }
        return null;
    }

    private static Method findMethod(Class<?> cls, String name, int paramCount) {
        for (Method m : cls.getMethods()) {
            if (m.getName().equals(name) && m.getParameterTypes().length == paramCount) {
                return m;
            }
        }
        return null;
    }

    private static Object summarizeValue(Object v) {
        if (v == null) return JSONObject.NULL;
        if (v instanceof List) {
            List<?> list = (List<?>) v;
            JSONArray arr = new JSONArray();
            int limit = Math.min(list.size(), 64);
            for (int i = 0; i < limit; i++) arr.put(list.get(i));
            return arr;
        }
        if (v instanceof byte[]) {
            byte[] b = (byte[]) v;
            JSONArray arr = new JSONArray();
            int limit = Math.min(b.length, 64);
            for (int i = 0; i < limit; i++) arr.put(b[i] & 0xFF);
            return arr;
        }
        return v;
    }

    private static Object summarizeObjectFields(Object obj) {
        if (obj == null) return JSONObject.NULL;
        if (obj instanceof String || obj instanceof Number || obj instanceof Boolean) return obj;
        if (obj instanceof List || obj instanceof byte[]) return summarizeValue(obj);
        JSONObject map = new JSONObject();
        try {
            map.put("_class", obj.getClass().getName());
            for (Field f : obj.getClass().getFields()) {
                try {
                    map.put(f.getName(), summarizeValue(f.get(obj)));
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return map;
    }
}
