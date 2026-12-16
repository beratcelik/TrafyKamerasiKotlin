package tr.trafy.kamera.data.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class G711AudioTest {

    private val unoDescribe = """
        RTSP/1,0 200 OK
        CSeq: 2
        Content-Base: rtsp://0.0.0.0:8080/
        Content-Length: 120

        v=0
        m=video 0 RTP/AVP 26
        a=rtpmap:26 JPEG/90000
        a=control:streamid=0
        m=audio 1 RTP/AVP 8
        a=rtpmap:0 PCMA/8000
        a=control:streamid=1
    """.trimIndent().replace("\n", "\r\n")

    @Test
    fun unoAudioTrackIsALawDespiteItsPayloadNumber() {
        val track = G711Audio.parseTrack(unoDescribe, "rtsp://192.168.25.1:8080/?action=stream", "192.168.25.1")
        assertEquals(G711Audio.Track("rtsp://192.168.25.1:8080/streamid=1", G711Audio.Codec.A_LAW, 8000), track)
    }

    @Test
    fun codecFallsBackToTheStaticPayloadType() {
        val sdp = "m=video 0 RTP/AVP 26\na=control:v\nm=audio 0 RTP/AVP 0\na=control:a\n"
        val track = G711Audio.parseTrack(sdp, "rtsp://h:1/", "h")
        assertEquals(G711Audio.Codec.MU_LAW, track?.codec)
        assertEquals("rtsp://h:1/a", track?.controlUrl)
    }

    @Test
    fun undecodableOrMissingAudioIsNull() {
        val aac = "m=audio 0 RTP/AVP 97\na=rtpmap:97 MPEG4-GENERIC/16000\na=control:a\n"
        assertNull(G711Audio.parseTrack(aac, "rtsp://h:1/", "h"))
        assertNull(G711Audio.parseTrack("m=video 0 RTP/AVP 26\n", "rtsp://h:1/", "h"))
    }

    @Test
    fun decoderMatchesTheReference() {
        assertEquals(8, G711Audio.aLawToLinear(0xD5).toInt())
        assertEquals(-8, G711Audio.aLawToLinear(0x55).toInt())
        assertEquals(32256, G711Audio.aLawToLinear(0xAA).toInt())
        assertEquals(-32256, G711Audio.aLawToLinear(0x2A).toInt())
        assertEquals(0, G711Audio.muLawToLinear(0xFF).toInt())
        assertEquals(-32124, G711Audio.muLawToLinear(0x00).toInt())
        assertEquals(32124, G711Audio.muLawToLinear(0x80).toInt())
        val out = ShortArray(2)
        G711Audio.decode(byteArrayOf(0xD5.toByte(), 0x55), 0, 2, G711Audio.Codec.A_LAW, out)
        assertArrayEquals(shortArrayOf(8, -8), out)
    }

    @Test
    fun rtpPayloadSkipsCsrcsExtensionAndPadding() {
        val packet = intArrayOf(
            0xB1, 0x08, 0, 1, 0, 0, 0, 1, 0, 0, 0, 2,
            9, 9, 9, 9,
            0xBE, 0xDE, 0, 1, 7, 7, 7, 7,
            0x11, 0x22, 0x33,
            0, 2,
        ).map { it.toByte() }.toByteArray()
        assertEquals(24 to 3, G711Audio.rtpPayload(packet, packet.size))
        assertNull(G711Audio.rtpPayload(byteArrayOf(0x80.toByte(), 8, 0, 1), 4))
    }
}
