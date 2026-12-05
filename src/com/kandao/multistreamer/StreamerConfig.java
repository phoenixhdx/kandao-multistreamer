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
    public String ntpServer = "pool.ntp.org";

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
        c.ntpServer = prefs.getString("ntpServer", c.ntpServer);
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
                .putString("ntpServer", ntpServer)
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
        obj.put("ntpServer", ntpServer);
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
        if (obj.has("ntpServer")) ntpServer = obj.optString("ntpServer", ntpServer);
        sanitize();
    }
}
