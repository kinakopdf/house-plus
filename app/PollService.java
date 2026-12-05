package jp.kinako.houseplus;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Foreground service that owns the BrowserCore and the relay connection.
 *
 * The link-wait toggle (isEnabled) is the master switch:
 *  - ON (default): the service starts automatically whenever any house
 *    screen opens, and keeps waiting for commands.
 *  - OFF: the service is stopped and does not auto-start, until the user
 *    turns it back ON from the link screen.
 * (No boot auto-start: that was removed in house-link v0.4.1 after Play
 * Protect flagged it, and stays out.)
 *
 * Connection: a WebSocket to the relay is held open and commands are
 * pushed over it. If the WebSocket cannot be established, the service
 * falls back to the original HTTP long-polling for a while and retries.
 */
public class PollService extends Service {
    private static final String CHANNEL_ID = "house_link_waiting";
    private static final String PREFS = "houselink";
    private static final String KEY_ENABLED = "link_enabled";
    private static final String KEY_LEGACY_RESIDENT = "resident";

    static volatile BrowserCore core;
    private volatile boolean running = false;
    private Thread worker;
    private volatile WsClient ws;
    /** Commands run one at a time, whichever path delivered them. */
    private final Object execLock = new Object();

    // ---------------- the link-wait toggle ----------------

