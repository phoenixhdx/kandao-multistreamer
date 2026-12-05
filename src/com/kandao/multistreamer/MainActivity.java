package com.kandao.multistreamer;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * UI programática sin dependencias externas para controlar MultiStreamService.
 * Soporta arranque automático vía Intent extras:
 *   am start -n com.kandao.multistreamer/.MainActivity --ez autostart true
 * Extras opcionales:
 *   --es cameras "0,2,3" --ei basePort 5600 --es resolution "1920x1080" --es strategy "logical" --es format "h264"
 */
public class MainActivity extends Activity implements MultiStreamService.StatusListener {

    private static final int REQ_CAMERA_PERMISSION = 100;

    private static final String[] RESOLUTIONS = {"1920x1080", "1280x720"};
    private static final String[] STRATEGIES = {"logical", "separate"};
    private static final String[] FORMATS = {"h264", "mjpeg"};

    private EditText mCamerasInput;
    private EditText mBasePortInput;
    private Spinner mResolutionSpinner;
    private Spinner mStrategySpinner;
    private Spinner mFormatSpinner;

    private Button mStartButton;
    private Button mStopButton;

    private TextView mStatusText;
    private TextView mIpUrlsText;
    private TextView mLogText;
    private ScrollView mLogScroll;

    private final StringBuilder mLogBuilder = new StringBuilder();
    private boolean mPendingAutostart = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        applyIntentExtras(getIntent());
        updateUrlsPreview(null);
        checkPermissionAndMaybeStart();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyIntentExtras(intent);
        checkPermissionAndMaybeStart();
    }

    @Override
    protected void onStart() {
        super.onStart();
        mLogBuilder.setLength(0);
        if (mLogText != null) {
            mLogText.setText("");
        }
        MultiStreamService.addListener(this);
    }

    @Override
    protected void onStop() {
        MultiStreamService.removeListener(this);
        super.onStop();
    }

    private void buildUi() {
        ScrollView rootScroll = new ScrollView(this);
        rootScroll.setFillViewport(true);
        rootScroll.setBackgroundColor(Color.parseColor("#121212"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);
        rootScroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Título
        TextView title = new TextView(this);
        title.setText("Kandao Multi-Camera Streamer");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        mStatusText = new TextView(this);
        mStatusText.setText("Estado: Detenido");
        mStatusText.setTextColor(Color.parseColor("#B0BEC5"));
        mStatusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        mStatusText.setPadding(0, dp(4), 0, dp(12));
        root.addView(mStatusText);

        // Panel de configuración
        LinearLayout formCard = new LinearLayout(this);
        formCard.setOrientation(LinearLayout.VERTICAL);
        formCard.setBackgroundColor(Color.parseColor("#1E1E1E"));
        formCard.setPadding(dp(12), dp(12), dp(12), dp(12));
        root.addView(formCard, makeRowParams(0, dp(12)));

        // Fila 1: Cámaras + Puerto base
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        formCard.addView(row1, makeRowParams(0, dp(8)));

        mCamerasInput = new EditText(this);
        mCamerasInput.setText("0,2,3");
        mCamerasInput.setTextColor(Color.WHITE);
        mCamerasInput.setHint("0,2,3");
        mCamerasInput.setSingleLine(true);
        row1.addView(wrapField("Cámaras (IDs)", mCamerasInput), makeWeightedParams(1f, dp(6)));

        mBasePortInput = new EditText(this);
        mBasePortInput.setText("5600");
        mBasePortInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        mBasePortInput.setTextColor(Color.WHITE);
        mBasePortInput.setSingleLine(true);
        row1.addView(wrapField("Puerto base", mBasePortInput), makeWeightedParams(1f, 0));

        // Fila 2: Resolución + Estrategia + Formato
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        formCard.addView(row2, makeRowParams(0, dp(4)));

        mResolutionSpinner = createSpinner(RESOLUTIONS);
        mStrategySpinner = createSpinner(STRATEGIES);
        mFormatSpinner = createSpinner(FORMATS);

        row2.addView(wrapField("Resolución", mResolutionSpinner), makeWeightedParams(1.2f, dp(6)));
        row2.addView(wrapField("Estrategia", mStrategySpinner), makeWeightedParams(1f, dp(6)));
        row2.addView(wrapField("Formato", mFormatSpinner), makeWeightedParams(0.9f, 0));

        // Botones
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(btnRow, makeRowParams(0, dp(12)));

        mStartButton = new Button(this);
        mStartButton.setText("Iniciar 3 Streams");
        mStartButton.setAllCaps(false);
        mStartButton.setTextColor(Color.WHITE);
        mStartButton.setBackgroundColor(Color.parseColor("#2E7D32"));
        mStartButton.setOnClickListener(v -> onStartClicked());
        btnRow.addView(mStartButton, makeWeightedParams(1f, dp(8)));

        mStopButton = new Button(this);
        mStopButton.setText("Detener");
        mStopButton.setAllCaps(false);
        mStopButton.setTextColor(Color.WHITE);
        mStopButton.setBackgroundColor(Color.parseColor("#C62828"));
        mStopButton.setEnabled(false);
        mStopButton.setOnClickListener(v -> onStopClicked());
        btnRow.addView(mStopButton, makeWeightedParams(1f, 0));

        // URLs / IP local
        TextView urlsHeader = new TextView(this);
        urlsHeader.setText("Endpoints de streaming");
        urlsHeader.setTextColor(Color.parseColor("#90CAF9"));
        urlsHeader.setTypeface(Typeface.DEFAULT_BOLD);
        urlsHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        root.addView(urlsHeader, makeRowParams(0, dp(4)));

        mIpUrlsText = new TextView(this);
        mIpUrlsText.setTextColor(Color.parseColor("#E0E0E0"));
        mIpUrlsText.setTypeface(Typeface.MONOSPACE);
        mIpUrlsText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mIpUrlsText.setTextIsSelectable(true);
        mIpUrlsText.setBackgroundColor(Color.parseColor("#1E1E1E"));
        mIpUrlsText.setPadding(dp(10), dp(8), dp(10), dp(8));
        root.addView(mIpUrlsText, makeRowParams(0, dp(12)));

        // Log header
        LinearLayout logHeaderRow = new LinearLayout(this);
        logHeaderRow.setOrientation(LinearLayout.HORIZONTAL);
        logHeaderRow.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(logHeaderRow, makeRowParams(0, dp(4)));

        TextView logHeader = new TextView(this);
        logHeader.setText("Log en tiempo real");
        logHeader.setTextColor(Color.parseColor("#90CAF9"));
        logHeader.setTypeface(Typeface.DEFAULT_BOLD);
        logHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        logHeaderRow.addView(logHeader, makeWeightedParams(1f, 0));

        Button clearBtn = new Button(this);
        clearBtn.setText("Limpiar");
        clearBtn.setAllCaps(false);
        clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        clearBtn.setOnClickListener(v -> {
            MultiStreamService.clearLogs();
            mLogBuilder.setLength(0);
            mLogText.setText("");
        });
        logHeaderRow.addView(clearBtn);

        // Log area
        mLogScroll = new ScrollView(this);
        mLogScroll.setBackgroundColor(Color.parseColor("#0B0B0B"));
        LinearLayout.LayoutParams logParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(240));
        root.addView(mLogScroll, logParams);

        mLogText = new TextView(this);
        mLogText.setTextColor(Color.parseColor("#A5D6A7"));
        mLogText.setTypeface(Typeface.MONOSPACE);
        mLogText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        mLogText.setPadding(dp(8), dp(8), dp(8), dp(8));
        mLogText.setTextIsSelectable(true);
        mLogScroll.addView(mLogText, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(rootScroll);
    }

    private LinearLayout wrapField(String label, View field) {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.parseColor("#B0BEC5"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        container.addView(tv);
        container.addView(field);
        return container;
    }

    private Spinner createSpinner(String[] items) {
        Spinner spinner = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item, items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        return spinner;
    }

    private void applyIntentExtras(Intent intent) {
        if (intent == null) return;

        String cameras = intent.getStringExtra("cameras");
        if (cameras != null && !cameras.trim().isEmpty()) {
            mCamerasInput.setText(cameras.trim());
        }

        if (intent.hasExtra("basePort")) {
            int port = intent.getIntExtra("basePort", 5600);
            mBasePortInput.setText(String.valueOf(port));
        }

        String resolution = intent.getStringExtra("resolution");
        if (resolution != null) {
            selectSpinnerValue(mResolutionSpinner, RESOLUTIONS, resolution);
        }

        String strategy = intent.getStringExtra("strategy");
        if (strategy != null) {
            selectSpinnerValue(mStrategySpinner, STRATEGIES, strategy);
        }

        String format = intent.getStringExtra("format");
        if (format != null) {
            selectSpinnerValue(mFormatSpinner, FORMATS, format);
        }

        if (intent.getBooleanExtra("autostart", false)) {
            mPendingAutostart = true;
        }
    }

    private void selectSpinnerValue(Spinner spinner, String[] options, String value) {
        for (int i = 0; i < options.length; i++) {
            if (options[i].equalsIgnoreCase(value.trim())) {
                spinner.setSelection(i);
                return;
            }
        }
    }

    private void checkPermissionAndMaybeStart() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA_PERMISSION);
        } else if (mPendingAutostart) {
            mPendingAutostart = false;
            startStreamService();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA_PERMISSION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Permiso CAMERA concedido", Toast.LENGTH_SHORT).show();
                if (mPendingAutostart) {
                    mPendingAutostart = false;
                    startStreamService();
                }
            } else {
                mPendingAutostart = false;
                Toast.makeText(this, "Se requiere permiso CAMERA para transmitir", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void onStartClicked() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            mPendingAutostart = true;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA_PERMISSION);
            return;
        }
        startStreamService();
    }

    private void startStreamService() {
        String cameras = mCamerasInput.getText().toString().trim();
        if (cameras.isEmpty()) {
            cameras = "0,2,3";
            mCamerasInput.setText(cameras);
        }

        int basePort = 5600;
        try {
            basePort = Integer.parseInt(mBasePortInput.getText().toString().trim());
        } catch (NumberFormatException ignored) {
            mBasePortInput.setText("5600");
        }

        String resStr = (String) mResolutionSpinner.getSelectedItem();
        int width = 1920;
        int height = 1080;
        if ("1280x720".equals(resStr)) {
            width = 1280;
            height = 720;
        }

        String strategy = (String) mStrategySpinner.getSelectedItem();
        String format = (String) mFormatSpinner.getSelectedItem();

        Intent serviceIntent = new Intent(this, MultiStreamService.class);
        serviceIntent.setAction(MultiStreamService.ACTION_START);
        serviceIntent.putExtra(MultiStreamService.EXTRA_CAMERAS, cameras);
        serviceIntent.putExtra(MultiStreamService.EXTRA_BASE_PORT, basePort);
        serviceIntent.putExtra(MultiStreamService.EXTRA_WIDTH, width);
        serviceIntent.putExtra(MultiStreamService.EXTRA_HEIGHT, height);
        serviceIntent.putExtra(MultiStreamService.EXTRA_STRATEGY, strategy);
        serviceIntent.putExtra(MultiStreamService.EXTRA_FORMAT, format);

        startForegroundService(serviceIntent);
    }

    private void onStopClicked() {
        Intent serviceIntent = new Intent(this, MultiStreamService.class);
        serviceIntent.setAction(MultiStreamService.ACTION_STOP);
        startService(serviceIntent);
    }

    private void updateUrlsPreview(List<String> activeUrls) {
        String ip = MultiStreamService.getLocalIpAddress();
        StringBuilder sb = new StringBuilder();
        sb.append("IP local: ").append(ip).append("\n");

        if (activeUrls != null && !activeUrls.isEmpty()) {
            for (String u : activeUrls) {
                sb.append("  ").append(u).append("\n");
            }
        } else {
            int basePort = 5600;
            try {
                basePort = Integer.parseInt(mBasePortInput.getText().toString().trim());
            } catch (Exception ignored) {}
            String format = mFormatSpinner != null && mFormatSpinner.getSelectedItem() != null
                    ? (String) mFormatSpinner.getSelectedItem() : "h264";
            String scheme = "mjpeg".equalsIgnoreCase(format) ? "http://" : "tcp://";
            String[] cams = mCamerasInput.getText().toString().trim().split(",");
            int idx = 0;
            for (String c : cams) {
                String id = c.trim();
                if (id.isEmpty()) continue;
                sb.append("  Cam ").append(id).append(" -> ").append(scheme)
                        .append(ip).append(":").append(basePort + idx).append("\n");
                idx++;
            }
        }

        mIpUrlsText.setText(sb.toString().trim());
    }

    @Override
    public void onLog(String line) {
        if (mLogBuilder.length() > 24000) {
            mLogBuilder.delete(0, 8000);
        }
        mLogBuilder.append(line).append("\n");
        mLogText.setText(mLogBuilder.toString());
        mLogScroll.post(() -> mLogScroll.fullScroll(View.FOCUS_DOWN));
    }

    @Override
    public void onStateChanged(boolean running, List<String> streamUrls, String summary) {
        mStatusText.setText("Estado: " + summary);
        mStatusText.setTextColor(running ? Color.parseColor("#81C784") : Color.parseColor("#B0BEC5"));
        mStartButton.setEnabled(!running);
        mStopButton.setEnabled(running);

        mCamerasInput.setEnabled(!running);
        mBasePortInput.setEnabled(!running);
        mResolutionSpinner.setEnabled(!running);
        mStrategySpinner.setEnabled(!running);
        mFormatSpinner.setEnabled(!running);

        updateUrlsPreview(running ? streamUrls : null);
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    private LinearLayout.LayoutParams makeRowParams(int topMargin, int bottomMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMargin;
        lp.bottomMargin = bottomMargin;
        return lp;
    }

    private LinearLayout.LayoutParams makeWeightedParams(float weight, int rightMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        lp.rightMargin = rightMargin;
        return lp;
    }
}
