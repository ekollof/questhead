#!/usr/bin/env python3
"""QuestHead monitor window: the realtime view THROUGH the headset —
the composited VR scene (both panels in perspective, home
environment, lasers, keyboard) exactly as the wearer sees it.

Source: `adb exec-out screenrecord` on the host (same capture the
shell screencap uses), decoded locally and shown left-eye in a
black 16:9 window — meant for OBS/window capture while streaming.
Auto-reconnects when the adb transport drops (wireless adb resets
on headset reboot; replug/re-enable and the window recovers).
"""
import argparse
import re
import subprocess
import sys
import threading

from PySide6.QtCore import Qt, QTimer  # noqa: E402
from PySide6.QtGui import QGuiApplication, QImage, QPixmap  # noqa: E402
from PySide6.QtWidgets import QApplication, QLabel, QMainWindow  # noqa: E402

# Unique Wayland app_id so the launcher script can find/float this
# window by class (Hyprland Lua: hl.get_windows({class=...})).
QGuiApplication.setDesktopFileName("questhead-monitor")


def detect_serial(want: str) -> str:
    """First adb device in state `device`; wireless (host:port) preferred."""
    if want:
        return want
    try:
        out = subprocess.run(
            ["adb", "devices"], capture_output=True, text=True, timeout=5
        ).stdout
    except Exception:
        return ""
    serials = []
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            serials.append(parts[0])
    for s in serials:
        if ":" in s:
            return s
    return serials[0] if serials else ""


def display_size(serial: str) -> tuple[int, int]:
    """Stereo frame size (both eyes side by side); Quest 3: 4128x2208."""
    try:
        out = subprocess.run(
            ["adb", "-s", serial, "shell", "wm", "size"],
            capture_output=True, text=True, timeout=5,
        ).stdout
        m = re.findall(r"(\d+)x(\d+)", out)
        if m:
            w, h = int(m[-1][0]), int(m[-1][1])
            if w > h:  # stereo pair is wider than tall
                return w, h
    except Exception:
        pass
    return 4128, 2208


class Pipeline(threading.Thread):
    """adb screenrecord -> ffmpeg crop/scale -> latest raw frame."""

    def __init__(self, serial: str, eye: str, width: int, raw: bool = False):
        super().__init__(daemon=True)
        self.serial = serial
        self.eye = eye
        self.width = width
        self.raw = raw
        self.stop_flag = threading.Event()
        self.lock = threading.Lock()
        self.latest: QImage | None = None
        self.frame_no = 0
        self.procs: list[subprocess.Popen] = []

    def _vf(self, disp_w: int, disp_h: int) -> tuple[str, int, int]:
        out_w = self.width
        if self.eye in ("left", "right"):
            # Single eye: undistort (raw eye buffer is pincushion;
            # k1=-0.55/k2=0.05 tuned on Quest 3 screencaps), de-rotate
            # the buffer's built-in lens rotation (per-eye mounting:
            # left +25deg / right -21deg in ffmpeg rotate terms,
            # measured so panel edges read level), then center-crop
            # to true 16:9 — fills the window exactly and keeps only
            # the region where correction is accurate.
            out_h = max(2, round(out_w * 9 / 16 / 2) * 2)
            if self.raw:
                unwarp = ""
            elif self.eye == "left":
                unwarp = "lenscorrection=cx=0.5:cy=0.5:k1=-0.55:k2=0.05,rotate=25*PI/180:ow=iw:oh=ih,"
            else:
                unwarp = "lenscorrection=cx=0.5:cy=0.5:k1=-0.55:k2=0.05,rotate=-21*PI/180:ow=iw:oh=ih,"
            crop = "crop=iw/2:ih:0:0" if self.eye == "left" else "crop=iw/2:ih:iw/2:0"
            fit = (
                "crop='if(gt(iw/ih,16/9),ih*16/9,iw)':'if(gt(iw/ih,16/9),ih,iw*9/16)',"
                f"scale={out_w}:{out_h}"
            )
            return f"{crop},{unwarp}{fit}", out_w, out_h
        out_h = max(2, round(out_w * disp_h / disp_w / 2) * 2)
        return f"scale={out_w}:{out_h}", out_w, out_h

    def run(self):
        while not self.stop_flag.is_set():
            serial = detect_serial(self.serial)
            if not serial:
                self.stop_flag.wait(2)
                continue
            disp_w, disp_h = display_size(serial)
            vf, out_w, out_h = self._vf(disp_w, disp_h)
            frame_bytes = out_w * out_h * 3
            adb = subprocess.Popen(
                ["adb", "-s", serial, "exec-out", "screenrecord",
                 "--output-format=h264", "--bit-rate", "20M", "-"],
                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            )
            ff = subprocess.Popen(
                ["ffmpeg", "-loglevel", "error", "-f", "h264", "-i", "pipe:0",
                 "-vf", vf, "-r", "30", "-f", "rawvideo",
                 "-pix_fmt", "bgr24", "pipe:1"],
                stdin=adb.stdout, stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
            )
            if adb.stdout:
                adb.stdout.close()
            self.procs = [adb, ff]
            try:
                while not self.stop_flag.is_set():
                    data = ff.stdout.read(frame_bytes) if ff.stdout else b""
                    if len(data) < frame_bytes:
                        break
                    img = QImage(data, out_w, out_h, out_w * 3,
                                 QImage.Format_BGR888).copy()
                    with self.lock:
                        self.latest = img
                        self.frame_no += 1
            except Exception:
                pass
            finally:
                for p in self.procs:
                    try:
                        p.terminate()
                    except Exception:
                        pass
                self.procs = []
            self.stop_flag.wait(1)

    def stop(self):
        self.stop_flag.set()
        for p in self.procs:
            try:
                p.terminate()
            except Exception:
                pass

    def take_latest(self, since: int):
        with self.lock:
            if self.latest is not None and self.frame_no != since:
                return self.latest, self.frame_no
        return None, since


