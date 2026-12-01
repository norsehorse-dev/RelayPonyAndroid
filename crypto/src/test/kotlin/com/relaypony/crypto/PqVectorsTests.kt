package com.relaypony.crypto

import com.agepony.core.Age
import com.agepony.core.crypto.HpkeMlkem768X25519
import com.agepony.core.recipients.HybridIdentity
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Protocol v4 vectors (PROTOCOL_v4.md section 9). docs/vectors/pq_vectors.json was produced by the
 * 5.0 spike on Android and reproduced value for value by the Swift suite; pq_from_swift.json went
 * the other way. Both files are fixed now, and this test and the Swift PqVectorsTests assert them.
 */
class PqVectorsTests {

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun unb64(s: String) = Base64.getDecoder().decode(s)
    private fun utf8(s: String) = s.toByteArray(Charsets.UTF_8)

    private fun vectorsDir(): File {
        val start = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = start
        while (dir != null) {
            val candidate = File(dir, "docs/vectors")
            if (candidate.isDirectory) return candidate
            dir = dir.parentFile
        }
        error("docs/vectors not found above $start")
    }

    /** Flat JSON object of string values. Foundation's writer escapes "/" as "\/"; nothing else is escaped. */
    private fun readJson(name: String): Map<String, String> =
        Regex("\"([A-Za-z0-9_]+)\"\\s*:\\s*\"([^\"]*)\"").findAll(File(vectorsDir(), name).readText())
            .associate { it.groupValues[1] to it.groupValues[2].replace("\\/", "/") }

    private val v = readJson("pq_vectors.json")
    private fun s(key: String) = v[key] ?: error("pq_vectors.json has no $key")

    private val handleA = s("handle_a")
    private val handleB = s("handle_b")
    private val scalarA = unhex(s("scalar_a"))
    private val scalarB = unhex(s("scalar_b"))
    private val identityA = PqIdentity.fromSeed(unhex(s("seed_a")))
    private val identityB = PqIdentity.fromSeed(unhex(s("seed_b")))
    private val secret = unhex(s("pair_secret"))

