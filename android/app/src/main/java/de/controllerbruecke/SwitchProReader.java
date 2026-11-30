package de.controllerbruecke;

import android.hardware.usb.UsbDevice;
import android.os.SystemClock;

/**
 * Liest einen per USB angeschlossenen Nintendo Switch Pro Controller (Switch 1)
 * aus.
 *
 * Ablauf wie bei SDL und dem Linux-Treiber hid-nintendo: USB-Handshake
 * (0x80-Befehle), danach Unterbefehle im Report 0x01: Eingabemodus 0x30,
 * Stick-Kalibrierung aus dem SPI-Speicher lesen, Vibration an, Spieler-LEDs.
 * Die Tasten werden nach ihrer Lage auf Xbox abgebildet: unten = A, rechts = B,
 * links = X, oben = Y (wie beim PS4-Controller).
 */
final class SwitchProReader extends PadReader {

    private static final int USB_PACKET = 64;

    // Report 0x30: Tasten rechts (Byte 3), Mitte (Byte 4), links (Byte 5)
    private static final int R_Y = 0x01, R_X = 0x02, R_B = 0x04, R_A = 0x08, R_R = 0x40, R_ZR = 0x80;
    private static final int M_MINUS = 0x01, M_PLUS = 0x02, M_RSTICK = 0x04, M_LSTICK = 0x08, M_HOME = 0x10;
    private static final int L_DOWN = 0x01, L_UP = 0x02, L_RIGHT = 0x04, L_LEFT = 0x08, L_L = 0x40, L_ZL = 0x80;

    private static final byte[] NEUTRAL_RUMBLE = {0x00, 0x01, 0x40, 0x40, 0x00, 0x01, 0x40, 0x40};

    private final byte[] reply = new byte[USB_PACKET];
    private int counter;
    private int ledsSent = -1;
    private long lastRumbleAt;
    private int rumbleSentLarge = -1, rumbleSentSmall = -1;

    private final Stick left = new Stick();
    private final Stick right = new Stick();

    SwitchProReader(BridgeService service, UsbDevice device, int slot) {
        super(service, device, slot, "switchpro");
    }

    static boolean matches(UsbDevice d) {
        return d.getVendorId() == 0x057E && d.getProductId() == 0x2009;
    }

    @Override
    String kind() {
        return "Switch Pro";
    }

    // ---------------------------------------------------------------- Einrichtung

    @Override
    boolean init() {
        if (epOut == null) {
            state = "no output endpoint (controller not supported)";
            return false;
        }
        drain();
        // Status (manche Nachbauten antworten nicht, das ist in Ordnung)
        usbCommand(0x01, true);
        if (!usbCommand(0x02, true)) {
            state = "handshake failed – replug the cable";
            return false;
        }
        usbCommand(0x03, true);   // schnelle Verbindung
        usbCommand(0x02, true);   // nach dem Umschalten erneut
        usbCommand(0x04, false);  // nur noch USB, kein Bluetooth-Timeout
        SystemClock.sleep(50);

        subcommand(0x03, new byte[]{0x30});  // Eingabemodus: voller Report 0x30, alle 8 ms
        readCalibration();
        subcommand(0x48, new byte[]{0x01});  // Vibration an
        sendLeds(playerIndex());
        return true;
    }

    private void readCalibration() {
        boolean leftOk = false, rightOk = false;
        // Eigene Kalibrierung des Spielers (Systemeinstellungen der Switch), falls vorhanden
        byte[] user = spiRead(0x8010, 0x16);
        if (user != null) {
            if ((user[0] & 0xFF) == 0xB2 && (user[1] & 0xFF) == 0xA1) leftOk = left.parseLeft(user, 2);
            if ((user[11] & 0xFF) == 0xB2 && (user[12] & 0xFF) == 0xA1) rightOk = right.parseRight(user, 13);
        }
        // Werkskalibrierung
        if (!leftOk || !rightOk) {
            byte[] factory = spiRead(0x603D, 0x12);
            if (factory != null) {
                if (!leftOk) leftOk = left.parseLeft(factory, 0);
                if (!rightOk) rightOk = right.parseRight(factory, 9);
            }
        }
        if (!leftOk) left.fallback();
        if (!rightOk) right.fallback();
    }

    /** Liest bis zu 0x1D Byte aus dem SPI-Speicher des Controllers, null bei Fehler. */
    private byte[] spiRead(int address, int length) {
        byte[] args = {
                (byte) address, (byte) (address >> 8), (byte) (address >> 16), (byte) (address >> 24),
                (byte) length};
        for (int attempt = 0; attempt < 3; attempt++) {
            if (!subcommand(0x10, args)) continue;
            int replyAddress = (reply[15] & 0xFF) | (reply[16] & 0xFF) << 8
                    | (reply[17] & 0xFF) << 16 | (reply[18] & 0xFF) << 24;
            if (replyAddress != address || (reply[19] & 0xFF) != length) continue;
            byte[] data = new byte[length];
            System.arraycopy(reply, 20, data, 0, length);
            return data;
        }
        return null;
    }

