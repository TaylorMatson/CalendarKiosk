# Nabi Big Tab HD — parent/child (“kid mode”) debloat

How to strip Nabi / Fuhu parent–child “kid mode” slop on **Big Tab HD** (`DMTAB-NV24A-US`, Android **4.4.2**) using ADB **`pm block`** (KitKat; not `pm hide`).

Companion to the main [README](../README.md) (CalendarKiosk). **No personal calendar URLs** belong in this document.

---

## Goals

- Escape Nabi Mode / kid entertainment chrome without unlocking the bootloader.
- Keep a usable tablet: stock **Launcher2** HOME, **Settings**, and **ADB**.
- Prefer reversible `pm block` / `pm unblock` over uninstall when unsure.

---

## Preserve (do not block)

| Package / piece | Why |
|-----------------|-----|
| `com.android.launcher` (Launcher2) | Stock HOME. **Never** block without another launcher (e.g. Nova) already set as default. |
| `com.android.settings` | Needed for USB debugging, apps, Device Admins, Wi‑Fi. |
| ADB / developer options | Required for agentic wireless updates. |
| `com.fuhu.nabicontroller` | Persistent nav/system controller — **high risk**; leave alone unless kid UI still forces itself after safer blocks. |
| `com.fuhu.nabisystemagent` | Persistent privileged agent — **high risk**; leave alone by default. |
| `com.fuhu.nabiui` | Ask-Mom / parent dialogs; may affect Parent Mode flows — confirm before blocking. |

Optional later: sideload an old **Nova Launcher** APK (unknown sources) and set as HOME **before** touching Launcher2.

---

## KitKat `pm block` basics

On Android 4.4, non-root package freezing uses:

```text
adb shell pm block <package>
adb shell pm unblock <package>
```

Lollipop+ often uses `pm hide` instead. Universal Android Debloater documents the same KitKat mapping.

Always target a specific device when multiple ADB endpoints exist:

```powershell
cd L:\develop\Android\platform-tools
.\adb devices
.\adb -s <USB_SERIAL_OR_IP:5555> shell pm block <package>
```

Verify:

```powershell
.\adb -s <device> shell dumpsys package <package>
# look for User 0: blocked=true stopped=true
```

---

## Recommended order

### 1. Confirm HOME is stock Launcher2

```powershell
.\adb -s <device> shell dumpsys window windows | findstr mCurrentFocus
# or resolve HOME:
.\adb -s <device> shell cmd package resolve-activity -a android.intent.action.MAIN -c android.intent.category.HOME
```

On a cleaned Big Tab HD unit, HOME was already:

`com.android.launcher/com.android.launcher2.Launcher`

Settings still opened. Nova was **not** required.

### 2. Block safe kid / entertainment packages first

Match installed packages:

```powershell
.\adb -s <device> shell pm list packages | findstr /i fuhu
.\adb -s <device> shell pm list packages | findstr /i nabi
```

Packages commonly blocked as safe kid/entertainment (confirm each exists on your unit before scripting):

- `com.fuhu.nabi_play`
- `com.fuhu.foozkids.books`
- `com.fuhu.music`
- `com.fuhu.spinletplusvideo`
- `com.fuhu.appzone`
- `com.fuhu.addapps`
- `com.fuhu.chess`
- `com.fuhu.Checkers`
- `com.fuhu.AirHockey`
- `com.fuhu.nabi_video`
- `com.fuhu.foozkids.nabi.activity`
- `com.fuhu.nabicalendar`
- `com.fuhu.wings.wooshu`
- `com.fuhu.treasurebox`
- `com.fuhu.nabidreamtabus.download`
- `com.fuhu.nabianimation`
- `com.fuhu.nabi.cloud`
- `com.fuhu.nabi.chores`
- `com.fuhu.bigtab_remote`
- `com.fuhu.nabiconnect`
- `com.fuhu.recordmessage`
- `com.fuhu.nfc.keyfob`
- `com.fuhu.gallery`

Example loop (PowerShell):

