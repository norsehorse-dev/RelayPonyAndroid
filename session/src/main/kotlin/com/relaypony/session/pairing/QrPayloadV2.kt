package com.relaypony.session.pairing

import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom

/**
 * Pairing QR v2 (PROTOCOL_v3.md section 3):
 *
 *   RP2|<scheme 2-hex>|<handle>|<form(name)>|<b64u(pairNonce)>|<inboxId>|<form(relay)>
 *
 * Adds a fresh single-use pairing nonce (so a screenshot of an old QR can't complete a pairing),
 * this device's private relay inbox, and its relay when it isn't the default. The older `RP1`
 * code is gone in 5.0: it is neither shown nor accepted ([ScannedQr]).
 */
data class QrPayloadV2(
    val schemeId: Byte,
    val recipientHandle: String,
    val deviceName: String,
    val pairNonce: ByteArray,
    val inboxId: String,
    /** Normalized relay base URL, empty for the default relay. */
    val relay: String = "",
) {
    fun encode(): String {
        require(recipientHandle.startsWith("age1")) { "bad handle" }
        require(pairNonce.size == NONCE_BYTES) { "pair nonce must be $NONCE_BYTES bytes" }
        require(InboxIds.isValid(inboxId)) { "bad inbox id" }
        return listOf(
            MAGIC,
            "%02x".format(schemeId.toInt() and 0xff),
            recipientHandle,
            URLEncoder.encode(deviceName, "UTF-8"),
            B64u.encode(pairNonce),
            inboxId,
            URLEncoder.encode(relay, "UTF-8"),
        ).joinToString("|")
    }

    override fun equals(other: Any?): Boolean = other is QrPayloadV2 &&
        schemeId == other.schemeId && recipientHandle == other.recipientHandle &&
        deviceName == other.deviceName && pairNonce.contentEquals(other.pairNonce) &&
        inboxId == other.inboxId && relay == other.relay

    override fun hashCode(): Int = recipientHandle.hashCode() * 31 + pairNonce.contentHashCode()

    companion object {
        const val MAGIC = "RP2"
        const val NONCE_BYTES = 16

        fun newNonce(rng: SecureRandom = SecureRandom()): ByteArray = ByteArray(NONCE_BYTES).also { rng.nextBytes(it) }

        fun decode(text: String): QrPayloadV2 {
            val p = text.split("|")
            require(p.size == 7) { "malformed pairing payload (expected 7 fields)" }
            require(p[0] == MAGIC) { "not a v2 pairing payload" }
            val scheme = (p[1].toIntOrNull(16) ?: throw IllegalArgumentException("bad scheme field")).toByte()
            require(p[2].startsWith("age1") && p[2].length in 20..200) { "bad handle" }
            val nonce = B64u.decode(p[4])
            require(nonce.size == NONCE_BYTES) { "bad pair nonce" }
            require(InboxIds.isValid(p[5])) { "bad inbox id" }
            return QrPayloadV2(scheme, p[2], URLDecoder.decode(p[3], "UTF-8"), nonce, p[5], URLDecoder.decode(p[6], "UTF-8"))
        }
    }
}

/**
 * A scanned code was an `RP1` code, the one-way pairing code RelayPony 3 showed. 5.0 no longer
 * pairs with it (PROTOCOL_v4.md section 7); the other device needs updating.
 */
class OldPairingCodeException : IllegalArgumentException("RP1 pairing codes are no longer accepted")

object ScannedQr {
    private const val OLD_MAGIC = "RP1|"

    /** Decodes an `RP2` code. Throws [OldPairingCodeException] for `RP1`, IllegalArgumentException for anything else. */
    fun decode(text: String): QrPayloadV2 {
        val t = text.trim()
        if (t.startsWith(OLD_MAGIC) && t.split("|").size == 4) throw OldPairingCodeException()
        return QrPayloadV2.decode(t)
    }
}

/** Private relay inbox ids: 32 random bytes, base64url without padding (43 characters). */
object InboxIds {
    const val BYTES = 32
    private val PATTERN = Regex("^[A-Za-z0-9_-]{43}$")

    fun generate(rng: SecureRandom = SecureRandom()): String = B64u.encode(ByteArray(BYTES).also { rng.nextBytes(it) })

    fun isValid(id: String): Boolean = PATTERN.matches(id) && runCatching { B64u.decode(id).size == BYTES }.getOrDefault(false)
}
