# Conduit Wire Protocol v4

This document is the single source of truth shared by the Windows and Android apps.
Both implementations MUST stay in sync with it.

## Ports

| Purpose             | Port | Transport |
|---------------------|------|-----------|
| Discovery beacon    | 5461 | UDP (broadcast) |
| Session / features  | 5462 | TCP |
| Webcam video stream | 5463 | TCP (AES-256-GCM H.264) |
| Screen mirror stream| 5464 | TCP (AES-256-GCM H.264) |
| File stream (big files) | 5465 | TCP (raw, AES-256-GCM blocks) |
| Desktop mirror stream | 5466 | TCP (AES-256-GCM H.264) |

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
  "protocol": 4
}
```

For a remembered pairing, the device with the smaller device ID can dial
`senderIp:tcpPort` when disconnected. Discovery supplies a connection hint.
The TCP handshake authenticates the identity. Reconnect uses the latest
advertised endpoint or the last authenticated endpoint, with jittered exponential
backoff from roughly 1 second to at most 30 seconds. Retries pause when endpoint
information is older than 90 seconds and resume on a new beacon. A successful authenticated session
resets the backoff. Manual disconnect pauses automatic dialing for that device
for the current app run. Forgetting it also removes the stored pairing.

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
| `identity`            | both (handshake) | `{ deviceId, name, deviceType, protocol, publicKey, challenge, sessionLifecycle?, manualConnect? }` |
| `session-select`      | both (negotiated handshake) | selector: `{ selected, duplicate }`; recipient acknowledgment: `{ ack: true }` |
| `pair-request`        | initiator        | `{ requestId }` (matches its envelope ID) |
| `pair-commit`         | responder        | `{ requestId, commitment }` (32 bytes, base64) |
| `pair-nonce`          | both             | `{ requestId, nonce }` (32 bytes, base64) |
| `pair-response`       | both             | `{ requestId, accepted }` (boolean) |
| `pair-finalize`       | both             | `{ requestId }` (initiator commit, responder acknowledgment) |
| `pair-cancel`         | both             | `{ requestId }` |
| `ping`                | both             | `{}` |
| `pong`                | both             | `{ replyTo }` — the matching ping envelope ID |
| `clipboard`           | both             | `{ content, contentType: "text" }` |
| `file-offer`          | sender → receiver | `{ transferId, name, size, stream }` |
| `file-accept`         | receiver → sender | `{ transferId, grant, blockBytes }` |
| `file-chunk`          | sender → receiver | `{ transferId, seq, dataB64 }` for the control-channel path |
| `file-complete`       | sender → receiver | `{ transferId, size, chunks, sha256 }` for the control-channel path |
| `file-result`         | receiver → sender | `{ transferId, ok: true, size, sha256 }` after publishing, or `{ transferId, ok: false, reason }` |
| `file-cancel`         | both             | `{ transferId, sending, failed }` |
| `file-search`         | both             | `{ requestId, query }` — ask the peer to search its files by filename substring |
| `file-search-result`  | both             | `{ requestId, truncated, results: [{ id, name, size, folder, mime }] }` — reply to `file-search` |
| `file-search-cancel`  | both             | `{ requestId }` — ask the peer to stop the search with this id; it aborts the in-flight walk and sends no result |
| `file-request`        | both             | `{ id }` starts a verified transfer using a download token from `file-search-result` or `dir-list-result` |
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
| `webcam-start`        | win → android    | `{ streamId, port, facing }` — ask the phone to stream its camera to the PC on 5463. `facing` is `"front"` or `"back"` |
| `webcam-stop`         | win → android    | `{ streamId }` — stop the specified webcam stream |
| `webcam-switch`       | win → android    | `{ streamId, facing }` — switch the live stream to the `"front"` or `"back"` camera |
| `screen-start`        | win → android    | `{ streamId, port }` — ask the phone to mirror its screen to the PC on 5464, subject to Android screen-capture consent |
| `screen-stop`         | win → android    | `{ streamId }` — cancel or stop the specified phone-screen stream |
| `input`               | win → android    | `{ action, x, y, x2, y2, durationMs, key, text }` — remote control while mirroring (see below) |
| `desktop-start`       | android → win    | `{ streamId, port }` — ask the PC to mirror its primary display to the phone on 5466 |
| `desktop-stop`        | android → win    | `{ streamId }` — stop the specified PC-desktop stream |
| `disconnect`          | both             | `{}` — sender is closing the session on purpose; receiver should not auto-reconnect until the user reconnects |
| `unpair`              | both             | `{}` — sender forgot this peer; receiver deletes its own pairing too so both sides return to a clean unpaired state (sent as the final flushed packet, then the session closes) |
| `error`               | both             | `{ code, message }` |

**Video streams** use the dedicated authenticated transport in §7.

**PC desktop mirror** (`desktop-start`) is the reverse of the phone-screen mirror: the phone views
and controls the PC. The PC captures its primary display, encodes H.264, and streams it to the
phone's port 5466; the phone decodes it to a full-screen surface. Touches on that surface become
`pc-input` packets with **absolute** `0..1` coordinates over the primary display — a tap moves the
PC cursor there and clicks, a drag presses/moves/releases, a long-press right-clicks — so control is
direct (touch where you want to click) rather than the relative touchpad model. All that input rides
the encrypted 5462 control session. Video uses the authenticated encrypted stream on 5466.

**Remote input** (`input`) lets the PC drive the phone while its screen is mirrored. `x`/`y`/`x2`/`y2`
are normalized `0..1` coordinates over the phone screen, so they're resolution-independent. `action`:
`tap` (at `x,y`), `swipe` (from `x,y` to `x2,y2` over `durationMs`), `key` (`key` = `back`/`home`/
`recents`/`enter`/`backspace`), or `text` (type `text` into the focused field). The phone injects these
via an Accessibility Service the user enables once; if it isn't enabled, the phone prompts to enable it.

**File search** is peer-directed: a `file-search` makes the *other* device search its own files
(the phone via MediaStore — Downloads/Documents/media; Windows across the user folders). Each
result `id` is an **opaque random token** the responder maps to a local path/URI and remembers
briefly; a `file-request` is honored only for a token from a recent result, so a peer can never
pull an arbitrary path. Each download token is valid once on the authenticated control session
that received it and expires after ten minutes. Refresh the search or directory to request the
file again. Downloads use the verified transfer flow below.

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

### Verified file transfers

Protocol v4 peers advertise the integer `verifiedFiles: 1` in their transcript-bound
`identity`. File transfers require this capability on both ends and a live, pinned, authenticated
control session. Update both peers to transfer files. The apps decline the previous
unacknowledged transfer format and the `CFS1` listener format. Pairings and other v4 features
continue to use their existing wire formats.

The sender chooses a fresh 128-bit `transferId` (32 lowercase hexadecimal characters)
and offers a single safe filename, an exact nonnegative 64-bit byte count and a boolean
`stream`. Files of 1 MiB or more use the binary path. The receiver checks filename,
size, free space and transfer capacity, and allocates a partial file before accepting.
`file-accept` authorizes the offered transfer in its originating session and supplies a
fresh 32-byte random `grant` (64 lowercase hexadecimal characters) and the receiver's
maximum payload per chunk or raw record. The sender can use a smaller payload.
Offer IDs are single-use in their receiving direction for the lifetime of that session.
Repeated offers are ignored. Unsolicited packets have no transfer to act on.

The control-channel path sends canonical padded base64 chunks with zero-based consecutive
64-bit sequence numbers, followed by `file-complete` with the total byte and chunk counts
and a mandatory lowercase hexadecimal SHA-256 digest. Both ends hash incrementally.
An empty transfer has no chunks and uses the SHA-256 digest of zero bytes.

The large-file sender waits for `file-accept`, then opens a **dedicated TCP connection to
receiver port 5465**. The exchange uses §2 length frames for the three routing fields
and unframed, fixed-width challenge and proof fields.

```
sender → receiver: frame("CFS2"), frame(senderDeviceId UTF-8), frame(transferId ASCII)
receiver → sender: 32-byte random challenge
sender → receiver: 32-byte sender proof
receiver → sender: 32-byte receiver proof
sender → receiver: ordered encrypted data records, then an encrypted 32-byte SHA-256 record
```

The routing IDs only locate an accepted offer on the current control session. Both sides
derive independent 32-byte outputs from that session's file-stream key using the §5
SP 800-108 KDF with context `binaryTransferId || binaryGrant || challenge` and the
ASCII labels `Conduit/4 file sender proof`, `Conduit/4 file receiver proof` and
`Conduit/4 file records`. Proofs are compared in constant time. The receiver claims the
offer exactly once after the sender proof succeeds. A proof captured on one socket cannot
satisfy a new challenge or another offer.

Each record is a four-byte big-endian plaintext length, ciphertext of that length,
and a 16-byte AES-256-GCM tag. The length prefix is associated data. The 96-bit nonce is
four zero bytes followed by the 64-bit big-endian record sequence starting at zero.
The sequence must stay within the unsigned 32-bit range for each freshly derived key.
The next record after exactly the offered number of data bytes must be the 32-byte
SHA-256 digest. The sender then closes its write side. An early EOF, trailing data,
incorrect lengths, reordered records, replayed records and invalid tags fail the transfer.

Both paths follow Offered, Accepted, Transferring and Verifying before Completed,
with Failed and Cancelled as terminal outcomes. Receivers reject unexpected sequences,
byte counts and digests, then flush and publish through a no-overwrite final operation.
Windows renames a same-directory `.part` file. Android 10+ publishes a pending MediaStore
Downloads item with a final name. Android 8–9 uses private storage with a no-overwrite
link and a FileProvider notification. Failure, cancellation and control-session loss
clean up the partial file. Only a successful `file-result` with matching size and digest
completes the sender's UI. A lost result can leave a saved receiver file and a failed
sender state. The apps do not automatically retry or resume.

Either side can send `file-cancel` on the owning session. `sending` reports the issuer's
role so concurrent transfers in opposite directions stay isolated. `failed: true`
indicates a local failure. Cancellation ends the transfer and closes any attached
binary socket. Publication and cancellation are serialized at the receiver, and a
late cancellation leaves a completed file in place. A new control session starts with
no outstanding offers or active transfers.

The apps default to four transfers and four pending receive offers per process, 64 KiB
control chunks, 1 MiB raw records, 64 GiB per file, a 20 MiB transfer buffer budget
and a 16 MiB free-space reserve. These limits are configurable through `FileTransferLimits`.
The transfer buffer budget is a conservative reservation per slot and does not include
the separately bounded control queues or OS buffers. The receiver reserves space for
concurrent offers, remembers up to 4096 offer IDs per session, and expires idle transfers
after 30 seconds. Each raw listener admits at most eight sockets awaiting authentication
and gives raw handshakes five seconds. The existing control queues enforce their own
limits. Acceptance and result packets use the normal lane. Offers, chunks,
completion and cancellation share the FIFO bulk lane.

## 5. Encryption

1. Both sides send an `identity` packet with a fresh random 32-byte base64
   `challenge` and their long-term public key. Public keys use standard padded
   base64 of DER SubjectPublicKeyInfo with the named P-256 curve and an uncompressed point.
2. Each side validates the identity and rejects a key that differs from the one
   stored for a paired device ID. The TCP client also verifies the expected device ID.
3. Compute `sharedKey = SHA-256(ECDH(localPrivate, peerPublic))` and
   `context = SHA-256(SHA-256(clientIdentity) || SHA-256(serverIdentity))`.
   The identity inputs are the original frame payload bytes.
4. Derive five 256-bit keys using SP 800-108 counter mode with HMAC-SHA256,
   `sharedKey` as the key and `context` as the context. The exact ASCII labels are
   `Conduit/3 client-to-server`, `Conduit/3 server-to-client`, `Conduit/3 file-stream`,
   `Conduit/3 pairing`, and `Conduit/4 video`. The first four labels retain their v3 domain names.
5. Each side sends the ASCII plaintext `Conduit/3 key confirmation` under its
   outbound key. Each side verifies the incoming frame under its inbound key
   before permitting packet exchange. Each AES-256-GCM frame uses a random
   12-byte nonce and a 16-byte tag.

A live TCP socket is connected. A session can exchange encrypted packets after key
confirmation. A session is authenticated when the confirmed public key also matches
the locally stored pairing. Feature traffic and remote unpairing require authentication.

### Session selection and heartbeats

When both identity packets advertise `sessionLifecycle: 1`, the peer with the
smaller device ID in ordinal order selects the socket after key confirmation,
regardless of which side dialed it. It keeps its existing live selection if a
second socket arrives. The other peer accepts only a selected socket and
acknowledges it before the selector begins routing feature or pairing packets.
The selector sends `selected: false, duplicate: true` on a redundant socket so
an explicit dial can await readiness on the other socket. Selection packets are
encrypted under the keys for the socket being selected.

`manualConnect: true` is a transcript-bound hint on an explicit outbound dial.
A recipient accepts this hint to lift its disconnect pause only after verifying
the peer's stored public-key pin. An automatic dial cannot lift that pause.

After selection, either endpoint sends a ping with a fresh envelope ID after
15 seconds, and sends the next probe 15 seconds after a reply. One ping is
outstanding per socket. A pong echoes that ID in `replyTo`. The 10-second
deadline covers queueing, the local write and the reply. Reported round-trip
time uses a monotonic clock starting when the writer takes the ping.
Closing a session revokes its video and pairing resources and cancels file
operations tied to that session.

This extension keeps protocol version 4. With a peer that omits
`sessionLifecycle`, skip the selection exchange and accept an empty pong for
the one outstanding probe. Crossed dials with older peers do not have the
two-sided selection guarantee. The existing handshake transcript and encryption
cover all added fields and messages. After a manual disconnect from an older peer,
an explicit connect from the updated device clears its pause.

### Control-session scheduling and backpressure

Windows and Android use one encrypted packet writer per established TCP session.
These local limits apply independently to each priority lane. Byte accounting
uses the UTF-8 envelope, GCM overhead and four-byte length prefix. Ready limits
include the frame being written. Each lane also has room for up to four reliable
sends waiting for ready capacity, with a separate byte budget equal to its ready
budget.

| Priority | Ready packets | Ready bytes | Sends in this lane |
| --- | ---: | ---: | --- |
| Critical | 16 | 256 KiB | Ping/pong, pairing, disconnect and unpair |
| Interactive | 32 | 256 KiB | Keyboard, mouse, touch, video controls and feature commands |
| Normal | 32 | 1 MiB | Clipboard, notifications and device status |
| Bulk | 16 | 2 MiB | File offers, chunks, completion and large feature replies |

The total outgoing budget is 112 packets and 7 MiB of accounted wire bytes per
session, including the writer and waiting producers. A single outbound encrypted
control frame is limited to 1 MiB and must fit its lane. This accounting excludes
temporary serialization and encryption buffers, object metadata and OS socket
buffers. The dedicated encrypted file and video streams have their own sockets.

The writer uses a weighted rotation of eight critical, four interactive, two
normal and one bulk slot. It skips empty lanes and preserves FIFO order within
each lane, including waiting producers. All file offers, chunks and completions
share the bulk lane. Input press, move and release events share the interactive
lane. A pairing responder enables feature traffic after its final acknowledgment
has been written. Consecutive absolute moves can replace the previous pending
move. Button/key events and relative moves are ordering barriers. Relative
deltas are sent individually. Consecutive pending battery, device and media
state snapshots of the same type can replace the older snapshot.

Admission reports `Accepted` or an immediate rejection/cancellation. Completion
reports `Transmitted`, `Rejected`, `Cancelled`, `Failed` or `Coalesced`.
`Transmitted` means the local socket write finished. Service execution and peer
receipt require their own acknowledgment where the protocol has one. Reliable
producers await local transmission and receive an explicit rejection if the
waiting room is full or the frame is oversized. Snapshots can be rejected under
pressure. Closing a session releases queued packets and waiters immediately and
closes the socket to interrupt the active frame. A best-effort farewell cancels
the backlog and gets up to one second on the same writer. Queued packets never
carry over to a replacement session.

Incoming headers are checked before allocation. Identity and selection frames
are limited to 64 KiB and the key confirmation has an exact size. Control frames
up to the existing 16 MiB limit are readable on authenticated sessions. Other encrypted
sessions accept up to 1 MiB per frame. Heartbeats are handled on the reader and
bypass a FIFO feature dispatcher with 32 queued packets and a 16 MiB budget
including the active handler, reduced to 2 MiB before authentication. Overflow ends the
session because dropping a reliable frame or stopping the reader could break
ordering or hide heartbeats. Malformed frames end the session. Feature work that
already runs off the dispatcher, such as searches and file requests, admits at
most eight jobs per session. Timing a heartbeat still depends on the socket
making progress. TCP cannot interleave a ping with a partially written frame or
overtake bytes already accepted by the OS.

Queue snapshots expose current and peak depth/bytes, dropped and coalesced
updates, failures, writes started, and total and maximum time before writing.
The scheduler adds no wire fields and keeps protocol v4.

## 6. First-time pairing with numeric comparison

The exchange follows the commitment and nonce ordering in
[Bluetooth LE Secure Connections Numeric Comparison, §2.3.5.6.2](https://www.bluetooth.com/wp-content/uploads/Files/Specification/HTML/Core-54/out/en/host/security-manager-specification.html).
Conduit uses HMAC-SHA256 with its transcript-bound pairing key and the transaction
ID as inputs. The pairing initiator can be either end of the TCP session.

```
A ◀── identity and key confirmation ──▶ B
A ── pair-request(id) ────────────────▶ B
A ◀── pair-commit(id, commitment) ───── B
A ── pair-nonce(id, Na) ───────────────▶ B
A ◀── pair-nonce(id, Nb) ─────────────── B
       Both display their independently derived code.
