package org.dom.iimodeli.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

object ManifestCodec {
    fun parse(bytes: ByteArray): ModelManifest = Wire.decode<ModelManifest>(bytes).also(ManifestValidation::validate)

    fun encode(model: ModelManifest): ByteArray {
        ManifestValidation.validate(model)
        return Wire.encode(model)
    }
}

/** Strict UTF-8, bounded depth/tokens and duplicate object keys before typed decoding. */
internal object Wire {
    val json = Json { encodeDefaults = true }

    inline fun <reified T> decode(bytes: ByteArray): T {
        demand(bytes.size in 1..ManifestValidation.MAX_BYTES, ErrorCode.LIMIT_EXCEEDED, "json bytes")
        try {
            val text =
                Charsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            JsonGuard(text).check()
            return json.decodeFromString<T>(text)
        } catch (e: CoreException) {
            throw e
        } catch (e: Exception) {
            if (e !is SerializationException && e !is java.nio.charset.CharacterCodingException && e !is IllegalArgumentException) throw e
            throw CoreException(ErrorCode.INVALID_MANIFEST, "json", e)
        }
    }

    inline fun <reified T> encode(value: T): ByteArray =
        json.encodeToString(value).toByteArray(Charsets.UTF_8).also {
            demand(it.size <= ManifestValidation.MAX_BYTES, ErrorCode.LIMIT_EXCEEDED, "json bytes")
        }
}

internal class JsonGuard(
    private val text: String,
) {
    private var pos = 0
    private var tokens = 0

    private fun ws() {
        while (pos < text.length && text[pos] in " \t\r\n") pos++
    }

    private fun take(c: Char) {
        ws()
        demand(pos < text.length && text[pos++] == c, subject = "json syntax")
    }

    private fun string(): String {
        ws()
        val start = pos
        take('"')
        while (pos < text.length) {
            val c = text[pos++]
            if (c == '\\') {
                demand(pos < text.length, subject = "json escape")
                pos++
            } else if (c == '"') {
                return Wire.json.decodeFromString<String>(text.substring(start, pos))
            }
        }
        throw CoreException(ErrorCode.INVALID_MANIFEST, "unterminated string")
    }

    private fun value(depth: Int) {
        demand(depth <= 24 && ++tokens <= 100_000, ErrorCode.LIMIT_EXCEEDED, "json structure")
        ws()
        demand(pos < text.length, subject = "json value")
        when (text[pos]) {
            '{' -> {
                pos++
                ws()
                val keys = mutableSetOf<String>()
                if (pos < text.length && text[pos] == '}') {
                    pos++
                    return
                }
                while (true) {
                    demand(keys.add(string()), ErrorCode.DUPLICATE, "json key")
                    take(':')
                    value(depth + 1)
                    ws()
                    if (pos < text.length && text[pos] == '}') {
                        pos++
                        break
                    }
                    take(',')
                }
            }

            '[' -> {
                pos++
                ws()
                if (pos < text.length && text[pos] == ']') {
                    pos++
                    return
                }
                while (true) {
                    value(depth + 1)
                    ws()
                    if (pos < text.length && text[pos] == ']') {
                        pos++
                        break
                    }
                    take(',')
                }
            }

            '"' -> {
                string()
            }

            else -> {
                val start = pos
                while (pos < text.length && text[pos] !in ",]} \t\r\n") pos++
                demand(pos > start, subject = "json token")
            }
        }
    }

    fun check() {
        value(0)
        ws()
        demand(pos == text.length, subject = "json trailing input")
    }
}
