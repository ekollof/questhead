//! questhead server — Omarchy/Hyprland virtual display → QuestHead APK.
//!
//! One TCP connection = one virtual screen. Wire protocol: PROTOCOL.md.
//!
//! Two capture sources:
//!   * test  — `ffmpeg -f lavfi testsrc` on a pipe (no compositor needed)
//!   * real  — `wf-recorder -o <output>` writing to a temp file the server tails
//!
//! Why a temp file for wf-recorder: 0.6.0 emits ZERO bytes to any stdout pipe
//! (verified 2026-12-09), but appends fine to a seekable file.

use std::collections::{HashMap, VecDeque};
use std::io::{Read as _, Write as _};
use std::os::fd::AsRawFd;
use std::path::PathBuf;
use std::process::Stdio;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::tcp::{OwnedReadHalf, OwnedWriteHalf};
use tokio::net::{TcpListener, TcpStream};
use tokio::process::{Child, Command};
use tokio::sync::Mutex;

// ---- protocol ---------------------------------------------------------------

const T_HELLO: u8 = 0x10;
const T_CONFIG: u8 = 0x01;
const T_VIDEO: u8 = 0x02;
const T_INPUT: u8 = 0x11;
const T_REFUSE: u8 = 0x18;
const T_ERROR: u8 = 0x04;
// Output management (the slide-out menu): list / select / spawn / remove.
const T_LIST_OUTPUTS: u8 = 0x20;
const T_OUTPUTS: u8 = 0x21;
const T_SELECT_OUTPUT: u8 = 0x22;
const T_SPAWN_OUTPUT: u8 = 0x23;
const T_REMOVE_OUTPUT: u8 = 0x24;
const T_RESIZE_OUTPUT: u8 = 0x25;
/// Server -> client: your output is being removed; close your window.
const T_CLOSE_OUTPUT: u8 = 0x26;
/// Server -> client: one audio frame (raw s16le PCM, see AUDIO_* below).
const T_AUDIO: u8 = 0x30;

const MAX_MSG: u32 = 16 * 1024 * 1024;
const READ_CHUNK: usize = 64 * 1024;
/// Start dropping (to the next keyframe) above this much queued socket data.
const BACKLOG_MS_LIMIT: i64 = 300;

#[derive(Clone, Copy, PartialEq, Eq)]
enum Codec {
    H264,
    Hevc,
}

impl Codec {
    fn as_str(self) -> &'static str {
        match self {
            Codec::H264 => "h264",
            Codec::Hevc => "hevc",
        }
    }
    fn parse(s: &str) -> Option<Codec> {
        match s {
            "h264" => Some(Codec::H264),
            "hevc" => Some(Codec::Hevc),
            _ => None,
        }
    }
}

fn log(msg: impl AsRef<str>) {
    // Never panic on a broken stdout pipe (the serve wrapper pipes us
    // through tee; if tee dies, println! would abort the process — exactly
    // when the shutdown/watchdog paths most need to keep running).
    let mut out = std::io::stdout().lock();
    let _ = writeln!(out, "[questhead] {}", msg.as_ref());
    let _ = out.flush();
}

// ---- args -------------------------------------------------------------------

#[derive(Clone)]
struct Args {
    port: u16,
    width: u32,
    height: u32,
    fps: u32,
    bitrate_mbps: u32,
    codec: String,
    encoder: String,
    output: String,
    test: bool,
    audio: bool,
    audio_takeover: bool,
}

fn env_or<T: std::str::FromStr>(key: &str, default: T) -> T {
    std::env::var(key)
        .ok()
        .and_then(|v| v.trim().parse().ok())
        .unwrap_or(default)
}

fn env_str(key: &str, default: &str) -> String {
    std::env::var(key)
        .ok()
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty())
        .unwrap_or_else(|| default.to_string())
}

impl Args {
    fn parse() -> Result<Args, String> {
        // Environment defaults let the shell plugin tune the service through
        // an EnvironmentFile instead of rewriting ExecStart. CLI flags still win.
        let mut a = Args {
            port: env_or("QH_PORT", 7710),
            width: env_or("QH_WIDTH", 1920),
            height: env_or("QH_HEIGHT", 1080),
            fps: env_or("QH_FPS", 60),
            bitrate_mbps: env_or("QH_BITRATE", 20),
            codec: env_str("QH_CODEC", "auto"),
            encoder: env_str("QH_ENCODER", "auto"),
            output: env_str("QH_OUTPUT", ""),
            test: false,
            audio: env_or("QH_AUDIO", true),
            audio_takeover: env_or("QH_AUDIO_TAKEOVER", true),
        };
        let mut it = std::env::args().skip(1);
        while let Some(k) = it.next() {
            let mut val = |name: &str| -> Result<String, String> {
                it.next().ok_or_else(|| format!("{name} needs a value"))
            };
            match k.as_str() {
                "--port" => a.port = val("--port")?.parse().map_err(|_| "bad --port")?,
                "--width" => a.width = val("--width")?.parse().map_err(|_| "bad --width")?,
                "--height" => a.height = val("--height")?.parse().map_err(|_| "bad --height")?,
                "--fps" => a.fps = val("--fps")?.parse().map_err(|_| "bad --fps")?,
                "--bitrate-mbps" => {
                    a.bitrate_mbps = val("--bitrate-mbps")?.parse().map_err(|_| "bad --bitrate-mbps")?
                }
                "--codec" => a.codec = val("--codec")?,
                "--encoder" => a.encoder = val("--encoder")?,
                "--output" => a.output = val("--output")?,
                "--test" => a.test = true,
                "--no-audio" => a.audio = false,
                "--no-audio-takeover" => a.audio_takeover = false,
                "--help" | "-h" => {
                    println!(
                        "questhead-server [--port 7710] [--width W] [--height H] [--fps N]\n\
                         \x20 [--bitrate-mbps N] [--codec auto|h264|hevc]\n\
                         \x20 [--encoder auto|vaapi|x264] [--output HEADLESS-N] [--test]\n\
                         \x20 [--no-audio] [--no-audio-takeover]"
                    );
                    std::process::exit(0);
                }
                "--version" | "-V" => {
                    println!("questhead-server {}", env!("CARGO_PKG_VERSION"));
                    std::process::exit(0);
                }
                other => return Err(format!("unknown flag: {other}")),
            }
        }
        if !["auto", "h264", "hevc"].contains(&a.codec.as_str()) {
            return Err(format!("bad --codec {}", a.codec));
        }
        if !["auto", "vaapi", "x264"].contains(&a.encoder.as_str()) {
            return Err(format!("bad --encoder {}", a.encoder));
        }
        Ok(a)
    }
}

// ---- host helpers -----------------------------------------------------------

fn state_dir() -> PathBuf {
    let home = std::env::var("HOME").unwrap_or_else(|_| "/tmp".into());
    PathBuf::from(home).join(".local/share/questhead")
}

/// Remember which physical output to stream next time. Virtual screens are
/// deliberately not remembered: a fresh server must start on real monitors.
fn remember_output(name: &str) {
    if name.contains("HEADLESS") {
        return;
    }
    let dir = state_dir();
    let _ = std::fs::create_dir_all(&dir);
    let _ = std::fs::write(dir.join("headless"), name);
}

fn host_id() -> String {
    let dir = state_dir();
    let _ = std::fs::create_dir_all(&dir);
    let path = dir.join("host-id");
    if let Ok(s) = std::fs::read_to_string(&path) {
        let s = s.trim().to_string();
        if !s.is_empty() {
            return s;
        }
    }
    let id = std::fs::read_to_string("/proc/sys/kernel/random/uuid")
        .map(|s| s.trim().to_string())
        .unwrap_or_else(|_| format!("questhead-{}", std::process::id()));
    let _ = std::fs::write(&path, &id);
    id
}

fn have(cmd: &str) -> bool {
    std::env::var_os("PATH")
        .map(|paths| {
            std::env::split_paths(&paths).any(|p| {
                let f = p.join(cmd);
                f.is_file()
                    && std::fs::metadata(&f)
                        .map(|m| {
                            use std::os::unix::fs::PermissionsExt;
                            m.permissions().mode() & 0o111 != 0
                        })
                        .unwrap_or(false)
            })
        })
        .unwrap_or(false)
}

/// Encode-capable codecs on this host, preference order.
fn host_codecs() -> Vec<Codec> {
    let out = std::process::Command::new("ffmpeg")
        .args(["-hide_banner", "-encoders"])
        .output();
    let Ok(out) = out else { return Vec::new() };
    let s = String::from_utf8_lossy(&out.stdout);
    let mut v = Vec::new();
    if s.contains("hevc_vaapi") {
        v.push(Codec::Hevc);
    }
    if s.contains("h264_vaapi") || s.contains("libx264") {
        v.push(Codec::H264);
    }
    v
}

fn has_libx265() -> bool {
    std::process::Command::new("ffmpeg")
        .args(["-hide_banner", "-encoders"])
        .output()
        .map(|o| String::from_utf8_lossy(&o.stdout).contains("libx265"))
        .unwrap_or(false)
}

#[derive(Clone, Copy)]
struct Geometry {
    x: i64,
    y: i64,
    width: u32,
    height: u32,
    scale: f64,
}

/// Physical size + position + scale of a Hyprland output, from `hyprctl -j`.
/// `width`/`height` are the encoded (physical) pixels; position/scale are used
/// to map normalized touch coords onto the desktop for input injection.
fn query_output(name: &str) -> Option<Geometry> {
    let out = std::process::Command::new("hyprctl")
        .args(["monitors", "-j"])
        .output()
        .ok()?;
    let v: Value = serde_json::from_slice(&out.stdout).ok()?;
    for m in v.as_array()? {
        if m.get("name").and_then(|n| n.as_str()) == Some(name) {
            return Some(Geometry {
                x: m.get("x").and_then(|x| x.as_i64()).unwrap_or(0),
                y: m.get("y").and_then(|y| y.as_i64()).unwrap_or(0),
                width: m.get("width").and_then(|x| x.as_u64()).unwrap_or(1920) as u32,
                height: m.get("height").and_then(|x| x.as_u64()).unwrap_or(1080) as u32,
                scale: m.get("scale").and_then(|x| x.as_f64()).unwrap_or(1.0),
            });
        }
    }
    None
}

/// Tunables that can change while the service keeps running. A codec change is
/// announced to the client with a fresh config, which makes it rebuild its
/// decoder for the new stream.
struct Live {
    fps: std::sync::RwLock<u32>,
    bitrate: std::sync::RwLock<u32>,
    codec: std::sync::RwLock<String>,
    encoder: std::sync::RwLock<String>,
}

impl Live {
    fn new(fps: u32, bitrate: u32, codec: &str, encoder: &str) -> Arc<Self> {
        Arc::new(Live {
            fps: std::sync::RwLock::new(fps),
            bitrate: std::sync::RwLock::new(bitrate),
            codec: std::sync::RwLock::new(codec.to_string()),
            encoder: std::sync::RwLock::new(encoder.to_string()),
        })
    }

    fn fps(&self) -> u32 {
        *self.fps.read().unwrap()
    }

    fn bitrate(&self) -> u32 {
        *self.bitrate.read().unwrap()
    }

    fn codec(&self) -> String {
        self.codec.read().unwrap().clone()
    }

    fn encoder(&self) -> String {
        self.encoder.read().unwrap().clone()
    }

    fn set(&self, fps: Option<u32>, bitrate: Option<u32>, codec: Option<String>, encoder: Option<String>) {
        if let Some(f) = fps {
            *self.fps.write().unwrap() = f;
        }
        if let Some(b) = bitrate {
            *self.bitrate.write().unwrap() = b;
        }
        if let Some(c) = codec {
            *self.codec.write().unwrap() = c;
        }
        if let Some(e) = encoder {
            *self.encoder.write().unwrap() = e;
        }
    }
}

// ---- outputs ----------------------------------------------------------------

/// Which output each live session is streaming, so a second panel gets its own
/// screen instead of silently mirroring the first one.
#[derive(Default)]
struct Shared {
    active: std::sync::Mutex<HashMap<String, u32>>,
    /// Live sessions, so a control request can retune them in place.
    sessions: std::sync::Mutex<HashMap<u64, tokio::sync::mpsc::Sender<Ev>>>,
    next_id: std::sync::atomic::AtomicU64,
    /// Host-audio takeover state (see audio_acquire): the default sink
    /// is muted while any panel plays Quest audio, restored after the
    /// last one. The monitor tap is unaffected by mute (verified).
    audio_takeover: std::sync::Mutex<AudioTakeover>,
    /// Latest frame per live session, for the bar widget's headset-view
    /// preview (control "snapshot" decodes one on demand).
    snapshots: std::sync::Mutex<HashMap<u64, SessionFrame>>,
}

/// Refcounted host-sink mute held by live audio sessions.
#[derive(Default)]
struct AudioTakeover {
    users: u32,
    /// Sink we muted (None = not holding, or it was already muted).
    muted_sink: Option<String>,
    was_muted: bool,
}