class Monitor(QMainWindow):
    def __init__(self, serial: str, eye: str, width: int, raw: bool = False):
        super().__init__()
        self.label = QLabel("Waiting for Quest on adb…", self)
        self.label.setAlignment(Qt.AlignCenter)
        self.label.setStyleSheet("background: black; color: #888888; font-size: 16px;")
        self.setCentralWidget(self.label)
        self.setStyleSheet("background: black;")
        self.setWindowTitle(
            f"QuestHead Monitor — through the headset ({eye})"
            + (f" · {serial}" if serial else "")
        )
        self.resize(1280, 720)
        self.pipe = Pipeline(serial, eye, width, raw)
        self.pipe.start()
        self.shown_no = 0
        self.pix = QPixmap()
        self.timer = QTimer(self)
        self.timer.setInterval(33)
        self.timer.timeout.connect(self.tick)
        self.timer.start()

    def tick(self):
        img, no = self.pipe.take_latest(self.shown_no)
        if img is None:
            return
        self.shown_no = no
        self.pix = QPixmap.fromImage(img)
        self.show_pix()
        if self.label.text():
            self.label.setText("")

    def show_pix(self):
        if self.pix.isNull():
            return
        self.label.setPixmap(
            self.pix.scaled(self.label.size(), Qt.KeepAspectRatio,
                            Qt.SmoothTransformation)
        )

    def resizeEvent(self, event):  # noqa: N802 (Qt naming)
        super().resizeEvent(event)
        self.show_pix()

    def closeEvent(self, event):
        self.pipe.stop()
        super().closeEvent(event)


def main():
    ap = argparse.ArgumentParser(description="QuestHead through-headset monitor")
    ap.add_argument("--serial", default="", help="adb serial (default: auto-detect)")
    ap.add_argument("--eye", choices=["left", "right", "both"], default="left")
    ap.add_argument("--width", type=int, default=0,
                    help="output width px (default: 1280; single eye is then 1280x720)")
    ap.add_argument("--raw", action="store_true",
                    help="skip lens distortion correction (single-eye modes)")
    args = ap.parse_args()
    width = args.width or 1280
    app = QApplication(sys.argv)
    win = Monitor(args.serial, args.eye, width, args.raw)
    win.show()
    sys.exit(app.exec())


if __name__ == "__main__":
    main()
