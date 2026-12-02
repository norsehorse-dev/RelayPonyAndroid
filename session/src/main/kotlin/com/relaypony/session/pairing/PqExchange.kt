package com.relaypony.session.pairing

import com.relaypony.crypto.AgeProvider
import com.relaypony.crypto.PeerKey
import com.relaypony.crypto.PqIdentity
import com.relaypony.crypto.PqPair
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * What this device holds about one paired device's post-quantum key exchange (PROTOCOL_v4.md
 * section 4). Everything here except [peerPq] and [ctOut] is secret and is stored encrypted.
 */
data class PqPeer(
    /** The peer's 1216-byte hybrid public key, once it has sent one. */
    val peerPq: ByteArray? = null,
    /** Our encapsulation to [peerPq], kept so a re-send carries the same one. */
    val ctOut: ByteArray? = null,
    /** The secret inside [ctOut]. */
    val ssOut: ByteArray? = null,
    /** The secret the peer encapsulated to our key. */
    val ssIn: ByteArray? = null,
    /** The peer has proven it holds the pair secret. From here on the pair is post-quantum. */
    val confirmed: Boolean = false,
    /** The `atMs` of the last key message we sent this peer; ours only ever go up. */
    val sentAtMs: Long = 0,
    /** The `atMs` of the last key message we accepted from this peer; older ones are replays. */
    val lastAtMs: Long = 0,
) {
    val hasBoth: Boolean get() = peerPq != null && ssOut != null && ssIn != null

    /** One line for a store or a backup. Fields are base64url, empty when absent. */
    fun encode(): String = listOf(
        "1", b(peerPq), b(ctOut), b(ssOut), b(ssIn), if (confirmed) "1" else "0", sentAtMs.toString(), lastAtMs.toString(),
    ).joinToString("|")

    override fun equals(other: Any?) = other is PqPeer && encode() == other.encode()
    override fun hashCode() = encode().hashCode()

    companion object {
        private fun b(x: ByteArray?) = x?.let { B64u.encode(it) } ?: ""
        private fun d(s: String, size: Int): ByteArray? =
            if (s.isEmpty()) null else B64u.decode(s).also { require(it.size == size) { "bad field size" } }

        /** Parse [encode]'s output. Throws IllegalArgumentException for anything else. */
        fun decode(line: String): PqPeer {
            val p = line.split("|")
            require(p.size == 8 && p[0] == "1") { "not a post-quantum peer record" }
            return PqPeer(
                d(p[1], PqIdentity.PUBLIC_KEY_BYTES), d(p[2], PqPair.CT_BYTES), d(p[3], 32), d(p[4], 32),
                p[5] == "1", p[6].toLong(), p[7].toLong(),
            )
        }
    }
}

/** Where a paired device stands (PROTOCOL_v4.md section 6). */
enum class PqMode {
    /** It has never sent a hybrid key: a 4.x device. The v3 forms apply. */
    CLASSIC,
    /** It has sent a hybrid key but the exchange isn't finished. Nothing is sent until it is. */
    PENDING,
    /** Both secrets are held and the peer has proven it. The v4 forms apply. */
    READY,
}

/**
 * What the transfer paths ask about a paired device's post-quantum state. [PqExchange] answers the
 * first three; the app adds its "require post-quantum" setting. Safe to call from any thread.
 */
interface PqLink {
    fun mode(peer: String): PqMode
    /** The peer's hybrid public key, or null if it never sent one. */
    fun peerPq(peer: String): ByteArray?
    /** K5([info]) for the pair, or null until both encapsulations are in. */
    fun k5(peer: String, info: String): ByteArray?
    /** The user only wants post-quantum transfers (Advanced). */
    fun requirePq(): Boolean

    companion object {
        /** No post-quantum state at all: every peer is a 4.x device. */
        val NONE: PqLink = object : PqLink {
            override fun mode(peer: String) = PqMode.CLASSIC
            override fun peerPq(peer: String): ByteArray? = null
            override fun k5(peer: String, info: String): ByteArray? = null
            override fun requirePq() = false
        }
    }
}

