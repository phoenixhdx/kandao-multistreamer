package com.kandao.multistreamer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * Servidor HTTP embebido para configurar, controlar (Kandao Control API + SSE),
 * descubrir (UPnP/SSDP + ONVIF SOAP) y visualizar (<video> fMP4 / MJPEG / Snapshot JPEG)
 * la Kandao Meeting Pro desde cualquier navegador o cliente HTTP.
 */
public class WebServer {

    public interface Controller {
        JSONObject getStatusJson();
        List<String> getLogsSnapshot();
        JSONObject updateConfig(JSONObject body, boolean applyNow);
        void requestStart();
        void requestStop();
        String getUpnpDeviceXml();
        String handleOnvifSoap(String path, String soapXml);
        JSONObject getSensorsJson();
        JSONObject getKandaoControlState();
        JSONObject applyKandaoParams(JSONObject body);
        JSONObject invokeKandaoMethod(String method, JSONArray args);
        JSONObject configureKandaoEvents(boolean subCb, boolean pollAudio, int intervalMs);
        List<JSONObject> getKandaoEvents();
        void serveKandaoEventStream(Socket socket, OutputStream out);
        byte[] getSnapshotJpeg(String cameraId);
        JSONArray listPresets();
        JSONObject savePreset(JSONObject body);
        JSONObject applyPreset(String id);
        JSONObject deletePreset(String id);
        boolean attachWebVideoClient(String cameraId, Socket socket, OutputStream out);
        long getNtpTimeMs();
        JSONObject getClockJson(Long clientSendMs);
        boolean triggerNtpSync();
        JSONObject getOmniStatus();
        JSONObject startOmniMode(JSONObject body);
        JSONObject stopOmniMode(JSONObject body);
        JSONObject omniExecCv(String command);
        JSONObject omniBeep(int type);
        JSONObject restartAdbDaemon();
        JSONObject rotateChannel(String cameraId, Integer absoluteRotation, Integer deltaRotation);
        JSONObject getFactoryCalibrationJson();
        void log(String msg);
    }

    private final int mPort;
    private final Controller mController;
    private volatile boolean mRunning = false;
    private ServerSocket mServerSocket;
    private Thread mAcceptThread;

    public WebServer(int port, Controller controller) {
        this.mPort = port;
        this.mController = controller;
    }

    public void start() {
        if (mRunning) return;
        mRunning = true;
        mAcceptThread = new Thread(this::acceptLoop, "MultiStreamWebServer");
        mAcceptThread.start();
    }

    public void stop() {
        mRunning = false;
        if (mServerSocket != null) {
            try { mServerSocket.close(); } catch (Exception ignored) {}
            mServerSocket = null;
        }
    }

