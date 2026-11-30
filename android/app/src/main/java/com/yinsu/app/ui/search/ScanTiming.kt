package com.yinsu.app.ui.search

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.LongAdder

/**
 * Aggregated per-stage timings for the gallery scan, so a slow scan can be attributed to a stage
 * on a handset instead of guessed at from the outside. Only the totals are kept: a few adders, no
 * per-photo allocation, and the summary is logged from a debug build every [REPORT_EVERY] photos.
 */
internal object ScanTiming {
    const val REPORT_EVERY = 32

    const val EXIF = "exif"
    const val DECODE = "decode"
    const val LABEL = "label"
    const val DETECT = "detect"
    const val ENCODE = "encode"
    const val CROP_IO = "crop_io"
    const val INDEX_WRITE = "index_write"

    private val totals = ConcurrentHashMap<String, LongAdder>()
    private val photos = AtomicInteger(0)

    /** Records one stage in milliseconds. Concurrent stages (labels over faces) overlap by design. */
    fun record(stage: String, millis: Long) {
        totals.getOrPut(stage) { LongAdder() }.add(millis)
    }

    /** Wall-clock helper for a synchronous stage. */
    inline fun <T> measured(stage: String, block: () -> T): T {
        val started = System.nanoTime()
        val value = block()
        record(stage, (System.nanoTime() - started) / 1_000_000L)
        return value
    }

    /**
     * Counts one finished photo and returns a summary every [REPORT_EVERY] photos, or null.
     * Stages are reported as mean milliseconds per photo; overlapping ones do not sum to the
     * per-photo wall time, which is exactly what makes the parallel section visible.
     */
    fun photoFinished(): String? {
        val done = photos.incrementAndGet()
        if (done % REPORT_EVERY != 0) return null
        val parts = totals.entries.sortedBy { it.key }.joinToString(" ") { (stage, sum) ->
            "%s=%.0fms".format(stage, sum.sum().toDouble() / done)
        }
        return "photos=$done $parts"
    }

    /** Drops accumulated timings. Called when a fresh scan pass starts. */
    fun reset() {
        totals.clear()
        photos.set(0)
    }
}
