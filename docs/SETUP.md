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

### Audio takeover

While any panel streams audio, the server mutes the host's default
sink — the desktop goes quiet and audio plays in the Quest via the
monitor tap (mute doesn't silence the monitor). The prior mute state
is restored exactly when the last panel closes or the server quits,
including on a crash (key-watchdog backstop via
`~/.local/share/questhead/audio-takeover`). Opt out:
`--no-audio-takeover` or `QH_AUDIO_TAKEOVER=0`.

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
3. **Install the prebuilt APK.** Get `questhead-spatial-<version>.apk`
   (release asset, or build it: `./questhead apk` puts it in `dist/`),
   optionally verify `sha256sum -c questhead-spatial-<version>.apk.sha256`,
   then sideload:

```sh
adb install -r questhead-spatial-<version>.apk
```

   (SideQuest drag-and-drop works too.) Updates install over the old
   build with `-r`. Switching from a self-built *debug* APK needs one
   uninstall first — different signature:
   `adb uninstall org.questhead.spatial`.

   Release builds are signed with the project key (SHA-256 fingerprint
   below). Building needs the Android SDK — see
   [Building from source](#building-from-source-sdk-bootstrap).

4. **Open QuestHead** (Library → Unknown sources). It browses
   `_questhead._tcp`; tap your `…-omarchy` host. The virtual display becomes
   a floating panel. Open a second panel for a second monitor (one TCP
   connection each; position with `--pos` / `--workspace`).

### Release signing

Signed with a dedicated key kept outside the repo
(`~/.local/share/questhead/signing/questhead-release.jks`); passwords in
`client/keystore.properties` (gitignored — never commit). To mint a new
key:

```sh
keytool -genkeypair -keystore ~/.local/share/questhead/signing/questhead-release.jks \
  -alias questhead -keyalg RSA -keysize 4096 -validity 10000 \
  -dname "CN=questhead, O=questhead, C=DE"
```

**Back up the keystore and `keystore.properties`.** Losing them means no
in-place updates ever again — every user must uninstall first.
SHA-256 fingerprint:
`D6:2C:79:3D:53:B1:AC:76:D1:7E:27:B2:23:7E:99:EC:35:46:DF:3A:B5:FA:5E:52:BA:0A:A9:C1:66:F1:AC:2A`

### Building from source (SDK bootstrap)

Only needed to build, not to install a prebuilt APK. One-time
(Arch/Omarchy):

```sh
sudo pacman -S --needed jdk17-openjdk gradle
mkdir -p ~/.android-sdk/cmdline-tools && cd ~/.android-sdk/cmdline-tools
curl -sSL -o cmdtools.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
unzip -q -o cmdtools.zip && mv cmdline-tools latest && rm cmdtools.zip
export ANDROID_HOME=$HOME/.android-sdk ANDROID_SDK_ROOT=$HOME/.android-sdk
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk   # AGP needs 17, not system default
yes | $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager --licenses >/dev/null
$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager "platforms;android-35" "build-tools;35.0.0"
```

Then `./questhead apk` (release, signed → `dist/`) or, for a quick
debug build, `gradle :spatial:assembleDebug` in `client/`.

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
| QuestHead keyboard missing from picker | Fresh install (or update after uninstall) isn't in Horizon's enabled-IME list: `adb shell ime enable org.questhead.spatial/.QuestHeadImeService` (add `ime set …` to make it default). Horizon may flip the default back on panel focus — re-pick from the ⌨ globe menu |
