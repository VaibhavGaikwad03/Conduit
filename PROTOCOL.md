# Conduit Wire Protocol v2

This document is the single source of truth shared by the Windows and Android apps.
Both implementations MUST stay in sync with it.

## Ports

| Purpose             | Port | Transport |
|---------------------|------|-----------|
| Discovery beacon    | 5461 | UDP (broadcast) |
| Session / features  | 5462 | TCP |
| Webcam video stream | 5463 | TCP (H.264) |
| Screen mirror stream| 5464 | TCP (H.264) |
| File stream (big files) | 5465 | TCP (raw, AES-256-GCM blocks) |
| Desktop mirror stream | 5466 | TCP (H.264) |

## 1. Discovery (UDP 5461)

Each device broadcasts a JSON **identity beacon** to `255.255.255.255:5461` every 3s and
whenever the app starts. Listeners de-duplicate by `deviceId`.

```json
{
  "conduit": 1,
  "deviceId": "b6f1c8e2-...",
  "name": "Vaibhav's Galaxy",
  "type": "android",          // "android" | "windows"
  "tcpPort": 5462,
  "protocol": 2
}
```

For a remembered pairing, the device with the smaller device ID can dial
`senderIp:tcpPort` when disconnected. Discovery supplies a connection hint.
The TCP handshake authenticates the identity.

## 2. Session framing (TCP 5462)

Every message on the TCP stream is **length-prefixed**:

```
+------------------+---------------------------+
| 4 bytes (uint32) | payload (N bytes)         |
| big-endian = N   | AES-256-GCM ciphertext OR |
|                  | plaintext during handshake|
+------------------+---------------------------+
```

- The first frame in each direction is an `identity` packet in UTF-8 JSON.
- Subsequent frames are `nonce(12) || ciphertext || tag(16)`. The first encrypted
  frame confirms key possession. The remaining frames carry UTF-8 JSON packets,
  including the pairing exchange. See §5.

## 3. Packet envelope

Every decrypted payload is a JSON object with this envelope:

```json
{
  "id": "uuid",              // unique per packet
  "type": "clipboard",       // see packet types below
  "ts": 1737835200000,       // unix millis
  "body": { }                // type-specific, see below
}
```

## 4. Packet types

