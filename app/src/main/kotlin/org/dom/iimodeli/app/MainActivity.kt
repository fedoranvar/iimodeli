package org.dom.iimodeli.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import org.dom.design.tokens.DomTokens.Space
import org.dom.iimodeli.core.*
import org.dom.iimodeli.sdk.AndroidDownloads
import org.dom.iimodeli.sdk.SdkException
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(base: Context) {
        val config = Configuration(base.resources.configuration)
        config.setLocale(Locale.forLanguageTag(base.getSharedPreferences("gui", MODE_PRIVATE).getString("language", "ru")!!))
        super.attachBaseContext(base.createConfigurationContext(config))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val prefs = getSharedPreferences("gui", MODE_PRIVATE)
        val repository =
            try {
                (application as ModelApplication).repository
            } catch (e: Exception) {
                setContent {
                    ModelTheme(prefs) {
                        Scaffold(contentWindowInsets = WindowInsets.safeDrawing) { padding ->
                            Column(
                                Modifier
                                    .fillMaxSize()
                                    .padding(padding)
                                    .verticalScroll(rememberScrollState())
                                    .padding(Space.step4),
                                verticalArrangement = Arrangement.spacedBy(Space.step2),
                            ) {
                                Text(tr("Не удалось открыть хранилище", "Storage could not be opened"), style = MaterialTheme.typography.titleLarge)
                                StateText(errorText(e, LocalEnglish.current), error = true)
                                PrimaryAction(onClick = { recreate() }) { Text(tr("Повторить", "Retry")) }
                            }
                        }
                    }
                }
                return
            }
        setContent { ModelTheme(prefs) { ModelApp(repository, { recreate() }) } }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun ModelApp(
        repo: OwnerRepository,
        recreate: () -> Unit,
    ) {
        val scope = rememberCoroutineScope()
        var snapshot by remember { mutableStateOf<OwnerSnapshot?>(null) }
        var message by remember { mutableStateOf<String?>(null) }
        var snapshotFailure by remember { mutableStateOf<String?>(null) }
        val screenState = rememberSaveableStateHolder()
        var working by remember { mutableStateOf(false) }
        var tab by rememberSaveable { mutableIntStateOf(0) }
        var selected by remember { mutableStateOf<CatalogEntry?>(null) }
        var confirmation by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
        val english = LocalEnglish.current
        BackHandler(enabled = selected != null) { selected = null }

        fun words(
            ru: String,
            en: String,
        ) = if (english) en else ru

        fun work(action: () -> Unit) {
            scope.launch {
                working = true
                try {
                    withContext(Dispatchers.IO) { action() }
                    val refreshed =
                        withContext(Dispatchers.IO) {
                            try {
                                repo.snapshot()
                            } catch (e: CoreException) {
                                if (e.code == ErrorCode.BUSY) null else throw e
                            }
                        }
                    if (refreshed != null) snapshot = refreshed
                    message = words("Готово", "Done")
                } catch (e: Exception) {
                    message = errorText(e, english)
                } finally {
                    working = false
                }
            }
        }
        var serviceAction by remember { mutableStateOf("START") }
        val notification =
            rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
                if (allowed) {
                    try {
                        AndroidDownloads.startFromUser(this@MainActivity, serviceAction)
                    } catch (e: Exception) {
                        message = errorText(e, english)
                    }
                } else {
                    message = words("Разрешите уведомления для фоновой загрузки. Очередь сохранена.", "Allow notifications for background downloads. The queue is saved.")
                }
            }

        fun start(action: String = "START") {
            serviceAction = action
            if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notification.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                try {
                    AndroidDownloads.startFromUser(this@MainActivity, action)
                } catch (e: Exception) {
                    message = errorText(e, english)
                }
            }
        }

        fun enqueue(plan: DownloadPlan) {
            scope.launch {
                working = true
                try {
                    withContext(Dispatchers.IO) { repo.enqueue(plan) }
                    tab = 2
                    selected = null
                    start()
                } catch (e: Exception) {
                    message = errorText(e, english)
                } finally {
                    working = false
                }
            }
        }
        LaunchedEffect(repo) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    try {
                        snapshot = withContext(Dispatchers.IO) { repo.snapshot() }
                        snapshotFailure = null
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        if (snapshot == null || e !is CoreException || e.code != ErrorCode.BUSY) snapshotFailure = errorText(e, english)
                    }
                    delay(1000)
                }
            }
        }
        var importEntry by remember { mutableStateOf<CatalogEntry?>(null) }
        var importUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
        var importIndex by remember { mutableIntStateOf(0) }
        var zipRoot by remember { mutableStateOf("") }
        var importNext by remember { mutableStateOf(false) }
        val rawPicker =
            rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) {
                    try {
                        repo.retain(uri)
                        importUris = importUris + uri
                        importIndex++
                        if (importIndex == importEntry!!.manifest.files.size) {
                            enqueue(repo.localFiles(importEntry!!, importUris))
                            importEntry = null
                        } else {
                            importNext = true
                        }
                    } catch (e: Exception) {
                        message = errorText(e, english)
                        importEntry = null
                    }
                } else {
                    importEntry = null
                }
            }
        val zipPicker =
            rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) {
                    try {
                        repo.retain(uri)
                        scope.launch {
                            working = true
                            try {
                                val plan = withContext(Dispatchers.IO) { repo.localZip(importEntry!!, uri, zipRoot) }
                                enqueue(plan)
                            } catch (e: Exception) {
                                message = errorText(e, english)
                            } finally {
                                working = false
                                importEntry = null
                            }
                        }
                    } catch (e: Exception) {
                        message = errorText(e, english)
                    }
                }
            }
        var pickImport by remember { mutableStateOf(false) }
        val catalogPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) work { repo.catalog(uri) } }
        val manifestPicker =
            rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) {
                    scope.launch {
                        try {
                            selected = withContext(Dispatchers.IO) { repo.manifest(uri) }
                        } catch (e: Exception) {
                            message = errorText(e, english)
                        }
                    }
                }
            }
        val titles = listOf(tr("Каталог", "Catalog"), tr("Установленные", "Installed"), tr("Загрузки", "Downloads"), tr("Приложения", "Apps"), tr("Настройки", "Settings"))
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            if (selected == null) titles[tab] else tr("Модель", "Model"),
                            Modifier.semantics { heading() },
                            style = MaterialTheme.typography.titleLarge,
                        )
                    },
                    navigationIcon = { if (selected != null) TextButton(onClick = { selected = null }) { Text(tr("Назад", "Back")) } },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
                    windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                )
            },
            bottomBar = {
                if (selected == null) {
                    val shortTitles = titles.toMutableList().also { it[1] = tr("Локальные", "Installed") }
                    if (LocalDensity.current.fontScale > 1.3f) {
                        Surface(color = MaterialTheme.colorScheme.surface) {
                            DomTabs(tab, shortTitles, { tab = it }, Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)))
                        }
                    } else {
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surface,
                            windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                        ) {
                            shortTitles.forEachIndexed { index, title ->
                                NavigationBarItem(
                                    selected = tab == index,
                                    onClick = { tab = index },
                                    icon = { Text(listOf("⌕", "▤", "↓", "◇", "⚙")[index], style = MaterialTheme.typography.titleLarge) },
                                    label = { Text(title, style = MaterialTheme.typography.labelSmall) },
                                    colors =
                                        NavigationBarItemDefaults.colors(
                                            selectedIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                            indicatorColor = MaterialTheme.colorScheme.secondaryContainer,
                                        ),
                                )
                            }
                        }
                    }
                }
            },
        ) { padding ->
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .consumeWindowInsets(padding)
                    .imePadding(),
            ) {
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                (message ?: snapshotFailure?.takeIf { snapshot != null })?.let { text ->
                    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = Space.step3),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            StateText(
                                text,
                                error = text != words("Готово", "Done"),
                                modifier = Modifier.weight(1f).heightIn(max = Space.step16).verticalScroll(rememberScrollState()),
                            )
                            if (message != null) TextButton(onClick = { message = null }) { Text(tr("Закрыть", "Dismiss")) }
                        }
                    }
                }
                val state = snapshot
                if (state == null) {
                    Box(Modifier.fillMaxSize().padding(Space.step4), contentAlignment = Alignment.Center) {
                        val failure = snapshotFailure
                        if (failure == null) {
                            CircularProgressIndicator()
                        } else {
                            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Space.step2)) {
                                StateText(failure, error = true)
                                PrimaryAction(onClick = recreate) { Text(tr("Повторить", "Retry")) }
                            }
                        }
                    }
                } else if (selected != null) {
                    Details(selected!!, state, onSelect = { selected = it }, onDownload = { entry ->
                        confirmation = words("Скачать ${entry.manifest.name}? ${bytes(entry.manifest.totalBytes)}. Лицензия: ${entry.manifest.license?.id ?: "—"}. Источники: ${entry.manifest.sources.map{java.net.URI(it.url).host}.distinct().joinToString()}", "Download ${entry.manifest.name}? ${bytes(entry.manifest.totalBytes)}. License: ${entry.manifest.license?.id ?: "—"}. Sources: ${entry.manifest.sources.map{java.net.URI(it.url).host}.distinct().joinToString()}") to {
                            try {
                                enqueue(repo.plan(entry))
                            } catch (e: Exception) {
                                message = errorText(e, english)
                            }
                        }
                    }, onImport = { entry ->
                        importEntry = entry
                        importUris = emptyList()
                        importIndex = 0
                        zipRoot = ""
                        pickImport = true
                    })
                } else {
                    screenState.SaveableStateProvider(tab) {
                        when (tab) {
                            0 -> {
                                CatalogBrowser(repo, state, onSelect = { selected = it }, onDownload = { enqueue(it) }, onSources = { tab = 4 })
                            }

                            1 -> {
                                Installed(state, onSelect = { selected = it }, onImport = { manifestPicker.launch(arrayOf("application/json", "application/octet-stream", "text/plain")) }, onVerify = { model ->
                                    work {
                                        val integrity = repo.store.verify(model.manifest.key)
                                        require(integrity == Integrity.Valid) { "HASH_MISMATCH" }
                                    }
                                }, onDelete = { model -> confirmation = words("Удалить запись ${model.manifest.name}? Файлы очищаются отдельно. Выданные FD/mmap не отзываются.", "Remove ${model.manifest.name}? File cleanup is separate. Issued FD/mmap remain readable.") to { work { repo.forget(model) } } })
                            }

                            2 -> {
                                Downloads(state, onPause = { work { repo.engine.pause(it.id) } }, onResume = { job ->
                                    scope.launch {
                                        try {
                                            withContext(Dispatchers.IO) { repo.engine.resume(job.id) }
                                            start()
                                        } catch (e: Exception) {
                                            message = errorText(e, english)
                                        }
                                    }
                                }, onCancel = { work { repo.engine.cancel(it.id) } }, onPrune = { work { repo.engine.prune(it.id) } }, onStart = { start() })
                            }

                            3 -> {
                                Apps(state, onAccess = { client -> confirmation = words(if (client.allowed) "Отозвать новые открытия для ${client.packageName}? Старые FD/mmap сохранятся." else "Разрешить чтение всех установленных моделей ${client.packageName}?", if (client.allowed) "Revoke new opens for ${client.packageName}? Issued FD/mmap remain readable." else "Allow ${client.packageName} to read all installed models?") to { work { repo.store.setAccess(client.packageName, !client.allowed) } } })
                            }

                            4 -> {
                                Settings(repo, state, onChanged = recreate, onWork = { work(it) }, onCatalog = { catalogPicker.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }, onClean = { confirmation = words("Очистить только неиспользуемые и незащищённые blobs? Выданные в этом boot FD/mmap останутся защищены.", "Clean only unused and unprotected blobs? FD/mmap issued in this boot remain protected.") to { work { repo.store.collectUnused() } } })
                            }
                        }
                    }
                }
            }
        }
        confirmation?.let { (text, action) ->
            DomDialog(onDismissRequest = { confirmation = null }, title = { Text(tr("Подтверждение", "Confirm")) }, text = { Text(text, Modifier.verticalScroll(rememberScrollState())) }, confirmButton = {
                TextButton(onClick = {
                    confirmation = null
                    action()
                }) { Text(tr("Подтвердить", "Confirm")) }
            }, dismissButton = { focus -> TextButton(onClick = { confirmation = null }, modifier = focus) { Text(tr("Отмена", "Cancel")) } })
        }
        if (pickImport) {
            DomDialog(onDismissRequest = { pickImport = false }, title = { Text(tr("Локальный импорт", "Local import")) }, text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(tr("Файлы должны совпадать с объявленными размерами и SHA-256. Для ZIP укажите корень внутри архива.", "Files must match the declared sizes and SHA-256. For ZIP, enter the archive root."))
                    OutlinedTextField(zipRoot, { zipRoot = it }, modifier = Modifier.fillMaxWidth(), label = { Text(tr("Корень ZIP (необязательно)", "ZIP root (optional)")) })
                    TextButton(onClick = {
                        pickImport = false
                        importNext = true
                    }) { Text(tr("Отдельные файлы", "Individual files")) }
                }
            }, confirmButton = {
                TextButton(onClick = {
                    pickImport = false
                    zipPicker.launch(arrayOf("application/zip", "application/octet-stream"))
                }) { Text("ZIP") }
            }, dismissButton = { focus ->
                TextButton(onClick = { pickImport = false }, modifier = focus) { Text(tr("Отмена", "Cancel")) }
            })
        }
        if (importNext && importEntry != null) {
            DomDialog(onDismissRequest = {
                importNext = false
                importEntry = null
            }, title = { Text(tr("Выбор файла", "Choose file")) }, text = { Text(importEntry!!.manifest.files[importIndex].path) }, confirmButton = {
                TextButton(onClick = {
                    importNext = false
                    rawPicker.launch(arrayOf("*/*"))
                }) { Text(tr("Выбрать", "Choose")) }
            }, dismissButton = { focus ->
                TextButton(onClick = {
                    importNext = false
                    importEntry = null
                }, modifier = focus) { Text(tr("Отмена", "Cancel")) }
            })
        }
    }
}

