package com.yinsu.app.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class SharedStorageFilesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun rootAndSubfoldersIncludeOrdinaryNonMediaFiles() {
        val root = temp.newFolder("storage").canonicalFile
        val download = File(root, "Download").apply { mkdir() }
        val document = File(download, "说明 #1.txt").apply { writeText("fixture") }
        File(root, "root.pdf").writeText("fixture")
        val storage = SharedStorageFiles(root)

        assertEquals(setOf("Download", "root.pdf"), storage.list(root).map { it.name }.toSet())
        assertEquals(listOf(document), storage.list(download))
        assertEquals("fixture", storage.open(document).bufferedReader().use { it.readText() })
    }

    @Test fun hiddenAndRestrictedDirectoriesCannotBeBrowsedOrOpenedDirectly() {
        val root = temp.newFolder("storage").canonicalFile
        val android = File(root, "Android").apply { mkdir() }
        val restricted = File(android, "data").apply { mkdir() }
        val ordinary = File(android, "media").apply { mkdir() }
        File(android, "obb").mkdir()
        val hidden = File(root, ".hidden.txt").apply { writeText("fixture") }
        val storage = SharedStorageFiles(root)

        assertEquals(listOf(android), storage.list(root))
        assertEquals(listOf(ordinary), storage.list(android))
        assertThrows(IOException::class.java) { storage.list(restricted) }
        assertThrows(IOException::class.java) { storage.open(hidden).close() }
    }

    @Test fun rejectsSiblingTraversalAndSymbolicLinksWhenSupported() {
        val root = temp.newFolder("storage").canonicalFile
        val outside = temp.newFolder("storage-other").canonicalFile
        val storage = SharedStorageFiles(root)
        assertThrows(IOException::class.java) { storage.list(outside) }
        assertThrows(IOException::class.java) { storage.list(File(root, "../storage-other")) }
        val link = File(root, "link")
        if (runCatching { Files.createSymbolicLink(link.toPath(), outside.toPath()) }.isSuccess) {
            assertEquals(emptyList<File>(), storage.list(root))
            assertThrows(IOException::class.java) { storage.list(link) }
            Files.delete(link.toPath())
        }
    }
}
