#!/usr/bin/env bash
# install.sh — prepare an Omarchy (Arch) system for questhead.
#
# Installs packages, enables services (avahi, ydotoold), opens LAN-only
# firewall ports, installs the systemd user unit (disabled by default),
# and verifies with `questhead doctor`.
#
# Usage: ./install.sh [--yes] [--no-firewall] [--no-services] [--force]
set -euo pipefail

YES=0
DO_FIREWALL=1
DO_SERVICES=1
FORCE=0

for a in "$@"; do
  case "$a" in
    --yes|-y) YES=1 ;;
    --no-firewall) DO_FIREWALL=0 ;;
    --no-services) DO_SERVICES=0 ;;
    --force) FORCE=1 ;;
    --help|-h)
      echo "Usage: ./install.sh [--yes] [--no-firewall] [--no-services] [--force]"; exit 0 ;;
    *) echo "unknown flag: $a (see --help)" >&2; exit 2 ;;
  esac
done

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PACKAGES=(wf-recorder ffmpeg avahi android-tools ydotool python python-pyside6 rust)

# --- distro guard (Omarchy is Arch-based) ---
if [[ -f /etc/os-release ]]; then
  # shellcheck disable=SC1091
  . /etc/os-release
  if [[ "${ID_LIKE:-$ID}" != *arch* && "$ID" != arch* && "$ID" != omarchy && "$ID" != endeavouros && "$ID" != manjaro ]]; then
    echo "warning: ID=$ID ID_LIKE=${ID_LIKE:-?} — not Arch-based." >&2
    (( FORCE )) || { echo "Refusing. Re-run with --force on Arch derivatives." >&2; exit 1; }
  fi
  echo "distro: ${PRETTY_NAME:-$ID}"
else
  echo "warning: /etc/os-release missing; continuing with --force semantics." >&2
fi
command -v pacman >/dev/null || { echo "error: pacman not found — Arch/Omarchy required." >&2; exit 1; }

# --- packages ---
echo "==> installing: ${PACKAGES[*]}"
if (( YES )); then
  sudo pacman -S --needed --noconfirm "${PACKAGES[@]}"
else
  sudo pacman -S --needed "${PACKAGES[@]}"
fi

# --- build the server (Rust) ---
if command -v cargo >/dev/null; then
  echo "==> building server (release)"
  ( cd "$REPO/server" && cargo build --release )
  echo "built $REPO/server/target/release/questhead-server"
else
  echo "warning: cargo not found — cannot build the server." >&2
  echo "  install 'rust', then: (cd '$REPO/server' && cargo build --release)" >&2
fi

# --- state dirs + host id (CLI also creates these on demand) ---
mkdir -p "$HOME/.local/share/questhead/logs"
if [[ ! -f "$HOME/.local/share/questhead/host-id" ]]; then
  python3 -c "import uuid; print(uuid.uuid4())" > "$HOME/.local/share/questhead/host-id"
fi

# --- services ---
if (( DO_SERVICES )); then
  echo "==> enabling avahi-daemon (mDNS discovery)"
  sudo systemctl enable --now avahi-daemon.service
  echo "==> enabling ydotool daemon (Quest input injection)"
  if systemctl --user enable --now ydotool.service 2>/dev/null; then
    echo "ydotool.service running for $USER"
  else
    echo "warning: could not enable ydotool.service (no user bus?) — run:" >&2
    echo "  systemctl --user enable --now ydotool.service" >&2
  fi
  sudo udevadm trigger --subsystem-match=misc 2>/dev/null || true
else
  echo "skipping services (--no-services)"
fi

# --- input group (needs re-login to take effect) ---
if id -nG "$USER" | tr ' ' '\n' | grep -qx input; then
  echo "group input: ok ($USER is a member)"
else
  echo "adding $USER to group 'input' (re-login required after)"
  sudo usermod -aG input "$USER"
  echo "NOTE: log out and back in for the input group to apply."
fi

# --- firewall: LAN-only, mDNS + questhead TCP ---
if (( DO_FIREWALL )); then
  if command -v ufw >/dev/null && sudo ufw status 2>/dev/null | grep -q "Status: active"; then
    echo "==> ufw active — opening questhead ports"
    sudo ufw allow 5353/udp comment 'questhead mDNS' || true
    sudo ufw allow 7710/tcp comment 'questhead stream' || true
  elif systemctl is-active --quiet firewalld 2>/dev/null; then
    echo "==> firewalld active — opening questhead ports"
    sudo firewall-cmd --permanent --add-port=5353/udp --add-port=7710/tcp
    sudo firewall-cmd --reload
  else
    echo "no active firewall (ufw inactive, firewalld not running) — nothing to open."
    echo "if you enable one later: allow UDP 5353 (mDNS) + TCP 7710 (stream), LAN only."
  fi
else
  echo "skipping firewall (--no-firewall)"
fi

# --- systemd user unit (installed, NOT enabled — opt-in) ---
# Rendered from the systemd/questhead@.service template with this checkout's
# path. Serving on login is opt-in because encoding with no Quest connected
# wastes CPU/GPU.
UNIT_DIR="$HOME/.config/systemd/user"
mkdir -p "$UNIT_DIR" "$HOME/.config/questhead"
[[ -f "$HOME/.config/questhead/env" ]] || cat > "$HOME/.config/questhead/env" <<'ENVFILE'
QH_FPS=60
QH_BITRATE=20
QH_CODEC=auto
QH_ENCODER=auto
ENVFILE
sed "s|@REPO@|$REPO|" "$REPO/systemd/questhead@.service" \
  > "$UNIT_DIR/questhead.service"
systemctl --user daemon-reload 2>/dev/null || true
echo "installed $UNIT_DIR/questhead.service (not enabled — opt-in):"
echo "  systemctl --user enable --now questhead.service"

# --- Omarchy bar widget (optional, only on Omarchy) ---
if [[ -d "$HOME/.config/omarchy" && -d "$REPO/omarchy-plugin" ]]; then
  PLUGIN_DIR="$HOME/.config/omarchy/plugins/io.github.ekollof.questhead"
  mkdir -p "$(dirname "$PLUGIN_DIR")"
  rm -rf "$PLUGIN_DIR"
  cp -r "$REPO/omarchy-plugin" "$PLUGIN_DIR"
  chmod +x "$PLUGIN_DIR/bin/questhead-ctl"
  echo "installed bar widget: $PLUGIN_DIR"
  echo "  add it with: omarchy bar put io.github.ekollof.questhead --section right"
fi

# --- verify ---
echo "==> verifying"
"$REPO/questhead" doctor
echo
echo "checks:"
command -v wf-recorder >/dev/null && echo "  wf-recorder: ok" || echo "  wf-recorder: STILL MISSING"
vainfo 2>/dev/null | grep -q EncSlice && echo "  VA-API encode: ok" || echo "  VA-API encode: not detected (x264 fallback will be used)"
echo
echo "next:"
echo "  ./questhead virtual-on --mode 2560x1440@60"
echo "  ./questhead serve --test     # then: ./questhead serve"
echo "  ./questhead apk              # headset APK -> dist/ (then: adb install -r dist/*.apk)"
