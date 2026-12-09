# CalendarKiosk

Family **calendar + local weather** kiosk for the **Nabi Big Tab HD** (`DMTAB-NV24A-US`), Android **4.4.2 KitKat**, hard-locked to **portrait / vertical** orientation.

This repo is intentional low-tech: public Google Calendar **ICS** (not the modern embed / OAuth), Open-Meteo weather, system WebView HTML, and wireless ADB so a Cursor / cloud agent can iterate over guest Wi‑Fi.

> **Configure before build.** Set `MainActivity.ICS_URL` to your public calendar ICS URL (`YOUR_PUBLIC_CALENDAR_ICS_URL` placeholder ships empty of secrets). Do not commit private calendar tokens.

Also see: [Nabi parent/child debloat via `pm block`](docs/nabi-parent-child-debloat.md).

### Screenshots

Portrait kiosk (calendar events + Open-Meteo weather). Captured from the Nabi Big Tab HD; panel is landscape-primary so ADB screencaps are rotated upright here for reading.

![Family Calendar kiosk with events and weather](docs/media/kiosk-portrait-calendar-weather.png)

![Alternate kiosk capture](docs/media/kiosk-portrait-alt.png)

> Note: these captures still show the previous **Lebanon, TN** weather label from an earlier build. Current default is **Nashville, TN**, with an on-screen US ZIP field to change location.

---

## Device target

| Item | Value |
|------|--------|
| Product | Nabi Big Tab HD |
| Model | `DMTAB-NV24A-US` / `DMTAB-NV24A` |
| Android | 4.4.2 KitKat (API 19) |
| SoC | NVIDIA Tegra 4 (T40), armeabi-v7a |
| Panel | Landscape-primary ~1920×1080 — **mount the tablet tall** so portrait UI reads upright |
| App orientation | `screenOrientation="portrait"` (hard lock) |
| Package | `com.taylormatson.calendarkiosk` |

### KitKat constraints (why this app exists)

- Modern Google Calendar **embed** JS needs ES6 (`Map`, `setPrototypeOf`, …). KitKat WebView paints **blank/black**.
- No OAuth / Calendar API path that is practical on this device; **public ICS** (`…/public/basic.ics`) is the workable feed.
- TLS: many HTTPS endpoints need **TLS 1.2**. This project installs `Tls12SocketFactory` for ICS HTTPS.
- Weather: Open-Meteo over **cleartext HTTP** is used so KitKat can fetch forecasts reliably (`usesCleartextTraffic` / HTTP URL). Location defaults to **Nashville, TN** (`36.1627, -86.7816`). Change it in the kiosk UI with a 5-digit **US ZIP** (resolved via zippopotam.us HTTP, Open-Meteo geocoding fallback) — the ZIP is persisted in app prefs.
- Immersive / “policy_control” tricks on KitKat do **not** remove system bars the way modern Android does. A dedicated fullscreen Activity is the reliable kiosk chrome.

---

## What the app does

- Fullscreen, no title bar, keep screen on, immersive sticky where available.
- Fetches public ICS, parses VEVENTs, renders a **rolling 7-day agenda from today** (today → +6), not a fixed Sun–Sat week.
- **Today \| Tomorrow** weather strip plus per-day H/L + icon on agenda rows (Open-Meteo), default **Nashville, TN**.
- US **ZIP** field under Local Weather (HTTP geocode → lat/lon, persisted); tap **Nashville** to reset.
- Reloads ICS + weather every **6 hours** (window re-anchors to “today”).
- Registers as a **HOME** candidate (long-press Home → CalendarKiosk) for kiosk-style relaunch.
- WebView hygiene: clear cache on load, Chrome 40-ish UA string, software layer on WebView to avoid Tegra `nativeOnDraw` black clears.

---

## Point a Cursor / cloud agent at this repo

1. Clone or open **https://github.com/TaylorMatson/CalendarKiosk** (or local `L:\develop\repos\CalendarKiosk`).
2. Give the agent your **public** Google Calendar ICS URL only:
   - Google Calendar → calendar settings → **Integrate calendar** → **Public address in iCal format**
   - Must end with `/public/basic.ics` (calendar sharing: public).
   - Example shape (placeholder):  
     `https://calendar.google.com/calendar/ical/YOUR_CALENDAR_ID%40group.calendar.google.com/public/basic.ics`
3. Tell the agent to set `ICS_URL` in  
   `app/src/main/java/com/taylormatson/calendarkiosk/MainActivity.java`  
   to that string (replace `YOUR_PUBLIC_CALENDAR_ICS_URL`).
