#!/usr/bin/env python3
"""QuestHead monitor window: a live 16:9 view of what a headset panel
shows, meant for OBS/window capture while livestreaming.

Polls `questhead-ctl snapshot` — the server decodes the freshest
frame of the chosen output (or the freshest panel) to a PNG — and
displays it letterboxed on black inside a 16:9 window.
"""
import argparse
import json
import os
import subprocess
import sys

SNAPSHOT = os.path.join(os.environ.get("XDG_RUNTIME_DIR", "/tmp"), "questhead-snapshot.png")
HERE = os.path.dirname(os.path.abspath(__file__))
CTL_DEFAULT = os.path.join(HERE, "questhead-ctl")

from PySide6.QtCore import Qt, QTimer  # noqa: E402
from PySide6.QtGui import QGuiApplication, QPixmap  # noqa: E402
from PySide6.QtWidgets import QApplication, QLabel, QMainWindow  # noqa: E402

# Unique Wayland app_id so the launcher script can find/float this
# window by class (Hyprland Lua: hl.get_windows({class=...})).
QGuiApplication.setDesktopFileName("questhead-monitor")


class Monitor(QMainWindow):
    def __init__(self, ctl: str, output: str):
        super().__init__()
        self.ctl = ctl
        self.output = output
        self.pix = QPixmap()
        self.label = QLabel("Waiting for a Quest panel…", self)
        self.label.setAlignment(Qt.AlignCenter)
        self.label.setStyleSheet("background: black; color: #888888; font-size: 16px;")
        self.setCentralWidget(self.label)
        self.setStyleSheet("background: black;")
        self.setWindowTitle("QuestHead Monitor")
        self.resize(1280, 720)
        self.timer = QTimer(self)
        self.timer.setInterval(700)
        self.timer.timeout.connect(self.refresh)
        self.timer.start()
        self.refresh()

    def refresh(self):
        argv = [self.ctl, "snapshot"] + ([self.output] if self.output else [])
        try:
            out = subprocess.run(argv, capture_output=True, text=True, timeout=4)
            info = json.loads(out.stdout or "{}")
        except Exception:
            info = {}
        if info.get("output"):
            self.setWindowTitle(f"QuestHead Monitor — {info['output']}")
        pix = QPixmap(SNAPSHOT)
        if not pix.isNull():
            self.pix = pix
            self.show_pix()

    def show_pix(self):
        if self.pix.isNull():
            return
        scaled = self.pix.scaled(
            self.label.size(), Qt.KeepAspectRatio, Qt.SmoothTransformation
        )
        self.label.setPixmap(scaled)
        self.label.setText("")

    def resizeEvent(self, event):  # noqa: N802 (Qt naming)
        super().resizeEvent(event)
        self.show_pix()


def main():
    ap = argparse.ArgumentParser(description="QuestHead monitor window")
    ap.add_argument("--output", default="", help="output name to show (default: freshest panel)")
    ap.add_argument("--ctl", default=os.environ.get("QUESTHEAD_CTL", CTL_DEFAULT))
    args = ap.parse_args()
    app = QApplication(sys.argv)
    win = Monitor(args.ctl, args.output)
    win.show()
    sys.exit(app.exec())


if __name__ == "__main__":
    main()
