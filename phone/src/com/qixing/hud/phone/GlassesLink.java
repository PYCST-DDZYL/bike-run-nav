package com.qixing.hud.phone;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.util.Log;

import com.qixing.hud.common.L;
import com.qixing.hud.common.Proto;

import java.io.Closeable;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Serves the glasses over two transports at once: TCP (phone hotspot / same Wi-Fi, announced by
 * UDP broadcast beacons), Bluetooth RFCOMM (when the glasses are paired with this phone) and a
 * Bluetooth LE channel that needs no pairing at all.
 */
final class GlassesLink {
    private static final String TAG = "QixingLink";

    /**
     * One connected pair of glasses. Writes happen on the client's own sender thread, never on the
     * caller's: a stalled socket (weak Wi-Fi, half-dead Bluetooth) must not freeze navigation.
     * Only the newest state is kept; routes queue in order. Voice goes last, in small pieces, at
     * most WINDOW pieces not yet confirmed by the glasses: a Bluetooth socket takes any amount at
     * once and sends it at its own pace (a few KB a second on some links), so without this a voice
     * clip would hold every position update behind it for a minute.
     */
    final class Client {
        final Closeable sock;
        final OutputStream out;
        final String kind;
        private final Object lock = new Object();
        private final java.util.ArrayDeque<byte[]> queue = new java.util.ArrayDeque<>();
        private byte[] latestState;
        private final java.util.ArrayDeque<byte[]> audio = new java.util.ArrayDeque<>();
        private int audioId = -1, inFlight;
        /** The newest voice clip the glasses have whole. */
        volatile int doneId = -1;
        private volatile boolean closed;
        private volatile long writingSince; // 0 when idle

        Client(Closeable sock, OutputStream out, String kind) {
            this.sock = sock;
            this.out = out;
            this.kind = kind;
        }

        void start() {
            thread("tx-" + kind, this::senderLoop);
        }

        void enqueue(byte[] b) {
            boolean dead;
            synchronized (lock) {
                // A client this far behind is effectively gone. Dropping it lets the glasses
                // reconnect and get the current route and state replayed, instead of losing a route.
                dead = queue.size() >= 16;
                if (!dead) {
                    queue.addLast(b);
                    lock.notifyAll();
                }
            }
            if (dead) close();
        }

        void setState(byte[] b) {
            synchronized (lock) {
                latestState = b;
                lock.notifyAll();
            }
        }

        void setAudio(int id, java.util.List<byte[]> chunks) {
            synchronized (lock) {
                audio.clear(); // a newer prompt replaces one still on its way
                audio.addAll(chunks);
                audioId = id;
                inFlight = 0;
                lock.notifyAll();
            }
        }

        void cancelAudio(int id) {
            synchronized (lock) {
                if (audioId == id) audio.clear();
            }
            enqueue(bytes("{\"type\":\"saycancel\",\"id\":" + id + "}"));
        }

        void onAck(int id, int k, int n) {
            synchronized (lock) {
                if (id == audioId && inFlight > 0) inFlight--;
                if (k == n - 1 && id > doneId) doneId = id;
                lock.notifyAll();
            }
        }

        /** True if a single write has been stuck long enough that the link is effectively dead. */
        boolean stalled() {
            long w = writingSince;
            return w != 0 && System.currentTimeMillis() - w > 10000;
        }

        private void senderLoop() {
            try {
                while (!closed) {
                    byte[] b;
                    synchronized (lock) {
                        while (!closed && queue.isEmpty() && latestState == null
                                && (audio.isEmpty() || inFlight >= WINDOW)) lock.wait(2000);
                        if (closed) break;
                        if (!queue.isEmpty()) {
                            b = queue.pollFirst();
                        } else if (latestState != null) {
                            b = latestState;
                            latestState = null;
                        } else if (!audio.isEmpty() && inFlight < WINDOW) {
                            b = audio.pollFirst();
                            inFlight++;
                        } else {
                            continue;
                        }
                    }
                    long t0 = System.currentTimeMillis();
                    writingSince = t0;
                    out.write(b);
                    out.flush();
                    writingSince = 0;
                    long ms = System.currentTimeMillis() - t0;
                    if (b.length > 4000 || ms > 500) Log.i(TAG, "tx " + kind + " " + b.length + " B in " + ms + " ms");
                }
            } catch (Exception ignored) {
            }
            close();
        }

