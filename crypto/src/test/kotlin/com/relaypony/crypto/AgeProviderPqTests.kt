package com.relaypony.crypto

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** 5.0: the provider seals to a hybrid key, and an identity with its hybrid key attached opens both kinds of file. */
class AgeProviderPqTests {
    private val provider = AgeProvider()
    private val plain = ByteArray(70_000) { (it * 31).toByte() }

    private fun seal(to: Recipient): ByteArray {
        val out = ByteArrayOutputStream()
        provider.encryptStream(listOf(to), ByteArrayInputStream(plain), out)
        return out.toByteArray()
    }

    private fun open(identity: Identity, sealed: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        provider.decryptStream(identity, ByteArrayInputStream(sealed), out)
        return out.toByteArray()
    }

    @Test
    fun anIdentityWithItsHybridKeyOpensBothKinds() {
        val x = provider.generateIdentity()
        val pq = PqIdentity.generate()
        val both = provider.withPq(x, pq)

        val toHandle = seal(provider.recipientOf(x))
        val toHybrid = seal(provider.pqRecipient(pq.publicKey))
        assertArrayEquals(plain, open(both, toHandle))
        assertArrayEquals(plain, open(both, toHybrid))

        val header = String(toHybrid.copyOf(4000), Charsets.ISO_8859_1)
        assertTrue(header.contains("-> mlkem768x25519 "))
        assertFalse(header.contains("-> X25519 "))
    }

    @Test
    fun withoutTheHybridKey_aHybridFileDoesNotOpen() {
        val x = provider.generateIdentity()
        val pq = PqIdentity.generate()
        val toHybrid = seal(provider.pqRecipient(pq.publicKey))
        assertThrows(Exception::class.java) { open(x, toHybrid) }
        // Nor with someone else's hybrid key.
        assertThrows(Exception::class.java) { open(provider.withPq(x, PqIdentity.generate()), toHybrid) }
    }

    @Test
    fun attachingTheHybridKeyChangesNothingElse() {
        val x = provider.generateIdentity()
        val both = provider.withPq(x, PqIdentity.generate())
        assertEquals(provider.identityToString(x), provider.identityToString(both))
        assertArrayEquals(provider.scalarOf(x), provider.scalarOf(both))
        assertArrayEquals(provider.recipientToQr(provider.recipientOf(x)), provider.recipientToQr(provider.recipientOf(both)))
    }

    @Test
    fun aHybridRecipientHasNoHandle_andBadKeysAreRefused() {
        val pq = PqIdentity.generate()
        assertThrows(IllegalArgumentException::class.java) { provider.recipientToQr(provider.pqRecipient(pq.publicKey)) }
        assertThrows(IllegalArgumentException::class.java) { provider.pqRecipient(ByteArray(10)) }
        assertThrows(IllegalArgumentException::class.java) { provider.pqRecipient(ByteArray(1216) { 0xff.toByte() }) }
    }

    @Test
    fun encapAndDecapAgree() {
        val pq = PqIdentity.generate()
        val (ss, ct) = PqPair.encap(pq.publicKey)
        assertEquals(PqPair.CT_BYTES, ct.size)
        assertArrayEquals(ss, PqPair.decap(pq, ct))
        assertTrue(PqPair.isValidPublicKey(pq.publicKey))
        assertFalse(PqPair.isValidPublicKey(ByteArray(1216) { 0xff.toByte() }))
        assertFalse(PqPair.isValidPublicKey(ByteArray(32)))
        assertThrows(IllegalArgumentException::class.java) { PqPair.decap(pq, ByteArray(10)) }
    }
}