    private void acceptLoop() {
        try {
            mServerSocket = new ServerSocket(mPort);
            mServerSocket.setReuseAddress(true);
            mController.log("[+] Panel Web HTTP escuchando en http://" + MultiStreamService.getLocalIpAddress() + ":" + mPort + "/");
            while (mRunning && !mServerSocket.isClosed()) {
                try {
                    final Socket client = mServerSocket.accept();
                    new Thread(() -> handleClient(client), "WebReq").start();
                } catch (Exception e) {
                    if (mRunning) {
                        mController.log("[-] WebServer accept error: " + e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            mController.log("[-] No se pudo iniciar WebServer en puerto " + mPort + ": " + e.getMessage());
        }
    }

    private void handleClient(Socket socket) {
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(5000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String requestLine = reader.readLine();
            if (requestLine == null || requestLine.isEmpty()) {
                socket.close();
                return;
            }

            String[] parts = requestLine.split(" ");
            String method = parts.length > 0 ? parts[0].toUpperCase(Locale.US) : "GET";
            String rawPath = parts.length > 1 ? parts[1] : "/";
            int qIdx = rawPath.indexOf('?');
            String path = qIdx >= 0 ? rawPath.substring(0, qIdx) : rawPath;

            int contentLength = 0;
            String headerLine;
            while ((headerLine = reader.readLine()) != null && !headerLine.isEmpty()) {
                int colon = headerLine.indexOf(':');
                if (colon > 0) {
                    String name = headerLine.substring(0, colon).trim().toLowerCase(Locale.US);
                    String val = headerLine.substring(colon + 1).trim();
                    if ("content-length".equals(name)) {
                        try { contentLength = Integer.parseInt(val); } catch (NumberFormatException ignored) {}
                    }
                }
            }

            String bodyStr = "";
            if (contentLength > 0 && contentLength < 65536) {
                char[] buf = new char[contentLength];
                int readTotal = 0;
                while (readTotal < contentLength) {
                    int r = reader.read(buf, readTotal, contentLength - readTotal);
                    if (r < 0) break;
                    readTotal += r;
                }
                bodyStr = new String(buf, 0, readTotal);
            }

            boolean isGetOrHead = "GET".equals(method) || "HEAD".equals(method);
            boolean headOnly = "HEAD".equals(method);

            if ("OPTIONS".equals(method)) {
                sendText(out, "204 No Content", "text/plain", "", false);
            } else if (isGetOrHead && ("/".equals(path) || "/index.html".equals(path))) {
                sendText(out, "200 OK", "text/html; charset=utf-8", buildHtmlPage(), headOnly);
            } else if (isGetOrHead && "/upnp/device.xml".equals(path)) {
                sendText(out, "200 OK", "text/xml; charset=utf-8", mController.getUpnpDeviceXml(), headOnly);
            } else if (path.startsWith("/onvif/")) {
                String soapReply = mController.handleOnvifSoap(path, bodyStr);
                sendText(out, "200 OK", "application/soap+xml; charset=utf-8", soapReply, headOnly);
            } else if (isGetOrHead && path.startsWith("/watch/")) {
                String camId = path.substring("/watch/".length()).replaceAll("[^0-9A-Za-z_-]", "");
                sendText(out, "200 OK", "text/html; charset=utf-8", buildWatchPage(camId), headOnly);
            } else if (isGetOrHead && path.startsWith("/snapshot/")) {
                String camId = path.substring("/snapshot/".length()).replace(".jpg", "").replace(".jpeg", "").replaceAll("[^0-9A-Za-z_-]", "");
                byte[] jpg = mController.getSnapshotJpeg(camId);
                if (jpg == null || jpg.length == 0) {
                    sendText(out, "503 Service Unavailable", "application/json; charset=utf-8",
                            "{\"error\":\"Snapshot not ready for camera " + camId + "\"}", headOnly);
                } else {
                    sendBytes(out, "200 OK", "image/jpeg", jpg, headOnly,
                            "X-Capture-NTP-Ms: " + mController.getNtpTimeMs() + "\r\n");
                }
            } else if ("GET".equals(method) && path.startsWith("/stream/")) {
                String file = path.substring("/stream/".length());
                String camId = file.replace(".mp4", "").replace(".mjpeg", "").replaceAll("[^0-9A-Za-z_-]", "");
                boolean ok = mController.attachWebVideoClient(camId, socket, out);
                if (!ok) {
                    sendText(out, "404 Not Found", "application/json; charset=utf-8",
                            "{\"error\":\"Camera stream not active: " + camId + "\"}", false);
                }
            } else if (isGetOrHead && "/api/status".equals(path)) {
                sendText(out, "200 OK", "application/json; charset=utf-8", mController.getStatusJson().toString(), headOnly);
            } else if (isGetOrHead && "/api/clock".equals(path)) {
                Long clientSendMs = null;
                if (qIdx >= 0) {
                    String query = rawPath.substring(qIdx + 1);
                    for (String kv : query.split("&")) {
                        if (kv.startsWith("clientSendMs=")) {
                            try { clientSendMs = Long.parseLong(kv.substring("clientSendMs=".length())); } catch (NumberFormatException ignored) {}
                        }
                    }
                }
                sendText(out, "200 OK", "application/json; charset=utf-8", mController.getClockJson(clientSendMs).toString(), headOnly);
            } else if ("POST".equals(method) && "/api/clock/sync".equals(path)) {
                boolean ok = mController.triggerNtpSync();
                JSONObject resp = mController.getClockJson(null);
                resp.put("ok", ok);
                sendText(out, "200 OK", "application/json; charset=utf-8", resp.toString(), false);
            } else if (isGetOrHead && "/api/omni/status".equals(path)) {
                sendText(out, "200 OK", "application/json; charset=utf-8", mController.getOmniStatus().toString(), headOnly);
            } else if ("POST".equals(method) && "/api/omni/start".equals(path)) {
                JSONObject body = bodyStr.trim().isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
                sendText(out, "200 OK", "application/json; charset=utf-8", mController.startOmniMode(body).toString(), false);
            } else if ("POST".equals(method) && "/api/omni/stop".equals(path)) {
                JSONObject body = bodyStr.trim().isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
                sendText(out, "200 OK", "application/json; charset=utf-8", mController.stopOmniMode(body).toString(), false);
            } else if ("POST".equals(method) && "/api/omni/cv".equals(path)) {
                JSONObject body = bodyStr.trim().isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
                sendText(out, "200 OK", "application/json; charset=utf-8", mController.omniExecCv(body.optString("command", "")).toString(), false);
            } else if ("POST".equals(method) && "/api/omni/beep".equals(path)) {
                JSONObject body = bodyStr.trim().isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
                sendText(out, "200 OK", "application/json; charset=utf-8", mController.omniBeep(body.optInt("type", 1)).toString(), false);
            } else if ("POST".equals(method) && "/api/adb/restart".equals(path)) {
                sendText(out, "200 OK", "application/json; charset=utf-8", mController.restartAdbDaemon().toString(), false);
            } else if ("POST".equals(method) && "/api/channel/rotate".equals(path)) {
                JSONObject body = bodyStr.trim().isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
                String camId = body.optString("cameraId", "all");
                Integer absRot = body.has("rotation") ? body.optInt("rotation", 0) : null;
                Integer deltaRot = body.has("delta") ? body.optInt("delta", 90) : null;
                sendText(out, "200 OK", "application/json; charset=utf-8", mController.rotateChannel(camId, absRot, deltaRot).toString(), false);
            } else if (isGetOrHead && ("/api/sensors".equals(path) || "/api/kandao/state".equals(path))) {
                sendText(out, "200 OK", "application/json; charset=utf-8", mController.getKandaoControlState().toString(), headOnly);
            } else if (isGetOrHead && "/api/kandao/calibration".equals(path)) {
                sendText(out, "200 OK", "application/json; charset=utf-8", mController.getFactoryCalibrationJson().toString(), headOnly);
            } else if (isGetOrHead && "/api/kandao/events".equals(path)) {
                JSONObject resp = new JSONObject();
                JSONArray arr = new JSONArray();
                for (JSONObject ev : mController.getKandaoEvents()) arr.put(ev);
                resp.put("events", arr);
                sendText(out, "200 OK", "application/json; charset=utf-8", resp.toString(), headOnly);
            } else if ("GET".equals(method) && "/api/kandao/events/stream".equals(path)) {
                mController.serveKandaoEventStream(socket, out);
            } else if ("POST".equals(method) && "/api/kandao/events/subscribe".equals(path)) {
                JSONObject body = bodyStr.trim().isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
                boolean subCb = body.optBoolean("callbacks", true);
                boolean pollAudio = body.optBoolean("pollAudio", false);
                int intervalMs = body.optInt("intervalMs", 500);
                JSONObject resp = mController.configureKandaoEvents(subCb, pollAudio, intervalMs);
                sendText(out, "200 OK", "application/json; charset=utf-8", resp.toString(), false);
            } else if ("POST".equals(method) && "/api/kandao/param".equals(path)) {
                JSONObject body = bodyStr.trim().isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
                JSONObject resp = mController.applyKandaoParams(body);
                sendText(out, "200 OK", "application/json; charset=utf-8", resp.toString(), false);
            } else if ("POST".equals(method) && "/api/kandao/invoke".equals(path)) {
                JSONObject body = bodyStr.trim().isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
                String mName = body.optString("method", "");
                JSONArray mArgs = body.optJSONArray("args");
                JSONObject resp = mController.invokeKandaoMethod(mName, mArgs);
                sendText(out, "200 OK", "application/json; charset=utf-8", resp.toString(), false);
            } else if (isGetOrHead && "/api/kandao/presets".equals(path)) {
                JSONObject resp = new JSONObject();
                resp.put("presets", mController.listPresets());
                sendText(out, "200 OK", "application/json; charset=utf-8", resp.toString(), headOnly);
            } else if ("POST".equals(method) && "/api/kandao/presets".equals(path)) {
                JSONObject body = bodyStr.trim().isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
                JSONObject saved = mController.savePreset(body);
                sendText(out, "200 OK", "application/json; charset=utf-8", saved.toString(), false);
            } else if ("POST".equals(method) && "/api/kandao/presets/apply".equals(path)) {
                JSONObject body = bodyStr.trim().isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
                JSONObject resp = mController.applyPreset(body.optString("id", ""));
                sendText(out, "200 OK", "application/json; charset=utf-8", resp.toString(), false);
            } else if ("POST".equals(method) && "/api/kandao/presets/delete".equals(path)) {
                JSONObject body = bodyStr.trim().isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
                JSONObject resp = mController.deletePreset(body.optString("id", ""));
                sendText(out, "200 OK", "application/json; charset=utf-8", resp.toString(), false);
            } else if (isGetOrHead && "/api/logs".equals(path)) {
                JSONObject resp = new JSONObject();
                JSONArray arr = new JSONArray();
                for (String l : mController.getLogsSnapshot()) arr.put(l);
                resp.put("logs", arr);
                sendText(out, "200 OK", "application/json; charset=utf-8", resp.toString(), headOnly);
            } else if ("POST".equals(method) && "/api/config".equals(path)) {
                JSONObject body = bodyStr.trim().isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
                boolean applyNow = body.optBoolean("apply", true);
                sendText(out, "200 OK", "application/json; charset=utf-8", mController.updateConfig(body, applyNow).toString(), false);
            } else if ("POST".equals(method) && "/api/start".equals(path)) {
                mController.requestStart();
                sendText(out, "200 OK", "application/json; charset=utf-8", "{\"ok\":true}", false);
            } else if ("POST".equals(method) && "/api/stop".equals(path)) {
                mController.requestStop();
                sendText(out, "200 OK", "application/json; charset=utf-8", "{\"ok\":true}", false);
            } else {
                sendText(out, "404 Not Found", "application/json; charset=utf-8", "{\"error\":\"Not found\"}", headOnly);
            }
        } catch (Exception e) {
            try {
                sendText(socket.getOutputStream(), "500 Internal Server Error",
                        "application/json; charset=utf-8", "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}", false);
            } catch (Exception ignored) {}
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private void sendText(OutputStream out, String status, String contentType, String body, boolean headOnly) throws Exception {
        sendBytes(out, status, contentType, body.getBytes(StandardCharsets.UTF_8), headOnly);
    }

    private void sendBytes(OutputStream out, String status, String contentType, byte[] bodyBytes, boolean headOnly) throws Exception {
        sendBytes(out, status, contentType, bodyBytes, headOnly, "");
    }

    private void sendBytes(OutputStream out, String status, String contentType, byte[] bodyBytes, boolean headOnly, String extraHeaders) throws Exception {
        String headers = "HTTP/1.1 " + status + "\r\n" +
                "Content-Type: " + contentType + "\r\n" +
                "Content-Length: " + bodyBytes.length + "\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, HEAD, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Content-Type\r\n" +
                "Cache-Control: no-store\r\n" +
                (extraHeaders != null ? extraHeaders : "") +
                "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.UTF_8));
        if (!headOnly && bodyBytes.length > 0) {
            out.write(bodyBytes);
        }
        out.flush();
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }

    private static String buildWatchPage(String camId) {
        return "<!DOCTYPE html>\n" +
                "<html lang=\"es\">\n<head>\n<meta charset=\"utf-8\">\n" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">\n" +
                "<title>Cámara " + camId + " - Kandao MultiStreamer</title>\n" +
                "<style>*{box-sizing:border-box}body{margin:0;background:#020617;color:#f1f5f9;font-family:system-ui,-apple-system,sans-serif;display:flex;flex-direction:column;height:100vh;}" +
                ".bar{display:flex;justify-content:space-between;align-items:center;padding:10px 16px;background:#0f172a;border-bottom:1px solid #1e293b;gap:12px;}" +
                ".title{font-weight:700;font-size:15px;}.status{font-size:12px;color:#94a3b8;}" +
                ".stage{flex:1;display:flex;align-items:center;justify-content:center;overflow:hidden;padding:10px;}" +
                "video,img{max-width:100%;max-height:100%;width:100%;height:100%;object-fit:contain;background:#000;border-radius:8px;}" +
                "button,a{background:#334155;color:#f1f5f9;border:none;border-radius:6px;padding:7px 12px;font-size:12px;font-weight:600;text-decoration:none;cursor:pointer;}</style>\n" +
                "</head>\n<body>\n" +
                "<div class=\"bar\"><div><span class=\"title\">Kandao Cámara " + camId + "</span> <span id=\"st\" class=\"status\">Conectando...</span></div>" +
                "<div style=\"display:flex;gap:8px\"><a href=\"/snapshot/" + camId + ".jpg\" target=\"_blank\">Snapshot JPG</a><button onclick=\"location.reload()\">Reconectar</button><a href=\"/\">Panel</a></div></div>\n" +
                "<div class=\"stage\" id=\"stage\"><video id=\"player\" autoplay muted playsinline controls></video></div>\n" +
                "<script>\nconst CAM_ID='" + camId + "';const st=document.getElementById('st');const video=document.getElementById('player');\n" +
                "async function start(){const r=await fetch('/api/status');const s=await r.json();const ch=(s.channels||[]).find(c=>c.cameraId===CAM_ID);" +
                "if(!ch){st.textContent='Cámara no activa.';return;}" +
                "if(ch.useMjpeg){document.getElementById('stage').innerHTML='<img src=\"'+ch.streamUrl+'\">';st.textContent='En vivo (MJPEG)';return;}" +
                "const mime='video/mp4; codecs=\"'+(ch.codec||'avc1.42e028')+'\"';" +
                "if(window.MediaSource&&MediaSource.isTypeSupported(mime)){startMse(ch.streamUrl,mime);}else{video.src=ch.streamUrl;video.play().catch(()=>{});st.textContent='En vivo (HTML5 video)';}}\n" +
                "function startMse(url,mime){const ms=new MediaSource();video.src=URL.createObjectURL(ms);ms.addEventListener('sourceopen',async()=>{" +
                "const sb=ms.addSourceBuffer(mime);sb.mode='segments';const q=[];let u=false;" +
                "function flush(){if(u||!q.length||sb.updating)return;u=true;try{sb.appendBuffer(q.shift());}catch(e){u=false;}}" +
                "sb.addEventListener('updateend',()=>{u=false;try{if(video.buffered.length){const end=video.buffered.end(video.buffered.length-1);const lag=end-video.currentTime;" +
                "if(lag>0.35){video.currentTime=end-0.05;video.playbackRate=1.0;}else if(lag>0.16){video.playbackRate=1.08;}else{video.playbackRate=1.0;}" +
                "if(video.buffered.start(0)<end-4&&!sb.updating){sb.remove(video.buffered.start(0),end-2);return;}}}catch(e){}flush();});" +
                "try{const resp=await fetch(url);if(!resp.ok){st.textContent='Error HTTP '+resp.status;return;}st.textContent='En vivo (H.264 fMP4 MSE Low-Latency)';video.play().catch(()=>{});" +
                "const reader=resp.body.getReader();while(true){const{done,value}=await reader.read();if(done)break;if(value&&value.byteLength){q.push(value);if(q.length>8)q.splice(0,q.length-4);flush();}}" +
                "}catch(e){st.textContent='Desconectado: '+e.message;}});}\n" +
                "start().catch(e=>st.textContent='Error: '+e.message);\n</script>\n</body>\n</html>";
    }

    private static String buildHtmlPage() {
        return "<!DOCTYPE html>\n" +
                "<html lang=\"es\">\n<head>\n<meta charset=\"utf-8\">\n" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,viewport-fit=cover\">\n" +
                "<meta name=\"theme-color\" content=\"#0b1120\">\n" +
                "<title>Kandao MultiStreamer · PhoenixHDX</title>\n" +
                "<style>\n" +
                ":root{--bg:#0b1120;--surface:#111827;--card:#162033;--card2:#0f172a;--border:#263449;--text:#f1f5f9;--muted:#94a3b8;--fire1:#f46036;--fire2:#ffb627;--accent:#38bdf8;--ok:#22c55e;--err:#ef4444;--r:14px;}\n" +
                "*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}\n" +
                "html,body{margin:0;padding:0;background:var(--bg);color:var(--text);font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;min-height:100vh;max-width:100vw;overflow-x:hidden;}\n" +
                "body{padding-bottom:calc(76px + env(safe-area-inset-bottom));}\n" +
                ".topbar{position:sticky;top:0;z-index:40;background:rgba(11,17,32,.92);backdrop-filter:blur(12px);border-bottom:1px solid var(--border);padding:12px 16px;}\n" +
                ".topbar-in{max-width:1160px;margin:0 auto;display:flex;flex-wrap:wrap;justify-content:space-between;align-items:center;gap:10px;}\n" +
                ".brand{display:flex;align-items:center;gap:10px;min-width:0;}\n" +
                ".logo{width:34px;height:34px;border-radius:10px;background:linear-gradient(135deg,var(--fire1),var(--fire2));display:flex;align-items:center;justify-content:center;font-weight:800;color:#111827;font-size:17px;flex-shrink:0;box-shadow:0 4px 14px rgba(244,96,54,.35);}\n" +
                ".brand-txt{min-width:0;}\n" +
                ".brand-txt h1{margin:0;font-size:16px;font-weight:700;display:flex;align-items:center;gap:8px;flex-wrap:wrap;line-height:1.2;}\n" +
                ".brand-txt .grad{background:linear-gradient(90deg,var(--fire1),var(--fire2));-webkit-background-clip:text;-webkit-text-fill-color:transparent;}\n" +
                ".meta{font-size:12px;color:var(--muted);margin-top:3px;word-break:break-word;}\n" +
                ".pill-row{display:flex;flex-wrap:wrap;gap:6px;margin-top:6px;}\n" +
                ".pill{font-size:11px;padding:3px 9px;border-radius:999px;background:#1e293b;border:1px solid var(--border);color:#cbd5e1;font-weight:600;display:inline-flex;align-items:center;gap:5px;}\n" +
                ".pill.ok{background:rgba(34,197,94,.14);color:#4ade80;border-color:rgba(34,197,94,.35);}\n" +
                ".pill.err{background:rgba(239,68,68,.14);color:#f87171;border-color:rgba(239,68,68,.35);}\n" +
                ".pill.fire{background:rgba(244,96,54,.15);color:#fdba74;border-color:rgba(244,96,54,.35);}\n" +
                ".dot{width:7px;height:7px;border-radius:50%;background:currentColor;}\n" +
                ".wrap{max-width:1160px;width:100%;margin:0 auto;padding:14px 14px 24px;display:grid;gap:14px;min-width:0;}\n" +
                ".nav-bar{display:flex;gap:8px;overflow-x:auto;padding-bottom:2px;}\n" +
                ".nav-btn{background:var(--card);color:var(--muted);border:1px solid var(--border);border-radius:10px;padding:10px 15px;font-weight:600;cursor:pointer;font-size:13px;white-space:nowrap;display:inline-flex;align-items:center;gap:6px;min-height:42px;}\n" +
                ".nav-btn.active{background:linear-gradient(135deg,var(--fire1),var(--fire2));color:#0b1120;border-color:transparent;box-shadow:0 4px 12px rgba(244,96,54,.3);}\n" +
                ".panel{display:none;gap:14px;min-width:0;max-width:100%;}.panel.active{display:grid;}\n" +
                ".actions{display:flex;gap:8px;flex-wrap:wrap;align-items:center;}\n" +
                "button,a.btn{display:inline-flex;align-items:center;justify-content:center;gap:6px;border:none;border-radius:10px;padding:10px 14px;min-height:42px;font-weight:600;cursor:pointer;font-size:13px;color:#0b1120;background:linear-gradient(135deg,var(--fire1),var(--fire2));text-decoration:none;transition:transform .08s,filter .15s;}\n" +
                "button:active,a.btn:active{transform:scale(.97);}\n" +
                "button.ok,a.btn.ok{background:var(--ok);color:#052e16;}\n" +
                "button.err{background:var(--err);color:#fff;}\n" +
                "button.sec,a.btn.sec{background:#1e293b;color:var(--text);border:1px solid var(--border);}\n" +
                "button.sm,a.btn.sm{padding:6px 10px;min-height:34px;font-size:12px;border-radius:8px;}\n" +
                ".grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(280px,1fr));gap:12px;min-width:0;}\n" +
                ".card{background:var(--card);border:1px solid var(--border);border-radius:var(--r);padding:15px;min-width:0;max-width:100%;overflow:hidden;}\n" +
                ".card-head{display:flex;justify-content:space-between;align-items:center;gap:8px;margin-bottom:12px;flex-wrap:wrap;}\n" +
                "h2{margin:0;font-size:15px;font-weight:700;color:#f8fafc;}\n" +
                "h3{margin:14px 0 10px;font-size:13px;font-weight:700;color:#fdba74;text-transform:uppercase;letter-spacing:.6px;}\n" +
                ".cam-thumb{width:100%;aspect-ratio:16/9;background:#020617;border-radius:10px;object-fit:contain;border:1px solid var(--border);margin:8px 0;display:block;}\n" +
                ".cam-url{font-family:ui-monospace,SFMono-Regular,monospace;font-size:11.5px;background:var(--card2);padding:8px 10px;border-radius:8px;word-break:break-all;margin:8px 0;border:1px solid #1e293b;color:#cbd5e1;}\n" +
                ".cam-picker{display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:8px;margin-bottom:12px;}\n" +
                ".cam-opt{display:flex;align-items:center;gap:10px;background:var(--card2);border:1px solid var(--border);border-radius:10px;padding:11px 12px;cursor:pointer;font-size:13px;color:var(--text);min-height:46px;}\n" +
                ".cam-opt input{width:19px;height:19px;accent-color:var(--fire1);flex-shrink:0;}\n" +
                ".form-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(200px,1fr));gap:10px;}\n" +
                "label.field{display:flex;flex-direction:column;gap:5px;font-size:12px;color:var(--muted);font-weight:600;}\n" +
                "input[type=text],input[type=number],input:not([type]),select{background:var(--card2);color:var(--text);border:1px solid var(--border);border-radius:10px;padding:10px 12px;font-size:15px;min-height:44px;width:100%;}\n" +
                "input[type=range]{width:100%;accent-color:var(--fire1);height:32px;}\n" +
                ".toggle-row{display:flex;align-items:center;justify-content:space-between;gap:10px;background:var(--card2);border:1px solid var(--border);border-radius:10px;padding:10px 12px;font-size:13px;min-height:46px;}\n" +
                ".sw{position:relative;display:inline-block;width:44px;height:24px;flex-shrink:0;}\n" +
                ".sw input{opacity:0;width:0;height:0;position:absolute;}\n" +
                ".sw span{position:absolute;cursor:pointer;inset:0;background:#334155;border-radius:999px;transition:.2s;}\n" +
                ".sw span:before{content:'';position:absolute;height:18px;width:18px;left:3px;bottom:3px;background:#fff;border-radius:50%;transition:.2s;}\n" +
                ".sw input:checked+span{background:linear-gradient(135deg,var(--fire1),var(--fire2));}\n" +
                ".sw input:checked+span:before{transform:translateX(20px);}\n" +
                ".logs{font-family:ui-monospace,SFMono-Regular,monospace;font-size:11.5px;background:#050a14;border:1px solid var(--border);border-radius:10px;padding:10px;width:100%;max-width:100%;min-width:0;height:220px;overflow-y:auto;overflow-x:hidden;white-space:pre-wrap;overflow-wrap:anywhere;word-break:break-word;color:#cbd5e1;line-height:1.45;}\n" +
                ".toast{position:fixed;bottom:84px;left:50%;transform:translateX(-50%);background:linear-gradient(135deg,var(--fire1),var(--fire2));color:#0b1120;padding:10px 18px;border-radius:999px;font-weight:700;font-size:13px;display:none;z-index:99;box-shadow:0 8px 24px rgba(0,0,0,.45);max-width:90vw;text-align:center;}\n" +
                "code{background:#0b1220;padding:2px 6px;border-radius:5px;font-size:12px;color:#fde68a;}\n" +
                "@media (max-width:720px){\n" +
                "  .topbar{padding:10px 12px;}\n" +
                "  .topbar-actions{width:100%;display:grid;grid-template-columns:1fr 1fr auto;gap:8px;}\n" +
                "  .nav-bar{position:fixed;bottom:0;left:0;right:0;z-index:50;background:rgba(11,17,32,.97);backdrop-filter:blur(12px);border-top:1px solid var(--border);padding:6px 6px calc(6px + env(safe-area-inset-bottom));display:grid;grid-template-columns:repeat(5,1fr);gap:4px;}\n" +
                "  .nav-btn{flex-direction:column;gap:2px;padding:6px 4px;min-height:50px;font-size:11px;border-radius:10px;justify-content:center;border:none;background:transparent;}\n" +
                "  .nav-btn .ico{font-size:16px;line-height:1;}\n" +
                "  .wrap{padding:10px 10px 24px;}\n" +
                "  .grid,.form-grid{grid-template-columns:1fr;}\n" +
                "}\n" +
                "@media (min-width:721px){body{padding-bottom:24px;}.toast{bottom:22px;}}\n" +
                "</style>\n</head>\n<body>\n" +
                "<header class=\"topbar\">\n" +
                "  <div class=\"topbar-in\">\n" +
                "    <div class=\"brand\">\n" +
                "      <div class=\"logo\">🔥</div>\n" +
                "      <div class=\"brand-txt\">\n" +
                "        <h1>Kandao <span class=\"grad\">MultiStreamer</span> <span id=\"stateBadge\" class=\"pill\"><span class=\"dot\"></span>...</span></h1>\n" +
                "        <div id=\"metaPills\" class=\"pill-row\"></div>\n" +
                "      </div>\n" +
                "    </div>\n" +
                "    <div class=\"actions topbar-actions\">\n" +
                "      <button class=\"ok\" onclick=\"apiPost('/api/start')\">▶ Iniciar</button>\n" +
                "      <button class=\"err\" onclick=\"apiPost('/api/stop')\">■ Detener</button>\n" +
                "      <button class=\"sec\" onclick=\"refreshAll()\" title=\"Refrescar\">↻</button>\n" +
                "    </div>\n" +
                "  </div>\n" +
                "</header>\n" +
                "<main class=\"wrap\">\n" +
                "  <nav class=\"nav-bar\">\n" +
                "    <button class=\"nav-btn active\" onclick=\"switchTab('streams',this)\"><span class=\"ico\">🎥</span><span>Streams</span></button>\n" +
                "    <button class=\"nav-btn\" onclick=\"switchTab('config',this)\"><span class=\"ico\">⚙️</span><span>Config</span></button>\n" +
                "    <button class=\"nav-btn\" onclick=\"switchTab('control',this)\"><span class=\"ico\">🎛️</span><span>Kandao</span></button>\n" +
                "    <button class=\"nav-btn\" onclick=\"switchTab('events',this)\"><span class=\"ico\">🎙️</span><span>Eventos</span></button>\n" +
                "    <button class=\"nav-btn\" onclick=\"switchTab('logs',this)\"><span class=\"ico\">📜</span><span>Logs</span></button>\n" +
                "  </nav>\n" +
                "\n" +
                "  <section id=\"tab-streams\" class=\"panel active\">\n" +
                "    <div class=\"card\">\n" +
                "      <div class=\"card-head\"><h2>Cámaras Activas</h2><button class=\"sec sm\" onclick=\"refreshSnapshots()\">📸 Actualizar vistas</button></div>\n" +
                "      <div id=\"channelsGrid\" class=\"grid\"><div class=\"meta\">Cargando cámaras...</div></div>\n" +
                "    </div>\n" +
                "    <div class=\"card\">\n" +
                "      <div class=\"card-head\"><h2>Modo Omni (MeetingHost RTSP 360° Hardware)</h2><span id=\"omniBadge\" class=\"pill\">...</span></div>\n" +
                "      <div id=\"omniInfo\" class=\"meta\" style=\"margin-bottom:10px\">Ideal para PCs OBS con poca CPU: delega el cosido 360° al chip MediaTek de la Kandao vía API OSC (:8080).</div>\n" +
                "      <div class=\"form-grid\" style=\"margin-bottom:10px\">\n" +
                "        <label class=\"field\">Modo Stream Omni<select id=\"omniMode\"><option value=\"1\">1 - Panorámica 360° / Estándar</option><option value=\"2\">2 - Presentación</option><option value=\"3\">3 - Seguimiento Orador</option></select></label>\n" +
                "        <label class=\"field\">Bitrate Omni (Mbps)<input id=\"omniBr\" type=\"number\" min=\"1\" max=\"15\" value=\"4\"></label>\n" +
                "      </div>\n" +
                "      <div class=\"actions\">\n" +
                "        <button class=\"ok sm\" onclick=\"startOmni()\">🌐 Activar Modo Omni</button>\n" +
                "        <button class=\"err sm\" onclick=\"apiPost('/api/omni/stop',{resumeLocal:true})\">Detener Omni y volver a 3-Cam</button>\n" +
                "        <button class=\"sec sm\" onclick=\"apiPost('/api/omni/beep',{type:1})\">🔊 Beep</button>\n" +
                "      </div>\n" +
                "    </div>\n" +
                "    <div class=\"card\">\n" +
                "      <div class=\"card-head\"><h2>ONVIF Profile S · RTSP + AAC · Reloj NTP</h2><button class=\"sec sm\" onclick=\"apiPost('/api/clock/sync')\">⏱ Sync NTP</button></div>\n" +
                "      <div id=\"onvifBox\" class=\"meta\">Cargando...</div>\n" +
                "    </div>\n" +
                "  </section>\n" +
                "\n" +
                "  <section id=\"tab-config\" class=\"panel\">\n" +
                "    <div class=\"card\">\n" +
                "      <div class=\"card-head\"><h2>Cámaras y Video H.264</h2></div>\n" +
                "      <div id=\"camPicker\" class=\"cam-picker\">Cargando cámaras...</div>\n" +
                "      <div class=\"form-grid\">\n" +
                "        <label class=\"field\">Resolución<select id=\"cfgRes\"><option value=\"1920x1080\">1920×1080 (1080p)</option><option value=\"1280x720\">1280×720 (720p)</option><option value=\"3840x2160\">3840×2160 (4K MJPEG)</option><option value=\"640x480\">640×480 (VGA)</option></select></label>\n" +
                "        <label class=\"field\">Formato<select id=\"cfgFormat\"><option value=\"h264\">H.264 Hardware (RTSP + fMP4 + TCP)</option><option value=\"mjpeg\">HTTP MJPEG</option></select></label>\n" +
                "        <label class=\"field\">Estrategia<select id=\"cfgStrategy\"><option value=\"logical\">logical (3 streams en 1 sesión)</option><option value=\"separate\">separate</option></select></label>\n" +
                "        <label class=\"field\">Bitrate H.264 (Mbps)<input id=\"cfgBitrate\" type=\"number\" min=\"1\" max=\"20\"></label>\n" +
                "        <label class=\"field\">FPS<input id=\"cfgFps\" type=\"number\" min=\"10\" max=\"30\"></label>\n" +
                "        <label class=\"field\">Perfil H.264<select id=\"cfgH264Profile\"><option value=\"baseline\">Baseline (0 B-frames / min delay)</option><option value=\"main\">Main</option><option value=\"high\">High</option></select></label>\n" +
                "        <label class=\"field\">Modo Bitrate<select id=\"cfgBitrateMode\"><option value=\"cbr\">CBR (baja latencia)</option><option value=\"vbr\">VBR (variable)</option></select></label>\n" +
                "        <label class=\"field\">Keyframe / GOP (seg)<input id=\"cfgIFrame\" type=\"number\" min=\"1\" max=\"10\"></label>\n" +
                "        <label class=\"field\">Puerto TCP Base<input id=\"cfgBasePort\" type=\"number\" min=\"1024\" max=\"65000\"></label>\n" +
                "        <label class=\"field\">Puerto RTSP<input id=\"cfgRtspPort\" type=\"number\" min=\"1024\" max=\"65500\"></label>\n" +
                "        <label class=\"field\">Nombre de red (mDNS / UPnP)<input id=\"cfgName\" type=\"text\"></label>\n" +
                "      </div>\n" +
                "      <h3>Baja Latencia</h3>\n" +
                "      <div class=\"form-grid\">\n" +
                "        <div class=\"toggle-row\"><span>Modo Ultra Baja Latencia</span><label class=\"sw\"><input type=\"checkbox\" id=\"cfgLowLatency\"><span></span></label></div>\n" +
                "        <div class=\"toggle-row\"><span>Desactivar estabilización Camera2</span><label class=\"sw\"><input type=\"checkbox\" id=\"cfgDisableStab\"><span></span></label></div>\n" +
                "        <div class=\"toggle-row\"><span>Fijar rango FPS Camera2</span><label class=\"sw\"><input type=\"checkbox\" id=\"cfgLockFps\"><span></span></label></div>\n" +
                "        <label class=\"field\">Cola RTSP (frames, 2–24)<input id=\"cfgRtspQueue\" type=\"number\" min=\"2\" max=\"24\"></label>\n" +
                "      </div>\n" +
                "      <h3>Audio AAC en RTSP</h3>\n" +
                "      <div class=\"form-grid\">\n" +
                "        <div class=\"toggle-row\"><span>Audio AAC integrado</span><label class=\"sw\"><input type=\"checkbox\" id=\"cfgAudioEnabled\"><span></span></label></div>\n" +
                "        <label class=\"field\">Frecuencia AAC<select id=\"cfgAudioRate\"><option value=\"48000\">48000 Hz</option><option value=\"44100\">44100 Hz</option><option value=\"16000\">16000 Hz</option></select></label>\n" +
                "        <label class=\"field\">Canales<select id=\"cfgAudioCh\"><option value=\"1\">1 (Mono)</option><option value=\"2\">2 (Estéreo)</option></select></label>\n" +
                "        <label class=\"field\">Bitrate Audio (kbps)<input id=\"cfgAudioBr\" type=\"number\" min=\"32\" max=\"256\"></label>\n" +
                "      </div>\n" +
                "      <h3>Reloj NTP y Sincronización RTCP</h3>\n" +
                "      <div class=\"form-grid\">\n" +
                "        <div class=\"toggle-row\"><span>Sincronización NTP activa</span><label class=\"sw\"><input type=\"checkbox\" id=\"cfgNtpEnabled\"><span></span></label></div>\n" +
                "        <div class=\"toggle-row\"><span>RTCP Sender Reports (NTP 64-bit)</span><label class=\"sw\"><input type=\"checkbox\" id=\"cfgRtcpSr\"><span></span></label></div>\n" +
                "        <div class=\"toggle-row\"><span>Reactivar ADB (:5555) al iniciar</span><label class=\"sw\"><input type=\"checkbox\" id=\"cfgAutoAdb\"><span></span></label></div>\n" +
                "        <label class=\"field\">Servidor NTP<input id=\"cfgNtp\" type=\"text\" placeholder=\"pool.ntp.org o IP local\"></label>\n" +
                "        <label class=\"field\">Intervalo Sync NTP (seg)<input id=\"cfgNtpInt\" type=\"number\" min=\"10\" max=\"3600\"></label>\n" +
                "      </div>\n" +
                "      <div class=\"actions\" style=\"margin-top:16px\">\n" +
                "        <button onclick=\"saveConfig(true)\">💾 Guardar y Aplicar</button>\n" +
                "        <button class=\"sec\" onclick=\"saveConfig(false)\">Solo Guardar</button>\n" +
                "        <button class=\"sec\" onclick=\"apiPost('/api/clock/sync')\">⏱ Sync NTP ahora</button>\n" +
                "        <button class=\"sec\" onclick=\"apiPost('/api/adb/restart')\">🔌 Reiniciar ADB (:5555)</button>\n" +
                "      </div>\n" +
                "    </div>\n" +
                "  </section>\n" +
                "\n" +
                "  <section id=\"tab-control\" class=\"panel\">\n" +
                "    <div class=\"card\">\n" +
                "      <div class=\"card-head\"><h2>Hardware Kandao (IKandaohidl)</h2><button class=\"sec sm\" onclick=\"loadControlState()\">↻ Leer estado</button></div>\n" +
                "      <div id=\"hidlBanner\" class=\"meta\" style=\"margin-bottom:12px\">Tocá 'Leer estado' para consultar la Kandao.</div>\n" +
                "      <div class=\"form-grid\">\n" +
                "        <label class=\"field\">WorkMode<select id=\"ctlWorkMode\" onchange=\"setParam('workMode',parseInt(this.value,10))\">\n" +
                "          <option value=\"0\">0 - Bruto / Reposo</option><option value=\"1\">1 - Panorámico 360°</option><option value=\"2\">2 - Presentación</option><option value=\"3\">3 - Seguimiento Orador</option><option value=\"4\">4 - Cuadrícula</option>\n" +
                "        </select></label>\n" +
                "        <label class=\"field\">Exposición (EV): <span id=\"evLbl\">0</span><input id=\"ctlEv\" type=\"range\" min=\"-6\" max=\"6\" value=\"0\" oninput=\"document.getElementById('evLbl').textContent=(this.value/2)+' EV'\" onchange=\"setParam('evValue',parseInt(this.value,10))\"></label>\n" +
                "        <label class=\"field\">Volumen Parlante: <span id=\"volLbl\">0</span><input id=\"ctlVol\" type=\"range\" min=\"0\" max=\"15\" value=\"5\" oninput=\"document.getElementById('volLbl').textContent=this.value\" onchange=\"setParam('volume',parseInt(this.value,10))\"></label>\n" +
                "        <label class=\"field\">Sensibilidad IA (0-2)<input id=\"ctlAiSens\" type=\"number\" min=\"0\" max=\"5\" onchange=\"setParam('aiSensitivityState',parseInt(this.value,10))\"></label>\n" +
                "        <label class=\"field\">Focus / Zoom Virtual<input id=\"ctlFocus\" type=\"number\" onchange=\"setParam('focus',parseInt(this.value,10))\"></label>\n" +
                "        <label class=\"field\">LEDs Físicos (keyLed)<input id=\"ctlLed\" type=\"number\" min=\"0\" max=\"10\" onchange=\"setParam('keyLed',parseInt(this.value,10))\"></label>\n" +
                "      </div>\n" +
                "      <div class=\"form-grid\" style=\"margin-top:10px\">\n" +
                "        <div class=\"toggle-row\"><span>Mute Micrófono (HIDL)</span><label class=\"sw\"><input type=\"checkbox\" id=\"ctlMute\" onchange=\"setParam('muteState',this.checked?1:0)\"><span></span></label></div>\n" +
                "        <div class=\"toggle-row\"><span>Mute Micrófono (Sistema)</span><label class=\"sw\"><input type=\"checkbox\" id=\"ctlSysMute\" onchange=\"setParam('sysMicMute',this.checked)\"><span></span></label></div>\n" +
                "        <div class=\"toggle-row\"><span>FOV Lock</span><label class=\"sw\"><input type=\"checkbox\" id=\"ctlFovLock\" onchange=\"setParam('fovLock',this.checked?1:0)\"><span></span></label></div>\n" +
                "        <div class=\"toggle-row\"><span>Espejo (Mirror)</span><label class=\"sw\"><input type=\"checkbox\" id=\"ctlMirror\" onchange=\"setParam('mirrorState',this.checked?1:0)\"><span></span></label></div>\n" +
                "        <div class=\"toggle-row\"><span>Barra Panorámica</span><label class=\"sw\"><input type=\"checkbox\" id=\"ctlPano\" onchange=\"setParam('panoramaState',this.checked?1:0)\"><span></span></label></div>\n" +
                "        <div class=\"toggle-row\"><span>Rotación 180°</span><label class=\"sw\"><input type=\"checkbox\" id=\"ctlRot\" onchange=\"setParam('rotationState',this.checked?1:0)\"><span></span></label></div>\n" +
                "        <div class=\"toggle-row\"><span>Salida HDMI Switch</span><label class=\"sw\"><input type=\"checkbox\" id=\"ctlHdmi\" onchange=\"setParam('hdmiModeEnableSwitch',this.checked?1:0)\"><span></span></label></div>\n" +
                "        <div class=\"toggle-row\"><span>Botón Home Habilitado</span><label class=\"sw\"><input type=\"checkbox\" id=\"ctlHome\" onchange=\"setParam('homeKeyEnable',this.checked)\"><span></span></label></div>\n" +
                "      </div>\n" +
                "      <div class=\"actions\" style=\"margin-top:12px\">\n" +
                "        <input id=\"ctlCvCmd\" type=\"text\" style=\"flex:1;min-width:200px\" placeholder=\"Comando CV UTF-8...\">\n" +
                "        <button onclick=\"setParam('cvCommand',document.getElementById('ctlCvCmd').value)\">Enviar CV</button>\n" +
                "      </div>\n" +
                "    </div>\n" +
                "    <div class=\"card\">\n" +
                "      <div class=\"card-head\"><h2>Presets Guardados</h2><button class=\"sec sm\" onclick=\"loadPresets()\">↻</button></div>\n" +
                "      <div class=\"actions\" style=\"margin-bottom:12px\">\n" +
                "        <input id=\"presetName\" type=\"text\" style=\"flex:1;min-width:180px\" placeholder=\"Nombre del punto (ej. Mesa, Pizarrón)...\">\n" +
                "        <button class=\"ok\" onclick=\"saveCurrentPreset()\">+ Guardar</button>\n" +
                "      </div>\n" +
                "      <div id=\"presetsGrid\" class=\"grid\"><div class=\"meta\">Sin puntos guardados.</div></div>\n" +
                "    </div>\n" +
                "    <div class=\"card\">\n" +
                "      <div class=\"card-head\"><h2>Invocar IKandaohidl</h2></div>\n" +
                "      <div class=\"form-grid\">\n" +
                "        <label class=\"field\">Método<select id=\"invMethod\"><option value=\"\">-- Cargar estado --</option></select></label>\n" +
                "        <label class=\"field\">Args JSON<input id=\"invArgs\" type=\"text\" value=\"[]\"></label>\n" +
                "      </div>\n" +
                "      <div class=\"actions\" style=\"margin-top:10px\"><button onclick=\"invokeHidl()\">Ejecutar</button></div>\n" +
                "      <div id=\"invOut\" class=\"logs\" style=\"height:110px;margin-top:10px\"></div>\n" +
                "    </div>\n" +
                "  </section>\n" +
                "\n" +
                "  <section id=\"tab-events\" class=\"panel\">\n" +
                "    <div class=\"card\">\n" +
                "      <div class=\"card-head\"><h2>Eventos en Vivo (SSE Audio DOA)</h2></div>\n" +
                "      <div class=\"actions\" style=\"margin-bottom:10px\">\n" +
                "        <button class=\"ok sm\" onclick=\"subscribeEvents(true,false)\">Callbacks HIDL</button>\n" +
                "        <button class=\"sm\" onclick=\"subscribeEvents(true,true)\">Polling DOA 500ms</button>\n" +
                "        <button class=\"err sm\" onclick=\"subscribeEvents(false,false)\">Detener</button>\n" +
                "        <button class=\"sec sm\" onclick=\"toggleSse()\" id=\"sseBtn\">Conectar SSE</button>\n" +
                "        <button class=\"sec sm\" onclick=\"document.getElementById('eventsBox').textContent=''\">Limpiar</button>\n" +
                "      </div>\n" +
                "      <div id=\"eventsBox\" class=\"logs\"></div>\n" +
                "    </div>\n" +
                "    <div class=\"card\">\n" +
                "      <div class=\"card-head\"><h2>Estado JSON (/api/kandao/state)</h2><button class=\"sec sm\" onclick=\"loadControlState()\">↻</button></div>\n" +
                "      <div id=\"sensorsJson\" class=\"logs\" style=\"height:180px\"></div>\n" +
                "    </div>\n" +
                "  </section>\n" +
                "\n" +
                "  <section id=\"tab-logs\" class=\"panel\">\n" +
                "    <div class=\"card\"><div class=\"card-head\"><h2>Logs del Servicio</h2><button class=\"sec sm\" onclick=\"refreshLogs()\">↻</button></div><div id=\"logsBox\" class=\"logs\" style=\"height:calc(100vh - 290px);min-height:240px\"></div></div>\n" +
                "  </section>\n" +
                "</main>\n" +
                "<div id=\"toast\" class=\"toast\"></div>\n" +
                "<script>\n" +
                "let formLoaded=false, sseSource=null, lastChannels=[], snapTick=Date.now();\n" +
                "function switchTab(id,btn){document.querySelectorAll('.panel').forEach(p=>p.classList.remove('active'));document.querySelectorAll('.nav-btn').forEach(t=>t.classList.remove('active'));document.getElementById('tab-'+id).classList.add('active');btn.classList.add('active');window.scrollTo(0,0);if(id==='control'||id==='events'){loadControlState();loadPresets();}if(id==='events'){loadEventsSnapshot();}if(id==='logs'){refreshLogs();}}\n" +
                "async function loadEventsSnapshot(){try{const r=await fetch('/api/kandao/events');const j=await r.json();const box=document.getElementById('eventsBox');const evs=j.events||[];if(!box.textContent.trim()){box.textContent=evs.length?evs.map(e=>JSON.stringify(e)).join('\\n'):'Sin eventos todavía. Activá Callbacks HIDL o Polling DOA para recibir eventos en vivo.';}}catch(e){}}\n" +
                "function refreshSnapshots(){snapTick=Date.now();document.querySelectorAll('img.cam-thumb').forEach(img=>{const base=img.dataset.base;if(base)img.src=base+'?t='+snapTick;});toast('Vistas actualizadas');}\n" +
                "async function loadPresets(){const r=await fetch('/api/kandao/presets');const j=await r.json();const g=document.getElementById('presetsGrid');const list=j.presets||[];if(!list.length){g.innerHTML='<div class=\"meta\">Sin puntos guardados.</div>';return;}g.innerHTML=list.map(p=>'<div class=\"card\" style=\"padding:12px\"><div style=\"display:flex;justify-content:space-between;align-items:center\"><strong>'+p.name+'</strong><span class=\"pill\">'+p.id+'</span></div><div class=\"meta\" style=\"margin:6px 0\">'+JSON.stringify(p.params||{})+'</div><div class=\"actions\"><button class=\"ok sm\" onclick=\"applyPreset(\\''+p.id+'\\')\">Ir</button><button class=\"err sm\" onclick=\"deletePreset(\\''+p.id+'\\')\">Borrar</button></div></div>').join('');}\n" +
                "async function saveCurrentPreset(){const nm=document.getElementById('presetName').value.trim();const cv=document.getElementById('ctlCvCmd').value.trim();const params={workMode:parseInt(document.getElementById('ctlWorkMode').value,10)||0,evValue:parseInt(document.getElementById('ctlEv').value,10)||0,volume:parseInt(document.getElementById('ctlVol').value,10)||5,fovLock:document.getElementById('ctlFovLock').checked?1:0,mirrorState:document.getElementById('ctlMirror').checked?1:0,panoramaState:document.getElementById('ctlPano').checked?1:0,rotationState:document.getElementById('ctlRot').checked?1:0};const foc=document.getElementById('ctlFocus').value;if(foc!=='')params.focus=parseInt(foc,10);if(cv)params.cvCommand=cv;await apiPost('/api/kandao/presets',{name:nm,captureCurrent:true,params:params});document.getElementById('presetName').value='';loadPresets();}\n" +
                "async function applyPreset(id){await apiPost('/api/kandao/presets/apply',{id:id});loadControlState();}\n" +
                "async function deletePreset(id){await apiPost('/api/kandao/presets/delete',{id:id});loadPresets();}\n" +
                "function toast(m){const t=document.getElementById('toast');t.textContent=m;t.style.display='block';clearTimeout(window._tt);window._tt=setTimeout(()=>t.style.display='none',2400);}\n" +
                "function copyText(txt){if(navigator.clipboard){navigator.clipboard.writeText(txt).then(()=>toast('Copiado')).catch(()=>toast(txt));}else{toast(txt);}}\n" +
                "async function apiPost(url,body){const r=await fetch(url,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body||{})});const j=await r.json();toast(j.error||'OK');setTimeout(refreshAll,500);return j;}\n" +
                "async function startOmni(){const m=parseInt(document.getElementById('omniMode').value,10)||1;const br=(parseInt(document.getElementById('omniBr').value,10)||4)*1000000;await apiPost('/api/omni/start',{streamMode:m,bitrate:br,hostTimeForPts:false});}\n" +
                "async function setParam(k,v){const r=await apiPost('/api/kandao/param',{[k]:v});document.getElementById('invOut').textContent=JSON.stringify(r,null,2);}\n" +
                "async function invokeHidl(){const m=document.getElementById('invMethod').value;if(!m){toast('Elegí un método');return;}let args=[];try{args=JSON.parse(document.getElementById('invArgs').value||'[]');}catch(e){toast('JSON inválido');return;}const r=await apiPost('/api/kandao/invoke',{method:m,args:args});document.getElementById('invOut').textContent=JSON.stringify(r,null,2);}\n" +
                "async function subscribeEvents(cb,poll){const r=await apiPost('/api/kandao/events/subscribe',{callbacks:cb,pollAudio:poll,intervalMs:500});if(!sseSource)toggleSse();return r;}\n" +
                "function toggleSse(){const btn=document.getElementById('sseBtn');if(sseSource){sseSource.close();sseSource=null;btn.textContent='Conectar SSE';return;}sseSource=new EventSource('/api/kandao/events/stream');btn.textContent='Desconectar SSE';sseSource.onmessage=(e)=>{const box=document.getElementById('eventsBox');box.textContent+=e.data+'\\n';box.scrollTop=box.scrollHeight;};}\n" +
                "async function loadControlState(){\n" +
                "  const r=await fetch('/api/kandao/state');const j=await r.json();\n" +
                "  document.getElementById('sensorsJson').textContent=JSON.stringify(j,null,2);\n" +
                "  document.getElementById('hidlBanner').textContent=(j.hidlConnected?'IKandaohidl CONECTADO':'IKandaohidl: '+(j.hidlError||'no disponible'))+' · Callbacks: '+(j.callbacksSubscribed?'ON':'OFF')+' · DOA: '+(j.audioPolling?'ON':'OFF');\n" +
                "  if(j.systemAudio){const v=document.getElementById('ctlVol');v.max=j.systemAudio.maxVolume||15;v.value=j.systemAudio.volume||0;document.getElementById('volLbl').textContent=v.value;document.getElementById('ctlSysMute').checked=!!j.systemAudio.micMuted;}\n" +
                "  if(j.params){const p=j.params;if(typeof p.workMode==='number')document.getElementById('ctlWorkMode').value=p.workMode;if(typeof p.evValue==='number'){document.getElementById('ctlEv').value=p.evValue;document.getElementById('evLbl').textContent=(p.evValue/2)+' EV';}document.getElementById('ctlMute').checked=p.muteState===1||p.muteState===true;document.getElementById('ctlFovLock').checked=p.fovLock===1||p.fovLock===true;document.getElementById('ctlMirror').checked=p.mirrorState===1||p.mirrorState===true;document.getElementById('ctlPano').checked=p.panoramaState===1||p.panoramaState===true;document.getElementById('ctlRot').checked=p.rotationState===1||p.rotationState===true;document.getElementById('ctlHdmi').checked=p.hdmiModeEnableSwitch===1||p.hdmiModeEnableSwitch===true;document.getElementById('ctlHome').checked=p.homeKeyEnable===1||p.homeKeyEnable===true;}\n" +
                "  if(j.hidlMethods&&j.hidlMethods.length){const sel=document.getElementById('invMethod');if(sel.options.length<=1){sel.innerHTML=j.hidlMethods.map(sig=>{const name=sig.split('(')[0];return '<option value=\"'+name+'\">'+sig+'</option>';}).join('');}}\n" +
                "}\n" +
                "function getSelectedCameras(){return [...document.querySelectorAll('#camPicker input[type=checkbox]:checked')].map(c=>c.value).join(',');}\n" +
                "async function saveConfig(apply){const cams=getSelectedCameras();if(!cams){toast('Seleccioná al menos una cámara');return;}await apiPost('/api/config',{cameras:cams,basePort:parseInt(document.getElementById('cfgBasePort').value,10)||5600,rtspPort:parseInt(document.getElementById('cfgRtspPort').value,10)||8554,resolution:document.getElementById('cfgRes').value,format:document.getElementById('cfgFormat').value,strategy:document.getElementById('cfgStrategy').value,bitrateMbps:parseInt(document.getElementById('cfgBitrate').value,10)||3,fps:parseInt(document.getElementById('cfgFps').value,10)||25,h264Profile:document.getElementById('cfgH264Profile').value,bitrateMode:document.getElementById('cfgBitrateMode').value,iFrameIntervalSec:parseInt(document.getElementById('cfgIFrame').value,10)||1,rtspQueueSize:parseInt(document.getElementById('cfgRtspQueue').value,10)||3,lowLatencyMode:document.getElementById('cfgLowLatency').checked,disableStabilization:document.getElementById('cfgDisableStab').checked,lockFpsRange:document.getElementById('cfgLockFps').checked,audioEnabled:document.getElementById('cfgAudioEnabled').checked,audioSampleRate:parseInt(document.getElementById('cfgAudioRate').value,10)||48000,audioChannels:parseInt(document.getElementById('cfgAudioCh').value,10)||1,audioBitrateKbps:parseInt(document.getElementById('cfgAudioBr').value,10)||96,ntpEnabled:document.getElementById('cfgNtpEnabled').checked,ntpServer:document.getElementById('cfgNtp').value.trim()||'pool.ntp.org',ntpSyncIntervalSec:parseInt(document.getElementById('cfgNtpInt').value,10)||60,rtcpSrEnabled:document.getElementById('cfgRtcpSr').checked,autoRestartAdbOnBoot:document.getElementById('cfgAutoAdb').checked,serviceName:document.getElementById('cfgName').value.trim(),apply:apply});}\n" +
                "function renderCameraPicker(available,selectedCsv){const selected=new Set((selectedCsv||'').split(',').map(x=>x.trim()).filter(Boolean));const box=document.getElementById('camPicker');if(!available||!available.length){box.innerHTML='<div class=\"meta\">No se detectaron cámaras.</div>';return;}box.innerHTML=available.map(cam=>'<label class=\"cam-opt\"><input type=\"checkbox\" value=\"'+cam.id+'\" '+(selected.has(String(cam.id))?'checked':'')+'><span><strong>'+cam.label+'</strong></span></label>').join('');}\n" +
                "async function refreshStatus(){\n" +
                "  const r=await fetch('/api/status');const s=await r.json();\n" +
                "  const b=document.getElementById('stateBadge');b.innerHTML='<span class=\"dot\"></span>'+(s.running?'ACTIVO':'DETENIDO');b.className='pill '+(s.running?'ok':'err');\n" +
                "  const pills=['<span class=\"pill\">🌐 '+s.ip+':'+s.webPort+'</span>'];\n" +
                "  if(s.mdnsRegistered)pills.push('<span class=\"pill\">mDNS '+s.mdnsName+'</span>');\n" +
                "  if(s.clock){pills.push(s.clock.synced?'<span class=\"pill ok\">⏱ NTP '+s.clock.offsetMs+'ms</span>':'<span class=\"pill fire\">⏱ NTP sin sync</span>');}\n" +
                "  document.getElementById('metaPills').innerHTML=pills.join('');\n" +
                "  if(s.omni){const ob2=document.getElementById('omniBadge');const oi=document.getElementById('omniInfo');if(ob2){ob2.textContent=s.omni.active?'OMNI ACTIVO':(s.omni.oscAvailable?'OSC :8080 listo':'OSC :8080 no detectado');ob2.className='pill '+(s.omni.active?'ok':(s.omni.oscAvailable?'fire':''));}if(oi){oi.innerHTML=s.omni.active?('Transmitiendo RTSP nativo: <code>'+s.omni.rtspUrl+'</code> <button class=\"sec sm\" onclick=\"copyText(\\''+s.omni.rtspUrl+'\\')\">Copiar</button>'):'Ideal para PCs OBS con poca CPU: delega el cosido 360° al chip MediaTek de la Kandao vía API OSC (:8080).'+(s.omni.lastError?'<br><span style=\"color:#f87171\">'+s.omni.lastError+'</span>':'');}}\n" +
                "  const ob=document.getElementById('onvifBox');\n" +
                "  ob.innerHTML='<div style=\"display:grid;gap:8px\">'+\n" +
                "    '<div><strong>ONVIF:</strong> <code>'+s.onvifUrl+'</code> <button class=\"sec sm\" onclick=\"copyText(\\''+s.onvifUrl+'\\')\">Copiar</button></div>'+\n" +
                "    '<div><strong>RTSP:</strong> <code>rtsp://'+s.ip+':'+(s.rtspPort||8554)+'/cam2</code> · <code>/cam3</code></div>'+\n" +
                "    '<div><strong>Reloj NTP:</strong> <code>'+(s.clock?s.clock.ntpServer:'-')+'</code>'+(s.clock&&s.clock.synced?' · offset <b>'+s.clock.offsetMs+' ms</b> · rtt <b>'+s.clock.rttMs+' ms</b>':'')+'</div>'+\n" +
                "    '</div>';\n" +
                "  if(!formLoaded&&s.config){const c=s.config;renderCameraPicker(s.availableCameras,c.cameras);document.getElementById('cfgBasePort').value=c.basePort;document.getElementById('cfgRtspPort').value=c.rtspPort||8554;document.getElementById('cfgRes').value=c.resolution;document.getElementById('cfgFormat').value=c.format;document.getElementById('cfgStrategy').value=c.strategy;document.getElementById('cfgBitrate').value=c.bitrateMbps;document.getElementById('cfgFps').value=c.fps;document.getElementById('cfgH264Profile').value=c.h264Profile||'baseline';document.getElementById('cfgBitrateMode').value=c.bitrateMode||'cbr';document.getElementById('cfgIFrame').value=c.iFrameIntervalSec||1;document.getElementById('cfgRtspQueue').value=c.rtspQueueSize||3;document.getElementById('cfgLowLatency').checked=c.lowLatencyMode!==false;document.getElementById('cfgDisableStab').checked=c.disableStabilization!==false;document.getElementById('cfgLockFps').checked=c.lockFpsRange!==false;document.getElementById('cfgAudioEnabled').checked=c.audioEnabled!==false;document.getElementById('cfgAudioRate').value=String(c.audioSampleRate||48000);document.getElementById('cfgAudioCh').value=String(c.audioChannels||1);document.getElementById('cfgAudioBr').value=c.audioBitrateKbps||96;document.getElementById('cfgNtpEnabled').checked=c.ntpEnabled!==false;document.getElementById('cfgNtp').value=c.ntpServer||'pool.ntp.org';document.getElementById('cfgNtpInt').value=c.ntpSyncIntervalSec||60;document.getElementById('cfgRtcpSr').checked=c.rtcpSrEnabled!==false;document.getElementById('cfgAutoAdb').checked=c.autoRestartAdbOnBoot!==false;document.getElementById('cfgName').value=c.serviceName;formLoaded=true;}\n" +
                "  const g=document.getElementById('channelsGrid');\n" +
                "  const next=s.channels||[];\n" +
                "  const changed=next.length!==lastChannels.length||next.some((c,i)=>c.cameraId!==lastChannels[i].cameraId||c.clientConnected!==lastChannels[i].clientConnected||c.rtspUrl!==lastChannels[i].rtspUrl||(c.rotation||0)!==(lastChannels[i].rotation||0));\n" +
                "  lastChannels=next;\n" +
                "  if(!lastChannels.length){g.innerHTML='<div class=\"meta\">Sin streams activos. Tocá ▶ Iniciar arriba.</div>';return;}\n" +
                "  if(changed){g.innerHTML=lastChannels.map(c=>'<div class=\"card\" style=\"background:var(--card2);padding:12px\"><div style=\"display:flex;justify-content:space-between;align-items:center\"><strong>Cámara '+c.cameraId+' <span class=\"meta\">(:'+c.port+' · '+(c.rotation||0)+'°)</span></strong><span class=\"pill '+(c.clientConnected?'ok':'')+'\">'+(c.clientConnected?'En uso':'Lista')+'</span></div><img class=\"cam-thumb\" data-base=\"'+c.snapshotUrl+'\" src=\"'+c.snapshotUrl+'?t='+snapTick+'\" alt=\"Cam '+c.cameraId+'\" onerror=\"this.style.opacity=0.25\"><div class=\"cam-url\">'+(c.rtspUrl||c.ffplay)+'</div><div class=\"actions\"><a class=\"btn ok sm\" href=\"'+c.watchUrl+'\" target=\"_blank\">▶ Video</a><a class=\"btn sec sm\" href=\"'+c.snapshotUrl+'\" target=\"_blank\">JPG</a><button class=\"sec sm\" onclick=\"copyText(\\''+(c.rtspUrl||'')+'\\')\">Copiar RTSP</button><button class=\"sec sm\" title=\"Rotar 90° en GPU\" onclick=\"apiPost(\\'/api/channel/rotate\\',{cameraId:\\''+c.cameraId+'\\',delta:90})\">↻ 90°</button><button class=\"sec sm\" title=\"Invertir 180° en GPU\" onclick=\"apiPost(\\'/api/channel/rotate\\',{cameraId:\\''+c.cameraId+'\\',delta:180})\">⇅ 180°</button></div></div>').join('');}\n" +
                "}\n" +
                "async function refreshLogs(){const r=await fetch('/api/logs');const j=await r.json();const box=document.getElementById('logsBox');const atBottom=box.scrollTop+box.clientHeight>=box.scrollHeight-25;box.textContent=(j.logs||[]).join('\\n');if(atBottom)box.scrollTop=box.scrollHeight;}\n" +
                "function refreshAll(){refreshStatus().catch(()=>{});refreshLogs().catch(()=>{});}\n" +
                "refreshAll();setInterval(refreshAll,3500);\n" +
                "</script>\n</body>\n</html>";
    }
}
