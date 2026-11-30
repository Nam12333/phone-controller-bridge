package de.controllerbruecke;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Vordergrund-Dienst: findet PS5-, PS4-, Xbox- und Switch-Pro-Controller an USB, liest sie aus (auch bei
 * ausgeschaltetem Bildschirm) und schickt die Eingaben per UDP an den PC.
 */
public class BridgeService extends Service {

    static final int PORT = 39001;
    static final String PREFS = "settings";
    static final String PREF_PC_IP = "pc_ip";
    private static final String CHANNEL_ID = "bridge";
    private static final int NOTIFICATION_ID = 1;
    private static final String ACTION_USB_PERMISSION = "de.controllerbruecke.USB_PERMISSION";

    static volatile BridgeService instance;

    private final Map<String, PadReader> readers = new ConcurrentHashMap<>();
    private final Set<String> permissionRequested = Collections.newSetFromMap(new ConcurrentHashMap<>());

    private UsbManager usb;
    private SharedPreferences prefs;
    private PowerManager.WakeLock wakeLock;
    private final List<WifiManager.WifiLock> wifiLocks = new ArrayList<>();
    private volatile DatagramSocket socket;
    private volatile InetAddress target;
    private volatile boolean manualTarget;
    private volatile boolean stopping;
    private volatile boolean waitingForPermission;
    private volatile String pcName = "";
    private volatile String pcAddress = "";
    private volatile long lastPcReply;
    private volatile long packetsSent;
    private volatile String networkError = "";
    private Thread worker;
    private Thread receiver;

    // Latenzmessung: Ping alle 500 ms, der PC schickt es sofort zurück.
    // Ping (21 Byte): "CB", 1, 4, Nummer (u32), Sendezeit (i64, ns),
    //                 Ø-Ping, Schwankung (u16, 0,1 ms), Verlust (u8, %, 255 = unbekannt)
    // Pong: die ersten 16 Byte zurück, Typ 5.
    private static final int PING_SIZE = 21;
    private static final int PING_RING = 32;   // Zweierpotenz
    private static final int PING_WINDOW = 20; // ausgewertete Pings (10 s)
    private final Object pingLock = new Object();
    private final long[] pingSentAt = new long[PING_RING];
    private final int[] pingSeqAt = new int[PING_RING];
    private final float[] pingRtt = new float[PING_RING];
    private int pingSeq;
    private volatile float latencyAvg = -1, latencyMin = -1, latencyJitter = -1;
    private volatile int latencyLossPct = -1;
    private volatile long lastPongAt;
    private String lastNotificationText = "";

