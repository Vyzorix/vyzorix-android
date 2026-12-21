package com.vyzorix.launcher

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The device-side index, against a real SQLite database.
 *
 * The assertions are about the properties the contract depends on: a revision only
 * moves when something changed, a removal is reported exactly once as a tombstone,
 * and both lists stay bounded. Those are the rules a console's cache is built on, so
 * a silent break here is a stale launcher rather than a failing call.
 */
@RunWith(RobolectricTestRunner::class)
class LauncherIndexTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun entry(
        name: String,
        versionCode: Long = 1,
        label: String = name,
        enabled: Boolean = true,
    ) = IndexedPackage(
        packageName = name,
        label = label,
        versionCode = versionCode,
        enabled = enabled,
        system = false,
        iconHash = null,
        addedAt = 1_000,
        removedAt = null,
        revision = 0,
    )

    @Test
    fun `an upsert is visible as a live row and as a change`() {
        val index = LauncherIndex(context)
        index.upsert(entry("com.example.one"), revision = 3)
        index.setRevision(3)

        assertEquals(1, index.liveCount())
        assertEquals(listOf("com.example.one"), index.liveRows().map { it.packageName })
        assertEquals(1, index.changesSince(2).size)
        assertTrue("nothing changed before revision 3", index.changesSince(3).isEmpty())
    }

    @Test
    fun `a removal is a tombstone that is reported once and then pruned`() {
        val index = LauncherIndex(context)
        index.upsert(entry("com.example.gone"), revision = 1)
        index.markRemoved("com.example.gone", at = 5_000, revision = 2)
        index.setRevision(2)

        val changed = index.changesSince(1)
        assertEquals(1, changed.size)
        assertEquals(5_000L, changed.first().removedAt)
        assertTrue("a tombstone is not a live row", index.liveRows().isEmpty())

        index.pruneTombstones(before = 10_000, keep = 1)
        assertEquals(
            "the newest tombstones are kept for a returning client",
            1,
            index.changesSince(1).size,
        )

        index.pruneTombstones(before = 10_000, keep = 0)

        assertTrue(
            "an old tombstone is dropped once it is not protected",
            index.changesSince(1).isEmpty(),
        )
    }

    @Test
    fun `the inventory id is stable across handles`() {
        val first = LauncherIndex(context).inventoryId()
        val second = LauncherIndex(context).inventoryId()

        assertEquals(first, second)
        assertTrue(first.isNotEmpty())
    }

    @Test
    fun `recents keep one row per component, count launches and stay bounded`() {
        val index = LauncherIndex(context)

        repeat(
            3,
        ) { index.recordRecent("com.example.one", "com.example.one.Main", "One", 100L + it, 4) }
        index.recordRecent("com.example.two", "com.example.two.Main", "Two", 200L, 4)

        val recents = index.recents(4)
        assertEquals(2, recents.size)
        assertEquals("com.example.two", recents.first().packageName)
        assertEquals(3, recents.first { it.packageName == "com.example.one" }.count)

        for (i in 0 until 10) {
            index.recordRecent("com.example.p$i", "com.example.p$i.Main", "P$i", 300L + i, 4)
        }

        assertEquals("recents are capped at the limit", 4, index.recents(4).size)

        index.clearRecents()
        assertTrue(index.recents(4).isEmpty())
    }

    @Test
    fun `favourites toggle and stay bounded`() {
        val index = LauncherIndex(context)

        index.setFavourite("com.example.one", "", "One", favourite = true, at = 10L, limit = 2)
        assertEquals(1, index.favourites(2).size)

        index.setFavourite("com.example.one", "", "One", favourite = false, at = 11L, limit = 2)
        assertTrue("unpinning removes the row", index.favourites(2).isEmpty())

        for (i in 0 until 5) {
            index.setFavourite(
                "com.example.f$i",
                "",
                "F$i",
                favourite = true,
                at = 20L + i,
                limit = 2,
            )
        }

        assertEquals(2, index.favourites(2).size)
        assertEquals(
            "the newest pin survives",
            "com.example.f4",
            index.favourites(2).first().packageName,
        )
    }

    @Test
    fun `a row with no icon hash round-trips as null`() {
        val index = LauncherIndex(context)
        index.upsert(entry("com.example.noicon"), revision = 1)

        assertNull(index.liveRows().single().iconHash)
    }
}
