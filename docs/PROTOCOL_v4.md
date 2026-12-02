# RelayPony protocol v4 (RelayPony 5.0)

Status: draft, Rev 1, December 2026. Normative for RelayPony 5.0 on Android, iOS and Desktop.
Where this document and code disagree, the shared test vectors win, then this document.

Everything in protocol v3 (PROTOCOL_v3.md) stays as it is unless a section below changes it.
All sections are implemented on Android and iOS. The removals in section 7.1 are implemented on
Android; iOS and Desktop follow before release.

---

## 1. What v4 is for

v3 has two kinds of protection, and both rest on one X25519 key per device.

- **Confidentiality** is always an age file sealed to the peer's `age1` handle: the manifest and
  every file, sealed signaling, and the pairing, inbox and unpair messages.
- **Authentication** is one HMAC key family, `K(info)`, from static X25519 between the two device
  keys (v3 section 1).

A recording of today's traffic could be opened by a future quantum computer, because X25519 is all
that protects the age files. v4 gives each device a second, post-quantum key and moves both kinds
of protection onto it for every pair of devices that have exchanged those keys. It changes no
discovery format, no pairing format and no relay operation, so a 5.0 device and a 4.x device keep
working together exactly as two 4.x devices do.

## 2. Keys

- **Handle**: unchanged. A device's age X25519 recipient, `age1...`. It stays the device's address:
  the trust store, routes, inboxes and discovery are all still keyed by it.
- **Hybrid key**: new. An age hybrid identity, `AGE-SECRET-KEY-PQ-1...`, which is a 32-byte seed.
  Its public key is the 1216-byte MLKEM768-X25519 key age writes as `age1pq1...`. An encapsulation
  to it is 1120 bytes. The construction is age's own (`mlkem768x25519` stanza, the X-Wing KEM in
  HPKE); RelayPony uses the AgePony cores for it and adds nothing.
- The seed is 32 fresh random bytes. It is **not** derived from the X25519 secret: that secret is
  what a quantum computer recovers from the public handle.
- **pqId**: a fingerprint binding a hybrid key to the handle it belongs to.

  ```
  pqId = b64u(SHA-256("relaypony/pqid/v1" || 0x00 || handle || 0x00 || pqPublicKey))     43 chars
  ```

A device creates its hybrid key on first launch of 5.0 and keeps it beside the X25519 identity.
Updating from 4.x changes nothing about the X25519 identity or any paired device.

## 3. The v2 pair key family

Two paired devices that have each encapsulated once to the other's hybrid key (section 4) hold two
32-byte shared secrets. With `lo` / `hi` the two handles sorted as strings:

```
pairSecret = HKDF(ss(lo to hi) || ss(hi to lo),
                  salt = lo || 0x00 || hi || 0x00 || pqIdLo || pqIdHi,
                  info = "relaypony/pair/pq/v1")

K5(info)   = HKDF(X25519(mySecret, peerPublic) || pairSecret,
                  salt = lo || 0x00 || hi,
                  info)
```

`ss(lo to hi)` is the secret the `lo` device encapsulated to the `hi` device's hybrid key. HKDF is
HKDF-SHA256 with a 32-byte output, as in v3. `K5` is hybrid: it holds if either X25519 or ML-KEM
holds. The `info` strings:

| info | Use |
|---|---|
| `relaypony/hello/v2` | HELLO sender tag (section 6) |
| `relaypony/signal/mac/v2` | Sealed signaling tag (section 6) |
| `relaypony/ponydirect/peerkey/v2` | PonyDirect handshake and stream MACs, relay stream |
| `relaypony/pq/confirm/v1` | Key message confirm tag (section 4) |

A key from one `info` is never used for another purpose. The v3 family `K(info)` is still used for
4.x peers, and to authenticate the key message itself.

## 4. The key message, RPG1

One message carries the hybrid keys and the two encapsulations, for new pairs, word-code pairs and
pairs made on 4.x alike.

