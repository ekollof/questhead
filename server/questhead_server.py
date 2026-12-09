#!/usr/bin/env python3
"""questhead server — Omarchy/Hyprland virtual display → QuestHead APK.

One TCP connection = one virtual screen. Test mode needs nothing but python
+ ffmpeg; real mode needs Hyprland + wf-recorder + VA-API or x264.

  python3 server/questhead_server.py --test
  python3 server/questhead_server.py --width 2560 --height 1440

Protocol: see PROTOCOL.md. Discovery is done by the `questhead` CLI wrapper
(avahi-publish-service); this process only speaks TCP.
"""
from __future__ import annotations

import argparse
import asyncio
import json
import os
import shutil
import socket
import struct
import subprocess
import sys
import time
import uuid

HDR = struct.Struct("<BI")  # type:u8, len:u32 LE
T_HELLO, T_CONFIG, T_VIDEO, T_INPUT, T_REFUSE, T_ERROR = 0x10, 0x01, 0x02, 0x11, 0x18, 0x04

STATE_DIR = os.path.expanduser("~/.local/share/questhead")
ID_FILE = os.path.join(STATE_DIR, "host-id")


def log(*a):
    print(f"[questhead] {' '.join(map(str, a))}", flush=True)


def host_id() -> str:
    os.makedirs(STATE_DIR, exist_ok=True)
    try:
        with open(ID_FILE) as f:
            v = f.read().strip()
            if v:
                return v
    except FileNotFoundError:
        pass
    v = str(uuid.uuid4())
    with open(ID_FILE, "w") as f:
        f.write(v)
    return v


def have(cmd: str) -> bool:
    return shutil.which(cmd) is not None


def query_output_size(name: str) -> tuple[int, int] | None:
    """Real mode/px of a Hyprland output (HEADLESS-* included)."""
    try:
        out = subprocess.run(["hyprctl", "monitors", "-j"], capture_output=True,
                             text=True, timeout=5).stdout
        for m in json.loads(out):
            if m.get("name") == name:
                return int(m["width"]), int(m["height"])
    except Exception as e:
        log("hyprctl query failed:", e)
    return None


def ffmpeg_encoders() -> list[str]:
    if not have("ffmpeg"):
        return []
    try:
        out = subprocess.run(["ffmpeg", "-hide_banner", "-encoders"],
                             capture_output=True, text=True, timeout=10).stdout
    except Exception:
        return []
    caps = []
    for want in ("h264_vaapi", "hevc_vaapi", "libx264"):
        if want in out:
            caps.append("hevc" if want == "hevc_vaapi" else "h264" if want in ("h264_vaapi", "libx264") else want)
    # dedupe, hevc first if present
    seen, ordered = set(), []
    for c in caps:
        if c not in seen:
            seen.add(c)
            ordered.append(c)
    return ordered


async def read_msg(reader: asyncio.StreamReader):
    hdr = await reader.readexactly(HDR.size)
    t, n = HDR.unpack(hdr)
    if n > 16 * 1024 * 1024:
        raise ValueError(f"frame too large: {n}")
    payload = await reader.readexactly(n) if n else b""
    return t, payload


def write_msg(writer: asyncio.StreamWriter, t: int, payload: bytes = b""):
    writer.write(HDR.pack(t, len(payload)) + payload)


