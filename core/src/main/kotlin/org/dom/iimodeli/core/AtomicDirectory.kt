package org.dom.iimodeli.core

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.*

/** Private, application-owned directory on a filesystem supporting atomic rename and directory fsync. */
internal class AtomicDirectory(
    root: Path,
) {
    val root: Path = root.toAbsolutePath().normalize()

    init {
        io {
            checkRoot()
            Files.createDirectories(this.root)
            checkRoot()
        }
    }

    private fun checkRoot() {
        var parent: Path? = root
        while (parent != null) {
            demand(!Files.isSymbolicLink(parent), ErrorCode.UNSAFE_PATH, "store root")
            parent = parent.parent
        }
    }

    fun safe(name: String): Path {
        checkRoot()
        ManifestValidation.path(name)
        var path = root
        name.split('/').forEach {
            path = path.resolve(it)
            demand(!Files.isSymbolicLink(path), ErrorCode.UNSAFE_PATH, "store link")
        }
        return path
    }

    fun <T> locked(action: () -> T): T =
        io {
            // tryLock deliberately returns Busy across instances/processes rather than blocking a UI thread.
            try {
                FileChannel.open(safe("store.lock"), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
                    val lock = channel.tryLock() ?: throw CoreException(ErrorCode.BUSY)
                    lock.use { action() }
                }
            } catch (_: OverlappingFileLockException) {
                throw CoreException(ErrorCode.BUSY)
            }
        }

    fun read(name: String): ByteArray? =
        io {
            val path = safe(name)
            if (!Files.exists(path, NOFOLLOW_LINKS)) return@io null
            demand(Files.isRegularFile(path, NOFOLLOW_LINKS), ErrorCode.UNSAFE_PATH)
            Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer, 0, minOf(buffer.size, ManifestValidation.MAX_BYTES - out.size() + 1))
                    if (count < 0) break
                    demand(count > 0, ErrorCode.STORAGE_IO)
                    demand(out.size() + count <= ManifestValidation.MAX_BYTES, ErrorCode.LIMIT_EXCEEDED)
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
            }
        }

    /** Lock must be held. A crash leaves old metadata or complete new metadata; temp is never read. */
    fun write(
        name: String,
        bytes: ByteArray,
    ) = io {
        demand(bytes.size <= ManifestValidation.MAX_BYTES, ErrorCode.LIMIT_EXCEEDED)
        val temp = safe("$name.pending")
        Files.deleteIfExists(temp)
        FileChannel.open(temp, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { channel ->
            val buffer = java.nio.ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
        Files.move(temp, safe(name), ATOMIC_MOVE, REPLACE_EXISTING)
        sync(root)
    }

    fun sync(path: Path) {
        FileChannel.open(path, READ, NOFOLLOW_LINKS).use { it.force(true) }
    }
}

internal inline fun <T> io(action: () -> T): T =
    try {
        action()
    } catch (e: IOException) {
        throw CoreException(ErrorCode.STORAGE_IO, cause = e)
    } catch (e: SecurityException) {
        throw CoreException(ErrorCode.STORAGE_IO, cause = e)
    }
