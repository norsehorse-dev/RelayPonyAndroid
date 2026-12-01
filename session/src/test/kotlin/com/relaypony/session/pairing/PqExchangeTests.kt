package com.relaypony.session.pairing

import com.relaypony.crypto.AgeProvider
import com.relaypony.crypto.PqIdentity
import com.relaypony.crypto.PqPair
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
 * C2: the post-quantum key exchange, headless. Two (or three) complete clients exchange `RPG1`
 * messages through in-memory queues; each client opens what it is sent with its own identities,
 * exactly as the app's inbox and LAN paths do.
 */
class PqExchangeTests {
    private val provider = AgeProvider()

    private inner class Net {
        val queues = HashMap<String, ArrayDeque<ByteArray>>()
        var sent = 0
        /** Everything ever sent, for replay tests: (to, payload). */
        val log = ArrayList<Pair<String, ByteArray>>()
        fun send(to: String, payload: ByteArray) {
            sent++
            log += to to payload
            queues.getOrPut(to) { ArrayDeque() }.addLast(payload)
        }
    }

    private inner class Client(val net: Net, var clock: Long = 1_000) {
        private val x = provider.generateIdentity()
        var pq = PqIdentity.generate()
        val handle = String(provider.recipientToQr(provider.recipientOf(x)), Charsets.UTF_8)
        val scalar = provider.scalarOf(x)
        val trust = InMemoryTrustStore()
        val store = InMemoryPqPeerStore()
        val events = ArrayList<PqExchange.Event>()
        var exchange = build()

        private fun build() = PqExchange(provider, scalar, handle, pq, trust, store, { to, payload -> net.send(to, payload) }, { clock })
            .also { e -> e.onEvent = { events += it } }

        /** A restore that kept the X25519 identity and pins but made a new hybrid key and lost the records. */
        fun restoreWithNewPqKey() {
            pq = PqIdentity.generate()
            store.all().keys.forEach { store.remove(it) }
            exchange = build()
        }

        fun open(sealed: ByteArray): String? = runCatching {
            val out = ByteArrayOutputStream()
            provider.decryptStream(provider.withPq(x, pq), ByteArrayInputStream(sealed), out)
            String(out.toByteArray(), Charsets.UTF_8)
        }.getOrNull()

        /** Deliver everything queued for this device. Returns how many messages arrived. */
        fun pump(): Int {
            val q = net.queues[handle] ?: return 0
            var n = 0
            while (q.isNotEmpty()) {
                val sealed = q.removeFirst()
                n++
                clock += 10
                open(sealed)?.let { exchange.onMessage(it) }
            }
            return n
        }
    }

    private fun pair(a: Client, b: Client) {
        a.trust.pin(b.handle, "B", 1)
        b.trust.pin(a.handle, "A", 1)
    }

    /** Pump both until nothing moves. Fails if it does not settle. */
    private fun settle(vararg clients: Client) {
        repeat(50) { if (clients.sumOf { it.pump() } == 0) return }
        throw AssertionError("the exchange did not settle")
    }

    private fun assertPostQuantum(a: Client, b: Client) {
        assertTrue(a.exchange.isReady(b.handle), "A is not ready")
        assertTrue(b.exchange.isReady(a.handle), "B is not ready")
        val sa = a.exchange.pairSecret(b.handle)
        assertNotNull(sa)
        assertArrayEquals(sa, b.exchange.pairSecret(a.handle))
        // The secret feeds the same K5 on both sides.
        assertArrayEquals(
            PqPair.k5(a.scalar, a.handle, b.handle, sa!!, PqPair.HELLO_INFO),
            PqPair.k5(b.scalar, b.handle, a.handle, sa, PqPair.HELLO_INFO),
        )
    }

    @Test
    fun oneSideStarts_bothEndPostQuantum_inFourMessages() {
        val net = Net(); val a = Client(net); val b = Client(net)
        pair(a, b)
        a.exchange.start(b.handle)
        settle(a, b)
        assertPostQuantum(a, b)
        assertEquals(4, net.sent)
        assertEquals(listOf<PqExchange.Event>(PqExchange.Event.Ready(b.handle)), a.events)
        assertEquals(listOf<PqExchange.Event>(PqExchange.Event.Ready(a.handle)), b.events)
    }

