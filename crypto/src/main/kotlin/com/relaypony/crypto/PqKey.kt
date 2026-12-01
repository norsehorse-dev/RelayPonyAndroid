package com.relaypony.crypto

import com.agepony.core.bech32.Bech32
import com.agepony.core.crypto.HKDF
import com.agepony.core.crypto.HpkeMlkem768X25519
import com.agepony.core.crypto.MLKEM768
import com.agepony.core.crypto.X25519Crypto
import com.agepony.core.recipients.HybridIdentity
import java.security.MessageDigest

/**
 * This device's post-quantum identity (5.0, PROTOCOL_v4.md section 2): an age hybrid
 * MLKEM768-X25519 key, `AGE-SECRET-KEY-PQ-1...`, built from a 32-byte random seed.
 *
 * It sits beside the X25519 identity and never replaces it. The `age1` handle stays the device's
 * address; this key is what files and sealed messages are encrypted to once a pair has exchanged
 * hybrid keys. The seed is independent of the X25519 secret on purpose: that secret is what a
 * quantum computer recovers from the public handle.
 */
class PqIdentity private constructor(internal val hybrid: HybridIdentity) {

    /** The 1216-byte hybrid public key. */
    val publicKey: ByteArray get() = hybrid.publicKey

    /** The raw KEM key behind the same seed, for [PqPair.decap]. */
    internal val kemKey: HpkeMlkem768X25519.PrivateKey by lazy { HpkeMlkem768X25519.PrivateKey(hybrid.seed) }

    /** The `AGE-SECRET-KEY-PQ-1...` string, for secure persistence and backups. */
    fun secretString(): String = hybrid.toBech32()

    companion object {
        const val PUBLIC_KEY_BYTES = 1216

        fun generate(): PqIdentity = PqIdentity(HybridIdentity.generate())

        /** Parse an `AGE-SECRET-KEY-PQ-1...` string. Throws IllegalArgumentException if it isn't one. */
        fun fromString(secret: String): PqIdentity = PqIdentity(HybridIdentity(secret.trim()))

        /** From a raw 32-byte seed (tests and vectors). */
        fun fromSeed(seed: ByteArray): PqIdentity = PqIdentity(HybridIdentity(seed))
    }
}

/**
 * Protocol v4 key derivations (PROTOCOL_v4.md sections 2 and 3). Byte parity with iOS is fixed by
 * docs/vectors/pq_vectors.json, which both platforms' tests assert.
 */
object PqPair {
    const val PQID_LABEL = "relaypony/pqid/v1"
    const val PAIR_SECRET_INFO = "relaypony/pair/pq/v1"

    const val HELLO_INFO = "relaypony/hello/v2"
    const val SIGNAL_MAC_INFO = "relaypony/signal/mac/v2"
    const val PEERKEY_INFO = "relaypony/ponydirect/peerkey/v2"
    const val CONFIRM_INFO = "relaypony/pq/confirm/v1"

    /** v3-family info for the key message tag (section 4): `K("relaypony/pq/key/v1")`, X25519 only. */
    const val KEY_MSG_INFO = "relaypony/pq/key/v1"

    /** Size of one encapsulation to a hybrid key. */
    const val CT_BYTES = 1120

    /** True if [pqPublicKey] is a well-formed hybrid public key (size, and FIPS 203's key check). */
    fun isValidPublicKey(pqPublicKey: ByteArray): Boolean =
        pqPublicKey.size == PqIdentity.PUBLIC_KEY_BYTES &&
            MLKEM768.isValidEncapsulationKey(pqPublicKey.copyOfRange(0, MLKEM768.ENCAPS_KEY_SIZE))

    /** Encapsulate to a peer's hybrid public key. Returns (shared secret 32 bytes, ciphertext 1120 bytes). */
    fun encap(peerPqPublicKey: ByteArray): Pair<ByteArray, ByteArray> {
        require(isValidPublicKey(peerPqPublicKey)) { "not a hybrid public key" }
        return HpkeMlkem768X25519.encap(peerPqPublicKey)
    }

    /** Open an encapsulation made to [identity]'s public key. Returns the 32-byte shared secret. */
    fun decap(identity: PqIdentity, ct: ByteArray): ByteArray {
        require(ct.size == CT_BYTES) { "encapsulation must be $CT_BYTES bytes, got ${ct.size}" }
        return HpkeMlkem768X25519.decap(identity.kemKey, ct)
    }

