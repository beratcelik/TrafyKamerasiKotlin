package tr.trafy.kamera.data.media

import android.content.ContextWrapper
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tr.trafy.kamera.data.settings.HiDvrSettingsRepository
import java.net.InetSocketAddress
import java.util.Collections

/**
 * Report #39 (Trafy Dos not recording). Drives [HiDvrRecordingWatch] and the
 * HiSilicon format sequence against a fake `/cgi-bin/hisnet` server that
 * answers in the cam's `var key="value";` format.
 */
class HiDvrRecordingWatchTest {

    /** Minimal HiSilicon CGI emulation. */
    private class FakeCam {
        @Volatile var running = "true"
        @Volatile var sdstatus = "1"
        @Volatile var startTakesEffect = true
        @Volatile var hasWorkstate = true
        @Volatile var formatBody = "SvrFuncResult=\"0\"\n"
        /** How many `start` requests the cam refuses with "sd is not ready" (report #47). */
        @Volatile var notReadyStarts = 0
        /** How many getdirfilelist calls for norm answer -2222 before the real list. */
        @Volatile var normListRejections = 0
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/cgi-bin/hisnet/") { ex ->
                val cgi = ex.requestURI.path.substringAfterLast('/')
                val query = ex.requestURI.rawQuery.orEmpty()
                calls += if (query.isEmpty()) cgi else "$cgi?$query"
                val (code, body) = when (cgi) {
                    "getworkstate.cgi" -> if (hasWorkstate) 200 to
                        "var workmode=\"NORM_REC\";\nvar running=\"$running\";\nvar emrrecord=\"false\";\n"
                        else 404 to ""
                    "getsdstatus.cgi" -> 200 to
                        "var sdstatus=\"$sdstatus\";\nvar sdfreespace=\"1200 MB\";\nvar sdtotalspace=\"59600 MB\";\n"
                    "workmodecmd.cgi" -> when {
                        query.endsWith("cmd=start") && notReadyStarts > 0 -> {
                            notReadyStarts--
                            200 to "SvrFuncResult=\"sd is not ready\"\nSvrFuncResult=\"-1\"\n"
                        }
                        else -> {
                            if (query.endsWith("cmd=start") && startTakesEffect) running = "true"
                            if (query.endsWith("cmd=stop")) running = "false"
                            200 to "SvrFuncResult=\"0\"\n"
                        }
                    }
                    "sdcommand.cgi" -> 200 to formatBody
                    "client.cgi" -> 200 to "SvrFuncResult=\"0\"\n"
                    "getdircapability.cgi" -> 200 to "var capability=\"emr,norm,photo,\";"
                    "getdirfilecount.cgi" -> 200 to
                        if (query.contains("-dir=norm")) "var count=\"1\";" else "var count=\"0\";"
                    "getdirfilelist.cgi" -> if (normListRejections > 0) {
                        normListRejections--
                        200 to "SvrFuncResult=\"-2222\""
                    } else 200 to "sd//norm/2026_12_07_113255_00.MP4;"
                    else -> 404 to ""
                }
                val bytes = body.toByteArray()
                ex.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
                ex.close()
            }
            start()
        }
        val ip get() = "127.0.0.1:${server.address.port}"
        fun sent(cmd: String) = calls.count { it == "workmodecmd.cgi?&-cmd=$cmd" }
    }

    private lateinit var cam: FakeCam

    @Before fun setUp() {
        cam = FakeCam()
        HiDvrRecordingWatch.clear()
    }

    @After fun tearDown() {
        cam.server.stop(0)
        HiDvrRecordingWatch.clear()
    }

    private fun check(attempts: Int = 2) = runBlocking {
        HiDvrRecordingWatch.check(cam.ip, clientIp = "127.0.0.1", verifyAttempts = attempts)
        HiDvrRecordingWatch.issue.value
    }

    @Test fun `recording cam is left alone`() {
        assertNull(check())
        assertEquals(0, cam.sent("start"))
    }

    @Test fun `idle cam is started and no notice is shown`() {
        cam.running = "false"
        assertNull(check())
        assertEquals(1, cam.sent("start"))
        assertEquals("true", cam.running)
    }

    @Test fun `cam that won't start with a mounted card says not recording`() {
        cam.running = "false"
        cam.startTakesEffect = false
        assertEquals(RecordingIssue.NOT_RECORDING, check())
        assertEquals(1, cam.sent("start"))
    }

    @Test fun `cam that won't start with a bad card blames the card`() {
        cam.running = "false"
        cam.startTakesEffect = false
        cam.sdstatus = "4"
        assertEquals(RecordingIssue.SD_CARD_ERROR, check())
    }

    @Test fun `missing card is reported without sending start`() {
        cam.running = "false"
        cam.sdstatus = "0"
        assertEquals(RecordingIssue.NO_SD_CARD, check())
        assertEquals(0, cam.sent("start"))
    }

    @Test fun `missing card is reported even when the cam claims to be recording`() {
        // Trafy Dos (HiCV610 fw 1.0.1.3) with its card pulled: running="true".
        cam.running = "true"
        cam.sdstatus = "0"
        assertEquals(RecordingIssue.NO_SD_CARD, check())
        assertEquals(0, cam.sent("start"))
    }

    // ── Report #47: a card the cam can't use ("sd is not ready") ──────────

    @Test fun `cam answer sd is not ready is recognised`() {
        assertTrue(HiDvrMediaRepository.isCardNotReady("SvrFuncResult=\"sd is not ready\"\nSvrFuncResult=\"-1\"\n"))
        assertFalse(HiDvrMediaRepository.isCardNotReady("Success"))
        assertFalse(HiDvrMediaRepository.isCardNotReady("SvrFuncResult=\"-1\"\n"))
    }

    @Test fun `start refused over the card raises the card notice`() = runBlocking {
        cam.notReadyStarts = 100
        assertFalse(HiDvrMediaRepository().startRecording(cam.ip))
        assertEquals(RecordingIssue.SD_CARD_ERROR, HiDvrRecordingWatch.issue.value)
    }

    @Test fun `accepted start raises nothing`() = runBlocking {
        assertTrue(HiDvrMediaRepository().startRecording(cam.ip))
        assertNull(HiDvrRecordingWatch.issue.value)
    }

    @Test fun `cam that claims to record with an odd card is asked and blamed when it refuses`() {
        // The Dos of report #47: running="true", yet every start is refused.
        cam.sdstatus = "4"
        cam.notReadyStarts = 100
        assertEquals(RecordingIssue.SD_CARD_ERROR, check(attempts = 2))
        assertEquals(2, cam.sent("start"))
    }

    @Test fun `cam that claims to record with an odd card is left alone when it accepts start`() {
        cam.sdstatus = "4"
        assertNull(check())
        assertEquals(1, cam.sent("start"))
    }

    @Test fun `card notice survives a recheck while the cam still refuses start`() {
        cam.notReadyStarts = 100
        HiDvrRecordingWatch.noteCardNotReady()
        assertEquals(RecordingIssue.SD_CARD_ERROR, check())
    }

    @Test fun `card notice clears once the cam accepts start again`() {
        HiDvrRecordingWatch.noteCardNotReady()
        assertNull(check())
        assertEquals(1, cam.sent("start"))
    }

    @Test fun `missing card notice is not replaced by a refused start`() = runBlocking {
        cam.sdstatus = "0"
        assertEquals(RecordingIssue.NO_SD_CARD, check())
        cam.notReadyStarts = 100
        HiDvrMediaRepository().startRecording(cam.ip)
        assertEquals(RecordingIssue.NO_SD_CARD, HiDvrRecordingWatch.issue.value)
    }

    @Test fun `idle cam whose card is still mounting is asked again until it records`() {
        cam.running = "false"
        cam.notReadyStarts = 1
        assertNull(check(attempts = 3))
        assertEquals(2, cam.sent("start"))
    }

    @Test fun `idle cam that keeps refusing start blames the card`() {
        cam.running = "false"
        cam.notReadyStarts = 100
        assertEquals(RecordingIssue.SD_CARD_ERROR, check(attempts = 2))
    }

    @Test fun `firmware without getworkstate gets no start and no notice`() {
        cam.hasWorkstate = false
        assertNull(check())
        assertEquals(0, cam.sent("start"))
    }

    @Test fun `notice clears once the cam records again`() {
        cam.running = "false"
        cam.startTakesEffect = false
        assertEquals(RecordingIssue.NOT_RECORDING, check())
        cam.startTakesEffect = true
        assertNull(check())
    }

    @Test fun `a deliberate pause mid-check is not reported as a fault`() = runBlocking {
        cam.running = "false"
        cam.startTakesEffect = false
        val job = async {
            HiDvrRecordingWatch.check(cam.ip, clientIp = "127.0.0.1", verifyAttempts = 4)
        }
        delay(500)
        HiDvrRecordingWatch.notePaused()   // e.g. the user opened Live
        job.await()
        assertNull(HiDvrRecordingWatch.issue.value)
    }

    @Test fun `card status parses state and space`() = runBlocking {
        cam.sdstatus = "1"
        val sd = HiDvrMediaRepository().sdCardStatus(cam.ip)!!
        assertEquals(HiDvrMediaRepository.SdCardState.OK, sd.state)
        assertEquals(59600L, sd.totalMb)
        assertEquals(1200L, sd.freeMb)
    }

    @Test fun `listing rejected once is retried after re-registering`() = runBlocking {
        cam.normListRejections = 1
        val files = HiDvrMediaRepository().fetchVideos(cam.ip, clientIp = "127.0.0.1")
        assertEquals(listOf("2026_12_07_113255_00.MP4"), files.map { it.name })
    }

    @Test(expected = java.io.IOException::class)
    fun `listing that stays rejected is an error, not an empty card`() {
        // Uno Pro right after a format: count=1 in norm, getdirfilelist -2222.
        cam.normListRejections = 10
        runBlocking { HiDvrMediaRepository().fetchVideos(cam.ip, clientIp = "127.0.0.1") }
    }

    @Test fun `format stops, waits, sends sdcommand, then restarts recording`() = runBlocking {
        val repo = HiDvrSettingsRepository(object : ContextWrapper(null) {})
        val started = System.currentTimeMillis()
        val result = repo.formatSdCard(cam.ip)
        val elapsed = System.currentTimeMillis() - started
        assertEquals(HiDvrSettingsRepository.FormatResult.OK, result)
        val cmds = cam.calls.toList()
        assertEquals(
            listOf("workmodecmd.cgi?&-cmd=stop", "sdcommand.cgi?&-format", "workmodecmd.cgi?&-cmd=start"),
            cmds,
        )
        assertFalse("must never call the non-existent format.cgi", cmds.any { it.startsWith("format.cgi") })
        assertTrue("waits 8 s between stop and format, took $elapsed ms", elapsed >= 8_000)
        assertEquals("true", cam.running)
    }

    @Test fun `format rejected by the cam is reported as a failure and recording resumes`() = runBlocking {
        cam.formatBody = "SvrFuncResult=\"-1\"\n"
        val repo = HiDvrSettingsRepository(object : ContextWrapper(null) {})
        assertEquals(HiDvrSettingsRepository.FormatResult.REJECTED, repo.formatSdCard(cam.ip))
        assertEquals(1, cam.sent("start"))
    }
}