    @Test
    fun bothStartAtOnce_stillConverges() {
        val net = Net(); val a = Client(net); val b = Client(net)
        pair(a, b)
        a.exchange.start(b.handle)
        b.exchange.start(a.handle)
        settle(a, b)
        assertPostQuantum(a, b)
        assertEquals(1, a.events.size)
        assertEquals(1, b.events.size)
    }

    @Test
    fun onceReady_startSendsNothing() {
        val net = Net(); val a = Client(net); val b = Client(net)
        pair(a, b)
        a.exchange.start(b.handle)
        settle(a, b)
        val before = net.sent
        a.clock += 10 * 60_000
        a.exchange.start(b.handle, force = true)
        b.exchange.start(a.handle, force = true)
        assertEquals(before, net.sent)
    }

    @Test
    fun startIsThrottledPerPeer() {
        val net = Net(); val a = Client(net); val b = Client(net)
        pair(a, b)
        a.exchange.start(b.handle)
        a.exchange.start(b.handle)
        assertEquals(1, net.sent)
        a.exchange.start(b.handle, force = true)
        assertEquals(2, net.sent)
        a.clock += PqExchange.START_INTERVAL_MS
        a.exchange.start(b.handle)
        assertEquals(3, net.sent)
    }

    @Test
    fun aPeerThatNeverAnswers_staysClassical() {
        // What a 4.x device does: it opens the message, does not know RPG1, and drops it.
        val net = Net(); val a = Client(net); val b = Client(net)
        pair(a, b)
        a.exchange.start(b.handle)
        net.queues[b.handle]?.clear()
        assertFalse(a.exchange.isReady(b.handle))
        assertNull(a.exchange.pairSecret(b.handle))
        assertTrue(a.events.isEmpty())
    }

    @Test
    fun aLostMessageIsRecoveredByTheNextStart() {
        val net = Net(); val a = Client(net); val b = Client(net)
        pair(a, b)
        a.exchange.start(b.handle)
        b.pump()                                   // B answers the offer
        a.pump()                                   // A answers with its key and confirm
        net.queues[b.handle]?.clear()              // ...which is lost
        assertFalse(a.exchange.isReady(b.handle))
        assertFalse(b.exchange.isReady(a.handle))
        a.clock += PqExchange.START_INTERVAL_MS
        a.exchange.start(b.handle)
        settle(a, b)
        assertPostQuantum(a, b)
    }

    @Test
    fun theFirstMessageGoesToTheHandle_laterOnesOnlyOpenWithTheHybridKey() {
        val net = Net(); val a = Client(net); val b = Client(net)
        pair(a, b)
        a.exchange.start(b.handle)
        val offer = net.log[0].second
        assertTrue(String(offer, Charsets.ISO_8859_1).contains("-> X25519 "))
        b.pump()
        val answer = net.log[1].second
        assertEquals(a.handle, net.log[1].first)
        val header = String(answer, Charsets.ISO_8859_1)
        assertTrue(header.contains("-> mlkem768x25519 "))
        assertFalse(header.contains("-> X25519 "))
        assertTrue(answer.size <= PairMessages.MAX_SEALED_BYTES)
    }

    @Test
    fun messagesFromAnUnpairedDeviceAreDropped() {
        val net = Net(); val a = Client(net); val b = Client(net)
        a.trust.pin(b.handle, "B", 1)              // A pinned B, but B never pinned A
        a.exchange.start(b.handle)
        b.pump()
        assertEquals(1, net.sent)                  // B did not answer
        assertNull(b.store.get(a.handle))
    }

    @Test
    fun aMessageForAnotherDeviceIsDropped() {
        val net = Net(); val a = Client(net); val b = Client(net); val c = Client(net)
        pair(a, b); pair(a, c); pair(b, c)
        a.exchange.start(b.handle)
        val toB = b.open(net.log[0].second)!!
        c.exchange.onMessage(toB)                  // C is handed a message addressed to B
        assertNull(c.store.get(a.handle))
        assertEquals(1, net.sent)
    }

