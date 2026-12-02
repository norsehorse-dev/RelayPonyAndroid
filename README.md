# RelayPony

Encrypted device-to-device file transfer for Android. Pair two devices once, then send photos, videos, documents, folders and text between them. Nearby devices connect directly over Wi-Fi; devices on different networks connect over the internet, directly when they can and through a relay that only sees ciphertext when they can't. No account, no cloud storage, and everything is end-to-end encrypted with [age](https://age-encryption.org).

It is free and open source, with no ads and no tracking. RelayPony for iPhone and RelayPony Desktop speak the same protocol.

Website: https://relaypony.app

## How it works

1. **Pair once.** One device shows a QR code and the other scans it, or one shows a short word code (like `47-lantern-orbit-maple`) and the other types it in. Both devices confirm, and each pins the other's key. Pairing works both ways at once.
2. **Send.** Pick Files, Photos, Folder or Text on Home, then tap a paired device. RelayPony picks the route: nearby and direct on the same Wi-Fi, otherwise over the internet.
3. **Receive.** Receiving is automatic while the app is open. Only paired devices can send to you; anyone else is turned away and listed under Received, so you can pair with them if you want to. Advanced settings can allow unpaired nearby devices.

## Features

- **End-to-end encryption** with age. The relay never sees file contents or names.
- **Post-quantum pairing.** Every device has a hybrid ML-KEM-768 and X25519 key next to its age key. Two paired devices on RelayPony 5 exchange those keys by themselves, with no re-pairing. After that, files are encrypted to the hybrid key, and the keys behind the HELLO tag, the signaling and the internet streams all depend on it. Advanced has a "Require post-quantum" switch for people who want nothing less.
- **QR code and word-code pairing.** Word codes use a PAKE (SPAKE2, in the shared Rust core [RelayPonyPake](https://github.com/norsehorse-dev/RelayPonyPake)) so a short code is safe to read aloud.
- **Paired-only receive.** Every send starts with a HELLO tagged with a key only the two paired devices can derive, so another device can't send while claiming to be one you paired with.
- **Over the internet** through [PonyDirect](https://github.com/norsehorse-dev/PonyDirect-Kotlin): a direct connection when the networks allow it, a relay fallback when they don't. The relay is [self-hostable](https://github.com/norsehorse-dev/RelayPony-Relay).
- **Folders** travel as a zip and are extracted by a strict extractor that refuses unsafe paths, links and oversized archives (tested against a shared corpus of malicious archives).
- **Text and links** arrive as small text files with Copy, plus Open for a single link.
- **Group send** to several paired devices at once, with per-device status.
- **Unpair** from Settings; the other device is told and forgets this one too.
- **Local network only**, a switch in Settings that stops every relay and internet connection.
- **Wi-Fi Direct** and **send by address** in Advanced, for networks where devices can't find each other.
- **Identity backup** and address book export, protected by a passphrase.
- **Google TV / Android TV** support.
- **Seven languages**: English, हिन्दी, Español, Deutsch, Français, 日本語, Português (BR), switchable in the app.

The wire protocol is specified in [`docs/PROTOCOL_v3.md`](docs/PROTOCOL_v3.md) and [`docs/PROTOCOL_v4.md`](docs/PROTOCOL_v4.md), which covers what 5.0 adds and removes. Cross-platform test vectors are in `docs/vectors/`.

## Compatibility

- **RelayPony 4.x** devices pair and transfer with 5.0 as before, on the 4.x encryption. The pairing turns post-quantum once both sides are on 5.
- **RelayPony 3** is no longer supported. Its pairing codes are refused and its devices can't send to a 5.0 device. Update both sides.
- **Self-hosted relays** need RelayPony-Relay 2.0 or newer. On a 1.x relay, 5.0 still pairs and transfers on the same network, and says so when an internet transfer is tried.
- A pairing made on RelayPony 3 that was never used over the internet on 4.x has no relay inbox on record. It keeps working on the same network. To send over the internet, pair the two devices again.

What post-quantum covers and what it doesn't is spelled out in section 7 of the v4 document. The pairing step itself still rests on X25519, so the names and inbox ids exchanged at pairing are not protected against a future quantum computer. File contents and names sent over a post-quantum pairing are.

## Project layout

- **`app`**: the Jetpack Compose UI and Android integration (storage, sharing, permissions, QR, discovery).
- **`session`**: sessions and transfers, pairing, the receive gate, signed HELLO, safe zip extraction and folder zipping.
- **`transport`**: discovery and the length-framed wire protocol.
- **`crypto`**: a thin provider over the age implementation.
- **`pake`**: Kotlin bindings for RelayPonyPake's word-code pairing, built from Rust.

Submodules: [AgePonyAndroid](https://github.com/norsehorse-dev/AgePonyAndroid) (age), [PonyDirect-Kotlin](https://github.com/norsehorse-dev/PonyDirect-Kotlin) (internet transport) and [RelayPonyPake](https://github.com/norsehorse-dev/RelayPonyPake) (PAKE core).

## Building

Requirements: JDK 17, the Android SDK (compileSdk 36) and the NDK named by `ndkVersion` in `gradle.properties`, plus rustup and `cargo-ndk` (`cargo install cargo-ndk@4.1.2 --locked`) for the native PAKE library. The Rust toolchain is pinned by RelayPonyPake's `rust-toolchain.toml`.

Clone with submodules:

```
git clone --recursive https://github.com/norsehorse-dev/RelayPonyAndroid.git
```

Then build:

```
./gradlew :app:assembleDebug
```

The `:pake` module runs `scripts/build-pake.sh` during the build to cross-compile the Rust library and generate its bindings. The build always uses the pinned submodules. To develop against sibling checkouts instead, pass `-Prelaypony.useSiblings=true`; a warning says so, and the pins must be bumped before tagging (`tools/check_submodules.sh` checks this).

Release APKs are built on Linux in the container described in [`docker/README.md`](docker/README.md), so they can match F-Droid's build byte for byte. `tools/verify_repro.sh` compares two builds.

## Privacy

No accounts, no analytics, no telemetry. File contents are encrypted end to end. Over the internet, the relay passes encrypted data and pairing messages along and holds them only until they are delivered. Permissions (camera, nearby devices, storage) are requested only when the feature that needs them is used.

## Localization

Each language is a single `app/src/main/res/values-<locale>/strings.xml` file. The translations have not all been reviewed by native speakers, so corrections are very welcome.

## Contributing

Issues and pull requests are welcome. See `CONTRIBUTING.md`.

## License

Apache License 2.0. See `LICENSE`. Copyright 2026 NorseHorse.
