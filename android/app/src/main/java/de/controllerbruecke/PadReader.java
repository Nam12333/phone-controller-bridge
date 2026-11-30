package de.controllerbruecke;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Process;
import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Gemeinsamer Teil aller Controller-Leser: USB öffnen, Eingaben lesen und
 * im Xbox-360-Format an den PC schicken, Vibration und Spieler-LED vom PC
 * annehmen.
 *
 * Paket (21 Byte, Little Endian): "CB", Version 1, Typ, Slot, Sequenz (u32),
 * Tasten (u16, XInput-Bits), LT (u8), RT (u8), LX, LY, RX, RY (s16).
 */
abstract class PadReader extends Thread {

    static final int PACKET_SIZE = 21;

    // XInput-Tastenbits
    static final int DPAD_UP = 0x0001, DPAD_DOWN = 0x0002, DPAD_LEFT = 0x0004, DPAD_RIGHT = 0x0008;
    static final int START = 0x0010, BACK = 0x0020, LEFT_THUMB = 0x0040, RIGHT_THUMB = 0x0080;
    static final int LEFT_SHOULDER = 0x0100, RIGHT_SHOULDER = 0x0200, GUIDE = 0x0400;
    static final int A = 0x1000, B = 0x2000, X = 0x4000, Y = 0x8000;

    final UsbDevice device;
    final int slot;
    final BridgeService service;

    UsbDeviceConnection conn;
    UsbInterface intf;
    UsbEndpoint epIn;
    UsbEndpoint epOut;

    private volatile boolean stopped;
    volatile int rumbleLarge;
    volatile int rumbleSmall;
    private volatile int led = -1;
    private volatile boolean outputDirty = true;

    volatile String state = "connecting …";
    volatile long endedAt;
    private int seq;

    PadReader(BridgeService service, UsbDevice device, int slot, String threadName) {
        super(threadName + "-slot-" + slot);
        this.service = service;
        this.device = device;
        this.slot = slot;
    }

    /** Kurzer Name für die Anzeige, z. B. "PS4". */
    abstract String kind();

    /** Ist das das Interface, über das der Controller seine Eingaben schickt? Standard: HID. */
    boolean isInputInterface(UsbInterface i) {
        return i.getInterfaceClass() == UsbConstants.USB_CLASS_HID;
    }

    /** Gerätespezifische Einrichtung nach dem Öffnen. false = aufgeben (state setzen). */
    boolean init() {
        return true;
    }

    /**
     * Wertet einen Eingabereport aus und schreibt ihn mit {@link #writeState}
     * ins Paket. false = kein Eingabereport, nichts senden.
     */
    abstract boolean parse(byte[] in, int length, byte[] packet);

    /** Vibration und Spieler-LED an den Controller. */
    abstract void writeOutput(int large, int small);

    /** Wird in jeder Runde der Leseschleife aufgerufen. */
    void tick(long now) {
    }

    void shutdown() {
        stopped = true;
    }

    /** Vibration und Spieler-LED vom PC. */
    void setFeedback(int large, int small, int ledNumber) {
        rumbleLarge = large;
        rumbleSmall = small;
        if (ledNumber >= 0 && ledNumber < 4) led = ledNumber;
        outputDirty = true;
    }

    /** Spielernummer ab 0: vom PC gemeldet, sonst der Slot. */
    int playerIndex() {
        return led >= 0 ? led : slot;
    }

