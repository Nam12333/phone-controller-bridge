# Phone Controller Bridge 🎮📱➜🖥️

**Plug your PS5, PS4, Xbox or Switch Pro controller into your Android phone, and your Windows PC sees it as an Xbox 360 controller over Wi-Fi.**

No Bluetooth on the PC, no long USB cable to the desk, no video streaming. The phone acts as a wireless "dongle". Its screen can stay off.

⚡ **Built for low latency.** Every button press goes out immediately as one tiny UDP packet, with no video encoding and no buffering in between. The app **measures the latency live** and shows it to you, so you know exactly how fast your setup is.

🇩🇪 [Deutsche Anleitung](README.de.md)

```
 PS5 / PS4 / Xbox / Switch Pro ──USB──▶ Android phone ──Wi-Fi (UDP)──▶ Windows PC ──▶ virtual Xbox 360 controller
   controller                           (this app)                     (pc script)        (ViGEmBus)
                                 ◀──────── rumble + player LED ◀───────────────────
```

## Why?

- **Your PC has no Bluetooth**, or its Bluetooth is flaky.
- **The couch is far away** from the PC and your cable is too short.
- **PlayStation or Switch Pro controller on PC**: it shows up as a normal Xbox controller (XInput), so it works in games that only support Xbox pads. No DS4Windows or Steam Input needed.
- **Several controllers at once**: put a USB hub on the phone and connect up to 4 controllers (any mix of PS5, PS4, Xbox and Switch Pro).
- You already have a phone and a cable. No extra hardware needed.

## Features

- ⚡ **Low latency** with a **live latency display** (ping, estimated input latency, jitter, packet loss) in the app, the notification and the PC window title
- Supported via USB:
  - **PS5**: DualSense and DualSense Edge
  - **PS4**: DualShock 4 (v1, v2, PS4 wireless adapter)
  - **Xbox One / Xbox Series X|S** (incl. Elite Series 2 and compatible controllers from PDP, PowerA, …)
  - **Xbox 360** wired controllers and compatibles
  - **Nintendo Switch Pro Controller** (Switch 1)
- Shows up on Windows as an **Xbox 360 controller** (works with Steam, emulators, recomps, most PC games)
- **Rumble** goes back to the controller
- **Player indicator**: PS4/PS5 light bar (blue/red/green/pink = player 1–4), PS5 player LEDs, Xbox 360 ring light, Switch Pro LEDs (1–4 lit). Xbox One/Series controllers have no player indicator.
- Switch Pro stick calibration is read from the controller (user calibration first, then factory calibration)
- **Auto discovery**: the app finds the PC on your Wi-Fi by itself (manual IP possible)
- Runs as a foreground service, so the **phone screen can be off**
- Controllers keep their player slot after a short disconnect
- Tiny: the app is ~35 KB with no dependencies, and the PC side is a single Python file

## Requirements

