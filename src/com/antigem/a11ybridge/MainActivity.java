package com.antigem.a11ybridge;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {
    private TextView statusView;
    private TextView doomView;
    private TextView tokenView;
    private TextView relayView;
    private TextView secretView;
    private Switch bridgeSwitch;
    private EditText urlInput;
    private boolean tokenRevealed = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        int pad = dp(20);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(Color.WHITE);

        TextView title = new TextView(this);
        title.setText("Vextor v" + A11yService.VERSION);
        title.setContentDescription("Vextor v" + A11yService.VERSION);
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.BLACK);
        root.addView(title);

        statusView = view(root, 16, Color.BLACK, pad);

        TextView h1 = head("Doom direct server (Tailscale)");
        root.addView(h1);
        doomView = view(root, 14, Color.DKGRAY, 0);
        tokenView = view(root, 14, Color.BLACK, 0);

        Button reveal = new Button(this);
        reveal.setText("Show Doom token");
        reveal.setAllCaps(false);
        reveal.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                tokenRevealed = !tokenRevealed;
                reveal.setText(tokenRevealed ? "Hide Doom token" : "Show Doom token");
                refresh();
            }
        });
        root.addView(reveal);

        Button copyTok = new Button(this);
        copyTok.setText("Copy Doom token");
        copyTok.setAllCaps(false);
        copyTok.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copy("Doom token", A11yService.getDoomToken());
            }
        });
        root.addView(copyTok);

        TextView h2 = head("3-AI relay (Cloudflare Worker)");
        root.addView(h2);

        bridgeSwitch = new Switch(this);
        bridgeSwitch.setText("Bridge ON (poll Worker every 2s)");
        bridgeSwitch.setTextColor(Color.BLACK);
        bridgeSwitch.setOnCheckedChangeListener(new android.widget.CompoundButton
                .OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                A11yService.setRelayEnabled(on);
                refresh();
            }
        });
        root.addView(bridgeSwitch);

        TextView urlLabel = new TextView(this);
        urlLabel.setText("Worker URL:");
        urlLabel.setTextSize(14);
        urlLabel.setTextColor(Color.DKGRAY);
        root.addView(urlLabel);

        urlInput = new EditText(this);
        urlInput.setHint("https://your-worker.workers.dev");
        urlInput.setTextSize(14);
        urlInput.setSingleLine(true);
        root.addView(urlInput);

        Button saveUrl = new Button(this);
        saveUrl.setText("Save Worker URL");
        saveUrl.setAllCaps(false);
        saveUrl.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                A11yService.setRelayUrl(urlInput.getText().toString());
                Toast.makeText(MainActivity.this, "Worker URL saved", Toast.LENGTH_SHORT)
                        .show();
                refresh();
            }
        });
        root.addView(saveUrl);

        TextView lastLabel = new TextView(this);
        lastLabel.setText("Last command / sender:");
        lastLabel.setTextSize(14);
        lastLabel.setTextColor(Color.DKGRAY);
        root.addView(lastLabel);
        relayView = view(root, 14, Color.BLACK, 0);

        TextView secLabel = new TextView(this);
        secLabel.setText("Phone secret (paste into Worker as PHONE_SECRET):");
        secLabel.setTextSize(14);
        secLabel.setTextColor(Color.DKGRAY);
        root.addView(secLabel);
        secretView = view(root, 14, Color.BLACK, 0);

        Button copySec = new Button(this);
        copySec.setText("Copy phone secret");
        copySec.setAllCaps(false);
        copySec.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copy("phone secret", A11yService.getPhoneSecret());
            }
        });
        root.addView(copySec);

        TextView help = new TextView(this);
        help.setText("Accessibility must be ON.\n"
                + "Local API: 127.0.0.1:" + A11yService.PORT
                + "  (X-Bridge-Token)\n"
                + "Doom API: Tailscale IP:" + A11yService.DOOM_PORT
                + "  (own token, shown above)");
        help.setTextSize(14);
        help.setTextColor(Color.DKGRAY);
        help.setPadding(0, dp(8), 0, dp(8));
        root.addView(help);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(row);

        Button settingsBtn = new Button(this);
        settingsBtn.setText("Accessibility settings");
        settingsBtn.setAllCaps(false);
        settingsBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                } catch (Throwable ignored) {
                }
            }
        });
        row.addView(settingsBtn);

        Button refreshBtn = new Button(this);
        refreshBtn.setText("Refresh status");
        refreshBtn.setAllCaps(false);
        refreshBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                A11yService.retryDoomServer();
                refresh();
            }
        });
        row.addView(refreshBtn);

        setContentView(root);
        urlInput.setText(A11yService.getRelayUrl());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private TextView head(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(16);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(Color.BLACK);
        t.setPadding(0, dp(12), 0, dp(4));
        return t;
    }

    private TextView view(LinearLayout root, int sp, int color, int padBottom) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setPadding(0, 0, 0, padBottom);
        root.addView(t);
        return t;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private void copy(String what, String value) {
        if (value == null || value.isEmpty()) {
            Toast.makeText(this, "Not available yet - enable the service first",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(
                    Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText(what, value));
            Toast.makeText(this, what + " copied", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, "copy failed: " + t, Toast.LENGTH_SHORT).show();
        }
    }

    private void refresh() {
        boolean enabled = isServiceEnabledInSettings();
        boolean connected = A11yService.isConnected();
        String extra;
        if (enabled && connected) {
            extra = "RUNNING";
        } else if (enabled) {
            extra = "enabled, waiting for system bind...";
        } else {
            extra = "NOT ENABLED - open Accessibility settings";
        }
        statusView.setText("Accessibility: " + extra
                + "\nLocal API: 127.0.0.1:" + A11yService.PORT);

        String err = A11yService.getDoomBindError();
        String ip = A11yService.getDoomBindIp();
        if (A11yService.isDoomRunning()) {
            doomView.setText("Doom server: UP on " + ip + ":" + A11yService.DOOM_PORT
                    + "\nBound to the Tailscale interface only (not public).");
        } else if (err != null && !err.isEmpty()) {
            doomView.setText("Doom server: DOWN\n" + err
                    + "\nInstall/start Tailscale, then tap Refresh status.");
        } else {
            doomView.setText("Doom server: not started");
        }

        String tok = A11yService.getDoomToken();
        if (tokenRevealed && tok != null && !tok.isEmpty()) {
            tokenView.setText("Doom token:\n" + tok);
        } else {
            tokenView.setText("Doom token: hidden (tap Show Doom token)");
        }

        boolean on = A11yService.isRelayOn();
        if (bridgeSwitch.isChecked() != on) {
            bridgeSwitch.setOnCheckedChangeListener(null);
            bridgeSwitch.setChecked(on);
            bridgeSwitch.setOnCheckedChangeListener(new android.widget.CompoundButton
                    .OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                    A11yService.setRelayEnabled(v);
                    refresh();
                }
            });
        }
        String last = A11yService.getRelayLastCommand();
        relayView.setText(on
                ? (last == null || last.isEmpty() ? "ON - waiting for a command..."
                        : last)
                : "OFF (no polling, battery saved)");

        String sec = A11yService.getPhoneSecret();
        secretView.setText(sec == null || sec.isEmpty()
                ? "not available yet" : "hidden (tap Copy phone secret)");
    }

    private boolean isServiceEnabledInSettings() {
        try {
            ComponentName me = new ComponentName(this, A11yService.class);
            String flat = me.flattenToString();
            String shortFlat = me.flattenToShortString();
            String enabled = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(enabled)) {
                return false;
            }
            for (String s : enabled.split(":")) {
                if (s.equalsIgnoreCase(flat) || s.equalsIgnoreCase(shortFlat)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
