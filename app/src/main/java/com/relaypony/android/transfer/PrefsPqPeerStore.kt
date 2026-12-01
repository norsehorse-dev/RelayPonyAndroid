package com.relaypony.android.transfer

import android.content.Context
import com.relaypony.session.pairing.PqPeer
import com.relaypony.session.pairing.PqPeerStore

/**
 * Each paired device's post-quantum key exchange state (PROTOCOL_v4.md section 4): its hybrid
 * public key and the two shared secrets the pair key is built from. The secrets are as sensitive
 * as the identity, so every record is encrypted with the same Keystore key that wraps it, and only
 * ciphertext reaches SharedPreferences. Kept apart from [PrefsTrustStore] so the pinned model is
 * unchanged.
 *
 * Records are cached in memory after the first read: discovery asks "is this pair post-quantum?"
 * every few seconds, and a Keystore decrypt per ask would be wasteful.
 */
class PrefsPqPeerStore(context: Context, private val box: KeystoreIdentityStore) : PqPeerStore {
    private val prefs = context.applicationContext.getSharedPreferences("relaypony_pq_peers", Context.MODE_PRIVATE)
    private val cache = HashMap<String, PqPeer>()
    private var loaded = false

    private fun load() {
        if (loaded) return
        loaded = true
        for ((handle, value) in prefs.all) {
            val stored = value as? String ?: continue
            runCatching { PqPeer.decode(box.open(stored)) }.getOrNull()?.let { cache[handle] = it }
        }
    }

    @Synchronized override fun get(handle: String): PqPeer? { load(); return cache[handle] }

    @Synchronized override fun put(handle: String, peer: PqPeer) {
        load()
        cache[handle] = peer
        prefs.edit().putString(handle, box.seal(peer.encode())).apply()
    }

    @Synchronized override fun remove(handle: String) {
        load()
        cache.remove(handle)
        prefs.edit().remove(handle).apply()
    }

    @Synchronized override fun all(): Map<String, PqPeer> { load(); return HashMap(cache) }
}