```powershell
$pkgs = @(
  'com.fuhu.nabi_play','com.fuhu.foozkids.books','com.fuhu.music',
  'com.fuhu.spinletplusvideo','com.fuhu.appzone','com.fuhu.addapps',
  'com.fuhu.chess','com.fuhu.Checkers','com.fuhu.AirHockey',
  'com.fuhu.nabi_video','com.fuhu.foozkids.nabi.activity','com.fuhu.nabicalendar',
  'com.fuhu.wings.wooshu','com.fuhu.treasurebox','com.fuhu.nabidreamtabus.download',
  'com.fuhu.nabianimation','com.fuhu.nabi.cloud','com.fuhu.nabi.chores',
  'com.fuhu.bigtab_remote','com.fuhu.nabiconnect','com.fuhu.recordmessage',
  'com.fuhu.nfc.keyfob','com.fuhu.gallery'
)
foreach ($p in $pkgs) {
  .\adb -s <device> shell pm block $p
}
```

### 3. Block Nabi Mode shell + time limits (after HOME is stock)

When Launcher2 already owns HOME:

```powershell
.\adb -s <device> shell pm block com.fuhu.nabimode
.\adb -s <device> shell pm block com.fuhu.timecontrol
```

Expect `new blocked state: true` and dumpsys `blocked=true stopped=true`. Re-check HOME and Settings still open.

### 4. Hold unless kid UI still forces itself

Leave unblocked until you have a reason:

| Package | Notes |
|---------|--------|
| `com.fuhu.nabicontroller` | Persistent controller — high risk |
| `com.fuhu.nabisystemagent` | Persistent privileged agent — high risk |
| `com.fuhu.nabiui` | Parent / Ask-Mom UI |
| `com.fuhu.nabiaccountmanager` | Nabi accounts |
| `com.fuhu.nabinotification`, sync / updater / OTA / setup / demo / DRM / download managers / diagnostic | System-ish — confirm |

---

## GMS / Play Store context (related, not “kid mode”)

Kid-mode cleanup often pairs with stopping Play Services crash loops:

1. Prefer `pm block` for `com.android.vending`, `com.google.android.gsf`, `com.google.android.gsf.login`.
2. `com.google.android.gms` may refuse `pm block` while an updated `/data` GmsCore + **Device Admin** receivers are active.
3. High-level path that worked on a Big Tab HD unit: clear Device Admins → Settings → Apps → Google Play services → **Uninstall updates** (rollback toward system GmsCore) → then `pm block com.google.android.gms`.
4. `pm disable` on privileged GMS may still “Killed” / stay grayed in Settings; **block** is the KitKat lever.

Also consider blocking crashy Google apps that spam dialogs (e.g. Keep) if they break Settings.

**Do not** unblock Play Store for routine kiosk use.

---

## Agentic Wi‑Fi ADB workflow

Same pattern as CalendarKiosk updates:

1. USB once (left port + AC): `adb tcpip 5555`
2. `adb connect <tablet-ip>:5555`
3. Run `pm block` / verify over Wi‑Fi
4. TCP mode **dies on reboot** — re-run USB `tcpip` after power loss
5. KitKat DNS / Wi‑Fi blips after reboot are normal; wait for IP then reconnect

Platform-tools example (Windows): `L:\develop\Android\platform-tools`

```powershell
cd L:\develop\Android\platform-tools
.\adb -s <USB_SERIAL> tcpip 5555
.\adb connect <TABLET_LAN_IP>:5555
.\adb -s <TABLET_LAN_IP>:5555 shell pm block com.fuhu.nabimode
```

---

## Safety checklist

- [ ] `adb devices` shows `device` (USB or `ip:5555`)
- [ ] HOME resolves to Launcher2 (or Nova already default)
- [ ] Settings opens after each batch of blocks
- [ ] Safe entertainment packages blocked
- [ ] `nabimode` / `timecontrol` blocked only after HOME confirmed
- [ ] `nabicontroller` / `nabisystemagent` / `nabiui` still unblocked unless needed
- [ ] No bootloader unlock / one-click root tools

To reverse a single package:

```powershell
.\adb -s <device> shell pm unblock <package>
```
