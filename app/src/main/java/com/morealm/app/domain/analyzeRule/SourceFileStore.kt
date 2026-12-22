package com.morealm.app.domain.analyzeRule

import android.os.ParcelFileDescriptor
import android.system.OsConstants
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipFile

private fun File.isWithin(parent: File): Boolean {
    val childPath = canonicalPath
    val parentPath = parent.canonicalPath
    return childPath == parentPath || childPath.startsWith(parentPath + File.separator)
}

private fun File.isLegacyFile(root: File): Boolean =
    canonicalFile.parentFile?.canonicalFile == root.canonicalFile

/**
 * Files used by a rule source.
 *
 * The old reader implementation accepted arbitrary absolute paths from source
 * JavaScript. That made a source script capable of reading or deleting files
 * outside the app cache. The source bridge only needs a private scratch area,
 * so this class keeps all paths below `cache/source_files/<source-key>` while
 * still accepting paths returned by older versions (below `cache/source_files`).
 */
internal class SourceFileStore(
    cacheDir: File,
    sourceKey: String,
) {
    private val filesRoot = File(cacheDir, ROOT_NAME).canonicalFile
    val sourceRoot: File = File(filesRoot, sourceKey).canonicalFile

    init {
        require(sourceRoot.isWithin(filesRoot)) { "Invalid source cache key" }
        if (!sourceRoot.exists() && !sourceRoot.mkdirs() && !sourceRoot.isDirectory) {
            throw IOException("Unable to create source cache directory: $sourceRoot")
        }
    }

    /** Resolve an absolute or source-relative path and enforce cache ownership. */
    fun resolve(path: String): File {
        if (path.isBlank()) throw IllegalArgumentException("Source file path is empty")
        val requested = File(path)
        val candidate = if (requested.isAbsolute) {
            requested
        } else {
            File(sourceRoot, path.trimStart('/', 92.toChar()))
        }
        val canonical = candidate.canonicalFile
        // A source may read its own private tree. For one migration window we
        // also accept the old flat layout (`source_files/file.ext`) so a cache
        // produced by an older app can be consumed and then rewritten into the
        // source tree. A sibling source directory is never accepted.
        if (!canonical.isWithin(sourceRoot) && !canonical.isLegacyFile(filesRoot)) {
            throw SecurityException("Source file path is outside the app cache")
        }
        return canonical
    }

    /** Resolve a new file below this source's private directory. */
    fun child(name: String): File {
        require(name.isNotBlank()) { "Source file name is empty" }
        val file = File(sourceRoot, name).canonicalFile
        if (!file.isWithin(sourceRoot)) {
            throw SecurityException("Source file path is outside the source cache")
        }
        return file
    }

    fun belongsToSource(file: File): Boolean =
        runCatching { file.canonicalFile.isWithin(sourceRoot) }.getOrDefault(false)

    fun archiveOutput(archive: File): File {
        val safeArchive = resolve(archive.path)
        val key = stableKey(safeArchive.absolutePath)
        return child("archives/$key")
    }

    fun writeAtomically(target: File, bytes: ByteArray) {
        val safeTarget = resolve(target.path)
        safeTarget.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("Unable to create source cache directory: $parent")
            }
            if (!parent.canonicalFile.isWithin(filesRoot)) {
                throw SecurityException("Source file path is outside the app cache")
            }
        }
        val temporary = File(safeTarget.parentFile, ".${safeTarget.name}.tmp-${Thread.currentThread().id}")
        try {
            FileOutputStream(temporary).use { it.write(bytes) }
            if (!temporary.renameTo(safeTarget)) {
                // renameTo can fail across a provider/filesystem boundary. Both
                // files are in the same app cache directory, but retain a safe
                // fallback for unusual Android filesystems.
                FileOutputStream(safeTarget).use { it.write(bytes) }
                if (!safeTarget.isFile || safeTarget.length() != bytes.size.toLong()) {
                    throw IOException("Unable to publish source cache file: $safeTarget")
                }
                temporary.delete()
            }
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    companion object {
        private const val ROOT_NAME = "source_files"

        fun sourceKey(sourceUrl: String?): String =
            stableKey(sourceUrl?.ifBlank { null } ?: "__default_source__")

        private fun stableKey(value: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(StandardCharsets.UTF_8))
            return digest.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
                .take(32)
        }
    }
}

