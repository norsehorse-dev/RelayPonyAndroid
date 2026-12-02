package com.relaypony.transport

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * The RelayPony wire protocol: length-prefixed, scheme-tagged frames. Cipher-agnostic — every
 * payload is opaque bytes the transport never interprets (architecture spec sections 2 and 6).
 *
 * Frame layout: [1 byte type][4 byte big-endian uint32 length][length bytes payload].
 *
 * Session order (one direction, sender -> receiver):
 *   HELLO, MANIFEST, (FILE_BEGIN, FILE_CHUNK*, FILE_END) per file, DONE.
 * ACK is reserved for the bidirectional flow added with the real socket transport in Phase 3.
 *
 * HELLO is the only structured frame and uses an explicit binary layout (no JSON), so the
 * transport needs no serialization dependency:
 *   [1 byte wireVersion][1 byte schemeId][2 byte u16 nameLen][name UTF-8][2 byte u16 handleLen][handle UTF-8]
 *
 * THIS FORMAT IS FROZEN as of Phase 2. Any change must bump [WIRE_VERSION] and be treated as
 * breaking, including across the future PGPony reuse.
 */
object WireProtocol {
    const val WIRE_VERSION: Int = 1

    /** Highest wire version this build speaks. v1 is the frozen monologue; v2 adds the HELLO
     *  handshake (writeHelloV2 / readHello caps). Advertised as `mw`, and the acceptance ceiling
     *  in readHello. Bump THIS, not WIRE_VERSION, when teaching a new version. */
    const val MAX_WIRE_VERSION: Int = 2

    /** HELLO v2 capability bits (little-endian bitmask). Frozen for 2.0; new features take new bits. */
    const val CAP_WANT_ACK_FLOW: Int = 1 shl 0
    const val CAP_RESUME: Int = 1 shl 1
    const val CAP_SHA256: Int = 1 shl 2
    const val CAP_PATHS: Int = 1 shl 3

    /** Capabilities this build implements, offered in our HELLO v2. Zero for B2 (mechanism first);
     *  later phases OR their bit in as the feature lands. */
    const val LOCAL_CAPS: Int = 0

    const val HELLO: Byte = 0x01
    const val MANIFEST: Byte = 0x02
    const val FILE_BEGIN: Byte = 0x03
    const val FILE_CHUNK: Byte = 0x04
    const val FILE_END: Byte = 0x05
    const val ACK: Byte = 0x06       // reserved for the bidirectional flow in Phase 3
    const val DONE: Byte = 0x07

    /**
     * 4.0: a one-shot pairing message (PROTOCOL_v3 section 4.5). A connection whose first frame is
     * PAIR carries exactly one sealed PAIR_REQ or PAIR_ACK and is then closed; it never starts a
     * session. Only sent to a peer advertising [PR_KEY] / [Beacon.FLAG_PAIR], so a 3.x listener,
     * which would reject it as "expected HELLO", never sees one.
     */
    const val PAIR: Byte = 0x08

    /**
     * 4.0: the receiver's answer to a sender it won't take (PROTOCOL_v3 section 9.3), in place of
     * its HELLO. Payload `RPR1|<reason>`; the connection closes after it.
     */
    const val REFUSE: Byte = 0x09

    /** The marker that starts a HELLO sender tag tail (section 9.1). */
    val HELLO_AUTH_MAGIC: ByteArray = "RPH1".toByteArray(Charsets.US_ASCII)
    /** 5.0: the same tail under the v2 pair key family (PROTOCOL_v4.md section 6). */
    val HELLO_AUTH_MAGIC_V2: ByteArray = "RPH2".toByteArray(Charsets.US_ASCII)

    /** Magic, u64 time, 32-byte tag. */
    const val HELLO_AUTH_TAIL_BYTES: Int = 4 + 8 + 32

    /** Largest PAIR payload. Both pairing messages are age files well under this. */
    const val MAX_PAIR_PAYLOAD: Int = 16 * 1024

    /**
     * Largest payload accepted for any frame except MANIFEST (audit 2.1). The declared length is
     * checked before anything is allocated, so a peer can no longer make the receiver allocate
     * whatever a 4-byte length says. Senders emit FILE_CHUNK at 64 KiB, so 1 MiB leaves headroom
     * for other implementations without letting one frame become a memory hazard.
     */
    const val MAX_FRAME_PAYLOAD: Int = 1 shl 20

    /**
     * Largest MANIFEST payload. The manifest grows with the file count (roughly 100-150 bytes per
     * entry once age-encrypted), so it gets its own, larger ceiling to fit
     * [MAX_MANIFEST_ENTRIES]-sized group sends.
     */
    const val MAX_MANIFEST_PAYLOAD: Int = 4 shl 20

