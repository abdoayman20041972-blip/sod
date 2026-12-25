package com.yugahashimoto.andcode.core.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScopedFoldersTest {
    @Test
    fun `primary document id derives the shared storage path`() {
        assertEquals(
            "/storage/emulated/0/Download/repo",
            ScopedFolders.hostPathForDocumentId("primary:Download/repo"),
        )
        assertEquals("/storage/emulated/0", ScopedFolders.hostPathForDocumentId("primary:"))
    }

    @Test
    fun `sd card and raw document ids derive their paths`() {
        assertEquals(
            "/storage/1A2B-3C4D/notes",
            ScopedFolders.hostPathForDocumentId("1A2B-3C4D:notes"),
        )
        assertEquals(
            "/storage/emulated/0/Documents",
            ScopedFolders.hostPathForDocumentId("raw:/storage/emulated/0/Documents"),
        )
    }

    @Test
    fun `underivable or escaping document ids derive nothing`() {
        assertNull(ScopedFolders.hostPathForDocumentId("home:notes"))
        assertNull(ScopedFolders.hostPathForDocumentId("primary:Download/../../etc"))
        assertNull(ScopedFolders.hostPathForDocumentId("no-separator"))
        assertNull(ScopedFolders.hostPathForDocumentId("raw:/data/data/other"))
    }

    @Test
    fun `a whole volume pick is refused, not bound as a scoped folder`() {
        val folder = ScopedFolder("content://tree/primary%3A", "Internal storage", "internal")
        assertEquals(
            ScopedFolderStatus.WHOLE_VOLUME,
            ScopedFolders.statusOf(folder, "/storage/emulated/0") { true to true },
        )
        assertTrue(ScopedFolders.isWholeVolumePath("/storage/1A2B-3C4D"))
        assertFalse(ScopedFolders.isWholeVolumePath("/storage/emulated/0/Download"))
    }

    @Test
    fun `status is honest when no path or no raw access`() {
        val folder = ScopedFolder("content://tree/x", "repo", "repo")
        assertEquals(
            ScopedFolderStatus.NO_REAL_PATH,
            ScopedFolders.statusOf(folder, null) { true to true },
        )
        assertEquals(
            ScopedFolderStatus.NO_RAW_ACCESS,
            ScopedFolders.statusOf(folder, "/storage/emulated/0/Download/repo") { false to false },
        )
        assertEquals(
            ScopedFolderStatus.AVAILABLE,
            ScopedFolders.statusOf(folder, "/storage/emulated/0/Download/repo") { true to false },
        )
    }

    @Test
    fun `a writable folder that is not writable is not bound`() {
        val folder = ScopedFolder("content://tree/x", "repo", "repo", readOnly = false)
        assertEquals(
            ScopedFolderStatus.NOT_WRITABLE,
            ScopedFolders.statusOf(folder, "/storage/emulated/0/Download/repo") { true to false },
        )
    }

    @Test
    fun `new folders are read-only by default`() {
        assertTrue(ScopedFolder("content://tree/x", "repo", "repo").readOnly)
        assertEquals("/mnt/repo", ScopedFolder("content://tree/x", "repo", "repo").guestPath)
    }

    @Test
    fun `guest names are safe and unique`() {
        assertEquals("my-repo", ScopedFolders.guestNameFor("My Repo!", emptySet()))
        assertEquals("repo-2", ScopedFolders.guestNameFor("repo", setOf("repo")))
        assertEquals("repo-3", ScopedFolders.guestNameFor("repo", setOf("repo", "repo-2")))
        assertEquals("folder", ScopedFolders.guestNameFor("!!!", emptySet()))
    }

    @Test
    fun `codec round-trips and anything not explicit rw decodes read-only`() {
        val folders =
            listOf(
                ScopedFolder("content://tree/a\tb", "na\nme", "repo", readOnly = true),
                ScopedFolder("content://tree/c", "docs", "docs", readOnly = false),
            )
        assertEquals(folders, ScopedFolders.decode(ScopedFolders.encode(folders)))
        val tampered = ScopedFolders.decode("content://tree/x\tname\trepo\twhatever")
        assertTrue(tampered.single().readOnly)
        assertEquals(emptyList<ScopedFolder>(), ScopedFolders.decode(null))
        assertEquals(emptyList<ScopedFolder>(), ScopedFolders.decode("garbage"))
    }
}