```
body = "RPG1|" from "|" to "|" b64u(pqPublicKey of from) "|" b64u(ct) "|" atMs "|" confirm "|" state
tag  = HMAC(K("relaypony/pq/key/v1"), body)
msg  = age_seal(to, body "|" hex(tag))
```

- `ct` is the sender's encapsulation to the receiver's hybrid key, or empty when the sender does
  not know that key yet (an offer). A sender makes one encapsulation per peer key and re-sends the
  same one.
- `confirm` is empty until the sender holds `pairSecret`, then
  `hex(HMAC(K5("relaypony/pq/confirm/v1"), from "|" to))`.
- `state` is `1` when the sender has verified the receiver's confirm, else `0`.
- `atMs` is the sender's clock in ms, and never goes down from one message to the next for the same
  peer (a sender whose clock stepped back uses its last value plus one).
- `age_seal` is to the receiver's hybrid key once the sender has it, otherwise to the `age1` handle.
- The tag is under the v3 family. Authentication only has to hold at the moment of the exchange;
  what a later quantum computer threatens is confidentiality, and the encapsulations are
  post-quantum. A forged `RPG1` cannot yield a `K5` tag, because the forger cannot learn the secret
  the honest side encapsulated to the pinned hybrid key. The most a forger gets is a re-key.

### 4.1 Receiving

The receiver drops the message unless `to` is its own handle, `from` is pinned, the tag verifies,
the hybrid key is well formed, and `atMs` is later than the last one it accepted from `from`.
Then, in order:

1. A hybrid key different from the one on record means the peer was restored or reinstalled: the
   record is cleared and the exchange starts over with the new key.
2. With a `ct`: decapsulate it. A secret different from the one on record replaces it and clears
   "confirmed". Without a `ct` (an offer): the peer holds no encapsulation for this device, so any
   secret kept from an earlier one is discarded and "confirmed" is cleared.
3. If this device has no encapsulation for the peer's key yet, it makes one.
4. If it now holds both secrets and the message's `confirm` verifies, the peer is confirmed and the
   pair is post-quantum.
5. If the message's `state` is `0`, it answers with its own current message. A `state` of `1`
   needs no answer.

Starting from nothing this takes four messages: offer, key, key with confirm, key with confirm and
state 1. Both sides starting at once, a lost message, or one side losing its record all converge
the same way, because every message carries the sender's whole state.

### 4.2 Sending

A device sends its current message when it pins a device, at launch for each paired device that is
not post-quantum yet, and when such a device is discovered on the LAN (at most once a minute per
peer). Nothing is sent to a pair that is already post-quantum.

Delivery is the same two routes as the v3 pairing messages: the peer's inbox on its relay, and a
LAN `PAIR` frame (0x08) to a discovered peer that advertises `pr=1`. `RPG1` joins `RPQ1`, `RPA1`
and `RPU1` on the PAIR listener's allow-list, for the reason `RPU1` is there: only a paired device
can produce the tag. With local network only on, the LAN route is the only one.

A 4.x device opens the message, does not know the `RPG1` prefix and drops it. Nothing comes back,
and the pair stays on the v3 forms.

Sizes, measured: an `RPG1` with key, ct and confirm is about 3.4 KB of plaintext, 5.1 KB sealed and
6.7 KB as a relay blob. Both carriers cap at 16384.

## 5. Discovery

Unchanged. Discovery, the pairing QR (`RP2`), the pairing messages and word-code pairing are
exactly as in v3, and the hybrid key never appears in any of them; it only travels inside sealed
key messages. A device learns that a peer speaks v4 by getting an `RPG1` back from it. (Rev 1 of
this document planned a `pq=1` TXT key and a beacon flag as a hint. They were dropped: a key
message sent to a 4.x device is harmless, and the hint added a wire change for nothing.)

## 6. Using the pair secret

Each device sees a paired device in one of three states:

| State | Meaning |
|---|---|
| classic | It has never sent a hybrid key: a 4.x device. The v3 forms apply. |
| pending | It has sent a hybrid key, but this device does not yet hold both secrets or has not seen the peer's confirm. |
| ready | Both secrets are held and the peer's confirm has verified. The v4 forms apply. |