/** Per-peer post-quantum state, keyed by handle. The app's implementation encrypts it at rest. */
interface PqPeerStore {
    fun get(handle: String): PqPeer?
    fun put(handle: String, peer: PqPeer)
    fun remove(handle: String)
    fun all(): Map<String, PqPeer>
}

class InMemoryPqPeerStore : PqPeerStore {
    private val peers = HashMap<String, PqPeer>()
    override fun get(handle: String) = peers[handle]
    override fun put(handle: String, peer: PqPeer) { peers[handle] = peer }
    override fun remove(handle: String) { peers.remove(handle) }
    override fun all(): Map<String, PqPeer> = HashMap(peers)
}

/**
 * The post-quantum key exchange between paired devices (PROTOCOL_v4.md section 4). One message,
 * `RPG1`, carries each side's hybrid public key and one encapsulation to the other's. When a
 * device holds the secret it encapsulated and the one it was sent, it has the pair secret; when
 * the peer has proven the same, the pair is post-quantum.
 *
 *   body = "RPG1|" from "|" to "|" b64u(pqPublicKey of from) "|" b64u(ct) "|" atMs "|" confirm "|" state
 *   tag  = HMAC(K("relaypony/pq/key/v1"), body)              the X25519 pair key family
 *   msg  = age_seal(to, body "|" hex(tag))                   to the hybrid key once known
 *
 * It runs for new pairs, word-code pairs and pairs made on 4.x alike, and needs no pairing format
 * to change. A 4.x device does not know the prefix and drops the message, so nothing ever comes
 * back and the pair stays as it was.
 *
 * Not thread-safe: call from one thread (the app's main thread). [send] may block, so the app's
 * implementation should hand the post to a background thread.
 */