/// Latest frames of one streaming session: every access unit since
/// the last keyframe (first entry is the keyframe, params included
/// per finish_au). A snapshot decodes the whole short sequence and
/// picks its last frame — a lone P-frame alone is undecodable.
struct SessionFrame {
    output: String,
    codec: Codec,
    seq: Vec<Vec<u8>>,
    at: Instant,
    /// Last pointer/key input from this session: fallback proxy for
    /// "the panel the user is looking at right now".
    last_input: Option<Instant>,
    /// Client-reported active panel (explicit "viewing" heartbeat):
    /// wins over last_input for snapshot/monitor default selection.
    viewing: bool,
    /// Panel surface size as reported by the client, for letterboxing
    /// snapshots to the exact headset framing (0 = default 16:9).
    view_w: u32,
    view_h: u32,
}

impl Shared {
    fn busy_names(&self) -> Vec<String> {
        self.active.lock().unwrap().keys().cloned().collect()
    }

    fn register(&self, tx: tokio::sync::mpsc::Sender<Ev>) -> u64 {
        let id = self.next_id.fetch_add(1, Ordering::SeqCst) + 1;
        self.sessions.lock().unwrap().insert(id, tx);
        id
    }

    fn unregister(&self, id: u64) {
        self.sessions.lock().unwrap().remove(&id);
    }

    fn count(&self) -> usize {
        self.sessions.lock().unwrap().len()
    }

    /// Ask every live session to pick up new tunables. Each one restarts its
    /// capture and announces the result to its client.
    fn retune(&self, fps: u32, bitrate: u32) {
        let senders: Vec<_> = self.sessions.lock().unwrap().values().cloned().collect();
        for tx in senders {
            tokio::spawn(async move {
                let _ = tx.send(Ev::Cmd(Cmd::Retune(fps, bitrate))).await;
            });
        }
    }

    fn session_senders(&self) -> Vec<tokio::sync::mpsc::Sender<Ev>> {
        self.sessions.lock().unwrap().values().cloned().collect()
    }

    /// Tell every session to re-send its outputs list, so control panels
    /// refresh when screens are created/removed by someone else.
    fn broadcast_list(&self) {
        for tx in self.session_senders() {
            tokio::spawn(async move {
                let _ = tx.send(Ev::Cmd(Cmd::List)).await;
            });
        }
    }
}

impl Shared {
    fn claim(&self, name: &str) {
        *self.active.lock().unwrap().entry(name.to_string()).or_insert(0) += 1;
    }

    fn release(&self, name: &str) {
        let mut a = self.active.lock().unwrap();
        if let Some(v) = a.get_mut(name) {
            *v = v.saturating_sub(1);
            if *v == 0 {
                a.remove(name);
            }
        }
    }

    fn busy(&self, name: &str) -> bool {
        self.active.lock().unwrap().get(name).copied().unwrap_or(0) > 0
    }

    /// Prefer the requested output, then any free physical monitor, then any
    /// free existing virtual screen. NEVER creates a headless output:
    /// virtual screens are only created by explicit user action (New Screen
    /// presets, spawn commands). If everything is busy, share an existing
    /// output instead of spawning — two panels can capture the same
    /// monitor, and the user can delete unwanted virtual screens knowing
    /// they will not resurrect on the next reconnect.
    async fn pick(&self, wanted: &str, _width: u32, _height: u32) -> String {
        let outs = read_monitors().await;
        let exists = outs.iter().any(|o| o.name == wanted);
        if exists && !self.busy(wanted) {
            return wanted.to_string();
        }

        if let Some(name) = self.free_physical(&outs) {
            if wanted.is_empty() || !exists {
                log(format!("using physical output {name}"));
            } else {
                log(format!("{wanted} is in use, using physical output {name}"));
            }
            remember_output(&name);
            return name;
        }

        for o in outs.iter().filter(|o| o.is_virtual()) {
            if !self.busy(&o.name) {
                log(format!("{wanted} is in use, giving this panel {}", o.name));
                return o.name.clone();
            }
        }

        // Everything is busy (or the requested name is gone): share an
        // existing output. Prefer the requested one, then any physical.
        if exists {
            log(format!("{wanted} is in use, sharing it with this panel"));
            return wanted.to_string();
        }
        if let Some(o) = outs.iter().find(|o| !o.is_virtual()) {
            log(format!("{wanted} is gone, sharing {} instead", o.name));
            remember_output(&o.name);
            return o.name.clone();
        }
        outs.first().map(|o| o.name.clone()).unwrap_or_default()
    }

    fn free_physical(&self, outs: &[OutputInfo]) -> Option<String> {
        outs.iter()
            .filter(|o| !o.is_virtual() && !self.busy(&o.name))
            .max_by_key(|o| o.focused)
            .map(|o| o.name.clone())
    }
}

#[derive(Clone)]
struct OutputInfo {
    name: String,
    width: u32,
    height: u32,
    x: i64,
    scale: f64,
    focused: bool,
}

impl OutputInfo {
    fn is_virtual(&self) -> bool {
        self.name.contains("HEADLESS")
    }
}

async fn read_monitors() -> Vec<OutputInfo> {
    let Ok(out) = Command::new("hyprctl").args(["monitors", "-j"]).output().await else {
        return Vec::new();
    };
    let Ok(v) = serde_json::from_slice::<Value>(&out.stdout) else {
        return Vec::new();
    };
    let mut res = Vec::new();
    for m in v.as_array().into_iter().flatten() {
        let name = m.get("name").and_then(|x| x.as_str()).unwrap_or("");
        if name.is_empty() {
            continue;
        }
        res.push(OutputInfo {
            name: name.to_string(),
            width: m.get("width").and_then(|x| x.as_u64()).unwrap_or(0) as u32,
            height: m.get("height").and_then(|x| x.as_u64()).unwrap_or(0) as u32,
            x: m.get("x").and_then(|x| x.as_i64()).unwrap_or(0),
            scale: m.get("scale").and_then(|x| x.as_f64()).unwrap_or(1.0),
            focused: m.get("focused").and_then(|x| x.as_bool()).unwrap_or(false),
        });
    }
    res
}

fn outputs_payload(current: &str, outs: &[OutputInfo]) -> Value {
    let arr: Vec<Value> = outs
        .iter()
        .map(|o| {
            json!({
                "name": o.name,
                "width": o.width,
                "height": o.height,
                "scale": o.scale,
                "kind": if o.is_virtual() { "virtual" } else { "physical" },
            })
        })
        .collect();
    json!({ "current": current, "outputs": arr })
}

/// Create a headless output, size it, and place it right of everything else.
async fn create_headless(width: u32, height: u32) -> Option<String> {
    let before: Vec<String> = read_monitors().await.into_iter().map(|o| o.name).collect();
    let _ = Command::new("hyprctl")
        .args(["output", "create", "headless"])
        .output()
        .await;

    for _ in 0..50 {
        tokio::time::sleep(Duration::from_millis(100)).await;
        let now = read_monitors().await;
        let Some(new) = now
            .iter()
            .find(|o| !before.contains(&o.name) && o.is_virtual())
        else {
            continue;
        };
        let right = now
            .iter()
            .filter(|x| x.name != new.name)
            .map(|x| x.x + x.width as i64)
            .max()
            .unwrap_or(0);
        // Hyprland 0.57's Lua provider is the only working way to set a mode.
        let lua = format!(
            "hl.monitor({{output=\"{}\", mode=\"{}x{}@60\", position=\"{}x0\", scale=1}})",
            new.name, width, height, right
        );
        let _ = Command::new("hyprctl")
            .args(["dispatch", &lua])
            .output()
            .await;
        tokio::time::sleep(Duration::from_millis(300)).await;
        return Some(new.name.clone());
    }
    None
}

async fn remove_output(name: &str) -> bool {
    if !name.contains("HEADLESS") {
        return false; // never tear down a physical monitor
    }
    Command::new("hyprctl")
        .args(["output", "remove", name])
        .output()
        .await
        .map(|o| o.status.success())
        .unwrap_or(false)
}

// ---- capture ----------------------------------------------------------------

/// Events flowing into the session loop. Chunks and control commands share one
/// channel so the loop can swap capture sources without borrowing gymnastics.
///
/// Chunks carry the capture generation: shutting a source down makes its reader
/// task emit a final Eof, and without the tag that stale Eof would end the
/// session right after a successful screen switch.
enum Ev {
    Chunk(u64, Vec<u8>),
    /// One 10ms PCM frame (AUDIO_FRAME_BYTES), already capture-paced.
    Audio(Vec<u8>),
    Cmd(Cmd),
    Eof(u64),
}

enum Cmd {
    List,
    Select(String),
    Spawn(u32, u32),
    Remove(String),
    /// This session's output is being removed by someone else; tell the
    /// client to close its window, then end the session.
    CloseOutput(String),
    Resize(String, u32, u32),
    /// Change frame rate / bitrate without restarting the service.
    Retune(u32, u32),
}

struct Capture {
    child: Child,
    stderr_tail: Arc<Mutex<VecDeque<String>>>,
}

fn build_capture(
    args: &Args,
    codec: Codec,
    width: u32,
    height: u32,
    output: &str,
    fps: u32,
    bitrate: u32,
    encoder: &str,
) -> Vec<String> {
    let br = format!("{bitrate}M");
    let fps = fps.to_string();
    // Keyframe interval in frames: ~0.5s, so recovery after a drop is quick
    // without paying keyframe cost every frame.
    let gop = (args.fps / 2).max(10);
    let g_opt = format!("g={gop}");
    let keyint = format!("keyint={gop}:min-keyint={gop}:repeat-headers=1");
    let g_flag = gop.to_string();

    if args.test {
        let src = format!("testsrc=size={width}x{height}:rate={fps}");
        let mut cmd: Vec<String> = vec![
            "ffmpeg".into(),
            "-hide_banner".into(),
            "-loglevel".into(),
            "error".into(),
            // -re paces the synthetic source at real time; without it lavfi
            // floods the link at hundreds of fps.
            "-re".into(),
            "-f".into(),
            "lavfi".into(),
            "-i".into(),
            src,
        ];
        if codec == Codec::Hevc {
            cmd.extend(
                [
                    "-c:v", "libx265", "-b:v", &br, "-maxrate", &br, "-bufsize", &br,
                    "-x265-params", &keyint,
                    "-f", "hevc", "-",
                ]
                .map(String::from),
            );
        } else {
            cmd.extend(
                [
                    "-c:v", "libx264", "-preset", "veryfast", "-tune", "zerolatency",
                    "-b:v", &br, "-maxrate", &br, "-bufsize", &br, "-g", &g_flag, "-bf", "0",
                    "-pix_fmt", "yuv420p", "-f", "h264", "-",
                ]
                .map(String::from),
            );
        }
        return cmd;
    }

    // Real capture.
    //
    // `-f /dev/stdout` (NOT `-f -`, which wf-recorder treats as a literal
    // file named "-"): the encoder writes raw Annex-B straight to our pipe.
    // An earlier version tailed a temp file, which cost ~1.5 s of extra
    // latency because wf-recorder flushes files in 512 KiB bursts.
    let mut cmd: Vec<String> = vec![
        "wf-recorder".into(),
        "-o".into(),
        output.to_string(),
        "-r".into(),
        fps,
        "-D".into(), // constant framerate: damage tracking starves static screens
        "-f".into(),
        "/dev/stdout".into(),
    ];
    if codec == Codec::Hevc && encoder != "x264" {
        cmd.extend(
            [
                "-c", "hevc_vaapi", "-d", "/dev/dri/renderD128", "-p", &format!("b={br}"),
                // maxrate matters: without it the encoder undershoots on static
                // content and the 128K AVIO buffer turns into ~0.5s of latency.
                "-p", &format!("maxrate={br}"), "-p", &g_opt, "--muxer", "hevc",
            ]
            .map(String::from),
        );
    } else if encoder != "x264" {
        cmd.extend(
            [
                "-c", "h264_vaapi", "-d", "/dev/dri/renderD128", "-p", &format!("b={br}"),
                "-p", &format!("maxrate={br}"), "-p", &g_opt, "--muxer", "h264",
            ]
            .map(String::from),
        );
    } else {
        cmd.extend(
            [
                "-c", "libx264", "-p", "preset=veryfast", "-p", "tune=zerolatency",
                "-p", &g_opt, "-p", "bf=0", "-p", &format!("b={br}"),
                "--muxer", "h264",
            ]
            .map(String::from),
        );
    }
    cmd
}

/// Audio we forward: raw PCM s16le, stereo. No codec conversion —
/// 1.5 Mbps on the same trusted LAN that already carries 20 Mbps of
/// video, and zero encode/decode latency or pairing bugs. The config
/// message advertises the codec name so Opus can replace this later
/// without a protocol break.
const AUDIO_RATE: u32 = 48_000;
const AUDIO_CHANNELS: u32 = 2;
/// 10ms of stereo s16le per T_AUDIO message.
const AUDIO_FRAME_BYTES: usize = (AUDIO_RATE as usize / 100) * AUDIO_CHANNELS as usize * 2;

fn pactl(args: &[&str]) -> Option<String> {
    let out = std::process::Command::new("pactl").args(args).output().ok()?;
    out.status
        .success()
        .then(|| String::from_utf8_lossy(&out.stdout).trim().to_string())
}

fn default_sink() -> Option<String> {
    pactl(&["get-default-sink"]).filter(|s| !s.is_empty())
}

fn sink_muted(sink: &str) -> Option<bool> {
    pactl(&["get-sink-mute", sink]).map(|s| s.contains("yes"))
}

