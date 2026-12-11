# QuestHead wire protocol — v1

Deliberately boring. Little-endian binary framing over one TCP connection
per virtual screen (one panel = one monitor), mDNS discovery. No auth, no
encryption in v1 — trusted LAN only.

Inspired by qwayland's framing so its `test_client.py` style tooling ports
easily. No code shared.

## Discovery

- mDNS service: `_questhead._tcp`, port = TCP port (default `7710`).
- TXT: `name` (hostname), `id` (persistent UUID), `proto=1`,
  `codecs=h264,hevc` (encode-capable, in preference order),
  `width`, `height` (current virtual display size).
- Host publishes with `avahi-publish-service`; Quest browses with Android
  `NsdManager.resolveService`.
- One hostname routinely resolves to MANY addresses (global IPv6, ULA,
  link-local, VPN/tailscale, IPv4). Clients MUST enumerate all of them
  (`getHostAddresses()` on API 34+) and try each with a short timeout,
  **IPv4 first** — 2026-12-09: IPv6-first gave "connection refused" because
  the server was IPv4-only. Servers SHOULD listen dual-stack.

## Framing

Every message: `<u8 type><u32 LE length><payload>`.

| Type | Dir | Payload | Meaning |
|---|---|---|---|
| `0x10` | C→S | JSON `hello` | `{proto:1,width,height,codecs:["hevc","h264"],panel:"Quest 3"}` |
| `0x01` | S→C | JSON `config` | `{codec:"h264"\|"hevc",width,height,fps,bitrate,audioCodec,audioRate,audioChannels}` |
| `0x02` | S→C | `<u64 LE pts_us><u8 flags><Annex-B frame>` | video; `flags&1` = keyframe |
| `0x30` | S→C | raw s16le PCM | audio; 10ms per message at the config rate/channels |
| `0x11` | C→S | JSON `input` | pointer/keys/scroll/text (below) |
| `0x18` | C→S | UTF-8 string | client refuses codec → server steps down |
| `0x04` | S→C | UTF-8 string | fatal error, server closes after |
| `0x20` | C→S | — | list outputs |
| `0x21` | S→C | JSON `{current,outputs:[{name,width,height,scale,kind}]}` | outputs reply (also sent after hello and after every output command) |
| `0x22` | C→S | JSON `{name}` | switch this session to output |
| `0x23` | C→S | JSON `{width,height}` | create a virtual output and switch to it |
| `0x24` | C→S | JSON `{name}` | remove a virtual output (see below) |
| `0x25` | C→S | JSON `{name,width,height}` | resize a virtual output |
| `0x26` | S→C | UTF-8 output name | your output is being removed: close your window now |

- Video MUST be H.264 or HEVC Annex-B (start codes `00 00 00 01`), SPS/PPS
  in-band before every keyframe. Quest `MediaCodec` (`video/avc`,
  `video/hevc`) decodes this directly.
- One `0x02` message MUST carry exactly one access unit (all slices of one
  frame), with `flags&1` set only for real IDR/CRA frames. Implementer notes
  from the reference server:
  - `tune=zerolatency` makes x264 use **sliced threads**, so a frame is many
    slice NALs. Group them by `first_mb_in_slice == 0` (H.264) or
    `first_slice_segment_in_pic_flag == 1` (HEVC); one AU per NAL inflates the
    frame count and turns most frames into false restart points.
  - A NAL is only complete once the next start code arrives, so the last AU
    of a read pass must persist across reads — keep it in splitter state, not
    a local, or frames are silently dropped at chunk boundaries.
  - Never begin forwarding mid-GOP; hold until the first keyframe.
- Server drops forward to the next keyframe when >~100ms of socket backlog
  accumulates (`SIOCOUTQ`). Dropping individual P-frames instead leaves the
  decoder referencing frames that were never sent (green blocks).
- `pts_us`: capture timestamp, microseconds, monotonic.
- Audio (`0x30`): the server captures the host's default sink monitor
  (PipeWire/Pulse) and forwards raw PCM — currently `pcm_s16le` at
  48000 Hz stereo, one 10ms frame per message, capture-paced, no
  timestamps (play on arrival behind a small jitter buffer; drop old
  frames when behind, never accumulate). `audioCodec:""` in config
  means audio is disabled (`--no-audio` / `QH_AUDIO=0`). A future
  Opus/AAC codec reuses the same message with a different
  `audioCodec` value.

## Input (0x11 JSON, one object per message)

```json
{"t":"move","x":0.5,"y":0.5}
{"t":"button","b":1,"down":true}
{"t":"scroll","dx":0.0,"dy":120.0}
{"t":"key","code":30,"down":true}
{"t":"text","s":"hello"}
```

- `move`: normalized 0..1 across the virtual display.
- `button`: 1=left, 2=middle, 3=right.
- `scroll`: pixels (Quest touchpad Convention: +dy = up).
- `key`: Linux evdev code; server maps via uinput/ydotool.

Server applies input to the virtual display's coordinate space only.

## Output removal (`0x24` / `0x26`)

Removing a virtual output that a panel is currently streaming evicts that
panel: the server sends it `0x26` *before* removing the output (so the notice
beats the capture EOF), the client closes its window and must not reconnect,
and the server then removes the output and ends that session. Physical
outputs are never removed.

## Codec negotiation

1. Client sends `hello.codecs` in its decode preference order.
2. Server intersects with its encode capability
   (`hevc_vaapi` > `h264_vaapi` > `libx264`, or `--codec` override).
3. Server replies `config` with the pick. If the client can't start the
   decoder it sends `0x18` and the server steps down the list, else `0x04`.

## Versioning

`proto:1`. Unknown types are ignored (forwards compat). Breaking changes bump
`proto` and the mDNS `proto=` TXT.
