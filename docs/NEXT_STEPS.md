# Next steps — experiments that would unblock native support

questhead v1 sidesteps Meta's protocol with its own APK. If anyone wants to
resume the native-track research (Highwind/DISCO), these are the three
experiments from `docs/RESEARCH.md`, in order. All against hardware you own.

## 1. Is DISCO enabled on your headset?

```sh
adb logcat | grep -iE 'highwind|crosswind|ServiceDiscovery|disco'
# then open Virtual Display → Add computer
```

- `maybeStartCrosswind, usb [..], wireless [true]` → flag is ON, proceed.
- `both DISCO transports disabled, not starting Crosswind` → Meta hasn't
  enabled your headset; nothing further to probe. Stop here.

## 2. Capture a REAL server's mDNS (needs a Mac/Win11 box)

On Omarchy, same LAN as a Mac running Meta's Virtual Display app:

```sh
avahi-browse -r _highwind_sp_v1._tcp
```

Record the full TXT set (`tt etn etv ein eiu ipo`) + SRV host/port. This is
the ground truth a fake server must mimic. Do not publish findings containing
private IDs.

## 3. Fake-server handshake capture

Publish a minimal `_highwind_sp_v1._tcp` service with the values from (2)
and log the first bytes the headset sends (WebSocket upgrade + welcome).
Keep the server read-only: accept, log, close. Watch for:

- Does the headset complete TCP → WebSocket upgrade?
- Welcome/acknowledge version numbers?
- Certificate exchange — and crucially: does the manual pairing-code
  fallback accept a fresh self-signed Ed25519 cert?

If the fallback accepts self-signed, a third-party server is possible and
worth building. If it demands Meta-signed, native is cryptographically
closed and the custom-APK route (this repo) is the answer.

## Rules

- Interop only, own hardware, no Meta/Microsoft code or keys in-repo.
- Never reuse, forge, or redistribute device certs — generate fresh test
  keys per run.
- If in doubt, stop and document rather than bypass.