fn set_sink_mute(sink: &str, muted: bool) {
    let _ = pactl(&["set-sink-mute", sink, if muted { "1" } else { "0" }]);
}

/// Mirrors the takeover for the key watchdog: if we die abruptly while
/// holding the sink muted, the watchdog restores it from this file.
fn audio_state_file() -> PathBuf {
    state_dir().join("audio-takeover")
}

/// Restore a host-sink mute recorded in the state file (by a previous,
/// now-dead instance, or by us before an abrupt death). Returns true
/// if a state file was found and applied. Used at startup (reconcile
/// leftovers so a fresh session never inherits "already muted" from a
/// dead instance) and by the key watchdog on parent death.
fn restore_from_state_file() -> bool {
    let state_file = audio_state_file();
    let Ok(content) = std::fs::read_to_string(&state_file) else {
        return false;
    };
    let mut lines = content.lines();
    if let (Some(sink), Some(was)) = (lines.next(), lines.next()) {
        let sink = sink.trim();
        if !sink.is_empty() {
            set_sink_mute(sink, was.trim() == "1");
            log(format!("audio takeover: restored host sink {sink} from state file"));
        }
    }
    let _ = std::fs::remove_file(&state_file);
    true
}

impl Shared {
    /// First audio session mutes the host's default sink: the desktop
    /// goes quiet while the Quest keeps playing via the monitor tap
    /// (mute does not silence the monitor — verified). The prior mute
    /// state is recorded and restored exactly on last release.
    fn audio_acquire(&self) {
        let mut t = self.audio_takeover.lock().unwrap();
        t.users = t.users.saturating_add(1);
        if t.users > 1 || t.muted_sink.is_some() {
            return;
        }
        let Some(sink) = default_sink() else {
            log("audio takeover: no default sink, host stays audible");
            return;
        };
        let was = sink_muted(&sink).unwrap_or(false);
        t.was_muted = was;
        if was {
            log("audio takeover: sink already muted, nothing to restore");
            return;
        }
        set_sink_mute(&sink, true);
        let _ = std::fs::create_dir_all(state_dir());
        let _ = std::fs::write(audio_state_file(), format!("{sink}\n0\n"));
        t.muted_sink = Some(sink.clone());
        log(format!("audio takeover: muted host sink {sink} while panels are open"));
    }

    fn audio_release(&self) {
        let mut t = self.audio_takeover.lock().unwrap();
        t.users = t.users.saturating_sub(1);
        if t.users == 0 {
            Self::audio_restore_locked(&mut t);
        }
    }

    /// Signal-shutdown path: restore even if sessions are still counted.
    fn audio_restore_all(&self) {
        let mut t = self.audio_takeover.lock().unwrap();
        t.users = 0;
        Self::audio_restore_locked(&mut t);
    }

    fn audio_restore_locked(t: &mut AudioTakeover) {
        if let Some(sink) = t.muted_sink.take() {
            set_sink_mute(&sink, t.was_muted);
            let _ = std::fs::remove_file(audio_state_file());
            log(format!("audio takeover: restored host sink {sink}"));
        }
    }
}

fn png_dims(path: &std::path::Path) -> Option<(u32, u32)> {
    let mut f = std::fs::File::open(path).ok()?;
    let mut ihdr = [0u8; 24];
    f.read_exact(&mut ihdr).ok()?;
    if &ihdr[0..8] != b"\x89PNG\r\n\x1a\n" {
        return None;
    }
    Some((
        u32::from_be_bytes(ihdr[16..20].try_into().ok()?),
        u32::from_be_bytes(ihdr[20..24].try_into().ok()?),
    ))
}

impl Shared {
    fn store_snapshot(&self, id: u64, output: &str, codec: Codec, au: &AccessUnit) {
        let mut map = self.snapshots.lock().unwrap();
        let e = map.entry(id).or_insert_with(|| SessionFrame {
            output: output.to_string(),
            codec,
            seq: Vec::new(),
            at: Instant::now(),
            last_input: None,
            viewing: false,
            view_w: 0,
            view_h: 0,
        });
        e.output = output.to_string();
        e.codec = codec;
        if au.key {
            e.seq.clear();
            e.seq.push(au.data.clone());
            e.at = Instant::now();
        } else if !e.seq.is_empty() {
            // GOP is ~0.5s (~30 AUs); the cap is purely defensive
            // against a misconfigured encoder with a huge keyint.
            if e.seq.len() >= 900 {
                e.seq.clear();
            } else {
                e.seq.push(au.data.clone());
                e.at = Instant::now();
            }
        }
    }

    fn drop_snapshot(&self, id: u64) {
        self.snapshots.lock().unwrap().remove(&id);
    }

    /// Mark a session as the one being interacted with (input received).
    fn note_input(&self, id: u64) {
        if let Some(e) = self.snapshots.lock().unwrap().get_mut(&id) {
            e.last_input = Some(Instant::now());
        }
    }

    /// Mark a session as the panel the user is looking at (client's
    /// active panel), recording its surface size for framing.
    fn set_viewing(&self, id: u64, vw: u32, vh: u32) {
        let mut map = self.snapshots.lock().unwrap();
        for e in map.values_mut() {
            e.viewing = false;
        }
        if let Some(e) = map.get_mut(&id) {
            e.viewing = true;
            if vw > 0 && vh > 0 {
                e.view_w = vw;
                e.view_h = vh;
            }
        }
    }

    /// Decode the freshest session frame to a small PNG for the bar
    /// widget's headset-view preview. `want` filters by output name
    /// ("" = freshest overall). Writes atomically to
    /// $XDG_RUNTIME_DIR/questhead-snapshot.png and reports its path.
    async fn snapshot_png(&self, want: &str) -> Result<Value, String> {
        let (codec, bytes, first_au, frame_count, output, view_w, view_h, age_ms) = {
            let map = self.snapshots.lock().unwrap();
            let s = map
                .values()
                .filter(|s| want.is_empty() || s.output == want)
                // Default = the panel the user is looking at: explicit
                // client "viewing" report first, then latest input,
                // then freshest frame (every panel streams all the time).
                .max_by_key(|s| (s.viewing, s.last_input, s.at))
                .ok_or_else(|| "no panel streaming".to_string())?;
            if s.seq.is_empty() {
                return Err("no keyframe yet".to_string());
            }
            let total: usize = s.seq.iter().map(Vec::len).sum();
            let mut bytes = Vec::with_capacity(total);
            for au in &s.seq {
                bytes.extend_from_slice(au);
            }
            (
                s.codec,
                bytes,
                s.seq[0].clone(),
                s.seq.len(),
                s.output.clone(),
                s.view_w,
                s.view_h,
                s.at.elapsed().as_millis() as u64,
            )
        };
        let dir = control_path()
            .parent()
            .map(|p| p.to_path_buf())
            .unwrap_or_else(|| PathBuf::from("/tmp"));
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let tmp_in = dir.join(format!("questhead-snap-{}-{nanos}.bin", std::process::id()));
        let tmp_out = tmp_in.with_extension("png");
        std::fs::write(&tmp_in, &bytes).map_err(|e| format!("snapshot write: {e}"))?;
        // Decode the whole since-keyframe sequence, keep only its
        // last frame (a lone P-frame has no references to decode from).
        // Frame it exactly like the headset panel: content scaled to
        // fit the panel aspect, letterboxed on black (default 16:9
        // until the client reports its surface size).
        let (canvas_w, canvas_h) = if view_w > 0 && view_h > 0 {
            let h = ((480.0 * view_h as f64 / view_w as f64) / 2.0).round() * 2.0;
            (480u32, (h as u32).max(2))
        } else {
            (480u32, 270u32)
        };
        let fit = format!(
            "scale={canvas_w}:{canvas_h}:force_original_aspect_ratio=decrease,pad={canvas_w}:{canvas_h}:(ow-iw)/2:(oh-ih)/2"
        );
        let vf = format!("select='eq(n\\,{})',{fit}", frame_count - 1);
        let run = Command::new("ffmpeg")
            .args([
                "-y", "-loglevel", "error", "-f", codec.as_str(),
                "-i", &tmp_in.to_string_lossy(),
                "-vf", &vf, "-frames:v", "1",
                &tmp_out.to_string_lossy(),
            ])
            .stdin(Stdio::null())
            .output();
        let outcome = tokio::time::timeout(Duration::from_secs(3), run).await;
        let ok = matches!(outcome, Ok(Ok(ref o)) if o.status.success());
        if !ok {
            let detail = match &outcome {
                Ok(Ok(o)) => format!(
                    "rc={:?} stderr={}",
                    o.status,
                    String::from_utf8_lossy(&o.stderr).trim()
                ),
                Ok(Err(e)) => format!("spawn: {e}"),
                Err(_) => "timeout".to_string(),
            };
            log(format!(
                "snapshot ffmpeg {} failed: {detail} (in={}, out={}, bytes={}, out_exists={})",
                codec.as_str(),
                tmp_in.display(),
                tmp_out.display(),
                bytes.len(),
                tmp_out.exists()
            ));
        }
        let _ = std::fs::remove_file(&tmp_in);
        if !ok {
            let _ = std::fs::remove_file(&tmp_out);
            return Err("snapshot decode failed".to_string());
        }
        if !tmp_out.exists() {
            // ffmpeg can exit 0 having decoded zero frames without
            // writing output. Fall back to the keyframe alone (always
            // standalone-decodable, at most one GOP stale).
            log("snapshot ffmpeg: select produced no frame, retrying keyframe only");
            if let Ok(()) = std::fs::write(&tmp_in, &first_au) {
                let run2 = Command::new("ffmpeg")
                    .args([
                        "-y", "-loglevel", "error", "-f", codec.as_str(),
                        "-i", &tmp_in.to_string_lossy(),
                        "-frames:v", "1", "-vf", &fit,
                        &tmp_out.to_string_lossy(),
                    ])
                    .stdin(Stdio::null())
                    .output();
                let _ = tokio::time::timeout(Duration::from_secs(3), run2).await;
                let _ = std::fs::remove_file(&tmp_in);
            }
            if !tmp_out.exists() {
                return Err("snapshot decode produced no frame".to_string());
            }
        }
        let (w, h) = png_dims(&tmp_out).unwrap_or((480, 270));
        let snap_path = dir.join("questhead-snapshot.png");
        if let Err(e) = std::fs::rename(&tmp_out, &snap_path) {
            log(format!(
                "snapshot rename {} -> {} failed: {e} (src_exists={})",
                tmp_out.display(),
                snap_path.display(),
                tmp_out.exists()
            ));
            return Err(format!("snapshot rename: {e}"));
        }
        Ok(json!({
            "ok": true,
            "path": snap_path.to_string_lossy(),
            "output": output,
            "width": w,
            "height": h,
            "ageMs": age_ms,
        }))
    }
}

/// Pulse source to capture: the default sink's monitor, via pactl
/// (QH_AUDIO_SOURCE overrides with an explicit source name).
fn audio_source() -> String {
    if let Ok(s) = std::env::var("QH_AUDIO_SOURCE") {
        let s = s.trim();
        if !s.is_empty() {
            return s.to_string();
        }
    }
    if let Some(sink) = default_sink() {
        return format!("{sink}.monitor");
    }
    "@DEFAULT_MONITOR@".to_string()
}

/// Start per-session audio capture (ffmpeg pulse -> raw PCM on stdout)
/// and frame it into the session channel. The child is kill_on_drop:
/// it lives exactly as long as this session's handle. Returns None if
/// ffmpeg/pulse is unavailable — video streaming continues regardless.
fn spawn_audio(tx: tokio::sync::mpsc::Sender<Ev>) -> Option<Child> {
    let src = audio_source();
    let mut c = Command::new("ffmpeg");
    c.args([
        "-hide_banner", "-loglevel", "error",
        "-f", "pulse", "-i", &src,
        "-vn", "-ac", &AUDIO_CHANNELS.to_string(), "-ar", &AUDIO_RATE.to_string(),
        "-c:a", "pcm_s16le", "-f", "s16le", "-",
    ]);
    c.stdin(Stdio::null());
    c.stdout(Stdio::piped());
    c.stderr(Stdio::piped());
    c.kill_on_drop(true);
    let mut child = c.spawn().ok()?;
    if let Some(mut err) = child.stderr.take() {
        tokio::spawn(async move {
            let mut buf = [0u8; 1024];
            loop {
                match err.read(&mut buf).await {
                    Ok(0) | Err(_) => break,
                    Ok(n) => log(format!(
                        "audio ffmpeg: {}",
                        String::from_utf8_lossy(&buf[..n]).trim()
                    )),
                }
            }
        });
    }
    let mut rd = child.stdout.take()?;
    tokio::spawn(async move {
        let mut acc: Vec<u8> = Vec::with_capacity(AUDIO_FRAME_BYTES * 2);
        let mut buf = [0u8; 4096];
        let mut dropped: u64 = 0;
        loop {
            match rd.read(&mut buf).await {
                Ok(0) | Err(_) => break,
                Ok(n) => {
                    acc.extend_from_slice(&buf[..n]);
                    while acc.len() >= AUDIO_FRAME_BYTES {
                        let frame: Vec<u8> = acc.drain(..AUDIO_FRAME_BYTES).collect();
                        // The Ev channel is shared with bursty video
                        // chunks: on Full, retry briefly (the reader
                        // is async, so this just paces capture) and
                        // only drop if the client is truly stalled.
                        let mut tries = 0;
                        loop {
                            match tx.try_send(Ev::Audio(frame.clone())) {
                                Ok(()) => break,
                                Err(tokio::sync::mpsc::error::TrySendError::Closed(_)) => return,
                                Err(_) => {
                                    tries += 1;
                                    if tries >= 25 {
                                        dropped += 1;
                                        if dropped % 100 == 1 {
                                            log("audio: session busy, dropping frames");
                                        }
                                        break;
                                    }
                                    tokio::time::sleep(Duration::from_millis(2)).await;
                                }
                            }
                        }
                    }
                }
            }
        }
        log("audio capture ended");
    });
    log(format!("audio capture from {src} ({AUDIO_RATE}Hz stereo pcm)"));
    Some(child)
}