    // ---------------------------------------------------------------- Lebenszyklus

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        usb = (UsbManager) getSystemService(Context.USB_SERVICE);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Controller Bridge", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
        Notification n = buildNotification("Starting …");
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }

        PowerManager pm = getSystemService(PowerManager.class);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ControllerBruecke:bridge");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();

        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        addWifiLock(wm, WifiManager.WIFI_MODE_FULL_HIGH_PERF);
        if (Build.VERSION.SDK_INT >= 29) addWifiLock(wm, WifiManager.WIFI_MODE_FULL_LOW_LATENCY);

        worker = new Thread(this::workLoop, "bridge-worker");
        worker.start();
    }

    @SuppressWarnings("deprecation")
    private void addWifiLock(WifiManager wm, int mode) {
        try {
            WifiManager.WifiLock lock = wm.createWifiLock(mode, "ControllerBruecke:" + mode);
            lock.setReferenceCounted(false);
            lock.acquire();
            wifiLocks.add(lock);
        } catch (Exception ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stopping = true;
        for (PadReader r : readers.values()) r.shutdown();
        for (PadReader r : readers.values()) {
            try {
                r.join(500);
            } catch (InterruptedException ignored) {
            }
        }
        readers.clear();
        if (worker != null) worker.interrupt();
        DatagramSocket s = socket;
        if (s != null) s.close();
        for (WifiManager.WifiLock l : wifiLocks) {
            try {
                l.release();
            } catch (Exception ignored) {
            }
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        instance = null;
        super.onDestroy();
    }

    // ---------------------------------------------------------------- Hauptschleife

    private void workLoop() {
        try {
            DatagramSocket s = new DatagramSocket();
            s.setBroadcast(true);
            s.setTrafficClass(0xB8); // DSCP EF: Router dürfen bevorzugen
            socket = s;
        } catch (IOException e) {
            networkError = "Network error: " + e.getMessage();
            return;
        }
        receiver = new Thread(this::receiveLoop, "bridge-receiver");
        receiver.start();

        long lastDiscovery = 0;
        while (!stopping) {
            try {
                scanUsb();
                long now = SystemClock.uptimeMillis();
                if (now - lastDiscovery >= 2000) {
                    lastDiscovery = now;
                    discover();
                }
                sendPing();
                updateNotification();
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                networkError = "Error: " + e.getMessage();
            }
        }
    }

    private void receiveLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
        } catch (Exception ignored) {
        }
        byte[] buf = new byte[256];
        while (!stopping) {
            DatagramSocket s = socket;
            if (s == null) return;
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                s.receive(p);
            } catch (IOException e) {
                if (stopping) return;
                continue;
            }
            int len = p.getLength();
            if (len >= 16 && buf[0] == 'C' && buf[1] == 'B' && buf[2] == 1 && buf[3] == 5) {
                onPong(buf);
            } else if (len >= 6 && new String(buf, 0, 6, StandardCharsets.US_ASCII).equals("CBHERE")) {
                lastPcReply = SystemClock.uptimeMillis();
                pcAddress = p.getAddress().getHostAddress();
                pcName = len > 7 ? new String(buf, 7, len - 7, StandardCharsets.UTF_8) : "";
                if (!manualTarget) target = p.getAddress();
            } else if (len >= 8 && buf[0] == 'C' && buf[1] == 'B' && buf[2] == 1 && buf[3] == 3) {
                int slot = buf[4] & 0xFF;
                for (PadReader r : readers.values()) {
                    if (r.slot == slot) r.setFeedback(buf[5] & 0xFF, buf[6] & 0xFF, buf[7] & 0xFF);
                }
            }
        }
    }

    private void discover() {
        byte[] msg = "CBDISCOVER".getBytes(StandardCharsets.US_ASCII);
        String manual = prefs.getString(PREF_PC_IP, "").trim();
        if (!manual.isEmpty()) {
            try {
                InetAddress a = InetAddress.getByName(manual);
                manualTarget = true;
                target = a;
                sendRaw(msg, a);
                networkError = "";
            } catch (IOException e) {
                networkError = "PC address \"" + manual + "\" is invalid";
            }
            return;
        }
        manualTarget = false;
        networkError = "";
        for (InetAddress b : broadcastAddresses()) sendRaw(msg, b);
    }

    @SuppressWarnings("deprecation")
    private Set<InetAddress> broadcastAddresses() {
        Set<InetAddress> out = new LinkedHashSet<>();
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            for (Network n : cm.getAllNetworks()) {
                LinkProperties lp = cm.getLinkProperties(n);
                if (lp == null) continue;
                for (LinkAddress la : lp.getLinkAddresses()) {
                    if (!(la.getAddress() instanceof Inet4Address)) continue;
                    int prefix = la.getPrefixLength();
                    if (prefix <= 0 || prefix >= 31) continue;
                    byte[] ip = la.getAddress().getAddress();
                    int addr = ((ip[0] & 0xFF) << 24) | ((ip[1] & 0xFF) << 16) | ((ip[2] & 0xFF) << 8) | (ip[3] & 0xFF);
                    int bcast = addr | (int) (0xFFFFFFFFL >>> prefix);
                    out.add(InetAddress.getByAddress(new byte[]{
                            (byte) (bcast >>> 24), (byte) (bcast >>> 16), (byte) (bcast >>> 8), (byte) bcast}));
                }
            }
            out.add(InetAddress.getByName("255.255.255.255"));
        } catch (Exception ignored) {
        }
        return out;
    }

    // ---------------------------------------------------------------- Latenz

    private void sendPing() {
        InetAddress t = target;
        if (t == null) return;
        byte[] p = new byte[PING_SIZE];
        ByteBuffer bb = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN);
        int seq;
        long now = System.nanoTime();
        synchronized (pingLock) {
            seq = ++pingSeq;
            int i = seq & (PING_RING - 1);
            pingSeqAt[i] = seq;
            pingSentAt[i] = now;
            pingRtt[i] = -1;
            updateLatencyStats();
        }
        bb.put((byte) 'C').put((byte) 'B').put((byte) 1).put((byte) 4);
        bb.putInt(seq).putLong(now);
        bb.putShort(tenths(latencyAvg)).putShort(tenths(latencyJitter));
        bb.put((byte) (latencyLossPct < 0 ? 255 : latencyLossPct));
        sendRaw(p, t);
    }

    private void onPong(byte[] buf) {
        long now = System.nanoTime();
        int seq = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).getInt(4);
        synchronized (pingLock) {
            int i = seq & (PING_RING - 1);
            if (pingSeqAt[i] != seq || pingRtt[i] >= 0) return;  // unbekannt oder doppelt
            pingRtt[i] = (now - pingSentAt[i]) / 1_000_000f;
            lastPongAt = SystemClock.uptimeMillis();
            updateLatencyStats();
        }
    }

    /** Wertet die letzten Pings aus. Nur unter pingLock aufrufen. */
    private void updateLatencyStats() {
        float sum = 0, min = Float.MAX_VALUE, jitterSum = 0, prev = -1;
        int answered = 0, jitterCount = 0, lossTotal = 0, lost = 0;
        for (int seq = pingSeq - PING_WINDOW + 1; seq <= pingSeq; seq++) {
            if (seq <= 0) continue;
            int i = seq & (PING_RING - 1);
            if (pingSeqAt[i] != seq) continue;
            float rtt = pingRtt[i];
            // Verlust nur für Pings zählen, die schon älter als 1 s sind
            if (seq <= pingSeq - 2) {
                lossTotal++;
                if (rtt < 0) lost++;
            }
            if (rtt < 0) continue;
            answered++;
            sum += rtt;
            if (rtt < min) min = rtt;
            if (prev >= 0) {
                jitterSum += Math.abs(rtt - prev);
                jitterCount++;
            }
            prev = rtt;
        }
        latencyAvg = answered > 0 ? sum / answered : -1;
        latencyMin = answered > 0 ? min : -1;
        latencyJitter = jitterCount > 0 ? jitterSum / jitterCount : (answered > 0 ? 0 : -1);
        latencyLossPct = lossTotal > 0 && answered > 0 ? Math.round(100f * lost / lossTotal) : -1;
    }

    private static short tenths(float ms) {
        if (ms < 0) return 0;
        return (short) Math.min(65535, Math.round(ms * 10));
    }

    boolean latencyKnown() {
        return latencyAvg >= 0 && SystemClock.uptimeMillis() - lastPongAt < 3000;
    }

    static String latencyRating(float pingMs) {
        if (pingMs < 8) return "excellent";
        if (pingMs < 15) return "very good";
        if (pingMs < 30) return "good";
        if (pingMs < 60) return "fair – 5 GHz Wi-Fi recommended";
        return "high – move the phone closer to the router, use 5 GHz Wi-Fi";
    }

    private void sendRaw(byte[] data, InetAddress to) {
        DatagramSocket s = socket;
        if (s == null) return;
        try {
            s.send(new DatagramPacket(data, data.length, to, PORT));
        } catch (IOException ignored) {
        }
    }

    /** Wird von den Controller-Threads aufgerufen. */
    void send(byte[] packet) {
        InetAddress t = target;
        if (t == null) return;
        sendRaw(packet, t);
        packetsSent++;
    }

    // ---------------------------------------------------------------- USB

    UsbManager usb() {
        return usb;
    }

    boolean isAttached(UsbDevice d) {
        return usb.getDeviceList().containsKey(d.getDeviceName());
    }

    static boolean isSupported(UsbDevice d) {
        return Ds4Reader.matches(d) || DualSenseReader.matches(d) || SwitchProReader.matches(d)
                || XboxOneReader.matches(d) || Xbox360Reader.matches(d);
    }

    private PadReader newReader(UsbDevice d, int slot) {
        if (DualSenseReader.matches(d)) return new DualSenseReader(this, d, slot);
        if (SwitchProReader.matches(d)) return new SwitchProReader(this, d, slot);
        if (XboxOneReader.matches(d)) return new XboxOneReader(this, d, slot);
        if (Xbox360Reader.matches(d)) return new Xbox360Reader(this, d, slot);
        return new Ds4Reader(this, d, slot);
    }

    private void scanUsb() {
        HashMap<String, UsbDevice> devices = usb.getDeviceList();
        long now = SystemClock.uptimeMillis();

        for (Map.Entry<String, PadReader> e : readers.entrySet()) {
            PadReader r = e.getValue();
            boolean gone = !devices.containsKey(e.getKey());
            boolean deadLongEnough = !r.isAlive() && r.endedAt > 0 && now - r.endedAt > 3000;
            if (gone || deadLongEnough) {
                r.shutdown();
                readers.remove(e.getKey());
            }
        }
        permissionRequested.retainAll(devices.keySet());

        boolean waiting = false;
        for (UsbDevice d : devices.values()) {
            if (!isSupported(d)) continue;
            String key = d.getDeviceName();
            if (readers.containsKey(key)) continue;
            if (!usb.hasPermission(d)) {
                waiting = true;
                if (permissionRequested.add(key)) usb.requestPermission(d, permissionIntent());
                continue;
            }
            PadReader r = newReader(d, freeSlot());
            readers.put(key, r);
            r.start();
        }
        waitingForPermission = waiting;
    }

    private PendingIntent permissionIntent() {
        Intent i = new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName());
        int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
        return PendingIntent.getBroadcast(this, 0, i, flags);
    }

    private int freeSlot() {
        boolean[] used = new boolean[8];
        for (PadReader r : readers.values()) if (r.slot < 8) used[r.slot] = true;
        for (int i = 0; i < used.length; i++) if (!used[i]) return i;
        return readers.size();
    }

    // ---------------------------------------------------------------- Status

    boolean pcConnected() {
        return lastPcReply > 0 && SystemClock.uptimeMillis() - lastPcReply < 7000;
    }

    private List<PadReader> sortedReaders() {
        List<PadReader> list = new ArrayList<>(readers.values());
        list.sort(Comparator.comparingInt(r -> r.slot));
        return list;
    }

    /** Statustext für die Oberfläche. */
    static String describe() {
        BridgeService s = instance;
        if (s == null) return "Stopped.";
        StringBuilder sb = new StringBuilder();
        if (!s.networkError.isEmpty()) {
            sb.append("⚠ ").append(s.networkError).append("\n\n");
        }
        if (s.pcConnected()) {
            sb.append("✔ PC connected: ").append(s.pcName.isEmpty() ? s.pcAddress : s.pcName + " (" + s.pcAddress + ")");
            sb.append("\n\n");
            if (s.latencyKnown()) {
                sb.append(String.format(Locale.US, "⚡ Ping: %.1f ms (%s)\n", s.latencyAvg, latencyRating(s.latencyAvg)));
                sb.append(String.format(Locale.US, "    Input latency ≈ %.1f ms\n", s.latencyAvg / 2));
                sb.append(String.format(Locale.US, "    min %.1f ms · jitter ±%.1f ms", s.latencyMin, s.latencyJitter));
                if (s.latencyLossPct >= 0) sb.append(" · loss ").append(s.latencyLossPct).append("%");
            } else {
                sb.append("⚡ Measuring latency …");
            }
        } else if (s.manualTarget) {
            sb.append("… Sending to ").append(s.prefs.getString(PREF_PC_IP, "")).append(", but the PC program isn't answering.\nIs start-pc-bridge.bat running on the PC?");
        } else {
            sb.append("… Searching for PC on Wi-Fi …\nIs start-pc-bridge.bat running on the PC? Is the phone on the same Wi-Fi?");
        }
        sb.append("\n\n");

        List<PadReader> list = s.sortedReaders();
        if (list.isEmpty()) {
            sb.append(s.waitingForPermission
                    ? "Controller found – please allow USB access in the dialog (tap \"OK\", ideally with \"Always\")."
                    : "No controller found on USB (PS5, PS4, Xbox or Switch Pro).\nConnect the controller to the phone with a cable.");
        } else {
            for (PadReader r : list) {
                sb.append("🎮 Controller ").append(r.slot + 1).append(" (").append(r.kind()).append("): ")
                        .append(r.state).append('\n');
            }
            if (s.waitingForPermission) sb.append("\nAnother controller is waiting for USB permission.");
        }
        sb.append("\n\nPackets sent: ").append(s.packetsSent);
        return sb.toString();
    }

    private String notificationText() {
        int active = 0;
        for (PadReader r : readers.values()) if (r.isAlive()) active++;
        String pc = pcConnected() ? "PC connected" : "searching for PC …";
        String text = active + " Controller · " + pc;
        if (pcConnected() && latencyKnown()) text += " · " + Math.round(latencyAvg) + " ms";
        return text;
    }

    private void updateNotification() {
        String text = notificationText();
        if (text.equals(lastNotificationText)) return;
        lastNotificationText = text;
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, buildNotification(text));
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Controller Bridge active")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .build();
    }
}
