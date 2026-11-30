"""Controller-Brücke (PC-Teil).

Empfängt Controller-Eingaben von der Android-App über UDP und erzeugt dafür
virtuelle Xbox-360-Controller (ViGEmBus). Vibration und Spieler-LED gehen
zurück ans Handy. Außerdem wird die APK zum Herunterladen bereitgestellt.
"""

import http.server
import os
import socket
import struct
import sys
import threading
import time

try:
    import vgamepad as vg
except Exception as exc:  # ViGEmBus fehlt oder ist kaputt
    print("The virtual controller driver (ViGEmBus) is not ready:")
    print(f"  {exc}")
    print()
    print("Fix: restart the PC. If that doesn't help, reinstall ViGEmBus:")
    print("  winget install ViGEm.ViGEmBus")
    input("Press Enter to close ...")
    sys.exit(1)

PORT = 39001
TIMEOUT_S = 5.0

# Paketformat (Little Endian), siehe Ds4Reader.java:
# "CB", Version, Typ (1=Zustand, 2=getrennt), Slot, Sequenz, Tasten,
# LT, RT, LX, LY, RX, RY
STATE = struct.Struct("<2sBBBIHBBhhhh")
FEEDBACK = struct.Struct("<2sBBBBBB")  # "CB", 1, 3, Slot, groß, klein, LED
# Latenzmessung: Ping vom Handy, Typ 4. Die ersten 16 Byte gehen sofort als
# Typ 5 zurück. Danach schickt das Handy seine Messwerte mit:
# Ø-Ping und Schwankung (u16, 0,1 ms), Verlust (u8, %, 255 = unbekannt).
PING_SIZE = 16
PING_STATS = struct.Struct("<HHB")
SLOW_PING_MS = 30.0

HERE = os.path.dirname(os.path.abspath(__file__))
APK_PATH = os.path.normpath(os.path.join(HERE, "..", "Controller-Bridge.apk"))


def log(msg):
    print(time.strftime("%H:%M:%S"), msg, flush=True)


def set_title(text):
    try:
        import ctypes
        ctypes.windll.kernel32.SetConsoleTitleW(text)
    except Exception:
        pass


def raise_priority():
    """Hohe Prozess-Priorität: Ein Spiel unter Volllast soll die Eingaben nicht ausbremsen."""
    try:
        import ctypes
        HIGH_PRIORITY_CLASS = 0x80
        k32 = ctypes.windll.kernel32
        return bool(k32.SetPriorityClass(k32.GetCurrentProcess(), HIGH_PRIORITY_CLASS))
    except Exception:
        return False


def lan_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        # connect() bei UDP sendet nichts, ermittelt nur die ausgehende Adresse
        s.connect(("10.255.255.255", 1))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