async fn spawn_capture(
    cmdline: &[String],
    tx: tokio::sync::mpsc::Sender<Ev>,
    generation: u64,
) -> std::io::Result<Capture> {
    let mut c = Command::new(&cmdline[0]);
    c.args(&cmdline[1..]);
    c.stdout(Stdio::piped());
    c.stderr(Stdio::piped());
    let mut child = c.spawn()?;

    // Drain stderr so the encoder never blocks on a full pipe, and keep the
    // tail for the post-mortem log.
    let tail = Arc::new(Mutex::new(VecDeque::<String>::new()));
    if let Some(mut err) = child.stderr.take() {
        let t = tail.clone();
        tokio::spawn(async move {
            let mut buf = [0u8; 4096];
            let mut line = String::new();
            loop {
                match err.read(&mut buf).await {
                    Ok(0) | Err(_) => break,
                    Ok(n) => {
                        line.push_str(&String::from_utf8_lossy(&buf[..n]));
                        while let Some(i) = line.find('\n') {
                            let l = line[..i].trim().to_string();
                            line.drain(..=i);
                            if !l.is_empty() {
                                let mut tl = t.lock().await;
                                if tl.len() == 10 {
                                    tl.pop_front();
                                }
                                tl.push_back(l);
                            }
                        }
                    }
                }
            }
        });
    }

    // Pump stdout into the session channel, so switching sources is just
    // "kill this child, start another" with no shared reader state.
    if let Some(mut out) = child.stdout.take() {
        tokio::spawn(async move {
            let mut buf = vec![0u8; READ_CHUNK];
            loop {
                match out.read(&mut buf).await {
                    Ok(0) | Err(_) => break,
                    Ok(n) => {
                        if tx.send(Ev::Chunk(generation, buf[..n].to_vec())).await.is_err() {
                            return;
                        }
                    }
                }
            }
            let _ = tx.send(Ev::Eof(generation)).await;
        });
    }

    Ok(Capture { child, stderr_tail: tail })
}

impl Capture {
    async fn shutdown(&mut self) {
        let _ = self.child.start_kill();
        let _ = self.child.wait().await;
    }
}

// ---- Annex-B access-unit splitter -------------------------------------------

/// Splits a raw Annex-B byte stream into whole access units.
///
/// The Python predecessor forwarded arbitrary 64 KiB reads and guessed the
/// keyframe flag by looking for an SPS byte pattern inside the chunk — so the
/// flag was often wrong and the decoder was handed mid-GOP slices, which is
/// exactly what green blocks are made of. This parser emits one access unit
/// per VCL NAL, with an exact keyframe flag, and re-inserts cached SPS/PPS
/// before keyframes that lack them.
struct AnnexB {
    buf: Vec<u8>,
    codec: Codec,
    /// Latest VPS/SPS/PPS NALs, with start codes, in arrival order.
    params: Vec<Vec<u8>>,
    /// Access unit under construction. MUST outlive a single `push()`: a read
    /// pass usually ends mid-frame, and keeping this local silently discarded
    /// the last frame of every chunk.
    au: Vec<u8>,
    au_key: bool,
    au_has_params: bool,
    au_has_vcl: bool,
}

struct AccessUnit {
    data: Vec<u8>,
    key: bool,
}
/// Find an Annex-B start code at or after `from`. Returns (index, len).
///
/// Must NOT scan before `from`: the buffer keeps already-emitted NALs until the
/// end of a pass, and clamping backwards there re-emits them (the bug that
/// produced ~8x phantom access units when tailing a growing file).
fn find_start_code(b: &[u8], from: usize) -> Option<(usize, usize)> {
    if from + 3 > b.len() {
        return None;
    }
    let mut i = from;
    while i + 3 <= b.len() {
        if b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1 {
            return Some((i, 3));
        }
        i += 1;
    }
    None
}

/// NAL header facts: (nal_type, is_vcl, is_key, is_param).
fn classify(codec: Codec, header: u8) -> (u8, bool, bool, bool) {
    match codec {
        Codec::H264 => {
            let t = header & 0x1F;
            (t, (1..=5).contains(&t), t == 5, t == 7 || t == 8)
        }
        Codec::Hevc => {
            let t = (header >> 1) & 0x3F;
            (t, t <= 31, (16..=21).contains(&t), (32..=34).contains(&t))
        }
    }
}

impl AnnexB {
    fn new(codec: Codec) -> Self {
        AnnexB {
            buf: Vec::with_capacity(READ_CHUNK * 2),
            codec,
            params: Vec::new(),
            au: Vec::new(),
            au_key: false,
            au_has_params: false,
            au_has_vcl: false,
        }
    }

    fn push(&mut self, data: &[u8]) -> Vec<AccessUnit> {
        self.buf.extend_from_slice(data);
        self.drain_units(false)
    }

    /// Emit the trailing access unit. A NAL is normally only known to be
    /// complete once the next start code arrives, so the last frame of a
    /// stream would otherwise sit in the buffer forever.
    fn flush(&mut self) -> Vec<AccessUnit> {
        self.drain_units(true)
    }

    fn drain_units(&mut self, flush: bool) -> Vec<AccessUnit> {
        let codec = self.codec;
        let mut out = Vec::new();
        let mut pos = 0usize;

        loop {
            let Some((s, _)) = find_start_code(&self.buf, pos) else { break };
            let e = match find_start_code(&self.buf, s + 3) {
                Some((e, _)) => e,
                None if flush => self.buf.len(),
                None => break,
            };
            if e <= s || e - s < 4 {
                pos = e;
                continue;
            }
            let (kind, is_vcl, is_key, is_param) =
                classify(codec, self.buf[s + 3]);

            // Does this NAL begin a new picture? Slices of one frame (sliced
            // threads, which `tune=zerolatency` turns on) belong to the same
            // picture and must stay in one access unit.
            let starts_new = if is_vcl {
                starts_new_picture(codec, &self.buf[s..e])
            } else {
                true
            };
            if self.au_has_vcl && starts_new {
                let done = std::mem::take(&mut self.au);
                out.push(finish_au(&self.params, done, self.au_key, self.au_has_params));
                self.au_key = false;
                self.au_has_params = false;
                self.au_has_vcl = false;
            }

            if is_param {
                // Keep one of each type, newest wins (VPS/SPS/PPS are tiny).
                let mut replaced = false;
                for slot in self.params.iter() {
                    if slot.len() > 3 && classify(codec, slot[3]).0 == kind {
                        replaced = true;
                        break;
                    }
                }
                let nal = self.buf[s..e].to_vec();
                if replaced {
                    for slot in self.params.iter_mut() {
                        if slot.len() > 3 && classify(codec, slot[3]).0 == kind {
                            *slot = nal.clone();
                            break;
                        }
                    }
                } else {
                    self.params.push(nal);
                }
                self.au_has_params = true;
            }

            self.au.extend_from_slice(&self.buf[s..e]);
            if is_key {
                self.au_key = true;
            }
            if is_vcl {
                self.au_has_vcl = true;
            }
            pos = e;
        }

        if flush && self.au_has_vcl {
            let done = std::mem::take(&mut self.au);
            out.push(finish_au(&self.params, done, self.au_key, self.au_has_params));
            self.au_key = false;
            self.au_has_params = false;
            self.au_has_vcl = false;
        }
        if pos > 0 {
            self.buf.drain(..pos);
        }
        out
    }
}

/// Build the final access unit, re-inserting cached parameter sets before a
/// keyframe that does not carry its own (decoders need them to start clean).
fn finish_au(params: &[Vec<u8>], au: Vec<u8>, key: bool, has_params: bool) -> AccessUnit {
    if key && !has_params && !params.is_empty() {
        let extra: usize = params.iter().map(Vec::len).sum();
        let mut full = Vec::with_capacity(au.len() + extra);
        for p in params {
            full.extend_from_slice(p);
        }
        full.extend_from_slice(&au);
        AccessUnit { data: full, key: true }
    } else {
        AccessUnit { data: au, key }
    }
}

/// Minimal Exp-Golomb bit reader over an RBSP prefix.
struct BitReader<'a> {
    d: &'a [u8],
    pos: usize,
}

impl<'a> BitReader<'a> {
    fn new(d: &'a [u8]) -> Self {
        BitReader { d, pos: 0 }
    }
    fn bit(&mut self) -> Option<u32> {
        let byte = self.d.get(self.pos / 8)?;
        let b = (byte >> (7 - (self.pos % 8))) & 1;
        self.pos += 1;
        Some(u32::from(b))
    }
    fn ue(&mut self) -> Option<u32> {
        let mut zeros = 0u32;
        while self.bit()? == 0 {
            zeros += 1;
            if zeros > 31 {
                return None;
            }
        }
        let mut v = 1u32;
        for _ in 0..zeros {
            v = (v << 1) | self.bit()?;
        }
        Some(v.wrapping_sub(1))
    }
}

/// Strip emulation-prevention bytes from a short RBSP prefix.
fn rbsp_prefix(nal: &[u8], from: usize) -> Vec<u8> {
    let end = (from + 16).min(nal.len());
    let mut out = Vec::with_capacity(end.saturating_sub(from));
    let mut zeros = 0u8;
    for &b in &nal[from.min(end)..end] {
        if zeros >= 2 && b == 3 {
            zeros = 0;
            continue;
        }
        zeros = if b == 0 { zeros + 1 } else { 0 };
        out.push(b);
    }
    out
}

/// True when this slice is the first of its picture.
///
/// H.264: `first_mb_in_slice == 0`. HEVC: `first_slice_segment_in_pic_flag == 1`.
/// Unknown/unparseable slices are treated as picture starts, which splits more
/// than strictly necessary but can never merge two different frames.
fn starts_new_picture(codec: Codec, nal: &[u8]) -> bool {
    match codec {
        Codec::H264 => {
            let prefix = rbsp_prefix(nal, 4);
            let mut br = BitReader::new(&prefix);
            br.ue().map(|v| v == 0).unwrap_or(true)
        }
        Codec::Hevc => {
            let prefix = rbsp_prefix(nal, 5);
            let mut br = BitReader::new(&prefix);
            br.bit().map(|v| v == 1).unwrap_or(true)
        }
    }
}

// ---- socket io --------------------------------------------------------------

async fn read_msg(
    rd: &mut OwnedReadHalf,
    timeout: Duration,
) -> Option<(u8, Vec<u8>)> {
    let fut = async {
        let mut hdr = [0u8; 5];
        rd.read_exact(&mut hdr).await.ok()?;
        let t = hdr[0];
        let n = u32::from_le_bytes([hdr[1], hdr[2], hdr[3], hdr[4]]);
        if n > MAX_MSG {
            return None;
        }
        let mut payload = vec![0u8; n as usize];
        if n > 0 {
            rd.read_exact(&mut payload).await.ok()?;
        }
        Some((t, payload))
    };
    tokio::time::timeout(timeout, fut).await.ok().flatten()
}

async fn send_msg(wr: &mut OwnedWriteHalf, t: u8, payload: &[u8]) -> std::io::Result<()> {
    let mut frame = Vec::with_capacity(5 + payload.len());
    frame.push(t);
    frame.extend_from_slice(&(payload.len() as u32).to_le_bytes());
    frame.extend_from_slice(payload);
    wr.write_all(&frame).await?;
    wr.flush().await
}

/// Bytes queued in the socket's send buffer, expressed in ms of stream time.
fn socket_backlog_ms(fd: i32, bitrate_mbps: u32) -> i64 {
    let mut queued: libc::c_int = 0;
    // SAFETY: TIOCOUTQ writes an int into a valid pointer.
    let r = unsafe { libc::ioctl(fd, libc::TIOCOUTQ, &mut queued) };
    if r != 0 {
        return 0;
    }
    let bytes_per_ms = (bitrate_mbps as i64 * 125_000 / 1000).max(1);
    queued as i64 / bytes_per_ms
}

// ---- input ------------------------------------------------------------------

/// Map a normalized point on the streamed output to global desktop pixels.
fn map_point(g: Option<Geometry>, nx: f64, ny: f64) -> (i64, i64) {
    match g {
        Some(g) => {
            let w = (g.width as f64 / g.scale.max(0.01)) as i64;
            let h = (g.height as f64 / g.scale.max(0.01)) as i64;
            (
                g.x + (nx.clamp(0.0, 1.0) * w as f64) as i64,
                g.y + (ny.clamp(0.0, 1.0) * h as f64) as i64,
            )
        }
        None => ((nx.clamp(0.0, 1.0) * 1920.0) as i64, (ny.clamp(0.0, 1.0) * 1080.0) as i64),
    }
}

