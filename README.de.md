# Phone Controller Bridge 🎮📱➜🖥️

**PS5-, PS4-, Xbox- oder Switch-Pro-Controller per Kabel ans Android-Handy stecken, und der Windows-PC erkennt ihn über WLAN als Xbox-360-Controller.**

Kein Bluetooth am PC nötig, kein langes USB-Kabel zum Schreibtisch, kein Bild-Streaming. Das Handy ist einfach der „Funk-Adapter“, und sein Bildschirm darf aus sein.

⚡ **Auf geringe Latenz gebaut.** Jeder Tastendruck geht sofort als winziges UDP-Paket raus, ohne Video-Kodierung und ohne Puffer dazwischen. Die App **misst die Latenz live** und zeigt sie an, damit du genau siehst, wie schnell dein Setup ist.

🇬🇧 [English README](README.md)

```
 PS5 / PS4 / Xbox / Switch Pro ──USB──▶ Android-Handy ──WLAN (UDP)──▶ Windows-PC ──▶ virtueller Xbox-360-Controller
   Controller                           (diese App)                   (PC-Skript)        (ViGEmBus)
                                 ◀──────── Vibration + Spieler-LED ◀─────────────
```

## Wofür?

- **Der PC hat kein Bluetooth** (oder es ist unzuverlässig).
- **Die Couch ist weit weg** und das Kabel zu kurz.
- **PlayStation- oder Switch-Pro-Controller am PC**: Er wird zum normalen Xbox-Controller (XInput) und läuft so auch in Spielen, die nur Xbox-Pads kennen. Ohne DS4Windows oder Steam Input.
- **Mehrere Controller**: USB-Hub ans Handy, bis zu 4 Controller (PS5, PS4, Xbox und Switch Pro beliebig gemischt).
- Handy und Kabel hast du sowieso. Du brauchst keine zusätzliche Hardware.

## Funktionen

- ⚡ **Geringe Latenz** mit **Live-Anzeige** (Ping, geschätzte Eingabe-Latenz, Schwankung, Paketverlust) in der App, der Benachrichtigung und der Titelleiste des PC-Fensters
- Unterstützt per USB:
  - **PS5**: DualSense und DualSense Edge
  - **PS4**: DualShock 4 (v1, v2, PS4-Funkadapter)
  - **Xbox One / Xbox Series X|S** (auch Elite Series 2 und kompatible Controller von PDP, PowerA, …)
  - **Xbox 360** kabelgebunden und kompatible
  - **Nintendo Switch Pro Controller** (Switch 1)
- Unter Windows als **Xbox-360-Controller** (Steam, Emulatoren, Recomps, die meisten PC-Spiele)
- **Vibration** kommt am Controller an
- **Spieleranzeige**: PS4/PS5-Lichtleiste (blau/rot/grün/pink = Spieler 1–4), PS5-Spieler-LEDs, Xbox-360-Leuchtring, Switch-Pro-LEDs (1–4 leuchten). Xbox-One/Series-Controller haben keine Spieleranzeige.
- Stick-Kalibrierung des Switch Pro wird aus dem Controller gelesen
- **Findet den PC automatisch** im WLAN (manuelle IP möglich)
- Läuft als Vordergrund-Dienst, der **Bildschirm darf ausgehen**
- Controller behalten nach kurzen Aussetzern ihre Spielernummer
- Winzig: App ca. 35 KB ohne Bibliotheken, PC-Teil ist eine einzige Python-Datei

## Voraussetzungen

