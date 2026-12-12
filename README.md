<p align="center">
  <img src="assets/clean-logo-design-featuring-1.jpg" alt="QuestHead" width="640">
</p>

<p align="center">
  <a href="https://github.com/ekollof/questhead/actions/workflows/release.yml"><img src="https://github.com/ekollof/questhead/actions/workflows/release.yml/badge.svg" alt="Release"></a>
  <a href="https://github.com/ekollof/questhead/releases/latest"><img src="https://img.shields.io/github/v/release/ekollof/questhead" alt="Latest release"></a>
</p>

# questhead

Virtual screens from an **Omarchy** host to a sideloaded APK on **Quest 3**.
100% open source, no Meta account, no Microsoft stack, no built-in Virtual
Display dependency.

```
 Omarchy (Hyprland)                              Quest 3 (sideloaded APK)
┌────────────────────────────────────┐          ┌───────────────────────┐
│ hyprctl output create headless     │          │ QuestHead panel app   │
│  → HEADLESS-1 (2560x1440)          ```
              │  H.264   │  MediaCodec (HW)      │
│ wf-recorder (wlr-screencopy) ──────┼─────────▶│  → SurfaceView panel  │
│  VA-API (RX 6800) / x264 fallback  │   TCP    │                       │
│                             ◀──────┼──────────│ touch / keys / scroll │
│ uinput inject (ydotool/evdev)      │  input   │                       │
│ Avahi: _questhead._tcp             │◀────────▶│ NsdManager discovery  │
└────────────────────────────────────┘          └───────────────────────┘
```

Server is a single static Rust binary (`server/`, ~780 KB, tokio). It parses
the Annex-B stream into whole access units, so the keyframe flag is exact and
the decoder is never handed a mid-GOP slice.

## Why this instead of the built-in Virtual Display?

Investigated first (see [`docs/RESEARCH.md`](docs/RESEARCH.md)): Meta's
built-in `com.oculus.remotedesktop` supports Windows/Mac only. Its LAN path
(Highwind/DISCO) needs Meta-signed Ed25519 certs + a server-side flag retail
headsets won't let you force, and the Win11 path lives inside Microsoft
binaries (Store UWP, IddCx driver, TPM — unrunnable in Bottles/Wine). Copying
Windows certs to Linux is credential theft and wouldn't verify anyway.

So: duplicate the *functionality* with our own protocol. Virtual output on
the compositor, HW encode where possible, plain TCP, HW decode on the
headset. qwayland/OpenDisplay proved the pattern; this is the
Omarchy/Hyprland-native version.

## Quick start

```sh
# prepare this Omarchy host (packages, avahi, ydotoold, firewall, unit)
./install.sh --yes

# 1. check host
./questhead doctor

# 2. create Quest-sized virtual screen
./questhead virtual-on --mode 2560x1440@60

# 3. serve it (test pattern first — no capture needed)
./questhead serve --test

# 4. real desktop (needs portal approval once, remembered after)
./questhead serve

# Quest 3: enable developer mode, then sideload the prebuilt APK
./questhead apk        # builds the signed release APK into dist/
adb install -r dist/questhead-spatial-*.apk
# open QuestHead → tap your Omarchy host → new monitor appears
# (switching from a debug build? adb uninstall org.questhead.spatial first)
# move windows with Super+Shift+Right (Omarchy) or --workspace 8
```

Full steps: [`docs/SETUP.md`](docs/SETUP.md). Protocol: [`PROTOCOL.md`](PROTOCOL.md).

## Commands

```
questhead doctor               deps, GPU/VA-API, Hyprland, portal, net
questhead virtual-on [--mode WxH@Hz] [--pos auto-right|WxH]
questhead virtual-off [--all]
questhead virtual-status
questhead apk                    build signed Quest APK -> dist/
questhead serve [--test] [--port 7710] [--width 2560 --height 1440]
                [--fps 60] [--bitrate-mbps 20] [--codec h264|hevc]
                [--encoder auto|vaapi|x264] [--workspace 8]
questhead discover             browse _questhead._tcp on the LAN
questhead logs                 tail server log
```

## Layout

```
install.sh                 prepare Omarchy (packages, build, firewall, unit)
questhead                  CLI
PROTOCOL.md                wire protocol (v1)
server/                    Rust server (Cargo.toml, src/main.rs, 9 unit tests)
client/                    QuestHead APK (NsdManager + MediaCodec, no deps)
docs/SETUP.md              host + Quest setup, sideloading, troubleshooting
docs/RESEARCH.md           why not the built-in Virtual Display
systemd/questhead@.service login unit template (install.sh renders it
  to ~/.config/systemd/user/questhead.service with the real repo path)
```

## Status / gaps (honest)

- Working: virtual display mgmt, mDNS advertise/discover, test-pattern
  stream, exact Annex-B access-unit framing, H.264/HEVC via VA-API
  (`h264_vaapi`/`hevc_vaapi`) + `libx264` fallback, multi-panel (one TCP
  connection per panel = one monitor), keyframe-relative backpressure.
- Measured on this host: 29.2 fps end-to-end at 1080p30, first frame 0.19 s
  after connect.
- Beta: input injection via `ydotool` (absolute pointer mapped through the
  output's geometry); needs `ydotoold` running.
- TODO: cursor side-channel on Hyprland (painted into video for now),
  audio, 1440p headless mode (Hyprland 0.57 ignores `keyword monitor` under
  the Lua provider), Flatpak, GNOME/KDE backends.

## Safety

LAN-only, no account, no telemetry. Stream is **unencrypted** — trusted
network only (same as OpenDisplay/qwayland v1). Do not expose ports
to the internet.
