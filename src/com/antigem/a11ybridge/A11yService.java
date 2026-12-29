package com.antigem.a11ybridge;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Companion AccessibilityService for the CapCut AI Bridge workflow.
 * Loopback HTTP API on 127.0.0.1:39218, token-authenticated.
 * Does not touch the CapCut bridge (port 39217).
 */
public class A11yService extends AccessibilityService {
    public static final String TAG = "A11yBridge";
    public static final int VERSION = 4;
    public static final String APP_NAME = "Vextor";
    public static final int PORT = 39218;
    public static final String TOKEN = "capcut-ai-bridge";
    /** Tailscale-facing direct server for Doom. Never bound to 0.0.0.0. */
    public static final int DOOM_PORT = 8765;
    private static final String PREFS = "a11y_bridge";
    private static final int FOREGROUND_NOTIFICATION_ID = 1001;

    private static final int MAX_NODES = 1500;
    private static final int MAX_DEPTH = 60;
    private static final int MAX_DURATION_MS = 60000;

    private static volatile boolean connected = false;
    private static volatile A11yService instance;

    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private Thread serverThread;
    private Handler mainHandler;
    private Executor mainExecutor;
    private int gestureCount = 0;
    private int screenshotCount = 0;

    // ---- Doom (Tailscale) direct server state
    private volatile ServerSocket doomSocket;
    private volatile Thread doomThread;
    private volatile boolean doomRunning = false;
    private volatile String doomBindIp = "";
    private volatile String doomBindError = "";
    private volatile String doomToken = "";

    // ---- Worker relay (Doom / ChatGPT / Claude) state
    private volatile boolean relayOn = false;
    private volatile boolean relayRunning = false;
    private Thread relayThread;
    private volatile String relayLastCommand = "";
    private volatile String relayLastAi = "";
    private volatile String relayLastError = "";
    private volatile long relayLastAt = 0;
    private SharedPreferences prefs;

    // ---- v4: semantic tree snapshot (tree diff) + constants
    private final Object treeLock = new Object();
    private int treeSeq = 0;
    private Map<String, String> lastTreeSig = null;   // uid -> state signature at last tree read
    private static final int MAX_BATCH_STEPS = 10;
    private static final int DEFAULT_WAIT_TIMEOUT_MS = 3000;
    private static final int DEFAULT_VERIFY_TIMEOUT_MS = 1500;
    private static final String PREF_PENDING_RESULTS = "relay_pending_results";

    public static boolean isDoomRunning() {
        A11yService i = instance;
        return i != null && i.doomRunning;
    }

    public static String getDoomToken() {
        A11yService i = instance;
        return i == null ? "" : i.doomToken;
    }

    public static String getDoomBindIp() {
        A11yService i = instance;
        return i == null ? "" : i.doomBindIp;
    }

    public static String getDoomBindError() {
        A11yService i = instance;
        return i == null ? "" : i.doomBindError;
    }

    public static boolean isRelayOn() {
        A11yService i = instance;
        return i != null && i.relayOn;
    }

    public static String getRelayLastCommand() {
        A11yService i = instance;
        if (i == null) {
            return "";
        }
        String when = i.relayLastAt == 0 ? "" : " @ " + new java.text.SimpleDateFormat(
                "HH:mm:ss", Locale.US).format(new java.util.Date(i.relayLastAt));
        return i.relayLastAi + when + "\n" + i.relayLastCommand
                + (i.relayLastError.isEmpty() ? "" : "\nlast error: " + i.relayLastError);
    }

    public static boolean isConnected() {
        return connected;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        connected = true;
        mainHandler = new Handler(Looper.getMainLooper());
        mainExecutor = getMainExecutor();
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        ensureDoomToken();
        loadRelayPersisted();
        startServer();
        startDoomServer();
        startForegroundService();
        syncRelay();
        Log.i(TAG, "service connected, server starting on " + PORT);
    }

    /** Generate the Doom token once, store it, never log it. */
    private void ensureDoomToken() {
        String t = prefs.getString("doom_token", "");
        if (t == null || t.length() < 32) {
            byte[] raw = new byte[24];
            new SecureRandom().nextBytes(raw);
            StringBuilder sb = new StringBuilder(48);
            for (byte b : raw) {
                sb.append(String.format(Locale.US, "%02x", b));
            }
            t = sb.toString();
            prefs.edit().putString("doom_token", t).apply();
        }
        doomToken = t;

        String ps = prefs.getString("phone_secret", "");
        if (ps == null || ps.length() < 32) {
            byte[] raw = new byte[24];
            new SecureRandom().nextBytes(raw);
            StringBuilder sb2 = new StringBuilder(48);
            for (byte b : raw) {
                sb2.append(String.format(Locale.US, "%02x", b));
            }
            prefs.edit().putString("phone_secret", sb2.toString()).apply();
        }
    }

    public static String getPhoneSecret() {
        A11yService i = instance;
        return i == null || i.prefs == null ? "" : i.prefs.getString("phone_secret", "");
    }

    public static String getRelayUrl() {
        A11yService i = instance;
        return i == null || i.prefs == null ? "" : i.prefs.getString("relay_url", "");
    }

    public static void setRelayUrl(String url) {
        A11yService i = instance;
        if (i != null && i.prefs != null) {
            i.prefs.edit().putString("relay_url", url == null ? "" : url.trim()).apply();
        }
    }

    /** Turn the Worker relay on/off from the UI. OFF = no polling at all. */
    public static void setRelayEnabled(boolean on) {
        A11yService i = instance;
        if (i == null) {
            return;
        }
        i.prefs.edit().putBoolean("relay_on", on).apply();
        i.relayOn = on;
        i.syncRelay();
    }