A ── pair-response(id, approved) ─────▶ B
A ◀── pair-response(id, approved) ────── B
A ── pair-finalize(id) ────────────────▶ B   B saves the current handshake key.
A ◀── pair-finalize(id) ──────────────── B   A saves the current handshake key.
```

1. A starts with a fresh 32-character lowercase hexadecimal envelope ID and
   copies it into `requestId`. Both sides generate an independent, random
   32-byte nonce, `Na` and `Nb`. Subsequent packets echo that request ID.
2. B sends `HMAC-SHA256(pairingKey, ASCII("Conduit responder commitment") ||
   ASCII(requestId) || Nb)` before receiving `Na`. A reveals `Na` after receiving
   the commitment. B then reveals `Nb`. A checks the commitment before showing a code.
3. Both compute `HMAC-SHA256(pairingKey, ASCII("Conduit numeric comparison") ||
   ASCII(requestId) || Na || Nb)`. Interpret its first eight bytes as an unsigned
   big-endian integer, take it modulo 1,000,000, and display it as six ASCII
   digits with leading zeros. The code stays local. Compare the two displays
   through a trusted channel and explicitly approve on both devices only if they match.
4. A sends approval after its user confirms. B sends approval only after its
   user confirms and it receives A's approval. A then sends `pair-finalize`.
   B saves the proven peer key on receipt and acknowledges with `pair-finalize`.
   A saves the proven peer key on receipt of that acknowledgment.
   Each step requires the current request, its expected phase, a live connection,
   and a valid deadline. A rejection or cancellation aborts the transaction.

Each endpoint's 60-second monotonic deadline starts when it starts or accepts the
request. Expiration, rejection, cancellation or connection closure invalidate the
transaction and its prompt. Out-of-order, duplicate and mismatched messages have no
effect. A failed attempt requires a fresh handshake. Each node allows one active
attempt, at least three seconds between starts and at most three starts per rolling
minute. The six-digit comparison gives roughly a one-in-a-million chance of an
undetected active interception per attempt when the codes are correctly compared.
If the connection fails while the final acknowledgment is in flight, only B may
have saved a pairing. The pinned entry can be forgotten before retrying.

An existing pairing retains its pinned key until it is forgotten. A reconnect
with that key performs fresh key confirmation and needs no pairing prompt.

## 7. Dedicated video transport

The video receiver listens before sending the authenticated start packet. The webcam and
phone-screen receivers are on Windows. The PC-desktop receiver is on Android. The sender
connects to the IP address of its authenticated control peer using the feature's fixed port.
`streamId` is 16 bytes encoded as 32 lowercase hex characters on the control channel. The
receiver constructs it from an increasing positive 64-bit big-endian session counter and
eight cryptographically random bytes. The sender rejects counters that fail to advance for
that kind in the same control session. Stop and camera-switch packets match both the
original control session and stream ID. Phone screen capture still requires Android's
system consent for that specific request.

Starting or accepting a request creates a 60-second monotonic deadline. A request admits
one authenticated video connection. An unsuccessful authentication leaves it available
until it expires. Once a sender's proof is verified and the request is claimed, the
request stays consumed even if the acknowledgment or stream fails. A retry requires a new
start packet and ID. Control-session closure or revocation invalidates pending requests
and ends their active video streams. Listeners allow up to four simultaneous authentication
attempts, each with an absolute two-second deadline bounded by the request deadline.

Derive three 256-bit keys using the same SP 800-108 KDF as §5. Use the session's
`Conduit/4 video` key as the KDF key and `kind(1) || streamId(16)`, in binary, as
the context. Kind byte `1` means Android camera to Windows, `2` means Android screen to
Windows, and `3` means Windows desktop to Android. The ASCII labels are
`Conduit/4 video sender proof`, `Conduit/4 video receiver proof`, and
`Conduit/4 video sender frames`. Only the sender transmits video frames.

```
Sender   → Receiver   streamId(16) || senderRandom(32)
Receiver → Sender     receiverRandom(32)
Sender   → Receiver   HMAC-SHA256(senderProofKey, transcript)
Receiver → Sender     HMAC-SHA256(receiverProofKey, transcript)
```

The transcript is `streamId || senderRandom || receiverRandom`, using fresh random
values on each TCP attempt. Proofs are compared in constant time. The sender verifies
the receiver's proof before sending any video. After the exchange, the sender writes
the following binary record for each Annex-B H.264 access unit.

```
plaintextLength(4, big-endian) || AES-256-GCM ciphertext(length) || tag(16)
```

The four encoded length bytes are GCM associated data. The 96-bit nonce is four
zero bytes followed by the big-endian 64-bit record index. Each endpoint starts
at index zero and allows at most 2^32 records per stream key. The index is implicit
in TCP record order. A repeated, omitted, or modified record fails authentication.
Receivers validate the length (1 to 8,388,608 bytes inclusive) before
allocating buffers and only pass the access unit to the decoder after checking the tag.
An invalid length, tag, truncated record, or 15-second record read timeout ends the stream.
This construction uses the nonce uniqueness requirement in
[NIST SP 800-38D](https://nvlpubs.nist.gov/nistpubs/Legacy/SP/nistspecialpublication800-38D.pdf).

## 8. Versioning

`protocol` must be the integer 4. Upgrade both Windows and Android peers together.
Version 4 rejects older handshakes and uses the v3 pairing exchange and stored P-256
keys. Existing valid pairings reconnect after both peers upgrade. The upgrade cannot
determine whether an older pairing was intercepted.
