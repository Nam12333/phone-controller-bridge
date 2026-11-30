package de.controllerbruecke;

import android.hardware.usb.UsbDevice;

/**
 * Liest einen per USB angeschlossenen PS5-Controller (DualSense, DualSense Edge) aus.
 *
 * Aufbau wie beim Linux-Treiber hid-playstation und bei SDL: Eingabereport 0x01
 * (64 Byte), Ausgabereport 0x02 (63 Byte) für Vibration, Lichtleiste und
 * Spieler-LEDs. Per USB ist keine Prüfsumme nötig.
 */
final class DualSenseReader extends PadReader {

    static final int PID_DUALSENSE = 0x0CE6;
    static final int PID_DUALSENSE_EDGE = 0x0DF2;

    private static final int OUTPUT_SIZE = 63;

    // Ausgabereport, Byte-Positionen inkl. Report-ID
    private static final int FLAG0 = 1, FLAG1 = 2, MOTOR_RIGHT = 3, MOTOR_LEFT = 4;
    private static final int FLAG2 = 39, LIGHTBAR_SETUP = 42, PLAYER_LEDS = 44, RED = 45, GREEN = 46, BLUE = 47;

    private static final int FLAG0_COMPATIBLE_VIBRATION = 0x01, FLAG0_HAPTICS_SELECT = 0x02;
    private static final int FLAG1_LIGHTBAR = 0x04, FLAG1_PLAYER_LEDS = 0x10;
    private static final int FLAG2_LIGHTBAR_SETUP = 0x02, FLAG2_COMPATIBLE_VIBRATION2 = 0x04;
    private static final int LIGHTBAR_SETUP_LIGHT_OUT = 0x02;

    // Wie beim PS4-Controller: blau, rot, grün, pink
    private static final int[] COLORS = {0x000050, 0x500000, 0x005000, 0x400025};
    // Spieler-LEDs unter dem Touchpad (5 Stück), Muster wie an der PS5
    private static final int[] PLAYER_PATTERN = {0x04, 0x0A, 0x15, 0x1B};

    /** Ab Firmware 2.24 gibt es die verbesserte Vibrations-Emulation (wie SDL). */
    private boolean vibrationV2 = true;

    DualSenseReader(BridgeService service, UsbDevice device, int slot) {
        super(service, device, slot, "dualsense");
    }

    static boolean matches(UsbDevice d) {
        if (d.getVendorId() != 0x054C) return false;
        int pid = d.getProductId();
        return pid == PID_DUALSENSE || pid == PID_DUALSENSE_EDGE;
    }

    @Override
    String kind() {
        return device.getProductId() == PID_DUALSENSE_EDGE ? "PS5 Edge" : "PS5";
    }

    @Override
    boolean init() {
        readFirmwareVersion();
        // Lichtleiste freigeben: Nach dem Einstecken läuft sonst die Start-Animation weiter
        byte[] r = new byte[OUTPUT_SIZE];
        r[0] = 0x02;
        r[FLAG2] = FLAG2_LIGHTBAR_SETUP;
        r[LIGHTBAR_SETUP] = LIGHTBAR_SETUP_LIGHT_OUT;
        send(r);
        return true;
    }

    /** Feature-Report 0x20 (Firmware-Info), Update-Version an Byte 44. */
    private void readFirmwareVersion() {
        byte[] buf = new byte[64];
        int n = conn.controlTransfer(0xA1, 0x01, 0x0320, intf.getId(), buf, buf.length, 200);
        if (n >= 46 && (buf[0] & 0xFF) == 0x20) {
            vibrationV2 = u16(buf, 44) >= 0x0224;
        }
        // Unbekannt: v2 annehmen. Aktuelle Controller haben aktuelle Firmware,
        // und die PS5 aktualisiert sie automatisch.
    }

    @Override
    void writeOutput(int large, int small) {
        if (conn == null || intf == null) return;
        byte[] r = new byte[OUTPUT_SIZE];
        r[0] = 0x02;
        r[FLAG0] = FLAG0_HAPTICS_SELECT;
        if (vibrationV2) {
            r[FLAG2] = FLAG2_COMPATIBLE_VIBRATION2;
            r[MOTOR_LEFT] = (byte) large;
            r[MOTOR_RIGHT] = (byte) small;
        } else {
            // Alte Firmware vibriert sonst deutlich stärker als ein Xbox-Controller
            r[FLAG0] |= FLAG0_COMPATIBLE_VIBRATION;
            r[MOTOR_LEFT] = (byte) (large >> 1);
            r[MOTOR_RIGHT] = (byte) (small >> 1);
        }
        int player = playerIndex() % COLORS.length;
        r[FLAG1] = FLAG1_LIGHTBAR | FLAG1_PLAYER_LEDS;
        r[PLAYER_LEDS] = (byte) PLAYER_PATTERN[player];
        int c = COLORS[player];
        r[RED] = (byte) (c >> 16);
        r[GREEN] = (byte) (c >> 8);
        r[BLUE] = (byte) c;
        send(r);
    }

    private void send(byte[] r) {
        if (epOut != null) {
            conn.bulkTransfer(epOut, r, r.length, 100);
        } else {
            conn.controlTransfer(0x21, 0x09, 0x0202, intf.getId(), r, r.length, 100);
        }
    }

    @Override
    boolean parse(byte[] in, int length, byte[] out) {
        if (length < 11 || in[0] != 0x01) return false;
        int lx = in[1], ly = in[2], rx = in[3], ry = in[4];
        int lt = in[5] & 0xFF, rt = in[6] & 0xFF;
        int b0 = in[8] & 0xFF, b1 = in[9] & 0xFF, b2 = in[10] & 0xFF;

        int buttons = dpadFromHat(b0);
        if ((b0 & 0x10) != 0) buttons |= X;   // Quadrat
        if ((b0 & 0x20) != 0) buttons |= A;   // Kreuz
        if ((b0 & 0x40) != 0) buttons |= B;   // Kreis
        if ((b0 & 0x80) != 0) buttons |= Y;   // Dreieck
        if ((b1 & 0x01) != 0) buttons |= LEFT_SHOULDER;
        if ((b1 & 0x02) != 0) buttons |= RIGHT_SHOULDER;
        if ((b1 & 0x10) != 0) buttons |= BACK;   // Create
        if ((b1 & 0x20) != 0) buttons |= START;  // Options
        if ((b1 & 0x40) != 0) buttons |= LEFT_THUMB;
        if ((b1 & 0x80) != 0) buttons |= RIGHT_THUMB;
        if ((b2 & 0x01) != 0) buttons |= GUIDE;  // PS-Taste
        if ((b2 & 0x02) != 0) buttons |= BACK;   // Touchpad-Klick

        writeState(out, buttons, lt, rt, axis8(lx), -axis8(ly), axis8(rx), -axis8(ry));  // Xbox: oben = positiv
        return true;
    }
}
