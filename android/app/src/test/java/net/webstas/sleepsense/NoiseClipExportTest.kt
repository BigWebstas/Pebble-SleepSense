package net.webstas.sleepsense

import java.io.File
import java.nio.file.Files
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoiseClipExportTest {
    private fun tempDir(): File = Files.createTempDirectory("sleepsense-export-test").toFile().apply { deleteOnExit() }

    private fun makeClipFile(dir: File, name: String, seconds: Int): File =
        File(dir, name).apply {
            writeBytes(ByteArray(44 + seconds * NoiseMonitor.SAMPLE_RATE * 2))
            deleteOnExit()
        }

    @Test
    fun parseValidAndInvalidClipNames() {
        val dir = tempDir()
        val full = makeClipFile(dir, "clip_1700000000000_62.wav", 30)
        val parsed = NoiseClips.parse(full)
        assertNotNull(parsed)
        assertEquals(1700000000000L, parsed!!.capturedAt)
        assertEquals(62, parsed.peakDb)
        assertEquals(30, parsed.durationSec)

        val noPeak = makeClipFile(dir, "clip_1700000000000.wav", 12)
        val parsedNoPeak = NoiseClips.parse(noPeak)!!
        assertNull(parsedNoPeak.peakDb)
        assertEquals(12, parsedNoPeak.durationSec)

        val ignored = File(dir, "notes.wav").apply { writeBytes(ByteArray(100)); deleteOnExit() }
        assertNull(NoiseClips.parse(ignored))
    }

    @Test
    fun exportFileNameIsMarkdownLinkSafe() {
        val dir = tempDir()
        val withPeak = NoiseClips.parse(makeClipFile(dir, "clip_1700000000000_62.wav", 30))!!
        val nameWithPeak = NoiseClips.exportFileName(withPeak, ZoneOffset.UTC)
        assertEquals("sleepsense-noise-2023-11-14-22-13-20-62db.wav", nameWithPeak)
        assertTrue(nameWithPeak.none { it.isWhitespace() || it == '(' || it == ')' })

        val noPeak = NoiseClips.parse(makeClipFile(dir, "clip_1700000000000.wav", 10))!!
        assertEquals("sleepsense-noise-2023-11-14-22-13-20.wav", NoiseClips.exportFileName(noPeak, ZoneOffset.UTC))
    }

    @Test
    fun matchToSessionsAssignsChronologicallyAndHandlesPreRollAndBoundaries() {
        val dir = tempDir()
        val night1Start = 1_700_000_000_000L
        val night1End = night1Start + 8 * 3_600_000L
        val night2Start = night1End + 12 * 3_600_000L
        val night2End = night2Start + 7 * 3_600_000L

        // Pre-roll started 4 s before night 1's first sample, lasts 30 s -> overlaps night 1
        val preRoll = NoiseClips.parse(makeClipFile(dir, "clip_${night1Start - 4_000L}_55.wav", 30))!!
        val midNight1 = NoiseClips.parse(makeClipFile(dir, "clip_${night1Start + 3_600_000L}_64.wav", 30))!!
        val betweenNights = NoiseClips.parse(makeClipFile(dir, "clip_${night1End + 600_000L}_70.wav", 30))!!
        val night2Late = NoiseClips.parse(makeClipFile(dir, "clip_${night2Start + 5_000_000L}_58.wav", 30))!!
        val night2Early = NoiseClips.parse(makeClipFile(dir, "clip_${night2Start + 1_000_000L}_51.wav", 30))!!

        // Pass clips in newest-first order (as NoiseClips.list returns)
        val matched = NoiseClips.matchToSessions(
            listOf(night2Late, night2Early, betweenNights, midNight1, preRoll),
            listOf(night1Start to night1End, night2Start to night2End),
        )
        assertEquals(listOf(preRoll, midNight1), matched[0])
        assertEquals(listOf(night2Early, night2Late), matched[1])
    }

    @Test
    fun sanitizeAndResolveAndStageForShare() {
        assertEquals("sleepsense-2026-11-27.md", HistoryExport.sanitizeFileName("../dir/sleepsense-2026-11-27.md"))
        assertEquals("sleepsense-export.md", HistoryExport.sanitizeFileName(".."))
        assertEquals("sleepsense-export.md", HistoryExport.sanitizeFileName("   "))

        val clipDir = tempDir()
        val c1 = NoiseClips.parse(makeClipFile(clipDir, "clip_1700000000000_62.wav", 5))!!
        val c2 = NoiseClips.parse(makeClipFile(clipDir, "clip_1700000100000_54.wav", 5))!!

        // Ignores traversal/unknown names and deduplicates
        val resolved = HistoryExport.resolveClips(
            listOf(c1, c2),
            listOf(c2.file.name, "../etc/passwd", c1.file.name, c2.file.name),
        )
        assertEquals(listOf(c2, c1), resolved)

        val shareDir = tempDir()
        val stale = File(shareDir, "old.wav").apply { writeText("stale") }
        val staged = HistoryExport.stageFilesForShare(
            shareDir,
            "sleepsense-2023-11-14.md",
            "# SleepSense export\n",
            resolved,
            ZoneOffset.UTC,
        )
        assertTrue(!stale.exists())
        assertEquals(3, staged.size)
        assertEquals("sleepsense-2023-11-14.md", staged[0].name)
        assertEquals("# SleepSense export\n", staged[0].readText())
        assertEquals("sleepsense-noise-2023-11-14-22-15-00-54db.wav", staged[1].name)
        assertEquals("sleepsense-noise-2023-11-14-22-13-20-62db.wav", staged[2].name)
        assertEquals(c2.file.length(), staged[1].length())
        assertEquals(c1.file.length(), staged[2].length())
    }
}
