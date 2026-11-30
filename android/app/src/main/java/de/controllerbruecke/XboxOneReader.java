package de.controllerbruecke;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;
import android.os.SystemClock;

/**
 * Liest einen Xbox-One- oder Xbox-Series-X|S-Controller (auch Elite 2 und
 * kompatible Controller von PDP, PowerA usw.) per USB aus.
 *
 * Diese Controller sprechen das Microsoft-Protokoll GIP (Interface-Klasse 0xFF,
 * Unterklasse 0x47, Protokoll 0xD0) und schicken erst Daten, nachdem sie
 * "eingeschaltet" wurden. Die Init-Pakete und das Format folgen dem Linux-Treiber
 * xpad. Pakete: Befehl, Optionen, Sequenznummer, Länge, Nutzdaten.
 */
final class XboxOneReader extends PadReader {

    private static final int CMD_ACK = 0x01, CMD_POWER = 0x05, CMD_VIRTUAL_KEY = 0x07;
    private static final int CMD_RUMBLE = 0x09, CMD_INPUT = 0x20;
    private static final int OPT_INTERNAL = 0x20, OPT_ACK = 0x10;

    // Init-Pakete aus xpad (Byte 2 = Sequenznummer, wird beim Senden gesetzt)
    private static final byte[] POWER_ON = {0x05, 0x20, 0x00, 0x01, 0x00};
    private static final byte[] S_INIT = {0x05, 0x20, 0x00, 0x0F, 0x06};
    private static final byte[] ELITE2_EXTRA_INPUT = {0x4D, 0x10, 0x01, 0x02, 0x07, 0x00};
    private static final byte[] HORI_ACK_ID = {0x01, 0x20, 0x00, 0x09, 0x00, 0x04, 0x20, 0x3A, 0x00, 0x00, 0x00, (byte) 0x80, 0x00};
    private static final byte[] PDP_LED_ON = {0x0A, 0x20, 0x00, 0x03, 0x00, 0x01, 0x14};
    private static final byte[] PDP_AUTH = {0x06, 0x20, 0x00, 0x02, 0x01, 0x00};
    private static final byte[] POWERA_RUMBLE_BEGIN = {0x09, 0x00, 0x00, 0x09, 0x00, 0x0F, 0x00, 0x00, 0x1D, 0x1D, (byte) 0xFF, 0x00, 0x00};
    private static final byte[] POWERA_RUMBLE_END = {0x09, 0x00, 0x00, 0x09, 0x00, 0x0F, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};

    private int outSeq = 1;
    private boolean guide;
    private boolean haveInput;
    private int buttons, lt, rt, lx, ly, rx, ry;

    XboxOneReader(BridgeService service, UsbDevice device, int slot) {
        super(service, device, slot, "xboxone");
    }

    static boolean matches(UsbDevice d) {
        return hasInterface(d, 0xFF, 0x47, 0xD0);
    }

    @Override
    String kind() {
        return "Xbox";
    }

    @Override
    boolean isInputInterface(UsbInterface i) {
        return i.getInterfaceClass() == 0xFF && i.getInterfaceSubclass() == 0x47 && i.getInterfaceProtocol() == 0xD0;
    }

    @Override
    boolean init() {
        if (epOut == null) {
            state = "no output endpoint (controller not supported)";
            return false;
        }
        int vid = device.getVendorId(), pid = device.getProductId();
        // Reihenfolge wie in xpad
        if ((vid == 0x0E6F && pid == 0x0165) || (vid == 0x0F0D && pid == 0x0067)) sendGip(HORI_ACK_ID);
        sendGip(POWER_ON);
        if (vid == 0x045E && (pid == 0x02EA || pid == 0x0B00)) sendGip(S_INIT);   // Xbox One S, Elite 2
        if (vid == 0x045E && pid == 0x0B00) sendGip(ELITE2_EXTRA_INPUT);
        if (vid == 0x0E6F) {   // PDP
            sendGip(PDP_LED_ON);
            sendGip(PDP_AUTH);
        }
        if (vid == 0x24C6 && (pid == 0x541A || pid == 0x542A || pid == 0x543A)) {   // PowerA
            sendGip(POWERA_RUMBLE_BEGIN);
            sendGip(POWERA_RUMBLE_END);
        }
        SystemClock.sleep(20);
        return true;
    }

