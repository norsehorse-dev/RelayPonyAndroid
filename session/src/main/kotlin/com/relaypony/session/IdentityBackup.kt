package com.relaypony.session

import com.agepony.core.Age
import com.agepony.core.recipients.ScryptIdentity
import com.agepony.core.recipients.ScryptRecipient
import com.relaypony.crypto.PqIdentity
import com.relaypony.session.pairing.InboxIds
import com.relaypony.session.pairing.PeerRoute
import com.relaypony.session.pairing.PinnedDevice
import com.relaypony.session.pairing.PqPeer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * D5 — identity export / import, shared by every Kotlin RelayPony. The Android app and the desktop
 * app compile this same object, so a backup written on one imports byte-for-byte on the other; the
 * iOS build mirrors the format (same age scrypt wrapping, same JSON envelope).
 *
 * A backup bundles this device's age keypair plus its paired-devices list into a single
 * passphrase-protected file. Because the age HANDLE travels with the secret key, peers who already
 * pinned you stay valid on the new device.
 *
 * The wrapping is age's own scrypt (passphrase) recipient — the same primitive `age -p` uses — so a
 * `.age` backup is a real, spec-compliant age file. This talks to the age core directly rather than
 * through RelayPony's [com.relaypony.crypto.CryptoProvider] seam on purpose: that seam models
 * channel trust (X25519 recipients pinned out-of-band) and deliberately has no passphrase mode.
 * Backups are a local, at-rest concern.
 *
 * Format 2 (5.0) adds this device's post-quantum identity (PROTOCOL_v4.md section 8). Every field
 * added since format 1 is optional, and readers ignore fields they don't know, so a format 1
 * backup imports here and a format 2 backup imports on 4.x as the classical identity it contains.
 */
object IdentityBackup {

    const val FORMAT_VERSION = 2

    /**
     * The scrypt work factor backups are written with (5.0). scrypt needs 128 * 2^factor * 8
     * bytes: 64 MiB at 16. Through 4.x this was age's default of 18, which is 256 MiB, the whole
     * heap of an Android app, so exporting ran out of memory on phones. Reading accepts whatever
     * factor the file names, so 4.x backups still import where there is memory for them.
     */
    const val SCRYPT_WORK_FACTOR = 16

    /** The addresses-only export has not changed since 4.0 and stays at 1. */
    const val ADDRESS_FORMAT_VERSION = 1

    @Serializable
    private data class Envelope(
        val version: Int = FORMAT_VERSION,
        val identity: String,               // AGE-SECRET-KEY-1…
        val devices: List<Dev>,
        // 4.0: this device's private relay inbox, so a restore keeps the inbox paired devices
        // already post to. Optional; older backups and older readers ignore it.
        val inboxId: String? = null,
        // 5.0: this device's post-quantum identity, AGE-SECRET-KEY-PQ-1… Optional, as above.
        val pqIdentity: String? = null,
    )

    @Serializable
    private data class Dev(
        val handle: String,
        val name: String,
        val pinnedAtEpochMs: Long,
        // 4.0: where to reach this paired device on the relay. Optional, as above.
        val inboxId: String? = null,
        val relay: String? = null,
        // 5.0: this pair's post-quantum key exchange state (a PqPeer line). Optional, as above.
        val pq: String? = null,
    )

    /** The decoded contents of a backup, ready for a controller to apply. */
    data class Imported(
        val identitySecret: String,
        val devices: List<PinnedDevice>,
        val inboxId: String? = null,
        val routes: Map<String, PeerRoute> = emptyMap(),
        /** 5.0: the post-quantum identity, or null when the backup has none or it doesn't parse. */
        val pqIdentitySecret: String? = null,
        /** 5.0: each paired device's post-quantum state, as [com.relaypony.session.pairing.PqPeer] lines. */
        val pqPeers: Map<String, String> = emptyMap(),
    )

    private fun routesOf(devs: List<Dev>): Map<String, PeerRoute> =
        devs.mapNotNull { d -> d.inboxId?.takeIf { InboxIds.isValid(it) }?.let { d.handle to PeerRoute(it, d.relay ?: "") } }.toMap()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val envelopeSerializer = Envelope.serializer()

    @Serializable
    private data class AddressEnvelope(
        val version: Int = ADDRESS_FORMAT_VERSION,
        val kind: String = "addresses",
        val devices: List<Dev>,
    )
    private val addressSerializer = AddressEnvelope.serializer()

