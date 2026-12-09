# Setup — Omarchy host + Quest 3

## Host (Omarchy)

```sh
./install.sh --yes      # packages, Rust server build, avahi, ydotoold, firewall, unit
./questhead doctor
```

Releases/rebuilds of the server are one command:

```sh
(cd server && cargo build --release && cargo test --release)
```

`doctor` should show: Hyprland version, `h264_vaapi`/`hevc_vaapi`/`libx264`
encoders, `wf-recorder` ok, portal-hyprland active.

### Virtual screen

```sh
./questhead virtual-on --mode 2560x1440@60
./questhead virtual-status   # HEADLESS-1 should appear
```

Presets for Quest 3 panels (2064×2208 per eye; flat desktop sweet spots):

| Preset | Mode | Notes |
|---|---|---|
| Performance | `1920x1080@60` | lowest encode cost, readable |
| Balanced (default) | `2560x1440@60` | best text/size trade-off |
| Sharp | `3840x2160@60` | needs VA-API, 20+ Mbps |

Move windows onto it: `Super+Shift+Right`, or pin a workspace:

```sh
./questhead virtual-on --mode 2560x1440@60 --workspace 8
```

`virtual-off` removes it. Layout survives Hyprland reloads; a reboot needs
`virtual-on` again (or the systemd unit below).

### Serve

```sh
./questhead serve --test    # test pattern, proves net + decode, no capture
./questhead serve           # real HEADLESS capture (needs wf-recorder)
./questhead serve --codec hevc --bitrate-mbps 28 --fps 60
```

First real run: grant screen-share if the portal asks (remembered after).
Logs in `~/.local/share/questhead/logs/`.

Start on login (opt-in — installed by `./install.sh`, disabled by default
since encoding with no Quest connected wastes CPU/GPU):

```sh
systemctl --user enable --now questhead.service
```

### Firewall (same LAN only)

mDNS (UDP 5353) + TCP 7710. With `ufw`:

```sh
sudo ufw allow 5353/udp
sudo ufw allow 7710/tcp
```

## Quest 3 (sideloaded APK)

1. **Developer mode:** phone Meta Horizon app → Menu → Devices → Quest 3 →
   Developer mode ON. (One-time; requires a Meta developer account.)
2. **Connect:** USB-C cable (or Wi-Fi: `adb connect <quest-ip>` after
   enabling Wireless debugging in headset Settings → System → Developer).
3. **Build + install.** One-time SDK bootstrap (Arch/Omarchy):

```sh
sudo pacman -S --needed jdk17-openjdk gradle
mkdir -p ~/.android-sdk/cmdline-tools && cd ~/.android-sdk/cmdline-tools
curl -sSL -o cmdtools.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
unzip -q -o cmdtools.zip && mv cmdline-tools latest && rm cmdtools.zip
export ANDROID_HOME=$HOME/.android-sdk ANDROID_SDK_ROOT=$HOME/.android-sdk
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk   # AGP needs 17, not system default
yes | $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager --licenses >/dev/null
$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager "platforms;android-34" "build-tools;34.0.0"
```

Then build + sideload:

```sh
cd client
export ANDROID_HOME=$HOME/.android-sdk JAVA_HOME=/usr/lib/jvm/java-17-openjdk
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

4. **Open QuestHead** (Library → Unknown sources). It browses
   `_questhead._tcp`; tap your `…-omarchy` host. The virtual display becomes
   a floating panel. Open a second panel for a second monitor (one TCP
   connection each; position with `--pos` / `--workspace`).

### Controls (v1)

- Touch drag → pointer move; tap → left click; two-finger drag → scroll.
- Bluetooth keyboard/mouse paired to the Quest also drive the panel.
- Controller ray → touch events (Horizon OS default for panels).

## Troubleshooting

| Symptom | Fix |
|---|---|
| No hosts in QuestHead | Same 5 GHz LAN? `questhead discover` on host should list itself; check firewall + `avahi-daemon` |
| Black panel | Portal permission denied → re-run `serve`, accept dialog; check `questhead logs` for `wf-recorder` errors |
| `wf-recorder` fails on HEADLESS | `questhead virtual-status` — did the output vanish after reload? Re-run `virtual-on`, then `serve` |
| High CPU | VA-API missing → `vainfo` should show `EncSlice`; else use `--encoder x264 --fps 30 --bitrate-mbps 12` |
| Input does nothing | `ydotool` needs `/dev/uinput` + daemon (`ydotoold`); without it input is logged only |
| Lag / macroblocking | 5 GHz close to AP, host wired if possible; lower `--bitrate-mbps` / `--fps` |