/// Run one ydotool command and wait for it.
///
/// Sequential on purpose: input_loop awaits this, so key down/up pairs,
/// held modifiers and fast typing reach uinput in the order the client sent
/// them. Firing these as detached tasks reordered them and broke drags,
/// chords and typing.
async fn ydotool(args: &[String]) {
    match Command::new("ydotool")
        .args(args)
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .await
    {
        Ok(st) if !st.success() => log(format!("ydotool {} exited {}", args.join(" "), st)),
        Err(e) => log(format!("ydotool {} failed: {e}", args.join(" "))),
        _ => {}
    }
}

/// Absolute pointer space of this machine's ydotool, measured once per session.
///
/// `ydotool mousemove --absolute` does NOT take logical pixels: on this host
/// 100 lands at 200 and values clamp at the desktop edge, and relative moves
/// are run through libinput acceleration (a -100 delta moved -183). So we
/// probe two points and invert the linear mapping instead of assuming a scale.
struct Cal {
    ax: f64,
    bx: f64,
    ay: f64,
    by: f64,
}

async fn cursor_pos() -> Option<(i64, i64)> {
    let out = Command::new("hyprctl").arg("cursorpos").output().await.ok()?;
    let s = String::from_utf8_lossy(&out.stdout);
    let mut it = s.split(',');
    let x: i64 = it.next()?.trim().parse().ok()?;
    let y: i64 = it.next()?.trim().parse().ok()?;
    Some((x, y))
}

async fn ydotool_abs(x: i64, y: i64) {
    ydotool(&[
        "mousemove".into(),
        "--absolute".into(),
        "-x".into(),
        x.to_string(),
        "-y".into(),
        y.to_string(),
    ])
    .await;
}

async fn desktop_bounds() -> Option<(i64, i64)> {
    let out = Command::new("hyprctl").args(["monitors", "-j"]).output().await.ok()?;
    let v: Value = serde_json::from_slice(&out.stdout).ok()?;
    let (mut w, mut h) = (0i64, 0i64);
    for m in v.as_array()? {
        let x = m.get("x")?.as_i64()?;
        let y = m.get("y")?.as_i64()?;
        let mw = m.get("width")?.as_i64()?;
        let mh = m.get("height")?.as_i64()?;
        w = w.max(x + mw);
        h = h.max(y + mh);
    }
    Some((w, h))
}

async fn calibrate_pointer() -> Option<Cal> {
    let (dw, dh) = desktop_bounds().await.unwrap_or((7680, 1080));
    // Probe well inside the desktop: a probe that reaches an edge clamps, and a
    // clamped point ruins the fit (that produced a bogus 1.099 y-slope and put
    // the cursor in the wrong place).
    for hi_sent in [400i64, 250, 180] {
        ydotool_abs(100, 100).await;
        tokio::time::sleep(Duration::from_millis(40)).await;
        let lo = cursor_pos().await?;
        ydotool_abs(hi_sent, hi_sent).await;
        tokio::time::sleep(Duration::from_millis(40)).await;
        let hi = cursor_pos().await?;

        let clamped = hi.0 >= dw - 2 || hi.1 >= dh - 2;
        let span = (hi_sent - 100) as f64;
        let ax = (hi.0 - lo.0) as f64 / span;
        let ay = (hi.1 - lo.1) as f64 / span;
        if !clamped && ax > 0.1 && ay > 0.1 {
            log(format!(
                "pointer calibration: {ax:.3}x{ay:.3} (probe {lo:?} -> {hi:?} @ {hi_sent}, desktop {dw}x{dh})"
            ));
            return Some(Cal { ax, bx: lo.0 as f64 - ax * 100.0, ay, by: lo.1 as f64 - ay * 100.0 });
        }
        log(format!(
            "calibration probe {hi_sent} clamped/missed ({lo:?} -> {hi:?}, desktop {dw}x{dh}), retrying smaller"
        ));
    }
    None
}

async fn inject(
    ev: &Value,
    geom: Option<Geometry>,
    have_ydotool: bool,
    cal: &mut Option<Cal>,
) {
    if !have_ydotool {
        log(format!(
            "input {} (ydotool missing — not injected)",
            ev.get("t").and_then(|v| v.as_str()).unwrap_or("?")
        ));
        return;
    }
    let kind = ev.get("t").and_then(|v| v.as_str()).unwrap_or("");
    match kind {
        "move" => {
            let (tx, ty) = map_point(
                geom,
                ev.get("x").and_then(|v| v.as_f64()).unwrap_or(0.0),
                ev.get("y").and_then(|v| v.as_f64()).unwrap_or(0.0),
            );
            if cal.is_none() {
                *cal = calibrate_pointer().await;
            }
            match cal {
                Some(c) => {
                    let sx = (((tx as f64 - c.bx) / c.ax).round() as i64).max(0);
                    let sy = (((ty as f64 - c.by) / c.ay).round() as i64).max(0);
                    ydotool_abs(sx, sy).await;
                }
                None => log(format!("move to {tx},{ty} dropped: no pointer calibration")),
            }
        }
        "button" => {
            // Real press/release (not `click`) so drags work.
            let code = match ev.get("b").and_then(|v| v.as_u64()).unwrap_or(1) {
                3 => 0x111,
                2 => 0x112,
                _ => 0x110,
            };
            let down = ev.get("down").and_then(|v| v.as_bool()).unwrap_or(true);
            ydotool(&["key".into(), format!("{code}:{}", if down { 1 } else { 0 })]).await;
        }
        "scroll" => {
            let dy = ev.get("dy").and_then(|v| v.as_f64()).unwrap_or(0.0);
            if dy == 0.0 {
                return;
            }
            let steps = ((dy.abs() / 40.0).ceil() as u32).clamp(1, 10);
            let code = if dy > 0.0 { "4" } else { "5" };
            // One process for the whole burst; spawning per notch starves
            // pointer moves and makes the cursor lag behind the ray.
            let mut args: Vec<String> = vec!["click".into()];
            for _ in 0..steps {
                args.push(code.to_string());
            }
            ydotool(&args).await;
        }
        "key" => {
            let code = ev.get("code").and_then(|v| v.as_u64()).unwrap_or(0);
            if code == 0 {
                return;
            }
            let down = ev.get("down").and_then(|v| v.as_bool()).unwrap_or(true);
            ydotool(&["key".into(), format!("{code}:{}", if down { 1 } else { 0 })]).await;
        }
        "text" => {
            ydotool(&[
                "type".into(),
                "--".into(),
                ev.get("s").and_then(|v| v.as_str()).unwrap_or("").to_string(),
            ])
            .await
        }
        _ => {}
    }
}

/// Release the given keys (and always the mouse buttons), so closing a panel
/// mid-drag or with a latched modifier cannot leave anything stuck on the
/// host. Only this session's own held keys are passed in; releasing every
/// modifier would undo another panel's latch.
///
/// ydotool takes each key as its own argument (`key 125:0 29:0`); joining
/// them into one space-separated argument releases only the first code —
/// that is how Super stayed down while every other code looked "released".
async fn release_keys(codes: &[u64]) {
    let mut all: Vec<u64> = Vec::new();
    for c in codes.iter().chain([0x110, 0x111, 0x112].iter()) {
        if !all.contains(c) {
            all.push(*c);
        }
    }
    for chunk in all.chunks(32) {
        let mut args: Vec<String> = vec!["key".into()];
        args.extend(chunk.iter().map(|c| format!("{c}:0")));
        ydotool(&args).await;
    }
}

const MODIFIER_CODES: [u64; 8] = [42, 54, 29, 97, 56, 100, 125, 126];

/// Every key any live session currently holds down (refcounted). This is
/// what shutdown paths release: if the process exits while a client holds
/// Super, ydotoold keeps that virtual key down until somebody sends the
/// key-up — process death alone does not clear the uinput device.
fn held_registry() -> &'static std::sync::Mutex<std::collections::HashMap<u64, u32>> {
    static REG: std::sync::OnceLock<std::sync::Mutex<std::collections::HashMap<u64, u32>>> =
        std::sync::OnceLock::new();
    REG.get_or_init(|| std::sync::Mutex::new(std::collections::HashMap::new()))
}

fn track_held(code: u64, down: bool) {
    let mut m = held_registry().lock().unwrap();
    if down {
        *m.entry(code).or_insert(0) += 1;
    } else if let Some(v) = m.get_mut(&code) {
        *v = v.saturating_sub(1);
        if *v == 0 {
            m.remove(&code);
        }
    }
}

fn held_snapshot() -> Vec<u64> {
    held_registry().lock().unwrap().keys().copied().collect()
}

fn clear_held(codes: &[u64]) {
    let mut m = held_registry().lock().unwrap();
    for c in codes {
        m.remove(c);
    }
}

/// Release everything that could be down: tracked held keys, all modifiers,
/// and the mouse buttons. Safe to send key-ups for keys that are not down.
async fn release_all_keys() {
    let mut codes = held_snapshot();
    codes.extend(MODIFIER_CODES);
    release_keys(&codes).await;
    clear_held(&codes);
}

/// Last-resort sweep used by the parent-death watchdog: every evdev code
/// this protocol can produce, plus every button code.
async fn sweep_all_keys() {
    let codes: Vec<u64> = (1..=511).collect();
    release_keys(&codes).await;
}

async fn input_loop(
    mut rd: OwnedReadHalf,
    geom: Arc<std::sync::Mutex<Option<Geometry>>>,
    closed: Arc<AtomicBool>,
    tx: tokio::sync::mpsc::Sender<Ev>,
    shared: Arc<Shared>,
    session_id: u64,
) {
    let have_ydotool = have("ydotool");
    let mut cal: Option<Cal> = None;
    let mut n: u64 = 0;
    let mut held_keys: Vec<u64> = Vec::new();

    // Never inherit a stuck key from a previous session.
    if have_ydotool {
        release_keys(&MODIFIER_CODES).await;
        clear_held(&MODIFIER_CODES);
    }

    loop {
        let Some((t, payload)) = read_msg(&mut rd, Duration::from_secs(3600)).await else {
            if have_ydotool {
                release_keys(&held_keys).await;
                for c in &held_keys {
                    track_held(*c, false);
                }
            }
            closed.store(true, Ordering::SeqCst);
            return;
        };
        if t == T_INPUT {
            // "The user is looking at this panel" — snapshot default.
            shared.note_input(session_id);
        }
        // ---- output management ----
        match t {
            T_LIST_OUTPUTS => {
                let _ = tx.send(Ev::Cmd(Cmd::List)).await;
                continue;
            }
            T_SELECT_OUTPUT => {
                if let Ok(v) = serde_json::from_slice::<Value>(&payload) {
                    if let Some(name) = v.get("name").and_then(|x| x.as_str()) {
                        let _ = tx.send(Ev::Cmd(Cmd::Select(name.to_string()))).await;
                    }
                }
                continue;
            }
            T_SPAWN_OUTPUT => {
                if let Ok(v) = serde_json::from_slice::<Value>(&payload) {
                    let w = v.get("width").and_then(|x| x.as_u64()).unwrap_or(1920) as u32;
                    let h = v.get("height").and_then(|x| x.as_u64()).unwrap_or(1080) as u32;
                    let _ = tx.send(Ev::Cmd(Cmd::Spawn(w, h))).await;
                }
                continue;
            }
            T_REMOVE_OUTPUT => {
                if let Ok(v) = serde_json::from_slice::<Value>(&payload) {
                    if let Some(name) = v.get("name").and_then(|x| x.as_str()) {
                        let _ = tx.send(Ev::Cmd(Cmd::Remove(name.to_string()))).await;
                    }
                }
                continue;
            }
            T_RESIZE_OUTPUT => {
                if let Ok(v) = serde_json::from_slice::<Value>(&payload) {
                    if let Some(name) = v.get("name").and_then(|x| x.as_str()) {
                        let w = v.get("width").and_then(|x| x.as_u64()).unwrap_or(1920) as u32;
                        let h = v.get("height").and_then(|x| x.as_u64()).unwrap_or(1080) as u32;
                        let _ = tx.send(Ev::Cmd(Cmd::Resize(name.to_string(), w, h))).await;
                    }
                }
                continue;
            }
            _ => {}
        }

        if t == T_REFUSE {
            log(format!("client refuses codec: {}", String::from_utf8_lossy(&payload)));
            if have_ydotool {
                release_keys(&held_keys).await;
                for c in &held_keys {
                    track_held(*c, false);
                }
            }
            closed.store(true, Ordering::SeqCst);
            return;
        }
        if t != T_INPUT {
            continue;
        }
        match serde_json::from_slice::<Value>(&payload) {
            Ok(v) => {
                n += 1;
                // Visible proof that input arrives; silence here means the
                // problem is on the client side, not in injection. Moves are
                // sampled (they flood), but keys/text/buttons always log —
                // a missing key tap must be diagnosable from the journal.
                let kind = v.get("t").and_then(|x| x.as_str()).unwrap_or("");
                if n <= 5 || n % 25 == 0 || kind != "move" {
                    log(format!("input #{n}: {v}"));
                }
                if kind == "viewing" {
                    let vw = v.get("vw").and_then(|x| x.as_u64()).unwrap_or(0) as u32;
                    let vh = v.get("vh").and_then(|x| x.as_u64()).unwrap_or(0) as u32;
                    shared.set_viewing(session_id, vw, vh);
                }
                let g = *geom.lock().unwrap();
                // Remember keys this session holds down, so they can be
                // released (and only those) when the session ends.
                if v.get("t").and_then(|x| x.as_str()) == Some("key") {
                    if let Some(code) = v.get("code").and_then(|x| x.as_u64()) {
                        if code != 0 {
                            let down = v.get("down").and_then(|x| x.as_bool()).unwrap_or(true);
                            track_held(code, down);
                            if down {
                                if !held_keys.contains(&code) {
                                    held_keys.push(code);
                                }
                            } else {
                                held_keys.retain(|c| *c != code);
                            }
                        }
                    }
                }
                inject(&v, g, have_ydotool, &mut cal).await
            }
            Err(e) => log(format!("bad input json: {e}")),
        }
    }
}

