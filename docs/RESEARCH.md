# Native Virtual Display — research notes

Source of truth for `questhead`. Based on Meta's public help pages (Dec 2026)
and clean-room inspection of the on-headset app
(`com.oculus.remotedesktop`, v177, Oct 2026) documented by
[jboero/qwayland](https://github.com/jboero/qwayland). No Meta/Microsoft code
is reproduced here.

## 1. What the built-in app is

- Horizon OS ships `com.oculus.remotedesktop` as **Virtual Display**
  (called *Remote Desktop* until Aug 2026).
- Official support: **Windows 11 22H2+ via Microsoft Mixed Reality Link**
  (+ Microsoft Windows App on the headset) and **Mac / older Windows via the
  Meta Quest Virtual Display desktop app**. Up to 3 virtual monitors
  (720p/1080p/1440p, Compact/Wide/Portrait/Ultra-wide).
- Requirements (Meta): Quest 3/3S (for the Win11 route), Horizon OS v81+,
  same LAN, 5/6 GHz Wi-Fi 802.11ac+.
- **Linux/Omarchy is not listed and has no desktop app.** This is a product
  gap, not a configuration mistake.

## 2. The three transports inside the headset app

| Path | Used for | Discovery | Trust / gating | Linux feasibility |
|---|---|---|---|---|
| Microsoft Windows App | Win11 + Mixed Reality Link | BLE + QR (`mr-link:` URI) | Entirely inside Microsoft's PC + headset apps | Needs RE of two MS binaries — very large |
| MRDS / xr2ds | Likely Mac app + older Windows (unconfirmed) | Meta cloud (MQTT/"DGW"), no local discovery | Meta account both ends, cloud signalling, WebRTC | Would mean impersonating Meta's desktop app against Meta servers — not pursued |
| **Highwind / DISCO** | Newer direct LAN + USB transport | **mDNS `_highwind_sp_v1._tcp`** on the LAN | **Server-side feature flag + Meta-signed Ed25519 device certs** | Promising but blocked (see §4) |

## 3. Highwind (the LAN protocol) — as observed

- **Discovery.** Server publishes mDNS `_highwind_sp_v1._tcp` with TXT keys:
  `tt` (transport type), `etn`/`etv` (endpoint type name/version),
  `ein`/`eiu` (endpoint name/UUID). Optional `ipo` overrides the address.
  Host/port come from the SRV record. Real Mac/Windows TXT values have not
  been publicly captured — that is experiment #3 (`questhead capture`).
- **Transport.** Plain TCP → HTTP Upgrade to WebSocket. Inside, numbered
  *topics* multiplex control / state / video / audio / input. Two-phase
  welcome/acknowledge handshake with version negotiation. Messages use a
  Meta-internal versioned binary serialisation (not protobuf).
- **Trust.** Each endpoint holds an Ed25519 device certificate signed by
  Meta for the user's account. Peers exchange certs + proof-of-key; the
  headset verifies against baked-in Meta public keys. Same-account ⇒ silent
  pairing; otherwise a pairing-code confirmation. **Open question:** does the
  confirmation path accept a self-signed cert? If yes, third-party servers
  are possible; if no, they are not. That is experiment #2
  (`questhead cert-test` + `probe`).
- **Media.** H.264 or HEVC slices on a video topic with dynamic bitrate;
  Opus audio; display count/resolution negotiated in a stream-configuration
  message.
- **OS gating.** Server reports its OS after connecting; feature flags exist
  only for macOS/Windows, so a Linux server would have to report one of those.

## 4. The blocker: a server-side flag

The headset only starts Highwind when the device-config flag
`oculus_remote_desktop:disco_wireless_enabled` (or the USB equivalent) is
true. The app ships **no default** — the flag is false unless Meta's config
service delivers it. When off, logs say *"both DISCO transports disabled, not
starting Crosswind"*. On retail (`user`) builds ADB cannot force it:

- the config service's override receiver is not exported,
- the system property selecting the config service is protected,
- both apps disable `adb backup`.

So whether Highwind runs at all is up to Meta's rollout. Check yours with
`questhead flag-check` (`adb logcat | grep -i crosswind` → look for
`maybeStartCrosswind, usb [..], wireless [true]`).

## 5. Why not just pretend to be a Mac?

Even with the flag on, three unknowns remain, in order:

1. Real TXT values (`avahi-browse -r _highwind_sp_v1._tcp` next to a real Mac).
2. First handshake bytes (fake server + logcat — `questhead probe`).
3. The trust question (self-signed cert + pairing-code fallback).

Until (3) is answered "accepts", everything else is moot — which is why this
repo is a probe, not a streamer.

## References

- Meta help: *Use your computer in VR with Meta Virtual Display*
  (`meta.com/help/quest/1370025034331518`)
- UploadVR: *Quest's Meta Virtual Display Got a New Name, Input Forwarding &
  Mac Parity* (Sep 2026); *Virtual Display Gets Camera, Microphone, USB &
  Input Upgrades*
- Owl3D guide: *Meta Quest Virtual Display (Remote Desktop)* (Oct 2026)
- qwayland `docs/native-virtual-display.md` + `tools/highwind-probe.sh`
- OpenDisplay `linux/README.md` — Linux virtual-display sender tested on
  Omarchy/Hyprland 0.56 (different protocol, useful backend reference)