    /** 0x80-Befehl; wartet auf die Antwort 0x81 <Befehl>, wenn verlangt. */
    private boolean usbCommand(int command, boolean waitForReply) {
        byte[] p = new byte[USB_PACKET];
        p[0] = (byte) 0x80;
        p[1] = (byte) command;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (conn.bulkTransfer(epOut, p, p.length, 100) < 0) continue;
            if (!waitForReply) return true;
            if (awaitReply(0x81, 1, command)) return true;
        }
        return false;
    }

    /** Unterbefehl im Report 0x01; wartet auf die Antwort 0x21 (in {@link #reply}). */
    private boolean subcommand(int id, byte[] args) {
        byte[] p = new byte[USB_PACKET];
        p[0] = 0x01;
        System.arraycopy(NEUTRAL_RUMBLE, 0, p, 2, 8);
        p[10] = (byte) id;
        System.arraycopy(args, 0, p, 11, args.length);
        for (int attempt = 0; attempt < 3; attempt++) {
            p[1] = (byte) (counter++ & 0x0F);
            if (conn.bulkTransfer(epOut, p, p.length, 100) < 0) continue;
            if (awaitReply(0x21, 14, id)) return true;
        }
        return false;
    }

    /** Liest bis zu 500 ms, bis ein Report mit reply[0] == type und reply[at] == value kommt. */
    private boolean awaitReply(int type, int at, int value) {
        long until = SystemClock.uptimeMillis() + 500;
        while (SystemClock.uptimeMillis() < until) {
            int n = conn.bulkTransfer(epIn, reply, reply.length, 100);
            if (n > at && (reply[0] & 0xFF) == type && (reply[at] & 0xFF) == value) return true;
        }
        return false;
    }

    private void drain() {
        for (int i = 0; i < 10; i++) {
            if (conn.bulkTransfer(epIn, reply, reply.length, 20) <= 0) return;
        }
    }

    // ---------------------------------------------------------------- Ausgabe

    /** Spieler-LEDs wie an der Switch: Spieler 1 = eine LED, 2 = zwei, … */
    private void sendLeds(int player) {
        int mask = (1 << (Math.min(player, 3) + 1)) - 1;
        byte[] p = new byte[USB_PACKET];
        p[0] = 0x01;
        p[1] = (byte) (counter++ & 0x0F);
        System.arraycopy(NEUTRAL_RUMBLE, 0, p, 2, 8);
        p[10] = 0x30;
        p[11] = (byte) mask;
        conn.bulkTransfer(epOut, p, p.length, 100);
        ledsSent = player;
    }

    @Override
    void writeOutput(int large, int small) {
        if (conn == null || epOut == null) return;
        if (playerIndex() != ledsSent) sendLeds(playerIndex());
        sendRumble(large, small);
    }

    @Override
    void tick(long now) {
        // Der Controller hält eine Vibration nicht von selbst: regelmäßig erneuern.
        if ((rumbleLarge > 0 || rumbleSmall > 0) && now - lastRumbleAt >= 50) {
            sendRumble(rumbleLarge, rumbleSmall);
        }
    }

    private void sendRumble(int large, int small) {
        long now = SystemClock.uptimeMillis();
        if (large == 0 && small == 0 && rumbleSentLarge == 0 && rumbleSentSmall == 0) return;
        byte[] p = new byte[USB_PACKET];
        p[0] = 0x10;
        p[1] = (byte) (counter++ & 0x0F);
        // Großer Motor (Xbox links) -> tiefes Band, kleiner Motor -> hohes Band, beide Seiten gleich
        encodeRumble(p, 2, large, small);
        encodeRumble(p, 6, large, small);
        conn.bulkTransfer(epOut, p, p.length, 50);
        rumbleSentLarge = large;
        rumbleSentSmall = small;
        lastRumbleAt = now;
    }

    /**
     * HD-Rumble mit festen Frequenzen (tief 160 Hz, hoch 320 Hz), Stärke 0..255.
     * Kodierung nach dekuNukem/Nintendo_Switch_Reverse_Engineering.
     */
    private static void encodeRumble(byte[] p, int at, int lowStrength, int highStrength) {
        int lowAmp = encodeAmplitude(lowStrength / 255.0);
        int highAmp = encodeAmplitude(highStrength / 255.0);
        int hf = 0x0100;                 // 320 Hz: (round(log2(32) * 32) - 0x60) * 4
        int lf = 0x40;                   // 160 Hz: round(log2(16) * 32) - 0x40
        int hfAmp = highAmp * 2;
        int lfAmp = lowAmp / 2 + 64;
        p[at] = (byte) (hf & 0xFF);
        p[at + 1] = (byte) (hfAmp + ((hf >> 8) & 0xFF));
        p[at + 2] = (byte) (lf + ((lfAmp >> 8) & 0xFF));
        p[at + 3] = (byte) (lfAmp & 0xFF);
    }

    private static int encodeAmplitude(double amp) {
        if (amp <= 0) return 0;
        if (amp > 1) amp = 1;
        double e;
        if (amp > 0.23) e = log2(amp * 8.7) * 32;
        else if (amp > 0.12) e = log2(amp * 17) * 16;
        else e = amp / 0.12 * 16;
        int r = (int) Math.round(e);
        if (r < 0) r = 0;
        if (r > 100) r = 100;
        return r & ~1;  // gerade halten, damit die tiefe Stärke kein Bit verliert
    }

    private static double log2(double v) {
        return Math.log(v) / Math.log(2);
    }

    // ---------------------------------------------------------------- Eingabe

    @Override
    boolean parse(byte[] in, int length, byte[] out) {
        int type = in[0] & 0xFF;
        // 0x30 = Eingabe, 0x21 = Antwort auf Unterbefehl (enthält ebenfalls die Eingabe)
        if ((type != 0x30 && type != 0x21) || length < 12) return false;
        int r = in[3] & 0xFF, m = in[4] & 0xFF, l = in[5] & 0xFF;

        int buttons = 0;
        if ((r & R_B) != 0) buttons |= A;   // unten
        if ((r & R_A) != 0) buttons |= B;   // rechts
        if ((r & R_Y) != 0) buttons |= X;   // links
        if ((r & R_X) != 0) buttons |= Y;   // oben
        if ((r & R_R) != 0) buttons |= RIGHT_SHOULDER;
        if ((l & L_L) != 0) buttons |= LEFT_SHOULDER;
        if ((m & M_MINUS) != 0) buttons |= BACK;
        if ((m & M_PLUS) != 0) buttons |= START;
        if ((m & M_LSTICK) != 0) buttons |= LEFT_THUMB;
        if ((m & M_RSTICK) != 0) buttons |= RIGHT_THUMB;
        if ((m & M_HOME) != 0) buttons |= GUIDE;
        if ((l & L_UP) != 0) buttons |= DPAD_UP;
        if ((l & L_DOWN) != 0) buttons |= DPAD_DOWN;
        if ((l & L_LEFT) != 0) buttons |= DPAD_LEFT;
        if ((l & L_RIGHT) != 0) buttons |= DPAD_RIGHT;
        int lt = (l & L_ZL) != 0 ? 255 : 0;
        int rt = (r & R_ZR) != 0 ? 255 : 0;

        int lxRaw = (in[6] & 0xFF) | ((in[7] & 0x0F) << 8);
        int lyRaw = ((in[7] & 0xFF) >> 4) | ((in[8] & 0xFF) << 4);
        int rxRaw = (in[9] & 0xFF) | ((in[10] & 0x0F) << 8);
        int ryRaw = ((in[10] & 0xFF) >> 4) | ((in[11] & 0xFF) << 4);

        // Switch: oben = größerer Wert, wie bei Xbox
        writeState(out, buttons, lt, rt,
                left.scaleX(lxRaw), left.scaleY(lyRaw),
                right.scaleX(rxRaw), right.scaleY(ryRaw));
        return true;
    }

    /** Kalibrierung eines Sticks: Mitte und Weg nach oben/unten je Achse (12 Bit). */
    private static final class Stick {
        int cx, cy, xAbove, xBelow, yAbove, yBelow;

        /** Linker Stick: max über Mitte, Mitte, min unter Mitte. */
        boolean parseLeft(byte[] d, int o) {
            xAbove = lo(d, o);
            yAbove = hi(d, o);
            cx = lo(d, o + 3);
            cy = hi(d, o + 3);
            xBelow = lo(d, o + 6);
            yBelow = hi(d, o + 6);
            return plausible();
        }

        /** Rechter Stick: Mitte, min unter Mitte, max über Mitte. */
        boolean parseRight(byte[] d, int o) {
            cx = lo(d, o);
            cy = hi(d, o);
            xBelow = lo(d, o + 3);
            yBelow = hi(d, o + 3);
            xAbove = lo(d, o + 6);
            yAbove = hi(d, o + 6);
            return plausible();
        }

        void fallback() {
            cx = cy = 2048;
            xAbove = xBelow = yAbove = yBelow = 1400;
        }

        private boolean plausible() {
            return inRange(cx, 1000, 3100) && inRange(cy, 1000, 3100)
                    && inRange(xAbove, 400, 2047) && inRange(xBelow, 400, 2047)
                    && inRange(yAbove, 400, 2047) && inRange(yBelow, 400, 2047);
        }

        private static boolean inRange(int v, int min, int max) {
            return v >= min && v <= max;
        }

        private static int lo(byte[] d, int o) {
            return ((d[o + 1] & 0xFF) << 8 & 0xF00) | (d[o] & 0xFF);
        }

        private static int hi(byte[] d, int o) {
            return ((d[o + 2] & 0xFF) << 4) | ((d[o + 1] & 0xFF) >> 4);
        }

        int scaleX(int raw) {
            return scale(raw, cx, xAbove, xBelow);
        }

        int scaleY(int raw) {
            return scale(raw, cy, yAbove, yBelow);
        }

        private static int scale(int raw, int center, int above, int below) {
            int d = raw - center;
            double v = d >= 0 ? d * 32767.0 / above : d * 32767.0 / below;
            return clampAxis(Math.round(v));
        }
    }
}
