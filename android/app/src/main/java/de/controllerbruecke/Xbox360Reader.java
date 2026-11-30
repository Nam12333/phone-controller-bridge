package de.controllerbruecke;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;

/**
 * Liest einen kabelgebundenen Xbox-360-Controller (und kompatible) aus.
 *
 * Kein HID, sondern ein eigenes Interface (Klasse 0xFF, Unterklasse 0x5D,
 * Protokoll 0x01). Der Eingabereport ist praktisch schon XInput: Tastenbits,
 * Trigger und Sticks stehen 1:1 drin (wie im Linux-Treiber xpad).
 */
final class Xbox360Reader extends PadReader {

    private int ledSent = -1;

    Xbox360Reader(BridgeService service, UsbDevice device, int slot) {
        super(service, device, slot, "xbox360");
    }

    static boolean matches(UsbDevice d) {
        return hasInterface(d, 0xFF, 0x5D, 0x01);
    }

    @Override
    String kind() {
        return "Xbox 360";
    }

    @Override
    boolean isInputInterface(UsbInterface i) {
        return i.getInterfaceClass() == 0xFF && i.getInterfaceSubclass() == 0x5D && i.getInterfaceProtocol() == 0x01;
    }

    @Override
    void writeOutput(int large, int small) {
        if (conn == null || epOut == null) return;
        int player = playerIndex() % 4;
        if (player != ledSent) {
            // Leuchtring: 0x06..0x09 = Segment 1..4 leuchtet dauerhaft
            byte[] led = {0x01, 0x03, (byte) (0x06 + player)};
            if (conn.bulkTransfer(epOut, led, led.length, 100) >= 0) ledSent = player;
        }
        byte[] rumble = {0x00, 0x08, 0x00, (byte) large, (byte) small, 0x00, 0x00, 0x00};
        conn.bulkTransfer(epOut, rumble, rumble.length, 100);
    }

    @Override
    boolean parse(byte[] in, int length, byte[] out) {
        // Typ 0x00, Länge 0x14 = Eingabe; alles andere (z. B. LED-Status) ignorieren
        if (length < 14 || in[0] != 0x00 || in[1] != 0x14) return false;
        int buttons = u16(in, 2) & 0xF7FF;  // Bit 0x0800 ist nicht belegt
        int lt = in[4] & 0xFF, rt = in[5] & 0xFF;
        writeState(out, buttons, lt, rt, s16(in, 6), s16(in, 8), s16(in, 10), s16(in, 12));
        return true;
    }
}
