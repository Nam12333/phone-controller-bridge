package de.controllerbruecke;

import android.hardware.usb.UsbDevice;

/** Liest einen per USB angeschlossenen DualShock 4 aus. */
final class Ds4Reader extends PadReader {

    // Lichtleisten-Farben pro Spieler: blau, rot, grün, pink
    private static final int[] COLORS = {0x000050, 0x500000, 0x005000, 0x400025};

    Ds4Reader(BridgeService service, UsbDevice device, int slot) {
        super(service, device, slot, "ds4");
    }

    static boolean matches(UsbDevice d) {
        if (d.getVendorId() != 0x054C) return false;
        int pid = d.getProductId();
        return pid == 0x05C4 || pid == 0x09CC || pid == 0x0BA0;
    }

    @Override
    String kind() {
        return "PS4";
    }

    /** DS4-Ausgabereport: Vibration und Lichtleiste. */
    @Override
    void writeOutput(int large, int small) {
        if (conn == null || intf == null) return;
        byte[] r = new byte[32];
        r[0] = 0x05;
        r[1] = 0x07;          // Vibration + Lichtleiste + Blinken setzen
        r[2] = 0x04;
        r[4] = (byte) small;  // rechter (schwacher) Motor
        r[5] = (byte) large;  // linker (starker) Motor
        int c = COLORS[playerIndex() % COLORS.length];
        r[6] = (byte) (c >> 16);
        r[7] = (byte) (c >> 8);
        r[8] = (byte) c;
        if (epOut != null) {
            conn.bulkTransfer(epOut, r, r.length, 100);
        } else {
            conn.controlTransfer(0x21, 0x09, 0x0205, intf.getId(), r, r.length, 100);
        }
    }

    @Override
    boolean parse(byte[] in, int length, byte[] out) {
        if (length < 10 || in[0] != 0x01) return false;
        int lx = in[1] & 0xFF, ly = in[2] & 0xFF, rx = in[3] & 0xFF, ry = in[4] & 0xFF;
        int b5 = in[5] & 0xFF, b6 = in[6] & 0xFF, b7 = in[7] & 0xFF;
        int lt = in[8] & 0xFF, rt = in[9] & 0xFF;

        int buttons = dpadFromHat(b5);
        if ((b5 & 0x10) != 0) buttons |= X;   // Quadrat
        if ((b5 & 0x20) != 0) buttons |= A;   // Kreuz
        if ((b5 & 0x40) != 0) buttons |= B;   // Kreis
        if ((b5 & 0x80) != 0) buttons |= Y;   // Dreieck
        if ((b6 & 0x01) != 0) buttons |= LEFT_SHOULDER;
        if ((b6 & 0x02) != 0) buttons |= RIGHT_SHOULDER;
        if ((b6 & 0x10) != 0) buttons |= BACK;   // Share
        if ((b6 & 0x20) != 0) buttons |= START;  // Options
        if ((b6 & 0x40) != 0) buttons |= LEFT_THUMB;
        if ((b6 & 0x80) != 0) buttons |= RIGHT_THUMB;
        if ((b7 & 0x01) != 0) buttons |= GUIDE;  // PS-Taste
        if ((b7 & 0x02) != 0) buttons |= BACK;   // Touchpad-Klick

        writeState(out, buttons, lt, rt, axis8(lx), -axis8(ly), axis8(rx), -axis8(ry));  // Xbox: oben = positiv
        return true;
    }
}
