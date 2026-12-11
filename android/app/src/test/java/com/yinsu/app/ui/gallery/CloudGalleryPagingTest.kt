package com.yinsu.app.ui.gallery

import com.yinsu.app.data.remote.GalleryEndpoint
import com.yinsu.app.domain.model.MediaItem
import com.yinsu.app.domain.repository.CloudMediaPage
import org.junit.Assert.*
import org.junit.Test

class CloudGalleryPagingTest {
    @Test
    fun shortPageKeepsMoreAndFailuresDoNotAdvanceOrRetryAutomatically() {
        val first = requireNotNull(CloudGalleryPaging().begin(CloudGalleryLoad.First))
            .succeed(page(0, 123, 0..46))
        assertEquals(47, first.nextOffset)
        assertTrue(first.canAutoAppend)

        val appending = requireNotNull(first.begin(CloudGalleryLoad.Append))
        assertNull(appending.begin(CloudGalleryLoad.First))
        assertNull(appending.begin(CloudGalleryLoad.Append, retry = true))
        val failed = appending.fail(CloudGalleryFailure("HTTP 503"))
        assertEquals(47, failed.nextOffset)
        assertEquals(first.items, failed.items)
        assertTrue(failed.hasMore)
        assertFalse(failed.canAutoAppend)
        assertNull(failed.begin(CloudGalleryLoad.Append))

        val retried = requireNotNull(failed.begin(CloudGalleryLoad.Append, retry = true))
        assertEquals(47, retried.nextOffset)
        assertNull(retried.appendError)
        val second = retried.succeed(page(47, 123, 46..105))
        assertEquals(106, second.items.size) // The index shifted: one server row duplicated the previous page.
        assertEquals(107, second.nextOffset)
        assertTrue(second.canAutoAppend)
        val tail = requireNotNull(second.begin(CloudGalleryLoad.Append)).succeed(page(107, 123, 107..122))
        assertEquals(123, tail.nextOffset)
        assertFalse(tail.hasMore)
        assertFalse(tail.canAutoAppend)
    }

    @Test
    fun fullLastPageStopsAtTotalAndRefreshFailureKeepsCachedTiles() {
        val first = requireNotNull(CloudGalleryPaging().begin(CloudGalleryLoad.First))
            .succeed(page(0, 60, 0..59))
        assertFalse(first.hasMore)
        val offline = requireNotNull(first.begin(CloudGalleryLoad.First)).fail(CloudGalleryFailure.Offline)
        assertEquals(60, offline.nextOffset)
        assertEquals(first.items, offline.items)
        assertTrue(offline.firstError?.offline == true)
        assertNull(offline.appendError)
        val empty = requireNotNull(offline.begin(CloudGalleryLoad.First)).succeed(page(0, 0, IntRange.EMPTY))
        assertEquals(GalleryEndpoint.Companion, empty.endpoint)
        assertTrue(empty.items.isEmpty())
        assertFalse(empty.hasMore)
        assertNull(empty.firstError)
    }

    private fun page(offset: Int, total: Int, ids: IntRange) = CloudMediaPage(
        ids.map { id -> MediaItem("/photos/$id.jpg", "$id.jpg", 1L, null, "photo") },
        total,
        offset,
        GalleryEndpoint.Companion,
    )
}