| Seite | Was du brauchst |
|---|---|
| Handy | Android 8.0+ mit **USB-OTG** (fast alle Handys), OTG-Adapter oder USB-C-Hub, Datenkabel |
| PC | Windows 10/11, [Python 3.9+](https://www.python.org/downloads/), [ViGEmBus-Treiber](https://github.com/nefarius/ViGEmBus/releases) |
| Netzwerk | Handy und PC im **selben Netz** (am besten 5-GHz-WLAN) |

## Einrichtung

### 1. PC

1. **ViGEmBus** installieren ([neueste Version](https://github.com/nefarius/ViGEmBus/releases)) oder `winget install ViGEm.ViGEmBus`. Danach den PC neu starten.
2. **Python 3** installieren (Haken bei „Add Python to PATH“).
3. Dieses Repo herunterladen (grüner **Code**-Button → *Download ZIP*) und entpacken.
4. **`start-pc-bridge.bat`** doppelklicken. Beim ersten Start richtet es sich selbst ein.
5. Wenn die Windows-Firewall fragt: Zugriff für **private Netzwerke** erlauben.

Das Fenster beim Spielen offen lassen.

### 2. Handy

1. Am Handy **`Controller-Bridge.apk`** von der [Releases](../../releases)-Seite herunterladen und installieren.
   (Android fragt, ob der Browser Apps installieren darf: erlauben. Play Protect warnt eventuell: „Trotzdem installieren“.)
2. App **Controller Bridge** öffnen:
   - Benachrichtigungen erlauben
   - „Disable battery optimization“ (Akku-Optimierung ausschalten) antippen
3. Controller per Kabel ans Handy. Android fragt nach USB-Zugriff: Haken bei **„Immer“** und **OK**.

In der App steht `✔ PC connected`, im PC-Fenster `Controller 1 connected`. Fertig: Bildschirm aus und losspielen.

## ⚡ Geringe Latenz

Der ganze Weg ist darauf ausgelegt, dass ein Tastendruck so schnell wie möglich im Spiel ankommt:

| Was | Warum es schnell ist |
|---|---|
| **Senden bei Änderung** | Das Paket geht in dem Moment raus, in dem der Controller eine Änderung meldet. Es gibt kein festes Sende-Intervall, auf das gewartet wird. |
| **Winzige UDP-Pakete** | 21 Byte pro Update. Kein TCP, keine Warteschlangen, keine Video-Kodierung. |
| **Hohe Thread-Priorität** | USB-Lesen und Netzwerk am Handy laufen mit `URGENT_DISPLAY`, der Stufe, die Android auch fürs Bildschirm-Zeichnen nutzt. |
| **WLAN-Vorrang** | Pakete sind als DSCP EF markiert. Die meisten Router stecken sie damit in die schnellste WLAN-Warteschlange (WMM „Voice“). |
| **WLAN-Low-Latency-Modus** | Die App bittet Android, das WLAN-Modul im Hochleistungs-/Low-Latency-Modus zu halten. |
| **PC-Programm mit hoher Priorität** | Auch wenn ein Spiel die CPU voll auslastet, werden die Eingaben nicht ausgebremst. |
| **Direkter Treiber-Weg** | Eingaben gehen direkt in den virtuellen Xbox-Controller (ViGEmBus), ohne Umwege. |

### Live-Anzeige der Latenz

Das Handy schickt alle 0,5 s ein kleines Ping-Paket, das der PC sofort beantwortet. Die App zeigt:

```
⚡ Ping: 5.8 ms (excellent)
    Input latency ≈ 2.9 ms
    min 4.1 ms · jitter ±0.9 ms · loss 0%
```

*(Beispiel für die Darstellung. Deine Werte hängen von deinem Netzwerk ab.)*

- **Ping** = Handy → PC → Handy. Die **Eingabe-Latenz** (Handy → PC) ist etwa die Hälfte davon.
- Die Benachrichtigung zeigt den Ping ebenfalls (`2 Controller · PC connected · 6 ms`), das PC-Fenster zeigt Ping, Schwankung und Verlust in der Titelleiste.
- Bewertung: < 8 ms hervorragend · < 15 ms sehr gut · < 30 ms gut · darüber gibt die App Tipps.

### So bekommst du die geringste Latenz

1. **5-GHz-WLAN** nutzen (2,4 GHz ist langsamer und voller).
2. **PC per LAN-Kabel** an den Router. Dann bleibt nur noch eine WLAN-Strecke übrig.
3. Handy nah am Router.
4. Akku-Optimierung für die App ausschalten (Button in der App).
5. Andere Bluetooth-Geräte vom Handy trennen. Bluetooth und 2,4-GHz-WLAN teilen sich das Funkmodul.

## Tastenbelegung

Xbox-Controller werden 1:1 durchgereicht.

| Xbox | PS5 / PS4 | Switch Pro (nach Lage) |
|---|---|---|
| A | ✕ | B (unten) |
| B | ◯ | A (rechts) |
| X | ▢ | Y (links) |
| Y | △ | X (oben) |
| LB / RB | L1 / R1 | L / R |
| LT / RT | L2 / R2 (analog) | ZL / ZR (digital) |
| Back | Create (PS5) / Share (PS4), Touchpad-Klick | − |
| Start | Options | + |
| Guide | PS-Taste | Home |

## Wenn etwas nicht geht

| Problem | Lösung |
|---|---|
| App zeigt „Searching for PC on Wi-Fi“ | Läuft das PC-Fenster? Selbes WLAN? Sonst die IP des PCs in der App eintragen. Firewall für Python (privates Netz) erlauben. |
| PC-Fenster: „ViGEmBus is not ready“ | PC neu starten. Hilft das nicht, ViGEmBus neu installieren. |
| Controller wird nicht erkannt | **Datenkabel** verwenden (kein reines Ladekabel). Ab- und wieder anstecken. |
| Ruckeln | Ping in der App ansehen. 5-GHz-WLAN, Handy nah am Router, PC per Kabel. Siehe [Geringe Latenz](#-geringe-latenz). |
| Controller doppelt im Spiel | DS4Windows, Steam-Input-Umbelegung oder Moonlight/Sunshine nicht gleichzeitig nutzen. |

## Einschränkungen

- PC-Seite **nur Windows** (ViGEmBus wird nicht mehr weiterentwickelt, läuft aber unter Windows 10/11 problemlos).
- Controller müssen **per USB** am Handy hängen.
- Kein Gyro, keine Touchpad-Bewegung, keine adaptiven Trigger (DualSense), keine Share-Taste / Elite-Paddles (Xbox).
- WLAN ist nie ganz so schnell wie ein Kabel direkt am PC. In einem guten 5-GHz-Netz sind es meist nur wenige Millisekunden, und die App zeigt dir den echten Wert.

## Sicherheitshinweis

Das PC-Programm lauscht auf Port 39001 **ohne Anmeldung**. Jeder im selben Netz könnte Eingaben senden. Daher nur im Heimnetz nutzen und die Firewall nur für **private** Netzwerke freigeben.

## Lizenz

[PolyForm Noncommercial 1.0.0](LICENSE)

- ✅ **Kostenlos für nicht-kommerzielle Nutzung**: privat, als Hobby, zum Lernen, Verändern und (nicht-kommerziellen) Weitergeben, auch für Schulen, Unis und gemeinnützige Organisationen.
- ❌ **Keine kommerzielle Nutzung** ohne Erlaubnis: Die Software und veränderte Versionen davon dürfen nicht verkauft, in kommerzielle Produkte oder Dienste eingebaut oder in Firmen eingesetzt werden.

Du möchtest sie kommerziell nutzen? Frag über ein [Issue](../../issues) nach einer kommerziellen Lizenz.

Mit einem Beitrag zum Projekt erklärst du dich einverstanden, dass er unter denselben Bedingungen lizenziert wird.