def build_capture_cmd(args, codec: str, width: int, height: int, fps: int, bitrate_mbps: int):
    """Return (argv, codec, path_or_None for tailing).

    Test mode streams ffmpeg stdout (pipes work). Real mode (wf-recorder)
    writes to a per-session temp FILE: wf-recorder 0.6.0 emits zero bytes to
    any stdout pipe (verified 2026-12-09, h264 + mpegts muxers), but appends
    fine to a seekable file — the server tails it. Format stays raw Annex-B
    either way, so the client is unaffected. File is unlinked on session end.
    """
    import tempfile
    br = f"{bitrate_mbps}M"
    if args.test:
        filt = f"testsrc=size={width}x{height}:rate={fps}"
        if codec == "hevc":
            return (["ffmpeg", "-hide_banner", "-loglevel", "error",
                     "-f", "lavfi", "-i", filt,
                     "-c:v", "libx265", "-b:v", br, "-maxrate", br, "-bufsize", br,
                     "-x265-params", "keyint=60:min-keyint=60:repeat-headers=1",
                     "-f", "hevc", "-"], "hevc", None)
        return (["ffmpeg", "-hide_banner", "-loglevel", "error",
                 "-f", "lavfi", "-i", filt,
                 "-c:v", "libx264", "-preset", "veryfast", "-tune", "zerolatency",
                 "-b:v", br, "-maxrate", br, "-bufsize", br,
                 "-g", "60", "-bf", "0", "-pix_fmt", "yuv420p",
                 "-f", "h264", "-"], "h264", None)
    # real capture via wf-recorder (wlr-screencopy, no portal dialog).
    # Raw Annex-B muxer keeps the client dependency-free (MediaCodec direct).
    out = args.output  # e.g. HEADLESS-2
    fd, path = tempfile.mkstemp(prefix="questhead-", suffix=".h264",
                                dir=STATE_DIR)
    os.close(fd)
    os.unlink(path)  # wf-recorder/ffmpeg prompt on overwrite; let them create it
    if codec == "hevc" and args.encoder in ("auto", "vaapi"):
        return (["wf-recorder", "-o", out, "-c", "hevc_vaapi", "-d", "/dev/dri/renderD128",
                 "-r", str(fps), "-D", "-p", f"b={bitrate_mbps}M", "-p", "g=60",
                 "--muxer", "hevc", "-f", path], "hevc", path)
    if args.encoder in ("auto", "vaapi"):
        return (["wf-recorder", "-o", out, "-c", "h264_vaapi", "-d", "/dev/dri/renderD128",
                 "-r", str(fps), "-D", "-p", f"b={bitrate_mbps}M", "-p", "g=60",
                 "--muxer", "h264", "-f", path], "h264", path)
    return (["wf-recorder", "-o", out, "-c", "libx264",
             "-D",
             "-p", "preset=veryfast", "-p", "tune=zerolatency", "-p", "g=60", "-p", "bf=0",
             "-r", str(fps), "-p", f"b={bitrate_mbps}M", "--muxer", "h264", "-f", path], "h264", path)


def is_keyframe_annexb(chunk: bytes, codec: str) -> bool:
    """Crude Annex-B keyframe hint: SPS/PPS/IDR present in chunk."""
    if b"\x00\x00\x00\x01\x67" in chunk or b"\x00\x00\x01\x67" in chunk:
        return True  # H.264 SPS
    if b"\x00\x00\x00\x01\x65" in chunk or b"\x00\x00\x01\x65" in chunk:
        return True  # H.264 IDR
    if codec == "hevc" and (b"\x00\x00\x01\x26" in chunk or b"\x00\x00\x00\x01\x26" in chunk):
        return True  # HEVC SPS-ish
    return False


async def input_loop(reader: asyncio.StreamReader, output: str):
    """Receive input messages; inject via ydotool if present, else log."""
    ydotool = have("ydotool")
    while True:
        try:
            t, payload = await read_msg(reader)
        except (asyncio.IncompleteReadError, ConnectionError):
            return
        if t == T_REFUSE:
            log("client refuses codec:", payload.decode(errors="replace"))
            return "refuse"
        if t != T_INPUT:
            continue
        try:
            ev = json.loads(payload.decode())
        except Exception as e:
            log("bad input json:", e)
            continue
        if ydotool:
            inject_ydotool(ev)
        else:
            log("input", ev.get("t"), "(ydotool missing — not injected)")


def inject_ydotool(ev: dict):
    kind = ev.get("t")
    try:
        if kind == "move":
            x = int(float(ev.get("x", 0)) * 2560)
            y = int(float(ev.get("y", 0)) * 1440)
            subprocess.run(["ydotool", "mousemove", str(x), str(y)],
                           capture_output=True, timeout=2)
        elif kind == "button":
            b = int(ev.get("b", 1))
            code = {1: "0x110", 2: "0x112", 3: "0x111"}.get(b, "0x110")
            action = "click" if ev.get("down") else None
            if action:  # ydotool click = down+up; good enough for v1
                subprocess.run(["ydotool", "click", code], capture_output=True, timeout=2)
        elif kind == "scroll":
            dy = float(ev.get("dy", 0))
            clicks = max(1, int(abs(dy) / 40))
            code = "4" if dy > 0 else "5"
            for _ in range(min(clicks, 10)):
                subprocess.run(["ydotool", "click", code], capture_output=True, timeout=2)
        elif kind == "key":
            code = int(ev.get("code", 0))
            action = "keydown" if ev.get("down") else "keyup"
            subprocess.run(["ydotool", "key", f"{code}:1" if ev.get("down") else f"{code}:0"],
                           capture_output=True, timeout=2)
        elif kind == "text":
            subprocess.run(["ydotool", "type", str(ev.get("s", ""))],
                           capture_output=True, timeout=5)
    except Exception as e:
        log("inject failed:", e)


