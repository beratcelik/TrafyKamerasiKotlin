package tr.trafy.kamera.data.report

import android.content.Context
import android.content.ContextWrapper
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** "Your report was fixed": local store + news rules (docs/mobile-reports-api.md "Rapor durumu"). */
class ReportTrackerTest {

    private lateinit var dir: File
    private lateinit var ctx: Context

    @Before fun setUp() {
        dir = Files.createTempDirectory("tracker").toFile()
        ctx = object : ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getApplicationContext(): Context = this
        }
        ReportTracker.resetForTest()
    }

    @After fun tearDown() {
        ReportTracker.resetForTest()
        dir.deleteRecursively()
    }

    private fun payload(id: String, type: String = "bug", text: String = "Kart biçimlendirilmiyor") =
        JSONObject().put("clientReportId", id).put("reportType", type).put("description", text)

    private fun row(id: String, status: String, message: String? = null, fixed: String? = null, at: String) =
        JSONObject().put("id", id).put("publicStatus", status).put("duplicate", false)
            .put("message", message ?: JSONObject.NULL).put("fixedInVersion", fixed ?: JSONObject.NULL)
            .put("updatedAt", at)

    @Test fun `delivered feedback is tracked, crashes are not`() {
        ReportTracker.recordDelivered(ctx, payload("a1b2c3d4-1"))
        ReportTracker.recordDelivered(ctx, payload("a1b2c3d4-2", type = "crash"))
        ReportTracker.recordDelivered(ctx, payload("a1b2c3d4-1"))   // retry: no duplicate
        val list = ReportTracker.load(ctx)
        assertEquals(listOf("a1b2c3d4-1"), list.map { it.id })
        assertEquals("Kart biçimlendirilmiyor", list.single().title)
    }

    @Test fun `a received report with no message is not news`() {
        ReportTracker.recordDelivered(ctx, payload("id-000001"))
        val r = ReportTracker.applyServerStatus(ctx, listOf(row("id-000001", "received", at = "2026-12-08T09:00:00Z")), 1L).single()
        assertFalse(r.hasNews)
    }

    @Test fun `a resolution or a message is news until seen, then again when it changes`() {
        ReportTracker.recordDelivered(ctx, payload("id-000002"))
        var r = ReportTracker.applyServerStatus(ctx, listOf(row("id-000002", "resolved", "Çözdük", "1.6.22", "2026-12-08T09:10:00Z")), 2L).single()
        assertTrue(r.hasNews)
        ReportTracker.markSeen(ctx, listOf("id-000002"))
        r = ReportTracker.records.value.single()
        assertFalse(r.hasNews)
        assertFalse(r.seenSynced)
        r = ReportTracker.applyServerStatus(ctx, listOf(row("id-000002", "resolved", "Çözdük, güncelleyin", "1.6.22", "2026-12-08T10:00:00Z")), 3L).single()
        assertTrue(r.hasNews)
    }

    @Test fun `wont_fix without a message stays quiet`() {
        ReportTracker.recordDelivered(ctx, payload("id-000003"))
        val r = ReportTracker.applyServerStatus(ctx, listOf(row("id-000003", "wont_fix", at = "2026-12-08T09:20:00Z")), 4L).single()
        assertFalse(r.hasNews)
    }

    @Test fun `store survives a reload from disk`() {
        ReportTracker.recordDelivered(ctx, payload("id-000004"))
        ReportTracker.applyServerStatus(ctx, listOf(row("id-000004", "resolved", "Tamam", null, "2026-12-08T09:30:00Z")), 99L)
        ReportTracker.resetForTest()
        val r = ReportTracker.load(ctx).single()
        assertEquals("resolved", r.status)
        assertEquals("Tamam", r.message)
        assertEquals(99L, ReportTracker.lastCheckedAt(ctx))
    }

    @Test fun `at most 50 records are kept, newest first`() {
        repeat(55) { ReportTracker.recordDelivered(ctx, payload("bulk-id-%03d".format(it))); Thread.sleep(2) }
        val list = ReportTracker.load(ctx)
        assertEquals(50, list.size)
        assertEquals("bulk-id-054", list.first().id)
    }

    @Test fun `update is offered only once the fixing version is in the store`() {
        ReportTracker.recordDelivered(ctx, payload("id-000005"))
        fun at(available: Any?, at: String) = ReportTracker.applyServerStatus(ctx,
            listOf(row("id-000005", "resolved", "Çözdük", "99.0", at).put("fixAvailable", available ?: JSONObject.NULL)), 5L).single()
        var r = at(false, "2026-12-08T11:00:00Z")
        assertTrue(ReportNews.isFixPending(r))
        assertFalse(ReportNews.canUpdate(r))
        r = at(null, "2026-12-08T11:01:00Z")
        assertFalse(ReportNews.canUpdate(r))
        r = at(true, "2026-12-08T12:00:00Z")
        assertTrue(ReportNews.canUpdate(r))
        assertTrue(r.hasNews)
    }

    @Test fun `version comparison`() {
        assertTrue(ReportNews.compareVersions("1.6.21", "1.6.22") < 0)
        assertTrue(ReportNews.compareVersions("1.6.22", "1.6.22") == 0)
        assertTrue(ReportNews.compareVersions("1.10.0", "1.9.9") > 0)
        assertTrue(ReportNews.compareVersions("1.6", "1.6.0") == 0)
    }
}
