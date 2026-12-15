package org.dom.iimodeli.provider

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.dom.iimodeli.core.CoreException
import org.dom.iimodeli.sdk.Protocol
import org.dom.iimodeli.sdk.SdkException
import java.io.FileNotFoundException

class ControlService : Service() {
    private val control =
        object : Binder() {
            override fun onTransact(
                code: Int,
                data: Parcel,
                reply: Parcel?,
                flags: Int,
            ): Boolean {
                if (code == INTERFACE_TRANSACTION) {
                    reply?.writeString(Protocol.DESCRIPTOR)
                    return true
                }
                if (code != Protocol.TRANSACTION || reply == null) return super.onTransact(code, data, reply, flags)
                data.enforceInterface(Protocol.DESCRIPTOR)
                if (data.dataSize() > Protocol.MAX_WIRE_BYTES) throw IllegalArgumentException("request limit")
                val result =
                    try {
                        val input = data.readBundle(javaClass.classLoader) ?: fail("INVALID_REQUEST")
                        if (data.dataAvail() != 0) fail("INVALID_REQUEST")
                        ProviderStore.get(this@ControlService).dispatch(getCallingUid(), input)
                    } catch (e: Exception) {
                        Bundle().apply {
                            putString(
                                "error",
                                when (e) {
                                    is SdkException -> e.code
                                    is CoreException -> e.code.name
                                    is SecurityException -> "PERMISSION_DENIED"
                                    else -> "STORAGE_IO"
                                },
                            )
                        }
                    }
                reply.writeNoException()
                reply.writeBundle(result)
                return true
            }
        }

    override fun onBind(intent: Intent): IBinder = control
}

class ModelProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(
        uri: Uri,
        mode: String,
    ): ParcelFileDescriptor =
        try {
            ProviderStore.get(context!!).open(Binder.getCallingUid(), uri, mode)
        } catch (e: Exception) {
            throw FileNotFoundException(if (e is SdkException) e.code else "STORAGE_IO").apply { initCause(e) }
        }

    override fun getType(uri: Uri): String = "application/octet-stream"

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        args: Array<out String>?,
        sort: String?,
    ): Cursor = throw SecurityException("unsupported")

    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri = throw SecurityException("read-only")

    override fun delete(
        uri: Uri,
        selection: String?,
        args: Array<out String>?,
    ): Int = throw SecurityException("read-only")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        args: Array<out String>?,
    ): Int = throw SecurityException("read-only")

    override fun call(
        method: String,
        arg: String?,
        extras: Bundle?,
    ): Bundle = throw SecurityException("use control service")
}

class ConsentActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val store = ProviderStore.get(this)
        val token = intent.data?.schemeSpecificPart ?: return finish()
        val id =
            try {
                store.pending(token)
            } catch (_: Exception) {
                return finish()
            }
        val layout =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(32, 48, 32, 32)
            }
        layout.addView(
            TextView(this).apply {
                text =
                    org.dom.iimodeli.sdk.DownloadLabels
                        .word(this@ConsentActivity, "Доступ к локальным моделям\n\n${id.packageName}\nUID ${id.uid}\nSHA-256 сертификата:\n${id.certificates}\n\nРазрешить чтение установленных моделей? Приложение сможет сохранять выданные данные. Отзыв остановит новые открытия; уже выданные FD/mmap останутся доступны.", "Local model access\n\n${id.packageName}\nUID ${id.uid}\nSigner SHA-256:\n${id.certificates}\n\nAllow reading installed models? This app may retain issued data. Revocation blocks new opens; issued FD/mmap remain readable.")
            },
        )
        for ((label, allow) in listOf(
            org.dom.iimodeli.sdk.DownloadLabels
                .word(this, "Разрешить", "Allow") to true,
            org.dom.iimodeli.sdk.DownloadLabels
                .word(this, "Отказать", "Deny") to false,
        )) {
            layout.addView(
                Button(this).apply {
                    text = label
                    filterTouchesWhenObscured = true
                    setOnClickListener {
                        try {
                            store.decide(token, allow)
                        } finally {
                            finish()
                        }
                    }
                },
            )
        }
        org.dom.iimodeli.sdk.DownloadWindow
            .applyInsets(layout)
        setContentView(ScrollView(this).apply { addView(layout) })
    }
}

/** Minimal access/revoke surface only; catalog/download GUI belongs to Stage 3. */
class AccessActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        render()
    }

    private fun render() {
        val store = ProviderStore.get(this)
        val layout =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(32, 48, 32, 32)
            }
        layout.addView(TextView(this).apply { text = "ИИМодели — доступ приложений\nОтзыв блокирует новые открытия. Выданные FD/mmap не отзываются." })
        store.registrations().forEach { id ->
            layout.addView(
                Button(this).apply {
                    text = "Отозвать: ${id.packageName}"
                    filterTouchesWhenObscured = true
                    setOnClickListener {
                        store.revoke(id.packageName)
                        render()
                    }
                },
            )
        }
        org.dom.iimodeli.sdk.DownloadWindow
            .applyInsets(layout)
        setContentView(layout)
    }
}

class PackageChanges : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action == Intent.ACTION_PACKAGE_REMOVED && intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
        val pkg = intent.data?.schemeSpecificPart ?: return
        // Fail closed on uninstall/replacement; also checked on every IPC, independently of broadcasts.
        val store = ProviderStore.get(context)
        if (intent.action in setOf(Intent.ACTION_PACKAGE_REMOVED, Intent.ACTION_PACKAGE_FULLY_REMOVED)) store.packageRemoved(pkg) else store.revoke(pkg)
    }
}