    /** Most files one manifest may list. Enforced by the session layer after decrypting it. */
    const val MAX_MANIFEST_ENTRIES: Int = 10_000

    /** The payload ceiling for a frame of [type]. */
    fun maxPayloadFor(type: Byte): Int = when (type) {
        MANIFEST -> MAX_MANIFEST_PAYLOAD
        PAIR -> MAX_PAIR_PAYLOAD
        else -> MAX_FRAME_PAYLOAD
    }

    /** Discovery TXT key for the highest wire version a build speaks (wire v2 prep). */
    const val MW_KEY = "mw"

    /** Discovery TXT key, value "1": this listener accepts a [PAIR] frame (4.0). */
    const val PR_KEY = "pr"

    /**
     * Parse a peer's advertised max wire version from the discovery TXT record. Absent or
     * malformed reads as 1, which is exactly right for every build that predates the key.
     */
    fun parseMaxWire(raw: String?): Int {
        val value = raw?.toIntOrNull() ?: return 1
        return if (value >= 1) value else 1
    }

    class WireException(message: String) : Exception(message)

    class Frame(val type: Byte, val payload: ByteArray)
    class Hello(
        val version: Int,
        val schemeId: Byte,
        val deviceName: String,
        val recipientHandle: String,
        /** Capability bitmask from a v2 HELLO; 0 for a v1 HELLO (no caps tail). */
        val caps: Int = 0,
        /** The sender tag tail (section 9.1), or null when the HELLO carries none. */
        val auth: HelloAuthTail? = null,
    )

    /** A HELLO sender tag as read: the time and tag, and the exact bytes they cover. */
    class HelloAuthTail(
        val timeMs: Long,
        val tag: ByteArray,
        val body: ByteArray,
        /** 1 for an `RPH1` tail (X25519 pair key), 2 for `RPH2` (the post-quantum pair key, 5.0). */
        val version: Int = 1,
    )

    fun writeFrame(out: OutputStream, type: Byte, payload: ByteArray) {
        val max = maxPayloadFor(type)
        if (payload.size > max) throw WireException("refusing to send a ${payload.size}-byte frame (limit $max for type $type)")
        out.write(type.toInt() and 0xff)
        writeU32(out, payload.size)
        out.write(payload)
    }

    /** Read a frame, or null at clean EOF (nothing left to read). */
    fun readFrame(input: InputStream): Frame? {
        val t = input.read()
        if (t < 0) return null
        val len = readU32(input)
        val type = t.toByte()
        if (len < 0) throw WireException("frame length out of range")
        val max = maxPayloadFor(type)
        if (len > max) throw WireException("frame too large: $len bytes (limit $max for type $type)")
        val payload = readFully(input, len)
        if (payload.size != len) throw WireException("truncated frame: wanted $len, got ${payload.size}")
        return Frame(type, payload)
    }

    /**
     * Write a v1 HELLO. [authTail], when given, is called with the finished body and returns the
     * sender tag tail to append (section 9.1).
     */
    fun writeHello(
        out: OutputStream,
        schemeId: Byte,
        deviceName: String,
        recipientHandle: String,
        authTail: ((ByteArray) -> ByteArray)? = null,
    ) {
        val name = deviceName.toByteArray(Charsets.UTF_8)
        val handle = recipientHandle.toByteArray(Charsets.UTF_8)
        val body = ByteArrayOutputStream()
        body.write(WIRE_VERSION and 0xff)
        body.write(schemeId.toInt() and 0xff)
        writeU16(body, name.size)
        body.write(name)
        writeU16(body, handle.size)
        body.write(handle)
        writeFrame(out, HELLO, withTail(body.toByteArray(), authTail))
    }

    private fun withTail(body: ByteArray, authTail: ((ByteArray) -> ByteArray)?): ByteArray =
        if (authTail == null) body else body + authTail(body)

    /** Write a v2 HELLO: the v1 body plus a `[u16 capsLen][caps]` tail (caps little-endian, byte 0
     *  first). Used only once both sides are known to speak v2; a v1 peer never sees this. */
    fun writeHelloV2(
        out: OutputStream,
        schemeId: Byte,
        deviceName: String,
        recipientHandle: String,
        caps: Int,
        authTail: ((ByteArray) -> ByteArray)? = null,
    ) {
        val name = deviceName.toByteArray(Charsets.UTF_8)
        val handle = recipientHandle.toByteArray(Charsets.UTF_8)
        val body = ByteArrayOutputStream()
        body.write(MAX_WIRE_VERSION and 0xff)
        body.write(schemeId.toInt() and 0xff)
        writeU16(body, name.size)
        body.write(name)
        writeU16(body, handle.size)
        body.write(handle)
        writeU16(body, 2)                       // capsLen
        body.write(caps and 0xff)               // byte 0 (low)
        body.write((caps ushr 8) and 0xff)      // byte 1 (high)
        writeFrame(out, HELLO, withTail(body.toByteArray(), authTail))
    }