async def handle_client(reader, writer, args):
    peer = writer.get_extra_info("peername")
    log("client", peer)
    try:
        t, payload = await asyncio.wait_for(read_msg(reader), timeout=15)
    except Exception as e:
        log("hello timeout:", e)
        writer.close()
        return
    if t != T_HELLO:
        write_msg(writer, T_ERROR, b"expected hello")
        writer.close()
        return
    try:
        hello = json.loads(payload.decode())
    except Exception:
        write_msg(writer, T_ERROR, b"bad hello")
        writer.close()
        return
    want = hello.get("codecs", ["h264"])
    avail = ffmpeg_encoders()
    if args.test and "libx265" not in subprocess.run(
            ["ffmpeg", "-hide_banner", "-encoders"], capture_output=True, text=True).stdout:
        avail = [c for c in avail if c != "hevc"] or ["h264"]
    pick = next((c for c in want if c in avail), None)
    if args.codec != "auto":
        pick = args.codec if args.codec in avail else None
    if not pick:
        write_msg(writer, T_ERROR, f"no common codec (client={want} host={avail})".encode())
        writer.close()
        return
    width = int(hello.get("width", args.width))
    height = int(hello.get("height", args.height))
    if not args.test:
        # Real capture: the output's actual mode wins. The client's request
        # is a hint; telling MediaCodec the wrong size = black/garbage.
        # (2026-12-09: `hyprctl keyword monitor` is a no-op on Hyprland 0.57
        # Lua provider, so HEADLESS stays at its created 1920x1080.)
        real = query_output_size(args.output)
        if real:
            width, height = real
            log(f"output {args.output} real mode: {width}x{height}")
    log(f"negotiated {pick} {width}x{height} for {peer} (client={hello.get('panel')})")
    write_msg(writer, T_CONFIG, json.dumps(
        {"codec": pick, "width": width, "height": height,
         "fps": args.fps, "bitrate": args.bitrate_mbps}).encode())
    await writer.drain()

    cmd, actual, cap_path = build_capture_cmd(args, pick, width, height, args.fps, args.bitrate_mbps)
    log("capture:", " ".join(cmd))
    try:
        from collections import deque
        err_tail: deque[str] = deque(maxlen=10)

        async def drain_stderr():
            assert proc.stderr is not None
            while True:
                line = await proc.stderr.readline()
                if not line:
                    return
                err_tail.append(line.decode(errors="replace").rstrip())

        if cap_path:
            # file mode (wf-recorder): tail the growing Annex-B file.
            proc = await asyncio.create_subprocess_exec(
                *cmd, stdout=asyncio.subprocess.DEVNULL, stderr=asyncio.subprocess.PIPE)
        else:
            proc = await asyncio.create_subprocess_exec(
                *cmd, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
        err_task = asyncio.create_task(drain_stderr())
    except FileNotFoundError as e:
        write_msg(writer, T_ERROR, f"missing backend: {e}".encode())
        writer.close()
        return

    input_task = asyncio.create_task(input_loop(reader, args.output))
    pts0 = time.monotonic()
    keyframes = frames = dropped = 0
    seen_key = False
    cap_file = None
    if cap_path:
        # wf-recorder takes ~1 s to init VA-API before creating its output;
        # opening too early raises FileNotFoundError and drops the client
        # ("disconnected: null" on the Quest, 2026-12-09).
        for _ in range(100):
            if os.path.exists(cap_path):
                break
            if proc.returncode is not None:
                break
            await asyncio.sleep(0.1)
        try:
            cap_file = open(cap_path, "rb")
        except FileNotFoundError:
            log("capture file never appeared; encoder said:",
                " | ".join(err_tail) or "(nothing)")
            try:
                write_msg(writer, T_ERROR, b"encoder failed to start")
                await writer.drain()
            except Exception:
                pass
            input_task.cancel()
            err_task.cancel()
            try:
                proc.terminate()
            except ProcessLookupError:
                pass
            writer.close()
            return
    async def read_chunk() -> bytes:
        if cap_file is None:
            assert proc.stdout is not None
            return await proc.stdout.read(64 * 1024)
        while True:
            data = cap_file.read(64 * 1024)
            if data:
                return data
            if proc.returncode is not None:
                return b""
            await asyncio.sleep(0.02)
    try:
        while True:
            # Raw Annex-B from ffmpeg stdout or wf-recorder's tailed file.
            # Chunk boundaries are arbitrary — MediaCodec reassembles access
            # units. Forward as-is.
            chunk = await read_chunk()
            if not chunk:
                break
            is_key = is_keyframe_annexb(chunk, actual)
            if not seen_key:
                # Never start a decoder mid-GOP: P-frames without their
                # references decode as green blocks that persist until the
                # next keyframe. Hold until the first real keyframe (≤2 s
                # away with g=60).
                if not is_key:
                    continue
                seen_key = True
                log("first keyframe, streaming")
            pts = int((time.monotonic() - pts0) * 1_000_000)
            # backpressure: skip P-frames when socket backs up
            try:
                import fcntl, termios, array
                buf = array.array("i", [0])
                fcntl.ioctl(writer.get_extra_info("socket").fileno(), termios.TIOCOUTQ, buf, True)
                backlog_ms = buf[0] * 1000 // max(1, args.bitrate_mbps * 125000)
                if backlog_ms > 100 and not is_key:
                    dropped += 1
                    continue
            except Exception:
                pass
            flags = 1 if is_key else 0
            write_msg(writer, T_VIDEO, struct.pack("<QB", pts, flags) + chunk)
            frames += is_key
            try:
                await asyncio.wait_for(writer.drain(), timeout=2)
            except asyncio.TimeoutError:
                log("drain timeout, dropping client")
                break
            if input_task.done():
                if input_task.result() == "refuse":
                    log("client refused codec, closing")
                    break
    except (ConnectionError, asyncio.IncompleteReadError):
        pass
    finally:
        log(f"session end: frames~{frames} dropped~{dropped}")
        if err_tail:
            log("ffmpeg stderr:", " | ".join(err_tail))
        if frames == 0 and err_tail:
            try:
                write_msg(writer, T_ERROR,
                          ("encoder failed: " + " | ".join(err_tail)).encode())
                await writer.drain()
            except Exception:
                pass
        input_task.cancel()
        err_task.cancel()
        if cap_file is not None:
            try:
                cap_file.close()
            except Exception:
                pass
        try:
            proc.terminate()
        except ProcessLookupError:
            pass
        if cap_path:
            try:
                os.unlink(cap_path)
            except Exception:
                pass
        writer.close()


async def main_async(args):
    avail = ffmpeg_encoders()
    log(f"host={host_id()[:8]} encoders={avail} test={args.test} out={args.output}")
    if not avail:
        log("FATAL: ffmpeg missing or no usable encoder (need h264_vaapi/hevc_vaapi/libx264)")
        return 2
    server = await asyncio.start_server(lambda r, w: handle_client(r, w, args),
                                        None, args.port,  # dual-stack: :: + 0.0.0.0
                                        family=socket.AF_UNSPEC)
    addrs = ", ".join(s.getsockname()[0] for s in (server.sockets or []))
    log(f"listening on {addrs} (port {args.port})")
    async with server:
        await server.serve_forever()


def main():
    p = argparse.ArgumentParser(description="questhead host server")
    p.add_argument("--port", type=int, default=7710)
    p.add_argument("--width", type=int, default=2560)
    p.add_argument("--height", type=int, default=1440)
    p.add_argument("--fps", type=int, default=60)
    p.add_argument("--bitrate-mbps", type=int, default=20)
    p.add_argument("--codec", default="auto", choices=["auto", "h264", "hevc"])
    p.add_argument("--encoder", default="auto", choices=["auto", "vaapi", "x264"])
    p.add_argument("--output", default="HEADLESS-1", help="Hyprland headless output to capture")
    p.add_argument("--test", action="store_true", help="stream smpte test pattern, no capture")
    args = p.parse_args()
    try:
        return asyncio.run(main_async(args))
    except KeyboardInterrupt:
        return 0


if __name__ == "__main__":
    sys.exit(main())