4. Weather defaults to **Nashville, TN**. On device, use the ZIP field under Local Weather (or reset back to Nashville). Optional: change the default lat/lon / label constants in source.
5. Build, `adb install -r`, launch (see Wi‑Fi ADB below).

**Do not** paste private calendar secret addresses into git history. Prefer editing locally or via agent with a secret that never gets committed.

---

## Build requirements

| Piece | Used by this project |
|-------|----------------------|
| JDK | 17 recommended (Android Gradle Plugin 8.x) |
| Android SDK | `compileSdk 34`; device `minSdk 16` / `targetSdk 19` |
| Android Gradle Plugin | `8.2.2` (`build.gradle`) |
| Gradle Wrapper | `8.2` (`gradle/wrapper/gradle-wrapper.properties`) |
| Dependencies | None beyond the system WebView — no AndroidX required for this kiosk |
| Local SDK path | Create `local.properties` with `sdk.dir=…` (gitignored). Example on this Windows machine: `sdk.dir=L:\\develop\\Android\\sdk` |

```powershell
cd L:\develop\repos\CalendarKiosk
# create local.properties once, then:
.\gradlew.bat :app:assembleDebug
```

Debug APK output (local only — **not** committed):  
`app\build\outputs\apk\debug\app-debug.apk`

Platform-tools example path on Windows: `L:\develop\Android\platform-tools`.

---

## Agentic Wi‑Fi update (USB once → wireless ADB)

KitKat TCP mode is perfect for agent loops on guest Wi‑Fi. It **dies on reboot**; you must re-run `tcpip` over USB (or re-enable from a still-connected session) after power loss.

### One-time / after reboot

1. USB data cable in the Big Tab’s **left** port (next to power). AC power connected.
2. Parent Mode → Developer options → USB debugging on; accept RSA prompt.
3. From platform-tools:

```powershell
cd L:\develop\Android\platform-tools
.\adb devices
.\adb -s <USB_SERIAL> tcpip 5555
.\adb connect <TABLET_LAN_IP>:5555
.\adb devices
```

Unplug USB if you want; keep Wi‑Fi on the same LAN/guest network the PC can reach.

### Edit → build → install → launch

```powershell
cd L:\develop\repos\CalendarKiosk
.\gradlew.bat :app:assembleDebug

cd L:\develop\Android\platform-tools
.\adb -s <TABLET_LAN_IP>:5555 install -r L:\develop\repos\CalendarKiosk\app\build\outputs\apk\debug\app-debug.apk
.\adb -s <TABLET_LAN_IP>:5555 shell am start -n com.taylormatson.calendarkiosk/.MainActivity
```

### KitKat notes agents hit often

- After reboot: TCP ADB is gone; USB + `tcpip 5555` again.
- DNS / Wi‑Fi blips after reboot are common — wait for an IP, `ping`, then `adb connect`.
- Prefer `adb -s <serial-or-ip:5555> …` when multiple devices/emulators are attached.
- Guest Wi‑Fi is fine if AP isolation is off between PC and tablet.
- Stay-awake while charging (optional kiosk ops):

```powershell
.\adb -s <device> shell settings put system screen_off_timeout 2147483647
.\adb -s <device> shell settings put global stay_on_while_plugged_in 7
```

---

## Practical setup / debloat context (high level)

This tablet is happiest as a **kiosk**, not a modern Google device:

- Play Services on KitKat is EOL; crash loops are common. Prefer KitKat `pm block` for GMS / Play Store / GSF once Device Admin blockers are cleared (Settings UI may be required for GMS update rollback).
- Nabi / Fuhu “kid mode” / parent-child packages can be blocked with `pm block` while keeping stock **Launcher2**, **Settings**, and **ADB**. See [docs/nabi-parent-child-debloat.md](docs/nabi-parent-child-debloat.md).
- Do **not** chase one-click root (Kingo / KingRoot / Framaroot). Prefer ADB + optional Nova later; there is no vetted public TWRP/Lineage for `DMTAB-NV24A-US`.
- Keep the panel on **AC power**; these units are power-hungry.

---

## Repo policy

- **Public** source only.
- **No** GitHub Releases for APKs.
- **No** committed APK / AAB binaries (see `.gitignore`).
- Calendar ICS secrets must stay out of git; use `YOUR_PUBLIC_CALENDAR_ICS_URL` until you set a public feed.

---

## License / ownership

Personal / family kiosk project for Taylor Matson. Adjust package name / branding if you fork.
