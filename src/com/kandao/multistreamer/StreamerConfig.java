package com.kandao.multistreamer;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Configuración persistente del MultiStreamer guardada en SharedPreferences.
 */
public class StreamerConfig {

    private static final String PREFS_NAME = "kandao_multistreamer_prefs";

    public String cameras = "0,2,3";
    public int basePort = 5600;
    public int width = 1920;
    public int height = 1080;
    public String strategy = "logical"; // logical | separate
    public String format = "h264";      // h264 | mjpeg
    public int bitrateMbps = 3;         // 1..20 Mbps (H.264)
    public int fps = 25;                // 10..30 fps
    public int webPort = 8088;
    public int rtspPort = 8554;
    public boolean onvifEnabled = true;
    public String serviceName = "Kandao-MultiStreamer";

    // H.264 & Baja latencia
    public String h264Profile = "baseline"; // baseline | main | high
    public String bitrateMode = "cbr";      // cbr | vbr
    public int iFrameIntervalSec = 1;       // 1..10 s
    public boolean lowLatencyMode = true;
    public int rtspQueueSize = 3;           // 2..24 frames
    public boolean disableStabilization = true;
    public boolean lockFpsRange = true;

    // Audio AAC en RTSP
    public boolean audioEnabled = true;
    public int audioSampleRate = 48000;     // 16000 | 44100 | 48000
    public int audioChannels = 1;           // 1 | 2
    public int audioBitrateKbps = 96;       // 32..256 kbps

    // Reloj NTP y sincronización RTCP
    public boolean ntpEnabled = true;
    public String ntpServer = "pool.ntp.org";
    public int ntpSyncIntervalSec = 60;     // 10..3600 s
    public boolean rtcpSrEnabled = true;

    // ADB WiFi (:5555): reactivar automáticamente al iniciar tras un reboot (requiere WRITE_SECURE_SETTINGS)
    public boolean autoRestartAdbOnBoot = true;

    // Rotación hardware GPU por canal (ej. "0:180,2:0,3:90")
    public String channelRotations = "";

