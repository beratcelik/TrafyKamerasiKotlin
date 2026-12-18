package tr.trafy.kamera.data.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tr.trafy.kamera.data.media.GeneralplusMediaRepository.Companion.buildFileName
import tr.trafy.kamera.data.media.GeneralplusMediaRepository.Companion.hasUnknownDate
import tr.trafy.kamera.data.media.GeneralplusMediaRepository.Companion.sortForDisplay
import tr.trafy.kamera.data.media.GeneralplusMediaRepository.GpFileEntry

/**
 * Report #50: the Trafy Uno restarts its clock at 2024-01-01 00:00:00 after a
 * long time without power, so clips from separate drives carry the same stamps.
 */
class GeneralplusDateUnknownTest {

    private fun entry(index: Int, y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int, type: Char = 'A') =
        GpFileEntry(type, index, y, mo, d, h, mi, s)

    @Test
    fun `reset-clock stamps have no known date`() {
        assertTrue(hasUnknownDate(entry(0, 2024, 1, 1, 0, 0, 18)))
        assertTrue(hasUnknownDate(entry(0, 2024, 1, 3, 2, 0, 0)))
        assertFalse(hasUnknownDate(entry(0, 2026, 12, 18, 11, 5, 44)))
        assertFalse(hasUnknownDate(entry(0, 2025, 1, 1, 0, 0, 0)))
    }

    @Test
    fun `dated clips come first newest first, then undated by file index`() {
        // Two drives without a set clock (idx 0-2 and 3-5) and one after the
        // app set it (idx 6-7), as the office Uno listed them on 2026-12-18.
        val list = listOf(
            entry(0, 2024, 1, 1, 0, 0, 18),
            entry(1, 2024, 1, 1, 0, 1, 18),
            entry(2, 2024, 1, 1, 0, 2, 18),
            entry(3, 2024, 1, 1, 0, 0, 20),
            entry(4, 2024, 1, 1, 0, 1, 20),
            entry(5, 2024, 1, 1, 0, 2, 20),
            entry(6, 2026, 12, 18, 11, 5, 44),
            entry(7, 2026, 12, 18, 11, 6, 44),
        )
        val order = sortForDisplay(list).map { it.fileIndex }
        assertEquals(listOf(7, 6, 5, 4, 3, 2, 1, 0), order)
    }

    @Test
    fun `same-second dated clips fall back to the higher index`() {
        val list = listOf(
            entry(31, 2026, 12, 18, 11, 6, 24),
            entry(32, 2026, 12, 18, 11, 6, 24),
            entry(30, 2026, 12, 18, 11, 6, 20),
        )
        assertEquals(listOf(32, 31, 30), sortForDisplay(list).map { it.fileIndex })
    }

    @Test
    fun `undated clips from different drives get different names`() {
        val driveA = entry(1, 2024, 1, 1, 0, 1, 18)
        val driveB = entry(4, 2024, 1, 1, 0, 1, 18)
        assertEquals("2024_01_01_000118_1.avi", buildFileName(driveA))
        assertEquals("2024_01_01_000118_4.avi", buildFileName(driveB))
        assertNotEquals(buildFileName(driveA), buildFileName(driveB))
    }

    @Test
    fun `dated clip names are unchanged`() {
        assertEquals("2026_12_18_110544.avi", buildFileName(entry(17, 2026, 12, 18, 11, 5, 44)))
        assertEquals("2026_12_18_110544.jpg", buildFileName(entry(18, 2026, 12, 18, 11, 5, 44, 'J')))
    }
}
