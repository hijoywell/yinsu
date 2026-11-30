package com.yinsu.app.ui.search

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoSearchScanWorkflowTest {
    @Test
    fun failedPhotoDoesNotAbortOtherResultsOrBecomeACompletedEmptyScan() {
        val outcomes = listOf(Result.success(listOf("first")), Result.failure(IllegalStateException("decode")),
            Result.success(emptyList()), Result.success(listOf("last")))
        val successful = mutableListOf<List<String>>()
        var failures = 0
        for (outcome in outcomes) {
            val analysis = outcome.completedPhotoScan { failures++ } ?: continue
            successful += analysis
        }
        assertEquals(1, failures)
        assertEquals(listOf(listOf("first"), emptyList(), listOf("last")), successful)
    }

    @Test(expected = CancellationException::class)
    fun cancellationIsNotReportedAsAPhotoFailure() {
        Result.failure<String>(CancellationException()).completedPhotoScan { error("Must not report cancellation") }
    }

    @Test
    fun onlyAnUnchangedCompletedFullScopeCanReuseAssignments() {
        fun reuse(full: Boolean = true, pending: Boolean = false, forced: Boolean = false,
            valid: Boolean = true, assigned: Boolean = true) = canReusePersonPass(full, pending, forced, valid, assigned)
        assertTrue(reuse())
        assertFalse(reuse(full = false))
        assertFalse(reuse(pending = true))
        assertFalse(reuse(forced = true))
        assertFalse(reuse(valid = false))
        assertFalse(reuse(assigned = false))
    }
}
