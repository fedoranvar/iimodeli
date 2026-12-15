package org.dom.iimodeli.sdk

import org.dom.iimodeli.core.DiscoveryException

/** Guidance only: a token does not accept a repository's gated terms or prove runtime compatibility. */
object DiscoveryLabels {
    fun error(
        value: DiscoveryException,
        english: Boolean,
    ): String {
        val words =
            when (value.reason) {
                "AUTH_REQUIRED" -> "Источник отклонил доступ. Проверьте токен в настройках авторизации. Для gated-моделей сначала примите условия на странице модели Hugging Face; одного токена недостаточно." to "The source denied access. Check the token in authorization settings. For gated models, accept the terms on the Hugging Face model page first; a token alone is insufficient."
                "NETWORK" -> "Источник недоступен. Повторите запрос или выберите другое зеркало в «Источники»." to "Source unavailable. Retry or select another mirror in Sources."
                "HTTP_301", "HTTP_302", "HTTP_303", "HTTP_307", "HTTP_308" -> "Источник перенаправляет запрос. Укажите конечный HTTPS origin в «Источники»." to "The source redirects requests. Set the final HTTPS origin in Sources."
                "RATE_LIMIT" -> "Лимит запросов. Повторите позже" to "Rate limit reached. Retry later"
                else -> value.reason to value.reason
            }
        val text = if (english) words.second else words.first
        return text + if (value.reason == "RATE_LIMIT" && value.retryAfterSeconds != null) " · ${value.retryAfterSeconds}s" else ""
    }
}
