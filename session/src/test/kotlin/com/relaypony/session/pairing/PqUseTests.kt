package com.relaypony.session.pairing

import com.relaypony.crypto.AgeProvider
import com.relaypony.crypto.PeerKey
import com.relaypony.crypto.PqIdentity
import com.relaypony.crypto.PqPair
import com.relaypony.session.HelloAuth
import com.relaypony.session.wan.PonyPeerKeyProvider
import com.relaypony.session.wan.SealedSignal
import com.relaypony.transport.SignalBlob
import com.relaypony.transport.WireProtocol
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * C3: what a post-quantum pair is used for (PROTOCOL_v4.md section 6). The HELLO tag, sealed
 * signaling, the PonyDirect key and the notices, between two devices that have run the exchange,
 * and the rules that keep a pair from sliding back to the 4.x forms.
 */
class PqUseTests {
    private val provider = AgeProvider()

    private inner class Device(val name: String) {
        private val x = provider.generateIdentity()
        val pq = PqIdentity.generate()
        val identity = provider.withPq(x, pq)
        val handle = String(provider.recipientToQr(provider.recipientOf(x)), Charsets.UTF_8)
        val scalar = provider.scalarOf(x)
        val trust = InMemoryTrustStore()
        val store = InMemoryPqPeerStore()
        val outbox = ArrayList<Pair<String, ByteArray>>()
        var requirePq = false
        var clock = 1_000L
        val events = ArrayList<PqExchange.Event>()
        val exchange = PqExchange(provider, scalar, handle, pq, trust, store, { to, payload -> outbox += to to payload }, { clock })
            .also { e -> e.onEvent = { events += it }; e.allowKeyChange = { !requirePq } }
        val link = object : PqLink {
            override fun mode(peer: String) = exchange.mode(peer)
            override fun peerPq(peer: String) = exchange.peerPq(peer)
            override fun k5(peer: String, info: String) = exchange.k5(peer, info)
            override fun requirePq() = requirePq
        }

        fun open(sealed: ByteArray): String? = runCatching {
            val out = ByteArrayOutputStream()
            provider.decryptStream(identity, ByteArrayInputStream(sealed), out)
            String(out.toByteArray(), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun pin(a: Device, b: Device) {
        a.trust.pin(b.handle, b.name, 1)
        b.trust.pin(a.handle, a.name, 1)
    }

    /** Deliver every queued key message until both outboxes are empty. */
    private fun deliver(a: Device, b: Device) {
        repeat(50) {
            val moving = a.outbox.toList() + b.outbox.toList()
            if (moving.isEmpty()) return
            a.outbox.clear(); b.outbox.clear()
            for ((to, payload) in moving) {
                val d = if (to == a.handle) a else b
                d.clock += 10
                d.open(payload)?.let { d.exchange.onMessage(it) }
            }
        }
        throw AssertionError("the exchange did not settle")
    }

    private fun postQuantumPair(): Pair<Device, Device> {
        val a = Device("A"); val b = Device("B")
        pin(a, b)
        a.exchange.start(b.handle)
        deliver(a, b)
        assertEquals(PqMode.READY, a.exchange.mode(b.handle))
        assertEquals(PqMode.READY, b.exchange.mode(a.handle))
        return a to b
    }

    private fun classicPair(): Pair<Device, Device> {
        val a = Device("A"); val b = Device("B")
        pin(a, b)
        return a to b
    }

    private fun helloWith(tail: (ByteArray) -> ByteArray, from: Device): WireProtocol.Hello {
        val out = ByteArrayOutputStream()
        WireProtocol.writeHelloV2(out, 0x01, from.name, from.handle, 0, tail)
        return WireProtocol.readHello(ByteArrayInputStream(out.toByteArray()))
    }

    // ---- modes ----

    @Test
    fun modesFollowTheExchange() {
        val a = Device("A"); val b = Device("B")
        pin(a, b)
        assertEquals(PqMode.CLASSIC, a.exchange.mode(b.handle))
        assertNull(a.exchange.k5(b.handle, PqPair.HELLO_INFO))
        a.exchange.start(b.handle)
        assertEquals(PqMode.CLASSIC, a.exchange.mode(b.handle))        // an unanswered offer changes nothing
        // B takes the offer: it now knows A speaks v4, but holds no secret yet.
        val offer = a.outbox.removeAt(0)
        b.open(offer.second)?.let { b.exchange.onMessage(it) }
        assertEquals(PqMode.PENDING, b.exchange.mode(a.handle))
        assertNull(b.exchange.k5(a.handle, PqPair.HELLO_INFO))
        deliver(a, b)
        assertEquals(PqMode.READY, a.exchange.mode(b.handle))
        assertArrayEquals(a.exchange.k5(b.handle, PqPair.HELLO_INFO), b.exchange.k5(a.handle, PqPair.HELLO_INFO))
        assertFalse(a.exchange.k5(b.handle, PqPair.HELLO_INFO)!!.contentEquals(a.exchange.k5(b.handle, PqPair.SIGNAL_MAC_INFO)!!))
        assertEquals(PqMode.CLASSIC, PqLink.NONE.mode(b.handle))
    }

    // ---- HELLO tag ----

    @Test
    fun rph2_verifiesUnderK5_andNeverAsRph1() {
        val (a, b) = postQuantumPair()
        val k5 = a.exchange.k5(b.handle, PqPair.HELLO_INFO)!!
        val now = 1_800_000_000_000L
        val hello = helloWith(HelloAuth.signerV2(k5) { now }, a)
        val auth = hello.auth!!
        assertEquals(2, auth.version)
        assertEquals(WireProtocol.HELLO_AUTH_TAIL_BYTES, 44)
        assertTrue(HelloAuth.verifyV2(b.exchange.k5(a.handle, PqPair.HELLO_INFO)!!, auth, now))
        // Not with another purpose's key, not stale, and not as an RPH1 tail.
        assertFalse(HelloAuth.verifyV2(b.exchange.k5(a.handle, PqPair.SIGNAL_MAC_INFO)!!, auth, now))
        assertFalse(HelloAuth.verifyV2(b.exchange.k5(a.handle, PqPair.HELLO_INFO)!!, auth, now + HelloAuth.MAX_SKEW_MS + 1))
        assertFalse(HelloAuth.verify(b.scalar, b.handle, a.handle, auth, now))
    }

    @Test
    fun rph1_stillParsesAsVersion1_andDoesNotVerifyAsRph2() {
        val (a, b) = postQuantumPair()
        val now = 1_800_000_000_000L
        val hello = helloWith(HelloAuth.signer(a.scalar, a.handle, b.handle) { now }, a)
        val auth = hello.auth!!
        assertEquals(1, auth.version)
        assertTrue(HelloAuth.verify(b.scalar, b.handle, a.handle, auth, now))
        assertFalse(HelloAuth.verifyV2(b.exchange.k5(a.handle, PqPair.HELLO_INFO)!!, auth, now))
    }

    @Test
    fun theVectorTagIsWhatTailV2Produces() {
        // docs/vectors/pq_vectors.json: k5_hello, hello_body, hello_time_ms and rph2_tag are checked
        // against the raw HMAC in PqVectorsTests; this pins the layout tailV2 wraps around it.
        val key = ByteArray(32) { it.toByte() }
        val body = "body".toByteArray()
        val tail = HelloAuth.tailV2(key, body, 0x0102030405060708L)
        assertEquals(44, tail.size)
        assertEquals("RPH2", String(tail, 0, 4, Charsets.US_ASCII))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), tail.copyOfRange(4, 12))
    }

    // ---- sealed signaling ----

    private fun blob(from: Device, to: Device) =
        SignalBlob(SignalBlob.Kind.OFFER, from.handle, to.handle, ByteArray(16) { it.toByte() }, listOf("203.0.113.5:40000"))

    @Test
    fun aPostQuantumPairSignalsWithRps3_toTheHybridKey() {
        val (a, b) = postQuantumPair()
        val sealed = SealedSignal.seal(provider, blob(a, b), a.scalar, a.handle, a.link)
        val header = String(sealed.copyOf(minOf(sealed.size, 300)), Charsets.ISO_8859_1)
        assertTrue(header.contains("-> mlkem768x25519 "))
        assertFalse(header.contains("-> X25519 "))
        assertTrue(sealed.size <= SealedSignal.MAX_SEALED_BYTES)
        val plain = b.open(sealed)!!
        assertTrue(plain.startsWith("RPS3|"))
        assertEquals(PairMessages.Kind.SIGNAL, PairMessages.kindOf(plain))
        val back = SealedSignal.parse(plain, b.scalar, b.handle, b.link)
        assertEquals(a.handle, back.from)
        assertEquals(listOf("203.0.113.5:40000"), back.candidates)
        // A changed line fails its tag.
        assertThrows(SealedSignal.SealException::class.java) {
            SealedSignal.parse(plain.replace("203.0.113.5", "203.0.113.6"), b.scalar, b.handle, b.link)
        }
    }

    @Test
    fun rps2FromAPostQuantumPairIsADowngrade() {
        val (a, b) = postQuantumPair()
        // What a 4.x build of A (or someone holding only A's X25519 key) would send.
        val classic = SealedSignal.seal(provider, blob(a, b), a.scalar, a.handle)
        val plain = b.open(classic)!!
        assertTrue(plain.startsWith("RPS2|"))
        assertNotNull(SealedSignal.parse(plain, b.scalar, b.handle))                  // the tag itself is fine
        assertThrows(SealedSignal.SealException::class.java) { SealedSignal.parse(plain, b.scalar, b.handle, b.link) }
    }

    @Test
    fun aClassicPairStillSignalsWithRps2_unlessPostQuantumIsRequired() {
        val (a, b) = classicPair()
        val sealed = SealedSignal.seal(provider, blob(a, b), a.scalar, a.handle, a.link)
        val plain = b.open(sealed)!!
        assertTrue(plain.startsWith("RPS2|"))
        assertEquals(a.handle, SealedSignal.parse(plain, b.scalar, b.handle, b.link).from)
        b.requirePq = true
        assertThrows(SealedSignal.SealException::class.java) { SealedSignal.parse(plain, b.scalar, b.handle, b.link) }
    }

    @Test
    fun rps3WithoutAPairSecretIsRefused() {
        val (a, b) = postQuantumPair()
        val sealed = SealedSignal.seal(provider, blob(a, b), a.scalar, a.handle, a.link)
        val plain = b.open(sealed)!!
        b.exchange.forget(a.handle)
        assertThrows(SealedSignal.SealException::class.java) { SealedSignal.parse(plain, b.scalar, b.handle, b.link) }
    }

    // ---- PonyDirect key ----

    @Test
    fun theStreamKeyIsK5ForAPostQuantumPair_andTheOldKeyOtherwise() {
        val (a, b) = postQuantumPair()
        val ka = PonyPeerKeyProvider(a.scalar, a.handle, a.link).pairKey(b.handle)
        val kb = PonyPeerKeyProvider(b.scalar, b.handle, b.link).pairKey(a.handle)
        assertArrayEquals(ka, kb)
        assertArrayEquals(a.exchange.k5(b.handle, PqPair.PEERKEY_INFO), ka)
        val old = PeerKey.deriveFromHandles(a.scalar, a.handle, b.handle)
        assertFalse(old.contentEquals(ka!!))

        val (c, d) = classicPair()
        assertArrayEquals(
            PeerKey.deriveFromHandles(c.scalar, c.handle, d.handle),
            PonyPeerKeyProvider(c.scalar, c.handle, c.link).pairKey(d.handle),
        )
        assertArrayEquals(
            PonyPeerKeyProvider(c.scalar, c.handle).pairKey(d.handle),
            PonyPeerKeyProvider(d.scalar, d.handle, d.link).pairKey(c.handle),
        )
    }

    // ---- notices ----

    @Test
    fun inboxAndUnpairNoticesGoToTheHybridKey_andStillParse() {
        val (a, b) = postQuantumPair()
        fun service(d: Device) = PairingService(
            provider, d.identity, d.scalar, d.handle, { d.name }, { InboxIds.generate() }, { "" },
            d.trust, InMemoryPeerRouteStore(), { _, _, _, _ -> }, { 5_000L }, d.exchange,
        )
        val sa = service(a); val sb = service(b)
        for (notice in listOf(sa.inboxAnnouncement(b.handle), sa.unpairNotice(b.handle))) {
            val header = String(notice.copyOf(minOf(notice.size, 300)), Charsets.ISO_8859_1)
            assertTrue(header.contains("-> mlkem768x25519 "))
            assertFalse(header.contains("-> X25519 "))
        }
        val events = ArrayList<PairingService.Event>()
        sb.onEvent = { events += it }
        sb.onSealedPlain(sb.open(sa.inboxAnnouncement(b.handle))!!)
        sb.onSealedPlain(sb.open(sa.unpairNotice(b.handle))!!)
        assertTrue(events.any { it is PairingService.Event.RouteUpdated })
        assertTrue(events.any { it is PairingService.Event.Unpaired })
        assertFalse(b.trust.isPinned(a.handle))
        assertNull(b.store.get(a.handle))                               // forgetting drops the pair secret too

        // To a 4.x peer they are sealed to the handle, as before.
        val (c, d) = classicPair()
        val classic = service(c).inboxAnnouncement(d.handle)
        assertTrue(String(classic.copyOf(minOf(classic.size, 300)), Charsets.ISO_8859_1).contains("-> X25519 "))
    }

    // ---- key changes ----

    @Test
    fun withPostQuantumRequired_aNewHybridKeyIsRefused() {
        val (a, b) = postQuantumPair()
        val secret = a.exchange.pairSecret(b.handle)
        a.requirePq = true

        // B comes back with the same X25519 identity and pins but a different hybrid key.
        val b2pq = PqIdentity.generate()
        val b2 = PqExchange(provider, b.scalar, b.handle, b2pq, b.trust, InMemoryPqPeerStore(),
            { to, payload -> b.outbox += to to payload }, { b.clock + 60_000 })
        b2.start(a.handle)
        val offer = b.outbox.removeAt(0)
        a.clock += 60_000
        a.open(offer.second)?.let { a.exchange.onMessage(it) }

        assertEquals(PqExchange.Event.KeyChangeRefused(b.handle), a.events.last())
        assertArrayEquals(b.pq.publicKey, a.exchange.peerPq(b.handle))      // the key on record is untouched
        assertArrayEquals(secret, a.exchange.pairSecret(b.handle))
        assertEquals(PqMode.READY, a.exchange.mode(b.handle))
        assertTrue(a.outbox.isEmpty())                                        // and nothing was answered
    }
}
