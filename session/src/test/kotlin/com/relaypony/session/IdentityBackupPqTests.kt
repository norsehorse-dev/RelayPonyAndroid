package com.relaypony.session

import com.agepony.core.Age
import com.agepony.core.recipients.ScryptRecipient
import com.relaypony.crypto.PqIdentity
import com.relaypony.session.pairing.PinnedDevice
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** 5.0: backup format 2 carries the post-quantum identity, and format 1 backups still import. */
class IdentityBackupPqTests {
    private val secret = "AGE-SECRET-KEY-1QYQSZQGPQYQSZQGPQYQSZQGPQYQSZQGPQYQSZQGPQYQSZQGPQYQS3290GG"
    private val handle = "age1q73he0q5yzfu3d64msd3p6rvksnrwjk3d2598mgtmlqt9wrdr37q2vrn72"
    private val devices = listOf(PinnedDevice(handle, "Tablet", 1L))

    private fun scrypt(json: String): ByteArray {
        val out = ByteArrayOutputStream()
        Age.encryptStream(ByteArrayInputStream(json.toByteArray(Charsets.UTF_8)), listOf(ScryptRecipient("pw", 16)), out)
        return out.toByteArray()
    }

    @Test
    fun formatIsTwo() {
        assertEquals(2, IdentityBackup.FORMAT_VERSION)
    }

    @Test
    fun backupsAreWrittenAtWorkFactor16() {
        assertEquals(16, IdentityBackup.SCRYPT_WORK_FACTOR)
        val out = ByteArrayOutputStream()
        IdentityBackup.export("pw", secret, devices, out)
        val header = String(out.toByteArray(), Charsets.ISO_8859_1).lineSequence().first { it.startsWith("-> scrypt ") }
        assertEquals("16", header.split(" ").last())
        val addresses = ByteArrayOutputStream()
        IdentityBackup.exportAddresses("pw", devices, addresses)
        assertEquals("16", String(addresses.toByteArray(), Charsets.ISO_8859_1).lineSequence().first { it.startsWith("-> scrypt ") }.split(" ").last())
    }

    @Test
    fun thePostQuantumIdentitySurvivesARoundTrip() {
        val pq = PqIdentity.fromSeed(ByteArray(32) { (it + 3).toByte() })
        val out = ByteArrayOutputStream()
        IdentityBackup.export("pw", secret, devices, out, pqIdentitySecret = pq.secretString())
        val back = IdentityBackup.import("pw", ByteArrayInputStream(out.toByteArray()))
        assertEquals(secret, back.identitySecret)
        assertEquals(pq.secretString(), back.pqIdentitySecret)
        assertArrayEquals(pq.publicKey, PqIdentity.fromString(back.pqIdentitySecret!!).publicKey)
        assertEquals("Tablet", back.devices.single().name)
    }

    @Test
    fun aFormatOneBackupImportsWithNoPostQuantumIdentity() {
        // Exactly what 4.x wrote: version 1 and no pqIdentity field.
        val v1 = """{"version":1,"identity":"$secret","devices":[{"handle":"$handle","name":"Tablet","pinnedAtEpochMs":1}]}"""
        val back = IdentityBackup.import("pw", ByteArrayInputStream(scrypt(v1)))
        assertEquals(secret, back.identitySecret)
        assertNull(back.pqIdentitySecret)
        assertEquals(handle, back.devices.single().recipientHandle)
    }

    @Test
    fun anExportWithoutOneImportsAsNull() {
        val out = ByteArrayOutputStream()
        IdentityBackup.export("pw", secret, devices, out)
        assertNull(IdentityBackup.import("pw", ByteArrayInputStream(out.toByteArray())).pqIdentitySecret)
    }

    @Test
    fun anUnreadablePostQuantumIdentityIsDroppedNotFatal() {
        val bad = """{"version":2,"identity":"$secret","pqIdentity":"AGE-SECRET-KEY-PQ-1NOTAKEY","devices":[]}"""
        val back = IdentityBackup.import("pw", ByteArrayInputStream(scrypt(bad)))
        assertEquals(secret, back.identitySecret)
        assertNull(back.pqIdentitySecret)
    }
}
