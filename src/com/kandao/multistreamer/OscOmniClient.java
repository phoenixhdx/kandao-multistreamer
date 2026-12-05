package com.kandao.multistreamer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Cliente HTTP para la API Google OSC v2 de MeetingHost (http://127.0.0.1:8080/osc/*).
 *
 * Permite activar/detener el servidor RTSP nativo del Modo Omni (stitched por hardware MediaTek
 * con hostTimeForPts=false para que use el reloj interno de la cámara) y enviar comandos CV,
 * exposición, volumen o beep sin requerir privilegios root ni tocar /system.
 */
public class OscOmniClient {

    public interface Logger {
        void log(String msg);
    }

    private static final String BASE_URL = "http://127.0.0.1:8080";
    private final Logger mLogger;
    private final String mHostUuid = UUID.nameUUIDFromBytes("kandao-multistreamer-omni-v1".getBytes(StandardCharsets.UTF_8)).toString();

    private volatile boolean mOmniActive = false;
    private volatile String mSessionId = "";
    private volatile int mStreamMode = 1;
    private volatile int mBitrate = 4000000;
    private volatile boolean mHostTimeForPts = false;
    private volatile String mRtspUrl = "";
    private volatile String mLastError = "";
    private volatile JSONObject mLastStartResults = null;

    private ScheduledExecutorService mHeartbeatExec;

    public OscOmniClient(Logger logger) {
        this.mLogger = logger;
    }

    public boolean isOmniActive() {
        return mOmniActive;
    }

    public String getRtspUrl() {
        return mRtspUrl;
    }

    public synchronized JSONObject getStatusJson(String localIp) {
        JSONObject obj = new JSONObject();
        try {
            boolean reachable = false;
            JSONObject oscInfo = null;
            try {
                String infoStr = httpGet(BASE_URL + "/osc/info", 1200);
                if (infoStr != null && !infoStr.isEmpty()) {
                    reachable = true;
                    oscInfo = new JSONObject(infoStr);
                }
            } catch (Exception ignored) {}

            obj.put("oscAvailable", reachable);
            obj.put("oscEndpoint", BASE_URL);
            obj.put("active", mOmniActive);
            obj.put("sessionId", mSessionId);
            obj.put("streamMode", mStreamMode);
            obj.put("bitrate", mBitrate);
            obj.put("hostTimeForPts", mHostTimeForPts);
            String url = mRtspUrl;
            if ((url == null || url.isEmpty()) && mOmniActive && localIp != null && !localIp.isEmpty()) {
                url = "rtsp://" + localIp + ":8554/live";
            }
            obj.put("rtspUrl", url != null ? url : "");
            if (!mLastError.isEmpty()) {
                obj.put("lastError", mLastError);
            }
            if (oscInfo != null) {
                obj.put("oscInfo", oscInfo);
            }
            if (mLastStartResults != null) {
                obj.put("startResults", mLastStartResults);
            }
        } catch (Exception ignored) {}
        return obj;
    }

    /**
     * Abre sesión OSC, inicia el servidor RTSP nativo de MeetingHost (Modo Omni) y
     * arranca un heartbeat automático cada 10s para mantener viva la sesión.
     */
    public synchronized JSONObject startOmniRtsp(int streamMode, int bitrate, boolean hostTimeForPts, String localIp) {
        JSONObject out = new JSONObject();
        try {
            mStreamMode = streamMode;
            mBitrate = Math.max(500000, Math.min(20000000, bitrate));
            mHostTimeForPts = hostTimeForPts;
            mLastError = "";

            // 1) Abrir sesión OSC
            if (mSessionId == null || mSessionId.isEmpty()) {
                JSONObject startParams = new JSONObject();
                startParams.put("timeout", 20);
                startParams.put("hostUuid", mHostUuid);
                startParams.put("hostName", "KandaoMultiStreamer");

                JSONObject sessionResp = executeCommand("camera.startSession", startParams, 3000);
                JSONObject results = sessionResp.optJSONObject("results");
                String sid = results != null ? results.optString("sessionId", "") : "";
                if (sid.isEmpty()) {
                    mLastError = "MeetingHost no devolvió sessionId: " + sessionResp.toString();
                    out.put("ok", false);
                    out.put("error", mLastError);
                    out.put("raw", sessionResp);
                    return out;
                }
                mSessionId = sid;
            }

            // 2) Iniciar servidor RTSP de MeetingHost (con hostTimeForPts=false por defecto)
            JSONObject rtspParams = new JSONObject();
            rtspParams.put("sessionId", mSessionId);
            rtspParams.put("streamMode", mStreamMode);
            rtspParams.put("bitrate", mBitrate);
            rtspParams.put("hostTimeForPts", mHostTimeForPts);

            JSONObject rtspResp = executeCommand("camera.startRtspServer", rtspParams, 5000);
            String state = rtspResp.optString("state", "");
            if ("error".equalsIgnoreCase(state)) {
                mLastError = "startRtspServer falló: " + rtspResp.toString();
                out.put("ok", false);
                out.put("error", mLastError);
                out.put("raw", rtspResp);
                return out;
            }

            JSONObject resObj = rtspResp.optJSONObject("results");
            mLastStartResults = resObj;
            String detectedUrl = extractRtspUrl(resObj, localIp);
            mRtspUrl = detectedUrl;
            mOmniActive = true;
            startHeartbeat();

            if (mLogger != null) {
                mLogger.log("[+] Modo Omni (MeetingHost RTSP) activo -> " + mRtspUrl
                        + " (mode=" + mStreamMode + ", bitrate=" + (mBitrate / 1000) + "kbps, hostTimeForPts=" + mHostTimeForPts + ")");
            }

            out.put("ok", true);
            out.put("active", true);
            out.put("sessionId", mSessionId);
            out.put("rtspUrl", mRtspUrl);
            out.put("raw", rtspResp);
            return out;
        } catch (Exception e) {
            mLastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            if (mLogger != null) {
                mLogger.log("[-] Error activando Modo Omni (OSC :8080): " + mLastError);
            }
            try {
                out.put("ok", false);
                out.put("error", mLastError);
            } catch (Exception ignored) {}
            return out;
        }
    }

    /**
     * Detiene el servidor RTSP de MeetingHost y cierra/desvincula la sesión OSC.
     */
    public synchronized JSONObject stopOmniRtsp() {
        JSONObject out = new JSONObject();
        stopHeartbeat();
        try {
            if (mSessionId != null && !mSessionId.isEmpty()) {
                try {
                    JSONObject p = new JSONObject();
                    p.put("sessionId", mSessionId);
                    executeCommand("camera.stopRtspServer", p, 2500);
                } catch (Exception ignored) {}
                try {
                    JSONObject p = new JSONObject();
                    p.put("sessionId", mSessionId);
                    p.put("unbind", true);
                    executeCommand("camera.closeSession", p, 2500);
                } catch (Exception ignored) {}
            }
            mOmniActive = false;
            mSessionId = "";
            mRtspUrl = "";
            mLastStartResults = null;
            if (mLogger != null) {
                mLogger.log("[*] Modo Omni (MeetingHost RTSP) detenido.");
            }
            out.put("ok", true);
            out.put("active", false);
        } catch (Exception e) {
            mOmniActive = false;
            mSessionId = "";
            try {
                out.put("ok", false);
                out.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    public synchronized JSONObject execCvCommand(String command) {
        return sendWithSession("camera.execCvCommand", p -> p.put("command", command != null ? command : ""));
    }

    public synchronized JSONObject setExposure(double ev) {
        return sendWithSession("camera.setOptions", p -> {
            JSONObject opts = new JSONObject();
            opts.put("exposureCompensation", ev);
            p.put("options", opts);
        });
    }

    public synchronized JSONObject setVolume(int volume) {
        return sendWithSession("camera.setVolume", p -> p.put("volume", Math.max(0, Math.min(100, volume))));
    }

    public synchronized JSONObject beep(int type) {
        return sendWithSession("camera.beep", p -> {
            p.put("uuid", mHostUuid);
            p.put("type", type);
        });
    }

    private interface ParamFiller {
        void fill(JSONObject params) throws Exception;
    }

    private JSONObject sendWithSession(String commandName, ParamFiller filler) {
        JSONObject out = new JSONObject();
        try {
            boolean tempSession = false;
            if (mSessionId == null || mSessionId.isEmpty()) {
                JSONObject startParams = new JSONObject();
                startParams.put("timeout", 15);
                startParams.put("hostUuid", mHostUuid);
                startParams.put("hostName", "KandaoMultiStreamer");
                JSONObject sr = executeCommand("camera.startSession", startParams, 2500);
                JSONObject res = sr.optJSONObject("results");
                String sid = res != null ? res.optString("sessionId", "") : "";
                if (sid.isEmpty()) {
                    out.put("ok", false);
                    out.put("error", "No se pudo abrir sesión OSC en MeetingHost (:8080)");
                    return out;
                }
                mSessionId = sid;
                tempSession = true;
            }

            JSONObject params = new JSONObject();
            params.put("sessionId", mSessionId);
            filler.fill(params);
            JSONObject resp = executeCommand(commandName, params, 3000);

            if (tempSession && !mOmniActive) {
                try {
                    JSONObject cp = new JSONObject();
                    cp.put("sessionId", mSessionId);
                    cp.put("unbind", true);
                    executeCommand("camera.closeSession", cp, 2000);
                } catch (Exception ignored) {}
                mSessionId = "";
            }

            out.put("ok", !"error".equalsIgnoreCase(resp.optString("state", "")));
            out.put("raw", resp);
            return out;
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
            } catch (Exception ignored) {}
            return out;
        }
    }

    private void startHeartbeat() {
        stopHeartbeat();
        mHeartbeatExec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "OscOmniHeartbeat");
            t.setDaemon(true);
            return t;
        });
        mHeartbeatExec.scheduleWithFixedDelay(() -> {
            if (!mOmniActive || mSessionId == null || mSessionId.isEmpty()) return;
            try {
                JSONObject p = new JSONObject();
                p.put("sessionId", mSessionId);
                p.put("timeout", 20);
                executeCommand("camera.updateSession", p, 2500);
            } catch (Exception e) {
                mLastError = "heartbeat: " + e.getMessage();
            }
        }, 10, 10, TimeUnit.SECONDS);
    }

    private void stopHeartbeat() {
        if (mHeartbeatExec != null) {
            mHeartbeatExec.shutdownNow();
            mHeartbeatExec = null;
        }
    }

    public void shutdown() {
        stopHeartbeat();
    }

    private static String extractRtspUrl(JSONObject results, String localIp) {
        if (results != null) {
            String[] keys = new String[]{"rtspUrl", "url", "uri", "streamUrl", "rtsp"};
            for (String k : keys) {
                String v = results.optString(k, "").trim();
                if (v.startsWith("rtsp://")) {
                    if (localIp != null && !localIp.isEmpty() && v.contains("127.0.0.1")) {
                        v = v.replace("127.0.0.1", localIp);
                    }
                    return v;
                }
            }
            int port = results.optInt("port", results.optInt("rtspPort", 8554));
            String path = results.optString("path", "live");
            if (path.startsWith("/")) path = path.substring(1);
            if (localIp != null && !localIp.isEmpty()) {
                return "rtsp://" + localIp + ":" + port + "/" + path;
            }
        }
        return (localIp != null && !localIp.isEmpty())
                ? "rtsp://" + localIp + ":8554/live"
                : "rtsp://127.0.0.1:8554/live";
    }

    private JSONObject executeCommand(String name, JSONObject params, int timeoutMs) throws Exception {
        JSONObject req = new JSONObject();
        req.put("name", name);
        req.put("parameters", params != null ? params : new JSONObject());
        String respStr = httpPostJson(BASE_URL + "/osc/commands/execute", req.toString(), timeoutMs);
        if (respStr == null || respStr.trim().isEmpty()) {
            return new JSONObject();
        }
        return new JSONObject(respStr);
    }

    private static String httpGet(String urlStr, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        try {
            InputStream is = conn.getResponseCode() >= 400 ? conn.getErrorStream() : conn.getInputStream();
            return readStream(is);
        } finally {
            conn.disconnect();
        }
    }

    private static String httpPostJson(String urlStr, String jsonBody, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        byte[] payload = jsonBody.getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(payload.length);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload);
            os.flush();
        }
        try {
            InputStream is = conn.getResponseCode() >= 400 ? conn.getErrorStream() : conn.getInputStream();
            return readStream(is);
        } finally {
            conn.disconnect();
        }
    }

    private static String readStream(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) >= 0) {
            baos.write(buf, 0, n);
        }
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }
}
