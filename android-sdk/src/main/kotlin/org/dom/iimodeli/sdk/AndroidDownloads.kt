package org.dom.iimodeli.sdk

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.StatFs
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.dom.iimodeli.core.*
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Paths
import java.nio.file.StandardOpenOption.READ
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Host applications select the same engine with their own CAS/coordinator; no duplicate download logic. */
interface DownloadOwner {
    fun downloadEngine(): DownloadEngine
}

object AndroidDownloads {
    private var standalone: DownloadEngine? = null

    @JvmStatic fun bootEpoch(): String = File("/proc/sys/kernel/random/boot_id").readText().trim().also { require(it.length in 1..128) }

    @JvmStatic @JvmOverloads
    fun create(
        context: Context,
        storage: StandaloneStorageProvider,
        policy: DownloadPolicy = DownloadPolicy(),
        installer: ((CatalogEntry, Map<String, () -> InputStream>, () -> Boolean) -> InstalledModel)? = null,
    ): DownloadEngine {
        val root = File(context.noBackupFilesDir, "downloads").canonicalFile
        val local =
            DownloadLocalFiles { reference ->
                if (reference.startsWith("content:")) {
                    context.contentResolver.openInputStream(Uri.parse(reference)) ?: throw java.io.FileNotFoundException()
                } else {
                    Files.newInputStream(Paths.get(reference), READ, NOFOLLOW_LINKS)
                }
            }
        val free = { StatFs(root.path).availableBytes }
        val network = {
            val manager = context.getSystemService(android.net.ConnectivityManager::class.java)
            context.getSharedPreferences("download-policy", Context.MODE_PRIVATE).getBoolean("allow-metered", true) ||
                (!manager.isActiveNetworkMetered && manager.getNetworkCapabilities(manager.activeNetwork)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == false)
        }
        return if (installer == null) {
            DownloadEngine(root.toPath(), storage, policy, AndroidDownloadCredentials(context), local, free, networkAllowed = network)
        } else {
            DownloadEngine(root.toPath(), storage, policy, AndroidDownloadCredentials(context), local, free, installer, network)
        }
    }

    @JvmStatic @Synchronized
    fun engine(context: Context): DownloadEngine {
        val app = context.applicationContext
        if (app is DownloadOwner) return app.downloadEngine()
        standalone?.takeUnless { it.isClosed }?.let { return it }
        return create(app, AndroidStore.open(app)).also { standalone = it }
    }

