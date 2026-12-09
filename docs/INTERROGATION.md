# Quest 3 interrogation — 2026-12-09

Read-only ADB session against owner's headset. No settings changed.

## Device

- Model: Quest 3 (`eureka`), Android 14 (SDK 34), build `UP1A.231005.007.A1`
- Serial: `2G0YC1ZF8M052G` (USB), Wi-Fi: `192.168.178.155/24`, SSID
  `PCVR wireless_5G`, 5 GHz, 866 Mbps, RSSI −30 — same subnet as host
  (`192.168.178.31`). Ideal for the custom-APK route.
- Needed a fresh ADB auth (USB debugging dialog → Always allow).

## Relevant packages

| Package | Version | Note |
|---|---|---|
| `com.oculus.remotedesktop` | 186.0.0.1.102 | Built-in Virtual Display (newer than v177 in qwayland docs) |
| `com.oculus.mrds` | 200.0.0.1.108 | Cloud/MRDS path |
| `com.oculus.externaldisplayservice` | 109.0.0.0.92 | HDMI Link plumbing |
| `com.microsoft.rdc.androidx` | 14 / 1.0 | Microsoft remote-desktop lib (Windows App dependency) |
| `VirtualDesktop.Android` | (installed) | Paid VD client — owner already owns it; `vd-streamer-linux` is a fallback |

## Highwind/DISCO state

- `xrspd` handles `HighwindUsbStateChanged` / `CrosswindUsbStateChanged`
  (USB plug/unplug toggles `highwindUsbAvailable_` / `crosswindUsbAvailable_`).
- Every event ends with **"There's no subscribed highwind/crosswind client,
  returning…"** — no transport client is running.
- No `maybeStartCrosswind` and no `HIGHWIND_CLIENT` / `ServiceDiscovery`
  lines anywhere in the log buffer.

## Live fake-server probe

- Published `_highwind_sp_v1._tcp` (port 47800, `tt=tcp etn=mac etv=1`,
  test UUID) via `avahi-publish-service`; confirmed visible in
  `avahi-browse -r` on the LAN.
- Watched `adb logcat | grep -iE 'highwind|crosswind|disco|ServiceDiscovery|maybeStartCrosswind'`
  for 45 s: **zero new lines** — all matches were stale USB-plug events
  from minutes earlier.

## Conclusion

Wireless DISCO discovery is **not running** on this headset (server-side
flag off, as qwayland predicted). The native built-in path cannot be driven
from Linux here. Proceeding with the custom-APK route (own protocol) is the
correct call; Virtual Desktop ownership gives a commercial fallback.