    private void sendGip(byte[] template) {
        byte[] p = template.clone();
        p[2] = (byte) outSeq++;
        if (outSeq > 0xFF) outSeq = 1;
        conn.bulkTransfer(epOut, p, p.length, 100);
    }

    @Override
    void writeOutput(int large, int small) {
        if (conn == null || epOut == null) return;
        // Xbox One hat keine Spieler-LEDs, nur Vibration. Stärke 0..100.
        byte[] p = {CMD_RUMBLE, 0x00, 0x00, 0x09, 0x00, 0x0F, 0x00, 0x00,
                (byte) (large * 100 / 255),  // linker (starker) Motor
                (byte) (small * 100 / 255),  // rechter (schwacher) Motor
                (byte) 0xFF, 0x00, (byte) 0xFF};
        sendGip(p);
    }

    @Override
    boolean parse(byte[] in, int length, byte[] out) {
        if (length < 4) return false;
        int cmd = in[0] & 0xFF;

        if (cmd == CMD_VIRTUAL_KEY && length >= 5) {
            // Xbox-Taste kommt als eigenes Paket und will (je nach Controller) bestätigt werden
            if ((in[1] & 0xFF) == (OPT_ACK | OPT_INTERNAL)) {
                byte[] ack = {CMD_ACK, OPT_INTERNAL, in[2], 0x09, 0x00, CMD_VIRTUAL_KEY, OPT_INTERNAL, 0x02,
                        0x00, 0x00, 0x00, 0x00, 0x00};
                if (conn != null && epOut != null) conn.bulkTransfer(epOut, ack, ack.length, 100);
            }
            guide = (in[4] & 0x01) != 0;
            if (!haveInput) return false;
        } else if (cmd == CMD_INPUT && length >= 18) {
            int b4 = in[4] & 0xFF, b5 = in[5] & 0xFF;
            int b = 0;
            if ((b4 & 0x04) != 0) b |= START;   // Menü
            if ((b4 & 0x08) != 0) b |= BACK;    // Ansicht
            if ((b4 & 0x10) != 0) b |= A;
            if ((b4 & 0x20) != 0) b |= B;
            if ((b4 & 0x40) != 0) b |= X;
            if ((b4 & 0x80) != 0) b |= Y;
            if ((b5 & 0x01) != 0) b |= DPAD_UP;
            if ((b5 & 0x02) != 0) b |= DPAD_DOWN;
            if ((b5 & 0x04) != 0) b |= DPAD_LEFT;
            if ((b5 & 0x08) != 0) b |= DPAD_RIGHT;
            if ((b5 & 0x10) != 0) b |= LEFT_SHOULDER;
            if ((b5 & 0x20) != 0) b |= RIGHT_SHOULDER;
            if ((b5 & 0x40) != 0) b |= LEFT_THUMB;
            if ((b5 & 0x80) != 0) b |= RIGHT_THUMB;
            buttons = b;
            lt = Math.min(255, u16(in, 6) >> 2);   // 0..1023
            rt = Math.min(255, u16(in, 8) >> 2);
            lx = s16(in, 10);   // Sticks schon im Xbox-Bereich, oben = positiv
            ly = s16(in, 12);
            rx = s16(in, 14);
            ry = s16(in, 16);
            haveInput = true;
        } else {
            return false;   // Ankündigung, Status, Akku usw.
        }

        writeState(out, buttons | (guide ? GUIDE : 0), lt, rt, lx, ly, rx, ry);
        return true;
    }
}
