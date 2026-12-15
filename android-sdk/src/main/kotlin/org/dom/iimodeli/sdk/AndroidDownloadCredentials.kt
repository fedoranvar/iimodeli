package org.dom.iimodeli.sdk

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import org.dom.iimodeli.core.DownloadCredentials
import org.dom.iimodeli.core.DownloadError
import org.dom.iimodeli.core.DownloadException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Per-UID AES-GCM/Keystore storage. Plans persist only reference names, never tokens or Authorization headers. */
class AndroidDownloadCredentials(
    context: Context,
) : DownloadCredentials {
    companion object {
        private val gate = Any()
    }

    private val directory = File(context.noBackupFilesDir.canonicalFile, "download-credentials")

    private fun file(reference: String): File {
        require(Regex("[a-zA-Z0-9_.-]{1,64}").matches(reference))
        val name = MessageDigest.getInstance("SHA-256").digest(reference.toByteArray()).joinToString("") { "%02x".format(it) }
        directory.mkdirs()
        require(
            !java.nio.file.Files
                .isSymbolicLink(directory.toPath()) && directory.isDirectory,
        )
        return File(directory, "$name.cred").also {
            require(
                !java.nio.file.Files
                    .isSymbolicLink(it.toPath()),
            )
        }
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("iimodeli-downloads-v1", null) as? SecretKey)?.let { return it }
        return KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(
                    KeyGenParameterSpec
                        .Builder("iimodeli-downloads-v1", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build(),
                )
            }.generateKey()
    }

    @Synchronized fun set(
        reference: String,
        origin: String,
        token: String,
    ) {
        synchronized(gate) {
            val uri = URI(origin)
            require(uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null && uri.path.orEmpty() in setOf("", "/"))
            require(token.length in 1..8192 && token.all { it > ' ' && it.code <= 126 })
            val scope = "https://${uri.host.lowercase()}:${if (uri.port < 0) 443 else uri.port}"
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            cipher.updateAAD(reference.toByteArray())
            val plain =
                JSONObject()
                    .put("origin", scope)
                    .put("token", token)
                    .toString()
                    .toByteArray()
            val encrypted =
                JSONObject()
                    .put("version", 1)
                    .put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                    .put("ciphertext", Base64.encodeToString(cipher.doFinal(plain), Base64.NO_WRAP))
                    .toString()
                    .toByteArray()
            plain.fill(0)
            atomic(file(reference), encrypted)
        }
    }

    @Synchronized override fun token(
        reference: String,
        origin: String,
    ): String? {
        synchronized(gate) {
            val f = file(reference)
            if (!f.exists()) return null
            try {
                require(f.length() in 1..32768)
                val wrapper = JSONObject(f.readText())
                require(wrapper.getInt("version") == 1)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(wrapper.getString("iv"), Base64.NO_WRAP)))
                cipher.updateAAD(reference.toByteArray())
                val plain = cipher.doFinal(Base64.decode(wrapper.getString("ciphertext"), Base64.NO_WRAP))
                val value =
                    try {
                        JSONObject(String(plain))
                    } finally {
                        plain.fill(0)
                    }
                return if (value.getString("origin") == origin) value.getString("token") else null
            } catch (_: Exception) {
                throw DownloadException(DownloadError.AUTH_REQUIRED)
            }
        }
    }

    @Synchronized fun remove(reference: String) {
        synchronized(gate) {
            java.nio.file.Files
                .deleteIfExists(file(reference).toPath())
            syncDirectory(directory)
        }
    }

    private fun atomic(
        target: File,
        bytes: ByteArray,
    ) {
        val pending = File(target.parentFile, target.name + ".pending")
        java.nio.file.Files
            .deleteIfExists(pending.toPath())
        FileOutputStream(pending).use {
            it.write(bytes)
            it.fd.sync()
        }
        Os.rename(pending.path, target.path)
        syncDirectory(directory)
    }

    private fun syncDirectory(directory: File) {
        val fd = Os.open(directory.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        try {
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    }
}