    private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        parts.forEach { mac.update(it) }
        return mac.doFinal()
    }

    private fun openWith(identity: PqIdentity, sealed: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        Age.decryptStream(ByteArrayInputStream(sealed), listOf(HybridIdentity(identity.secretString())), out)
        return out.toByteArray()
    }

    @Test
    fun publicKeysAndPqIds() {
        assertEquals(s("pq_public_a"), hex(identityA.publicKey))
        assertEquals(s("pq_public_b"), hex(identityB.publicKey))
        assertEquals(PqIdentity.PUBLIC_KEY_BYTES, identityA.publicKey.size)
        assertEquals(s("pq_id_a"), PqPair.pqId(handleA, identityA.publicKey))
        assertEquals(s("pq_id_b"), PqPair.pqId(handleB, identityB.publicKey))
        assertEquals(43, s("pq_id_a").length)
        // The id binds the key to the handle: the same key under the other handle is a different id.
        assertNotEquals(s("pq_id_a"), PqPair.pqId(handleB, identityA.publicKey))
    }

    @Test
    fun secretStringRoundTrips() {
        val text = identityA.secretString()
        assertEquals(true, text.startsWith("AGE-SECRET-KEY-PQ-1"))
        assertArrayEquals(identityA.publicKey, PqIdentity.fromString(text).publicKey)
        assertArrayEquals(identityA.publicKey, PqIdentity.fromString("  $text\n").publicKey)
        assertThrows(Exception::class.java) { PqIdentity.fromString("AGE-SECRET-KEY-1QYQSZQGPQYQSZQGPQYQSZQGPQYQSZQGPQYQSZQGPQYQSZQGPQYQS3290GG") }
        assertThrows(Exception::class.java) { PqIdentity.fromString("") }
        assertNotEquals(hex(PqIdentity.generate().publicKey), hex(PqIdentity.generate().publicKey))
    }

    @Test
    fun rawKemMatchesBothWays() {
        val (ssAtoB, ctAtoB) = HpkeMlkem768X25519.encap(identityB.publicKey, unhex(s("rand_a_to_b")))
        val (ssBtoA, ctBtoA) = HpkeMlkem768X25519.encap(identityA.publicKey, unhex(s("rand_b_to_a")))
        assertEquals(s("ct_a_to_b"), hex(ctAtoB))
        assertEquals(s("ct_b_to_a"), hex(ctBtoA))
        assertEquals(s("ss_a_to_b"), hex(ssAtoB))
        assertEquals(s("ss_b_to_a"), hex(ssBtoA))
        assertEquals(s("ss_a_to_b"), hex(HpkeMlkem768X25519.decap(HpkeMlkem768X25519.PrivateKey(unhex(s("seed_b"))), ctAtoB)))
        assertEquals(s("ss_b_to_a"), hex(HpkeMlkem768X25519.decap(HpkeMlkem768X25519.PrivateKey(unhex(s("seed_a"))), ctBtoA)))
    }

    @Test
    fun pairSecret_isTheSameFromEitherSide() {
        val ssFromA = unhex(s("ss_a_to_b"))
        val ssFromB = unhex(s("ss_b_to_a"))
        val asA = PqPair.pairSecret(handleA, s("pq_id_a"), ssFromA, handleB, s("pq_id_b"), ssFromB)
        val asB = PqPair.pairSecret(handleB, s("pq_id_b"), ssFromB, handleA, s("pq_id_a"), ssFromA)
        assertEquals(s("pair_secret"), hex(asA))
        assertEquals(s("pair_secret"), hex(asB))
        // Swapping who encapsulated which secret must not give the same key.
        assertNotEquals(s("pair_secret"), hex(PqPair.pairSecret(handleA, s("pq_id_a"), ssFromB, handleB, s("pq_id_b"), ssFromA)))
        assertThrows(IllegalArgumentException::class.java) {
            PqPair.pairSecret(handleA, s("pq_id_a"), ssFromA, handleA, s("pq_id_a"), ssFromB)
        }
    }

    @Test
    fun k5_matchesForEveryPurposeFromEitherSide() {
        val infos = mapOf(
            "k5_hello" to PqPair.HELLO_INFO,
            "k5_signal" to PqPair.SIGNAL_MAC_INFO,
            "k5_peerkey" to PqPair.PEERKEY_INFO,
            "k5_confirm" to PqPair.CONFIRM_INFO,
        )
        for ((name, info) in infos) {
            assertEquals(s(name), hex(PqPair.k5(scalarA, handleA, handleB, secret, info)), name)
            assertEquals(s(name), hex(PqPair.k5(scalarB, handleB, handleA, secret, info)), name)
        }
        assertEquals(4, infos.keys.map { s(it) }.toSet().size)
        // It is not the 4.x key: the X25519-only family gives something else for the same pair.
        assertNotEquals(s("k5_peerkey"), hex(PeerKey.deriveFromHandles(scalarA, handleA, handleB)))
        // A different pair secret changes every key.
        val other = ByteArray(32) { 7 }
        assertNotEquals(s("k5_hello"), hex(PqPair.k5(scalarA, handleA, handleB, other, PqPair.HELLO_INFO)))
        assertThrows(Exception::class.java) { PqPair.k5(scalarA, handleA, "age1pq1notahandle", secret, PqPair.HELLO_INFO) }
    }

    @Test
    fun tagsBuiltOnK5() {
        val timeMs = s("hello_time_ms").toLong()
        val u64 = ByteArray(8) { i -> (timeMs ushr (56 - 8 * i)).toByte() }
        val hello = PqPair.k5(scalarA, handleA, handleB, secret, PqPair.HELLO_INFO)
        assertEquals(s("rph2_tag"), hex(hmac(hello, utf8("RPH2"), u64, unhex(s("hello_body")))))
        val confirm = PqPair.k5(scalarA, handleA, handleB, secret, PqPair.CONFIRM_INFO)
        assertEquals(s("confirm_a_to_b"), hex(hmac(confirm, utf8("$handleA|$handleB"))))
    }

    @Test
    fun sealedFixturesOpen() {
        assertArrayEquals(unb64(s("rpg1_plain")), openWith(identityB, unb64(s("rpg1_sealed_to_b"))))
        assertArrayEquals(unb64(s("rps3_plain")), openWith(identityB, unb64(s("rps3_sealed_to_b"))))
        // Sized for the carriers: a LAN PAIR frame and a relay blob are both capped at 16384.
        assertEquals(true, unb64(s("rpg1_sealed_to_b")).size <= 16 * 1024)
        assertEquals(true, s("rpg1_sealed_to_b").length <= 16384)
    }

    @Test
    fun swiftOutputOpens() {
        val w = readJson("pq_from_swift.json")
        fun sw(key: String) = w[key] ?: error("pq_from_swift.json has no $key")
        assertEquals(sw("pq_public_a"), hex(identityA.publicKey))
        assertEquals(sw("pq_public_b"), hex(identityB.publicKey))
        val privA = HpkeMlkem768X25519.PrivateKey(unhex(s("seed_a")))
        assertEquals(sw("swift_ss_to_a"), hex(HpkeMlkem768X25519.decap(privA, unhex(sw("swift_ct_to_a")))))
        assertArrayEquals(unb64(sw("swift_plain")), openWith(identityA, unb64(sw("swift_sealed_to_a"))))
    }
}