Between two devices that are ready with each other:

| | v3 | v4 |
|---|---|---|
| Manifest and files | age file to the `age1` handle | age file to the hybrid key only; scheme byte stays 0x01 |
| HELLO sender tag | `RPH1`, K(`relaypony/hello/v1`) | `RPH2`, same 44-byte tail, K5(`relaypony/hello/v2`) |
| Sealed signaling | `RPS2` to the handle, tag under K(`relaypony/signal/mac/v1`) | `RPS3` to the hybrid key, tag under K5(`relaypony/signal/mac/v2`) |
| PonyDirect key, relay stream | K(`relaypony/ponydirect/peerkey/v1`) | K5(`relaypony/ponydirect/peerkey/v2`) |
| Inbox and unpair notices | `RPI1`, `RPU1` to the handle | the same messages and tags, sealed to the hybrid key |

```
RPH2 tail = "RPH2" || u64be(timeMs) || HMAC(K5("relaypony/hello/v2"), "RPH2" || u64be(timeMs) || body)
RPS3      = the RPS2 line with prefix "RPS3", tagged HMAC(K5("relaypony/signal/mac/v2"), inner)
```

The inbox and unpair notices keep their v3 format and their tag under the v3 family. What changes
is who can read them: sealed to the hybrid key, a recording gives up neither the inbox id nor who
unpaired whom. Rev 1 planned `RPI2` and `RPU2` with K5 tags; forging one of these only ever
re-routes or removes a pairing, which the tag rule of section 4 already accepts, so the new formats
were dropped.

A device holds both of its identities, so it opens an age file sealed to either key.

### 6.1 Rules

Sending, by the state of the peer:

- **ready**: the v4 forms, always.
- **pending**: nothing is sent on the v3 forms. The sender pushes the key exchange along; a LAN
  send waits a few seconds for it, and otherwise the send fails with a message to try again.
- **classic**: the v3 forms, unless the user has turned on "require post-quantum", in which case
  the send fails with a message.

Receiving:

- An `RPH2` tail or an `RPS3` line verifies under K5 whenever this device holds both secrets,
  whether or not it has seen the peer's confirm yet. Without both secrets it is refused.
- An `RPH1` tail or an `RPS2` line is taken only from a classic peer, and not at all when the user
  requires post-quantum. From a pending or ready peer it is a downgrade and is refused. A refused
  LAN sender gets `REFUSE` with reason `pq`.
- The PonyDirect and relay stream key is K5 whenever this device holds both secrets for the peer,
  else K. A sender is only ever ready when its peer already holds both, so the two always agree.

"Require post-quantum" (Advanced, off by default) also refuses a changed hybrid key in section 4.1
step 1: the two devices then have to be paired again for a new key to be taken. With it off, a
changed key is accepted on the strength of the key message's tag, and the user is told.

## 7. Compatibility

| Case | Result |
|---|---|
| 5.0 with 4.x, any pairing or transfer | Works as 4.2 does, on the v3 forms. |
| A pair made on 4.x, both now on 5.0 | Becomes post-quantum by itself on first contact. No re-pairing. |
| Local network only | The key exchange runs over the LAN `PAIR` frame. |
| One side restored from an older backup | It re-keys by itself; until that finishes, sends between the two fail with a message. |
| 3.x | Not supported in 5.0. Section 7.1 lists what was removed. |
| A pair with no inbox on record (made on 3.x, or by the old 6-digit check) | Still transfers on the same network. Over the internet it fails with a message until the two pair again. |
| 5.0 on a 1.x self-hosted relay | Same-network pairing and transfers only. Internet transfers and word codes say the relay needs updating. |

Known limits: the pairing messages and the first `RPG1` offer are sealed to the X25519 handle, so a
recording opened later shows the names and inbox ids exchanged at pairing (rotating the inbox
afterwards replaces the id); a device stays on the v3 forms toward a peer for as long as that peer
stays on 4.x; and without "require post-quantum", who a device is talking to still rests on the
X25519 pair key at the moment a hybrid key is first taken or replaced.