class Bridge:
    def __init__(self):
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.bind(("0.0.0.0", PORT))
        self.sock.settimeout(0.5)
        self.pads = {}
        self.lock = threading.Lock()
        self.running = True
        self.latency = {}  # Handy-IP -> {"ping", "jitter", "loss", "at", "warned"}
        self.last_title = 0.0

    # Ein virtuelles Pad pro Slot bleibt bestehen, solange das Programm läuft.
    # Pads werden bei Aussetzern nicht gelöscht, nur auf "nichts gedrückt"
    # gesetzt: Gelöschte Pads blieben teils als eingefrorene Geister-Controller
    # im System hängen und belegten im Spiel die Spielerplätze 1 und 2. Außerdem
    # behält der Controller so seine Spielernummer, wenn er kurz weg war.

    def _feedback_callback(self, slot):
        def callback(client, target, large_motor, small_motor, led_number, user_data):
            entry = self.pads.get(slot)
            if not entry or not entry["active"] or not entry["addr"]:
                return
            led = led_number if 0 <= led_number < 4 else 255
            packet = FEEDBACK.pack(b"CB", 1, 3, slot, large_motor & 0xFF, small_motor & 0xFF, led)
            try:
                self.sock.sendto(packet, entry["addr"])
            except OSError:
                pass

        return callback

    def _remove(self, slot, reason):
        """Controller weg: Pad auf neutral setzen, aber nicht löschen."""
        with self.lock:
            entry = self.pads.get(slot)
            if not entry or not entry["active"]:
                return
            entry["active"] = False
            entry["addr"] = None
            try:
                entry["pad"].reset()
                entry["pad"].update()
            except Exception:
                pass
        log(f"Controller {slot + 1} disconnected ({reason}), slot stays reserved")

    def _handle_state(self, data, addr):
        (_, _, _, slot, seq, buttons, lt, rt, lx, ly, rx, ry) = STATE.unpack_from(data)
        now = time.monotonic()
        created = False
        with self.lock:
            entry = self.pads.get(slot)
            if entry is None:
                pad = vg.VX360Gamepad()
                entry = {"pad": pad, "seq": seq, "last": now, "addr": addr, "active": True}
                self.pads[slot] = entry
                created = True
            elif not entry["active"]:
                entry["active"] = True
                log(f"Controller {slot + 1} reconnected (phone {addr[0]})")
            elif ((seq - entry["seq"]) & 0xFFFFFFFF) >= 0x80000000 and now - entry["last"] < 1.0:
                return  # veraltetes Paket, kam in falscher Reihenfolge an

            entry["seq"] = seq
            entry["last"] = now
            entry["addr"] = addr
            report = entry["pad"].report
            report.wButtons = buttons
            report.bLeftTrigger = lt
            report.bRightTrigger = rt
            report.sThumbLX = lx
            report.sThumbLY = ly
            report.sThumbRX = rx
            report.sThumbRY = ry
            entry["pad"].update()
        if created:
            entry["pad"].register_notification(callback_function=self._feedback_callback(slot))
            log(f"Controller {slot + 1} connected (phone {addr[0]})")

    def _handle_ping(self, data, addr):
        # Zuerst antworten, erst danach auswerten: zählt sonst mit zur Latenz
        self.sock.sendto(data[:3] + b"\x05" + data[4:PING_SIZE], addr)
        if len(data) < PING_SIZE + PING_STATS.size:
            return
        ping10, jitter10, loss = PING_STATS.unpack_from(data, PING_SIZE)
        if ping10 == 0:
            return  # Handy hat noch keine Messwerte
        ping, jitter = ping10 / 10.0, jitter10 / 10.0
        now = time.monotonic()
        info = self.latency.get(addr[0])
        if info is None:
            info = self.latency[addr[0]] = {"warned": 0.0}
            log(f"Latency to phone {addr[0]}: ping {ping:.1f} ms, input approx. {ping / 2:.1f} ms")
        info.update(ping=ping, jitter=jitter, loss=None if loss == 255 else loss, at=now)
        if ping > SLOW_PING_MS and now - info["warned"] > 60:
            info["warned"] = now
            log(f"High latency ({ping:.0f} ms). Tip: 5 GHz Wi-Fi, phone closer to the router, PC on a LAN cable.")
        self._update_title(now)

    def _update_title(self, now):
        if now - self.last_title < 1.0:
            return
        self.last_title = now
        active = sum(1 for e in self.pads.values() if e["active"])
        parts = [f"Controller Bridge · {active} controller" + ("" if active == 1 else "s")]
        fresh = [i for i in self.latency.values() if now - i.get("at", 0) < 3]
        if fresh:
            worst = max(fresh, key=lambda i: i["ping"])
            text = f"Ping {worst['ping']:.1f} ms ±{worst['jitter']:.1f}"
            if worst["loss"] is not None:
                text += f" · loss {worst['loss']}%"
            parts.append(text)
        set_title(" · ".join(parts))

    def handle(self, data, addr):
        if len(data) >= PING_SIZE and data[:4] == b"CB\x01\x04":
            self._handle_ping(data, addr)
            return
        if data.startswith(b"CBDISCOVER"):
            reply = b"CBHERE " + socket.gethostname().encode("utf-8", "replace")
            self.sock.sendto(reply, addr)
            return
        if len(data) < 5 or data[:2] != b"CB" or data[2] != 1:
            return
        kind = data[3]
        if kind == 1 and len(data) >= STATE.size:
            self._handle_state(data, addr)
        elif kind == 2:
            self._remove(data[4], "unplugged from the phone")

    def watchdog(self):
        while self.running:
            time.sleep(1.0)
            now = time.monotonic()
            for slot, entry in list(self.pads.items()):
                if entry["active"] and now - entry["last"] > TIMEOUT_S:
                    self._remove(slot, "no more data from the phone")

    def serve(self):
        threading.Thread(target=self.watchdog, daemon=True).start()
        while self.running:
            try:
                data, addr = self.sock.recvfrom(256)
            except socket.timeout:
                continue
            except ConnectionResetError:
                # Windows meldet so ein ICMP "Port nicht erreichbar" vom Handy
                continue
            try:
                self.handle(data, addr)
            except Exception as exc:  # ein kaputtes Paket darf nicht alles beenden
                log(f"Error in packet from {addr[0]}: {exc}")


