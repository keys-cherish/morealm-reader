package com.morealm.app.domain.analyzeRule

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SourceFileStoreTest {
    @Test
    fun `source files stay below the app cache and round trip`() {
        val root = Files.createTempDirectory("morealm-source-files").toFile()
        try {
            val store = SourceFileStore(root, "source-a")
            val file = store.child("scripts/helper.js")
            store.writeAtomically(file, "return 7;".toByteArray())

            assertEquals("return 7;", file.readText())
            assertEquals(file, store.resolve(file.absolutePath))
            assertThrows(SecurityException::class.java) {
                store.resolve("../../outside.txt")
            }
            assertThrows(SecurityException::class.java) {
                store.resolve(File(root.parentFile, "outside.txt").absolutePath)
            }
            val sibling = SourceFileStore(root, "source-b")
            assertThrows(SecurityException::class.java) {
                store.resolve(sibling.child("other.txt").absolutePath)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `zip extraction and entry lookup round trip`() {
        val root = Files.createTempDirectory("morealm-source-zip").toFile()
        try {
            val archive = File(root, "book.zip")
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("chapters/one.txt"))
                zip.write("第一章".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("chapters/two.txt"))
                zip.write("第二章".toByteArray())
                zip.closeEntry()
            }

            val output = File(root, "out")
            val extracted = SourceArchiveSupport.extract(archive, output)

            assertEquals(2, extracted.size)
            assertEquals("第一章", File(output, "chapters/one.txt").readText())
            assertArrayEquals(
                "第二章".toByteArray(),
                SourceArchiveSupport.readEntry(archive, "chapters/two.txt", SourceArchiveSupport.Format.ZIP),
            )
            assertNull(SourceArchiveSupport.readEntry(archive, "chapters/missing.txt", SourceArchiveSupport.Format.ZIP))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `zip traversal entries are rejected before escaping output`() {
        val root = Files.createTempDirectory("morealm-source-zip-traversal").toFile()
        try {
            val archive = File(root, "unsafe.zip")
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("../escaped.txt"))
                zip.write("must not be written".toByteArray())
                zip.closeEntry()
            }
            val output = File(root, "out")

            assertThrows(SecurityException::class.java) {
                SourceArchiveSupport.extract(archive, output)
            }
            assertFalse(File(root.parentFile, "escaped.txt").exists())
            assertFalse(File(output, "../escaped.txt").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `unsafe archive lookup path is rejected and missing entries remain null`() {
        val root = Files.createTempDirectory("morealm-source-zip-entry").toFile()
        try {
            val archive = File(root, "book.zip")
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("chapter.txt"))
                zip.write("chapter".toByteArray())
                zip.closeEntry()
            }

            assertThrows(SecurityException::class.java) {
                SourceArchiveSupport.readEntry(archive, "../chapter.txt", SourceArchiveSupport.Format.ZIP)
            }
            assertNotNull(SourceArchiveSupport.readEntry(archive, "chapter.txt", SourceArchiveSupport.Format.ZIP))
        } finally {
            root.deleteRecursively()
        }
    }
}