// ---- session ----------------------------------------------------------------

/// Per-session video sender: owns the keyframe gate, keyframe-relative
/// backpressure and the frames/dropped counters.
struct Streamer<'a> {
    wr: &'a mut OwnedWriteHalf,
    fd: i32,
    bitrate_mbps: u32,
    started: Instant,
    seen_key: bool,
    need_key: bool,
    frames: u64,
    dropped: u64,
}

impl<'a> Streamer<'a> {
    /// Returns false once the client is gone.
    async fn emit(&mut self, aus: Vec<AccessUnit>) -> bool {
        for au in aus {
            if !self.seen_key {
                // Never hand a decoder a mid-GOP slice.
                if !au.key {
                    continue;
                }
                self.seen_key = true;
                log("first keyframe, streaming");
            }
            // When the socket backs up, drop forward to the *next keyframe*.
            // Keeping P-frames whose references we threw away is what makes
            // green blocks, so never resume mid-GOP.
            if au.key {
                self.need_key = false;
            } else if self.need_key
                || socket_backlog_ms(self.fd, self.bitrate_mbps) > BACKLOG_MS_LIMIT
            {
                if !self.need_key {
                    log(format!(
                        "dropping to next keyframe: backlog {}ms",
                        socket_backlog_ms(self.fd, self.bitrate_mbps)
                    ));
                }
                self.need_key = true;
                self.dropped += 1;
                continue;
            }

            let pts_us = self.started.elapsed().as_micros() as u64;
            let mut frame = Vec::with_capacity(9 + au.data.len());
            frame.extend_from_slice(&pts_us.to_le_bytes());
            frame.push(u8::from(au.key));
            frame.extend_from_slice(&au.data);
            if send_msg(self.wr, T_VIDEO, &frame).await.is_err() {
                log("client went away");
                return false;
            }
            self.frames += 1;
        }
        true
    }
}

async fn handle_client(
    stream: TcpStream,
    args: Arc<Args>,
    shared: Arc<Shared>,
    live: Arc<Live>,
) {
    let peer = stream
        .peer_addr()
        .map(|a| a.to_string())
        .unwrap_or_else(|_| "?".into());
    log(format!("client {peer}"));
    let _ = stream.set_nodelay(true);
    let (mut rd, mut wr) = stream.into_split();

    let Some((t, payload)) = read_msg(&mut rd, Duration::from_secs(15)).await else {
        log("hello timeout");
        return;
    };
    if t != T_HELLO {
        let _ = send_msg(&mut wr, T_ERROR, b"expected hello").await;
        return;
    }
    let Ok(hello) = serde_json::from_slice::<Value>(&payload) else {
        let _ = send_msg(&mut wr, T_ERROR, b"bad hello").await;
        return;
    };

    // --- codec negotiation ---
    let mut avail = host_codecs();
    if args.test && !has_libx265() {
        avail.retain(|c| *c != Codec::Hevc);
    }
    if avail.is_empty() {
        let _ = send_msg(&mut wr, T_ERROR, b"host has no usable encoder").await;
        return;
    }
    let wants: Vec<Codec> = hello
        .get("codecs")
        .and_then(|v| v.as_array())
        .map(|a| {
            a.iter()
                .filter_map(|c| c.as_str().and_then(Codec::parse))
                .collect()
        })
        .unwrap_or_else(|| vec![Codec::H264]);
    let pick = {
        let forced = live.codec();
        if forced == "auto" {
            wants.iter().copied().find(|c| avail.contains(c))
        } else {
            Codec::parse(&forced).filter(|c| avail.contains(c))
        }
    };
    let Some(mut codec) = pick else {
        let msg = format!(
            "no common codec (client={:?} host={:?})",
            wants.iter().map(|c| c.as_str()).collect::<Vec<_>>(),
            avail.iter().map(|c| c.as_str()).collect::<Vec<_>>()
        );
        let _ = send_msg(&mut wr, T_ERROR, msg.as_bytes()).await;
        return;
    };

    // --- geometry ---
    // A second panel asking for the same screen gets its own instead.
    let wants_output = hello
        .get("output")
        .and_then(|v| v.as_str())
        .unwrap_or(&args.output)
        .to_string();
    let start_output = if args.test {
        wants_output.clone()
    } else {
        shared.pick(&wants_output, args.width, args.height).await
    };
    let geom = if args.test { None } else { query_output(&start_output) };
    let (width, height) = match geom {
        // The output's real mode wins: the client's request is only a hint.
        Some(g) => {
            log(format!("output {} real mode: {}x{} @{}x", start_output, g.width, g.height, g.scale));
            (g.width, g.height)
        }
        None => (
            hello.get("width").and_then(|v| v.as_u64()).unwrap_or(args.width as u64) as u32,
            hello.get("height").and_then(|v| v.as_u64()).unwrap_or(args.height as u64) as u32,
        ),
    };

    log(format!(
        "negotiated {} {width}x{height} for {peer} (client={})",
        codec.as_str(),
        hello.get("panel").and_then(|v| v.as_str()).unwrap_or("?")
    ));

    // A config message is how the client learns to (re)build its decoder, so
    // the same call carries live retunes as well as screen switches.
    let cfg_json = |c: Codec, w: u32, h: u32, fps: u32, bitrate: u32| {
        json!({
            "codec": c.as_str(),
            "width": w,
            "height": h,
            "fps": fps,
            "bitrate": bitrate,
            "audioCodec": if args.audio { "pcm_s16le" } else { "" },
            "audioRate": AUDIO_RATE,
            "audioChannels": AUDIO_CHANNELS,
        })
        .to_string()
    };
    if send_msg(
        &mut wr,
        T_CONFIG,
        cfg_json(codec, width, height, live.fps(), live.bitrate()).as_bytes(),
    )
    .await
    .is_err()
    {
        return;
    }

    let (tx, mut rx) = tokio::sync::mpsc::channel::<Ev>(64);
    let session_id = shared.register(tx.clone());
    let mut current = start_output;
    shared.claim(&current);
    let mut generation = 1u64;
    let encoder = live.encoder();
    let cmdline = build_capture(
        &args,
        codec,
        width,
        height,
        &current,
        live.fps(),
        live.bitrate(),
        &encoder,
    );
    log(format!("capture: {}", cmdline.join(" ")));
    let mut cap = match spawn_capture(&cmdline, tx.clone(), generation).await {
        Ok(c) => c,
        Err(e) => {
            log(format!("capture failed to start: {e}"));
            let _ = send_msg(&mut wr, T_ERROR, format!("encoder failed: {e}").as_bytes()).await;
            return;
        }
    };

    let geom_shared = Arc::new(std::sync::Mutex::new(geom));
    let closed = Arc::new(AtomicBool::new(false));
    tokio::spawn(input_loop(rd, geom_shared.clone(), closed.clone(), tx.clone(), shared.clone(), session_id));

    // Per-session audio (default sink monitor -> PCM frames on the Ev
    // channel). Held for the whole session; kill_on_drop ends ffmpeg
    // when this session function returns. The control panel's brief
    // "spatial-control" sessions are not panels: no audio, no takeover.
    let is_control = hello.get("panel").and_then(|v| v.as_str()) == Some("spatial-control");
    let _audio_child = if args.audio && !is_control {
        spawn_audio(tx.clone())
    } else {
        None
    };
    // Hold the host-audio takeover for exactly this session's lifetime:
    // first panel mutes the desktop sink, last panel restores it.
    let audio_held = args.audio_takeover && _audio_child.is_some();
    if audio_held {
        shared.audio_acquire();
    }

    // Tell the client what it can switch to, straight away.
    let outs = read_monitors().await;
    let _ = send_msg(
        &mut wr,
        T_OUTPUTS,
        outputs_payload(&current, &outs).to_string().as_bytes(),
    )
    .await;

    let mut splitter = AnnexB::new(codec);
    let fd = wr.as_ref().as_raw_fd();
    let mut st = Streamer {
        wr: &mut wr,
        fd,
        bitrate_mbps: live.bitrate(),
        started: Instant::now(),
        seen_key: false,
        need_key: false,
        frames: 0,
        dropped: 0,
    };

    loop {
        if closed.load(Ordering::SeqCst) {
            log("client closed the input channel");
            break;
        }
        match rx.recv().await {
            None => {
                log("session channel closed");
                break;
            }
            Some(Ev::Eof(g)) => {
                if g == generation {
                    log("capture ended");
                    break;
                }
            }
            Some(Ev::Chunk(g, chunk)) => {
                if g != generation {
                    continue; // leftovers from a capture we already replaced
                }
                let aus = splitter.push(&chunk);
                // Keep every AU since the keyframe (a chunk can carry
                // several; gaps would leave later frames undecodable).
                for au in &aus {
                    shared.store_snapshot(session_id, &current, codec, au);
                }
                if !st.emit(aus).await {
                    break;
                }
            }
            Some(Ev::Audio(frame)) => {
                if send_msg(st.wr, T_AUDIO, &frame).await.is_err() {
                    log("audio send failed, client gone");
                    break;
                }
            }
            Some(Ev::Cmd(cmd)) => {
                match cmd {
                    Cmd::List => {}
                    Cmd::CloseOutput(name) => {
                        if name == current {
                            log(format!("closing {current}: output removed"));
                            let _ = send_msg(st.wr, T_CLOSE_OUTPUT, name.as_bytes()).await;
                            break;
                        }
                    }
                    Cmd::Retune(fps, bitrate) => {
                        // Live change: rebuild the capture with the new
                        // parameters. If the codec changed, the client is told
                        // and rebuilds its decoder from the new config.
                        let forced = live.codec();
                        let next = if forced == "auto" {
                            wants.iter().copied().find(|c| avail.contains(c)).unwrap_or(codec)
                        } else {
                            Codec::parse(&forced)
                                .filter(|c| avail.contains(c) && wants.contains(c))
                                .unwrap_or(codec)
                        };
                        let codec_changed = next != codec;
                        log(format!(
                            "retune fps={fps} bitrate={bitrate}M codec={} (was {})",
                            next.as_str(),
                            codec.as_str()
                        ));
                        cap.shutdown().await;
                        codec = next;
                        splitter = AnnexB::new(codec);
                        st.seen_key = false;
                        st.need_key = true;
                        st.bitrate_mbps = bitrate;
                        if send_msg(
                            st.wr,
                            T_CONFIG,
                            cfg_json(codec, width, height, fps, bitrate).as_bytes(),
                        )
                        .await
                        .is_err()
                        {
                            break;
                        }
                        if codec_changed {
                            log("codec changed; client told to rebuild its decoder");
                        }
                        generation += 1;
                        let cmdline = build_capture(
                            &args, codec, width, height, &current, fps, bitrate,
                            &live.encoder(),
                        );
                        log(format!("capture: {}", cmdline.join(" ")));
                        match spawn_capture(&cmdline, tx.clone(), generation).await {
                            Ok(c) => cap = c,
                            Err(e) => {
                                log(format!("retune capture failed: {e}"));
                                break;
                            }
                        }
                    }
                    Cmd::Select(name) => {
                        let outs = read_monitors().await;
                        if !outs.iter().any(|o| o.name == name) {
                            log(format!("select: no such output {name}"));
                        } else if name != current {
                            cap.shutdown().await;
                            shared.release(&current);
                            current = name.clone();
                            shared.claim(&current);
                            remember_output(&current);
                            let g = query_output(&current);
                            let (w, h) = g.map(|g| (g.width, g.height)).unwrap_or((width, height));
                            log(format!("switch to {current} ({w}x{h})"));
                            *geom_shared.lock().unwrap() = g;
                            splitter = AnnexB::new(codec);
                            st.seen_key = false;
                            st.need_key = true;
                            if send_msg(st.wr, T_CONFIG, cfg_json(codec, w, h, live.fps(), live.bitrate()).as_bytes())
                                .await
                                .is_err()
                            {
                                break;
                            }
                            let cmdline = build_capture(&args, codec, w, h, &current, live.fps(), live.bitrate(), &live.encoder());
                            generation += 1;
                            log(format!("capture: {}", cmdline.join(" ")));
                            match spawn_capture(&cmdline, tx.clone(), generation).await {
                                Ok(c) => cap = c,
                                Err(e) => {
                                    log(format!("capture failed: {e}"));
                                    break;
                                }
                            }
                        }
                    }
                    Cmd::Spawn(w, h) => {
                        log(format!("spawn {w}x{h} headless output"));
                        if let Some(name) = create_headless(w, h).await {
                            log(format!("created {name}"));
                            // Switch to it as well: that is what the user asked for.
                            cap.shutdown().await;
                            shared.release(&current);
                            current = name.clone();
                            shared.claim(&current);
                            remember_output(&current);
                            let g = query_output(&current);
                            let (gw, gh) = g.map(|g| (g.width, g.height)).unwrap_or((w, h));
                            *geom_shared.lock().unwrap() = g;
                            splitter = AnnexB::new(codec);
                            st.seen_key = false;
                            st.need_key = true;
                            let _ = send_msg(st.wr, T_CONFIG, cfg_json(codec, gw, gh, live.fps(), live.bitrate()).as_bytes()).await;
                            let cmdline = build_capture(&args, codec, gw, gh, &current, live.fps(), live.bitrate(), &live.encoder());
                            generation += 1;
                            log(format!("capture: {}", cmdline.join(" ")));
                            if let Ok(c) = spawn_capture(&cmdline, tx.clone(), generation).await {
                                cap = c;
                            }
                            shared.broadcast_list();
                        } else {
                            log("spawn failed");
                        }
                    }
                    Cmd::Remove(name) => {
                        let outs = read_monitors().await;
                        match outs.iter().find(|o| o.name == name) {
                            Some(o) if o.is_virtual() => {
                                // Evict any panel streaming it first: the close
                                // message is queued ahead of the capture EOF
                                // that removing the output is about to cause,
                                // so the headset window closes itself instead
                                // of freezing (or reconnecting) on a dead screen.
                                for tx in shared.session_senders() {
                                    let _ =
                                        tx.send(Ev::Cmd(Cmd::CloseOutput(name.clone()))).await;
                                }
                                if remove_output(&name).await {
                                    log(format!("removed {name}"));
                                    shared.broadcast_list();
                                    // Hyprland drops the monitor asynchronously; give it
                                    // a moment so the outputs message below is not stale.
                                    tokio::time::sleep(Duration::from_millis(400)).await;
                                } else {
                                    log(format!("could not remove {name}"));
                                }
                            }
                            Some(_) => log(format!("refusing to remove physical output {name}")),
                            None => log(format!("remove: no such output {name}")),
                        }
                    }
                    Cmd::Resize(name, w, h) => {
                        let outs = read_monitors().await;
                        match outs.iter().find(|o| o.name == name) {
                            Some(o) if o.is_virtual() => {
                                log(format!("resize {name} to {w}x{h}"));
                                let lua = format!(
                                    "hl.monitor({{output=\"{name}\", mode=\"{w}x{h}@60\", position=\"{}x0\", scale=1}})",
                                    o.x
                                );
                                let _ = Command::new("hyprctl")
                                    .args(["dispatch", &lua])
                                    .output()
                                    .await;
                                tokio::time::sleep(Duration::from_millis(400)).await;
                                if name == current {
                                    cap.shutdown().await;
                                    let g = query_output(&current);
                                    let (gw, gh) =
                                        g.map(|g| (g.width, g.height)).unwrap_or((w, h));
                                    *geom_shared.lock().unwrap() = g;
                                    splitter = AnnexB::new(codec);
                                    st.seen_key = false;
                                    st.need_key = true;
                                    if send_msg(st.wr, T_CONFIG, cfg_json(codec, gw, gh, live.fps(), live.bitrate()).as_bytes())
                                        .await
                                        .is_err()
                                    {
                                        break;
                                    }
                                    generation += 1;
                                    let cmdline =
                                        build_capture(&args, codec, gw, gh, &current, live.fps(), live.bitrate(), &live.encoder());
                                    log(format!("capture: {}", cmdline.join(" ")));
                                    if let Ok(c) =
                                        spawn_capture(&cmdline, tx.clone(), generation).await
                                    {
                                        cap = c;
                                    }
                                }
                            }
                            Some(_) => log(format!("resize refused: {name} is a physical output")),
                            None => log(format!("resize: no such output {name}")),
                        }
                    }
                }
                let outs = read_monitors().await;
                if send_msg(
                    st.wr,
                    T_OUTPUTS,
                    outputs_payload(&current, &outs).to_string().as_bytes(),
                )
                .await
                .is_err()
                {
                    break;
                }
            }
        }
    }
    // Send the trailing frame the splitter was still holding.
    let _ = st.emit(splitter.flush()).await;

    let frames = st.frames;
    let dropped = st.dropped;
    let elapsed = st.started.elapsed();
    drop(st);

    let tail = cap.stderr_tail.lock().await.drain(..).collect::<Vec<_>>();
    log(format!(
        "session end: frames={frames} dropped={dropped} in {elapsed:?}"
    ));
    if !tail.is_empty() {
        log(format!("encoder stderr: {}", tail.join(" | ")));
    }
    if frames == 0 && !tail.is_empty() {
        let _ = send_msg(&mut wr, T_ERROR, format!("encoder failed: {}", tail.join(" | ")).as_bytes())
            .await;
    }
    shared.release(&current);
    shared.unregister(session_id);
    shared.drop_snapshot(session_id);
    if audio_held {
        shared.audio_release();
    }
    cap.shutdown().await;
}