fun bytes(value: Long): String =
    when {
        value >= 1024L * 1024 * 1024 -> "%.2f GiB".format(Locale.ROOT, value / (1024.0 * 1024 * 1024))
        value >= 1024 * 1024 -> "%.1f MiB".format(Locale.ROOT, value / (1024.0 * 1024))
        value >= 1024 -> "%.1f KiB".format(Locale.ROOT, value / 1024.0)
        else -> "$value B"
    }

fun errorText(
    e: Exception,
    en: Boolean,
): String {
    val code =
        when (e) {
            is CoreException -> e.code.name
            is DownloadException -> e.code.name
            is SdkException -> e.code
            else -> e.message.orEmpty()
        }
    return when {
        code.contains("BUSY") -> if (en) "Storage is busy. Release active leases if the model is in use, then retry." else "Хранилище занято. Если модель используется, освободите leases и повторите."
        code.contains("SPACE") -> if (en) "Not enough storage space." else "Недостаточно места в хранилище."
        code.contains("HASH") || code.contains("SIZE") -> if (en) "Integrity check failed. The published model was not replaced." else "Проверка целостности не пройдена. Установленная модель не заменена."
        code.contains("AUTH") -> if (en) "Authorization required. Check the credential and its origin." else "Нужна авторизация. Проверьте credential и его домен."
        code.contains("NETWORK") || code.contains("HTTP") -> if (en) "Network request failed. Check the source and retry." else "Ошибка сети. Проверьте источник и повторите."
        code.contains("ROLLBACK") || code.contains("CONFLICT") -> if (en) "Catalog sequence is stale or reused. Last good catalog retained." else "Sequence каталога устарел или повторён. Сохранён последний корректный каталог."
        code.contains("TRUST") || code.contains("NAMESPACE") || code.contains("SIGNATURE") -> if (en) "Catalog trust check failed. Check publisher and signature." else "Не пройдена проверка доверия каталогу. Проверьте издателя и подпись."
        code.contains("ZIP") || code.contains("ARCHIVE") -> if (en) "Unsupported or unsafe archive. Only declared ZIP files are accepted." else "Неподдерживаемый или небезопасный архив. Разрешены только объявленные файлы ZIP."
        else -> if (en) "Operation failed. Check the selected file, metadata and access permission." else "Операция не выполнена. Проверьте выбранный файл, метаданные и доступ."
    }
}