    public static boolean isEnabled(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, MODE_PRIVATE);
        if (p.contains(KEY_ENABLED)) return p.getBoolean(KEY_ENABLED, true);
        // Migrate the v0.1 "resident" flag, if the user ever set it.
        if (p.contains(KEY_LEGACY_RESIDENT)) return p.getBoolean(KEY_LEGACY_RESIDENT, false);
        return true;
    }

    public static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, on).apply();
        if (on) {
            startSelf(c);
        } else {
            c.stopService(new Intent(c, PollService.class));
        }
    }

    /** Start waiting, if the toggle is ON. Called when any screen opens. */
    public static void ensureStarted(Context c) {
        if (isEnabled(c)) startSelf(c);
    }

    private static void startSelf(Context c) {
        Intent i = new Intent(c, PollService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    // ---------------- service lifecycle ----------------

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "ハウス＋リンク待機", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = b.setContentTitle("ハウス＋リンク待機中")
                .setContentText("Museからの命令を待っています")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .build();
        startForeground(1, n);

        // This service runs in the :link process. The house tabs each own
        // a process and a WebView data suffix ("tab1".."tab3"); the link
        // browser must use its own suffix in this process too, set before
        // the first WebView exists here, or the WebView data directories
        // would collide across processes.
        try {
            android.webkit.WebView.setDataDirectorySuffix("link");
        } catch (IllegalStateException ignored) {
            // Already set in this process; that is the same suffix.
        }
        if (core == null) core = new BrowserCore(getApplicationContext());
        running = true;
        worker = new Thread(new Runnable() {
            @Override public void run() { connectionLoop(); }
        }, "house-link-conn");
        worker.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        WsClient w = ws;
        if (w != null) w.closeQuietly();
        if (worker != null) worker.interrupt();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------- command execution ----------------

    /** Execute one command and report the result (via WS if it came from
     *  there and is still open, else via HTTP POST). Serialized on
     *  execLock: the WebView only ever runs one command at a time. */
    private void executeAndReport(JSONObject cmd, WsClient via) {
        synchronized (execLock) {
            executeAndReportLocked(cmd, via);
        }
    }

    private void executeAndReportLocked(JSONObject cmd, WsClient via) {
        String id = cmd.optString("id");
        String op = cmd.optString("op");
        JSONObject args = cmd.optJSONObject("args");
        if (args == null) args = new JSONObject();
        core.setStatus("実行中： " + op);
        boolean ok = true;
        JSONObject data;
        try {
            data = core.execute(op, args);
        } catch (Exception e) {
            ok = false;
            data = new JSONObject();
            try { data.put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { }
        }
        JSONObject out = new JSONObject();
        try {
            out.put("type", "result").put("id", id).put("ok", ok).put("data", data);
        } catch (Exception ignored) { }
        boolean sent = false;
        WsClient w = via != null ? via : ws;
        if (w != null && w.isOpen()) {
            try {
                w.sendText(out.toString());
                sent = true;
            } catch (Exception ignored) {
                sent = false;
            }
        }
        if (!sent) {
            try {
                JSONObject body = new JSONObject()
                        .put("id", id).put("ok", ok).put("data", data);
                http("POST", "/device/v1/result", body.toString(), 15000);
            } catch (Exception ignored) {
                // Nothing more we can do; the agent will time out and
                // can re-issue the command.
            }
        }
        core.setStatus("完了： " + op);
    }

    // ---------------- connection management ----------------

    private void connectionLoop() {
        long backoffMs = 2000;
        while (running) {
            boolean wasConnected = false;
            try {
                wasConnected = runWsSession();
                backoffMs = 2000;
            } catch (WsClient.HandshakeException e) {
                if (!running) return;
                // The relay (or the path to it) does not speak WebSocket:
                // fall back to long-polling for a while, then retry.
                core.setStatus("中継に接続中（予備の接続方法・命令待ち）");
                long until = System.currentTimeMillis() + 5 * 60 * 1000L;
                while (running && System.currentTimeMillis() < until) {
                    if (!pollOnce()) {
                        if (!sleepSec(3)) return;
                    }
                }
                continue;
            } catch (Exception e) {
                // Network hiccup before/while connecting: retry below.
            }
            if (!running) return;
            if (!wasConnected) {
                // Could not establish the socket at all: also give the
                // long-poll path a chance to deliver commands meanwhile.
                core.setStatus("中継に接続中（予備の接続方法・命令待ち）");
                pollOnce();
            }
            if (!sleepMs(backoffMs)) return;
            backoffMs = Math.min(backoffMs * 2, 60000);
        }
    }

    /** Connect the WebSocket and read until it ends.
     *  Returns true if the session was established (and later dropped). */
    private boolean runWsSession() throws Exception {
        core.setStatus("中継に接続中…");
        final WsClient client = new WsClient(DeviceConfig.BASE, "/device/v1/ws", DeviceConfig.TOKEN);
        client.connect();  // throws HandshakeException on rejection
        ws = client;
        core.setStatus("中継に接続中（命令待ち）");
        final boolean[] closedCleanly = {false};
        client.readLoop(new WsClient.Listener() {
            @Override public void onMessage(String text) {
                try {
                    JSONObject msg = new JSONObject(text);
                    if ("cmd".equals(msg.optString("type"))) {
                        JSONObject cmd = msg.getJSONObject("cmd");
                        // Execute on a side thread so a slow command
                        // cannot block ping/pong handling; execution is
                        // serialized inside executeAndReport.
                        final JSONObject c = cmd;
                        final WsClient via = client;
                        new Thread(new Runnable() {
                            @Override public void run() { executeAndReport(c, via); }
                        }, "house-link-ws-exec").start();
                    }
                } catch (Exception ignored) {
                }
            }
            @Override public void onClosed(Exception error) {
                closedCleanly[0] = (error == null);
            }
        });
        if (ws == client) ws = null;
        client.closeQuietly();
        return true;
    }

    private boolean sleepMs(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            return false;
        }
    }

    private boolean sleepSec(long s) {
        return sleepMs(s * 1000L);
    }

    // ---------------- relay HTTP (fallback + result POST) ----------------

    private String http(String method, String path, String body, int readTimeoutMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(DeviceConfig.BASE + path).openConnection();
        c.setRequestMethod(method);
        c.setRequestProperty("Authorization", "Bearer " + DeviceConfig.TOKEN);
        c.setConnectTimeout(10000);
        c.setReadTimeout(readTimeoutMs);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = c.getResponseCode();
        BufferedReader br = new BufferedReader(new InputStreamReader(
                code >= 400 ? c.getErrorStream() : c.getInputStream(), StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        br.close();
        if (code >= 400) throw new Exception("HTTP " + code + ": " + sb);
        return sb.toString();
    }

    /** One long-poll round. Returns false on a connection error. */
    private boolean pollOnce() {
        try {
            String res = http("GET", "/device/v1/poll", null, 40000);
            JSONObject obj = new JSONObject(res);
            if (obj.isNull("cmd")) return true;
            JSONObject cmd = obj.getJSONObject("cmd");
            executeAndReport(cmd, null);
            return true;
        } catch (Exception e) {
            if (running) core.setStatus("接続エラー（再試行します）");
            return false;
        }
    }
}