class DownloadHandler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path in ("/", "/index.html"):
            if os.path.exists(APK_PATH):
                link = ("<p><a href='/Controller-Bridge.apk' style='font-size:22px'>Download the app</a></p>"
                        "<p>After downloading, tap the file and allow the installation.</p>")
            else:
                link = ("<p>No <code>Controller-Bridge.apk</code> found next to the PC program.</p>"
                        "<p>Download the APK on your phone from the <b>Releases</b> page of the GitHub project, "
                        "or put it into the project folder.</p>")
            body = (
                "<!doctype html><html lang=en><head><meta charset=utf-8>"
                "<meta name=viewport content='width=device-width,initial-scale=1'>"
                "<title>Controller Bridge</title></head>"
                "<body style='font-family:sans-serif;padding:24px;font-size:18px'>"
                "<h1>Controller Bridge</h1>"
                + link +
                "</body></html>"
            ).encode("utf-8")
            self._send(200, "text/html; charset=utf-8", body)
        elif self.path == "/Controller-Bridge.apk" and os.path.exists(APK_PATH):
            with open(APK_PATH, "rb") as f:
                body = f.read()
            self._send(200, "application/vnd.android.package-archive", body,
                       {"Content-Disposition": "attachment; filename=Controller-Bridge.apk"})
        else:
            self._send(404, "text/plain; charset=utf-8", b"Not found")

    def _send(self, code, ctype, body, extra=None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


class QuietHTTPServer(http.server.ThreadingHTTPServer):
    def handle_error(self, request, client_address):
        # Abgebrochene Downloads vom Handy sind normal und kein Fehler
        if isinstance(sys.exc_info()[1], (ConnectionResetError, ConnectionAbortedError, BrokenPipeError)):
            return
        super().handle_error(request, client_address)


def main():
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(errors="replace")  # Sonderzeichen dürfen die Ausgabe nie abbrechen
        except Exception:
            pass
    try:
        bridge = Bridge()
    except OSError:
        print(f"Port {PORT} is already in use. Is Controller Bridge already running in another window?")
        input("Press Enter to close ...")
        sys.exit(1)

    try:
        httpd = QuietHTTPServer(("0.0.0.0", PORT), DownloadHandler)
        threading.Thread(target=httpd.serve_forever, daemon=True).start()
        download = f"http://{lan_ip()}:{PORT}"
    except OSError:
        download = None

    high_priority = raise_priority()
    set_title("Controller Bridge")

    print("=" * 60)
    print(" Controller Bridge is running" + (" (high priority for low latency)" if high_priority else ""))
    print("=" * 60)
    print(f" PC: {socket.gethostname()}  IP: {lan_ip()}")
    if download:
        print(f" App for your phone: open {download} in the phone's browser")
    print(" Keep this window open. Quit with Ctrl+C or close the window.")
    print("=" * 60, flush=True)

    try:
        bridge.serve()
    except KeyboardInterrupt:
        pass
    finally:
        bridge.running = False
        for slot in list(bridge.pads):
            bridge._remove(slot, "program closed")


if __name__ == "__main__":
    main()