@Composable fun Catalog(
    repo: OwnerRepository,
    state: OwnerSnapshot,
    onSelect: (CatalogEntry) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf("") }
    var language by rememberSaveable { mutableStateOf("") }
    var format by rememberSaveable { mutableStateOf("") }
    val entries by produceState(state.catalog, query, category, language, format, state.catalog) {
        value =
            try {
                withContext(Dispatchers.IO) { repo.query(ModelQuery(query, category.takeIf(String::isNotBlank), language.takeIf(String::isNotBlank), format = format.takeIf(String::isNotBlank))) }
            } catch (_: CoreException) {
                emptyList()
            }
    }
    var showFilters by rememberSaveable { mutableStateOf(false) }
    DomList {
        item {
            OutlinedTextField(
                query,
                { query = it },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(tr("Поиск моделей", "Search models")) },
            )
        }
        item {
            Actions {
                (listOf("" to tr("Все", "All")) + ManifestValidation.categories.map { it to it.uppercase() }).forEach { (key, label) ->
                    DomFilter(label, category == key) { category = key }
                }
            }
        }
        item {
            val applied = listOf(language, format).filter(String::isNotBlank).joinToString(" · ")
            TextButton(onClick = { showFilters = !showFilters }) {
                Text(tr("Язык и формат", "Language and format") + if (applied.isEmpty()) "" else " · $applied")
            }
            if (showFilters) {
                Actions {
                    val all = "" to tr("Все", "All")
                    Choice(
                        tr("Язык", "Language"),
                        listOf(all) +
                            state.catalog
                                .flatMap { it.manifest.languages }
                                .distinct()
                                .sorted()
                                .map { it to it },
                        language,
                        { language = it },
                    )
                    Choice(
                        tr("Формат", "Format"),
                        listOf(all) +
                            state.catalog
                                .map { it.manifest.format }
                                .distinct()
                                .map { it to it },
                        format,
                        { format = it },
                    )
                }
            }
        }
        if (entries.isEmpty()) item { Empty("Ничего не найдено. Измените фильтры или импортируйте каталог в настройках.", "No results. Change filters or import a catalog in Settings.") }
        items(entries, key = { it.manifest.key.toString() }) { entry ->
            val m = entry.manifest
            val installed = state.installed.any { it.manifest.key == m.key }
            val job = state.jobs.lastOrNull { it.key == m.key && it.status !in setOf(DownloadStatus.SUCCEEDED, DownloadStatus.CANCELLED) }
            ModelRow(m.name, onClick = { onSelect(entry) }) {
                if (installed) StateText(tr("Установлена", "Installed")) else job?.let { StateText(status(it.status)) }
                Text(m.description, maxLines = 2)
                Meta("${m.category.uppercase()} · ${m.languages.joinToString()} · ${if (m.files.isEmpty()) tr("Размер неизвестен","Size unknown") else bytes(m.totalBytes)} · ${m.format} · ${m.quantization}")
            }
        }
    }
}

