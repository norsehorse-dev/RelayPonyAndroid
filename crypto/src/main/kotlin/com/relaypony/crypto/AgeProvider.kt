package com.relaypony.crypto

import com.agepony.core.Age
import com.agepony.core.recipients.AgeRecipient
import com.agepony.core.recipients.HybridIdentity
import com.agepony.core.recipients.HybridRecipient
import com.agepony.core.recipients.X25519Identity
import com.agepony.core.recipients.X25519Recipient
import java.io.InputStream
import java.io.OutputStream

/**
 * age implementation of [CryptoProvider] (scheme 0x01), wrapping AgePony's streaming API.
 *
 * Trust model: channel trust. A recipient is an age X25519 public key (`age1...`), normally
 * obtained out-of-band via the QR pairing scan. age carries no signatures, so [signAs] is
 * ignored and [decryptStream] always returns null.
 *
 * The recipient/identity handles below are AgeProvider-specific implementations of the opaque
 * [Recipient] / [Identity] seam types; the provider downcasts to them and rejects foreign types,
 * which is how the cipher-agnostic transport stays unaware of any particular scheme.
 */
class AgeProvider : CryptoProvider {

    override val schemeId: Byte = SCHEME_AGE

    /**
     * Decode a recipient from a scanned QR payload. In Phase 1 the payload is simply the UTF-8
     * `age1...` recipient string. The richer QR envelope (scheme byte + connection info + version)
     * is layered on in Phase 4 pairing; this method will then decode the recipient field of it.
     */
    override fun recipientFromQr(payload: ByteArray): Recipient =
        AgeRecipientHandle(X25519Recipient(payload.toString(Charsets.UTF_8).trim()))

    override fun encryptStream(
        to: List<Recipient>,
        source: InputStream,
        sink: OutputStream,
        signAs: Identity?,
    ) {
        require(to.isNotEmpty()) { "must have at least one recipient" }
        val recipients = to.map { it.asAge().recipient }
        Age.encryptStream(source, recipients, sink)
    }

    override fun decryptStream(
        identity: Identity,
        source: InputStream,
        sink: OutputStream,
    ): VerifiedSender? {
        // 5.0: an identity that carries the device's hybrid key opens files sealed to either key.
        val handle = identity.asAge()
        Age.decryptStream(source, listOfNotNull(handle.identity, handle.pq), sink)
        return null   // age has no signatures
    }

    // --- Helpers for producing identities/recipients (used by pairing in Phase 4 and by tests) ---

    /** Create a fresh local identity. */
    fun generateIdentity(): Identity = AgeIdentityHandle(X25519Identity.generate())

    /** Load an identity from its `AGE-SECRET-KEY-1...` string. */
    fun identityFromString(secret: String): Identity =
        AgeIdentityHandle(X25519Identity(secret.trim()))

    /** Parse a recipient from its `age1...` string. */
    fun recipientFromString(age1: String): Recipient =
        AgeRecipientHandle(X25519Recipient(age1.trim()))

    /** The public recipient corresponding to a local identity (what a device advertises in its QR). */
    fun recipientOf(identity: Identity): Recipient =
        AgeRecipientHandle(X25519Recipient(identity.asAge().publicKey))

    /** Encode a recipient as the QR payload bytes (inverse of [recipientFromQr] in Phase 1).
     *  Only an age1 (X25519) recipient has a handle; a hybrid recipient is rejected. */
    fun recipientToQr(recipient: Recipient): ByteArray {
        val x25519 = recipient.asAge().recipient as? X25519Recipient
            ?: throw IllegalArgumentException("only an age1 recipient has a handle")
        return x25519.toBech32().toByteArray(Charsets.UTF_8)
    }

    // --- 5.0: the post-quantum key (PROTOCOL_v4.md section 2) ---

    /**
     * [identity] with this device's hybrid key attached, so [decryptStream] opens files sealed to
     * the age1 handle and files sealed to the hybrid key alike. Everything else about the identity
     * (its handle, its scalar, its secret string) is unchanged.
     */
    fun withPq(identity: Identity, pq: PqIdentity): Identity =
        AgeIdentityHandle(identity.asAge().identity, pq.hybrid)

    /** A recipient for a peer's 1216-byte hybrid public key. A file sealed to it is post-quantum. */
    override fun pqRecipient(pqPublicKey: ByteArray): Recipient {
        require(PqPair.isValidPublicKey(pqPublicKey)) { "not a hybrid public key" }
        return AgeRecipientHandle(HybridRecipient(pqPublicKey))
    }

    /** Serialize a local identity to its AGE-SECRET-KEY string, for secure persistence. */
    fun identityToString(identity: Identity): String =
        identity.asAge().identity.toBech32()

    /** This device's raw 32-byte X25519 scalar, for PonyDirect per-peer key derivation. */
    fun scalarOf(identity: Identity): ByteArray =
        identity.asAge().identity.privateKey

    private fun Recipient.asAge(): AgeRecipientHandle =
        this as? AgeRecipientHandle
            ?: throw IllegalArgumentException("AgeProvider requires age recipients; got ${this::class.java.name}")

    private fun Identity.asAge(): AgeIdentityHandle =
        this as? AgeIdentityHandle
            ?: throw IllegalArgumentException("AgeProvider requires age identities; got ${this::class.java.name}")

    companion object {
        const val SCHEME_AGE: Byte = 0x01
    }
}

/** age recipient handle: wraps an AgePony recipient, X25519 or (5.0) hybrid. */
class AgeRecipientHandle internal constructor(internal val recipient: AgeRecipient) : Recipient

/** age identity handle: wraps an AgePony [X25519Identity], and (5.0) the device's hybrid identity. */
class AgeIdentityHandle internal constructor(
    internal val identity: X25519Identity,
    internal val pq: HybridIdentity? = null,
) : Identity {
    internal val publicKey: ByteArray get() = identity.publicKey
}
