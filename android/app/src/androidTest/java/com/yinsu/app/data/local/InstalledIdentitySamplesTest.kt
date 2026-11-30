package com.yinsu.app.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Uses user-confirmed photo filenames already on the handset; no images or embeddings are exported. */
@RunWith(AndroidJUnit4::class)
class InstalledIdentitySamplesTest {
    @Test
    fun twoConfirmedPeopleAreEachGroupedAndStaySeparate(): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        val first = arguments.getString("yinsuIdentityA").orEmpty().split('|').filter { it.isNotBlank() }
        val second = arguments.getString("yinsuIdentityB").orEmpty().split('|').filter { it.isNotBlank() }
        assumeTrue("Requires confirmed distinct single-person photos for both people", first.size >= 2 && second.size >= 2)
        assertEquals("Reference photos must be distinct", first.size + second.size, (first + second).toSet().size)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val media = LocalMediaStore(context).listImages(requireComplete = true).groupBy { it.name }
        LocalPhotoSearchIndex(context).use { index ->
            val db = index.readableDatabase
            fun peopleIn(name: String): List<Int> {
                val item = media[name]?.singleOrNull() ?: error("A reference filename is missing or ambiguous")
                return db.rawQuery("SELECT person FROM face WHERE uri = ?", arrayOf(item.path)).use { c ->
                    buildList { while (c.moveToNext()) add(c.getInt(0)) }
                }
            }
            fun checkIdentity(files: List<String>, label: String): Int {
                val ids = files.map { name ->
                    val people = peopleIn(name)
                    assertEquals("Expected one indexed face in each reference for $label", 1, people.size)
                    people.single().also { assertTrue("Face is not assigned", it >= 0) }
                }.toSet()
                assertEquals("$label was split into multiple groups", 1, ids.size)
                return ids.single()
            }
            val a = checkIdentity(first, "A")
            val b = checkIdentity(second, "B")
            assertNotEquals("The two confirmed people were merged", a, b)
            arguments.getString("yinsuIdentityTogether")?.takeIf { it.isNotBlank() }?.let { photo ->
                val people = peopleIn(photo)
                assertTrue("The group photo must match both reference identities", a in people && b in people)
            }
        }
    }
}