| type                  | direction        | body |
|-----------------------|------------------|------|
| `identity`            | both (handshake) | `{ deviceId, name, deviceType, protocol, publicKey, challenge }` |
| `pair-request`        | initiator        | `{ code }` (code = 6 digits) |
| `pair-response`       | responder        | `{ accepted: bool, requestId }` (request envelope ID) |
| `ping`                | both             | `{}` |
| `pong`                | both             | `{}` |
| `clipboard`           | both             | `{ content, contentType: "text" }` |
| `file-offer`          | both             | `{ transferId, name, size, mime, stream? }` — `stream:true` means the bytes come over the raw file-stream port (5465), not as `file-chunk`s |
| `file-chunk`          | both             | `{ transferId, seq, dataB64 }` |
| `file-complete`       | both             | `{ transferId, ok, sha256 }` |
| `file-search`         | both             | `{ requestId, query }` — ask the peer to search its files by filename substring |
| `file-search-result`  | both             | `{ requestId, truncated, results: [{ id, name, size, folder, mime }] }` — reply to `file-search` |
| `file-search-cancel`  | both             | `{ requestId }` — ask the peer to stop the search with this id; it aborts the in-flight walk and sends no result |
| `file-request`        | both             | `{ id }` — ask the peer to send a file it returned in a `file-search-result` or `dir-list-result` (streamed via `file-offer`/`file-chunk`/`file-complete`) |
| `dir-list`            | both             | `{ requestId, token }` — ask the peer to list a directory. `token`: empty = the default landing folder; `"@root"` = the top level; otherwise a folder token from a prior result |
| `dir-list-result`     | both             | `{ requestId, token, name, path, parent?, error?, entries: [{ name, isDir, token, size, mime }] }` — reply to `dir-list`. `path` is the breadcrumb; `parent` is the token to go up (absent at the top); each entry's `token` descends (folders) or downloads (files) |
| `open-link`           | both             | `{ url }` — open this URL in the peer's default browser (only `http`/`https` are honored) |
| `notification`        | android → win    | `{ key, appName, title, text, iconB64?, canReply, actions:[] }` |
| `notification-action` | win → android    | `{ key, action: "dismiss"\|"reply", text? }` |
| `media-state`         | both             | `{ playing, title, artist, app, position, duration, volume }` |
| `media-command`       | both             | `{ command: "play"\|"pause"\|"next"\|"prev"\|"volume", value? }` |
| `remote-command`      | both             | `{ command }`. win → android: `"ring"`\|`"ring-stop"`\|`"screenshot"`. android → win: `"lock"`\|`"sleep"`\|`"shutdown"`\|`"findpc"` (volume goes through `media-command`) |
| `pc-input`            | android → win    | `{ action, ... }` — drive the PC mouse/keyboard from the phone. Relative (touchpad) `action`: `"move"` (`dx`,`dy` relative px), `"click"` (`button`: `"left"`\|`"right"`\|`"middle"`), `"scroll"` (`amount`, ±120/notch), `"text"` (`text` typed as Unicode), `"key"` (`key`: `enter`\|`backspace`\|`tab`\|`escape`\|`space`\|arrows\|`home`\|`end`\|`pageup`\|`pagedown`\|`insert`\|`delete`\|`f1`..`f12`\|`capslock`\|`printscreen`, or a single character), `"combo"` (`mods`: `+`-joined `ctrl`\|`alt`\|`shift`\|`win`, plus `key` as above — a chord like Ctrl+C, sent by the on-screen PC keyboard). Absolute (direct-touch, used while viewing the PC desktop): `"moveabs"` (`x`,`y` normalized `0..1` over the primary display), `"down"`/`"up"` (`button`, press/release at the current cursor spot — enables drag and long-press right-click), `"tap"` (`x`,`y`,`button?` — moveabs + down + up in one packet) |
| `battery`             | android → win    | `{ level, charging, temperature }` |
| `device-status`       | android → win    | `{ ringerMode }` — ringer mode: `"silent"` \| `"vibrate"` \| `"normal"` |
| `sms-list`            | android → win    | `{ threads: [{ address, name, snippet, ts }] }` |
| `sms-send`            | win → android    | `{ address, body }` |
| `webcam-start`        | win → android    | `{ port, facing }` — start streaming the phone camera to this PC's webcam port (default 5463). `facing` = `"front"` (default) or `"back"` |
| `webcam-stop`         | win → android    | `{}` — stop the webcam stream |
| `webcam-switch`       | win → android    | `{ facing }` — flip the live webcam stream to the `"front"` or `"back"` camera without reconnecting |
| `screen-start`        | win → android    | `{ port }` — start mirroring the phone screen to the PC on this TCP port (default 5464) |
| `screen-stop`         | win → android    | `{}` — stop mirroring the phone screen |
| `input`               | win → android    | `{ action, x, y, x2, y2, durationMs, key, text }` — remote control while mirroring (see below) |
| `desktop-start`       | android → win    | `{ port }` — ask the PC to mirror its **primary display** to this TCP port on the phone (default 5466). The PC connects out to `phoneIp:port` and streams H.264 there |
| `desktop-stop`        | android → win    | `{}` — stop mirroring the PC desktop |
| `disconnect`          | both             | `{}` — sender is closing the session on purpose; receiver should not auto-reconnect until the user reconnects |
| `unpair`              | both             | `{}` — sender forgot this peer; receiver deletes its own pairing too so both sides return to a clean unpaired state (sent as the final flushed packet, then the session closes) |
| `error`               | both             | `{ code, message }` |

**Video streams** (webcam, phone-screen mirror, PC-desktop mirror) are far too heavy for the JSON
session channel, so each uses its own dedicated TCP port (5463 webcam, 5464 phone screen, 5466 PC
desktop). The control packets above only tell the peer *when* and *where* to connect; the **sender**
then opens the video socket to the **receiver** and writes **length-prefixed Annex-B H.264 access
units** (4-byte big-endian length + payload, same framing as §2 but never encrypted — it is raw
video on a separate port). For webcam and phone-screen the phone is the sender (it connects out to
the PC); for the PC desktop the phone is the receiver, so it **listens** on 5466 and the PC connects
out to it. `screen-start` first prompts the phone user for the system screen-capture consent before
any frame is sent.

**PC desktop mirror** (`desktop-start`) is the reverse of the phone-screen mirror: the phone views
and controls the PC. The PC captures its primary display, encodes H.264, and streams it to the
phone's port 5466; the phone decodes it to a full-screen surface. Touches on that surface become
`pc-input` packets with **absolute** `0..1` coordinates over the primary display — a tap moves the
PC cursor there and clicks, a drag presses/moves/releases, a long-press right-clicks — so control is
direct (touch where you want to click) rather than the relative touchpad model. All that input rides
the encrypted 5462 session; only the raw video is on the open 5466 port, same trust model as the
other video streams (LAN-local).