    @Test
    fun aTamperedMessageIsDropped() {
        val net = Net(); val a = Client(net); val b = Client(net)
        pair(a, b)
        a.exchange.start(b.handle)
        val plain = b.open(net.log[0].second)!!
        val parts = plain.split("|").toMutableList()
        parts[5] = (parts[5].toLong() + 1).toString()          // change atMs, keep the old tag
        b.exchange.onMessage(parts.joinToString("|"))
        assertNull(b.store.get(a.handle))
        b.exchange.onMessage("RPG1|garbage")
        b.exchange.onMessage("")
        assertEquals(1, net.sent)
    }

    @Test
    fun replaysAreDropped() {
        val net = Net(); val a = Client(net); val b = Client(net)
        pair(a, b)
        a.exchange.start(b.handle)
        settle(a, b)
        assertPostQuantum(a, b)
        val secret = a.exchange.pairSecret(b.handle)
        val before = net.sent
        // Play every message again, in order, to whoever it was for.
        for ((to, payload) in net.log.toList()) {
            val client = if (to == a.handle) a else b
            client.open(payload)?.let { client.exchange.onMessage(it) }
        }
        assertEquals(before, net.sent)
        assertPostQuantum(a, b)
        assertArrayEquals(secret, a.exchange.pairSecret(b.handle))
    }

    @Test
    fun aRestoredPeerWithANewHybridKey_reKeysWithoutPairingAgain() {
        val net = Net(); val a = Client(net); val b = Client(net)
        pair(a, b)
        a.exchange.start(b.handle)
        settle(a, b)
        val old = a.exchange.pairSecret(b.handle)

        b.clock += 60_000
        b.restoreWithNewPqKey()
        b.exchange.start(a.handle)
        settle(a, b)

        assertPostQuantum(a, b)
        assertFalse(old!!.contentEquals(a.exchange.pairSecret(b.handle)!!))
        assertTrue(a.events.contains(PqExchange.Event.KeyChanged(b.handle)))
        assertEquals(PqExchange.Event.Ready(b.handle), a.events.last())
    }

    @Test
    fun aPeerThatLostItsRecordButKeptItsKey_reKeys() {
        val net = Net(); val a = Client(net); val b = Client(net)
        pair(a, b)
        a.exchange.start(b.handle)
        settle(a, b)
        b.clock += 60_000
        b.store.remove(a.handle)
        b.exchange.start(a.handle, force = true)
        settle(a, b)
        assertPostQuantum(a, b)
        assertFalse(a.events.any { it is PqExchange.Event.KeyChanged })
    }

    @Test
    fun forgetDropsTheRecord() {
        val net = Net(); val a = Client(net); val b = Client(net)
        pair(a, b)
        a.exchange.start(b.handle)
        settle(a, b)
        a.exchange.forget(b.handle)
        assertNull(a.store.get(b.handle))
        assertFalse(a.exchange.isReady(b.handle))
    }

    @Test
    fun threeDevices_eachPairHasItsOwnSecret() {
        val net = Net(); val a = Client(net); val b = Client(net); val c = Client(net)
        pair(a, b); pair(a, c); pair(b, c)
        a.exchange.start(b.handle); a.exchange.start(c.handle); b.exchange.start(c.handle)
        settle(a, b, c)
        assertPostQuantum(a, b); assertPostQuantum(a, c); assertPostQuantum(b, c)
        assertFalse(a.exchange.pairSecret(b.handle)!!.contentEquals(a.exchange.pairSecret(c.handle)!!))
    }

    @Test
    fun peerRecordRoundTrips() {
        val net = Net(); val a = Client(net); val b = Client(net)
        pair(a, b)
        assertEquals(PqPeer(), PqPeer.decode(PqPeer().encode()))
        a.exchange.start(b.handle)
        b.pump()
        val partial = b.store.get(a.handle)!!
        assertEquals(partial, PqPeer.decode(partial.encode()))
        settle(a, b)
        val full = a.store.get(b.handle)!!
        val back = PqPeer.decode(full.encode())
        assertEquals(full, back)
        assertTrue(back.confirmed && back.hasBoth)
        assertThrows(IllegalArgumentException::class.java) { PqPeer.decode("nope") }
        assertThrows(IllegalArgumentException::class.java) { PqPeer.decode("2||||0|0|0|0") }
    }
}
