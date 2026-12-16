package tr.trafy.kamera.data.media

/**
 * The Trafy Uno streams a recorded clip's sound as G.711 over RTP beside the
 * MJPEG video. Without this, the sound was only heard from the camera's own
 * speaker (report #46). Pure JVM code so it can be unit-tested; mirrored in
 * iOS `G711Audio.swift`.
 */
object G711Audio {

    enum class Codec { A_LAW, MU_LAW }

    /** An RTSP audio track the phone can play: where to SETUP it and how to decode it. */
    data class Track(val controlUrl: String, val codec: Codec, val sampleRate: Int)

    /**
     * The SDP's audio track, if it offers one the phone can decode. The Uno's
     * SDP contradicts itself (`m=audio 1 RTP/AVP 8` with `a=rtpmap:0 PCMA/8000`),
     * so the encoding name wins over the number.
     */
    fun parseTrack(sdp: String, requestUrl: String, host: String): Track? {
        val lines = sdp.lines().map { it.trim() }
        val start = lines.indexOfFirst { it.startsWith("m=audio ") }
        if (start < 0) return null
        val section = mutableListOf(lines[start])
        for (line in lines.drop(start + 1)) {
            if (line.startsWith("m=")) break
            section += line
        }

        var codec: Codec? = null
        var sampleRate = 8000
        for (line in section) {
            if (!line.startsWith("a=rtpmap:")) continue
            // "0 PCMA/8000" → encoding "PCMA", clock 8000.
            val encoding = line.substringAfter("a=rtpmap:").trim()
                .split(' ').getOrNull(1)?.split('/') ?: continue
            val named = codecForName(encoding[0]) ?: continue
            codec = named
            encoding.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }?.let { sampleRate = it }
        }
        if (codec == null) {
            // No usable rtpmap: fall back to the static payload type.
            codec = when (section[0].split(' ').getOrNull(3)?.toIntOrNull()) {
                8 -> Codec.A_LAW
                0 -> Codec.MU_LAW
                else -> null
            }
        }
        val resolvedCodec = codec ?: return null
        val control = section.lastOrNull { it.startsWith("a=control:") }
            ?.substringAfter("a=control:")?.trim() ?: return null

        val base = sdp.lines().firstOrNull { it.startsWith("Content-Base:", ignoreCase = true) }
            ?.substringAfter(":")?.trim() ?: requestUrl
        val url = if (control.startsWith("rtsp://")) control else "${base.trimEnd('/')}/$control"
        return Track(url.replace("://0.0.0.0:", "://$host:"), resolvedCodec, sampleRate)
    }

    private fun codecForName(name: String): Codec? = when (name.uppercase()) {
        "PCMA" -> Codec.A_LAW
        "PCMU" -> Codec.MU_LAW
        else -> null
    }

    /**
     * The payload of an RTP datagram (RFC 3550), skipping CSRCs, a header
     * extension and padding, as (offset, length) into [packet]. Null if too short.
     */
    fun rtpPayload(packet: ByteArray, length: Int): Pair<Int, Int>? {
        if (length < 12) return null
        val first = packet[0].toInt() and 0xFF
        var start = 12 + (first and 0x0F) * 4
        if (first and 0x10 != 0) {
            if (length < start + 4) return null
            val words = ((packet[start + 2].toInt() and 0xFF) shl 8) or (packet[start + 3].toInt() and 0xFF)
            start += 4 + words * 4
        }
        var end = length
        if (first and 0x20 != 0) end -= packet[length - 1].toInt() and 0xFF
        return if (start < end) start to (end - start) else null
    }

    /** One 16-bit sample per byte. */
    fun decode(bytes: ByteArray, offset: Int, length: Int, codec: Codec, out: ShortArray) {
        val table = if (codec == Codec.A_LAW) A_LAW else MU_LAW
        for (i in 0 until length) out[i] = table[bytes[offset + i].toInt() and 0xFF]
    }

    /** ITU-T G.711 reference decoder (`g711.c`). */
    fun aLawToLinear(value: Int): Short {
        val a = value xor 0x55
        var t = (a and 0x0F) shl 4
        when (val segment = (a and 0x70) shr 4) {
            0 -> t += 8
            1 -> t += 0x108
            else -> t = (t + 0x108) shl (segment - 1)
        }
        return (if (a and 0x80 != 0) t else -t).toShort()
    }

    fun muLawToLinear(value: Int): Short {
        val bias = 0x84
        val u = value.inv() and 0xFF
        val t = (((u and 0x0F) shl 3) + bias) shl ((u and 0x70) shr 4)
        return (if (u and 0x80 != 0) bias - t else t - bias).toShort()
    }

    private val A_LAW = ShortArray(256) { aLawToLinear(it) }
    private val MU_LAW = ShortArray(256) { muLawToLinear(it) }
}