/**
 * Bounded archive operations for rule sources.
 *
 * ZIP is handled by the platform implementation. RAR/7z/tar and other
 * libarchive formats use the already bundled libarchive Android dependency.
 * Archive entry names are validated before any output is created, and both
 * individual and total expansion sizes are capped to avoid accidental archive
 * bombs from an untrusted source.
 */
internal object SourceArchiveSupport {
    private const val BUFFER_SIZE = 64 * 1024
    private const val MAX_ENTRIES = 20_000
    private const val MAX_ENTRY_BYTES = 64L * 1024L * 1024L
    private const val MAX_TOTAL_BYTES = 256L * 1024L * 1024L

    fun extract(archive: File, destination: File): List<File> {
        require(archive.isFile) { "Archive file does not exist: $archive" }
        val output = destination.canonicalFile
        if (output.exists()) {
            if (!output.deleteRecursively() && output.exists()) {
                throw IOException("Unable to replace archive output directory: $output")
            }
        }
        if (!output.mkdirs() && !output.isDirectory) {
            throw IOException("Unable to create archive output directory: $output")
        }

        return try {
            when (archiveFormat(archive.name)) {
                Format.ZIP -> extractZip(archive, output)
                Format.LIBARCHIVE -> extractLibArchive(archive, output)
                Format.UNKNOWN -> runCatching { extractZip(archive, output) }
                    .getOrElse { zipFailure ->
                        output.deleteRecursively()
                        if (!output.mkdirs() && !output.isDirectory) {
                            throw IOException("Unable to recreate archive output directory: $output", zipFailure)
                        }
                        runCatching { extractLibArchive(archive, output) }
                            .getOrElse { archiveFailure ->
                                throw unsupportedArchive(archive, zipFailure, archiveFailure)
                            }
                    }
            }
        } catch (error: Throwable) {
            output.deleteRecursively()
            throw error
        }
    }

    fun readEntry(archive: File, path: String, preferredFormat: Format? = null): ByteArray? {
        require(archive.isFile) { "Archive file does not exist: $archive" }
        val entryPath = validateEntryName(path)
        return when (preferredFormat ?: archiveFormat(archive.name)) {
            Format.ZIP -> readZipEntry(archive, entryPath)
            Format.LIBARCHIVE -> readLibArchiveEntry(archive, entryPath)
            Format.UNKNOWN -> runCatching { readZipEntry(archive, entryPath) }
                .getOrElse { zipFailure ->
                    runCatching { readLibArchiveEntry(archive, entryPath) }
                        .getOrElse { archiveFailure ->
                            throw unsupportedArchive(archive, zipFailure, archiveFailure)
                        }
                }
        }
    }

    enum class Format {
        ZIP,
        LIBARCHIVE,
        UNKNOWN,
    }

    fun formatForName(name: String): Format = archiveFormat(name)