**Remote input** (`input`) lets the PC drive the phone while its screen is mirrored. `x`/`y`/`x2`/`y2`
are normalized `0..1` coordinates over the phone screen, so they're resolution-independent. `action`:
`tap` (at `x,y`), `swipe` (from `x,y` to `x2,y2` over `durationMs`), `key` (`key` = `back`/`home`/
`recents`/`enter`/`backspace`), or `text` (type `text` into the focused field). The phone injects these
via an Accessibility Service the user enables once; if it isn't enabled, the phone prompts to enable it.

**File search** is peer-directed: a `file-search` makes the *other* device search its own files
(the phone via MediaStore — Downloads/Documents/media; Windows across the user folders). Each
result `id` is an **opaque random token** the responder maps to a local path/URI and remembers
briefly; a `file-request` is honored only for a token from a recent result, so a peer can never
pull an arbitrary path. Downloads reuse the normal `file-offer`/`file-chunk`/`file-complete` flow.

**Remote file browser** (`dir-list`) walks the *other* device's folders one level at a time. A
`dir-list` with an empty `token` opens the **default landing folder** (Windows: the user's home
folder; Android: internal storage / the readable public folders), and a `"@root"` token opens the
**top level** (Windows: every ready drive — C:, D:, …; Android: the storage root). Every entry the
responder returns — folder or file — carries its own **opaque token**, mapped briefly to a local
path the same way search tokens are. To open a folder, send its token back in another `dir-list`;
to download a file, send its token in a `file-request`. Because access is only ever by a token the
responder just handed out, a peer can never list or pull an arbitrary path. The responder also
returns the breadcrumb `path` and the `parent` token for the folder it listed, so the requester
stays stateless — "up" just lists `parent`, which climbs from the home folder out to the drive list.

**Fast file streaming** (port 5465) is the large-file path. Base64 chunks inside the JSON session
are fine for small files but slow for gigabytes (33% base64 overhead, a JSON packet + GCM frame per
64 KB, heavy allocations). So for files past a size threshold the sender announces the transfer with
a `file-offer` carrying `stream:true`, then opens a **separate raw TCP connection to the receiver's
port 5465** and streams the bytes there. The wire format on that socket is length-prefixed frames
(same 4-byte big-endian prefix as §2):

```
frame: "CFS1"                     (magic)
frame: senderDeviceId             (UTF-8, plaintext — only routes the stream)
frame: transferId                 (UTF-8, matches the file-offer)
frame: AES-256-GCM block          (nonce||ct||tag; plaintext up to 1 MB)   ← repeated
…
frame: (zero length)              (end of stream)
```

The receiver looks up the pending `file-offer` by `transferId` and obtains the
dedicated file-stream key from the sender's live authenticated session. A zero-length
frame marks completion. Each block has a GCM tag, and the receiver checks the byte
count against the offered `size`.

## 5. Encryption

1. Both sides send an `identity` packet with a fresh random 32-byte base64
   `challenge` and their long-term public key. Public keys use standard padded
   base64 of DER SubjectPublicKeyInfo with the named P-256 curve and an uncompressed point.
2. Each side validates the identity and rejects a key that differs from the one
   stored for a paired device ID. The TCP client also verifies the expected device ID.
3. Compute `sharedKey = SHA-256(ECDH(localPrivate, peerPublic))` and
   `context = SHA-256(SHA-256(clientIdentity) || SHA-256(serverIdentity))`.
   The identity inputs are the original frame payload bytes.
4. Derive three 256-bit keys using SP 800-108 counter mode with HMAC-SHA256,
   `sharedKey` as the key and `context` as the context. The exact ASCII labels are
   `Conduit/2 client-to-server`, `Conduit/2 server-to-client`, and `Conduit/2 file-stream`.
5. Each side sends the ASCII plaintext `Conduit/2 key confirmation` under its
   outbound key. Each side verifies the incoming frame under its inbound key
   before permitting packet exchange. Each AES-256-GCM frame uses a random
   12-byte nonce and a 16-byte tag.

A live TCP socket is connected. A session can exchange encrypted packets after key
confirmation. A session is authenticated when the confirmed public key also matches
the locally stored pairing. Feature traffic and remote unpairing require authentication.

## 6. Pairing handshake (first meeting)

```
A ◀── identity and key confirmation ──▶ B
A ──pair-request(code)──▶ B   A shows the 6-digit code
                              B shows the same code; user taps "Pair"
A ◀──pair-response(accepted)── B
        each persists the verified handshake key for the peer
```

A pairing response must refer to a pending request on the same connection.
An existing pairing retains its pinned key until it is forgotten. A reconnect
with that key performs fresh key confirmation and needs no pairing prompt.

## 7. Versioning

`protocol` must be the integer 2. Version 2 rejects earlier handshakes and
retains existing valid P-256 pairings when both peers upgrade.