    fun readHello(input: InputStream): Hello {
        val frame = readFrame(input) ?: throw WireException("expected HELLO, got EOF")
        if (frame.type != HELLO) throw WireException("expected HELLO frame, got type ${frame.type}")
        return parseHello(frame.payload)
    }

    /** Parse a HELLO payload (the frame already read). */
    fun parseHello(p: ByteArray): Hello {
        var i = 0
        fun u8(): Int {
            if (i >= p.size) throw WireException("HELLO truncated")
            return p[i++].toInt() and 0xff
        }
        fun u16(): Int = (u8() shl 8) or u8()
        fun take(n: Int): ByteArray {
            if (i + n > p.size) throw WireException("HELLO truncated")
            val b = p.copyOfRange(i, i + n); i += n; return b
        }
        val version = u8()
        if (version < 1 || version > MAX_WIRE_VERSION) {
            // The version byte is enforced. Trailing HELLO bytes past the caps tail stay ignored
            // (pinned by tests) so a future version can append more.
            throw WireException("unsupported wire version $version (this build speaks up to $MAX_WIRE_VERSION)")
        }
        val scheme = u8().toByte()
        val name = String(take(u16()), Charsets.UTF_8)
        val handle = String(take(u16()), Charsets.UTF_8)

        // v2+: a [u16 capsLen][caps] tail follows. Parse the first two caps bytes as the
        // little-endian bitmask, ignore any beyond, and tolerate the tail being absent.
        var caps = 0
        if (version >= 2 && i + 2 <= p.size) {
            val capsLen = u16()
            val available = minOf(capsLen, p.size - i)
            if (available >= 1) caps = p[i].toInt() and 0xff
            if (available >= 2) caps = caps or ((p[i + 1].toInt() and 0xff) shl 8)
            i += available
        }

        // 4.0: a sender tag tail may follow (section 9.1). Anything else trailing stays ignored.
        var auth: HelloAuthTail? = null
        if (p.size - i >= HELLO_AUTH_TAIL_BYTES) {
            val magic = p.copyOfRange(i, i + 4)
            val tailVersion = when {
                magic.contentEquals(HELLO_AUTH_MAGIC) -> 1
                magic.contentEquals(HELLO_AUTH_MAGIC_V2) -> 2
                else -> 0
            }
            if (tailVersion != 0) {
                var t = 0L
                for (k in 0 until 8) t = (t shl 8) or (p[i + 4 + k].toLong() and 0xff)
                auth = HelloAuthTail(t, p.copyOfRange(i + 12, i + 44), p.copyOfRange(0, i), tailVersion)
            }
        }
        return Hello(version, scheme, name, handle, caps, auth)
    }

    /** The REFUSE payload for [reason]. */
    fun refusePayload(reason: String): ByteArray = "RPR1|$reason".toByteArray(Charsets.UTF_8)

    /** The reason in a REFUSE payload, or "unknown" if it isn't one. */
    fun refuseReason(payload: ByteArray): String {
        val s = String(payload, Charsets.UTF_8)
        return if (s.startsWith("RPR1|")) s.removePrefix("RPR1|") else "unknown"
    }

    // --- byte helpers ---

    internal fun readFully(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) break
            off += r
        }
        return if (off == n) buf else buf.copyOf(off)
    }

    private fun writeU32(out: OutputStream, v: Int) {
        out.write((v ushr 24) and 0xff)
        out.write((v ushr 16) and 0xff)
        out.write((v ushr 8) and 0xff)
        out.write(v and 0xff)
    }

    /** Reads a big-endian u32. A value of 2^31 or more comes back negative; [readFrame] rejects
     *  that before allocating, so callers must range-check the result. */
    private fun readU32(input: InputStream): Int {
        val b = readFully(input, 4)
        if (b.size != 4) throw WireException("EOF reading frame length")
        return ((b[0].toInt() and 0xff) shl 24) or
            ((b[1].toInt() and 0xff) shl 16) or
            ((b[2].toInt() and 0xff) shl 8) or
            (b[3].toInt() and 0xff)
    }

    private fun writeU16(out: OutputStream, v: Int) {
        out.write((v ushr 8) and 0xff)
        out.write(v and 0xff)
    }
}