        void close() {
            closed = true;
            synchronized (lock) {
                lock.notifyAll();
            }
            try {
                sock.close();
            } catch (Exception ignored) {
            }
            if (clients.remove(this)) Log.i(TAG, "glasses disconnected (" + kind + ")");
        }
    }

    /** Voice pieces sent but not yet confirmed by the glasses, per link. */
    static final int WINDOW = 2;
    /** Raw bytes of voice per piece (about 0.4 s of speech). */
    static final int CHUNK = 1600;

    final CopyOnWriteArrayList<Client> clients = new CopyOnWriteArrayList<>();
    private volatile boolean running;
    private volatile String routeLine, stateLine;
    private ServerSocket tcpServer;
    private BluetoothServerSocket btServer;
    volatile String btError = "";

    void start() {
        running = true;
        thread("tcp-accept", this::tcpLoop);
        thread("bt-accept", this::btLoop);
        thread("ble-scan", this::bleLoop);
        thread("beacon", this::beaconLoop);
    }

    void stop() {
        running = false;
        closeQuietly(tcpServer);
        closeQuietly(btServer);
        for (Client c : clients) c.close();
    }

    int count(String kind) {
        int n = 0;
        for (Client c : clients) if (c.kind.equals(kind)) n++;
        return n;
    }

    void sendRoute(String line) {
        routeLine = line;
        byte[] b = bytes(line);
        for (Client c : clients) c.enqueue(b);
    }

    void sendState(String line) {
        stateLine = line;
        byte[] b = bytes(line);
        for (Client c : clients) {
            if (c.stalled()) c.close();
            else c.setState(b);
        }
    }

    /** One-off message (voice clip, ping): delivered in order, not replayed to later clients. */
    void sendOnce(String line) {
        byte[] b = bytes(line);
        for (Client c : clients) c.enqueue(b);
    }

    /** A voice clip (IMA ADPCM) to every pair of glasses, in pieces the glasses confirm one by one. */
    void sendAudio(int id, int rate, byte[] adpcm) {
        java.util.List<byte[]> chunks = chunks(id, rate, adpcm);
        for (Client c : clients) c.setAudio(id, chunks);
    }

    static java.util.List<byte[]> chunks(int id, int rate, byte[] adpcm) {
        java.util.List<byte[]> out = new java.util.ArrayList<>();
        int n = Math.max(1, (adpcm.length + CHUNK - 1) / CHUNK);
        for (int k = 0; k < n; k++) {
            int from = k * CHUNK, to = Math.min(adpcm.length, from + CHUNK);
            String d = java.util.Base64.getEncoder().encodeToString(java.util.Arrays.copyOfRange(adpcm, from, to));
            out.add(bytes("{\"type\":\"sayc\",\"id\":" + id + ",\"k\":" + k + ",\"n\":" + n
                    + ",\"rate\":" + rate + ",\"d\":\"" + d + "\"}"));
        }
        return out;
    }

    /** True once some pair of glasses has received the whole clip. */
    boolean delivered(int id) {
        for (Client c : clients) if (c.doneId >= id) return true;
        return false;
    }

    void cancelAudio(int id) {
        for (Client c : clients) c.cancelAudio(id);
    }