    private fun extractZip(archive: File, destination: File): List<File> {
        val files = ArrayList<File>()
        val paths = HashSet<String>()
        var totalBytes = 0L
        var count = 0
        ZipFile(archive).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (++count > MAX_ENTRIES) throw IOException("Archive contains too many entries")
                val relativePath = validateEntryName(entry.name)
                if (!paths.add(relativePath)) throw IOException("Archive contains duplicate entry: $relativePath")
                val target = safeChild(destination, relativePath)
                if (entry.isDirectory) {
                    if (!target.mkdirs() && !target.isDirectory) {
                        throw IOException("Unable to create archive directory: $target")
                    }
                    continue
                }
                target.parentFile?.let { parent ->
                    if (!parent.mkdirs() && !parent.isDirectory) {
                        throw IOException("Unable to create archive directory: $parent")
                    }
                }
                val declaredSize = entry.size
                if (declaredSize > MAX_ENTRY_BYTES) throw IOException("Archive entry is too large: $relativePath")
                var entryBytes = 0L
                zip.getInputStream(entry).use { input ->
                    FileOutputStream(target).use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            entryBytes += read.toLong()
                            totalBytes += read.toLong()
                            checkArchiveSize(relativePath, entryBytes, totalBytes)
                            output.write(buffer, 0, read)
                        }
                    }
                }
                files += target
            }
        }
        return files
    }

    private fun readZipEntry(archive: File, path: String): ByteArray? {
        ZipFile(archive).use { zip ->
            val entry = zip.getEntry(path) ?: return null
            if (entry.isDirectory) return null
            val declaredSize = entry.size
            if (declaredSize > MAX_ENTRY_BYTES) throw IOException("Archive entry is too large: $path")
            zip.getInputStream(entry).use { input ->
                return readLimited(input, path)
            }
        }
    }

    private fun extractLibArchive(archiveFile: File, destination: File): List<File> {
        FileInputStream(archiveFile).use { input ->
            val archive = openLibArchive(input)
            val files = ArrayList<File>()
            val paths = HashSet<String>()
            var count = 0
            var totalBytes = 0L
            try {
                var entry: Long
                while (Archive.readNextHeader(archive).also { entry = it } != 0L) {
                    if (++count > MAX_ENTRIES) throw IOException("Archive contains too many entries")
                    val name = archiveEntryName(entry) ?: throw IOException("Archive entry has no name")
                    val relativePath = validateEntryName(name)
                    if (!paths.add(relativePath)) throw IOException("Archive contains duplicate entry: $relativePath")
                    val target = safeChild(destination, relativePath)
                    val stat = ArchiveEntry.stat(entry)
                    if (stat.isDirectory()) {
                        if (!target.mkdirs() && !target.isDirectory) {
                            throw IOException("Unable to create archive directory: $target")
                        }
                        continue
                    }
                    target.parentFile?.let { parent ->
                        if (!parent.mkdirs() && !parent.isDirectory) {
                            throw IOException("Unable to create archive directory: $parent")
                        }
                    }
                    ParcelFileDescriptor.open(
                        target,
                        ParcelFileDescriptor.MODE_CREATE or
                            ParcelFileDescriptor.MODE_TRUNCATE or
                            ParcelFileDescriptor.MODE_WRITE_ONLY,
                    ).use { output ->
                        Archive.readDataIntoFd(archive, output.fd)
                    }
                    val entryBytes = target.length()
                    checkArchiveSize(relativePath, entryBytes, totalBytes + entryBytes)
                    totalBytes += entryBytes
                    files += target
                }
            } finally {
                Archive.free(archive)
            }
            return files
        }
    }

    private fun readLibArchiveEntry(archiveFile: File, path: String): ByteArray? {
        FileInputStream(archiveFile).use { input ->
            val archive = openLibArchive(input)
            try {
                var entry: Long
                while (Archive.readNextHeader(archive).also { entry = it } != 0L) {
                    val name = archiveEntryName(entry) ?: throw IOException("Archive entry has no name")
                    validateEntryName(name)
                    if (name != path) continue
                    if (ArchiveEntry.stat(entry).isDirectory()) return null
                    return readCurrentEntry(archive, path)
                }
                return null
            } finally {
                Archive.free(archive)
            }
        }
    }

    private fun readCurrentEntry(archive: Long, path: String): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteBuffer.allocateDirect(BUFFER_SIZE)
        var total = 0L
        while (true) {
            buffer.clear()
            Archive.readData(archive, buffer)
            buffer.flip()
            if (!buffer.hasRemaining()) break
            val count = buffer.remaining()
            total += count.toLong()
            if (total > MAX_ENTRY_BYTES) throw IOException("Archive entry is too large: $path")
            val bytes = ByteArray(count)
            buffer.get(bytes)
            output.write(bytes)
        }
        return output.toByteArray()
    }

    private fun openLibArchive(inputStream: InputStream): Long {
        val archive = try {
            Archive.readNew()
        } catch (error: Throwable) {
            throw UnsupportedOperationException(
                "libarchive is unavailable; this archive format cannot be read on this device",
                error,
            )
        }
        var successful = false
        try {
            Archive.setCharset(archive, StandardCharsets.UTF_8.name().toByteArray())
            Archive.readSupportFilterAll(archive)
            Archive.readSupportFormatAll(archive)
            Archive.readSetCallbackData(archive, null)
            val buffer = ByteBuffer.allocate(BUFFER_SIZE)
            Archive.readSetReadCallback<Any?>(archive) { _, _ ->
                buffer.clear()
                val bytesRead = try {
                    inputStream.read(buffer.array())
                } catch (error: IOException) {
                    throw ArchiveException(Archive.ERRNO_FATAL, "InputStream.read", error)
                }
                if (bytesRead >= 0) {
                    buffer.limit(bytesRead)
                    buffer
                } else {
                    null
                }
            }
            Archive.readSetSkipCallback<Any?>(archive) { _, _, request ->
                try {
                    inputStream.skip(request)
                } catch (error: IOException) {
                    throw ArchiveException(Archive.ERRNO_FATAL, "InputStream.skip", error)
                }
            }
            Archive.readOpen1(archive)
            successful = true
            return archive
        } catch (error: UnsupportedOperationException) {
            throw error
        } catch (error: Throwable) {
            throw IOException("Unable to open archive with libarchive", error)
        } finally {
            if (!successful) Archive.free(archive)
        }
    }

    private fun archiveEntryName(entry: Long): String? =
        ArchiveEntry.pathnameUtf8(entry)
            ?: ArchiveEntry.pathname(entry)?.toString(StandardCharsets.UTF_8)

    private fun ArchiveEntry.StructStat.isDirectory(): Boolean =
        (stMode and OsConstants.S_IFMT) == OsConstants.S_IFDIR

    private fun readLimited(input: InputStream, path: String): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read.toLong()
            if (total > MAX_ENTRY_BYTES) throw IOException("Archive entry is too large: $path")
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun checkArchiveSize(path: String, entryBytes: Long, totalBytes: Long) {
        if (entryBytes > MAX_ENTRY_BYTES) throw IOException("Archive entry is too large: $path")
        if (totalBytes > MAX_TOTAL_BYTES) throw IOException("Archive expands beyond allowed size")
    }

    private fun safeChild(root: File, relativePath: String): File {
        val rootCanonical = root.canonicalFile
        val target = File(rootCanonical, relativePath).canonicalFile
        if (!target.isWithin(rootCanonical)) {
            throw SecurityException("Archive entry escapes destination: $relativePath")
        }
        return target
    }

    private fun validateEntryName(rawName: String): String {
        if (rawName.isBlank() || rawName.any { it.code == 0 || it == 92.toChar() }) {
            throw SecurityException("Archive contains an invalid path")
        }
        if (rawName.startsWith('/') || DRIVE_PREFIX.matches(rawName)) {
            throw SecurityException("Archive contains an absolute path")
        }
        val normalized = rawName.trimEnd('/')
        if (normalized.isBlank()) throw SecurityException("Archive contains an empty path")
        val segments = normalized.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            throw SecurityException("Archive contains an unsafe path: $rawName")
        }
        return normalized
    }

    private fun archiveFormat(name: String): Format {
        return when (name.substringBefore('?').substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "zip", "cbz" -> Format.ZIP
            "7z", "rar", "cbr", "tar", "gz", "tgz", "bz2", "tbz", "tbz2", "xz", "txz" -> Format.LIBARCHIVE
            else -> Format.UNKNOWN
        }
    }

    private fun unsupportedArchive(archive: File, first: Throwable, second: Throwable): Throwable =
        UnsupportedOperationException(
            "Unsupported or unreadable archive format: ${archive.name}",
            second.apply { addSuppressed(first) },
        )

    private val DRIVE_PREFIX = Regex("^[A-Za-z]:.*")
}
