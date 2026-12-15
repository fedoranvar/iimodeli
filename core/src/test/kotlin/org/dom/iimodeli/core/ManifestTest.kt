package org.dom.iimodeli.core

import kotlin.test.*

class ManifestTest {
    @Test fun roundTripAndAllCategories() {
        (ManifestValidation.categories + "org.example.reranker").forEach { category ->
            val m = fixture(category)
            assertEquals(m, ManifestCodec.parse(ManifestCodec.encode(m)))
        }
        val incomplete = fixture().copy(files = emptyList(), license = null, availability = Availability.METADATA_ONLY)
        assertEquals(incomplete, ManifestCodec.parse(ManifestCodec.encode(incomplete)))
    }

    @Test fun rejectsUnsafePathsAndAliases() {
        listOf("../x", "/x", "x/../y", "x\\y", "a//b", "./a", "a/", "a%2fb", "content://a", "a\u0000b", "NUL.txt", "x.")
            .forEach { path -> failure(ErrorCode.UNSAFE_PATH) { ManifestValidation.validate(fixture(paths = listOf(path))) } }
        failure(ErrorCode.DUPLICATE) { ManifestValidation.validate(fixture(paths = listOf("a", "A"))) }
        failure(ErrorCode.UNSAFE_PATH) { ManifestValidation.validate(fixture(paths = listOf("a", "a/b"))) }
    }

    @Test fun rejectsSchemaAndInvalidMetadata() {
        failure(ErrorCode.SCHEMA_UNSUPPORTED) { ManifestValidation.validate(fixture().copy(schemaVersion = 2)) }
        failure(ErrorCode.INVALID_MANIFEST) { ManifestValidation.validate(fixture().copy(files = emptyList())) }
        failure(ErrorCode.INVALID_MANIFEST) { ManifestValidation.validate(fixture().copy(license = null)) }
        failure(ErrorCode.INVALID_MANIFEST) { ManifestValidation.validate(fixture().copy(languages = listOf("ru_XX"))) }
        failure(ErrorCode.INVALID_MANIFEST) {
            ManifestValidation.validate(fixture().copy(resources = Resources(100)))
        }
        failure(ErrorCode.INVALID_MANIFEST) {
            ManifestValidation.validate(fixture().copy(sources = listOf(ModelSource("x", "https://user:pass@example.org/a", "r"))))
        }
        failure(ErrorCode.INVALID_MANIFEST) {
            ManifestValidation.validate(fixture().copy(files = listOf(fixture().files.first().copy(sha256 = "f"))))
        }
        failure(ErrorCode.INVALID_MANIFEST) {
            ManifestValidation.validate(fixture().copy(files = listOf(fixture().files.first().copy(sourceIds = listOf("missing")))))
        }
    }

    @Test fun validatesSourcesMirrorsAndNestedPackageLayout() {
        val m =
            fixture().copy(
                sources =
                    listOf(
                        ModelSource(
                            "archive",
                            "https://example.org/model.zip",
                            "r",
                            mirrors = listOf("https://mirror.example.org/model.zip"),
                            sizeBytes = 100,
                            sha256 = sha256(payload),
                            archiveRoot = "package/v1",
                        ),
                    ),
            )
        assertEquals(m, ManifestCodec.parse(ManifestCodec.encode(m)))
        failure(ErrorCode.UNSAFE_PATH) {
            ManifestValidation.validate(m.copy(sources = listOf(m.sources.single().copy(archiveRoot = "../outside"))))
        }
        failure(ErrorCode.INVALID_MANIFEST) {
            ManifestValidation.validate(m.copy(sources = listOf(m.sources.single().copy(mirrors = listOf("http://example.org/model.zip")))))
        }
        failure(ErrorCode.INVALID_MANIFEST) {
            ManifestValidation.validate(m.copy(sources = listOf(m.sources.single().copy(sha256 = "invalid"))))
        }
    }

    @Test fun boundedStrictJson() {
        val bytes = ManifestCodec.encode(fixture())
        failure(ErrorCode.DUPLICATE) { ManifestCodec.parse("{\"a\":1,\"\\u0061\":2}".toByteArray()) }
        failure(ErrorCode.INVALID_MANIFEST) { ManifestCodec.parse(byteArrayOf(0xc0.toByte(), 0xaf.toByte())) }
        failure(ErrorCode.INVALID_MANIFEST) { ManifestCodec.parse(bytes + "junk".toByteArray()) }
        failure(ErrorCode.INVALID_MANIFEST) { ManifestCodec.parse("{}".toByteArray()) }
        failure(ErrorCode.INVALID_MANIFEST) {
            ManifestCodec.parse(bytes.toString(Charsets.UTF_8).replace("\"schemaVersion\":1,", "").toByteArray())
        }
        failure(ErrorCode.INVALID_MANIFEST) {
            ManifestCodec.parse(bytes.toString(Charsets.UTF_8).replace("\"name\":", "\"unknown\":").toByteArray())
        }
        failure(ErrorCode.LIMIT_EXCEEDED) { ManifestCodec.parse(ByteArray(ManifestValidation.MAX_BYTES + 1)) }
        failure(ErrorCode.LIMIT_EXCEEDED) { ManifestCodec.parse(("[".repeat(30) + "0" + "]".repeat(30)).toByteArray()) }
        failure(ErrorCode.LIMIT_EXCEEDED) {
            ManifestValidation.validate(fixture().copy(files = listOf(fixture().files.first().copy(size = Long.MAX_VALUE))))
        }
    }
}
