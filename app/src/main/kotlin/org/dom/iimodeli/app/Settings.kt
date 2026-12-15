package org.dom.iimodeli.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import org.dom.design.tokens.DomTokens
import org.dom.design.tokens.DomTokens.Space
import org.dom.iimodeli.core.*

private data class EditForm(
    val title: String,
    val labels: List<String>,
    val secret: Boolean = false,
    val submit: (List<String>) -> Unit,
)

@Composable fun Settings(
    repo: OwnerRepository,
    state: OwnerSnapshot,
    onChanged: () -> Unit,
    onWork: (() -> Unit) -> Unit,
    onCatalog: () -> Unit,
    onClean: () -> Unit,
) {
    var edit by remember { mutableStateOf<EditForm?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(repo) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
        repo.prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { repo.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val en = LocalEnglish.current

    fun w(
        ru: String,
        enText: String,
    ) = if (en) enText else ru
    DomList {
        item {
            Section(tr("Внешний вид", "Appearance")) {
                Choice(tr("Язык", "Language"), listOf("ru" to "Русский", "en" to "English"), repo.prefs.getString("language", "ru")!!, {
                    repo.set("language", it)
                    onChanged()
                })
                Choice(tr("Тема", "Theme"), listOf("system" to tr("Системная", "System"), "light" to tr("Светлая", "Light"), "dark" to tr("Тёмная", "Dark")), repo.prefs.getString("theme", "system")!!, {
                    repo.set("theme", it)
                    onChanged()
                })
                Choice(tr("Палитра", "Palette"), listOf("dom" to "DOM 0.2", "classic" to "Material 3", "dynamic" to "Material You", "base16" to "Base16 One"), repo.prefs.getString("palette", "dom")!!.let { if (it == "material") "dom" else it }, {
                    repo.set("palette", it)
                    onChanged()
                })
            }
        }
        item {
            Section(tr("Загрузка и сеть", "Downloads and network")) {
                Choice(tr("Параллельность", "Parallelism"), (1..8).map { it.toString() to it.toString() }, repo.prefs.getInt("parallelism", 2).toString(), { value ->
                    onWork {
                        repo.engine.setParallelism(value.toInt())
                        check(
                            repo.prefs
                                .edit()
                                .putInt("parallelism", value.toInt())
                                .commit(),
                        )
                    }
                    revision++
                })
                val policy = repo.context.getSharedPreferences("download-policy", android.content.Context.MODE_PRIVATE)
                var metered by remember(revision) { mutableStateOf(policy.getBoolean("allow-metered", false)) }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.step2)) {
                    Text(tr("Разрешить мобильную / платную сеть", "Allow mobile / metered network"), Modifier.weight(1f))
                    Switch(metered, {
                        metered = it
                        check(policy.edit().putBoolean("allow-metered", it).commit())
                    }, modifier = Modifier.semantics { contentDescription = w("Разрешить мобильную сеть", "Allow metered network") })
                }
                Meta(tr("Ограничение применяется к foreground очереди и SDK-запросам. При запрете передача ждёт подходящую сеть.", "The restriction applies to foreground jobs and SDK requests. Transfers wait for an allowed network."))
            }
        }
        item {
            Section(tr("Источники каталогов", "Catalog sources")) {
                Meta(tr("Пользовательские каталоги всегда user.*. HTTPS без подписи не становится доверенным org.dom. При закреплённом Ed25519-ключе требуется URL.sig (Base64 подпись точных JSON bytes).", "User catalogs stay in user.*. Unsigned HTTPS never becomes trusted org.dom. A pinned Ed25519 key requires URL.sig (Base64 signature over exact JSON bytes)."))
                SecondaryAction(onClick = onCatalog) { Text(tr("Импорт JSON каталога", "Import catalog JSON")) }
                SecondaryAction(onClick = {
                    edit =
                        EditForm(w("Добавить HTTPS каталог", "Add HTTPS catalog"), listOf("publisher (user.*)", "HTTPS URL", w("Ed25519 X509 Base64 (необязательно)", "Ed25519 X509 Base64 (optional)"))) { values ->
                            onWork { repo.saveFeed(values[0].trim(), values[1].trim(), values[2]) }
                            revision++
                        }
                }) { Text(tr("Добавить / изменить источник", "Add / edit source")) }
                state.catalog.map { it.origin }.distinct().forEach { origin ->
                    Meta("${origin.id} · ${if (origin.trust == SourceTrust.USER) tr("пользовательский","user") else tr("встроенный","bundled")}")
                    if (origin.trust == SourceTrust.USER) {
                        TextButton(onClick = {
                            onWork { repo.removeFeed(origin.id) }
                            revision++
                        }) { Text(tr("Удалить каталог", "Remove catalog")) }
                    }
                }
                repo.feeds().forEach { (publisher, url) ->
                    Text(publisher)
                    Meta(url)
                    Actions {
                        TextButton(onClick = { onWork { repo.updateFeed(publisher, url) } }) { Text(tr("Обновить", "Update")) }
                        TextButton(onClick = {
                            onWork { repo.removeFeed(publisher) }
                            revision++
                        }) { Text(tr("Удалить источник", "Remove source")) }
                    }
                }
            }
        }
        item {
            Section(tr("Зеркала и авторизация", "Mirrors and authorization")) {
                Meta(tr("Зеркала и новые aliases применяются к новым задачам. Обновлённый токен существующего alias используется при следующей попытке.", "Mirrors and new aliases apply to new jobs. An updated token for an existing alias is used on the next attempt."))
                Meta(tr("Зеркала обязаны отдавать тот же SHA-256. Bearer хранится в Android Keystore и ограничен origin. Он не передаётся при cross-origin redirect.", "Mirrors must serve the same SHA-256. Bearer is encrypted using Android Keystore and scoped to an origin. Cross-origin redirects strip it."))
                SecondaryAction(onClick = {
                    edit =
                        EditForm(w("Зеркало", "Mirror"), listOf(w("Исходный HTTPS URL", "Original HTTPS URL"), w("HTTPS зеркала, по одному в строке", "Mirror HTTPS URLs, one per line"))) { values ->
                            onWork {
                                repo.saveMirrors(values[0].trim(), values[1])
                            }
                        }
                }) { Text(tr("Настроить зеркала", "Configure mirrors")) }
                SecondaryAction(onClick = { edit = EditForm(w("Авторизация", "Authorization"), listOf("HTTPS origin", w("Локальный alias", "Local alias"), "Bearer token"), true) { values -> onWork { repo.credential(values[0].trim(), values[1].trim(), values[2]) } } }) { Text(tr("Сохранить credential", "Save credential")) }
                TextButton(onClick = {
                    edit =
                        EditForm(w("Удалить credential", "Remove credential"), listOf("HTTPS origin", w("Локальный alias", "Local alias"))) { values ->
                            onWork {
                                org.dom.iimodeli.sdk
                                    .AndroidDownloadCredentials(repo.context)
                                    .remove(values[1])
                                repo.prefs
                                    .edit()
                                    .remove("credential:${repo.origin(values[0])}")
                                    .commit()
                            }
                        }
                }) { Text(tr("Удалить credential", "Remove credential")) }
            }
        }
        item {
            Section(tr("Хранилище и очистка", "Storage and cleanup"), panel = true) {
                Text("CAS ${bytes(state.usage.uniqueBytes + state.usage.orphanBytes)}")
                Meta(tr("Без ссылок: ", "Unreferenced: ") + bytes(state.usage.orphanBytes))
                SecondaryAction(onClick = onClean) { Text(tr("Безопасная очистка CAS", "Safe CAS cleanup")) }
                Meta(tr("Неиспользуемое не означает удаляемое. Current-boot/unknown FD exposures защищены независимо от close/revoke. При leases очистка Busy.", "Unused does not mean deletable. Current-boot/unknown FD exposures survive close/revoke. Active leases block cleanup."))
            }
        }
        item {
            Section(tr("О приложении", "About")) {
                Meta("ИИМодели ${BuildConfig.VERSION_NAME} · DOM ${DomTokens.VERSION}")
                Meta(tr("Runtime, активная модель и RAM принадлежат потребителю. Приложение не выполняет инференс.", "Runtime, active model and RAM belong to the consumer. This app does not run inference."))
            }
        }
    }
    edit?.let { form ->
        var values by remember(form) { mutableStateOf(form.labels.map { "" }) }
        DomDialog(onDismissRequest = { edit = null }, title = { Text(form.title) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Space.step2)) {
                form.labels.forEachIndexed { index, label ->
                    if (form.secret && index == 2) {
                        OutlinedTextField(
                            values[index],
                            { value -> values = values.toMutableList().also { it[index] = value } },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(label) },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions =
                                androidx.compose.foundation.text
                                    .KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password, autoCorrectEnabled = false),
                            singleLine = true,
                        )
                    } else {
                        OutlinedTextField(values[index], { value -> values = values.toMutableList().also { it[index] = value } }, modifier = Modifier.fillMaxWidth(), label = { Text(label) }, maxLines = 3)
                    }
                }
            }
        }, confirmButton = {
            TextButton(onClick = {
                form.submit(values)
                edit = null
            }) { Text(tr("Сохранить", "Save")) }
        }, dismissButton = { focus -> TextButton(onClick = { edit = null }, modifier = focus) { Text(tr("Отмена", "Cancel")) } })
    }
}
