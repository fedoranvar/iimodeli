package org.dom.iimodeli.core

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

internal val payload = "model fixture".toByteArray()

internal fun fixture(
    category: String = "stt",
    version: String = "1",
    order: Long = 1,
    paths: List<String> = listOf("weights/model.onnx", "tokens.txt"),
): ModelManifest =
    ModelManifest(
        key = ModelKey("user.test", "fixture", version, "int8"),
        name = "Модель",
        description = "Тестовая модель",
        category = category,
        family = "any-family",
        versionOrder = order,
        revision = "test-revision",
        languages = listOf("ru"),
        license = ModelLicense("LicenseRef-Test"),
        format = "onnx",
        quantization = "int8",
        availability = Availability.INSTALLABLE,
        files = paths.map { ModelFile(it, payload.size.toLong(), sha256(payload), "weights") },
        runtimes = listOf(RuntimeRequirement("test-runtime", listOf("1.0"), "test-adapter", setOf(StorageMode.STANDALONE), "test only")),
    )

internal fun ModelManifest.entry(): CatalogEntry = CatalogEntry(this, CatalogOrigin("test", key.publisher, SourceTrust.USER))

internal fun ModelManifest.streams(): Map<String, () -> ByteArrayInputStream> = files.associate { it.path to { ByteArrayInputStream(payload) } }

internal fun failure(
    code: ErrorCode,
    block: () -> Unit,
) {
    assertEquals(code, assertFailsWith<CoreException>(block = block).code)
}

internal fun temporary(block: (Path) -> Unit) {
    val path = Files.createTempDirectory("iimodeli-test-")
    try {
        block(path)
    } finally {
        path.toFile().deleteRecursively()
    }
}