    private val ZERO = byteArrayOf(0)
    private fun utf8(s: String) = s.toByteArray(Charsets.UTF_8)

    /**
     * A short fingerprint that binds a hybrid public key to the handle it belongs to:
     *
     *   pqId = b64u(SHA-256("relaypony/pqid/v1" || 0x00 || handle || 0x00 || pqPublicKey))
     *
     * 43 characters.
     */
    fun pqId(handle: String, pqPublicKey: ByteArray): String {
        require(pqPublicKey.size == PqIdentity.PUBLIC_KEY_BYTES) { "hybrid public key must be ${PqIdentity.PUBLIC_KEY_BYTES} bytes" }
        val md = MessageDigest.getInstance("SHA-256")
        md.update(utf8(PQID_LABEL)); md.update(ZERO); md.update(utf8(handle)); md.update(ZERO); md.update(pqPublicKey)
        return b64u(md.digest())
    }

    /**
     * The post-quantum secret two paired devices share, from one encapsulation in each direction:
     *
     *   pairSecret = HKDF(ss(lo to hi) || ss(hi to lo),
     *                     salt = lo || 0x00 || hi || 0x00 || pqIdLo || pqIdHi,
     *                     info = "relaypony/pair/pq/v1")
     *
     * `lo` / `hi` are the two age1 handles sorted as strings. Each `ss` argument is named for the
     * device that encapsulated it.
     */
    fun pairSecret(
        handleA: String, pqIdA: String, ssFromA: ByteArray,
        handleB: String, pqIdB: String, ssFromB: ByteArray,
    ): ByteArray {
        require(handleA != handleB) { "a device does not pair with itself" }
        require(ssFromA.size == 32 && ssFromB.size == 32) { "shared secrets must be 32 bytes" }
        val aIsLo = handleA < handleB
        val lo = if (aIsLo) handleA else handleB
        val hi = if (aIsLo) handleB else handleA
        val pqIdLo = if (aIsLo) pqIdA else pqIdB
        val pqIdHi = if (aIsLo) pqIdB else pqIdA
        val ssLoToHi = if (aIsLo) ssFromA else ssFromB
        val ssHiToLo = if (aIsLo) ssFromB else ssFromA
        return HKDF.derive(
            ssLoToHi + ssHiToLo,
            utf8(lo) + ZERO + utf8(hi) + ZERO + utf8(pqIdLo) + utf8(pqIdHi),
            utf8(PAIR_SECRET_INFO),
            32,
        )
    }

    /**
     * The v2 pair key family. Hybrid: it holds if either X25519 or ML-KEM holds.
     *
     *   K5(info) = HKDF(X25519(mySecret, peerPublic) || pairSecret, salt = lo || 0x00 || hi, info)
     *
     * A key from one `info` is never used for another purpose.
     */
    fun k5(myScalar: ByteArray, myHandle: String, peerHandle: String, pairSecret: ByteArray, info: String): ByteArray {
        require(myScalar.size == 32) { "X25519 scalar must be 32 bytes, got ${myScalar.size}" }
        require(pairSecret.size == 32) { "pair secret must be 32 bytes, got ${pairSecret.size}" }
        val (hrp, peerPublic) = Bech32.decode(peerHandle)
        require(hrp == "age" && peerPublic.size == 32) { "peer handle is not an age1 public key" }
        val shared = X25519Crypto.keyExchange(myScalar, peerPublic)
        require(!shared.all { it == 0.toByte() }) { "zero shared secret (low-order point)" }
        val lo = minOf(myHandle, peerHandle)
        val hi = maxOf(myHandle, peerHandle)
        return HKDF.derive(shared + pairSecret, utf8(lo) + ZERO + utf8(hi), utf8(info), 32)
    }

    private const val B64U = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /** base64url without padding (RFC 4648 section 5). */
    internal fun b64u(data: ByteArray): String {
        val sb = StringBuilder((data.size * 4 + 2) / 3)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xff
            val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xff else 0
            val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xff else 0
            sb.append(B64U[b0 ushr 2])
            sb.append(B64U[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (i + 1 < data.size) sb.append(B64U[((b1 and 0x0f) shl 2) or (b2 ushr 6)])
            if (i + 2 < data.size) sb.append(B64U[b2 and 0x3f])
            i += 3
        }
        return sb.toString()
    }
}
