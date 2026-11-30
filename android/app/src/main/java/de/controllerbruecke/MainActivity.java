package de.controllerbruecke;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public class MainActivity extends Activity {

    private TextView statusView;
    private Button toggleButton;
    private Button batteryButton;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            refresh();
            handler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SharedPreferences prefs = getSharedPreferences(BridgeService.PREFS, MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("Controller Bridge");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("PS5, PS4, Xbox and Switch Pro controllers over USB → PC as an Xbox controller, with low latency");
        subtitle.setAlpha(0.7f);
        root.addView(subtitle);

        statusView = new TextView(this);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        statusView.setPadding(0, dp(20), 0, dp(20));
        root.addView(statusView);

        toggleButton = new Button(this);
        toggleButton.setOnClickListener(v -> {
            if (BridgeService.instance != null) stopBridge();
            else startBridge();
            handler.postDelayed(this::refresh, 300);
        });
        root.addView(toggleButton);

        batteryButton = new Button(this);
        batteryButton.setText("Disable battery optimization (recommended)");
        batteryButton.setOnClickListener(v -> requestBatteryExemption());
        root.addView(batteryButton);

        TextView ipLabel = new TextView(this);
        ipLabel.setText("PC address (leave empty to search automatically)");
        ipLabel.setPadding(0, dp(24), 0, 0);
        root.addView(ipLabel);

        EditText ipField = new EditText(this);
        ipField.setSingleLine(true);
        ipField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ipField.setHint("e.g. 192.168.1.20");
        ipField.setText(prefs.getString(BridgeService.PREF_PC_IP, ""));
        ipField.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override
            public void afterTextChanged(Editable s) {
                prefs.edit().putString(BridgeService.PREF_PC_IP, s.toString().trim()).apply();
            }
        });
        root.addView(ipField);

        TextView help = new TextView(this);
        help.setText("How it works:\n"
                + "1. On the PC, run \"start-pc-bridge.bat\".\n"
                + "2. Plug the controller into the phone (or its dock) with a cable and allow USB access.\n"
                + "3. Done – the screen can turn off. The app keeps running in the background "
                + "(notification \"Controller Bridge active\").\n\n"
                + "PS4/PS5 light bar: blue = player 1, red = 2, green = 3, pink = 4.\n"
                + "PS5 player LEDs and Xbox 360 ring light show the player number too.\n"
                + "Switch Pro Controller: number of LEDs = player number.\n"
                + "Switch buttons by position: B = Xbox A, A = Xbox B, Y = Xbox X, X = Xbox Y.\n\n"
                + "Ping = time phone → PC → phone. Input latency is about half of that. "
                + "Fastest: 5 GHz Wi-Fi, phone close to the router, PC connected to the router by LAN cable.");
        help.setAlpha(0.75f);
        help.setPadding(0, dp(24), 0, 0);
        root.addView(help);

        setContentView(scroll);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        startBridge();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (BridgeService.instance == null) startBridge();
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresher);
    }

    private void startBridge() {
        startForegroundService(new Intent(this, BridgeService.class));
    }

    private void stopBridge() {
        stopService(new Intent(this, BridgeService.class));
    }

    private void refresh() {
        statusView.setText(BridgeService.describe());
        toggleButton.setText(BridgeService.instance != null ? "Stop" : "Start");
        PowerManager pm = getSystemService(PowerManager.class);
        boolean exempt = pm.isIgnoringBatteryOptimizations(getPackageName());
        batteryButton.setVisibility(exempt ? View.GONE : View.VISIBLE);
    }

    private void requestBatteryExemption() {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