    /** Call only from an explicit foreground user action. No FGS/boot restrictions are bypassed. */
    @JvmStatic @JvmOverloads
    fun startFromUser(
        context: Context,
        action: String = "START",
    ) {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) throw SdkException("NOTIFICATIONS_REQUIRED")
        context.startForegroundService(Intent(context, DownloadService::class.java).setAction(action))
    }

    internal fun controls(
        context: Context,
        action: String = "SHOW",
    ): PendingIntent =
        PendingIntent.getActivity(
            context,
            action.hashCode(),
            Intent(context, DownloadControlsActivity::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}

/** dataSync FGS started by the user; Android's timeouts/force-stop policies still apply. */
class DownloadService : Service() {
    private val worker = Executors.newSingleThreadScheduledExecutor()

    @Volatile private var engine: DownloadEngine? = null

    @Volatile private var stopping = false
    private val pendingCommands =
        java.util.concurrent.atomic
            .AtomicInteger()
    private val manager get() = getSystemService(NotificationManager::class.java)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        manager.createNotificationChannel(NotificationChannel("model-downloads", "Загрузки моделей", NotificationManager.IMPORTANCE_LOW))
        worker.scheduleWithFixedDelay({
            val e = engine ?: return@scheduleWithFixedDelay
            try {
                val jobs = e.snapshots()
                val active = e.hasRunnableJobs()
                manager.notify(3101, notification(jobs, active))
                if (!active && pendingCommands.get() == 0) {
                    stopForeground(STOP_FOREGROUND_DETACH)
                    stopSelf()
                }
            } catch (_: Exception) {
                e.stop()
                stopSelf()
            }
        }, 500, 500, TimeUnit.MILLISECONDS)
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        try {
            startForeground(3101, notification(emptyList(), true), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        pendingCommands.incrementAndGet()
        worker.execute {
            try {
                val e = AndroidDownloads.engine(this)
                engine = e
                if (stopping) return@execute
                when (intent?.action) {
                    "PAUSE" -> e.pauseAll()
                    "CANCEL" -> e.snapshots().filter { it.status !in setOf(DownloadStatus.CANCELLED, DownloadStatus.SUCCEEDED) }.forEach { e.cancel(it.id) }
                    "RESUME" -> e.snapshots().filter { it.status in setOf(DownloadStatus.PAUSED, DownloadStatus.FAILED, DownloadStatus.RETRY_WAIT) }.forEach { e.resume(it.id) }
                }
                e.start()
            } catch (_: Exception) {
                stopSelf()
            } finally {
                pendingCommands.decrementAndGet()
            }
        }
        return START_STICKY
    }

    private fun notification(
        jobs: List<DownloadSnapshot>,
        active: Boolean,
    ): Notification {
        val current = jobs.firstOrNull { it.status in setOf(DownloadStatus.RUNNING, DownloadStatus.INSTALLING, DownloadStatus.RETRY_WAIT) } ?: jobs.lastOrNull()
        val english = DownloadLabels.word(this, "ru", "en") == "en"
        val detail = current?.let { "${it.name}: ${DownloadLabels.status(it.status, english)}, ${it.downloadedBytes}/${it.totalBytes} B, ${it.speedBytesPerSecond} B/s, ETA ${it.etaSeconds?.toString() ?: "—"}" } ?: DownloadLabels.word(this, "Восстановление очереди", "Recovering queue")
        val builder =
            Notification
                .Builder(this, "model-downloads")
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(DownloadLabels.word(this, "ИИМодели — загрузки", "AI Models — downloads"))
                .setContentText(detail)
                .setStyle(Notification.BigTextStyle().bigText(detail))
                .setContentIntent(AndroidDownloads.controls(this))
                .setOngoing(active)
                .setOnlyAlertOnce(true)
                .addAction(android.R.drawable.ic_media_pause, DownloadLabels.word(this, "Пауза", "Pause"), AndroidDownloads.controls(this, "PAUSE"))
                .addAction(android.R.drawable.ic_media_play, DownloadLabels.word(this, "Продолжить", "Resume"), AndroidDownloads.controls(this, "RESUME"))
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, DownloadLabels.word(this, "Отменить", "Cancel"), AndroidDownloads.controls(this, "CANCEL"))
        if (current != null) builder.setProgress(1000, (current.downloadedBytes.toDouble() / maxOf(1, current.totalBytes) * 1000).toInt().coerceIn(0, 1000), false)
        return builder.build()
    }

    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        engine?.stop()
        worker.execute {
            try {
                engine?.pauseAll()
            } catch (_: Exception) {
            }
        }
        stopSelf() // do not self-restart or evade the dataSync time budget
    }

    override fun onDestroy() {
        stopping = true
        engine?.stop()
        worker.shutdown()
        super.onDestroy()
    }
}

/** Minimal explicit notification/transfer controls; no catalog/download-browser GUI. */
open class DownloadControlsActivity : Activity() {
    private var pendingAction = "START"
    private lateinit var text: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val layout =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(32, 48, 32, 32)
            }
        text = TextView(this).apply { text = DownloadLabels.word(this@DownloadControlsActivity, "ИИМодели — фоновая очередь\nНужны системные уведомления. Токены и модели не отображаются.", "AI Models — background queue\nNotifications are required. No credentials or model content are displayed.") }
        layout.addView(text)
        for ((label, action) in listOf(DownloadLabels.word(this, "Начать / продолжить", "Start / resume") to "RESUME", DownloadLabels.word(this, "Пауза", "Pause") to "PAUSE", DownloadLabels.word(this, "Отменить очередь", "Cancel queue") to "CANCEL")) {
            layout.addView(
                Button(this).apply {
                    this.text = label
                    filterTouchesWhenObscured = true
                    setOnClickListener { launch(action) }
                },
            )
        }
        org.dom.iimodeli.sdk.DownloadWindow
            .applyInsets(layout)
        setContentView(layout)
        if (intent.action in setOf("PAUSE", "RESUME", "CANCEL")) launch(intent.action!!)
    }

    private fun launch(action: String) {
        pendingAction = action
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 31)
        } else {
            try {
                AndroidDownloads.startFromUser(this, action)
                text.text = DownloadLabels.word(this, "Команда отправлена", "Command sent")
            } catch (_: Exception) {
                text.text = DownloadLabels.word(this, "Фоновый запуск недоступен. Очередь сохранена; повторите из открытого приложения.", "Background start unavailable. Queue saved; retry from the open app.")
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        results: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 31 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            launch(pendingAction)
        } else {
            text.text = DownloadLabels.word(this, "Уведомления не разрешены. Очередь сохранена, фоновая загрузка не запущена.", "Notifications denied. Queue saved; background transfer not started.")
        }
    }
}
