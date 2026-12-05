package com.kandao.multistreamer;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Actividad principal de Kandao MultiStreamer.
 *
 * Solicita permisos CAMERA + RECORD_AUDIO, inicia MultiStreamService automáticamente
 * y muestra la Web UI responsive local (http://127.0.0.1:<webPort>/) dentro de un
 * WebView a pantalla completa para tener una única GUI unificada en Android y LAN.
 */
public class MainActivity extends Activity {

    private static final int REQ_PERMISSIONS = 100;

    private WebView mWebView;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private int mWebPort = 8088;
    private int mRetryCount = 0;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window win = getWindow();
        if (win != null) {
            win.setStatusBarColor(Color.parseColor("#0b1120"));
            win.setNavigationBarColor(Color.parseColor("#0b1120"));
        }

        StreamerConfig cfg = StreamerConfig.load(this);
        mWebPort = cfg.webPort;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0b1120"));

        mWebView = new WebView(this);
        mWebView.setBackgroundColor(Color.parseColor("#0b1120"));
        WebSettings ws = mWebView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setBuiltInZoomControls(false);
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);

        mWebView.setWebChromeClient(new WebChromeClient());
        mWebView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                mRetryCount = 0;
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request != null && request.isForMainFrame() && mRetryCount < 15) {
                    mRetryCount++;
                    mHandler.postDelayed(() -> loadLocalUi(), 600);
                }
            }
        });

        root.addView(mWebView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        ensurePermissionsAndStart(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        ensurePermissionsAndStart(intent);
    }

    @Override
    public void onBackPressed() {
        if (mWebView != null && mWebView.canGoBack()) {
            mWebView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        mHandler.removeCallbacksAndMessages(null);
        if (mWebView != null) {
            mWebView.destroy();
            mWebView = null;
        }
        super.onDestroy();
    }

    private void ensurePermissionsAndStart(Intent intent) {
        List<String> missing = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.CAMERA);
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO);
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), REQ_PERMISSIONS);
        } else {
            startServiceFromIntent(intent);
            loadLocalUi();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) {
            boolean camOk = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
            if (!camOk) {
                Toast.makeText(this, "Se requiere permiso de Cámara para transmitir", Toast.LENGTH_LONG).show();
            }
            startServiceFromIntent(getIntent());
            loadLocalUi();
        }
    }

    private void startServiceFromIntent(Intent intent) {
        Intent svc = new Intent(this, MultiStreamService.class);
        svc.setAction(MultiStreamService.ACTION_START);
        if (intent != null) {
            if (intent.getStringExtra("cameras") != null) {
                svc.putExtra(MultiStreamService.EXTRA_CAMERAS, intent.getStringExtra("cameras"));
            }
            if (intent.hasExtra("basePort")) {
                svc.putExtra(MultiStreamService.EXTRA_BASE_PORT, intent.getIntExtra("basePort", 5600));
            }
            String res = intent.getStringExtra("resolution");
            if (res != null && res.contains("x")) {
                String[] parts = res.toLowerCase().split("x");
                if (parts.length == 2) {
                    try {
                        svc.putExtra(MultiStreamService.EXTRA_WIDTH, Integer.parseInt(parts[0].trim()));
                        svc.putExtra(MultiStreamService.EXTRA_HEIGHT, Integer.parseInt(parts[1].trim()));
                    } catch (NumberFormatException ignored) {}
                }
            }
            if (intent.getStringExtra("strategy") != null) {
                svc.putExtra(MultiStreamService.EXTRA_STRATEGY, intent.getStringExtra("strategy"));
            }
            if (intent.getStringExtra("format") != null) {
                svc.putExtra(MultiStreamService.EXTRA_FORMAT, intent.getStringExtra("format"));
            }
        }
        startForegroundService(svc);
    }

    private void loadLocalUi() {
        if (mWebView == null) return;
        String url = "http://127.0.0.1:" + mWebPort + "/";
        mWebView.loadUrl(url);
    }
}