    @Override
    public void run() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
        } catch (Exception ignored) {
        }
        try {
            if (!open()) return;
            if (!init()) return;
            state = "active";
            byte[] buf = new byte[64];
            byte[] packet = new byte[PACKET_SIZE];
            byte[] lastSent = new byte[PACKET_SIZE];
            long lastSendAt = 0;
            int failures = 0;

            while (!stopped) {
                if (outputDirty) {
                    outputDirty = false;
                    writeOutput(rumbleLarge, rumbleSmall);
                }
                tick(SystemClock.uptimeMillis());
                int n = conn.bulkTransfer(epIn, buf, buf.length, 200);
                if (n <= 0) {
                    if (++failures > 25) {
                        if (!service.isAttached(device)) break;
                        failures = 0;
                        SystemClock.sleep(20);
                    }
                    continue;
                }
                failures = 0;
                if (!parse(buf, n, packet)) continue;
                long now = SystemClock.uptimeMillis();
                if (!sameInput(packet, lastSent) || now - lastSendAt >= 50) {
                    putSeq(packet, ++seq);
                    service.send(packet);
                    System.arraycopy(packet, 0, lastSent, 0, PACKET_SIZE);
                    lastSendAt = now;
                }
            }
            state = "disconnected";
        } catch (Exception e) {
            state = "error: " + e.getMessage();
        } finally {
            service.send(disconnectPacket());
            close();
            endedAt = SystemClock.uptimeMillis();
        }
    }

    private boolean open() {
        UsbManager usb = service.usb();
        conn = usb.openDevice(device);
        if (conn == null) {
            state = "no access (USB permission missing)";
            return false;
        }
        for (int i = 0; i < device.getInterfaceCount() && intf == null; i++) {
            UsbInterface candidate = device.getInterface(i);
            if (!isInputInterface(candidate)) continue;
            UsbEndpoint in = null, out = null;
            for (int e = 0; e < candidate.getEndpointCount(); e++) {
                UsbEndpoint ep = candidate.getEndpoint(e);
                if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_INT) continue;
                if (ep.getDirection() == UsbConstants.USB_DIR_IN) in = ep;
                else out = ep;
            }
            if (in != null) {
                intf = candidate;
                epIn = in;
                epOut = out;
            }
        }
        if (intf == null) {
            state = "no controller interface found";
            return false;
        }
        if (!conn.claimInterface(intf, true)) {
            state = "controller is in use by another app";
            return false;
        }
        return true;
    }

    private void close() {
        if (conn == null) return;
        try {
            if (intf != null) {
                writeOutput(0, 0);
                conn.releaseInterface(intf);
            }
        } catch (Exception ignored) {
        }
        conn.close();
        conn = null;
    }

    /** Schreibt Kopf und Zustand ins Paket. Achsen: Xbox-Bereich, oben = positiv. */
    final void writeState(byte[] out, int buttons, int lt, int rt, int lx, int ly, int rx, int ry) {
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        bb.put(0, (byte) 'C').put(1, (byte) 'B').put(2, (byte) 1).put(3, (byte) 1).put(4, (byte) slot);
        bb.putShort(9, (short) buttons);
        bb.put(11, (byte) lt).put(12, (byte) rt);
        bb.putShort(13, (short) clampAxis(lx));
        bb.putShort(15, (short) clampAxis(ly));
        bb.putShort(17, (short) clampAxis(rx));
        bb.putShort(19, (short) clampAxis(ry));
    }

    /** Hat-Switch (0 = oben, im Uhrzeigersinn, 8 = nichts) in D-Pad-Bits. */
    static int dpadFromHat(int hat) {
        switch (hat & 0x0F) {
            case 0: return DPAD_UP;
            case 1: return DPAD_UP | DPAD_RIGHT;
            case 2: return DPAD_RIGHT;
            case 3: return DPAD_DOWN | DPAD_RIGHT;
            case 4: return DPAD_DOWN;
            case 5: return DPAD_DOWN | DPAD_LEFT;
            case 6: return DPAD_LEFT;
            case 7: return DPAD_UP | DPAD_LEFT;
            default: return 0;
        }
    }

    /** 8-Bit-Achse (0..255, Mitte 128) in den Xbox-Bereich. */
    static int axis8(int v) {
        return (int) Math.round(((v & 0xFF) - 127.5) * 257.0);
    }

    static int s16(byte[] d, int at) {
        return (short) ((d[at] & 0xFF) | (d[at + 1] << 8));
    }

    static int u16(byte[] d, int at) {
        return (d[at] & 0xFF) | ((d[at + 1] & 0xFF) << 8);
    }

    /** Sucht ein Interface mit genau dieser Klasse / Unterklasse / Protokoll. */
    static boolean hasInterface(UsbDevice d, int cls, int subclass, int protocol) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface u = d.getInterface(i);
            if (u.getInterfaceClass() == cls && u.getInterfaceSubclass() == subclass
                    && u.getInterfaceProtocol() == protocol) return true;
        }
        return false;
    }

    static int clampAxis(long v) {
        if (v > 32767) return 32767;
        if (v < -32767) return -32767;
        return (int) v;
    }

    private static void putSeq(byte[] p, int seq) {
        ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN).putInt(5, seq);
    }

    private static boolean sameInput(byte[] a, byte[] b) {
        for (int i = 9; i < PACKET_SIZE; i++) if (a[i] != b[i]) return false;
        return a[4] == b[4];
    }

    private byte[] disconnectPacket() {
        byte[] p = new byte[PACKET_SIZE];
        p[0] = 'C';
        p[1] = 'B';
        p[2] = 1;
        p[3] = 2;
        p[4] = (byte) slot;
        return p;
    }
}
