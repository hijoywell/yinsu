package com.yinsu.app.data.local

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedStorageDeviceTest {
    @Test fun isolatedAppHonorsPermissionAndBrowsesTheFixtureReadOnly() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val args = InstrumentationRegistry.getArguments()
        val permission = args.getString("yinsuSharedPermission")
        assumeTrue(context.packageName.endsWith(".audit") && permission in setOf("granted", "denied"))
        val store = LocalFileStore(context)
        val root = store.sharedRootUri()
        if (permission == "denied") {
            assertNull(root)
            assertFalse(store.hasSharedStorageAccess())
            assertTrue(runCatching { store.list(Uri.parse("file:///sdcard")) }.exceptionOrNull() is SecurityException)
            return@runBlocking
        }

        assertNotNull(root)
        val sharedRoot = checkNotNull(root)
        val fixtureName = requireNotNull(args.getString("yinsuSharedFixture"))
        require(fixtureName.matches(Regex("yinsu-audit-[a-z0-9]+")))
        val download = store.list(sharedRoot).firstOrNull { it.name == "Download" && it.isDir }
        assertNotNull("The Download directory is visible at the shared root", download)
        val fixture = store.list(Uri.parse(checkNotNull(download).path)).firstOrNull { it.name == fixtureName && it.isDir }
        assertNotNull("The synthetic directory is visible within Download", fixture)
        val folderUri = Uri.parse(checkNotNull(fixture).path)
        val entries = store.list(folderUri)
        assertEquals(listOf("普通文件 #1.txt"), entries.map { it.name })
        val fileUri = Uri.parse(entries.single().path)
        assertEquals("yinsu test fixture", store.openInput(fileUri).bufferedReader().use { it.readText() }.trim())
        assertTrue(runCatching { store.createFolder(folderUri, "unexpected") }.exceptionOrNull() is SecurityException)
        assertTrue(runCatching { store.createFile(folderUri, "unexpected.txt", "text/plain") }.exceptionOrNull() is SecurityException)
        assertTrue(runCatching { store.openOutput(fileUri).close() }.exceptionOrNull() is SecurityException)
        assertTrue(runCatching { store.delete(fileUri) }.exceptionOrNull() is SecurityException)
        assertEquals(listOf("普通文件 #1.txt"), store.list(folderUri).map { it.name })
    }
}
