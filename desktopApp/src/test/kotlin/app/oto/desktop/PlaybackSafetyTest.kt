package app.oto.desktop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The player must never wait for good on a decoder that died or froze. Offline; runs everywhere.
 */
class PlaybackSafetyTest {
    private val format = DesktopPcmFormat(44_100, 2, bytesPerSample = 4, isFloat = true)

    /** A source that hands out [good] blocks, then does [then] on the next read. */
    private class Source(private val good: Int, private val then: () -> FloatArray?) : DesktopSampleSource {
        private var reads = 0
        private val block = FloatArray(2_048) { 0.1f }
        override var sampleCount: Int = 0
            private set

        override fun readSamples(): FloatArray? {
            reads++
            if (reads > good) {
                val out = then()
                sampleCount = out?.size ?: 0
                return out
            }
            sampleCount = block.size
            return block
        }

        override fun seek(micros: Long): Boolean = true
        override fun close() = Unit
    }

    /** Reads until the end, as the audio thread does; fails the test if that takes [limitMs]. */
    private fun readToEnd(ahead: DesktopDecodeAhead, limitMs: Long): Pair<Int, Int> {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limitMs)
        var blocks = 0
        var empties = 0
        while (true) {
            assertTrue(System.nanoTime() < deadline, "the reader was still waiting after ${limitMs}ms")
            val started = System.nanoTime()
            val block = ahead.readSamples() ?: return blocks to empties
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(tookMs < 1_000, "one read held the audio thread for ${tookMs}ms")
            if (ahead.sampleCount == 0) empties++ else blocks++
            assertTrue(block.size >= ahead.sampleCount)
        }
    }

    @Test
    fun aDecoderKilledByAnErrorEndsTheTrackInsteadOfHangingThePlayer() {
        // What the log showed: FFmpeg's bindings throwing an out-of-memory error inside the
        // decoder thread, which then died without a word while the audio thread waited on it.
        val ahead = DesktopDecodeAhead(
            source = Source(good = 3) { throw OutOfMemoryError("Physical memory usage is too high") },
            outputFormat = format,
            durationUs = 180_000_000L,
            measuredFormat = null,
        )
        val (blocks, _) = readToEnd(ahead, limitMs = 5_000)
        assertEquals(3, blocks)
        assertTrue(ahead.failed, "a decoder that died must say so, so the song is opened again")
        ahead.close()
    }

    @Test
    fun aFrozenReadHandsBackEmptyBlocksAndThenEndsAsFailed() {
        val release = CountDownLatch(1)
        val ahead = DesktopDecodeAhead(
            source = Source(good = 2) {
                // A download frozen mid-body.
                release.await(60, TimeUnit.SECONDS)
                null
            },
            outputFormat = format,
            durationUs = 180_000_000L,
            measuredFormat = null,
            stallMs = 1_500L,
        )
        try {
            val (blocks, empties) = readToEnd(ahead, limitMs = 6_000)
            assertEquals(2, blocks)
            assertTrue(empties > 0, "while the read is frozen the audio thread must get empty blocks back")
            assertTrue(ahead.failed)
        } finally {
            release.countDown()
            ahead.close()
        }
    }

    @Test
    fun anOrdinaryEndIsNotAFailure() {
        val ahead = DesktopDecodeAhead(Source(good = 5) { null }, format, 1_000_000L, null)
        val (blocks, _) = readToEnd(ahead, limitMs = 5_000)
        assertEquals(5, blocks)
        assertFalse(ahead.failed)
        ahead.close()
    }
}