    private static byte[] bytes(String line) {
        return (line + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private void onClient(Closeable sock, OutputStream out, java.io.InputStream in, String kind) {
        if (clients.size() >= 4) { // one pair of glasses needs one; refuse connection floods
            closeQuietly(sock);
            return;
        }
        Client c = new Client(sock, out, kind);
        clients.add(c);
        Log.i(TAG, "glasses connected (" + kind + ")");
        String r = routeLine, s = stateLine;
        c.enqueue(bytes("{\"type\":\"hello\",\"v\":2}"));
        if (r != null) c.enqueue(bytes(r));
        if (s != null) c.setState(bytes(s));
        c.start();
        // Drain whatever the glasses send so we notice when the socket dies.
        thread("rx-" + kind, () -> {
            // Read and discard without buffering lines: anything on the same Wi-Fi can connect, and
            // an endless "line" must not be able to run the phone out of memory.
            // Lines are short (hello, a mode picked on the glasses); longer ones are dropped.
            byte[] sink = new byte[1024];
            StringBuilder line = new StringBuilder();
            boolean skip = false;
            try {
                int n;
                while (running && (n = in.read(sink)) >= 0) {
                    for (int i = 0; i < n; i++) {
                        char ch = (char) (sink[i] & 0xFF);
                        if (ch == '\n') {
                            if (!skip) onLine(c, line.toString());
                            line.setLength(0);
                            skip = false;
                        } else if (!skip) {
                            if (line.length() >= 256) {
                                skip = true;
                                line.setLength(0);
                            } else {
                                line.append(ch);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            c.close();
        });
    }

    /** Called with "ride" or "run" when the glasses pick a mode. */
    volatile java.util.function.Consumer<String> onSport;

    private void onLine(Client c, String l) {
        // Plain string checks: the line is untrusted and tiny.
        if (l.contains("\"type\":\"ack\"")) {
            // {"type":"ack","id":12,"k":3,"n":5}: one voice piece arrived.
            int id = intField(l, "id"), k = intField(l, "k"), n = intField(l, "n");
            if (id >= 0 && k >= 0 && n > 0) c.onAck(id, k, n);
            return;
        }
        // {"type":"sport","v":"run"}
        if (!l.contains("\"type\":\"sport\"")) return;
        java.util.function.Consumer<String> cb = onSport;
        if (cb == null) return;
        if (l.contains("\"v\":\"run\"")) cb.accept("run");
        else if (l.contains("\"v\":\"ride\"")) cb.accept("ride");
    }

    /** The non-negative integer after "name": in a short JSON line, or -1. */
    static int intField(String l, String name) {
        int i = l.indexOf("\"" + name + "\":");
        if (i < 0) return -1;
        i += name.length() + 3;
        long v = 0;
        int start = i;
        while (i < l.length() && Character.isDigit(l.charAt(i)) && i - start < 9) v = v * 10 + (l.charAt(i++) - '0');
        return i == start ? -1 : (int) v;
    }

    private void tcpLoop() {
        while (running) {
            try {
                tcpServer = new ServerSocket();
                tcpServer.setReuseAddress(true);
                tcpServer.bind(new java.net.InetSocketAddress(Proto.TCP_PORT));
                while (running) {
                    Socket s = tcpServer.accept();
                    s.setTcpNoDelay(true);
                    s.setKeepAlive(true);
                    onClient(s, s.getOutputStream(), s.getInputStream(), "wifi");
                }
            } catch (Exception e) {
                Log.w(TAG, "tcp server: " + e);
            }
            closeQuietly(tcpServer);
            sleep(3000);
        }
    }

    private void btLoop() {
        while (running) {
            try {
                BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
                if (ad == null) {
                    btError = L.t("手机没有蓝牙", "no Bluetooth on this phone");
                    return;
                }
                if (!ad.isEnabled()) {
                    btError = L.t("蓝牙未打开", "Bluetooth is off");
                    sleep(4000);
                    continue;
                }
                btServer = ad.listenUsingInsecureRfcommWithServiceRecord(Proto.BT_NAME, Proto.BT_UUID);
                btError = "";
                while (running) {
                    BluetoothSocket s = btServer.accept();
                    onClient(s, s.getOutputStream(), s.getInputStream(), "bt");
                }
            } catch (SecurityException e) {
                btError = L.t("没有蓝牙权限", "Bluetooth permission missing");
                sleep(5000);
            } catch (Exception e) {
                if (running) Log.w(TAG, "bt server: " + e);
                sleep(3000);
            }
            closeQuietly(btServer);
        }
    }

    /**
     * Pairing-free Bluetooth: while no glasses are connected, scan for the glasses' Bluetooth LE
     * advertisement and open the L2CAP channel it names.
     */
    private void bleLoop() {
        if (android.os.Build.VERSION.SDK_INT < 29) return; // LE L2CAP channels need Android 10
        while (running) {
            if (!clients.isEmpty()) {
                sleep(2000);
                continue;
            }
            BluetoothLeScanner sc = null;
            ScanCallback cb = null;
            try {
                BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
                sc = ad != null && ad.isEnabled() ? ad.getBluetoothLeScanner() : null;
                if (sc == null) {
                    sleep(4000);
                    continue;
                }
                final Object lock = new Object();
                final ScanResult[] found = new ScanResult[1];
                cb = new ScanCallback() {
                    @Override
                    public void onScanResult(int type, ScanResult r) {
                        synchronized (lock) {
                            if (found[0] == null) found[0] = r;
                            lock.notifyAll();
                        }
                    }

                    @Override
                    public void onScanFailed(int errorCode) {
                        Log.w(TAG, "ble scan failed: " + errorCode);
                    }
                };
                ScanFilter f = new ScanFilter.Builder().setManufacturerData(Proto.BLE_MFR, Proto.BLE_MAGIC).build();
                ScanSettings set = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
                sc.startScan(Collections.singletonList(f), set, cb);
                ScanResult r;
                synchronized (lock) {
                    if (found[0] == null) lock.wait(10000);
                    r = found[0];
                }
                sc.stopScan(cb);
                cb = null;
                byte[] d = r == null || r.getScanRecord() == null ? null
                        : r.getScanRecord().getManufacturerSpecificData(Proto.BLE_MFR);
                int n = Proto.BLE_MAGIC.length;
                if (d != null && d.length >= n + 2 && clients.isEmpty() && running) {
                    int psm = ((d[n] & 0xff) << 8) | (d[n + 1] & 0xff);
                    BluetoothSocket s = r.getDevice().createInsecureL2capChannel(psm);
                    try {
                        s.connect();
                        onClient(s, s.getOutputStream(), s.getInputStream(), "bt");
                    } catch (Exception e) {
                        Log.i(TAG, "ble connect: " + e);
                        closeQuietly(s);
                    }
                }
            } catch (SecurityException e) {
                btError = L.t("没有蓝牙权限", "Bluetooth permission missing");
            } catch (Throwable e) {
                if (running) Log.w(TAG, "ble: " + e);
            } finally {
                try {
                    if (sc != null && cb != null) sc.stopScan(cb);
                } catch (Throwable ignored) {
                }
            }
            sleep(3000); // also keeps us under Android's limit of 5 scan starts per 30 s
        }
    }

    private void beaconLoop() {
        byte[] msg = (Proto.BEACON_PREFIX + Proto.TCP_PORT).getBytes(StandardCharsets.UTF_8);
        DatagramSocket ds = null;
        while (running) {
            try {
                if (ds == null) {
                    ds = new DatagramSocket();
                    ds.setBroadcast(true);
                }
                for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        InetAddress bc = ia.getBroadcast();
                        if (bc == null) continue;
                        try {
                            ds.send(new DatagramPacket(msg, msg.length, bc, Proto.BEACON_PORT));
                        } catch (Exception ignored) {
                        }
                    }
                }
            } catch (Exception e) {
                closeQuietly(ds);
                ds = null;
            }
            sleep(2000);
        }
        closeQuietly(ds);
    }

    private static void thread(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    private static void closeQuietly(Closeable c) {
        try {
            if (c != null) c.close();
        } catch (Exception ignored) {
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
