package org.dom.iimodeli.sdk

import android.content.Context
import org.dom.iimodeli.core.DownloadStatus

object DownloadLabels {
    fun word(
        context: Context,
        ru: String,
        en: String,
    ): String =
        if (context.getSharedPreferences("download-policy", Context.MODE_PRIVATE).getString(
                "language",
                context.resources.configuration.locales[0]
                    .language,
            ) == "en"
        ) {
            en
        } else {
            ru
        }

    fun status(
        value: DownloadStatus,
        english: Boolean,
    ): String {
        val words =
            when (value) {
                DownloadStatus.QUEUED -> "В очереди / ожидание сети" to "Queued / waiting for network"
                DownloadStatus.RUNNING -> "Загрузка" to "Downloading"
                DownloadStatus.INSTALLING -> "Установка" to "Installing"
                DownloadStatus.RETRY_WAIT -> "Ожидание повтора" to "Waiting to retry"
                DownloadStatus.PAUSED -> "Приостановлено" to "Paused"
                DownloadStatus.CANCELLING -> "Отмена…" to "Cancelling…"
                DownloadStatus.CANCELLED -> "Отменено" to "Cancelled"
                DownloadStatus.SUCCEEDED -> "Завершено" to "Completed"
                DownloadStatus.FAILED -> "Ошибка" to "Failed"
            }
        return if (english) words.second else words.first
    }
}
