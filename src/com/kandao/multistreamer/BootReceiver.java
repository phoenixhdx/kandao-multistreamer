package com.kandao.multistreamer;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Inicia automáticamente MultiStreamService (Panel Web + mDNS + 3 streams)
 * usando la última configuración persistida al encender/reiniciar la Kandao.
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "KandaoMultiStreamer";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)) {
            Log.i(TAG, "[*] BootReceiver disparado (" + action + "). Iniciando MultiStreamService...");
            Intent serviceIntent = new Intent(context, MultiStreamService.class);
            serviceIntent.setAction(MultiStreamService.ACTION_START);
            serviceIntent.putExtra(MultiStreamService.EXTRA_DELAY_MS, 8000);
            context.startForegroundService(serviceIntent);
        }
    }
}
