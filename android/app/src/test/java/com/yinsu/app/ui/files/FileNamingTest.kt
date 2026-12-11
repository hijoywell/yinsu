package com.yinsu.app.ui.files

import org.junit.Assert.assertEquals
import org.junit.Test

class FileNamingTest {

    @Test
    fun `unique name keeps original when no conflict`() {
        assertEquals("photo.jpg", uniqueName("photo.jpg", listOf("other.jpg")))
    }

    @Test
    fun `unique name appends counter before extension`() {
        val existing = setOf("photo.jpg", "photo (1).jpg")
        assertEquals("photo (2).jpg", uniqueName("photo.jpg", existing))
    }

    @Test
    fun `unique name handles names without extension`() {
        val existing = setOf("notes", "notes (1)")
        assertEquals("notes (2)", uniqueName("notes", existing))
    }

    @Test
    fun `unique name keeps dotfiles intact`() {
        assertEquals(".nomedia (1)", uniqueName(".nomedia", setOf(".nomedia")))
    }

    @Test
    fun `remote child joins root and nested paths`() {
        assertEquals("/a.jpg", remoteChild("/", "a.jpg"))
        assertEquals("/photos/a.jpg", remoteChild("/photos", "a.jpg"))
        assertEquals("/photos/a.jpg", remoteChild("/photos/", "a.jpg"))
    }
}
