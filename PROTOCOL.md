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
| `0x01` | S→C | JSON `config` | `{codec:"h264"\|"hevc",width,height,fps,bitrate}` |
| `0x02` | S→C | `<u64 LE pts_us><u8 flags><Annex-B frame>` | video; `flags&1` = keyframe |
| `0x11` | C→S | JSON `input` | pointer/keys/scroll/text (below) |
| `0x18` | C→S | UTF-8 string | client refuses codec → server steps down |
| `0x04` | S→C | UTF-8 string | fatal error, server closes after |

- Video MUST be H.264 or HEVC Annex-B (start codes `00 00 00 01`), SPS/PPS
  in-band before every keyframe. Quest `MediaCodec` (`video/avc`,
  `video/hevc`) decodes this directly.
- Server drops P-frames when >~100ms of socket backlog (`SIOCOUTQ` check);
  next sent frame is forced keyframe (resync). Same backpressure idea as
  vd-streamer 1.1 pacing.
- `pts_us`: capture timestamp, microseconds, monotonic.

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

## Codec negotiation

1. Client sends `hello.codecs` in its decode preference order.
2. Server intersects with its encode capability
   (`hevc_vaapi` > `h264_vaapi` > `libx264`, or `--codec` override).
3. Server replies `config` with the pick. If the client can't start the
   decoder it sends `0x18` and the server steps down the list, else `0x04`.

## Versioning

`proto:1`. Unknown types are ignored (forwards compat). Breaking changes bump
`proto` and the mDNS `proto=` TXT.