class PqExchange(
    private val provider: AgeProvider,
    private val myScalar: ByteArray,
    private val myHandle: String,
    private val pqIdentity: PqIdentity,
    private val trust: TrustStore,
    private val store: PqPeerStore,
    /** Delivers a sealed key message to the device [peer], by every path the app has. */
    private val send: (peer: String, payload: ByteArray) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    sealed class Event {
        /** The pair with [handle] is now post-quantum. */
        data class Ready(val handle: String) : Event()
        /** [handle] sent a different hybrid key than the one on record; the exchange started over. */
        data class KeyChanged(val handle: String) : Event()
        /** [handle] sent a different hybrid key and [allowKeyChange] said no. Nothing changed. */
        data class KeyChangeRefused(val handle: String) : Event()
    }

    var onEvent: (Event) -> Unit = {}

    /**
     * Whether a paired device may replace the hybrid key on record. The key message is tagged
     * under the X25519 pair key, so with "require post-quantum" on the app answers no: the two
     * devices then have to be paired again for a new key to be taken.
     */
    var allowKeyChange: () -> Boolean = { true }

    private val myPqId = PqPair.pqId(myHandle, pqIdentity.publicKey)
    private val lastStart = HashMap<String, Long>()

    /** True once the pair with [peer] is post-quantum: both secrets held and the peer has proven it. */
    fun isReady(peer: String): Boolean = store.get(peer)?.let { it.hasBoth && it.confirmed } ?: false

    /** The pair secret with [peer], or null until both encapsulations are in. */
    fun pairSecret(peer: String): ByteArray? = store.get(peer)?.let { secretOf(peer, it) }

    /** Where [peer] stands. Any thread. */
    fun mode(peer: String): PqMode {
        val rec = store.get(peer)
        return when {
            rec?.peerPq == null -> PqMode.CLASSIC
            rec.hasBoth && rec.confirmed -> PqMode.READY
            else -> PqMode.PENDING
        }
    }

    /** [peer]'s hybrid public key, or null if it never sent one. Any thread. */
    fun peerPq(peer: String): ByteArray? = store.get(peer)?.peerPq

    /** K5([info]) for the pair with [peer], or null until both encapsulations are in. Any thread. */
    fun k5(peer: String, info: String): ByteArray? {
        val secret = pairSecret(peer) ?: return null
        return runCatching { PqPair.k5(myScalar, myHandle, peer, secret, info) }.getOrNull()
    }

    /**
     * age-seal [plain] to [peer]'s hybrid key, or null if it never sent one (the caller then seals
     * to the age1 handle, as 4.x does). For the notices whose format did not change in v4.
     */
    fun sealToHybrid(peer: String, plain: String): ByteArray? {
        val peerPq = peerPq(peer) ?: return null
        return runCatching {
            val out = ByteArrayOutputStream()
            provider.encryptStream(listOf(provider.pqRecipient(peerPq)), ByteArrayInputStream(plain.toByteArray(Charsets.UTF_8)), out)
            out.toByteArray()
        }.getOrNull()
    }

    /** Drop everything held about [peer] (it was unpaired). */
    fun forget(peer: String) {
        store.remove(peer)
        lastStart.remove(peer)
    }

    /**
     * Start or nudge the exchange with a paired device: sends our current key message unless the
     * pair is already post-quantum. Safe to call often; without [force] it sends at most once a
     * minute per peer.
     */
    fun start(peer: String, force: Boolean = false) {
        if (peer == myHandle || !trust.isPinned(peer)) return
        if (isReady(peer)) return
        val t = now()
        val last = lastStart[peer]
        if (!force && last != null && t - last < START_INTERVAL_MS) return
        lastStart[peer] = t
        sendCurrent(peer)
    }

    /**
     * Feed one opened `RPG1` line. Anything that is not from a paired device, not for this device,
     * badly tagged, malformed or older than the last one accepted is dropped.
     */
    fun onMessage(plain: String) {
        val msg = runCatching { decode(plain) }.getOrNull() ?: return
        if (msg.to != myHandle || msg.from == myHandle || !trust.isPinned(msg.from)) return
        val key = runCatching { PeerKey.deriveFromHandles(myScalar, myHandle, msg.from, PqPair.KEY_MSG_INFO) }.getOrNull() ?: return
        if (!MessageDigest.isEqual(hmac(key, msg.body), msg.tag)) return
        if (!PqPair.isValidPublicKey(msg.pq)) return

        var rec = store.get(msg.from) ?: PqPeer()
        if (msg.atMs <= rec.lastAtMs) return                       // a replay, or out of order
        val wasReady = rec.hasBoth && rec.confirmed

        // A different hybrid key: the peer was restored or reinstalled. Start over with the new one.
        val known = rec.peerPq
        if (known != null && !known.contentEquals(msg.pq)) {
            if (!allowKeyChange()) {
                onEvent(Event.KeyChangeRefused(msg.from))
                return
            }
            rec = PqPeer(sentAtMs = rec.sentAtMs)
            onEvent(Event.KeyChanged(msg.from))
        }
        rec = rec.copy(peerPq = msg.pq, lastAtMs = msg.atMs)

        // Their encapsulation to our key. A message without one is an offer: the peer holds no
        // encapsulation for us (first contact, or it lost its record), so any secret we kept from
        // an earlier one is stale.
        if (msg.ct != null) {
            val ss = runCatching { PqPair.decap(pqIdentity, msg.ct) }.getOrNull()
            if (ss != null && !(rec.ssIn?.contentEquals(ss) ?: false)) rec = rec.copy(ssIn = ss, confirmed = false)
        } else if (rec.ssIn != null) {
            rec = rec.copy(ssIn = null, confirmed = false)
        }
        // Our encapsulation to theirs, made once per peer key.
        if (rec.ssOut == null) {
            val out = runCatching { PqPair.encap(msg.pq) }.getOrNull()
            if (out == null) { store.put(msg.from, rec); return }
            rec = rec.copy(ssOut = out.first, ctOut = out.second)
        }
        // Their proof that they hold the same pair secret.
        if (!rec.confirmed && msg.confirm != null) {
            val secret = secretOf(msg.from, rec)
            if (secret != null && MessageDigest.isEqual(confirmTag(msg.from, msg.from, myHandle, secret), msg.confirm)) {
                rec = rec.copy(confirmed = true)
            }
        }
        store.put(msg.from, rec)
        if (!wasReady && rec.hasBoth && rec.confirmed) onEvent(Event.Ready(msg.from))

        // Answer until the peer says it is done. A peer that reports itself confirmed needs nothing.
        if (!msg.peerConfirmed) sendCurrent(msg.from)
    }

    // ---- building and sending ----

    private fun sendCurrent(peer: String) {
        var rec = store.get(peer) ?: PqPeer()
        val peerPq = rec.peerPq
        if (peerPq != null && rec.ssOut == null) {
            val out = runCatching { PqPair.encap(peerPq) }.getOrNull() ?: return
            rec = rec.copy(ssOut = out.first, ctOut = out.second)
        }
        val atMs = maxOf(now(), rec.sentAtMs + 1)
        rec = rec.copy(sentAtMs = atMs)
        store.put(peer, rec)

        val secret = secretOf(peer, rec)
        val confirm = secret?.let { hex(confirmTag(peer, myHandle, peer, it)) } ?: ""
        val body = listOf(
            PREFIX, myHandle, peer, B64u.encode(pqIdentity.publicKey), rec.ctOut?.let { B64u.encode(it) } ?: "",
            atMs.toString(), confirm, if (rec.hasBoth && rec.confirmed) "1" else "0",
        ).joinToString("|")
        val key = runCatching { PeerKey.deriveFromHandles(myScalar, myHandle, peer, PqPair.KEY_MSG_INFO) }.getOrNull() ?: return
        val plain = body + "|" + hex(hmac(key, body))

        // Sealed to the hybrid key as soon as we have it, otherwise to the age1 handle.
        val recipient = runCatching {
            if (peerPq != null) provider.pqRecipient(peerPq) else provider.recipientFromString(peer)
        }.getOrNull() ?: return
        val out = ByteArrayOutputStream()
        provider.encryptStream(listOf(recipient), ByteArrayInputStream(plain.toByteArray(Charsets.UTF_8)), out)
        send(peer, out.toByteArray())
    }

    private fun secretOf(peer: String, rec: PqPeer): ByteArray? {
        val peerPq = rec.peerPq ?: return null
        val ssOut = rec.ssOut ?: return null
        val ssIn = rec.ssIn ?: return null
        return PqPair.pairSecret(myHandle, myPqId, ssOut, peer, PqPair.pqId(peer, peerPq), ssIn)
    }

    /** confirm = HMAC(K5("relaypony/pq/confirm/v1"), from "|" to), from the side that sends it. */
    private fun confirmTag(peer: String, from: String, to: String, secret: ByteArray): ByteArray =
        hmac(PqPair.k5(myScalar, myHandle, peer, secret, PqPair.CONFIRM_INFO), "$from|$to")

    // ---- parsing ----

    private class Message(
        val from: String, val to: String, val pq: ByteArray, val ct: ByteArray?, val atMs: Long,
        val confirm: ByteArray?, val peerConfirmed: Boolean, val body: String, val tag: ByteArray,
    )

    private fun decode(plain: String): Message {
        val cut = plain.lastIndexOf('|')
        require(cut > 0) { "malformed key message" }
        val body = plain.substring(0, cut)
        val tagHex = plain.substring(cut + 1)
        require(tagHex.length == 64) { "bad tag" }
        val p = body.split("|")
        require(p.size == 8 && p[0] == PREFIX) { "not a key message" }
        require(p[1].startsWith("age1") && p[2].startsWith("age1")) { "bad handle" }
        val pq = B64u.decode(p[3])
        require(pq.size == PqIdentity.PUBLIC_KEY_BYTES) { "bad hybrid key" }
        val ct = if (p[4].isEmpty()) null else B64u.decode(p[4]).also { require(it.size == PqPair.CT_BYTES) { "bad encapsulation" } }
        val atMs = p[5].toLong()
        val confirm = if (p[6].isEmpty()) null else unhex(p[6]).also { require(it.size == 32) { "bad confirm" } }
        require(p[7] == "0" || p[7] == "1") { "bad state" }
        return Message(p[1], p[2], pq, ct, atMs, confirm, p[7] == "1", body, unhex(tagHex))
    }

    private fun hmac(key: ByteArray, text: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(text.toByteArray(Charsets.UTF_8))
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun unhex(s: String): ByteArray {
        require(s.length % 2 == 0) { "odd hex length" }
        return ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    companion object {
        const val PREFIX = "RPG1"
        /** How often [start] will re-send to one peer without being forced. */
        const val START_INTERVAL_MS = 60_000L
    }
}
