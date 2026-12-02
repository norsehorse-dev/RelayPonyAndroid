package com.relaypony.session.wan

import com.ponydirect.PonyDirectSignal
import com.ponydirect.PonyDirectSignaling
import com.ponydirect.PonyDirectWan
import com.relaypony.session.pairing.PeerRoute
import com.relaypony.transport.SignalBlob
import java.util.concurrent.atomic.AtomicInteger

/** Relay endpoint config. Overridable for self-hosting. */
object RelayConfig {
    @Volatile
    var baseUrl: String = "https://relaypony.app"
}

/**
 * Relay-backed signaling: seals each [SignalBlob] and posts it to the peer's private inbox on the
 * peer's relay. The relay only brokers the handshake; the file transfer is peer-to-peer over the
 * punched socket unless the relay-forward fallback is needed, and even then it only carries
 * ciphertext.
 *
 * 5.0 sends nothing in the clear and nothing to an `age1` handle address (PROTOCOL_v4.md section
 * 7). A peer with no known inbox can't be reached over the internet until it is paired again.
 */
class RelaySignaling(
    private val selfHandle: String,
    /** Seals an outgoing blob ([SealedSignal.seal]). */
    private val sealer: (SignalBlob) -> ByteArray,
    /** The peer's private inbox and relay, when known (PROTOCOL_v3.md section 5.1). */
    private val route: (String) -> PeerRoute?,
    /** Posts raw bytes to a mailbox on a relay (normalized relay, inbox id, payload). */
    private val mboxSender: (String, String, ByteArray) -> Unit,
) : PonyDirectSignaling {

    private val sentN = AtomicInteger(0)
    private val errN = AtomicInteger(0)
    /** Live relay counters for on-device diagnostics. */
    val stats: String get() = "relay: sent=${sentN.get()} err=${errN.get()}"

    override fun sendSignal(signal: PonyDirectSignal, peerID: String) {
        val kind = when (signal.kind) {
            PonyDirectSignal.Kind.OFFER -> SignalBlob.Kind.OFFER
            PonyDirectSignal.Kind.ANSWER -> SignalBlob.Kind.ANSWER
            PonyDirectSignal.Kind.ICE -> SignalBlob.Kind.ICE
        }
        val candidates = if (signal.kind == PonyDirectSignal.Kind.ICE)
            listOfNotNull(signal.candidate) else signal.candidates
        val blob = SignalBlob(kind, selfHandle, peerID, signal.sessionNonce, candidates)
        val sealed = runCatching { sealer(blob) }.getOrNull()
        if (sealed == null || !sendRaw(peerID, sealed)) errN.incrementAndGet()
    }

    /**
     * Post an already-sealed message (an inbox announcement, say) to [peerID]'s inbox. False when
     * no inbox is known for it or the relay didn't take it. Blocking.
     */
    fun sendRaw(peerID: String, sealed: ByteArray): Boolean {
        val r = route(peerID) ?: return false
        val ok = runCatching { mboxSender(r.relay, r.inboxId, sealed) }.isSuccess
        if (ok) sentN.incrementAndGet()
        return ok
    }

    /** Hand an unsealed and authenticated blob to the path. Refuses one not addressed here. */
    fun importSignal(b: SignalBlob, wan: PonyDirectWan) {
        require(b.to == selfHandle) { "blob addressed to ${b.to}, not this device" }
        val signal = when (b.kind) {
            SignalBlob.Kind.ICE ->
                PonyDirectSignal(PonyDirectSignal.Kind.ICE, candidate = b.candidates.firstOrNull())
            SignalBlob.Kind.OFFER ->
                PonyDirectSignal(PonyDirectSignal.Kind.OFFER, candidates = b.candidates, sessionNonce = b.sessionNonce)
            SignalBlob.Kind.ANSWER ->
                PonyDirectSignal(PonyDirectSignal.Kind.ANSWER, candidates = b.candidates, sessionNonce = b.sessionNonce)
        }
        wan.handleSignal(signal, b.from)
    }
}