### 7.1 What 5.0 removes

Protocol v3 kept four things alive for RelayPony 3 devices "through all of 4.x". 5.0 drops them,
along with the 6-digit nearby check that existed for the same devices. These rules replace the
matching parts of PROTOCOL_v3.md sections 3, 5.1, 5.3, 6, 6.1, 9.2 and 10.

- **Handle addressing.** A device polls its inbox with `mbox.poll` and nothing else. It never
  sends `poll` or `send` with an `age1` address. Signaling, inbox announcements, key messages and
  unpair notices go to the peer's inbox on the peer's relay, or are not sent over the relay at
  all. A send over the internet to a paired device with no inbox on record fails up front with a
  message that says to pair again.
- **Plaintext signaling.** No `RPS1` line is sent, and one that arrives is never read: only a
  sealed `RPS2` or `RPS3` from a pinned handle reaches the path. The "seen sealing" marker per
  peer is gone, since there is nothing left to downgrade to.
- **`RP1` codes.** The pair sheet shows `RP2` only. Scanning an `RP1` code pins nothing and tells
  the user the other device needs updating.
- **Untagged HELLO.** A HELLO whose handle is pinned must carry a tail that verifies (`RPH1` or
  `RPH2`, by the rules in section 6.1). With no tail it is refused like any other unverified
  sender, and the "has tagged before" marker per peer is gone. An unpinned sender is still taken
  only when "Accept from unpaired nearby devices" is on.
- **The 6-digit nearby check.** Pinning a discovered device by comparing a code derived from the
  two handles is removed. Pairs made that way stay pinned.

A relay is usable when its `info` answer lists `mbox`. A relay that answers `info` with an error
is a 1.x relay: the device stops polling it and refuses internet sends with a message. No answer
at all is not a verdict; the device keeps polling its inbox and asks again at the next send.

RelayPony-Relay 2.1 stops accepting `age1` addresses in `send` and `poll`. It is deployed after
the 5.0 apps are out, and no 5.0 client depends on it.

## 8. Identity backup, format 2

The backup envelope (an age scrypt file, as before) gains one optional field, `pqIdentity`, the
`AGE-SECRET-KEY-PQ-1...` string, and `version` becomes 2. Readers ignore fields they do not know:

- A format 1 backup imports on 5.0. The device keeps the hybrid key it already has.
- A format 2 backup imports on 4.x as the classical identity it contains.
- A `pqIdentity` that does not parse is dropped and the rest of the backup still imports.

The addresses-only export is unchanged and stays at version 1.

Both exports are written at scrypt work factor 16 (64 MiB), on every platform. Through 4.x they
used age's default of 18, which needs 256 MiB: the whole heap of an Android app, so exporting ran
out of memory on phones. Readers accept the factor the file names. Android asks for a large heap
so that a factor 18 backup from 4.x can still be opened where the device allows it.

## 9. Test vectors

`docs/vectors/pq_vectors.json` fixes every value in sections 2 and 3 from these inputs: the X25519
scalars and handles of the PeerKey vector (scalarA = 0x01..0x20, scalarB = 0x20..0x01), hybrid
seeds 0xA0..0xBF (A) and 0xC0..0xDF (B), and encapsulation randomness 0x40..0x7F (A to B) and
0x80..0xBF (B to A). It holds both public keys and pqIds, both ciphertexts and shared secrets,
`pairSecret`, four `K5` keys, an `RPH2` tag, a confirm tag, and two age files sealed to B.
`docs/vectors/pq_from_swift.json` holds an encapsulation and an age file produced by the Swift core
for A. The Kotlin `PqVectorsTests` and the Swift suite assert both files.

`tools/pq_relay_probe.sh` checks a relay's blob cap: 7000, 12000 and 16384 characters must come
back intact and 16388 must be refused.