// ---- control socket ---------------------------------------------------------

/// Unix socket so the shell plugin can read state and retune a *running*
/// server. Path: $XDG_RUNTIME_DIR/questhead.sock, else the state dir.
fn control_path() -> PathBuf {
    if let Ok(run) = std::env::var("XDG_RUNTIME_DIR") {
        if !run.is_empty() {
            return PathBuf::from(run).join("questhead.sock");
        }
    }
    state_dir().join("control.sock")
}

async fn control_reply(line: &str, live: &Live, shared: &Shared) -> Value {
    let Ok(v) = serde_json::from_str::<Value>(line) else {
        return json!({"ok": false, "error": "bad json"});
    };
    match v.get("cmd").and_then(|c| c.as_str()).unwrap_or("") {
        "status" => json!({
            "ok": true,
            "fps": live.fps(),
            "bitrate": live.bitrate(),
            "codec": live.codec(),
            "encoder": live.encoder(),
            "sessions": shared.count(),
            "outputs": shared.busy_names(),
        }),
        "set" => {
            let fps = v.get("fps").and_then(|x| x.as_u64()).map(|x| x as u32);
            let bitrate = v.get("bitrate").and_then(|x| x.as_u64()).map(|x| x as u32);
            let codec = v.get("codec").and_then(|x| x.as_str()).map(str::to_string);
            let encoder = v.get("encoder").and_then(|x| x.as_str()).map(str::to_string);

            if let Some(f) = fps {
                if !(1..=240).contains(&f) {
                    return json!({"ok": false, "error": "bad fps"});
                }
            }
            if let Some(b) = bitrate {
                if !(1..=200).contains(&b) {
                    return json!({"ok": false, "error": "bad bitrate"});
                }
            }
            if let Some(c) = &codec {
                if !["auto", "h264", "hevc"].contains(&c.as_str()) {
                    return json!({"ok": false, "error": "bad codec"});
                }
            }
            if let Some(e) = &encoder {
                if !["auto", "vaapi", "x264"].contains(&e.as_str()) {
                    return json!({"ok": false, "error": "bad encoder"});
                }
            }
            if fps.is_none() && bitrate.is_none() && codec.is_none() && encoder.is_none() {
                return json!({"ok": false, "error": "nothing to set"});
            }

            live.set(fps, bitrate, codec, encoder);
            let (f, b) = (live.fps(), live.bitrate());
            log(format!(
                "control: set fps={f} bitrate={b}M codec={} encoder={}",
                live.codec(),
                live.encoder()
            ));
            if shared.count() > 0 {
                shared.retune(f, b);
            }
            json!({
                "ok": true,
                "fps": f,
                "bitrate": b,
                "codec": live.codec(),
                "encoder": live.encoder(),
                "sessions": shared.count(),
            })
        }
        "snapshot" => {
            let want = v
                .get("output")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_string();
            match shared.snapshot_png(&want).await {
                Ok(j) => j,
                Err(e) => json!({"ok": false, "error": e}),
            }
        }
        "spawn" => {
            let w = v.get("width").and_then(|x| x.as_u64()).unwrap_or(1920) as u32;
            let h = v.get("height").and_then(|x| x.as_u64()).unwrap_or(1080) as u32;
            if !(320..=7680).contains(&w) || !(200..=4320).contains(&h) {
                return json!({"ok": false, "error": "bad size"});
            }
            match create_headless(w, h).await {
                Some(name) => {
                    remember_output(&name);
                    log(format!("control: spawned {name} ({w}x{h})"));
                    shared.broadcast_list();
                    json!({"ok": true, "screen": name, "width": w, "height": h})
                }
                None => json!({"ok": false, "error": "could not create screen"}),
            }
        }
        other => json!({"ok": false, "error": format!("unknown command: {other}")}),
    }
}

async fn control_server(path: PathBuf, live: Arc<Live>, shared: Arc<Shared>) {
    let _ = std::fs::remove_file(&path);
    if let Some(dir) = path.parent() {
        let _ = std::fs::create_dir_all(dir);
    }
    let listener = match tokio::net::UnixListener::bind(&path) {
        Ok(l) => l,
        Err(e) => {
            log(format!("control socket {} failed: {e}", path.display()));
            return;
        }
    };
    log(format!("control socket {}", path.display()));

    loop {
        let Ok((mut stream, _)) = listener.accept().await else {
            continue;
        };
        let live = live.clone();
        let shared = shared.clone();
        tokio::spawn(async move {
            let mut buf = vec![0u8; 8192];
            let mut used = 0usize;
            loop {
                let n = match stream.read(&mut buf[used..]).await {
                    Ok(0) | Err(_) => return,
                    Ok(n) => n,
                };
                used += n;
                while let Some(pos) = buf[..used].iter().position(|&b| b == b'\n') {
                    let line = String::from_utf8_lossy(&buf[..pos]).to_string();
                    buf.copy_within(pos + 1..used, 0);
                    used -= pos + 1;
                    let reply = control_reply(&line, &live, &shared).await;
                    let mut out = reply.to_string();
                    out.push('\n');
                    if stream.write_all(out.as_bytes()).await.is_err() {
                        return;
                    }
                }
            }
        });
    }
}

// ---- main -------------------------------------------------------------------

async fn serve_on(
    listener: TcpListener,
    args: Arc<Args>,
    shared: Arc<Shared>,
    live: Arc<Live>,
) {
    loop {
        match listener.accept().await {
            Ok((stream, _)) => {
                let a = args.clone();
                let s = shared.clone();
                let l = live.clone();
                tokio::spawn(async move { handle_client(stream, a, s, l).await });
            }
            Err(e) => {
                log(format!("accept error: {e}"));
                tokio::time::sleep(Duration::from_millis(200)).await;
            }
        }
    }
}

// ---- key-death watchdog -----------------------------------------------------