@Composable fun Details(
    entry: CatalogEntry,
    state: OwnerSnapshot,
    onSelect: (CatalogEntry) -> Unit,
    onDownload: (CatalogEntry) -> Unit,
    onImport: (CatalogEntry) -> Unit,
) {
    val m = entry.manifest
    val versions = state.catalog.filter { it.manifest.key.publisher == m.key.publisher && it.manifest.key.modelId == m.key.modelId }
    DomList {
        item {
            Section(m.name) {
                Text(m.description)
                Meta("${m.category.uppercase()} · ${m.languages.joinToString()} · ${if (m.files.isEmpty()) tr("Размер неизвестен", "Size unknown") else bytes(m.totalBytes)}")
                Meta("${m.format} · ${m.quantization}")
                Meta("${entry.origin.id} · ${if (entry.origin.trust == SourceTrust.USER) tr("Пользовательский каталог", "User catalog") else tr("Встроенный каталог", "Bundled catalog")}")
                if (versions.size > 1) {
                    Choice(tr("Версия / квантизация", "Version / quantization"), versions.map { it.manifest.key.toString() to "${it.manifest.key.version.take(16)} / ${it.manifest.quantization}" }, m.key.toString(), { id -> versions.find { it.manifest.key.toString() == id }?.let(onSelect) })
                } else {
                    Meta(tr("Версия", "Version") + " · ${m.key.version}")
                }
                if (m.revision != m.key.version) Meta(tr("Ревизия", "Revision") + " · ${m.revision}")
                if (state.installed.any { it.manifest.key == m.key }) StateText(tr("Эта версия установлена", "This version is installed"))
                if (m.availability == Availability.INSTALLABLE) {
                    Actions {
                        PrimaryAction(onClick = { onDownload(entry) }) { Text(tr("Скачать", "Download")) }
                        SecondaryAction(onClick = { onImport(entry) }) { Text(tr("Импорт файлов / ZIP", "Import files / ZIP")) }
                    }
                } else {
                    StateText(tr("Доступны метаданные модели", "Model metadata available"))
                }
            }
        }
        item {
            Section(tr("Лицензия", "License")) {
                Text(m.license?.id ?: tr("Неизвестна", "Unknown"))
                m.license?.url?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
        item {
            Section(tr("Совместимость", "Compatibility")) {
                Text(tr("Загрузка runtime и выбор активной модели выполняются потребителем. Перечень требований не гарантирует runtime load.", "Runtime loading and active model selection belong to the consumer. Requirements do not guarantee runtime load."))
                if (m.runtimes.isEmpty()) Meta(tr("Совместимость неизвестна", "Compatibility unknown"))
                m.runtimes.forEach { req ->
                    Meta("${req.runtimeId} ${req.versions.joinToString()} · ${req.adapterId} · ${req.modes.joinToString()}")
                    Meta(req.evidence)
                }
            }
        }
        item { Section(tr("Файлы", "Files")) { m.files.forEach { Meta("${it.path} · ${bytes(it.size)}\nSHA-256 ${it.sha256}") } } }
    }
}

@Composable fun Installed(
    state: OwnerSnapshot,
    onSelect: (CatalogEntry) -> Unit,
    onImport: () -> Unit,
    onVerify: (InstalledModel) -> Unit,
    onDelete: (InstalledModel) -> Unit,
) {
    DomList {
        item {
            Section(tr("Хранилище", "Storage")) {
                Text("CAS ${bytes(state.usage.uniqueBytes + state.usage.orphanBytes)} · ${tr("ссылки","references")} ${bytes(state.usage.referencedBytes)}")
                Meta("${tr("Без ссылок","Unreferenced")} ${bytes(state.usage.orphanBytes)} · staging ${bytes(state.usage.stagingBytes)}")
                SecondaryAction(onClick = onImport) { Text(tr("Импорт манифеста", "Import manifest")) }
            }
        }
        if (state.installed.isEmpty()) item { Empty("Установленных моделей нет. Выберите модель в каталоге или импортируйте manifest и файлы.", "No installed models. Select a catalog model or import a manifest and files.") }
        items(state.installed.asReversed(), key = { it.manifestSha256 }) { installed ->
            val m = installed.manifest
            ModelRow(m.name) {
                Meta("${m.key.version.take(16)} · ${m.quantization} · ${bytes(m.totalBytes)}")
                val clients = state.clients.filter { installed.manifestSha256 in it.snapshots }
                if (clients.isNotEmpty()) {
                    Meta(tr("Ссылки клиентов: ", "Client references: ") + clients.map { it.packageName }.distinct().joinToString())
                }
                Actions {
                    TextButton(onClick = { onVerify(installed) }) { Text(tr("Целостность", "Verify")) }
                    TextButton(onClick = { onDelete(installed) }) { Text(tr("Удалить", "Remove")) }
                }
                val update = state.catalog.filter { it.manifest.key.publisher == m.key.publisher && it.manifest.key.modelId == m.key.modelId && it.manifest.versionOrder > m.versionOrder }.maxByOrNull { it.manifest.versionOrder }
                TextButton(onClick = { onSelect(update ?: CatalogEntry(m, installed.origin)) }) { Text(if (update != null) tr("Доступно обновление", "Update available") else tr("Версии и сведения", "Versions and details")) }
            }
        }
    }
}

@Composable fun Downloads(
    state: OwnerSnapshot,
    onPause: (DownloadSnapshot) -> Unit,
    onResume: (DownloadSnapshot) -> Unit,
    onCancel: (DownloadSnapshot) -> Unit,
    onPrune: (DownloadSnapshot) -> Unit,
    onStart: () -> Unit,
) {
    DomList {
        item { SecondaryAction(onClick = onStart) { Text(tr("Запустить очередь", "Start queue")) } }
        if (state.jobs.isEmpty()) item { Empty("Очередь пуста. Добавьте модель из каталога или импортируйте файлы.", "Queue is empty. Add a catalog model or import files.") }
        items(state.jobs.asReversed(), key = { it.id }) { job ->
            ModelRow(job.name) {
                StateText(status(job.status), error = job.status == DownloadStatus.FAILED)
                DownloadProgress(job)
                job.error?.let { StateText(errorText(DownloadException(it), LocalEnglish.current), error = true) }
                Actions {
                    when (job.status) {
                        DownloadStatus.SUCCEEDED, DownloadStatus.CANCELLED -> TextButton(onClick = { onPrune(job) }) { Text(tr("Убрать из списка", "Dismiss")) }
                        DownloadStatus.PAUSED, DownloadStatus.FAILED -> TextButton(onClick = { onResume(job) }) { Text(if (job.status == DownloadStatus.FAILED) tr("Повторить", "Retry") else tr("Продолжить", "Resume")) }
                        else -> TextButton(onClick = { onPause(job) }) { Text(tr("Пауза", "Pause")) }
                    }
                    if (job.status !in setOf(DownloadStatus.SUCCEEDED, DownloadStatus.CANCELLED)) TextButton(onClick = { onCancel(job) }) { Text(tr("Отменить", "Cancel")) }
                }
            }
        }
    }
}

@Composable
private fun DownloadProgress(job: DownloadSnapshot) {
    val total = job.totalBytes
    if (total > 0) {
        LinearProgressIndicator(
            progress = { (job.downloadedBytes.toFloat() / total).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
        )
        Meta("${bytes(job.downloadedBytes)} / ${bytes(total)}")
    } else {
        if (job.status == DownloadStatus.RUNNING) LinearProgressIndicator(Modifier.fillMaxWidth())
        Meta("${bytes(job.downloadedBytes)} · ${tr("Объём неизвестен", "Size unknown")}")
    }
    if (job.speedBytesPerSecond > 0) {
        val speed = "${bytes(job.speedBytesPerSecond)}/s"
        Meta(job.etaSeconds?.let { "$speed · ETA ${it}s" } ?: speed)
    }
}

@Composable fun status(value: DownloadStatus): String =
    org.dom.iimodeli.sdk.DownloadLabels
        .status(value, LocalEnglish.current)

@Composable fun Apps(
    state: OwnerSnapshot,
    onAccess: (org.dom.iimodeli.provider.OwnerClient) -> Unit,
) {
    DomList {
        item { Section(tr("Доступ к моделям", "Model access")) { Text(tr("Здесь только потребители, запросившие подключение. Разрешение действует на чтение; скачивание требует отдельного согласия. Отзыв не закрывает выданные FD/mmap.", "Only consumers that requested access appear here. Read permission does not approve downloads. Revocation does not close issued FD/mmap.")) } }
        if (state.clients.isEmpty()) item { Empty("Подключённых приложений нет. Потребитель должен запросить доступ через SDK.", "No connected apps. A consumer must request access through the SDK.") }
        items(state.clients, key = { it.registrationId }) { client ->
            ModelRow(client.packageName) {
                StateText(if (client.allowed) tr("Чтение разрешено", "Reading allowed") else tr("Чтение закрыто", "Reading blocked"))
                Meta("UID ${client.uid} · leases ${client.leases}")
                Meta("SHA-256 ${client.certificates}")
                if (client.snapshots.isNotEmpty()) {
                    Meta(
                        tr("Ссылки на модели: ", "Model references: ") +
                            client.snapshots
                                .joinToString { hash ->
                                    state.installed
                                        .find { it.manifestSha256 == hash }
                                        ?.manifest
                                        ?.name ?: hash.take(12)
                                },
                    )
                }
                SecondaryAction(onClick = { onAccess(client) }) { Text(if (client.allowed) tr("Отозвать разрешение", "Revoke access") else tr("Разрешить чтение", "Allow reading")) }
            }
        }
    }
}
