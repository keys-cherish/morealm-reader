package com.morealm.app.presentation.shelf

import com.morealm.app.domain.entity.Book
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class ShelfImportFocusTargetTest {
    @Test fun `page ranges cross folders and books without losing items`() {
        val first = shelfPageWindow(3, 8, 0, 5)
        assertEquals(0..2, first.folderIndices)
        assertEquals(0..1, first.bookIndices)
        val second = shelfPageWindow(3, 8, 1, 5)
        assertTrue(second.folderIndices.isEmpty())
        assertEquals(2..6, second.bookIndices)
        assertEquals(2, shelfPageWindow(3, 8, 99, 5).page)
        assertEquals(0, shelfPageWindow(0, 0, 99, 5).page)
    }

    @Test fun `nested folder traversal and import focus include descendants`() {
        val groups = listOf(
            com.morealm.app.domain.entity.BookGroup("a", "A"),
            com.morealm.app.domain.entity.BookGroup("b", "B", parentId = "a"),
            com.morealm.app.domain.entity.BookGroup("c", "C", parentId = "b"),
        )
        assertEquals(setOf("a", "b", "c"), com.morealm.app.domain.entity.folderSubtreeIds(groups, setOf("a")))
        assertEquals(listOf("a", "b", "c"), com.morealm.app.domain.entity.folderBreadcrumbs(groups, "c").map { it.id })
        val b = book("target", "a")
        assertEquals(1, resolveShelfImportFocusIndex(ShelfImportFocusTarget.BookTarget("target"),
            listOf(b), listOf("b"), listOf("target"), "a"))
    }

    @Test
    fun `root book index follows folder cards`() {
        val books = listOf(book("first"), book("target"))

        val index = resolveShelfImportFocusIndex(
            target = ShelfImportFocusTarget.BookTarget("target"),
            allBooks = books,
            visibleFolderIds = listOf("folder-a", "folder-b"),
            visibleBookIds = books.map { it.id },
            currentFolderId = null,
        )

        assertEquals(3, index)
    }

    @Test
    fun `folder book waits until its folder is open`() {
        val target = book("target", folderId = "folder-a")

        assertNull(
            resolveShelfImportFocusIndex(
                target = ShelfImportFocusTarget.BookTarget(target.id),
                allBooks = listOf(target),
                visibleFolderIds = listOf("folder-a"),
                visibleBookIds = emptyList(),
                currentFolderId = null,
            )
        )
        assertEquals(
            0,
            resolveShelfImportFocusIndex(
                target = ShelfImportFocusTarget.BookTarget(target.id),
                allBooks = listOf(target),
                visibleFolderIds = emptyList(),
                visibleBookIds = listOf(target.id),
                currentFolderId = "folder-a",
            )
        )
    }

    @Test
    fun `folder target uses rendered folder order`() {
        val index = resolveShelfImportFocusIndex(
            target = ShelfImportFocusTarget.FolderTarget("folder-b"),
            allBooks = emptyList(),
            visibleFolderIds = listOf("folder-a", "folder-b"),
            visibleBookIds = emptyList(),
            currentFolderId = null,
        )

        assertEquals(1, index)
    }

    @Test
    fun `target stays pending while database projection is absent`() {
        assertNull(
            resolveShelfImportFocusIndex(
                target = ShelfImportFocusTarget.BookTarget("missing"),
                allBooks = emptyList(),
                visibleFolderIds = emptyList(),
                visibleBookIds = emptyList(),
                currentFolderId = null,
            )
        )
    }

    private fun book(id: String, folderId: String? = null): Book = Book(
        id = id,
        title = id,
        author = "",
        localPath = "content://books/$id.epub",
        folderId = folderId,
    )
}
