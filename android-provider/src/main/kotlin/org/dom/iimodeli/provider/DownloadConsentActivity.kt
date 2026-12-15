package org.dom.iimodeli.provider

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.dom.iimodeli.sdk.AndroidDownloads

/** Separate approval for network/storage costs; a read grant alone never starts a download. */
class DownloadConsentActivity : Activity() {
    private lateinit var token: String
    private lateinit var store: ProviderStore

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        store = ProviderStore.get(this)
        token = intent.data?.schemeSpecificPart ?: return finish()
        val request =
            try {
                store.pendingDownload(token)
            } catch (_: Exception) {
                return finish()
            }
        val plan = request.plan
        val domains =
            plan
                ?.artifacts
                ?.flatMap { it.sources }
                ?.map { java.net.URI(it.location).host }
                ?.distinct()
                .orEmpty()
        val russian =
            "Разрешить фоновую загрузку?\n${request.identity.packageName}\nUID ${request.identity.uid}\nСертификат SHA-256: ${request.identity.certificates}\n\n" +
                if (plan != null) {
                    "${plan.entry.manifest.name}\nЗагрузка ${plan.artifacts.sumOf { it.size }} B; модель ${plan.entry.manifest.totalBytes} B\nИсточники: ${domains.take(8).joinToString()}\nЛицензия: ${plan.entry.manifest.license?.id}\n${plan.entry.manifest.license?.url.orEmpty()}\nОбновление публикуется атомарно; старые версии сохраняются."
                } else {
                    "Продолжить ранее одобренную задачу ${request.resumeId}?"
                }
        val english =
            "Allow background download?\n${request.identity.packageName}\nUID ${request.identity.uid}\nSigner SHA-256: ${request.identity.certificates}\n\n" +
                if (plan != null) {
                    "${plan.entry.manifest.name}\nDownload ${plan.artifacts.sumOf { it.size }} B; model ${plan.entry.manifest.totalBytes} B\nSources: ${domains.take(8).joinToString()}\nLicense: ${plan.entry.manifest.license?.id}\n${plan.entry.manifest.license?.url.orEmpty()}\nAtomic installation; earlier versions are retained."
                } else {
                    "Resume previously approved job ${request.resumeId}?"
                }
        val message =
            org.dom.iimodeli.sdk.DownloadLabels
                .word(this, russian, english)
        val layout =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(32, 48, 32, 32)
            }
        layout.addView(TextView(this).apply { text = message })
        layout.addView(
            Button(this).apply {
                text =
                    org.dom.iimodeli.sdk.DownloadLabels
                        .word(this@DownloadConsentActivity, "Одобрить загрузку", "Approve download")
                filterTouchesWhenObscured = true
                setOnClickListener { approve() }
            },
        )
        layout.addView(
            Button(this).apply {
                text =
                    org.dom.iimodeli.sdk.DownloadLabels
                        .word(this@DownloadConsentActivity, "Отказать", "Deny")
                filterTouchesWhenObscured = true
                setOnClickListener {
                    store.decideDownload(token, false)
                    finish()
                }
            },
        )
        org.dom.iimodeli.sdk.DownloadWindow
            .applyInsets(layout)
        setContentView(ScrollView(this).apply { addView(layout) })
    }

    private fun approve() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 31)
        } else {
            try {
                val id = store.decideDownload(token, true) ?: return finish()
                setResult(RESULT_OK, Intent().putExtra("job", id))
                AndroidDownloads.startFromUser(this)
            } catch (_: Exception) {
                setResult(RESULT_CANCELED)
            }
            finish()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        results: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 31 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            approve()
        } else {
            store.decideDownload(token, false)
            finish()
        }
    }
}
