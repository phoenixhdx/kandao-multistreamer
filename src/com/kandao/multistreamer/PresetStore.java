package com.kandao.multistreamer;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Almacén persistente de "Puntos Salvados" (Presets de cámara Kandao) en SharedPreferences.
 * Cada punto guarda parámetros HIDL (workMode, evValue, fovLock, focus, mirror, panorama,
 * rotation, aiSensitivity, cvCommand) y audio, y puede invocarse desde la Web, REST o ONVIF PTZ.
 */
public class PresetStore {

    private static final String PREFS_NAME = "kandao_presets_prefs";
    private static final String KEY_PRESETS = "presets_json";

    private final Context mContext;

    public PresetStore(Context ctx) {
        this.mContext = ctx.getApplicationContext();
    }

    public synchronized JSONArray listPresets() {
        SharedPreferences prefs = mContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String raw = prefs.getString(KEY_PRESETS, "[]");
        try {
            return new JSONArray(raw);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public synchronized JSONObject findById(String id) {
        if (id == null) return null;
        JSONArray arr = listPresets();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.optJSONObject(i);
            if (p != null && id.equals(p.optString("id"))) {
                return p;
            }
        }
        return null;
    }

    public synchronized JSONObject savePreset(String id, String name, JSONObject params) {
        JSONArray arr = listPresets();
        String presetId = (id != null && !id.trim().isEmpty())
                ? id.trim()
                : ("preset_" + (System.currentTimeMillis() % 1000000));
        String presetName = (name != null && !name.trim().isEmpty())
                ? name.trim()
                : ("Punto " + (arr.length() + 1));

        JSONObject entry = new JSONObject();
        try {
            entry.put("id", presetId);
            entry.put("name", presetName);
            entry.put("updatedAt", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
            entry.put("params", params != null ? params : new JSONObject());
        } catch (Exception ignored) {}

        JSONArray updated = new JSONArray();
        boolean replaced = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject existing = arr.optJSONObject(i);
            if (existing == null) continue;
            if (presetId.equals(existing.optString("id"))) {
                updated.put(entry);
                replaced = true;
            } else {
                updated.put(existing);
            }
        }
        if (!replaced) {
            updated.put(entry);
        }
        persist(updated);
        return entry;
    }

    public synchronized boolean deletePreset(String id) {
        if (id == null) return false;
        JSONArray arr = listPresets();
        JSONArray updated = new JSONArray();
        boolean removed = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject existing = arr.optJSONObject(i);
            if (existing == null) continue;
            if (id.equals(existing.optString("id"))) {
                removed = true;
            } else {
                updated.put(existing);
            }
        }
        if (removed) {
            persist(updated);
        }
        return removed;
    }

    public synchronized List<JSONObject> listAsList() {
        JSONArray arr = listPresets();
        List<JSONObject> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) out.add(o);
        }
        return out;
    }

    private void persist(JSONArray arr) {
        mContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PRESETS, arr.toString())
                .apply();
    }
}
