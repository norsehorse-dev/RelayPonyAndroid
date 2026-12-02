package com.relaypony.session.wan

import com.ponydirect.PonyDirectKeyProvider
import com.relaypony.crypto.PeerKey
import com.relaypony.crypto.PqPair
import com.relaypony.session.pairing.PqLink

/**
 * Feeds PonyDirect the per-peer key derived from RelayPony's own pairing material: this device's age
 * X25519 secret and the peer's pinned age1 handle (the peerID PonyDirect passes here). No new secret
 * and no re-pairing; the derivation and its cross-platform vector live in [PeerKey].
 *
 * 5.0 (PROTOCOL_v4.md section 6): once the pair holds its post-quantum secret the key is
 * K5("relaypony/ponydirect/peerkey/v2") instead. Both devices hold the secret before either one
 * will start a transfer, so they always pick the same key.
 */
class PonyPeerKeyProvider(
    private val myScalar: ByteArray,
    private val myHandle: String,
    private val pq: PqLink = PqLink.NONE,
) : PonyDirectKeyProvider {
    override fun pairKey(peerID: String): ByteArray? =
        pq.k5(peerID, PqPair.PEERKEY_INFO)
            ?: runCatching { PeerKey.deriveFromHandles(myScalar, myHandle, peerID) }.getOrNull()
}
