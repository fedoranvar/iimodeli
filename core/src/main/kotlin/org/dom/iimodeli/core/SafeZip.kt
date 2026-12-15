package org.dom.iimodeli.core

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile

/** Strict ZIP32 allowlist extractor. Bytes are written only to generated digest filenames, never entry paths. */
internal object SafeZip {
    private data class Entry(
        val name: String,
        val size: Long,
        val compressed: Long,
        val crc: Long,
        val method: Int,
        val offset: Long,
    )

    private fun bad(): Nothing = throw DownloadException(DownloadError.UNSAFE_ARCHIVE)

    private fun ByteBuffer.u16(offset: Int): Int = getShort(offset).toInt() and 65535

    private fun ByteBuffer.u32(offset: Int): Long = getInt(offset).toLong() and 0xffffffffL

    private fun read(
        channel: FileChannel,
        at: Long,
        count: Int,
    ): ByteBuffer {
        val buffer = ByteBuffer.allocate(count).order(LITTLE_ENDIAN)
        while (buffer.hasRemaining()) if (channel.read(buffer, at + buffer.position()) <= 0) bad()
        (buffer as java.nio.Buffer).flip()
        return buffer
    }

    private fun entries(
        path: Path,
        expected: Set<String>,
        maxRatio: Int,
        maxEntries: Int,
    ): List<Entry> {
        FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
            val size = channel.size()
            if (size < 22) bad()
            val tailStart = maxOf(0, size - 65557)
            val tail = read(channel, tailStart, (size - tailStart).toInt())
            var end = tail.limit() - 22
            while (end >= 0 && (tail.getInt(end) != 0x06054b50 || end + 22 + tail.u16(end + 20) != tail.limit())) end--
            if (end < 0 || tail.u16(end + 4) != 0 || tail.u16(end + 6) != 0) bad()
            val count = tail.u16(end + 10)
            if (count !in 1..maxEntries || tail.u16(end + 8) != count) bad()
            val centralSize = tail.u32(end + 12)
            val centralStart = tail.u32(end + 16)
            if (centralSize > 16 * 1024 * 1024 || centralStart + centralSize != tailStart + end) bad()
            val result = mutableListOf<Entry>()
            val names = mutableSetOf<String>()
            val aliases = mutableSetOf<String>()
            var position = centralStart
            repeat(count) {
                val h = read(channel, position, 46)
                if (h.getInt(0) != 0x02014b50 || h.u16(34) != 0) bad()
                val flags = h.u16(8)
                val method = h.u16(10)
                if ((flags and 0xF7F1) != 0 || method !in listOf(0, 8)) bad() // allow data descriptor + UTF8 only
                val nameSize = h.u16(28)
                val extraSize = h.u16(30)
                val commentSize = h.u16(32)
                if (nameSize !in 1..4096 || position + 46 + nameSize + extraSize + commentSize > centralStart + centralSize) bad()
                val bytes = read(channel, position + 46, nameSize)
                val name =
                    try {
                        Charsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(bytes)
                            .toString()
                    } catch (_: Exception) {
                        bad()
                    }
                val directory = name.endsWith('/')
                val clean = if (directory) name.dropLast(1) else name
                try {
                    ManifestValidation.path(clean)
                } catch (_: Exception) {
                    bad()
                }
                if (!names.add(name) || !aliases.add(clean.lowercase(java.util.Locale.ROOT))) bad()
                val mode = ((h.u32(38) shr 16).toInt() and 0xf000)
                if (mode !in listOf(0, 0x8000, 0x4000) || (mode == 0x4000 && !directory) || (mode == 0x8000 && directory)) bad()
                if ((h.u32(38) and 16L) != 0L && !directory) bad()
                val expanded = h.u32(24)
                val compressed = h.u32(20)
                val offset = h.u32(42)
                if (expanded == 0xffffffffL || compressed == 0xffffffffL || offset == 0xffffffffL) throw DownloadException(DownloadError.UNSUPPORTED_ARCHIVE)
                if (expanded > maxOf(1, compressed) * maxRatio || offset + 30 > centralStart) bad()
                // Reject link/ZIP64/Unicode path overrides; allow only bounded timestamp/uid extras.
                val extra = read(channel, position + 46 + nameSize, extraSize)
                var e = 0
                while (e < extraSize) {
                    if (e + 4 > extraSize) bad()
                    val id = extra.u16(e)
                    val n = extra.u16(e + 2)
                    if (id !in listOf(0x5455, 0x000a, 0x7875) || e + 4 + n > extraSize) bad()
                    e += 4 + n
                }
                val local = read(channel, offset, 30)
                if (local.getInt(0) != 0x04034b50 || local.u16(6) != flags || local.u16(8) != method || local.u16(26) != nameSize) bad()
                val localName = read(channel, offset + 30, nameSize)
                if (Charsets.UTF_8.decode(localName).toString() != name || offset + 30 + nameSize + local.u16(28) + compressed > centralStart) bad()
                if (directory) {
                    if (expanded != 0L || expected.none { it.startsWith("$clean/") }) bad()
                } else {
                    if (name !in expected) bad()
                    result += Entry(name, expanded, compressed, h.u32(16), method, offset)
                }
                position += 46L + nameSize + extraSize + commentSize
            }
            if (position != centralStart + centralSize || result.map { it.name }.toSet() != expected) bad()
            if (result.any { a -> result.any { b -> b.name.lowercase(java.util.Locale.ROOT).startsWith(a.name.lowercase(java.util.Locale.ROOT) + "/") } }) bad()
            val sorted = result.sortedBy { it.offset }
            if (sorted.zipWithNext().any { (a, b) -> a.offset + 30 + a.name.toByteArray().size + a.compressed > b.offset }) bad()
            return result
        }
    }

    fun extract(
        path: Path,
        expected: Map<String, ModelFile>,
        target: (ModelFile) -> Path,
        policy: DownloadPolicy,
        cancelled: () -> Unit,
    ): Map<String, Path> {
        val list = entries(path, expected.keys, policy.maxArchiveRatio, policy.maxArchiveEntries)
        val outputs = mutableMapOf<String, Path>()
        ZipFile(path.toFile(), Charsets.UTF_8).use { zip ->
            for (record in list) {
                cancelled()
                val file = expected.getValue(record.name)
                if (record.size != file.size) bad()
                val item = zip.getEntry(record.name) ?: bad()
                if (item.size != record.size || item.compressedSize != record.compressed || item.crc != record.crc || item.method != record.method) bad()
                val output = target(file)
                if (Files.exists(output, NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(output, NOFOLLOW_LINKS)) bad()
                    Files.delete(output)
                }
                val hash = MessageDigest.getInstance("SHA-256")
                val crc = CRC32()
                var size = 0L
                FileChannel.open(output, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { dest ->
                    zip.getInputStream(item).use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            cancelled()
                            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), file.size - size + 1).toInt())
                            if (n < 0) break
                            if (n == 0 || size + n > file.size) bad()
                            size += n
                            hash.update(buffer, 0, n)
                            crc.update(buffer, 0, n)
                            val bytes = ByteBuffer.wrap(buffer, 0, n)
                            while (bytes.hasRemaining()) {
                                cancelled()
                                dest.write(bytes)
                            }
                        }
                    }
                    if (size != file.size || crc.value != record.crc || hash.digest().joinToString("") { "%02x".format(it) } != file.sha256) bad()
                    dest.force(true)
                }
                outputs[record.name] = output
            }
        }
        return outputs
    }
}
