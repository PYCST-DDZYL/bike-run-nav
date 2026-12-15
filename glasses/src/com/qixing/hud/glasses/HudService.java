package com.qixing.hud.glasses;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.BluetoothSocket;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import com.qixing.hud.common.L;
import com.qixing.hud.common.Proto;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Keeps a connection to the phone (TCP over hotspot/Wi-Fi or Bluetooth RFCOMM, whichever answers
 * first), pops the HUD up when navigation starts, and serves the phone APK over HTTP.
 */
public class HudService extends Service {
    private static final String TAG = "QixingHud";
    static volatile HudService I;

    interface Listener {
        void onHudUpdate();
    }

    static volatile Listener listener;

    volatile HudState st = new HudState();

    private static final class Conn {
        final Closeable sock;
        final InputStream in;
        final OutputStream out;
        final String kind;
        volatile long lastRx = SystemClock.elapsedRealtime();

        Conn(Closeable s, InputStream in, OutputStream out, String kind) {
            this.sock = s;
            this.in = in;
            this.out = out;
            this.kind = kind;
        }

        void close() {
            try {
                sock.close();
            } catch (Exception ignored) {
            }
        }
    }

    private final AtomicReference<Conn> active = new AtomicReference<>();
    private volatile boolean running;
    private static final int MAX_LINE = 2 * 1024 * 1024;
    private final VoicePlayer voice = new VoicePlayer();
    private final Semaphore httpSlots = new Semaphore(4);
    private final Map<String, Long> beacons = new ConcurrentHashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());

    // ------------------------------------------------------------------ head direction
    //
    // Which way the wearer looks, for the position arrow. The glasses have a gyroscope and no
    // compass; HeadTracker ties the gyroscope to the direction of travel the phone reports. The
    // sensor runs only during a ride (main thread: the view reads the tracker while drawing).

    final com.qixing.hud.common.HeadTracker head = new com.qixing.hud.common.HeadTracker();
    private android.hardware.SensorManager sensors;
    private boolean headOn, headWasReady;
    private long headLogAt;
    private final float[] rot = new float[9];
    private final android.hardware.SensorEventListener headListener = new android.hardware.SensorEventListener() {
        @Override
        public void onSensorChanged(android.hardware.SensorEvent e) {
            try {
                android.hardware.SensorManager.getRotationMatrixFromVector(rot, e.values);
                double y = com.qixing.hud.common.HeadTracker.yawFromMatrix(rot);
                long now = SystemClock.elapsedRealtime();
                if (!Double.isNaN(y)) head.onYaw(y, now);
                if (now - headLogAt > 10000) {
                    headLogAt = now;
                    Log.i(TAG, "head: gyro yaw " + (Double.isNaN(y) ? "none (looking straight up/down)" : Math.round(y))
                            + " following=" + head.ready() + " gpsAligned=" + head.aligned()
                            + (head.ready() ? " heading=" + Math.round(head.head()) : ""));
                }
            } catch (Throwable t) {
                Log.w(TAG, "head: " + t);
            }
        }

        @Override
        public void onAccuracyChanged(android.hardware.Sensor s, int a) {
        }
    };

    /** Called by the view on the main thread: the head sensor on during a ride, off otherwise. */
    void wantHead(boolean on) {
        if (on == headOn) return;
        headOn = on;
        try {
            if (sensors == null) sensors = (android.hardware.SensorManager) getSystemService(SENSOR_SERVICE);
            if (on) {
                android.hardware.Sensor g = sensors.getDefaultSensor(android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR);
                head.reset(); // a new registration may start from a new zero
                headWasReady = false;
                boolean ok = g != null && sensors.registerListener(headListener, g, 40000);
                Log.i(TAG, "head sensor on: " + ok);
            } else {
                sensors.unregisterListener(headListener);
                Log.i(TAG, "head sensor off");
            }
        } catch (Throwable t) {
            Log.w(TAG, "head sensor: " + t);
        }
    }

    /** Logs when the head direction becomes known or is lost (for checking a ride afterwards). */
    void headState(boolean ready) {
        if (ready == headWasReady) return;
        headWasReady = ready;
        Log.i(TAG, "head direction " + (ready ? "set from running direction" : "assumed (facing at start = route)") + " head=" + Math.round(head.head()));
    }
    private volatile ServerSocket httpServer;
    private WifiManager.MulticastLock mlock;
    private PowerManager pm;
    volatile String localIp = "";

    // wake / pop-up bookkeeping (main thread)
    private boolean prevNav, prevArr;
    private String lastWakeKey = "";

    @Override
    public void onCreate() {
        super.onCreate();
        I = this;
        // Until the phone says otherwise, the language of this install package.
        L.apply(com.qixing.hud.common.Edition.lang(this));
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("hud", L.t("骑行/跑步 HUD", "Bike/Run HUD"), NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "hud")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentTitle(L.t("骑行/跑步 HUD", "Bike/Run HUD"))
                .setContentText("等待手机")
                .setOngoing(true)
                .build();
        startForeground(1, n);
        pm = (PowerManager) getSystemService(POWER_SERVICE);
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            mlock = wm.createMulticastLock("qixing");
            mlock.setReferenceCounted(false);
            mlock.acquire();
        } catch (Exception ignored) {
        }
        running = true;
        KeepAliveJob.schedule(this);
        thread("tcp", this::tcpLoop);
        thread("bt", this::btLoop);
        thread("ble", this::bleLoop);
        thread("beacon", this::beaconLoop);
        thread("watchdog", this::watchdog);
        thread("http", this::httpLoop);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        wantHead(false);
        Conn c = active.get();
        if (c != null) c.close();
        ServerSocket server = httpServer;
        if (server != null) {
            try {
                server.close();
            } catch (IOException ignored) {
            }
        }
        if (mlock != null && mlock.isHeld()) mlock.release();
        voice.shutdown();
        I = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------------ connection

    private void runConn(Conn c) {
        // The first route and state are replayed by the phone. Until then, keep the previous
        // connection's turn and geometry out of the HUD, even if the new phone reuses a route id.
        HudState session = new HudState();
        session.connected = true;
        session.kind = c.kind;
        // Mid-ride, keep the last turn on screen (marked as reconnecting) until the new link
        // has actually delivered something: a link that opens and then says nothing (a phone app
        // still starting, a half-dead socket) must not blank the turn into the idle screen.
        HudState prev = st;
        boolean hold;
        synchronized (prev) {
            hold = !prev.connected && prev.nav && !prev.arr && prev.stateAt > 0
                    && System.currentTimeMillis() - prev.stateAt < HudView.HOLD_MS;
        }
        if (!hold) st = session;
        Log.i(TAG, "connected via " + c.kind);
        if ("bt".equals(c.kind)) saveBtAddr(c);
        notifyUpdate(null);
        try {
            synchronized (c) {
                c.out.write("{\"type\":\"hello\",\"dev\":\"glasses\"}\n".getBytes(StandardCharsets.UTF_8));
                c.out.flush();
            }
            InputStream in = new java.io.BufferedInputStream(c.in, 65536);
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream(4096);
            boolean skipping = false;
            int b;
            while (running && (b = in.read()) != -1) {
                c.lastRx = SystemClock.elapsedRealtime();
                if (b != '\n') {
                    // Lines over 2 MB cannot be real phone data: drop them instead of risking memory.
                    if (skipping) continue;
                    if (buf.size() >= MAX_LINE) {
                        skipping = true;
                        buf.reset();
                        continue;
                    }
                    buf.write(b);
                    continue;
                }
                if (skipping) {
                    skipping = false;
                    Log.w(TAG, "dropped oversized line");
                    continue;
                }
                String line = new String(buf.toByteArray(), StandardCharsets.UTF_8);
                buf.reset();
                if (line.length() > 65536) buf = new java.io.ByteArrayOutputStream(4096); // release big buffer
                if (line.startsWith("{\"type\":\"say\"")) {
                    voice.play(line); // voice clips are not HUD state (older phones)
                    continue;
                }
                if (line.startsWith("{\"type\":\"sayc\"")) {
                    onVoicePiece(c, line);
                    continue;
                }
                if (line.startsWith("{\"type\":\"saycancel\"")) {
                    try {
                        int id = new org.json.JSONObject(line).optInt("id", -1);
                        if (clipId == id) clipParts = null;
                        voice.cancel(id);
                    } catch (Exception ignored) {
                    }
                    continue;
                }
                String type = session.apply(line);
                if (type != null && st != session) st = session;
                if (type != null) notifyUpdate(type);
            }
        } catch (Throwable e) {
            Log.i(TAG, "link closed: " + e);
        } finally {
            c.close();
            // Mark only this session disconnected, before another transport can take over.
            synchronized (session) {
                session.connected = false;
                session.kind = "";
                // Lost mid-ride: warn with a sound (the voice prompts came from the phone, so
                // without a sound a rider may not notice for a long time).
                if (session.nav && !session.arr && session.stateAt > 0) lostAt = SystemClock.elapsedRealtime();
                Log.i(TAG, "link down: nav=" + session.nav + " arr=" + session.arr + " stateAge="
                        + (System.currentTimeMillis() - session.stateAt) + "ms current=" + (st == session));
            }
            active.compareAndSet(c, null);
            notifyUpdate(null);
        }
    }

    // The voice clip being received (reader thread only).
    private int clipId = -1;
    private byte[][] clipParts;
    private int clipHave;

    /** One piece of a voice clip: confirm it, and play the clip once it is whole. */
    private void onVoicePiece(Conn c, String line) {
        try {
            org.json.JSONObject j = new org.json.JSONObject(line);
            int id = j.optInt("id", -1), k = j.optInt("k", -1), n = j.optInt("n", 0), rate = j.optInt("rate", 8000);
            if (id < 0 || n <= 0 || n > 400 || k < 0 || k >= n) return;
            if (id != clipId || clipParts == null || clipParts.length != n) {
                if (id < clipId) return; // an older clip, already replaced
                clipId = id;
                clipParts = new byte[n][];
                clipHave = 0;
            }
            if (clipParts[k] == null) {
                clipParts[k] = android.util.Base64.decode(j.optString("d", ""), android.util.Base64.DEFAULT);
                clipHave++;
            }
            String ack = "{\"type\":\"ack\",\"id\":" + id + ",\"k\":" + k + ",\"n\":" + n + "}\n";
            synchronized (c) {
                c.out.write(ack.getBytes(StandardCharsets.UTF_8));
                c.out.flush();
            }
            if (clipHave == n) {
                java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
                for (byte[] p : clipParts) all.write(p);
                clipParts = null;
                short[] smp = com.qixing.hud.common.Adpcm.decode(all.toByteArray());
                byte[] pcm = new byte[smp.length * 2];
                for (int i = 0; i < smp.length; i++) {
                    pcm[2 * i] = (byte) smp[i];
                    pcm[2 * i + 1] = (byte) (smp[i] >> 8);
                }
                voice.playClip(id, pcm, rate);
            }
        } catch (Exception e) {
            Log.w(TAG, "voice piece: " + e);
        }
    }

    private String btAddrSaved = "";

    private void saveBtAddr(Conn c) {
        try {
            BluetoothSocket bs = (BluetoothSocket) c.sock;
            if (bs.getConnectionType() != BluetoothSocket.TYPE_RFCOMM) return; // LE addresses are random
            String a = bs.getRemoteDevice().getAddress();
            getSharedPreferences("p", MODE_PRIVATE).edit().putString("bt", a).apply();
            btAddrSaved = a;
        } catch (Exception ignored) {
        }
    }

    private List<String> tcpCandidates() {
        Set<String> c = new LinkedHashSet<>();
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Long> e : beacons.entrySet()) {
            if (now - e.getValue() < 15000) c.add(e.getKey());
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            int gw = wm.getDhcpInfo().gateway;
            if (gw != 0) {
                c.add((gw & 0xff) + "." + ((gw >> 8) & 0xff) + "." + ((gw >> 16) & 0xff) + "." + ((gw >> 24) & 0xff));
            }
        } catch (Exception ignored) {
        }
        c.add("127.0.0.1");
        return new ArrayList<>(c);
    }

    private void tcpLoop() {
        while (running) {
            if (active.get() != null) {
                sleep(1000);
                continue;
            }
            localIp = findLocalIp();
            for (String ip : tcpCandidates()) {
                if (active.get() != null || !running) break;
                Socket s = new Socket();
                try {
                    s.connect(new InetSocketAddress(ip, Proto.TCP_PORT), 1500);
                    s.setTcpNoDelay(true);
                    s.setSoTimeout(12000);
                    Conn c = new Conn(s, s.getInputStream(), s.getOutputStream(), "wifi");
                    if (active.compareAndSet(null, c)) runConn(c);
                    else c.close();
                } catch (Exception e) {
                    try {
                        s.close();
                    } catch (Exception ignored) {
                    }
                }
            }
            sleep(2000);
        }
    }

    private void btLoop() {
        btAddrSaved = getSharedPreferences("p", MODE_PRIVATE).getString("bt", "");
        while (running) {
            if (active.get() != null) {
                sleep(1000);
                continue;
            }
            try {
                BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
                if (ad == null || !ad.isEnabled()) {
                    sleep(5000);
                    continue;
                }
                List<BluetoothDevice> devs = new ArrayList<>(ad.getBondedDevices());
                // Try the phone that worked last time first.
                Collections.sort(devs, (a, b) -> Boolean.compare(!a.getAddress().equals(btAddrSaved),
                        !b.getAddress().equals(btAddrSaved)));
                for (BluetoothDevice d : devs) {
                    if (active.get() != null || !running) break;
                    BluetoothSocket s = null;
                    try {
                        s = d.createInsecureRfcommSocketToServiceRecord(Proto.BT_UUID);
                        s.connect();
                        Conn c = new Conn(s, s.getInputStream(), s.getOutputStream(), "bt");
                        if (active.compareAndSet(null, c)) runConn(c);
                        else c.close();
                    } catch (Exception e) {
                        if (s != null) {
                            try {
                                s.close();
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
            } catch (SecurityException e) {
                Log.w(TAG, "bt permission missing");
            } catch (Exception e) {
                Log.w(TAG, "bt: " + e);
            }
            sleep(3000);
        }
    }

    /**
     * Pairing-free Bluetooth: advertise over Bluetooth LE and accept an L2CAP channel from whichever
     * phone runs the app. Works with a phone the glasses were never paired with.
     */
    private void bleLoop() {
        while (running) {
            BluetoothServerSocket server = null;
            BluetoothLeAdvertiser adv = null;
            AdvertiseCallback cb = null;
            try {
                BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
                adv = ad != null && ad.isEnabled() ? ad.getBluetoothLeAdvertiser() : null;
                if (adv == null) {
                    sleep(5000);
                    continue;
                }
                server = ad.listenUsingInsecureL2capChannel();
                int psm = server.getPsm();
                byte[] d = new byte[Proto.BLE_MAGIC.length + 2];
                System.arraycopy(Proto.BLE_MAGIC, 0, d, 0, Proto.BLE_MAGIC.length);
                d[d.length - 2] = (byte) (psm >> 8);
                d[d.length - 1] = (byte) psm;
                AdvertiseSettings set = new AdvertiseSettings.Builder()
                        .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                        .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                        .setConnectable(true).setTimeout(0).build();
                AdvertiseData data = new AdvertiseData.Builder().setIncludeDeviceName(false)
                        .addManufacturerData(Proto.BLE_MFR, d).build();
                cb = new AdvertiseCallback() {
                    @Override
                    public void onStartFailure(int errorCode) {
                        Log.w(TAG, "ble advertise failed: " + errorCode);
                    }
                };
                adv.startAdvertising(set, data, cb);
                Log.i(TAG, "ble waiting for a phone, psm " + psm);
                while (running) {
                    BluetoothSocket s = server.accept();
                    Conn c = new Conn(s, s.getInputStream(), s.getOutputStream(), "bt");
                    if (active.compareAndSet(null, c)) runConn(c);
                    else c.close();
                }
            } catch (SecurityException e) {
                Log.w(TAG, "ble permission missing");
            } catch (Throwable e) {
                if (running) Log.w(TAG, "ble: " + e);
            } finally {
                try {
                    if (adv != null && cb != null) adv.stopAdvertising(cb);
                } catch (Throwable ignored) {
                }
                try {
                    if (server != null) server.close();
                } catch (Throwable ignored) {
                }
            }
            sleep(3000);
        }
    }

    private void beaconLoop() {
        while (running) {
            try (DatagramSocket ds = new DatagramSocket(null)) {
                ds.setReuseAddress(true);
                ds.bind(new InetSocketAddress(Proto.BEACON_PORT));
                byte[] buf = new byte[256];
                while (running) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    ds.receive(p);
                    String s = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                    if (s.startsWith(Proto.BEACON_PREFIX)) {
                        beacons.put(p.getAddress().getHostAddress(), System.currentTimeMillis());
                    }
                }
            } catch (Exception e) {
                sleep(3000);
            }
        }
    }

    private final java.util.concurrent.ExecutorService tx = java.util.concurrent.Executors.newSingleThreadExecutor();

    /** Tells the phone which mode was picked on the glasses ("ride" or "run"). */
    void sendSport(String v) {
        final String line = "{\"type\":\"sport\",\"v\":\"" + ("run".equals(v) ? "run" : "ride") + "\"}\n";
        tx.execute(() -> {
            Conn c = active.get();
            if (c == null) return;
            try {
                synchronized (c) {
                    c.out.write(line.getBytes(StandardCharsets.UTF_8));
                    c.out.flush();
                }
            } catch (Exception e) {
                Log.w(TAG, "send sport: " + e);
            }
        });
    }

    /** When the link dropped mid-ride (0: not lost), and how many warning sounds were played. */
    private volatile long lostAt;
    private int lostBeeps;
    /** Warning sounds this long after the link dropped mid-ride, ms: none for a quick redial. */
    static final long[] LOST_BEEPS = {4000, 20000, 45000};

    private void watchLink(Conn c, long now) {
        long t = lostAt;
        if (t == 0) return;
        // Back only once the phone is sending again (an open socket alone proves nothing):
        // one rising tone, if the rider heard the warning.
        HudState cur = st;
        boolean data;
        synchronized (cur) {
            data = cur.connected && cur.stateAt > 0;
        }
        if (c != null && data) {
            if (lostBeeps > 0) voice.tone(false);
            lostAt = 0;
            lostBeeps = 0;
            return;
        }
        if (lostBeeps < LOST_BEEPS.length && now - t >= LOST_BEEPS[lostBeeps]) {
            lostBeeps++;
            voice.tone(true);
            main.post(this::wake);
        }
    }

    private void watchdog() {
        long lastWifiCheck = 0;
        while (running) {
            Conn c = active.get();
            long now = SystemClock.elapsedRealtime();
            try {
                watchLink(c, now);
            } catch (Throwable e) {
                Log.w(TAG, "watch link: " + e);
            }
            if (c != null && now - c.lastRx > 9000) {
                Log.i(TAG, "no data from phone, reconnecting");
                c.close();
            }
            // The glasses switch Wi-Fi off to save power; we need it to reach the phone's hotspot.
            if (c == null && (lastWifiCheck == 0 || now - lastWifiCheck > 20000)) {
                lastWifiCheck = now;
                keepWifiOn();
            }
            sleep(1000);
        }
    }

    @SuppressWarnings("deprecation")
    private void keepWifiOn() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (!wm.isWifiEnabled()) {
                boolean ok = wm.setWifiEnabled(true); // allowed because targetSdk is 28
                Log.i(TAG, "wifi was off, enabling: " + ok);
            }
        } catch (Exception e) {
            Log.w(TAG, "wifi: " + e);
        }
    }

    // ------------------------------------------------------------------ phone APK download

    private void httpLoop() {
        while (running) {
            try (ServerSocket ss = new ServerSocket()) {
                httpServer = ss;
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(Proto.HTTP_PORT));
                while (running) {
                    Socket s = ss.accept();
                    if (!httpSlots.tryAcquire()) {
                        s.close();
                        continue;
                    }
                    try {
                        thread("http-client", () -> {
                            try {
                                serve(s);
                            } finally {
                                httpSlots.release();
                            }
                        });
                    } catch (Throwable e) {
                        httpSlots.release();
                        s.close();
                        Log.w(TAG, "http client thread: " + e);
                    }
                }
            } catch (Exception e) {
                sleep(3000);
            } finally {
                httpServer = null;
            }
        }
    }

    private void serve(Socket s) {
        try {
            s.setSoTimeout(10000);
            BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            String req = readHttpLine(br);
            if (req == null) return;
            String l;
            int headerBytes = 0, headerLines = 0;
            while (true) {
                l = readHttpLine(br);
                if (l == null) return;
                if (l.isEmpty()) break;
                headerBytes += l.length();
                if (++headerLines > 100 || headerBytes > 16384) throw new IOException("HTTP headers too large");
            }
            OutputStream out = s.getOutputStream();
            String path = req == null ? "/" : req.split(" ").length > 1 ? req.split(" ")[1] : "/";
            if (path.startsWith("/qixing-phone.apk")) {
                byte[] apk;
                try (InputStream in = getAssets().open("phone.apk")) {
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                    byte[] b = new byte[16384];
                    int r;
                    while ((r = in.read(b)) > 0) bo.write(b, 0, r);
                    apk = bo.toByteArray();
                }
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.android.package-archive\r\n"
                        + "Content-Disposition: attachment; filename=\"qixing-phone.apk\"\r\n"
                        + "Content-Length: " + apk.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(apk);
            } else {
                String html = "<!doctype html><html><head><meta charset='utf-8'>"
                        + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                        + "<title>骑行/跑步 手机端 / Bike/Run phone app</title></head>"
                        + "<body style='font-family:sans-serif;background:#111;color:#eee;padding:24px'>"
                        + "<h2 style='color:#5e7'>骑行/跑步 · 手机端<br>Bike/Run · phone app</h2>"
                        + "<p>完全免费，不需要账号或密钥。<br>Free. No account or API key.</p>"
                        + "<p><a style='display:inline-block;background:#2a6;color:#fff;padding:16px 24px;"
                        + "border-radius:10px;text-decoration:none;font-size:20px' href='/qixing-phone.apk'>下载安装手机端 / Download</a></p>"
                        + "<p>下载后点开安装。若提示被拦截，请临时关闭三星“自动拦截器”，装完再打开。</p>"
                        + "<p>Open the file to install. If Samsung blocks it, turn off Auto Blocker for a moment and turn it back on afterwards.</p>"
                        + "</body></html>";
                byte[] b = html.getBytes(StandardCharsets.UTF_8);
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: "
                        + b.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(b);
            }
            out.flush();
        } catch (Exception ignored) {
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** A browser request must not grow an unbounded line in the glasses' small heap. */
    private static String readHttpLine(BufferedReader in) throws IOException {
        StringBuilder line = new StringBuilder();
        int ch, bytes = 0;
        while ((ch = in.read()) != -1 && ch != '\n') {
            if (++bytes > 4096) throw new IOException("HTTP line too long");
            if (ch != '\r') line.append((char) ch);
        }
        return ch == -1 && line.length() == 0 ? null : line.toString();
    }

    static String findLocalIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || !ni.getName().startsWith("wlan")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    // ------------------------------------------------------------------ pop-up and wake

    private void notifyUpdate(String type) {
        main.post(() -> {
            boolean nav, arr;
            String key;
            double md;
            HudState current = st;
            synchronized (current) {
                nav = current.connected && current.nav;
                arr = nav && current.arr;
                md = current.mdist;
                key = current.srid + ":" + current.mlat + ":" + current.mlon;
            }
            if (!nav) lastWakeKey = "";
            if (nav && !prevNav) {
                wake();
                showHud();
            }
            if (nav && md < WAKE_DIST && !key.equals(lastWakeKey)) {
                lastWakeKey = key;
                wake();
                if (!HudActivity.visible) showHud();
            }
            if (arr && !prevArr) wake();
            prevNav = nav;
            prevArr = arr;
            Listener l = listener;
            if (l != null) l.onHudUpdate();
        });
    }

    /** Light the screen this far before a turn (about 35 s at 25 km/h). */
    static final double WAKE_DIST = 250;
    /** In power-saving mode the screen may sleep while the next turn is farther than this. */
    static final double ECO_DIST = 400;

    private void showHud() {
        try {
            Intent i = new Intent(this, HudActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
        } catch (Exception e) {
            Log.w(TAG, "cannot open HUD: " + e);
        }
    }

    @SuppressWarnings("deprecation")
    private void wake() {
        try {
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "qixing:wake");
            wl.acquire(10000);
        } catch (Exception ignored) {
        }
    }

    private void thread(String name, Runnable r) {
        // A worker that dies from an unexpected error would kill the whole process; restart it instead.
        Thread t = new Thread(() -> {
            while (running) {
                try {
                    r.run();
                    return;
                } catch (Throwable e) {
                    Log.w(TAG, name + " restarted after: " + e);
                    sleep(2000);
                }
            }
        }, name);
        t.setDaemon(true);
        t.start();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