    public static StreamerConfig load(Context ctx) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        StreamerConfig c = new StreamerConfig();
        c.cameras = prefs.getString("cameras", c.cameras);
        c.basePort = prefs.getInt("basePort", c.basePort);
        c.width = prefs.getInt("width", c.width);
        c.height = prefs.getInt("height", c.height);
        c.strategy = prefs.getString("strategy", c.strategy);
        c.format = prefs.getString("format", c.format);
        c.bitrateMbps = prefs.getInt("bitrateMbps", c.bitrateMbps);
        c.fps = prefs.getInt("fps", c.fps);
        c.webPort = prefs.getInt("webPort", c.webPort);
        c.rtspPort = prefs.getInt("rtspPort", c.rtspPort);
        c.onvifEnabled = prefs.getBoolean("onvifEnabled", c.onvifEnabled);
        c.serviceName = prefs.getString("serviceName", c.serviceName);
        c.h264Profile = prefs.getString("h264Profile", c.h264Profile);
        c.bitrateMode = prefs.getString("bitrateMode", c.bitrateMode);
        c.iFrameIntervalSec = prefs.getInt("iFrameIntervalSec", c.iFrameIntervalSec);
        c.lowLatencyMode = prefs.getBoolean("lowLatencyMode", c.lowLatencyMode);
        c.rtspQueueSize = prefs.getInt("rtspQueueSize", c.rtspQueueSize);
        c.disableStabilization = prefs.getBoolean("disableStabilization", c.disableStabilization);
        c.lockFpsRange = prefs.getBoolean("lockFpsRange", c.lockFpsRange);
        c.audioEnabled = prefs.getBoolean("audioEnabled", c.audioEnabled);
        c.audioSampleRate = prefs.getInt("audioSampleRate", c.audioSampleRate);
        c.audioChannels = prefs.getInt("audioChannels", c.audioChannels);
        c.audioBitrateKbps = prefs.getInt("audioBitrateKbps", c.audioBitrateKbps);
        c.ntpEnabled = prefs.getBoolean("ntpEnabled", c.ntpEnabled);
        c.ntpServer = prefs.getString("ntpServer", c.ntpServer);
        c.ntpSyncIntervalSec = prefs.getInt("ntpSyncIntervalSec", c.ntpSyncIntervalSec);
        c.rtcpSrEnabled = prefs.getBoolean("rtcpSrEnabled", c.rtcpSrEnabled);
        c.autoRestartAdbOnBoot = prefs.getBoolean("autoRestartAdbOnBoot", c.autoRestartAdbOnBoot);
        c.channelRotations = prefs.getString("channelRotations", c.channelRotations);
        c.sanitize();
        return c;
    }

    public void save(Context ctx) {
        sanitize();
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .putString("cameras", cameras)
                .putInt("basePort", basePort)
                .putInt("width", width)
                .putInt("height", height)
                .putString("strategy", strategy)
                .putString("format", format)
                .putInt("bitrateMbps", bitrateMbps)
                .putInt("fps", fps)
                .putInt("webPort", webPort)
                .putInt("rtspPort", rtspPort)
                .putBoolean("onvifEnabled", onvifEnabled)
                .putString("serviceName", serviceName)
                .putString("h264Profile", h264Profile)
                .putString("bitrateMode", bitrateMode)
                .putInt("iFrameIntervalSec", iFrameIntervalSec)
                .putBoolean("lowLatencyMode", lowLatencyMode)
                .putInt("rtspQueueSize", rtspQueueSize)
                .putBoolean("disableStabilization", disableStabilization)
                .putBoolean("lockFpsRange", lockFpsRange)
                .putBoolean("audioEnabled", audioEnabled)
                .putInt("audioSampleRate", audioSampleRate)
                .putInt("audioChannels", audioChannels)
                .putInt("audioBitrateKbps", audioBitrateKbps)
                .putBoolean("ntpEnabled", ntpEnabled)
                .putString("ntpServer", ntpServer)
                .putInt("ntpSyncIntervalSec", ntpSyncIntervalSec)
                .putBoolean("rtcpSrEnabled", rtcpSrEnabled)
                .putBoolean("autoRestartAdbOnBoot", autoRestartAdbOnBoot)
                .putString("channelRotations", channelRotations != null ? channelRotations : "")
                .apply();
    }

    public void sanitize() {
        if (cameras == null || cameras.trim().isEmpty()) cameras = "0,2,3";
        if (basePort < 1024 || basePort > 65000) basePort = 5600;
        if (width < 320 || width > 4096) width = 1920;
        if (height < 240 || height > 3072) height = 1080;
        if (!"logical".equalsIgnoreCase(strategy) && !"separate".equalsIgnoreCase(strategy)) {
            strategy = "logical";
        }
        if (!"h264".equalsIgnoreCase(format) && !"mjpeg".equalsIgnoreCase(format)) {
            format = "h264";
        }
        if (bitrateMbps < 1) bitrateMbps = 1;
        if (bitrateMbps > 20) bitrateMbps = 20;
        if (fps < 10) fps = 10;
        if (fps > 30) fps = 30;
        if (webPort < 1024 || webPort > 65500) webPort = 8088;
        if (rtspPort < 1024 || rtspPort > 65500) rtspPort = 8554;
        if (serviceName == null || serviceName.trim().isEmpty()) {
            serviceName = "Kandao-MultiStreamer";
        }
        if (ntpServer == null || ntpServer.trim().isEmpty()) {
            ntpServer = "pool.ntp.org";
        }
        if (!"baseline".equalsIgnoreCase(h264Profile) && !"main".equalsIgnoreCase(h264Profile) && !"high".equalsIgnoreCase(h264Profile)) {
            h264Profile = "baseline";
        }
        if (!"cbr".equalsIgnoreCase(bitrateMode) && !"vbr".equalsIgnoreCase(bitrateMode)) {
            bitrateMode = "cbr";
        }
        if (iFrameIntervalSec < 1) iFrameIntervalSec = 1;
        if (iFrameIntervalSec > 10) iFrameIntervalSec = 10;
        if (rtspQueueSize < 2) rtspQueueSize = 2;
        if (rtspQueueSize > 24) rtspQueueSize = 24;
        if (audioSampleRate != 16000 && audioSampleRate != 44100 && audioSampleRate != 48000) {
            audioSampleRate = 48000;
        }
        if (audioChannels < 1) audioChannels = 1;
        if (audioChannels > 2) audioChannels = 2;
        if (audioBitrateKbps < 32) audioBitrateKbps = 32;
        if (audioBitrateKbps > 256) audioBitrateKbps = 256;
        if (ntpSyncIntervalSec < 10) ntpSyncIntervalSec = 10;
        if (ntpSyncIntervalSec > 3600) ntpSyncIntervalSec = 3600;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("cameras", cameras);
        obj.put("basePort", basePort);
        obj.put("width", width);
        obj.put("height", height);
        obj.put("resolution", width + "x" + height);
        obj.put("strategy", strategy);
        obj.put("format", format);
        obj.put("bitrateMbps", bitrateMbps);
        obj.put("fps", fps);
        obj.put("webPort", webPort);
        obj.put("rtspPort", rtspPort);
        obj.put("onvifEnabled", onvifEnabled);
        obj.put("serviceName", serviceName);
        obj.put("h264Profile", h264Profile);
        obj.put("bitrateMode", bitrateMode);
        obj.put("iFrameIntervalSec", iFrameIntervalSec);
        obj.put("lowLatencyMode", lowLatencyMode);
        obj.put("rtspQueueSize", rtspQueueSize);
        obj.put("disableStabilization", disableStabilization);
        obj.put("lockFpsRange", lockFpsRange);
        obj.put("audioEnabled", audioEnabled);
        obj.put("audioSampleRate", audioSampleRate);
        obj.put("audioChannels", audioChannels);
        obj.put("audioBitrateKbps", audioBitrateKbps);
        obj.put("ntpEnabled", ntpEnabled);
        obj.put("ntpServer", ntpServer);
        obj.put("ntpSyncIntervalSec", ntpSyncIntervalSec);
        obj.put("rtcpSrEnabled", rtcpSrEnabled);
        obj.put("autoRestartAdbOnBoot", autoRestartAdbOnBoot);
        obj.put("channelRotations", channelRotations != null ? channelRotations : "");
        return obj;
    }

    public void applyJson(JSONObject obj) {
        if (obj.has("cameras")) cameras = obj.optString("cameras", cameras);
        if (obj.has("basePort")) basePort = obj.optInt("basePort", basePort);
        if (obj.has("resolution")) {
            String res = obj.optString("resolution", "");
            if (res.contains("x")) {
                String[] parts = res.toLowerCase().split("x");
                if (parts.length == 2) {
                    try {
                        width = Integer.parseInt(parts[0].trim());
                        height = Integer.parseInt(parts[1].trim());
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        if (obj.has("width")) width = obj.optInt("width", width);
        if (obj.has("height")) height = obj.optInt("height", height);
        if (obj.has("strategy")) strategy = obj.optString("strategy", strategy);
        if (obj.has("format")) format = obj.optString("format", format);
        if (obj.has("bitrateMbps")) bitrateMbps = obj.optInt("bitrateMbps", bitrateMbps);
        if (obj.has("fps")) fps = obj.optInt("fps", fps);
        if (obj.has("rtspPort")) rtspPort = obj.optInt("rtspPort", rtspPort);
        if (obj.has("onvifEnabled")) onvifEnabled = obj.optBoolean("onvifEnabled", onvifEnabled);
        if (obj.has("serviceName")) serviceName = obj.optString("serviceName", serviceName);
        if (obj.has("h264Profile")) h264Profile = obj.optString("h264Profile", h264Profile);
        if (obj.has("bitrateMode")) bitrateMode = obj.optString("bitrateMode", bitrateMode);
        if (obj.has("iFrameIntervalSec")) iFrameIntervalSec = obj.optInt("iFrameIntervalSec", iFrameIntervalSec);
        if (obj.has("lowLatencyMode")) lowLatencyMode = obj.optBoolean("lowLatencyMode", lowLatencyMode);
        if (obj.has("rtspQueueSize")) rtspQueueSize = obj.optInt("rtspQueueSize", rtspQueueSize);
        if (obj.has("disableStabilization")) disableStabilization = obj.optBoolean("disableStabilization", disableStabilization);
        if (obj.has("lockFpsRange")) lockFpsRange = obj.optBoolean("lockFpsRange", lockFpsRange);
        if (obj.has("audioEnabled")) audioEnabled = obj.optBoolean("audioEnabled", audioEnabled);
        if (obj.has("audioSampleRate")) audioSampleRate = obj.optInt("audioSampleRate", audioSampleRate);
        if (obj.has("audioChannels")) audioChannels = obj.optInt("audioChannels", audioChannels);
        if (obj.has("audioBitrateKbps")) audioBitrateKbps = obj.optInt("audioBitrateKbps", audioBitrateKbps);
        if (obj.has("ntpEnabled")) ntpEnabled = obj.optBoolean("ntpEnabled", ntpEnabled);
        if (obj.has("ntpServer")) ntpServer = obj.optString("ntpServer", ntpServer);
        if (obj.has("ntpSyncIntervalSec")) ntpSyncIntervalSec = obj.optInt("ntpSyncIntervalSec", ntpSyncIntervalSec);
        if (obj.has("rtcpSrEnabled")) rtcpSrEnabled = obj.optBoolean("rtcpSrEnabled", rtcpSrEnabled);
        if (obj.has("autoRestartAdbOnBoot")) autoRestartAdbOnBoot = obj.optBoolean("autoRestartAdbOnBoot", autoRestartAdbOnBoot);
        if (obj.has("channelRotations")) channelRotations = obj.optString("channelRotations", channelRotations);
        sanitize();
    }

    public int getChannelRotation(String camId) {
        if (channelRotations == null || channelRotations.isEmpty() || camId == null) return 0;
        for (String part : channelRotations.split(",")) {
            String[] kv = part.trim().split(":");
            if (kv.length == 2 && camId.equals(kv[0].trim())) {
                try {
                    return GlRotationBridge.normalizeRotation(Integer.parseInt(kv[1].trim()));
                } catch (NumberFormatException ignored) {}
            }
        }
        return 0;
    }

    public void setChannelRotation(String camId, int deg) {
        if (camId == null || camId.trim().isEmpty()) return;
        int norm = GlRotationBridge.normalizeRotation(deg);
        java.util.LinkedHashMap<String, Integer> map = new java.util.LinkedHashMap<>();
        if (channelRotations != null && !channelRotations.isEmpty()) {
            for (String part : channelRotations.split(",")) {
                String[] kv = part.trim().split(":");
                if (kv.length == 2) {
                    try {
                        map.put(kv[0].trim(), GlRotationBridge.normalizeRotation(Integer.parseInt(kv[1].trim())));
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        map.put(camId.trim(), norm);
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, Integer> e : map.entrySet()) {
            if (sb.length() > 0) sb.append(",");
            sb.append(e.getKey()).append(":").append(e.getValue());
        }
        channelRotations = sb.toString();
    }
}