    private void syncRelay() {
        boolean want = prefs.getBoolean("relay_on", false);
        relayOn = want;
        if (want && !relayRunning) {
            relayRunning = true;
            relayThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    relayLoop();
                }
            }, "a11y-relay");
            relayThread.start();
            Log.i(TAG, "relay polling started");
        } else if (!want && relayRunning) {
            relayRunning = false;
            Log.i(TAG, "relay polling stopped (bridge OFF)");
        }
    }

    private void startForegroundService() {
        try {
            String channelId = "a11y-bridge-channel";
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                NotificationChannel channel = new NotificationChannel(channelId,
                        "A11y Bridge Automation", NotificationManager.IMPORTANCE_LOW);
                channel.setDescription("Keeps the automation service alive while editing.");
                nm.createNotificationChannel(channel);
            }
            Notification.Builder builder = new Notification.Builder(this, channelId)
                    .setContentTitle(APP_NAME + " v" + VERSION)
                    .setContentText("Automation active on 127.0.0.1:" + PORT)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setOngoing(true);
            Notification notification = builder.build();
            startForeground(FOREGROUND_NOTIFICATION_ID, notification);
        } catch (Exception e) {
            Log.w(TAG, "foreground service start failed: " + e.toString());
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // No-op: this service answers queries over localhost.
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        stopDoomServer();
        relayRunning = false;
        relayThread = null;
        stopServer();
        connected = false;
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        stopDoomServer();
        relayRunning = false;
        relayThread = null;
        stopServer();
        connected = false;
        instance = null;
        super.onDestroy();
    }

    // ------------------------------------------------------------------ server

    private synchronized void startServer() {
        if (running) {
            return;
        }
        running = true;
        serverThread = new Thread(new Runnable() {
            @Override
            public void run() {
                ServerSocket ss = null;
                try {
                    ss = new ServerSocket();
                    ss.setReuseAddress(true);
                    ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 32);
                    serverSocket = ss;
                    Log.i(TAG, "listening on 127.0.0.1:" + PORT);
                    while (running) {
                        Socket client = null;
                        try {
                            client = ss.accept();
                        } catch (Throwable t) {
                            if (running) {
                                Log.w(TAG, "accept failed: " + t);
                            }
                            continue;
                        }
                        try {
                            handleClient(client);
                        } catch (Throwable t) {
                            Log.w(TAG, "request failed: " + t);
                        } finally {
                            try {
                                client.close();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "server error: " + t);
                } finally {
                    try {
                        if (ss != null) {
                            ss.close();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "a11y-http");
        serverThread.start();
    }

    private synchronized void stopServer() {
        running = false;
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (Throwable ignored) {
        }
        serverSocket = null;
    }

    // ------------------------------------------------- Doom (Tailscale) server

    /**
     * Finds the address to bind the Doom server to. Strictly the Tailscale
     * interface - never 0.0.0.0, never a public/carrier address.
     * Returns null when Tailscale is not up (caller must fail closed).
     */
    static String findTailscaleIp() {
        try {
            String override = null;
            A11yService i = instance;
            if (i != null && i.prefs != null) {
                override = i.prefs.getString("doom_bind_ip", "");
            }
            if (override != null && !override.isEmpty()) {
                return override;
            }
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            if (ifs == null) {
                return null;
            }
            for (NetworkInterface ni : Collections.list(ifs)) {
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.US);
                if (!name.startsWith("tailscale")) {
                    continue;
                }
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                for (java.net.InetAddress a : Collections.list(addrs)) {
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "tailscale detect failed: " + t);
        }
        return null;
    }

    /**
     * Only loopback (local test) or an address owned by a Tailscale interface
     * may ever be bound. Anything public/carrier is refused.
     */
    static boolean allowedBindAddress(String ip) {
        if (ip == null || ip.isEmpty()) {
            return false;
        }
        if (ip.startsWith("127.") || ip.equals("::1")) {
            return true;
        }
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            if (ifs != null) {
                for (NetworkInterface ni : Collections.list(ifs)) {
                    String n = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.US);
                    if (!n.startsWith("tailscale")) {
                        continue;
                    }
                    Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                    for (java.net.InetAddress a : Collections.list(addrs)) {
                        if (ip.equals(a.getHostAddress())) {
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private synchronized void startDoomServer() {
        if (doomRunning) {
            return;
        }
        String ip = findTailscaleIp();
        if (ip == null) {
            doomBindError = "no Tailscale interface (tailscale0) - Doom server NOT started";
            doomBindIp = "";
            Log.e(TAG, doomBindError);
            return;
        }
        if (!allowedBindAddress(ip)) {
            doomBindError = "refused to bind '" + ip + "' (not loopback/Tailscale)";
            doomBindIp = "";
            Log.e(TAG, doomBindError);
            return;
        }
        if (doomToken == null || doomToken.length() < 16) {
            doomBindError = "no Doom token - refusing to start (fail closed)";
            Log.e(TAG, doomBindError);
            return;
        }
        final String bindIp = ip;
        doomThread = new Thread(new Runnable() {
            @Override
            public void run() {
                ServerSocket ss = null;
                try {
                    ss = new ServerSocket();
                    ss.setReuseAddress(true);
                    // Explicit single-address bind: never INADDR_ANY.
                    ss.bind(new InetSocketAddress(InetAddress.getByName(bindIp), DOOM_PORT), 16);
                    doomSocket = ss;
                    doomBindIp = bindIp;
                    doomBindError = "";
                    doomRunning = true;
                    Log.i(TAG, "Doom server listening on " + bindIp + ":" + DOOM_PORT);
                    while (doomThread == Thread.currentThread()) {
                        Socket client = null;
                        try {
                            client = ss.accept();   // blocks: idle, zero polling
                        } catch (Throwable t) {
                            if (doomThread == Thread.currentThread()) {
                                Log.w(TAG, "doom accept failed: " + t);
                            }
                            continue;
                        }
                        try {
                            handleClient(client, doomToken);
                        } catch (Throwable t) {
                            Log.w(TAG, "doom request failed: " + t);
                        } finally {
                            try {
                                client.close();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } catch (Throwable t) {
                    doomBindError = "bind " + bindIp + ":" + DOOM_PORT + " failed: " + t;
                    doomRunning = false;
                    Log.e(TAG, doomBindError);
                } finally {
                    try {
                        if (ss != null) {
                            ss.close();
                        }
                    } catch (Throwable ignored) {
                    }
                    doomRunning = false;
                }
            }
        }, "doom-http");
        doomThread.start();
    }

    /** Re-check for Tailscale on user action (never on a timer). */
    public static void retryDoomServer() {
        A11yService i = instance;
        if (i != null && !i.doomRunning) {
            i.startDoomServer();
        }
    }

    private synchronized void stopDoomServer() {
        Thread t = doomThread;
        doomThread = null;
        doomRunning = false;
        try {
            if (doomSocket != null) {
                doomSocket.close();
            }
        } catch (Throwable ignored) {
        }
        doomSocket = null;
    }

    // ------------------------------------------------------ Worker relay loop

    static class HttpResult {
        int code;
        String body;
    }

    // ---- v4 item 10: queue persistence (results survive app restart) ----

    private void loadRelayPersisted() {
        if (prefs == null) {
            return;
        }
        relayLastAi = prefs.getString("relay_last_ai", "");
        relayLastCommand = prefs.getString("relay_last_cmd", "");
        relayLastAt = prefs.getLong("relay_last_at", 0);
    }

    private void saveRelayLast(String ai, String cmd, long at) {
        if (prefs == null) {
            return;
        }
        prefs.edit().putString("relay_last_ai", ai)
                .putString("relay_last_cmd", cmd)
                .putLong("relay_last_at", at).apply();
    }

    private JSONArray loadPendingResults() {
        String raw = prefs == null ? "" : prefs.getString(PREF_PENDING_RESULTS, "");
        if (raw == null || raw.isEmpty()) {
            return new JSONArray();
        }
        try {
            return new JSONArray(raw);
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    private void savePendingResults(JSONArray arr) {
        if (prefs == null) {
            return;
        }
        prefs.edit().putString(PREF_PENDING_RESULTS,
                arr == null || arr.length() == 0 ? "" : arr.toString()).apply();
    }

    /**
     * POST one result to the Worker. Returns true when it must not be retried
     * (accepted 2xx, or a definitive 4xx rejection); false on network/5xx errors.
     */
    private boolean postRelayResult(String url, JSONObject payload, String secret) {
        try {
            HttpResult r = http("POST", url + "/result", payload, secret);
            if (r.code >= 200 && r.code < 300) {
                return true;
            }
            relayLastError = "worker /result HTTP " + r.code + " "
                    + (r.body == null ? "" : r.body.trim());
            return r.code >= 400 && r.code < 500;
        } catch (Throwable t) {
            relayLastError = "result post failed: "
                    + (t.getMessage() == null ? t.toString() : t.getMessage());
            return false;
        }
    }

    /** Retry queued results while the Worker was unreachable; persists across restarts. */
    private void flushPendingResults(String url, String secret) {
        JSONArray pending = loadPendingResults();
        if (pending.length() == 0) {
            return;
        }
        JSONArray left = new JSONArray();
        for (int i = 0; i < pending.length(); i++) {
            JSONObject rec = pending.optJSONObject(i);
            if (rec == null) {
                continue;
            }
            boolean handled = postRelayResult(url, rec, secret);
            if (!handled) {
                left.put(rec);
            }
        }
        if (left.length() != pending.length()) {
            savePendingResults(left);
        }
    }

    /** Poll the Cloudflare Worker. Runs only while the bridge toggle is ON. */
    private void relayLoop() {
        while (relayRunning && relayThread == Thread.currentThread()) {
            String url = getRelayUrl();
            String secret = getPhoneSecret();
            if (!relayOn) {
                sleepQuietly(1000);
                continue;
            }
            if (url.isEmpty() || secret.isEmpty()) {
                relayLastError = "set Worker URL in the app first";
                sleepQuietly(2000);
                continue;
            }
            try {
                flushPendingResults(url, secret);
                HttpResult poll = http("GET", url + "/poll", null, secret);
                String body = poll.body == null ? "" : poll.body.trim();
                if (poll.code == 204 || body.isEmpty() || "null".equals(body)) {
                    sleepQuietly(2000);
                    continue;
                }
                JSONObject cmd = new JSONObject(body);
                String id = cmd.optString("id", "");
                String ai = cmd.optString("ai", "unknown");
                String c = cmd.optString("cmd", cmd.optString("command", ""));
                JSONObject params = cmd.optJSONObject("params");
                if (params == null) {
                    params = new JSONObject();
                }
                relayLastAi = ai;
                relayLastCommand = c + " " + params.toString();
                relayLastAt = System.currentTimeMillis();
                relayLastError = "";
                saveRelayLast(relayLastAi, relayLastCommand, relayLastAt);

                JSONObject result = executeCommand(c, params);

                JSONObject payload = new JSONObject();
                payload.put("id", id);
                payload.put("ai", ai);
                payload.put("cmd", c);
                payload.put("ok", !result.has("error"));
                payload.put("result", result);
                if (!postRelayResult(url, payload, secret)) {
                    JSONArray pending = loadPendingResults();
                    pending.put(payload);
                    savePendingResults(pending);
                }
            } catch (Throwable t) {
                relayLastError = String.valueOf(t.getMessage() == null ? t : t.getMessage());
                Log.w(TAG, "relay: " + t);
            }
            sleepQuietly(2000);
        }
        Log.i(TAG, "relay loop exited");
    }

    /** Run one command through the same router the HTTP servers use. */
    private JSONObject executeCommand(String cmd, JSONObject params) {
        try {
            String path = cmd.startsWith("/") ? cmd : "/" + cmd;
            if ("/screenshot".equals(path) || "/shot".equals(path)) {
                byte[] png = takeScreenshotPng();
                JSONObject r = okJson();
                r.put("mime", "image/png");
                r.put("base64", android.util.Base64.encodeToString(png,
                        android.util.Base64.NO_WRAP));
                r.put("bytes", png.length);
                screenshotCount++;
                return r;
            }
            Map<String, Object> p = new HashMap<>();
            Iterator<String> it = params.keys();
            while (it.hasNext()) {
                String k = it.next();
                p.put(k, params.get(k));
            }
            return runRoute(path, p);
        } catch (Throwable t) {
            return errorJson(String.valueOf(t));
        }
    }

    /** Execute route() into a ByteArrayOutputStream and return only the JSON body. */
    private JSONObject runRoute(String path, Map<String, Object> p) {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream(8192);
            route(path, p, bo);
            String s = bo.toString("UTF-8");
            // route() writes a full HTTP response; keep only the JSON body.
            int hdr = s.indexOf("\r\n\r\n");
            int status = 200;
            if (hdr >= 0) {
                int sp = s.indexOf(' ');
                int eol = s.indexOf("\r\n");
                if (sp > 0 && eol > sp) {
                    try {
                        status = Integer.parseInt(s.substring(sp + 1, eol).trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
                s = s.substring(hdr + 4);
            }
            JSONObject parsed;
            try {
                parsed = new JSONObject(s);
            } catch (Throwable t) {
                parsed = new JSONObject();
                parsed.put("raw", s);
            }
            if (status >= 400 && !parsed.has("error")) {
                parsed.put("error", "HTTP " + status);
            }
            return parsed;
        } catch (Throwable t) {
            return errorJson(String.valueOf(t));
        }
    }

    private HttpResult http(String method, String url, JSONObject body, String secret)
            throws Exception {
        java.net.URL u = new java.net.URL(url);
        java.net.HttpURLConnection hc =
                (java.net.HttpURLConnection) u.openConnection();
        hc.setConnectTimeout(8000);
        hc.setReadTimeout(20000);
        hc.setRequestProperty("X-Phone-Secret", secret);
        hc.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        if ("POST".equals(method)) {
            hc.setDoOutput(true);
            byte[] b = (body == null ? "{}" : body.toString())
                    .getBytes(StandardCharsets.UTF_8);
            hc.setFixedLengthStreamingMode(b.length);
            OutputStream os = hc.getOutputStream();
            os.write(b);
            os.close();
        }
        int code = hc.getResponseCode();
        InputStream is = code >= 400 ? hc.getErrorStream() : hc.getInputStream();
        String out = "";
        if (is != null) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) {
                bo.write(buf, 0, n);
            }
            is.close();
            out = bo.toString("UTF-8");
        }
        HttpResult r = new HttpResult();
        r.code = code;
        r.body = out;
        return r;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private String currentPackage() {
        try {
            android.app.ActivityManager am = getSystemService(ActivityManager.class);
            List<ActivityManager.RunningAppProcessInfo> ps = am.getRunningAppProcesses();
            if (ps != null) {
                for (ActivityManager.RunningAppProcessInfo p : ps) {
                    if (p.importance
                            <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                        return p.processName;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            return getForegroundPackage();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private String getForegroundPackage() {
        try {
            List<AccessibilityWindowInfo> wins = getWindows();
            if (wins != null) {
                for (AccessibilityWindowInfo w : wins) {
                    if (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                        AccessibilityNodeInfo root = w.getRoot();
                        if (root != null && root.getPackageName() != null) {
                            String p = root.getPackageName().toString();
                            root.recycle();
                            return p;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Loopback server (127.0.0.1:39218) - the original companion API. */
    private void handleClient(Socket socket) throws Exception {
        handleClient(socket, TOKEN);
    }

    /**
     * @param expectedToken token this connection must present. Pass a token of
     *                      length &lt; 16 to reject every request (fail closed).
     */
    private void handleClient(Socket socket, String expectedToken) throws Exception {
        socket.setSoTimeout(70000);
        InputStream in = new BufferedInputStream(socket.getInputStream());
        OutputStream out = socket.getOutputStream();

        String requestLine = readLine(in);
        if (requestLine == null || requestLine.trim().isEmpty()) {
            return;
        }
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) {
            sendJson(out, 400, errorJson("bad request line"));
            return;
        }
        String method = parts[0].toUpperCase(Locale.US);
        String target = parts[1];

        Map<String, String> headers = new HashMap<>();
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US),
                        line.substring(colon + 1).trim());
            }
        }

        int contentLength = 0;
        String cl = headers.get("content-length");
        if (cl != null) {
            try {
                contentLength = Integer.parseInt(cl.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        if (contentLength < 0 || contentLength > 1024 * 1024) {
            sendJson(out, 400, errorJson("body too large"));
            return;
        }
        byte[] bodyBytes = new byte[contentLength];
        int readTotal = 0;
        while (readTotal < contentLength) {
            int r = in.read(bodyBytes, readTotal, contentLength - readTotal);
            if (r < 0) {
                break;
            }
            readTotal += r;
        }

        String path = target;
        String query = "";
        int qm = target.indexOf('?');
        if (qm >= 0) {
            path = target.substring(0, qm);
            query = target.substring(qm + 1);
        }

        Map<String, Object> params = new HashMap<>();
        if (!query.isEmpty()) {
            for (String pair : query.split("&")) {
                if (pair.isEmpty()) {
                    continue;
                }
                int eq = pair.indexOf('=');
                String k = eq >= 0 ? pair.substring(0, eq) : pair;
                String v = eq >= 0 ? pair.substring(eq + 1) : "";
                params.put(decode(k), decode(v));
            }
        }
        if (bodyBytes.length > 0) {
            String body = new String(bodyBytes, 0, readTotal, StandardCharsets.UTF_8).trim();
            if (body.startsWith("{")) {
                try {
                    JSONObject obj = new JSONObject(body);
                    Iterator<String> keys = obj.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        params.put(k, obj.get(k));
                    }
                } catch (Throwable t) {
                    sendJson(out, 400, errorJson("invalid JSON body: " + t.getMessage()));
                    return;
                }
            }
        }

        String token = headers.get("x-bridge-token");
        if (token == null) {
            token = str(params.get("token"));
        }
        if (expectedToken == null || expectedToken.length() < 16
                || !expectedToken.equals(token)) {
            sendJson(out, 403, errorJson("forbidden: missing or bad X-Bridge-Token"));
            return;
        }

        route(path, params, out);
    }

    /**
     * Shared command executor for every transport (loopback server, Tailscale
     * server, Worker poller). JSON in, JSON out.
     */
    private void route(String path, Map<String, Object> params, OutputStream out)
            throws Exception {
        try {
            if ("/health".equals(path)) {
                JSONObject r = okJson();
                r.put("app", "com.antigem.a11ybridge");
                r.put("name", APP_NAME);
                r.put("version", VERSION);
                r.put("accessibility", connected);
                r.put("foreground", instance != null);
                String current = currentPackage();
                r.put("currentPackage", current == null ? JSONObject.NULL : current);
                r.put("doomServer", doomRunning ? DOOM_PORT : 0);
                r.put("doomBind", doomBindIp == null ? "" : doomBindIp);
                r.put("doomError", doomBindError == null ? "" : doomBindError);
                r.put("relay", relayOn ? "on" : "off");
                r.put("uptimeMs", SystemClock.uptimeMillis());
                sendJson(out, 200, r);
                return;
            }
            if ("/phone_secret".equals(path)) {
                // Same privilege as the loopback token already required to get here.
                JSONObject r = okJson();
                r.put("secret", getPhoneSecret());
                r.put("url", getRelayUrl());
                r.put("relay", relayOn);
                sendJson(out, 200, r);
                return;
            }
            if ("/relay".equals(path)) {
                String on = str(params.get("on"));
                String url = str(params.get("url"));
                if (url != null && !url.isEmpty()) {
                    setRelayUrl(url);
                }
                if (on != null) {
                    setRelayEnabled("1".equals(on) || "on".equalsIgnoreCase(on)
                            || "true".equalsIgnoreCase(on));
                }
                JSONObject r = okJson();
                r.put("relay", relayOn);
                r.put("polling", relayRunning);
                r.put("url", getRelayUrl());
                r.put("lastAi", relayLastAi);
                r.put("lastCommand", relayLastCommand);
                r.put("lastError", relayLastError);
                r.put("lastAt", relayLastAt);
                r.put("secretSet", !getPhoneSecret().isEmpty());
                r.put("pendingResults", loadPendingResults().length());
                sendJson(out, 200, r);
                return;
            }
            if ("/doom_token".equals(path)) {
                // Same privilege as the loopback token already required to get here.
                JSONObject r = okJson();
                r.put("token", doomToken);
                r.put("port", DOOM_PORT);
                r.put("bind", doomBindIp);
                r.put("running", doomRunning);
                r.put("error", doomBindError);
                sendJson(out, 200, r);
                return;
            }
            if ("/doom_bind".equals(path)) {
                String ip = str(params.get("ip"));
                if (ip == null || ip.isEmpty() || "auto".equals(ip)) {
                    prefs.edit().remove("doom_bind_ip").apply();
                    stopDoomServer();
                    doomBindError = "";
                    startDoomServer();
                    JSONObject ra = okJson();
                    for (int i = 0; i < 25 && !doomRunning && doomBindError.isEmpty(); i++) {
                        Thread.sleep(100);
                    }
                    ra.put("bind", doomBindIp);
                    ra.put("running", doomRunning);
                    ra.put("port", DOOM_PORT);
                    ra.put("error", doomBindError);
                    sendJson(out, 200, ra);
                    return;
                }
                if (!allowedBindAddress(ip)) {
                    sendJson(out, 400, errorJson("refused: '" + ip + "' is not a "
                            + "loopback or Tailscale address (never public)"));
                    return;
                }
                prefs.edit().putString("doom_bind_ip", ip).apply();
                stopDoomServer();
                doomBindError = "";
                startDoomServer();
                JSONObject r = okJson();
                for (int i = 0; i < 25 && !doomRunning && doomBindError.isEmpty(); i++) {
                    Thread.sleep(100);   // bind happens on the server thread
                }
                r.put("bind", doomBindIp);
                r.put("running", doomRunning);
                r.put("port", DOOM_PORT);
                r.put("error", doomBindError);
                sendJson(out, 200, r);
                return;
            }
            if ("/screenshot".equals(path) || "/shot".equals(path)) {
                try {
                    byte[] png = takeScreenshotPng();
                    screenshotCount++;
                    sendBytes(out, 200, "image/png", png);
                } catch (Throwable t) {
                    sendJson(out, 200, errorJson("screenshot failed: " + t));
                }
                return;
            }
            if ("/ping".equals(path)) {
                JSONObject r = okJson();
                r.put("service", "capcut-a11y");
                r.put("version", VERSION);
                r.put("port", PORT);
                r.put("connected", connected);
                r.put("gestures", gestureCount);
                r.put("screenshots", screenshotCount);
                JSONObject dm = new JSONObject();
                try {
                    Rect b = getSystemService(WindowManager.class).getCurrentWindowMetrics().getBounds();
                    dm.put("width", b.width());
                    dm.put("height", b.height());
                    JSONObject inset = new JSONObject();
                    dm.put("screen", b.toShortString());
                    dm.put("w", b.width());
                    dm.put("h", b.height());
                } catch (Throwable ignored) {
                }
                r.put("display", dm);
                sendJson(out, 200, r);
                return;
            }
            if ("/get_ui_tree".equals(path) || "/tree".equals(path) || "/tree_diff".equals(path)) {
                final boolean clickableOnly = bool(params.get("clickableOnly"), false);
                final Map<String, Object> tp = new HashMap<>(params);
                if ("/tree_diff".equals(path)) {
                    tp.put("diff", true);
                }
                JSONObject r = onMain(new Callable<JSONObject>() {
                    @Override
                    public JSONObject call() {
                        return buildTree(clickableOnly, tp);
                    }
                }, 8000);
                sendJson(out, 200, r);
                return;
            }
            if ("/state".equals(path)) {
                JSONObject r = onMain(new Callable<JSONObject>() {
                    @Override
                    public JSONObject call() {
                        return buildState();
                    }
                }, 8000);
                sendJson(out, 200, r);
                return;
            }
            if ("/batch".equals(path)) {
                JSONObject r = doBatch(params);
                sendJson(out, 200, r);
                return;
            }
            if ("/crop".equals(path)) {
                JSONObject r = doCrop(params);
                sendJson(out, 200, r);
                return;
            }
            if ("/scrub".equals(path)) {
                JSONObject r = doScrub(params);
                sendJson(out, 200, r);
                return;
            }
            if ("/tap_node".equals(path)) {
                JSONObject r = doTapNode(params);
                sendJson(out, 200, r);
                return;
            }
            if ("/tap_xy".equals(path) || "/tap".equals(path)) {
                // POST /tap accepts a selector (text/viewId/desc/...) or raw x/y
                JSONObject r = hasSelector(params) ? doTapNode(params) : doTapXy(params);
                sendJson(out, 200, r);
                return;
            }
            if ("/swipe".equals(path)) {
                JSONObject r = doSwipe(params);
                sendJson(out, 200, r);
                return;
            }
            if ("/pinch".equals(path)) {
                JSONObject r = doPinch(params);
                sendJson(out, 200, r);
                return;
            }
            if ("/scroll_node".equals(path) || "/scroll".equals(path)) {
                JSONObject r = doScrollNode(params);
                sendJson(out, 200, r);
                return;
            }
            if ("/set_text".equals(path)) {
                JSONObject r = doSetText(params);
                sendJson(out, 200, r);
                return;
            }
            if ("/wait_for_node".equals(path) || "/wait_node".equals(path)) {
                JSONObject r = doWaitForNode(params);
                sendJson(out, 200, r);
                return;
            }
            if ("/back".equals(path)) {
                JSONObject r = doGlobalAction(GLOBAL_ACTION_BACK);
                sendJson(out, 200, r);
                return;
            }
            if ("/home".equals(path)) {
                JSONObject r = doGlobalAction(GLOBAL_ACTION_HOME);
                sendJson(out, 200, r);
                return;
            }
            if ("/recents".equals(path)) {
                JSONObject r = doGlobalAction(GLOBAL_ACTION_RECENTS);
                sendJson(out, 200, r);
                return;
            }
            if ("/tap_ruler_at_time".equals(path)) {
                JSONObject r = doTapRulerAtTime(params);
                sendJson(out, 200, r);
                return;
            }
            if ("/detect_dialog".equals(path)) {
                JSONObject r = doDetectDialog(params);
                sendJson(out, 200, r);
                return;
            }
            sendJson(out, 404, errorJson("unknown endpoint: " + path));
        } catch (Throwable t) {
            sendJson(out, 200, errorJson("internal error: " + t));
        }
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        int count = 0;
        while ((b = in.read()) >= 0) {
            count++;
            if (count > 65536) {
                return null;
            }
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                buf.write(b);
            }
        }
        if (b < 0 && buf.size() == 0) {
            return null;
        }
        return buf.toString("UTF-8");
    }

    private static void sendJson(OutputStream out, int code, JSONObject json) throws Exception {
        sendBytes(out, code, "application/json; charset=utf-8",
                json.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void sendBytes(OutputStream out, int code, String contentType, byte[] body) throws Exception {
        String status = code == 200 ? "OK" : code == 400 ? "Bad Request"
                : code == 403 ? "Forbidden" : code == 404 ? "Not Found" : "Error";
        String head = "HTTP/1.1 " + code + " " + status + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private static JSONObject okJson() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        return o;
    }

    private static JSONObject errorJson(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg == null ? "error" : msg);
        } catch (Throwable ignored) {
        }
        return o;
    }

    // ------------------------------------------------------------- main thread

    private <T> T onMain(Callable<T> task, long timeoutMs) throws Exception {
        FutureTask<T> ft = new FutureTask<>(task);
        mainHandler.post(ft);
        return ft.get(timeoutMs, TimeUnit.MILLISECONDS);
    }

    private AccessibilityNodeInfo activeRoot() {
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
        } catch (Throwable ignored) {
        }
        if (root != null) {
            return root;
        }
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo w : windows) {
                    if (w == null) {
                        continue;
                    }
                    if (w.isActive() || w.isFocused()) {
                        AccessibilityNodeInfo r = w.getRoot();
                        if (r != null) {
                            return r;
                        }
                    }
                }
                for (AccessibilityWindowInfo w : windows) {
                    if (w != null) {
                        AccessibilityNodeInfo r = w.getRoot();
                        if (r != null) {
                            return r;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // -------------------------------------------------------------- tree / json

    private static String sha1Short(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                sb.append(String.format(Locale.US, "%02x", d[i]));
            }
            return sb.toString();
        } catch (Throwable t) {
            return String.format(Locale.US, "%08x", s.hashCode());
        }
    }

    /** v4 item 2: UID base = sha1(className + resourceId + text). Bounds NOT included. */
    private static String uidBase(AccessibilityNodeInfo n) {
        String cls = n.getClassName() == null ? "" : n.getClassName().toString();
        String vid = safeViewId(n);
        String text = n.getText() == null ? "" : n.getText().toString();
        return sha1Short(cls + "|" + vid + "|" + text);
    }

    /** Stable UID with occurrence index for duplicates: &lt;base&gt;-&lt;occurrence&gt;. */
    private static String nextUid(AccessibilityNodeInfo n, Map<String, Integer> occ) {
        String base = uidBase(n);
        int c = occ.containsKey(base) ? occ.get(base) : 0;
        occ.put(base, c + 1);
        return base + "-" + c;
    }

    private static String safeViewId(AccessibilityNodeInfo n) {
        try {
            String v = n.getViewIdResourceName();
            return v == null ? "" : v;
        } catch (Throwable t) {
            return "";
        }
    }

    /** v4 item 1: per-node state signature for tree diff (movement/state changes). */
    private static String stateSig(AccessibilityNodeInfo n, Rect r) {
        String text = n.getText() == null ? "" : n.getText().toString();
        String desc = n.getContentDescription() == null ? "" : n.getContentDescription().toString();
        boolean checked = false;
        try {
            checked = n.isChecked();
        } catch (Throwable ignored) {
        }
        return sha1Short(text + "|" + desc + "|" + safeViewId(n) + "|"
                + r.left + "," + r.top + "," + r.right + "," + r.bottom
                + "|" + n.isClickable() + "|" + n.isEnabled() + "|" + n.isFocused()
                + "|" + checked + "|" + n.isSelected() + "|" + n.isVisibleToUser()
                + "|" + n.isEditable() + "|" + n.isScrollable());
    }

    private JSONObject buildTree(boolean clickableOnly, Map<String, Object> params) {
        AccessibilityNodeInfo root = activeRoot();
        if (root == null) {
            return errorJson("no active window root (is the target app foreground?)");
        }
        boolean wantDiff = bool(params.get("diff"), false)
                || nonEmpty(params.get("since"));
        JSONArray nodes = new JSONArray();
        LinkedHashMap<String, String> sigs = new LinkedHashMap<>();
        int[] count = new int[]{0};
        Map<String, Integer> occ = new HashMap<>();
        long start = System.currentTimeMillis();
        collect(root, "0", 0, nodes, count, clickableOnly, occ, sigs);
        try {
            String pkg = str(root.getPackageName());
            Rect rb = new Rect();
            root.getBoundsInScreen(rb);
            JSONArray rootB = boundsArray(rb);
            JSONObject r;
            synchronized (treeLock) {
                Map<String, String> prev = lastTreeSig;
                int prevSeq = treeSeq;
                treeSeq++;
                int seq = treeSeq;
                lastTreeSig = sigs;
                if (wantDiff) {
                    JSONArray added = new JSONArray();
                    JSONArray changed = new JSONArray();
                    JSONArray removed = new JSONArray();
                    int unchanged = 0;
                    for (int i = 0; i < nodes.length(); i++) {
                        JSONObject n = nodes.optJSONObject(i);
                        if (n == null) {
                            continue;
                        }
                        String uid = n.optString("uid", "");
                        String sig = sigs.get(uid);
                        if (prev == null || !prev.containsKey(uid)) {
                            added.put(n);
                        } else if (!prev.get(uid).equals(sig)) {
                            changed.put(n);
                        } else {
                            unchanged++;
                        }
                    }
                    if (prev != null) {
                        for (String oldUid : prev.keySet()) {
                            if (!sigs.containsKey(oldUid)) {
                                removed.put(oldUid);
                            }
                        }
                    }
                    r = okJson();
                    r.put("diff", true);
                    r.put("first", prev == null);
                    r.put("seq", seq);
                    r.put("sinceSeq", prevSeq);
                    r.put("package", pkg == null ? JSONObject.NULL : pkg);
                    r.put("nodeCount", nodes.length());
                    r.put("unchangedCount", unchanged);
                    r.put("addedCount", added.length());
                    r.put("changedCount", changed.length());
                    r.put("removedCount", removed.length());
                    r.put("added", added);
                    r.put("changed", changed);
                    r.put("removed", removed);
                    r.put("truncated", count[0] >= MAX_NODES);
                    r.put("ms", System.currentTimeMillis() - start);
                    r.put("rootBounds", rootB);
                    return r;
                }
                r = okJson();
                r.put("diff", false);
                r.put("seq", seq);
                r.put("sinceSeq", prevSeq);
                r.put("package", pkg == null ? JSONObject.NULL : pkg);
                r.put("nodeCount", nodes.length());
                r.put("truncated", count[0] >= MAX_NODES);
                r.put("ms", System.currentTimeMillis() - start);
                r.put("nodes", nodes);
                r.put("rootBounds", rootB);
                return r;
            }
        } catch (Throwable t) {
            return errorJson("tree build failed: " + t);
        }
    }

    private void collect(AccessibilityNodeInfo n, String id, int depth, JSONArray out,
                         int[] count, boolean clickableOnly, Map<String, Integer> occ,
                         Map<String, String> sigs) {
        if (n == null || depth > MAX_DEPTH || count[0] >= MAX_NODES) {
            return;
        }
        // Occurrence is counted across ALL nodes (independent of clickableOnly) so
        // a UID from a filtered tree still resolves against the full tree.
        String uid = nextUid(n, occ);
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        if (!clickableOnly || n.isClickable() || n.isLongClickable() || n.isEditable()) {
            count[0]++;
            JSONObject o = nodeJson(n, id, depth, uid, r);
            if (o != null) {
                out.put(o);
                sigs.put(uid, stateSig(n, r));
            }
        }
        int cc = n.getChildCount();
        for (int i = 0; i < cc; i++) {
            if (count[0] >= MAX_NODES) {
                return;
            }
            AccessibilityNodeInfo c = null;
            try {
                c = n.getChild(i);
            } catch (Throwable ignored) {
            }
            if (c != null) {
                collect(c, id + "." + i, depth + 1, out, count, clickableOnly, occ, sigs);
            }
        }
    }

    private JSONObject nodeJson(AccessibilityNodeInfo n, String id, int depth, String uid, Rect r) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("uid", uid);
            CharSequence t = n.getText();
            o.put("text", t == null ? "" : t.toString());
            CharSequence d = n.getContentDescription();
            o.put("desc", d == null ? "" : d.toString());
            String vid = null;
            try {
                vid = n.getViewIdResourceName();
            } catch (Throwable ignored) {
            }
            if (vid != null) {
                o.put("viewId", vid);
            }
            CharSequence cls = n.getClassName();
            o.put("cls", cls == null ? "" : simpleName(cls.toString()));
            o.put("pkg", n.getPackageName() == null ? "" : n.getPackageName().toString());
            o.put("bounds", boundsArray(r));
            JSONArray c = new JSONArray();
            c.put((r.left + r.right) / 2);
            c.put((r.top + r.bottom) / 2);
            o.put("center", c);
            o.put("clickable", n.isClickable());
            o.put("longClickable", n.isLongClickable());
            o.put("scrollable", n.isScrollable());
            o.put("editable", n.isEditable());
            o.put("focusable", n.isFocusable());
            o.put("focused", n.isFocused());
            o.put("enabled", n.isEnabled());
            o.put("visible", n.isVisibleToUser());
            o.put("checked", n.isChecked());
            o.put("selected", n.isSelected());
            o.put("depth", depth);
            o.put("childCount", n.getChildCount());
            return o;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Compute the tree UID of a node reached by its positional path. */
    private String uidForPath(AccessibilityNodeInfo root, String path) {
        if (root == null || path == null) {
            return "";
        }
        Map<String, Integer> occ = new HashMap<>();
        String u = uidForPathRec(root, "0", 0, path, occ);
        return u == null ? "" : u;
    }

    private String uidForPathRec(AccessibilityNodeInfo n, String id, int depth, String path,
                                 Map<String, Integer> occ) {
        if (n == null || depth > MAX_DEPTH) {
            return null;
        }
        String uid = nextUid(n, occ);
        if (id.equals(path)) {
            return uid;
        }
        int cc = n.getChildCount();
        for (int i = 0; i < cc; i++) {
            AccessibilityNodeInfo c = null;
            try {
                c = n.getChild(i);
            } catch (Throwable ignored) {
            }
            if (c != null) {
                String u = uidForPathRec(c, id + "." + i, depth + 1, path, occ);
                if (u != null) {
                    return u;
                }
            }
        }
        return null;
    }

    // ---- v4 item 9: compact state report ----------------------------------

    private JSONObject buildState() {
        AccessibilityNodeInfo root = activeRoot();
        if (root == null) {
            return errorJson("no active window root (is the target app foreground?)");
        }
        try {
            JSONArray toggles = new JSONArray();
            JSONObject selected = new JSONObject();
            Map<String, Integer> occ = new HashMap<>();
            int[] counts = new int[]{0};
            stateWalk(root, 0, occ, toggles, selected, counts);
            JSONObject r = okJson();
            r.put("package", root.getPackageName() == null ? "" : root.getPackageName().toString());
            String cur = currentPackage();
            r.put("app", cur == null ? "" : cur);
            r.put("nodeCount", counts[0]);
            r.put("selected", selected.has("uid") ? selected : JSONObject.NULL);
            r.put("toggles", toggles);
            r.put("seq", treeSeq);
            return r;
        } catch (Throwable t) {
            return errorJson("state failed: " + t);
        }
    }

    private void stateWalk(AccessibilityNodeInfo n, int depth, Map<String, Integer> occ,
                           JSONArray toggles, JSONObject selected, int[] counts) throws Exception {
        if (n == null || depth > MAX_DEPTH || counts[0] >= MAX_NODES) {
            return;
        }
        counts[0]++;
        String uid = nextUid(n, occ);
        boolean isFocus = false;
        boolean isChecked = false;
        boolean isCheckable = false;
        try {
            isFocus = n.isFocused();
            isChecked = n.isChecked();
            isCheckable = n.isCheckable();
        } catch (Throwable ignored) {
        }
        String cls = n.getClassName() == null ? "" : simpleName(n.getClassName().toString());
        boolean toggleCls = cls.contains("Switch") || cls.contains("CheckBox")
                || cls.contains("ToggleButton") || cls.contains("RadioButton")
                || cls.contains("CheckedTextView");
        if (isFocus && !selected.has("uid")) {
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            selected.put("uid", uid);
            selected.put("text", n.getText() == null ? "" : n.getText().toString());
            selected.put("viewId", safeViewId(n));
            selected.put("cls", cls);
            selected.put("bounds", boundsArray(r));
            selected.put("editable", n.isEditable());
            selected.put("checked", isChecked);
        }
        if ((toggleCls || isCheckable || isChecked) && toggles.length() < 40) {
            JSONObject t = new JSONObject();
            t.put("uid", uid);
            t.put("text", n.getText() == null ? "" : n.getText().toString());
            t.put("viewId", safeViewId(n));
            t.put("cls", cls);
            t.put("checked", isChecked);
            t.put("enabled", n.isEnabled());
            t.put("clickable", n.isClickable());
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            t.put("bounds", boundsArray(r));
            toggles.put(t);
        }
        int cc = n.getChildCount();
        for (int i = 0; i < cc; i++) {
            if (counts[0] >= MAX_NODES) {
                return;
            }
            AccessibilityNodeInfo c = null;
            try {
                c = n.getChild(i);
            } catch (Throwable ignored) {
            }
            if (c != null) {
                stateWalk(c, depth + 1, occ, toggles, selected, counts);
            }
        }
    }

    // ---- v4 item 4: crash snapshot (current package + top 3 node hints) ----

    private JSONObject crashSnapshot() {
        try {
            return onMain(new Callable<JSONObject>() {
                @Override
                public JSONObject call() {
                    return crashSnapshotMain();
                }
            }, 3000);
        } catch (Throwable t) {
            JSONObject s = new JSONObject();
            try {
                s.put("package", currentPackage());
                s.put("hints", new JSONArray());
                s.put("error", "snapshot timeout");
            } catch (Throwable ignored) {
            }
            return s;
        }
    }

    private JSONObject crashSnapshotMain() {
        JSONObject s = new JSONObject();
        try {
            AccessibilityNodeInfo root = activeRoot();
            String pkg = root != null && root.getPackageName() != null
                    ? root.getPackageName().toString() : currentPackage();
            s.put("package", pkg == null ? JSONObject.NULL : pkg);
            JSONArray hints = new JSONArray();
            if (root != null) {
                ArrayList<JSONObject> cand = new ArrayList<>();
                hintWalk(root, 0, new HashMap<String, Integer>(), cand);
                for (int i = 0; i < cand.size() && hints.length() < 3; i++) {
                    hints.put(cand.get(i));
                }
            }
            s.put("hints", hints);
            s.put("ts", System.currentTimeMillis());
            s.put("seq", treeSeq);
        } catch (Throwable t) {
            try {
                s.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return s;
    }

    private void hintWalk(AccessibilityNodeInfo n, int depth, Map<String, Integer> occ,
                          ArrayList<JSONObject> out) {
        if (n == null || depth > MAX_DEPTH || out.size() >= 40) {
            return;
        }
        String uid = nextUid(n, occ);
        String text = n.getText() == null ? "" : n.getText().toString();
        String desc = n.getContentDescription() == null ? "" : n.getContentDescription().toString();
        String vid = safeViewId(n);
        boolean visible = n.isVisibleToUser();
        if (visible && (!text.isEmpty() || !desc.isEmpty() || !vid.isEmpty())) {
            try {
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                JSONObject h = new JSONObject();
                h.put("uid", uid);
                if (!text.isEmpty()) h.put("text", text);
                if (!desc.isEmpty()) h.put("desc", desc);
                if (!vid.isEmpty()) h.put("viewId", vid);
                h.put("cls", n.getClassName() == null ? "" : simpleName(n.getClassName().toString()));
                h.put("bounds", boundsArray(r));
                h.put("clickable", n.isClickable());
                // Prefer clickable/text nodes first in the list.
                if (n.isClickable() || !text.isEmpty()) {
                    out.add(0, h);
                } else {
                    out.add(h);
                }
            } catch (Throwable ignored) {
            }
        }
        int cc = n.getChildCount();
        for (int i = 0; i < cc; i++) {
            if (out.size() >= 40) {
                return;
            }
            AccessibilityNodeInfo c = null;
            try {
                c = n.getChild(i);
            } catch (Throwable ignored) {
            }
            if (c != null) {
                hintWalk(c, depth + 1, occ, out);
            }
        }
    }

    /** Fingerprint of the visible tree, used to verify a coordinate tap changed the screen. */
    private String treeFingerprint() {
        try {
            return onMain(new Callable<String>() {
                @Override
                public String call() {
                    try {
                        AccessibilityNodeInfo root = activeRoot();
                        if (root == null) {
                            return "noroot";
                        }
                        StringBuilder sb = new StringBuilder();
                        sb.append(root.getPackageName()).append('|');
                        fpWalk(root, 0, sb, new int[]{0});
                        return sha1Short(sb.toString());
                    } catch (Throwable t) {
                        return "err:" + t;
                    }
                }
            }, 4000);
        } catch (Throwable t) {
            return "err";
        }
    }

    private void fpWalk(AccessibilityNodeInfo n, int depth, StringBuilder sb, int[] c) {
        if (n == null || depth > MAX_DEPTH || c[0] >= 400) {
            return;
        }
        c[0]++;
        sb.append(n.getText()).append(',').append(n.getContentDescription()).append(',');
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        sb.append(r.left).append(',').append(r.top).append(',').append(r.right).append(',').append(r.bottom).append(';');
        int cc = n.getChildCount();
        for (int i = 0; i < cc; i++) {
            AccessibilityNodeInfo ch = null;
            try {
                ch = n.getChild(i);
            } catch (Throwable ignored) {
            }
            if (ch != null) {
                fpWalk(ch, depth + 1, sb, c);
            }
        }
    }

    private static String simpleName(String full) {
        int dot = full.lastIndexOf('.');
        return dot >= 0 ? full.substring(dot + 1) : full;
    }

    // --------------------------------------------------------------- selectors

    private static boolean hasSelector(Map<String, Object> p) {
        return nonEmpty(p.get("uid")) || nonEmpty(p.get("id")) || nonEmpty(p.get("text"))
                || nonEmpty(p.get("textContains"))
                || nonEmpty(p.get("viewId")) || nonEmpty(p.get("desc")) || nonEmpty(p.get("descContains"))
                || nonEmpty(p.get("className")) || nonEmpty(p.get("package"))
                || p.containsKey("clickable") || p.containsKey("scrollable") || p.containsKey("editable");
    }

    private static boolean nonEmpty(Object o) {
        return o != null && !(o instanceof String && ((String) o).isEmpty());
    }

    private static final class Found {
        AccessibilityNodeInfo node;
        String path;
    }

    private Found resolveNode(AccessibilityNodeInfo root, Map<String, Object> p) {
        if (root == null) {
            return null;
        }
        String uid = str(p.get("uid"));
        if (uid != null && !uid.isEmpty()) {
            return findByUid(root, uid);
        }
        String id = str(p.get("id"));
        if (id != null && !id.isEmpty()) {
            Found f = new Found();
            f.path = id;
            f.node = findByPath(root, id);
            return f.node != null ? f : null;
        }
        if (!hasSelector(p)) {
            return null;
        }
        int wantIndex = intVal(p.get("index"), 0);
        int[] seen = new int[]{0};
        return findFirst(root, "0", 0, p, wantIndex, seen);
    }

    /** v4 item 2: resolve a node by its stable UID. */
    private Found findByUid(AccessibilityNodeInfo root, String wantUid) {
        return findByUidRec(root, "0", 0, wantUid, new HashMap<String, Integer>());
    }

    private Found findByUidRec(AccessibilityNodeInfo n, String id, int depth, String wantUid,
                               Map<String, Integer> occ) {
        if (n == null || depth > MAX_DEPTH) {
            return null;
        }
        String uid = nextUid(n, occ);
        if (wantUid.equals(uid)) {
            Found f = new Found();
            f.node = n;
            f.path = id;
            return f;
        }
        int cc = n.getChildCount();
        for (int i = 0; i < cc; i++) {
            AccessibilityNodeInfo c = null;
            try {
                c = n.getChild(i);
            } catch (Throwable ignored) {
            }
            if (c != null) {
                Found f = findByUidRec(c, id + "." + i, depth + 1, wantUid, occ);
                if (f != null) {
                    return f;
                }
            }
        }
        return null;
    }

    private AccessibilityNodeInfo findByPath(AccessibilityNodeInfo root, String path) {
        String[] parts = path.split("\\.");
        AccessibilityNodeInfo cur = root;
        for (int i = 1; i < parts.length && cur != null; i++) {
            int idx;
            try {
                idx = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                return null;
            }
            if (idx < 0 || idx >= cur.getChildCount()) {
                return null;
            }
            cur = cur.getChild(idx);
        }
        return cur;
    }

    private Found findFirst(AccessibilityNodeInfo n, String id, int depth,
                            Map<String, Object> p, int wantIndex, int[] seen) {
        if (n == null || depth > MAX_DEPTH) {
            return null;
        }
        if (matches(n, p)) {
            if (seen[0] == wantIndex) {
                Found f = new Found();
                f.node = n;
                f.path = id;
                return f;
            }
            seen[0]++;
        }
        int cc = n.getChildCount();
        for (int i = 0; i < cc; i++) {
            AccessibilityNodeInfo c = null;
            try {
                c = n.getChild(i);
            } catch (Throwable ignored) {
            }
            if (c == null) {
                continue;
            }
            // Do not descend past a match when taking the nth index beyond it; still safe to recurse.
            Found f = findFirst(c, id + "." + i, depth + 1, p, wantIndex, seen);
            if (f != null) {
                return f;
            }
        }
        return null;
    }

    private boolean matches(AccessibilityNodeInfo n, Map<String, Object> p) {
        String text = str(p.get("text"));
        if (text != null && !text.isEmpty()) {
            String nt = n.getText() == null ? "" : n.getText().toString();
            if (!nt.equals(text)) {
                return false;
            }
        }
        String tc = str(p.get("textContains"));
        if (tc != null && !tc.isEmpty()) {
            String nt = (n.getText() == null ? "" : n.getText().toString())
                    + " " + (n.getContentDescription() == null ? "" : n.getContentDescription().toString());
            if (!nt.toLowerCase(Locale.ROOT).contains(tc.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        String vid = str(p.get("viewId"));
        if (vid != null && !vid.isEmpty()) {
            String nvid = null;
            try {
                nvid = n.getViewIdResourceName();
            } catch (Throwable ignored) {
            }
            if (nvid == null) {
                return false;
            }
            boolean match = nvid.equals(vid) || nvid.endsWith(":id/" + vid);
            if (!match) {
                return false;
            }
        }
        String desc = str(p.get("desc"));
        if (desc != null && !desc.isEmpty()) {
            String nd = n.getContentDescription() == null ? "" : n.getContentDescription().toString();
            if (!nd.equals(desc)) {
                return false;
            }
        }
        String dc = str(p.get("descContains"));
        if (dc != null && !dc.isEmpty()) {
            String nd = (n.getContentDescription() == null ? "" : n.getContentDescription().toString())
                    + " " + (n.getText() == null ? "" : n.getText().toString());
            if (!nd.toLowerCase(Locale.ROOT).contains(dc.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        String cls = str(p.get("className"));
        if (cls != null && !cls.isEmpty()) {
            String nc = n.getClassName() == null ? "" : n.getClassName().toString();
            if (!(nc.equals(cls) || simpleName(nc).equals(cls))) {
                return false;
            }
        }
        String pkg = str(p.get("package"));
        if (pkg != null && !pkg.isEmpty()) {
            if (n.getPackageName() == null || !pkg.equals(n.getPackageName().toString())) {
                return false;
            }
        }
        if (p.containsKey("clickable") && bool(p.get("clickable"), false) && !n.isClickable()) {
            return false;
        }
        if (p.containsKey("scrollable") && bool(p.get("scrollable"), false) && !n.isScrollable()) {
            return false;
        }
        if (p.containsKey("editable") && bool(p.get("editable"), false) && !n.isEditable()) {
            return false;
        }
        if (p.containsKey("focused") && bool(p.get("focused"), false) && !n.isFocused()) {
            return false;
        }
        if (p.containsKey("checked") && n.isChecked() != bool(p.get("checked"), false)) {
            return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ actions

    private JSONObject doTapNode(final Map<String, Object> params) throws Exception {
        final boolean preferGesture = bool(params.get("preferGesture"), false);
        JSONObject r = onMain(new Callable<JSONObject>() {
            @Override
            public JSONObject call() {
                try {
                    AccessibilityNodeInfo root = activeRoot();
                    if (root == null) {
                        return errorJson("no active window root");
                    }
                    Found f = resolveNode(root, params);
                    if (f == null || f.node == null) {
                        return errorJson("node not found (run /tree for valid selectors/ids)");
                    }
                    Rect bounds = new Rect();
                    f.node.getBoundsInScreen(bounds);
                    JSONObject res = okJson();
                    res.put("path", f.path);
                    res.put("uid", uidForPath(root, f.path));
                    res.put("bounds", boundsArray(bounds));
                    res.put("text", f.node.getText() == null ? "" : f.node.getText().toString());
                    res.put("viewId", f.node.getViewIdResourceName() == null ? "" : f.node.getViewIdResourceName());
                    int cx = (bounds.left + bounds.right) / 2;
                    int cy = (bounds.top + bounds.bottom) / 2;
                    res.put("x", cx);
                    res.put("y", cy);
                    if (!preferGesture) {
                        AccessibilityNodeInfo cur = f.node;
                        int level = 0;
                        while (cur != null) {
                            if (cur.isClickable()) {
                                boolean clicked = false;
                                try {
                                    clicked = cur.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                                } catch (Throwable ignored) {
                                }
                                if (clicked) {
                                    res.put("method", "action_click");
                                    res.put("clickedLevel", level);
                                    return res;
                                }
                            }
                            AccessibilityNodeInfo parent = null;
                            try {
                                parent = cur.getParent();
                            } catch (Throwable ignored) {
                            }
                            if (parent == null || parent == cur) {
                                break;
                            }
                            cur = parent;
                            level++;
                        }
                    }
                    res.put("method", "gesture_pending");
                    res.put("needsGesture", true);
                    return res;
                } catch (Throwable t) {
                    return errorJson("tap_node failed: " + t);
                }
            }
        }, 8000);

        if (r.optBoolean("needsGesture", false)) {
            r.remove("needsGesture");
            boolean done = runGesture(tapGesture(r.getDouble("x"), r.getDouble("y")), 4000);
            if (!done) {
                return errorJson("tap gesture cancelled or timed out at " + r.opt("x") + "," + r.opt("y"));
            }
            r.put("method", "gesture_tap");
        }
        if (hasExpectation(params)) {
            applyTapVerification(r, params);
        }
        return r;
    }

    // ---- v4 item 8: verification in tap -----------------------------------

    private static boolean hasExpectation(Map<String, Object> p) {
        if (p.get("expect") != null && nonEmpty(p.get("expect"))) {
            return true;
        }
        if (p.get("expectGone") != null) {
            return true;
        }
        for (String k : p.keySet()) {
            if (k.startsWith("expect") && nonEmpty(p.get(k))) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Object> expectParams(Map<String, Object> p) {
        Map<String, Object> e = new HashMap<>();
        Object ex = p.get("expect");
        if (ex instanceof JSONObject) {
            JSONObject o = (JSONObject) ex;
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                e.put(k, o.opt(k));
            }
        } else if (ex instanceof String && ((String) ex).trim().startsWith("{")) {
            try {
                JSONObject o = new JSONObject((String) ex);
                Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    e.put(k, o.opt(k));
                }
            } catch (Throwable ignored) {
            }
        }
        if (p.get("expectText") != null) {
            e.put("text", p.get("expectText"));
        }
        if (p.get("expectViewId") != null) {
            e.put("viewId", p.get("expectViewId"));
        }
        if (p.get("expectUid") != null) {
            e.put("uid", p.get("expectUid"));
        }
        if (p.get("expectDesc") != null) {
            e.put("desc", p.get("expectDesc"));
        }
        if (p.get("expectTextContains") != null) {
            e.put("textContains", p.get("expectTextContains"));
        }
        if (p.get("expectClass") != null) {
            e.put("className", p.get("expectClass"));
        }
        if (p.get("expectClassName") != null) {
            e.put("className", p.get("expectClassName"));
        }
        if (p.get("expectChecked") != null) {
            e.put("checked", p.get("expectChecked"));
        }
        if (p.get("expectGone") != null) {
            e.put("gone", p.get("expectGone"));
        }
        return e;
    }

    /**
     * Poll the tree until the expected node/state appears (or is gone).
     * On failure returns at once with verified=false and a crash snapshot -
     * never loops past verifyTimeout.
     */
    private void applyTapVerification(JSONObject res, Map<String, Object> params) throws Exception {
        Map<String, Object> e = expectParams(params);
        final boolean gone = bool(e.get("gone"), false);
        e.remove("gone");
        if (!gone && !hasSelector(e)) {
            res.put("verified", false);
            res.put("error", "expect needs a selector (text/viewId/uid/desc/...)");
            return;
        }
        long timeout = (long) doubleParam(params, "verifyTimeout",
                doubleParam(params, "verifyTimeoutMs", DEFAULT_VERIFY_TIMEOUT_MS));
        if (timeout < 100) {
            timeout = 100;
        }
        if (timeout > 10000) {
            timeout = 10000;
        }
        long start = System.currentTimeMillis();
        boolean verified = false;
        while (true) {
            final Map<String, Object> ep = new HashMap<>(e);
            JSONObject check = onMain(new Callable<JSONObject>() {
                @Override
                public JSONObject call() {
                    try {
                        AccessibilityNodeInfo root = activeRoot();
                        if (root == null) {
                            return errorJson("no active window root");
                        }
                        Found f = resolveNode(root, ep);
                        if (gone) {
                            JSONObject o = okJson();
                            o.put("matched", f == null);
                            return o;
                        }
                        if (f == null) {
                            return errorJson("not found");
                        }
                        Rect b = new Rect();
                        f.node.getBoundsInScreen(b);
                        JSONObject o = okJson();
                        o.put("matched", true);
                        o.put("uid", uidForPath(root, f.path));
                        o.put("bounds", boundsArray(b));
                        return o;
                    } catch (Throwable t) {
                        return errorJson("verify: " + t);
                    }
                }
            }, 4000);
            if (check.optBoolean("matched", false)) {
                verified = true;
                if (check.has("uid")) {
                    res.put("matchedUid", check.optString("uid", ""));
                }
                if (check.has("bounds")) {
                    res.put("matchedBounds", check.opt("bounds"));
                }
                break;
            }
            if (System.currentTimeMillis() - start >= timeout) {
                break;
            }
            Thread.sleep(150);
        }
        long waited = System.currentTimeMillis() - start;
        res.put("verified", verified);
        res.put("verifyWaitedMs", waited);
        try {
            res.put("expect", new JSONObject(e).toString());
        } catch (Throwable ignored) {
        }
        if (!verified) {
            res.put("ok", false);
            res.put("error", "verify failed: expected " + (gone ? "node gone" : "node")
                    + " not satisfied after " + waited + " ms");
            res.put("snapshot", crashSnapshot());
        }
    }

    private JSONObject doTapXy(Map<String, Object> params) throws Exception {
        double x = doubleParam(params, "x", Double.NaN);
        double y = doubleParam(params, "y", Double.NaN);
        if (Double.isNaN(x) || Double.isNaN(y)) {
            Object arr = params.get("point");
            if (arr instanceof JSONArray && ((JSONArray) arr).length() >= 2) {
                x = ((JSONArray) arr).optDouble(0);
                y = ((JSONArray) arr).optDouble(1);
            }
        }
        if (Double.isNaN(x) || Double.isNaN(y)) {
            return errorJson("x and y are required");
        }
        long dur = (long) doubleParam(params, "duration", 60);
        if (dur < 1) {
            dur = 1;
        }
        if (dur > 2000) {
            dur = 2000;
        }
        boolean expect = hasExpectation(params);
        // v4 item 6: coordinate fallback - record the tree before the tap so the
        // result can be verified via the tree afterwards (no screenshot).
        String before = expect ? "" : treeFingerprint();
        Path path = new Path();
        path.moveTo((float) x, (float) y);
        path.lineTo((float) x + 1f, (float) y + 1f);
        boolean done = runGesture(new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, dur)).build(), dur + 4000);
        if (!done) {
            return errorJson("tap gesture cancelled or timed out");
        }
        JSONObject r = okJson();
        r.put("method", "gesture_tap");
        r.put("x", x);
        r.put("y", y);
        r.put("durationMs", dur);
        if (expect) {
            applyTapVerification(r, params);
            r.put("verify", "expect");
        } else {
            long vTimeout = (long) doubleParam(params, "verifyTimeout", 800);
            if (vTimeout < 100) {
                vTimeout = 100;
            }
            if (vTimeout > 10000) {
                vTimeout = 10000;
            }
            long vStart = System.currentTimeMillis();
            boolean changed = false;
            while (true) {
                changed = !before.equals(treeFingerprint());
                if (changed || System.currentTimeMillis() - vStart >= vTimeout) {
                    break;
                }
                Thread.sleep(150);
            }
            r.put("verified", changed);
            r.put("verify", "tree_changed");
            r.put("verifyWaitedMs", System.currentTimeMillis() - vStart);
        }
        return r;
    }

    private JSONObject doSwipe(Map<String, Object> params) throws Exception {
        List<double[]> pts = new ArrayList<>();
        Object startObj = params.get("start");
        Object endObj = params.get("end");
        double x1, y1, x2, y2;
        if (params.get("x1") != null && params.get("y1") != null
                && params.get("x2") != null && params.get("y2") != null) {
            x1 = doubleParam(params, "x1", 0);
            y1 = doubleParam(params, "y1", 0);
            x2 = doubleParam(params, "x2", 0);
            y2 = doubleParam(params, "y2", 0);
        } else {
            double[] s = point(startObj);
            double[] e = point(endObj);
            if (s == null || e == null) {
                return errorJson("swipe needs x1,y1,x2,y2 or start:[x,y], end:[x,y]");
            }
            x1 = s[0];
            y1 = s[1];
            x2 = e[0];
            y2 = e[1];
        }
        pts.add(new double[]{x1, y1});
        Object mid = params.containsKey("points") ? params.get("points") : params.get("path");
        if (mid != null) {
            List<double[]> parsed = parsePoints(mid);
            if (parsed == null) {
                return errorJson("points must be [[x,y],...] or 'x,y;x,y'");
            }
            pts.addAll(parsed);
        }
        pts.add(new double[]{x2, y2});
        // v4 item 5: optional interpolation for smoother, more precise drags.
        int interp = intVal(params.get("steps"), 0);
        if (interp > 1) {
            List<double[]> dense = new ArrayList<>();
            for (int i = 0; i < pts.size() - 1; i++) {
                double[] a = pts.get(i);
                double[] b = pts.get(i + 1);
                for (int j = 0; j < interp; j++) {
                    double f = (double) j / interp;
                    dense.add(new double[]{a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f});
                }
            }
            dense.add(pts.get(pts.size() - 1));
            pts = dense;
        }

        long duration = (long) doubleParam(params, "duration",
                doubleParam(params, "durationMs", 600));
        if (duration < 1) {
            duration = 1;
        }
        if (duration > MAX_DURATION_MS) {
            return errorJson("duration max " + MAX_DURATION_MS + " ms; chain multiple swipes for longer drags");
        }
        Path path = new Path();
        path.moveTo((float) pts.get(0)[0], (float) pts.get(0)[1]);
        for (int i = 1; i < pts.size(); i++) {
            path.lineTo((float) pts.get(i)[0], (float) pts.get(i)[1]);
        }
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, duration))
                .build();
        boolean done = runGesture(g, duration + 5000);
        if (!done) {
            return errorJson("swipe gesture cancelled or timed out");
        }
        JSONObject r = okJson();
        r.put("method", "gesture_swipe");
        r.put("durationMs", duration);
        r.put("points", pts.size());
        return r;
    }

    private JSONObject doPinch(Map<String, Object> params) throws Exception {
        double cx = doubleParam(params, "cx", Double.NaN);
        double cy = doubleParam(params, "cy", Double.NaN);
        if (Double.isNaN(cx) || Double.isNaN(cy)) {
            return errorJson("cx and cy are required");
        }
        double startSpan = doubleParam(params, "startSpan", 200);
        double endSpan = doubleParam(params, "endSpan", 600);
        long duration = (long) doubleParam(params, "duration",
                doubleParam(params, "durationMs", 400));
        if (duration < 1 || duration > MAX_DURATION_MS) {
            return errorJson("duration must be 1.." + MAX_DURATION_MS + " ms");
        }
        boolean horizontal = "horizontal".equalsIgnoreCase(str(params.get("axis")));
        Path p1 = new Path();
        Path p2 = new Path();
        float a1x = (float) (cx + (horizontal ? -startSpan / 2 : 0));
        float a1y = (float) (cy + (horizontal ? 0 : -startSpan / 2));
        float a2x = (float) (cx + (horizontal ? -endSpan / 2 : 0));
        float a2y = (float) (cy + (horizontal ? 0 : -endSpan / 2));
        float b1x = (float) (cx + (horizontal ? startSpan / 2 : 0));
        float b1y = (float) (cy + (horizontal ? 0 : startSpan / 2));
        float b2x = (float) (cx + (horizontal ? endSpan / 2 : 0));
        float b2y = (float) (cy + (horizontal ? 0 : endSpan / 2));
        p1.moveTo(a1x, a1y);
        p1.lineTo(a2x, a2y);
        p2.moveTo(b1x, b1y);
        p2.lineTo(b2x, b2y);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p1, 0, duration))
                .addStroke(new GestureDescription.StrokeDescription(p2, 0, duration))
                .build();
        boolean done = runGesture(g, duration + 5000);
        if (!done) {
            return errorJson("pinch gesture cancelled or timed out");
        }
        JSONObject r = okJson();
        r.put("method", "gesture_pinch");
        r.put("startSpan", startSpan);
        r.put("endSpan", endSpan);
        r.put("durationMs", duration);
        return r;
    }

    private JSONObject doScrollNode(final Map<String, Object> params) throws Exception {
        final String direction = str(params.get("direction"));
        final String dir = direction == null ? "forward" : direction.toLowerCase(Locale.ROOT);
        if (!dir.equals("forward") && !dir.equals("backward")) {
            return errorJson("direction must be forward or backward");
        }
        final boolean forceDrag = bool(params.get("drag"), false);
        final String axis = str(params.get("axis")) == null ? "vertical" : str(params.get("axis")).toLowerCase(Locale.ROOT);
        final boolean explicitSelector = hasSelector(params);

        JSONObject prep = onMain(new Callable<JSONObject>() {
            @Override
            public JSONObject call() {
                try {
                    AccessibilityNodeInfo root = activeRoot();
                    if (root == null) {
                        return errorJson("no active window root");
                    }
                    Found f = null;
                    if (explicitSelector) {
                        f = resolveNode(root, params);
                        if (f == null) {
                            return errorJson("node not found");
                        }
                    } else {
                        f = findFirst(root, "0", 0, new HashMap<String, Object>() {{
                            put("scrollable", true);
                        }}, 0, new int[]{0});
                    }
                    Rect bounds;
                    String path = "screen";
                    AccessibilityNodeInfo node = f == null ? null : f.node;
                    if (node != null) {
                        bounds = new Rect();
                        node.getBoundsInScreen(bounds);
                        path = f.path;
                    } else {
                        bounds = getSystemService(WindowManager.class).getCurrentWindowMetrics().getBounds();
                    }
                    JSONObject res = okJson();
                    res.put("path", path);
                    res.put("bounds", boundsArray(bounds));
                    if (node != null && node.isScrollable() && !forceDrag) {
                        int action = dir.equals("forward")
                                ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                                : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
                        boolean done = false;
                        try {
                            done = node.performAction(action);
                        } catch (Throwable ignored) {
                        }
                        if (done) {
                            res.put("method", "node_scroll_action");
                            res.put("direction", dir);
                            return res;
                        }
                    }
                    res.put("method", "gesture_drag_pending");
                    return res;
                } catch (Throwable t) {
                    return errorJson("scroll_node failed: " + t);
                }
            }
        }, 8000);

        if (!prep.optBoolean("ok", false)) {
            return prep;
        }
        if (!"gesture_drag_pending".equals(prep.optString("method", ""))) {
            return prep;
        }
        JSONArray b = prep.getJSONArray("bounds");
        double left = b.getDouble(0), top = b.getDouble(1), right = b.getDouble(2), bottom = b.getDouble(3);
        double w = right - left, h = bottom - top;
        double x1, y1, x2, y2;
        if ("horizontal".equals(axis)) {
            double cy = (top + bottom) / 2;
            double lo = left + w * 0.25, hi = left + w * 0.75;
            if (dir.equals("forward")) { // finger moves right-to-left -> content advances
                x1 = hi; x2 = lo;
            } else {
                x1 = lo; x2 = hi;
            }
            y1 = cy; y2 = cy;
        } else {
            double cx = (left + right) / 2;
            double lo = top + h * 0.25, hi = top + h * 0.75;
            if (dir.equals("forward")) { // finger moves up -> content scrolls down
                y1 = hi; y2 = lo;
            } else {
                y1 = lo; y2 = hi;
            }
            x1 = cx; x2 = cx;
        }
        long duration = (long) doubleParam(params, "duration", 450);
        if (duration < 1 || duration > MAX_DURATION_MS) {
            return errorJson("duration must be 1.." + MAX_DURATION_MS + " ms");
        }
        Path path = new Path();
        path.moveTo((float) x1, (float) y1);
        path.lineTo((float) x2, (float) y2);
        boolean done = runGesture(new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, duration)).build(),
                duration + 5000);
        if (!done) {
            return errorJson("scroll drag gesture cancelled or timed out");
        }
        JSONObject r = okJson();
        r.put("method", "gesture_drag_fallback");
        r.put("path", prep.optString("path"));
        r.put("direction", dir);
        r.put("axis", axis);
        r.put("from", new JSONArray().put(x1).put(y1));
        r.put("to", new JSONArray().put(x2).put(y2));
        r.put("durationMs", duration);
        return r;
    }

    private JSONObject doSetText(final Map<String, Object> params) throws Exception {
        final String text = str(params.get("text"));
        if (text == null) {
            return errorJson("text is required");
        }
        final boolean usePaste = bool(params.get("paste"), false);
        return onMain(new Callable<JSONObject>() {
            @Override
            public JSONObject call() {
                try {
                    AccessibilityNodeInfo root = activeRoot();
                    AccessibilityNodeInfo target = null;
                    if (hasSelector(params) && root != null) {
                        Found f = resolveNode(root, params);
                        if (f != null) {
                            target = f.node;
                        }
                    }
                    if (target == null && root != null) {
                        try {
                            target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                        } catch (Throwable ignored) {
                        }
                    }
                    if (target == null && root != null) {
                        target = findEditable(root, true, 0);
                        if (target == null) {
                            target = findEditable(root, false, 0);
                        }
                    }
                    if (target == null) {
                        return errorJson("no focused/editable field found");
                    }
                    String before = target.getText() == null ? "" : target.getText().toString();
                    boolean focused = target.isFocused();
                    if (!focused) {
                        try {
                            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                        } catch (Throwable ignored) {
                        }
                    }
                    boolean ok = false;
                    String method = "set_text";
                    if (!usePaste) {
                        Bundle args = new Bundle();
                        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
                        try {
                            ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
                        } catch (Throwable ignored) {
                        }
                    }
                    if (!ok) {
                        method = "paste";
                        try {
                            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                            cm.setPrimaryClip(ClipData.newPlainText("a11y", text));
                            ok = target.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                        } catch (Throwable ignored) {
                        }
                    }
                    if (!ok) {
                        return errorJson("set_text failed (node not editable or rejected ACTION_SET_TEXT/ACTION_PASTE)");
                    }
                    JSONObject r = okJson();
                    r.put("method", method);
                    r.put("before", before);
                    r.put("text", text);
                    return r;
                } catch (Throwable t) {
                    return errorJson("set_text failed: " + t);
                }
            }
        }, 8000);
    }

    private AccessibilityNodeInfo findEditable(AccessibilityNodeInfo n, boolean requireFocused, int depth) {
        if (n == null || depth > MAX_DEPTH) {
            return null;
        }
        if (n.isEditable() && (!requireFocused || n.isFocused())) {
            return n;
        }
        int cc = n.getChildCount();
        for (int i = 0; i < cc; i++) {
            AccessibilityNodeInfo c = null;
            try {
                c = n.getChild(i);
            } catch (Throwable ignored) {
            }
            AccessibilityNodeInfo r = findEditable(c, requireFocused, depth + 1);
            if (r != null) {
                return r;
            }
        }
        return null;
    }

    private JSONObject doWaitForNode(final Map<String, Object> params) throws Exception {
        if (!hasSelector(params)) {
            return errorJson("wait_for_node needs a selector (text/textContains/viewId/desc/uid/className/...)");
        }
        // v4 item 3: default wait is 3s (was 5s).
        long timeout = (long) doubleParam(params, "timeout",
                doubleParam(params, "timeoutMs", DEFAULT_WAIT_TIMEOUT_MS));
        if (timeout < 100) {
            timeout = 100;
        }
        if (timeout > 60000) {
            timeout = 60000;
        }
        final long interval = Math.max(50, (long) doubleParam(params, "interval", doubleParam(params, "intervalMs", 150)));
        final Map<String, Object> p = new HashMap<>(params);
        p.remove("timeout");
        p.remove("timeoutMs");
        p.remove("interval");
        p.remove("intervalMs");
        long start = System.currentTimeMillis();
        int attempts = 0;
        String lastReason = "root unavailable";
        while (true) {
            attempts++;
            JSONObject r = onMain(new Callable<JSONObject>() {
                @Override
                public JSONObject call() {
                    try {
                        AccessibilityNodeInfo root = activeRoot();
                        if (root == null) {
                            return errorJson("no active window root");
                        }
                        Found f = resolveNode(root, p);
                        if (f == null || f.node == null) {
                            return errorJson("not found");
                        }
                        Rect b = new Rect();
                        f.node.getBoundsInScreen(b);
                        String uid = uidForPath(root, f.path);
                        JSONObject o = okJson();
                        o.put("found", true);
                        o.put("path", f.path);
                        o.put("uid", uid);
                        o.put("text", f.node.getText() == null ? "" : f.node.getText().toString());
                        o.put("desc", f.node.getContentDescription() == null ? "" : f.node.getContentDescription().toString());
                        o.put("viewId", f.node.getViewIdResourceName() == null ? "" : f.node.getViewIdResourceName());
                        o.put("className", f.node.getClassName() == null ? "" : f.node.getClassName().toString());
                        o.put("bounds", boundsArray(b));
                        o.put("center", new JSONArray().put((b.left + b.right) / 2).put((b.top + b.bottom) / 2));
                        o.put("clickable", f.node.isClickable());
                        JSONObject node = nodeJson(f.node, f.path, 0, uid, b);
                        if (node != null) {
                            o.put("node", node);
                        }
                        return o;
                    } catch (Throwable t) {
                        return errorJson("wait_for_node task failed: " + t);
                    }
                }
            }, 4000);
            if (r.optBoolean("ok", false) && r.optBoolean("found", false)) {
                r.put("waitedMs", System.currentTimeMillis() - start);
                r.put("attempts", attempts);
                return r;
            }
            lastReason = r.optString("error", "not found");
            if (System.currentTimeMillis() - start >= timeout) {
                // v4 item 4: circuit breaker - return at once with a crash snapshot.
                long waited = System.currentTimeMillis() - start;
                JSONObject err = errorJson("timeout after " + waited
                        + " ms waiting for node (" + lastReason + ")");
                err.put("attempts", attempts);
                err.put("waitedMs", waited);
                err.put("snapshot", crashSnapshot());
                return err;
            }
            try {
                Thread.sleep(interval);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return errorJson("interrupted");
            }
        }
    }

    private JSONObject doGlobalAction(final int action) throws Exception {
        final CompletableFuture<Boolean> done = new CompletableFuture<>();
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                boolean sent = performGlobalAction(action);
                done.complete(sent);
            }
        });
        boolean result;
        try {
            result = done.get(5000, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            result = false;
        }
        JSONObject r = okJson();
        try {
            r.put("method", "global_action");
            r.put("action", action);
            r.put("sent", result);
        } catch (Exception ignored) {
        }
        return r;
    }

    private JSONObject doTapRulerAtTime(final Map<String, Object> params) throws Exception {
        final double targetSeconds = doubleParam(params, "seconds", Double.NaN);
        if (Double.isNaN(targetSeconds)) {
            return errorJson("seconds is required");
        }
        final double rulerY = doubleParam(params, "rulerY", 1475);
        final double startX = doubleParam(params, "startX", 900);
        final double endX = doubleParam(params, "endX", 300);
        final long maxAttempts = (long) doubleParam(params, "maxAttempts", 8);
        final long intervalMs = (long) doubleParam(params, "intervalMs", 500);
        final double toleranceSec = doubleParam(params, "toleranceSec", 0.5);

        long start = System.currentTimeMillis();
        long attempts = 0;
        double lastRead = Double.NaN;
        while (attempts < maxAttempts) {
            attempts++;
            JSONObject read = onMain(new Callable<JSONObject>() {
                @Override
                public JSONObject call() {
                    AccessibilityNodeInfo root = activeRoot();
                    if (root == null) {
                        return errorJson("no active window root");
                    }
                    for (int i = 0; i < root.getChildCount(); i++) {
                        AccessibilityNodeInfo c = findTimecode(root.getChild(i), 0);
                        if (c != null) {
                            String t = c.getText() == null ? "" : c.getText().toString();
                            double secs = parseTimecode(t);
                            if (Double.isFinite(secs)) {
                                try {
                                    JSONObject o = okJson();
                                    o.put("seconds", secs);
                                    o.put("raw", t);
                                    return o;
                                } catch (Exception ignored) {
                                }
                            }
                        }
                    }
                    return errorJson("timecode not found");
                }
            }, 4000);

            if (!read.optBoolean("ok", false)) {
                if (System.currentTimeMillis() - start > 15000) {
                    return errorJson("timeout waiting for timecode after " + (System.currentTimeMillis() - start) + " ms");
                }
                try { Thread.sleep(intervalMs); } catch (InterruptedException e) { return errorJson("interrupted"); }
                continue;
            }

            lastRead = read.getDouble("seconds");
            double diff = Math.abs(lastRead - targetSeconds);
            if (diff <= toleranceSec) {
                JSONObject r = okJson();
                r.put("method", "tap_ruler_at_time");
                r.put("targetSeconds", targetSeconds);
                r.put("reachedSeconds", lastRead);
                r.put("diffSec", diff);
                r.put("attempts", attempts);
                r.put("ms", System.currentTimeMillis() - start);
                return r;
            }

            // Swipe ruler toward target. If current > target, drag right->left (seek backward).
            // If current < target, drag left->right (seek forward).
            double fromX, toX;
            if (lastRead > targetSeconds) {
                fromX = startX; toX = endX; // drag backward on ruler
            } else {
                fromX = endX; toX = startX; // drag forward on ruler
            }
            // Clamp to 15%-85% width to avoid edge gestures.
            double w = 1080;
            fromX = Math.max(0.15 * w, Math.min(0.85 * w, fromX));
            toX = Math.max(0.15 * w, Math.min(0.85 * w, toX));

            Path path = new Path();
            path.moveTo((float) fromX, (float) rulerY);
            path.lineTo((float) toX, (float) rulerY);
            long dur = 600;
            boolean done = runGesture(new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(path, 0, dur)).build(), dur + 5000);
            if (!done) {
                try { Thread.sleep(intervalMs); } catch (InterruptedException e) { return errorJson("interrupted"); }
                continue;
            }
            try { Thread.sleep(intervalMs); } catch (InterruptedException e) { return errorJson("interrupted"); }
        }
        JSONObject err = errorJson("could not reach " + targetSeconds + "s after " + attempts
                + " attempts (last read " + (Double.isFinite(lastRead) ? lastRead : "none") + "s)");
        err.put("attempts", attempts);
        err.put("lastReadSeconds", Double.isFinite(lastRead) ? lastRead : null);
        return err;
    }

    private AccessibilityNodeInfo findTimecode(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 20) {
            return null;
        }
        String cls = n.getClassName() == null ? "" : n.getClassName().toString();
        String text = n.getText() == null ? "" : n.getText().toString();
        if (cls.contains("TextView") && text.matches("\\d{2}:\\d{2}")) {
            return n;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo r = findTimecode(n.getChild(i), depth + 1);
            if (r != null) {
                return r;
            }
        }
        return null;
    }

    private double parseTimecode(String t) {
        try {
            String[] parts = t.split(":");
            if (parts.length >= 2) {
                return Double.parseDouble(parts[0]) * 60 + Double.parseDouble(parts[1]);
            }
        } catch (Exception ignored) {
        }
        return Double.NaN;
    }

    // ---- v4 item 7: batch commands (one request, per-step status) --------

    private JSONObject doBatch(Map<String, Object> params) throws Exception {
        Object stepsObj = params.get("steps");
        JSONArray steps = null;
        if (stepsObj instanceof JSONArray) {
            steps = (JSONArray) stepsObj;
        } else if (stepsObj instanceof String) {
            try {
                steps = new JSONArray((String) stepsObj);
            } catch (Throwable ignored) {
            }
        }
        if (steps == null || steps.length() == 0) {
            return errorJson("batch needs steps:[{cmd,params},...] (1.." + MAX_BATCH_STEPS + ")");
        }
        if (steps.length() > MAX_BATCH_STEPS) {
            return errorJson("batch max " + MAX_BATCH_STEPS + " steps (got " + steps.length() + ")");
        }
        boolean stopOnError = bool(params.get("stopOnError"), false);
        long start = System.currentTimeMillis();
        JSONArray results = new JSONArray();
        int okCount = 0;
        int failCount = 0;
        boolean stopped = false;
        for (int i = 0; i < steps.length(); i++) {
            JSONObject step = steps.optJSONObject(i);
            JSONObject out = new JSONObject();
            out.put("i", i);
            if (step == null) {
                failCount++;
                out.put("cmd", "");
                out.put("ok", false);
                out.put("error", "step must be {cmd, params}");
                results.put(out);
                if (stopOnError) {
                    stopped = true;
                    break;
                }
                continue;
            }
            String c = step.optString("cmd", step.optString("command", ""));
            if (c.isEmpty()) {
                failCount++;
                out.put("cmd", "");
                out.put("ok", false);
                out.put("error", "cmd required");
                results.put(out);
                if (stopOnError) {
                    stopped = true;
                    break;
                }
                continue;
            }
            String base = c.startsWith("/") ? c.substring(1) : c;
            if ("batch".equals(base)) {
                failCount++;
                out.put("cmd", c);
                out.put("ok", false);
                out.put("error", "nested batch not allowed");
                results.put(out);
                if (stopOnError) {
                    stopped = true;
                    break;
                }
                continue;
            }
            JSONObject sp = step.optJSONObject("params");
            if (sp == null) {
                sp = new JSONObject();
                Iterator<String> it = step.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (!"cmd".equals(k) && !"command".equals(k)
                            && !"params".equals(k) && !"name".equals(k)) {
                        sp.put(k, step.opt(k));
                    }
                }
            }
            long t0 = System.currentTimeMillis();
            JSONObject res = executeCommand(c, sp);
            boolean stepOk = res.optBoolean("ok", false) && !res.has("error");
            out.put("cmd", c);
            out.put("ok", stepOk);
            out.put("ms", System.currentTimeMillis() - t0);
            out.put("result", res);
            results.put(out);
            if (stepOk) {
                okCount++;
            } else {
                failCount++;
            }
            if (!stepOk && stopOnError) {
                stopped = true;
                break;
            }
        }
        JSONObject r = okJson();
        r.put("count", results.length());
        r.put("succeeded", okCount);
        r.put("failed", failCount);
        r.put("stopped", stopped);
        r.put("ms", System.currentTimeMillis() - start);
        r.put("steps", results);
        if (failCount > 0) {
            r.put("ok", false);
            r.put("error", failCount + " of " + results.length() + " batch steps failed");
        }
        return r;
    }

    // ---- v4 item 6: bounded crop vision (no full screenshots by default) --

    private JSONObject doCrop(Map<String, Object> params) throws Exception {
        int l;
        int t;
        int r;
        int b;
        Object bo = params.containsKey("bounds") ? params.get("bounds")
                : params.containsKey("crop") ? params.get("crop")
                : params.get("region");
        try {
            if (bo instanceof JSONArray && ((JSONArray) bo).length() >= 4) {
                JSONArray a = (JSONArray) bo;
                l = (int) a.optDouble(0);
                t = (int) a.optDouble(1);
                r = (int) a.optDouble(2);
                b = (int) a.optDouble(3);
            } else if (bo instanceof String && ((String) bo).split(",").length >= 4) {
                String[] p = ((String) bo).split(",");
                l = (int) Double.parseDouble(p[0].trim());
                t = (int) Double.parseDouble(p[1].trim());
                r = (int) Double.parseDouble(p[2].trim());
                b = (int) Double.parseDouble(p[3].trim());
            } else if (params.get("x") != null && params.get("y") != null
                    && params.get("w") != null && params.get("h") != null) {
                l = (int) doubleParam(params, "x", 0);
                t = (int) doubleParam(params, "y", 0);
                r = l + (int) doubleParam(params, "w", 0);
                b = t + (int) doubleParam(params, "h", 0);
            } else {
                return errorJson("crop needs bounds:[l,t,r,b] or x,y,w,h");
            }
        } catch (Throwable ex) {
            return errorJson("bad crop bounds: " + ex);
        }
        if (r <= l || b <= t) {
            return errorJson("crop bounds must have r>l and b>t");
        }
        int maxSide = intVal(params.get("maxSide"), 640);
        if (maxSide < 64) {
            maxSide = 64;
        }
        if (maxSide > 1280) {
            maxSide = 1280;
        }
        byte[] png = takeScreenshotPng();
        screenshotCount++;
        Bitmap full = BitmapFactory.decodeByteArray(png, 0, png.length);
        if (full == null) {
            return errorJson("screenshot decode failed");
        }
        try {
            int l2 = Math.max(0, Math.min(full.getWidth() - 1, l));
            int t2 = Math.max(0, Math.min(full.getHeight() - 1, t));
            int r2 = Math.max(l2 + 1, Math.min(full.getWidth(), r));
            int b2 = Math.max(t2 + 1, Math.min(full.getHeight(), b));
            Bitmap crop = Bitmap.createBitmap(full, l2, t2, r2 - l2, b2 - t2);
            int cw = crop.getWidth();
            int ch = crop.getHeight();
            int maxDim = Math.max(cw, ch);
            if (maxDim > maxSide) {
                float scale = (float) maxSide / maxDim;
                int nw = Math.max(1, Math.round(cw * scale));
                int nh = Math.max(1, Math.round(ch * scale));
                Bitmap scaled = Bitmap.createScaledBitmap(crop, nw, nh, true);
                if (scaled != crop) {
                    crop = scaled;
                }
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            crop.compress(Bitmap.CompressFormat.PNG, 100, bos);
            byte[] outBytes = bos.toByteArray();
            JSONObject res = okJson();
            res.put("mime", "image/png");
            res.put("base64", android.util.Base64.encodeToString(outBytes,
                    android.util.Base64.NO_WRAP));
            res.put("bytes", outBytes.length);
            res.put("crop", new JSONArray().put(l2).put(t2).put(r2).put(b2));
            res.put("width", crop.getWidth());
            res.put("height", crop.getHeight());
            res.put("screen", new JSONArray().put(full.getWidth()).put(full.getHeight()));
            return res;
        } finally {
            try {
                if (full != null && !full.isRecycled()) {
                    full.recycle();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    // ---- v4 item 5: precise gestures - scrub an exact pixel distance ------

    private JSONObject doScrub(Map<String, Object> params) throws Exception {
        double x1;
        double y1;
        double x2;
        double y2;
        double[] s = point(params.get("start"));
        double[] e2 = point(params.get("end"));
        if (s != null && e2 != null) {
            x1 = s[0];
            y1 = s[1];
            x2 = e2[0];
            y2 = e2[1];
        } else {
            double x = doubleParam(params, "x", Double.NaN);
            double y = doubleParam(params, "y", Double.NaN);
            if (Double.isNaN(x) || Double.isNaN(y)) {
                return errorJson("scrub needs start:[x,y],end:[x,y] or x,y with distance/dx,dy");
            }
            x1 = x;
            y1 = y;
            if (params.get("dx") != null || params.get("dy") != null) {
                x2 = x + doubleParam(params, "dx", 0);
                y2 = y + doubleParam(params, "dy", 0);
            } else {
                double dist = doubleParam(params, "distance", Double.NaN);
                if (Double.isNaN(dist)) {
                    return errorJson("scrub needs distance (px, +right / -left) or dx,dy");
                }
                x2 = x + dist;
                y2 = y;
            }
        }
        double dist = Math.hypot(x2 - x1, y2 - y1);
        if (dist < 1) {
            return errorJson("scrub distance must be >= 1 px");
        }
        int steps = intVal(params.get("steps"), 12);
        if (steps < 2) {
            steps = 2;
        }
        if (steps > 60) {
            steps = 60;
        }
        long duration = (long) doubleParam(params, "duration", 500);
        if (duration < 1) {
            duration = 1;
        }
        if (duration > MAX_DURATION_MS) {
            return errorJson("duration max " + MAX_DURATION_MS + " ms");
        }
        Path path = new Path();
        path.moveTo((float) x1, (float) y1);
        for (int i = 1; i <= steps; i++) {
            double f = (double) i / steps;
            path.lineTo((float) (x1 + (x2 - x1) * f), (float) (y1 + (y2 - y1) * f));
        }
        boolean done = runGesture(new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, duration)).build(),
                duration + 5000);
        if (!done) {
            return errorJson("scrub gesture cancelled or timed out");
        }
        JSONObject r = okJson();
        r.put("method", "gesture_scrub");
        r.put("from", new JSONArray().put(x1).put(y1));
        r.put("to", new JSONArray().put(x2).put(y2));
        r.put("distancePx", Math.round(dist * 100.0) / 100.0);
        r.put("points", steps + 1);
        r.put("durationMs", duration);
        if (hasExpectation(params)) {
            applyTapVerification(r, params);
        }
        return r;
    }

    private JSONObject doDetectDialog(final Map<String, Object> params) throws Exception {
        return onMain(new Callable<JSONObject>() {
            @Override
            public JSONObject call() {
                try {
                    List<AccessibilityWindowInfo> windows = getWindows();
                    if (windows == null) {
                        return errorJson("no windows");
                    }
                    JSONArray dialogs = new JSONArray();
                    for (AccessibilityWindowInfo w : windows) {
                        if (w == null) continue;
                        int type = w.getType();
                        String typeName;
                        switch (type) {
                            case AccessibilityWindowInfo.TYPE_APPLICATION: typeName = "application"; break;
                            case AccessibilityWindowInfo.TYPE_SYSTEM: typeName = "system"; break;
                            case AccessibilityWindowInfo.TYPE_INPUT_METHOD: typeName = "input_method"; break;
                            case AccessibilityWindowInfo.TYPE_WINDOW_CONTROL: typeName = "window_control"; break;
                            case AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER: typeName = "split_screen_divider"; break;
                            case AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY: typeName = "magnification_overlay"; break;
                            case AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY: typeName = "accessibility_overlay"; break;
                            default: typeName = "unknown(" + type + ")"; break;
                        }
                        // Treat any non-application active window as a potential dialog/popup.
                        boolean isDialogLike = type != AccessibilityWindowInfo.TYPE_APPLICATION;
                        if (isDialogLike) {
                            AccessibilityNodeInfo root = w.getRoot();
                            if (root != null) {
                                JSONObject d = new JSONObject();
                                d.put("type", typeName);
                                d.put("id", w.getId());
                                d.put("focused", w.isFocused());
                                d.put("active", w.isActive());
                                CharSequence title = root.getText();
                                d.put("title", title == null ? "" : title.toString());
                                dialogs.put(d);
                            }
                        }
                    }
                    JSONObject r = okJson();
                    r.put("dialogs", dialogs);
                    r.put("dialogCount", dialogs.length());
                    return r;
                } catch (Exception e) {
                    return errorJson("detect_dialog failed: " + e.toString());
                }
            }
        }, 4000);
    }

    // ---------------------------------------------------------------- gestures

    private boolean runGesture(final GestureDescription gesture, long timeoutMs) throws Exception {
        final CompletableFuture<Boolean> done = new CompletableFuture<>();
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                boolean sent;
                try {
                    sent = dispatchGesture(gesture, new AccessibilityService.GestureResultCallback() {
                        @Override
                        public void onCompleted(GestureDescription gestureDescription) {
                            gestureCount++;
                            done.complete(true);
                        }

                        @Override
                        public void onCancelled(GestureDescription gestureDescription) {
                            done.complete(false);
                        }
                    }, mainHandler);
                } catch (Throwable t) {
                    done.completeExceptionally(t);
                    return;
                }
                if (!sent) {
                    done.complete(false);
                }
            }
        });
        try {
            return done.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            return false;
        }
    }

    private static GestureDescription tapGesture(double x, double y) {
        Path p = new Path();
        p.moveTo((float) x, (float) y);
        p.lineTo((float) x + 1f, (float) y + 1f);
        return new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 60))
                .build();
    }

    // -------------------------------------------------------------- screenshot

    private byte[] takeScreenshotPng() throws Exception {
        final CompletableFuture<byte[]> future = new CompletableFuture<>();
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor,
                            new AccessibilityService.TakeScreenshotCallback() {
                                @Override
                                public void onSuccess(AccessibilityService.ScreenshotResult result) {
                                    HardwareBuffer hb = null;
                                    try {
                                        hb = result.getHardwareBuffer();
                                        Bitmap hw = Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
                                        if (hw == null) {
                                            future.completeExceptionally(new RuntimeException("wrapHardwareBuffer returned null"));
                                            return;
                                        }
                                        Bitmap sw = hw.copy(Bitmap.Config.ARGB_8888, false);
                                        if (sw == null) {
                                            future.completeExceptionally(new RuntimeException("bitmap copy failed"));
                                            return;
                                        }
                                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                                        sw.compress(Bitmap.CompressFormat.PNG, 100, bos);
                                        future.complete(bos.toByteArray());
                                    } catch (Throwable t) {
                                        future.completeExceptionally(t);
                                    } finally {
                                        try {
                                            if (hb != null) {
                                                hb.close();
                                            }
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                }

                                @Override
                                public void onFailure(int errorCode) {
                                    future.completeExceptionally(new RuntimeException("takeScreenshot error code " + errorCode));
                                }
                            });
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            }
        });
        return future.get(9000, TimeUnit.MILLISECONDS);
    }

    // ------------------------------------------------------------------ helpers

    private static JSONArray boundsArray(Rect r) {
        JSONArray b = new JSONArray();
        b.put(r.left);
        b.put(r.top);
        b.put(r.right);
        b.put(r.bottom);
        return b;
    }

    private static String str(Object o) {
        if (o == null || o == JSONObject.NULL) {
            return null;
        }
        return String.valueOf(o);
    }

    private static boolean bool(Object o, boolean def) {
        if (o == null || o == JSONObject.NULL) {
            return def;
        }
        if (o instanceof Boolean) {
            return (Boolean) o;
        }
        String s = String.valueOf(o);
        return "true".equalsIgnoreCase(s) || "1".equals(s);
    }

    private static int intVal(Object o, int def) {
        try {
            return o == null || o == JSONObject.NULL ? def : Integer.parseInt(String.valueOf(o));
        } catch (Throwable t) {
            return def;
        }
    }

    private static double doubleParam(Map<String, Object> p, String key, double def) {
        Object o = p.get(key);
        if (o == null || o == JSONObject.NULL) {
            return def;
        }
        if (o instanceof Number) {
            return ((Number) o).doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(o));
        } catch (Throwable t) {
            return def;
        }
    }

    private static double[] point(Object o) {
        if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            if (a.length() >= 2) {
                return new double[]{a.optDouble(0), a.optDouble(1)};
            }
        }
        if (o instanceof String) {
            String[] parts = ((String) o).split(",");
            if (parts.length >= 2) {
                try {
                    return new double[]{Double.parseDouble(parts[0].trim()), Double.parseDouble(parts[1].trim())};
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static List<double[]> parsePoints(Object o) {
        List<double[]> list = new ArrayList<>();
        try {
            if (o instanceof JSONArray) {
                JSONArray a = (JSONArray) o;
                for (int i = 0; i < a.length(); i++) {
                    double[] pt = point(a.get(i));
                    if (pt == null) {
                        return null;
                    }
                    list.add(pt);
                }
                return list;
            }
            if (o instanceof String) {
                for (String seg : ((String) o).split(";")) {
                    if (seg.trim().isEmpty()) {
                        continue;
                    }
                    double[] pt = point(seg);
                    if (pt == null) {
                        return null;
                    }
                    list.add(pt);
                }
                return list;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