    /** Export ONLY the address book (paired devices), scrypt-encrypted. No identity secret, so it
     *  merges elsewhere without touching that device's identity. */
    fun exportAddresses(passphrase: String, devices: List<PinnedDevice>, out: OutputStream) {
        val env = AddressEnvelope(devices = devices.map { Dev(it.recipientHandle, it.name, it.pinnedAtEpochMs) })
        val plain = json.encodeToString(addressSerializer, env).toByteArray(Charsets.UTF_8)
        Age.encryptStream(ByteArrayInputStream(plain), listOf(ScryptRecipient(passphrase, SCRYPT_WORK_FACTOR)), out)
    }

    /** Decrypt an addresses backup and return its devices to MERGE. Also accepts a full identity
     *  backup, extracting just its devices (the identity secret is ignored). */
    fun importAddresses(passphrase: String, input: InputStream): List<PinnedDevice> {
        val plain = ByteArrayOutputStream()
        try {
            Age.decryptStream(input, listOf(ScryptIdentity(passphrase)), plain)
        } catch (_: Age.NoMatchingIdentityException) {
            throw IllegalArgumentException("wrong passphrase, or not a RelayPony backup")
        }
        val text = String(plain.toByteArray(), Charsets.UTF_8)
        runCatching { json.decodeFromString(addressSerializer, text) }.getOrNull()
            ?.let { return it.devices.map { d -> PinnedDevice(d.handle, d.name, d.pinnedAtEpochMs) } }
        runCatching { json.decodeFromString(envelopeSerializer, text) }.getOrNull()
            ?.let { return it.devices.map { d -> PinnedDevice(d.handle, d.name, d.pinnedAtEpochMs) } }
        throw IllegalArgumentException("backup is unreadable")
    }

    /** Serialize {identity, devices} to JSON and scrypt-encrypt it to [passphrase], streamed to [out]. */
    fun export(
        passphrase: String,
        identitySecret: String,
        devices: List<PinnedDevice>,
        out: OutputStream,
        inboxId: String? = null,
        routes: Map<String, PeerRoute> = emptyMap(),
        pqIdentitySecret: String? = null,
        pqPeers: Map<String, String> = emptyMap(),
    ) {
        val envelope = Envelope(
            identity = identitySecret,
            devices = devices.map {
                val r = routes[it.recipientHandle]
                Dev(it.recipientHandle, it.name, it.pinnedAtEpochMs, r?.inboxId, r?.relay, pqPeers[it.recipientHandle])
            },
            inboxId = inboxId,
            pqIdentity = pqIdentitySecret,
        )
        val plain = json.encodeToString(envelopeSerializer, envelope).toByteArray(Charsets.UTF_8)
        Age.encryptStream(ByteArrayInputStream(plain), listOf(ScryptRecipient(passphrase, SCRYPT_WORK_FACTOR)), out)
    }

    /** Decrypt an age scrypt file from [input] with [passphrase] and parse the envelope.
     *  Throws [IllegalArgumentException] on a wrong passphrase or a file that isn't a backup. */
    fun import(passphrase: String, input: InputStream): Imported {
        val plain = ByteArrayOutputStream()
        try {
            Age.decryptStream(input, listOf(ScryptIdentity(passphrase)), plain)
        } catch (_: Age.NoMatchingIdentityException) {
            throw IllegalArgumentException("wrong passphrase, or not a RelayPony backup")
        }
        val envelope = try {
            json.decodeFromString(envelopeSerializer, String(plain.toByteArray(), Charsets.UTF_8))
        } catch (e: Exception) {
            throw IllegalArgumentException("backup is unreadable (${e.message ?: "bad format"})")
        }
        return Imported(
            envelope.identity,
            envelope.devices.map { PinnedDevice(it.handle, it.name, it.pinnedAtEpochMs) },
            envelope.inboxId?.takeIf { InboxIds.isValid(it) },
            routesOf(envelope.devices),
            envelope.pqIdentity?.trim()?.takeIf { runCatching { PqIdentity.fromString(it) }.isSuccess },
            envelope.devices.mapNotNull { d ->
                d.pq?.takeIf { runCatching { PqPeer.decode(it) }.isSuccess }?.let { d.handle to it }
            }.toMap(),
        )
    }
}