/// Parent-death watcher, run as a child copy of this binary
/// (`--key-watchdog <server-pid>`). If the server dies abruptly (SIGKILL,
/// panic, segfault) no cleanup code in it can run, and ydotoold would keep
/// whatever virtual key was down — Super included — until reboot. This
/// process notices the parent pid vanish and sweeps every key up.
async fn key_watchdog(parent: u32) {
    // Ignore termination signals aimed at the whole cgroup (systemd stop):
    // the server handles those itself and releases keys gracefully. We are
    // only here for the abrupt-death case, so swallow TERM/HUP and keep
    // watching.
    #[cfg(unix)]
    {
        use tokio::signal::unix::{signal, SignalKind};
        for kind in [SignalKind::terminate(), SignalKind::hangup()] {
            if let Ok(mut s) = signal(kind) {
                tokio::spawn(async move {
                    while s.recv().await.is_some() {}
                });
            }
        }
    }
    loop {
        if !std::path::Path::new(&format!("/proc/{parent}")).exists() {
            break;
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    // Audio takeover backstop first (sync, fast): if the server died
    // holding the host sink muted, restore it before anything can fail.
    let _ = restore_from_state_file();
    // Sweep before logging: logging must never be able to preempt the
    // release (e.g. a broken stdout pipe).
    sweep_all_keys().await;
    log(format!(
        "key watchdog: server pid {parent} gone, released all keys"
    ));
    std::process::exit(0);
}

async fn spawn_key_watchdog() {
    if !have("ydotool") && !have("pactl") {
        return;
    }
    let Ok(exe) = std::env::current_exe() else {
        return;
    };
    let pid = std::process::id();
    // Prefer a transient unit outside this service's cgroup: when systemd
    // stops the service it SIGKILLs the whole cgroup once the wrapper
    // exits, watchdog included — a watchdog in the same cgroup dies before
    // it can sweep. A transient unit survives that and only exits when the
    // server pid actually vanishes.
    if have("systemd-run") {
        let unit = format!("questhead-key-watchdog-{pid}");
        let st = Command::new("systemd-run")
            .arg("--user")
            .arg("--collect")
            .arg(format!("--unit={unit}"))
            .arg(&exe)
            .arg("--key-watchdog")
            .arg(pid.to_string())
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .await;
        if matches!(st, Ok(s) if s.success()) {
            log("key watchdog armed (transient unit)");
            return;
        }
        log("key watchdog transient unit failed, falling back to child process");
    }
    match Command::new(exe)
        .arg("--key-watchdog")
        .arg(pid.to_string())
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::inherit())
        .spawn()
    {
        Ok(_) => log("key watchdog armed"),
        Err(e) => log(format!("key watchdog failed to start: {e}")),
    }
}

fn main() {
    // Manual runtime instead of #[tokio::main]: dropping the macros
    // feature keeps syn/quote/proc-macro2 (via tokio-macros) out of the
    // dependency tree entirely.
    let rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .expect("tokio runtime");
    rt.block_on(run());
}

async fn run() {
    // Watchdog mode: no Args, no listeners — just wait for the parent to die.
    {
        let mut it = std::env::args().skip(1);
        if it.next().as_deref() == Some("--key-watchdog") {
            if let Some(pid) = it.next().and_then(|s| s.parse::<u32>().ok()) {
                key_watchdog(pid).await;
            }
            return;
        }
    }

    let args = match Args::parse() {
        Ok(a) => Arc::new(a),
        Err(e) => {
            eprintln!("questhead-server: {e}");
            std::process::exit(2);
        }
    };

    let codecs = host_codecs();
    if codecs.is_empty() {
        log("FATAL: no usable encoder (need h264_vaapi/hevc_vaapi/libx264)");
        std::process::exit(1);
    }
    for dep in ["wf-recorder", "ffmpeg", "hyprctl"] {
        if !have(dep) && !(args.test && dep != "ffmpeg") {
            log(format!("warning: {dep} not found on PATH"));
        }
    }
    // Reuse the last physical screen. Virtual names are ignored so a fresh
    // server never starts by recreating a headless output.
    let mut args = args;
    if let Ok(name) = std::fs::read_to_string(state_dir().join("headless")) {
        let name = name.trim().to_string();
        if !name.is_empty() && !name.contains("HEADLESS") {
            if name != args.output {
                log(format!("using recorded output {name}"));
            }
            args = Arc::new(Args { output: name, ..(*args).clone() });
        }
    }
    log(format!(
        "host={} encoders=[{}] test={} out={}",
        &host_id()[..8.min(host_id().len())],
        codecs.iter().map(|c| c.as_str()).collect::<Vec<_>>().join(", "),
        args.test,
        args.output
    ));

    let mut listeners = Vec::new();
    let shared: Arc<Shared> = Arc::new(Shared::default());
    let live = Live::new(args.fps, args.bitrate_mbps, &args.codec, &args.encoder);
    if let Ok(l) = TcpListener::bind(("::", args.port)).await {
        listeners.push(l);
    }
    if let Ok(l) = TcpListener::bind(("0.0.0.0", args.port)).await {
        listeners.push(l);
    }
    if listeners.is_empty() {
        log(format!("FATAL: cannot bind port {}", args.port));
        std::process::exit(1);
    }
    for l in &listeners {
        if let Ok(a) = l.local_addr() {
            log(format!("listening on {a}"));
        }
    }

    let control = control_path();
    {
        let live = live.clone();
        let shared = shared.clone();
        tokio::spawn(async move { control_server(control, live, shared).await });
    }

    for l in listeners {
        let a = args.clone();
        let s = shared.clone();
        let lv = live.clone();
        tokio::spawn(serve_on(l, a, s, lv));
    }

    spawn_key_watchdog().await;

    // Reconcile a stale takeover state file from a previous instance
    // that died (crash/restart) while holding the host sink muted:
    // restore it now, before any session can inherit the muted sink
    // as "already muted, nothing to restore" and strand it forever.
    let _ = restore_from_state_file();

    // Graceful stop (systemctl sends SIGTERM): release every held key
    // BEFORE exiting. The default SIGTERM disposition would kill us
    // instantly and leave ydotoold holding e.g. Super down indefinitely.
    #[cfg(unix)]
    {
        use tokio::signal::unix::{signal, SignalKind};
        // No tokio::select! (macros feature): each signal forwards to a
        // channel, first message wins, rx.recv().await is the shutdown wait.
        let (tx, mut rx) = tokio::sync::mpsc::channel::<&'static str>(1);
        if let Ok(mut s) = signal(SignalKind::terminate()) {
            let tx = tx.clone();
            tokio::spawn(async move {
                if s.recv().await.is_some() {
                    let _ = tx.send("SIGTERM received").await;
                }
            });
        }
        if let Ok(mut s) = signal(SignalKind::hangup()) {
            let tx = tx.clone();
            tokio::spawn(async move {
                if s.recv().await.is_some() {
                    let _ = tx.send("SIGHUP received").await;
                }
            });
        }
        tokio::spawn(async move {
            if tokio::signal::ctrl_c().await.is_ok() {
                let _ = tx.send("SIGINT received").await;
            }
        });
        if let Some(msg) = rx.recv().await {
            log(msg);
        }
    }
    #[cfg(not(unix))]
    {
        let _ = tokio::signal::ctrl_c().await;
    }
    log("shutting down: releasing all keys");
    release_all_keys().await;
    shared.audio_restore_all();
}

#[cfg(test)]
mod tests {
    use super::*;

    fn nal(header: u8, payload: &[u8]) -> Vec<u8> {
        let mut v = vec![0u8, 0, 1, header];
        v.extend_from_slice(payload);
        v
    }
    fn sps() -> Vec<u8> { nal(0x67, &[0xAA, 0xBB]) }         // H.264 type 7
    fn pps() -> Vec<u8> { nal(0x68, &[0xCC]) }               // H.264 type 8
    /// IDR slice starting at macroblock 0 (`first_mb_in_slice` ue(v)=0 → 0x80).
    fn idr(p: &[u8]) -> Vec<u8> {
        let mut v = vec![0x80];
        v.extend_from_slice(p);
        nal(0x65, &v)
    }
    /// Non-IDR slice starting at macroblock 0.
    fn p_frame(p: &[u8]) -> Vec<u8> {
        let mut v = vec![0x80];
        v.extend_from_slice(p);
        nal(0x41, &v)
    }
    fn hevc_nal(kind: u8, payload: &[u8]) -> Vec<u8> {
        // 2-byte HEVC NAL header: type<<1, then layer 0 / tid+1 = 1.
        let mut v = vec![0u8, 0, 1, kind << 1, 0x01];
        v.extend_from_slice(payload);
        v
    }

    #[test]
    fn start_codes_never_scan_before_from() {
        let b = [0u8, 0, 1, 0x65, 1, 2];
        assert_eq!(find_start_code(&b, 0), Some((0, 3)));
        // Fewer than 3 bytes left: must be None, NOT a backwards match.
        assert_eq!(find_start_code(&b, 4), None);
        assert_eq!(find_start_code(&b, 5), None);
        assert_eq!(find_start_code(&b, 99), None);
    }

    #[test]
    fn one_access_unit_per_vcl_nal_at_any_chunk_size() {
        let stream: Vec<u8> = [sps(), pps(), idr(&[1, 2, 3]), p_frame(&[9, 9]), idr(&[7])].concat();
        for chunk in [1usize, 2, 3, 7, 64, stream.len()] {
            let mut sp = AnnexB::new(Codec::H264);
            let mut aus = Vec::new();
            for c in stream.chunks(chunk) {
                aus.extend(sp.push(c));
            }
            aus.extend(sp.flush());
            assert_eq!(aus.len(), 3, "chunk size {chunk}");
            assert!(aus[0].key, "chunk size {chunk}");
            assert!(!aus[1].key, "chunk size {chunk}");
            assert!(aus[2].key, "chunk size {chunk}");
            assert!(aus[1].data.ends_with(&[9, 9]), "chunk size {chunk}");
            assert!(aus[2].data.ends_with(&[7]), "chunk size {chunk}");
        }
    }

    #[test]
    fn keyframe_without_params_gets_cached_params_prepended() {
        let stream: Vec<u8> = [sps(), pps(), idr(&[1, 2, 3]), idr(&[6, 7])].concat();
        let mut sp = AnnexB::new(Codec::H264);
        let mut aus = sp.push(&stream);
        aus.extend(sp.flush());
        assert_eq!(aus.len(), 2);
        assert!(aus[0].key && aus[1].key);
        assert!(aus[1].data.starts_with(&[0, 0, 1, 0x67]), "SPS prepended");
        assert!(aus[1].data.ends_with(&[6, 7]));
    }

    #[test]
    fn no_phantom_units_on_slowly_growing_buffer() {
        // Regression: tailing a file produces tiny appends; the old scan
        // clamped backwards and re-emitted NALs, inflating frames ~8x.
        let stream: Vec<u8> = [sps(), pps(), idr(&[1, 2, 3])].concat();
        let mut sp = AnnexB::new(Codec::H264);
        let mut aus = Vec::new();
        for i in 0..stream.len() {
            // grow one byte at a time, then call with empty slices in between
            aus.extend(sp.push(&stream[i..=i]));
            aus.extend(sp.push(&[]));
            aus.extend(sp.push(&[]));
        }
        aus.extend(sp.flush());
        assert_eq!(aus.len(), 1);
    }

    #[test]
    fn groups_slices_of_one_frame_into_one_access_unit() {
        // `tune=zerolatency` switches x264 to sliced threads: one NAL per
        // slice, several per frame. Emitting one AU per NAL inflates the
        // frame count ~16x and marks most of them restart points.
        let idr0 = nal(0x65, &[0x80, 9]); // first_mb_in_slice = 0
        let idr1 = nal(0x65, &[0x40, 8]); // first_mb_in_slice = 1
        let p0 = nal(0x41, &[0x80, 1]);
        let p1 = nal(0x41, &[0x40, 2]);
        let p2 = nal(0x41, &[0x60, 3]); // first_mb_in_slice = 2
        let stream: Vec<u8> = [sps(), pps(), idr0, idr1, p0, p1, p2].concat();

        let mut sp = AnnexB::new(Codec::H264);
        let mut aus = sp.push(&stream);
        aus.extend(sp.flush());
        assert_eq!(aus.len(), 2, "two frames made of five slice NALs");
        assert!(aus[0].key);
        assert!(!aus[1].key);
        assert!(aus[0].data.ends_with(&[8]), "second IDR slice stays in AU 0");
        assert!(aus[1].data.ends_with(&[3]), "third P slice stays in AU 1");
    }

    #[test]
    fn hevc_groups_slices_by_pic_flag() {
        // first_slice_segment_in_pic_flag: 1 starts a picture, 0 continues it.
        let first = hevc_nal(19, &[0x80]);
        let cont = hevc_nal(19, &[0x00]);
        let stream: Vec<u8> = [
            hevc_nal(33, &[0xAA]), // SPS
            hevc_nal(34, &[0xBB]), // PPS
            first,
            cont,
        ]
        .concat();
        let mut sp = AnnexB::new(Codec::Hevc);
        let mut aus = sp.push(&stream);
        aus.extend(sp.flush());
        assert_eq!(aus.len(), 1);
        assert!(aus[0].key, "IDR slice marks the whole AU as key");
        assert!(aus[0].data.starts_with(&[0, 0, 1, 33 << 1]));
    }

    #[test]
    fn frame_split_across_read_passes_is_not_lost() {
        // Regression: the in-progress AU used to be a local in drain_units,
        // so a frame whose last NAL landed at a chunk boundary was discarded.
        let frame1: Vec<u8> = [sps(), pps(), idr(&[1])].concat();
        let frame2: Vec<u8> = p_frame(&[2]);

        let mut sp = AnnexB::new(Codec::H264);
        let mut aus = Vec::new();
        // first pass stops right after frame1's slice
        aus.extend(sp.push(&frame1));
        assert_eq!(aus.len(), 0, "frame1 still pending, not emitted yet");
        // next pass starts frame2 -> frame1 must be emitted intact
        aus.extend(sp.push(&frame2));
        aus.extend(sp.flush());
        assert_eq!(aus.len(), 2, "both frames survive the split");
        assert!(aus[0].key);
        assert!(aus[0].data.ends_with(&[0x80, 1]));
        assert!(!aus[1].key);
    }

    #[test]
    fn hevc_nal_classification() {        // HEVC: nal type lives in bits 1..=6 of the first header byte.
        assert_eq!(classify(Codec::Hevc, 19 << 1), (19, true, true, false)); // IDR_W_RADL
        assert_eq!(classify(Codec::Hevc, 1 << 1), (1, true, false, false)); // TRAIL_R
        assert_eq!(classify(Codec::Hevc, 33 << 1), (33, false, false, true)); // SPS
        assert_eq!(classify(Codec::Hevc, 32 << 1), (32, false, false, true)); // VPS
        assert_eq!(classify(Codec::Hevc, 35 << 1), (35, false, false, false)); // AUD
    }

    #[test]
    fn input_maps_into_output_rect() {
        let g = Geometry { x: 4480, y: 0, width: 1920, height: 1080, scale: 2.0 };
        assert_eq!(map_point(Some(g), 0.0, 0.0), (4480, 0));
        // 1920 physical / scale 2 => 960 logical wide
        assert_eq!(map_point(Some(g), 1.0, 1.0), (5440, 540));
        assert_eq!(map_point(Some(g), 0.5, 0.5), (4960, 270));
    }
}