| Side | What you need |
|---|---|
| Phone | Android 8.0+ with **USB OTG** (most phones), an OTG adapter or USB-C hub, data cable |
| PC | Windows 10/11, [Python 3.9+](https://www.python.org/downloads/), [ViGEmBus driver](https://github.com/nefarius/ViGEmBus/releases) |
| Network | Phone and PC in the **same network** (5 GHz Wi-Fi recommended) |

## Setup

### 1. PC

1. Install the **ViGEmBus** driver ([latest release](https://github.com/nefarius/ViGEmBus/releases), e.g. `ViGEmBus_1.22.0_x64_x86_arm64.exe`) or run `winget install ViGEm.ViGEmBus`. Restart the PC.
2. Install **Python 3** (tick "Add Python to PATH").
3. Download this repo (green **Code** button → *Download ZIP*) and unzip it.
4. Double-click **`start-pc-bridge.bat`**. On first start it sets up everything automatically.
5. If Windows Firewall asks: allow access for **private networks**.

Keep the window open while playing.

### 2. Phone

1. On the phone, download **`Controller-Bridge.apk`** from the [Releases](../../releases) page and install it.
   (Android asks to allow installs from your browser. Play Protect may warn because the app isn't from the Play Store: tap *Install anyway*.)
2. Open the app **Controller Bridge**:
   - allow notifications
   - tap *"Disable battery optimization"*
3. Plug the controller into the phone. Android asks for USB access: tick **"Always"** and tap **OK**.

The app shows `✔ PC connected` and the PC window shows `Controller 1 connected`. Done. Turn the screen off and play.

> Tip: put the APK into the repo folder next to `start-pc-bridge.bat`. The PC script then serves it at `http://<pc-ip>:39001`, so you can install it from the phone browser.

## ⚡ Low latency

The whole path is designed so that a button press reaches the game as fast as possible:

| What | Why it's fast |
|---|---|
| **Event-driven sending** | A packet goes out the moment the controller reports a change. There is no fixed send interval to wait for. |
| **Tiny UDP packets** | 21 bytes per update. No TCP handshakes, no retransmission queues, no video encoding. |
| **High thread priority** | The USB reading and network threads on the phone run at `URGENT_DISPLAY` priority, the same level Android uses for drawing the screen. |
| **Wi-Fi priority tagging** | Packets are marked DSCP EF ("expedited forwarding"), which most routers map to the Wi-Fi voice queue (WMM AC_VO). |
| **Wi-Fi low-latency lock** | The app asks Android to keep the Wi-Fi radio in high-performance / low-latency mode. |
| **High-priority PC process** | The PC script raises itself to high priority, so a game at 100% CPU doesn't delay your inputs. |
| **Direct driver path** | Input goes straight into the virtual Xbox pad (ViGEmBus). Nothing else sits in between. |

### Live latency display

Every 0.5 s the phone sends a small ping that the PC answers immediately. The app shows:

```
⚡ Ping: 5.8 ms (excellent)
    Input latency ≈ 2.9 ms
    min 4.1 ms · jitter ±0.9 ms · loss 0%
```

*(Example layout. Your values depend on your network.)*

- **Ping** = phone → PC → phone. The **input latency** (phone → PC) is roughly half of that.
- The notification shows the ping too (`2 Controller · PC connected · 6 ms`). The PC window title shows ping, jitter and loss.
- Rating: < 8 ms excellent · < 15 ms very good · < 30 ms good · above that the app suggests improvements.

### Get the lowest latency

1. Use **5 GHz Wi-Fi** (2.4 GHz is slower and more crowded).
2. Connect the **PC to the router by LAN cable**. Then only one Wi-Fi hop is left.
3. Keep the phone close to the router.
4. Disable battery optimization for the app (the app has a button for it).
5. Disconnect other Bluetooth devices from the phone. Bluetooth and 2.4 GHz Wi-Fi share the same radio.

## Button mapping

Xbox controllers are passed through 1:1.

| Xbox | PS5 / PS4 | Switch Pro (by position) |
|---|---|---|
| A | ✕ Cross | B (bottom) |
| B | ◯ Circle | A (right) |
| X | ▢ Square | Y (left) |
| Y | △ Triangle | X (top) |
| LB / RB | L1 / R1 | L / R |
| LT / RT | L2 / R2 (analog) | ZL / ZR (digital) |
| Back | Create (PS5) / Share (PS4), touchpad click | − |
| Start | Options | + |
| Guide | PS button | Home |

## Troubleshooting

| Problem | Fix |
|---|---|
| App says "Searching for PC on Wi-Fi" | Is the PC window running? Same Wi-Fi? Otherwise enter the PC's IP in the app. Check the firewall allows Python on private networks. |
| PC window: "ViGEmBus is not ready" | Restart the PC. If that doesn't help, reinstall ViGEmBus. |
| Controller not detected | Use a **data** cable (not charge-only). Unplug and replug. |
| Lag or stutter | Check the ping in the app. Use 5 GHz Wi-Fi, keep the phone near the router, connect the PC by cable. See [Low latency](#-low-latency). |
| Controller appears twice in a game | Close DS4Windows, Steam Input remapping, or Moonlight/Sunshine while using the bridge. |

## How it works

- **Android app** (`android/`, Java, no libraries): reads the controller's raw HID reports over USB (`UsbManager`), converts them to the XInput layout, and sends 21-byte UDP packets on port **39001**. Packets are sent on change and at least every 50 ms as a keep-alive.
- **PC script** (`pc/controller_bruecke.py`): receives the packets and feeds them into a virtual Xbox 360 pad via [vgamepad](https://github.com/yannbouteiller/vgamepad) / ViGEmBus. Rumble and the player LED number are sent back to the phone.
- **Discovery**: the phone broadcasts `CBDISCOVER`, and the PC answers `CBHERE <hostname>`.
- **Latency measurement**: the phone sends a ping packet (type 4, with sequence number and timestamp) every 500 ms. The PC echoes it back immediately as type 5 before doing anything else. The phone then reports its averaged stats to the PC in the next ping.
- The DualSense output report follows Linux `hid-playstation` and SDL. The Xbox One/Series init sequence (GIP protocol) follows Linux `xpad`.
- The Switch Pro handshake follows SDL / Linux `hid-nintendo` and [dekuNukem's reverse-engineering notes](https://github.com/dekuNukem/Nintendo_Switch_Reverse_Engineering).

### Build the APK yourself

```bash
cd android
./gradlew assembleDebug        # Windows: gradlew.bat assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk
```

Requires JDK 17+ and the Android SDK (easiest: open `android/` in Android Studio). Every push builds the APK via GitHub Actions. Tags `v*` attach it to a release.

## Limitations

- **Windows only** on the PC side (ViGEmBus). Note: ViGEmBus is no longer actively developed, but it still works fine on Windows 10/11.
- Controllers must be connected to the phone **by USB** (Bluetooth controllers paired to the phone are not forwarded).
- No gyro, touchpad movement, headphone jack, DualSense adaptive triggers, or Xbox Share / Elite paddle buttons.
- Wi-Fi is never as fast as a direct USB cable to the PC. On a good 5 GHz network it's usually only a few milliseconds, and the app shows you the real value.

## Security note

The PC script listens on UDP/TCP port 39001 **without authentication**. Anyone on the same network could send controller input. Only use it on your home network and allow it in the firewall for **private** networks only.

## Contributing

Issues and pull requests are welcome, especially:
- support for more controllers (8BitDo, Switch 2, …)
- reports on how the new PS5 and Xbox support works with your controller
- Linux support on the PC side (uinput)

## License

[PolyForm Noncommercial 1.0.0](LICENSE)

- ✅ **Free for noncommercial use**: personal use, hobby projects, studying, modifying and sharing (non-commercially), as well as use by schools, universities and non-profits.
- ❌ **No commercial use** without permission: you may not sell this software or modified versions of it, include it in a commercial product or service, or use it in a business.

Want to use it commercially? Open an [issue](../../issues) and ask for a commercial license.

By contributing, you agree that your contribution is licensed under the same terms.
