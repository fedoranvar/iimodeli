package org.dom.iimodeli.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.dom.design.tokens.DomTokens.Space
import org.dom.iimodeli.core.*

@Composable fun CatalogBrowser(
    repo: OwnerRepository,
    state: OwnerSnapshot,
    onSelect: (CatalogEntry) -> Unit,
    onDownload: (DownloadPlan) -> Unit,
    onSources: () -> Unit,
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Column {
        DomTabs(tab, listOf(tr("Рекомендованные", "Recommended"), tr("Интернет", "Internet"), tr("Источники", "Sources")), { tab = it })
        when (tab) {
            0 -> Catalog(repo, state, onSelect)
            1 -> InternetCatalog(repo, onDownload)
            2 -> DiscoverySources(repo, onSources)
        }
    }
}

@Composable private fun DiscoverySources(
    repo: OwnerRepository,
    onSources: () -> Unit,
) {
    var endpoint by remember { mutableStateOf(repo.prefs.getString("discovery-endpoint", "https://huggingface.co")!!) }
    var message by remember { mutableStateOf("") }
    DomList {
        item {
            Section("Hugging Face Hub") {
                Text(tr("Публичные модели доступны без токена. Поиск и README кешируются на устройстве. GitHub, ModelScope и другие провайдеры пока не подключены.", "Public models need no token. Search and README are cached locally. GitHub, ModelScope and other providers are not connected yet."))
                OutlinedTextField(endpoint, { endpoint = it }, label = { Text(tr("HTTPS адрес Hub / зеркала", "HTTPS Hub / mirror endpoint")) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                PrimaryAction(onClick = {
                    message =
                        try {
                            repo.discoveryEndpoint(endpoint.trim())
                            "OK"
                        } catch (_: Exception) {
                            "HTTPS_ORIGIN_REQUIRED"
                        }
                }) { Text(tr("Применить источник", "Apply source")) }
                TextButton(onClick = { endpoint = "https://huggingface.co" }) { Text(tr("Официальный Hub", "Official Hub")) }
                if (message.isNotEmpty()) {
                    StateText(
                        if (message == "OK") tr("Источник сохранён", "Source saved") else tr("Укажите HTTPS-адрес источника без пути", "Enter an HTTPS origin without a path"),
                        error = message != "OK",
                    )
                }
                Meta(tr("Зеркало получает поисковые запросы. Токен привязан к точному origin и не переносится на другое зеркало. Уже созданные загрузки сохраняют свой источник и commit.", "A mirror receives search queries. Tokens are scoped to an exact origin and never carried to another mirror. Existing downloads retain their source and commit."))
            }
        }
        item {
            Section(tr("Каталоги и токены", "Catalogs and tokens")) {
                Text(tr("Проверка подписей рекомендованных каталогов работает независимо от Discovery. Токены хранятся существующим Android Keystore vault.", "Recommended catalog signature checks are independent of Discovery. Tokens use the existing Android Keystore vault."))
                SecondaryAction(onClick = onSources) { Text(tr("Настроить каталоги и авторизацию", "Configure catalogs and authorization")) }
            }
        }
    }
}

@Composable private fun InternetCatalog(
    repo: OwnerRepository,
    onDownload: (DownloadPlan) -> Unit,
) {
    val english = LocalEnglish.current
    val scope = rememberCoroutineScope()
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    var preparing by remember { mutableStateOf(false) }
    var choices by remember { mutableStateOf<DiscoveryPackageListing?>(null) }
    var manualRequested by remember { mutableStateOf(false) }
    var selectedDescription by remember { mutableStateOf<String?>(null) }
    val inspected = remember { mutableStateMapOf<String, DiscoveryPackageListing>() }
    var text by rememberSaveable { mutableStateOf(repo.prefs.getString("discovery-query", "")!!) }
    var search by rememberSaveable { mutableStateOf("NAME") }
    var category by rememberSaveable { mutableStateOf("") }
    var language by rememberSaveable { mutableStateOf("") }
    var format by rememberSaveable { mutableStateOf("") }
    var quant by rememberSaveable { mutableStateOf("") }
    var license by rememberSaveable { mutableStateOf("") }
    var minSize by rememberSaveable { mutableStateOf("") }
    var maxSize by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf("DOWNLOADS") }
    var filters by rememberSaveable { mutableStateOf(false) }
    var cursor by remember { mutableStateOf<String?>(null) }
    var history by remember { mutableStateOf<List<String?>>(emptyList()) }
    var result by remember { mutableStateOf<DiscoveryPage<DiscoveredModel>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<DiscoveryImport?>(null) }
    var importing by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf("") }
    var importError by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var requested by remember { mutableStateOf(false) }

    fun install(
        listing: DiscoveryPackageListing,
        variant: DiscoveryPackage,
    ) {
        if (preparing) return
        preparing = true
        scope.launch {
            error = null
            try {
                val plan = withContext(Dispatchers.IO) { repo.discovery().plan(listing.repository, variant.files, listing.repository.model.category!!) }
                onDownload(plan)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = discoveryError(e, english)
            } finally {
                preparing = false
            }
        }
    }

    fun download(model: DiscoveredModel) {
        if (preparing) return
        preparing = true
        scope.launch {
            error = null
            try {
                val listing = inspected[model.repo] ?: withContext(Dispatchers.IO) { DiscoveryPackages.load(repo.discovery(), DiscoveryImport(model.repo)) }
                inspected[model.repo] = listing
                when (listing.variants.size) {
                    0 -> {
                        manualRequested = true
                        selectedDescription = model.description
                        selected = DiscoveryImport(model.repo)
                    }

                    1 -> {
                        val plan = withContext(Dispatchers.IO) { repo.discovery().plan(listing.repository, listing.variants.single().files, listing.repository.model.category!!) }
                        onDownload(plan)
                    }

                    else -> {
                        choices = listing
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = discoveryError(e, english)
            } finally {
                preparing = false
            }
        }
    }
    val listState = rememberLazyListState()
    val query = DiscoveryQuery(text.trim(), DiscoverySearch.valueOf(search), category, language.trim(), format, quant.trim(), license.trim(), minSize.toLongOrNull()?.times(1024 * 1024), maxSize.toLongOrNull()?.times(1024 * 1024), DiscoverySort.valueOf(sort))
    LaunchedEffect(query) {
        cursor = null
        history = emptyList()
    }
    LaunchedEffect(query, cursor, retry, requested) {
        if (!requested) {
            result = null
            busy = false
            error = null
            return@LaunchedEffect
        }
        if (selected != null) return@LaunchedEffect
        busy = true
        error = null
        result = null
        try {
            delay(600)
            if (listOf(minSize, maxSize).any { it.isNotBlank() && (it.toLongOrNull() == null || it.toLong() !in 0..16_777_216) }) throw DiscoveryException("INVALID_SIZE_MIB")
            repo.set("discovery-query", text)
            val page = withContext(Dispatchers.IO) { repo.discovery().search(query, cursor) }
            ensureActive()
            result = page
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = discoveryError(e, english)
        } finally {
            busy = false
        }
    }
    if (selected != null) {
        DiscoveryDetails(repo, selected!!, category, selectedDescription, manualRequested, inspected[selected!!.repo], onInspected = { inspected[it.repository.model.repo] = it }, onBack = {
            selected = null
        }, onDownload)
        return
    }
    val filterCount =
        listOf(category, language, format, quant, license, minSize, maxSize).count(String::isNotBlank) +
            listOf(search != "NAME", sort != "DOWNLOADS").count { it }
    DomList(listState) {
        item {
            Section("Hugging Face", panel = true) {
                OutlinedTextField(
                    text,
                    {
                        text = it
                        requested = it.isNotBlank()
                    },
                    label = { Text(tr("Поиск в интернете", "Search online")) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions =
                        androidx.compose.foundation.text
                            .KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
                    keyboardActions =
                        androidx.compose.foundation.text.KeyboardActions(onSearch = {
                            keyboard?.hide()
                            focus.clearFocus()
                            requested = true
                            retry++
                        }),
                )
                Actions {
                    TextButton(onClick = { filters = !filters }) { Text(tr("Фильтры", "Filters") + if (filterCount > 0) " ($filterCount)" else "") }
                    TextButton(onClick = { importing = true }) { Text(tr("Импорт URL", "Import URL")) }
                    TextButton(onClick = {
                        keyboard?.hide()
                        focus.clearFocus()
                        requested = true
                        retry++
                    }) { Text(if (text.isBlank()) tr("Популярные", "Popular") else tr("Найти", "Search")) }
                }
                if (!requested) Meta(tr("Введите запрос или нажмите кнопку поиска. Каталог загружается по одной странице; README открывается по запросу.", "Enter a query or tap Search / Popular. Results load one page at a time; README opens on request."))
                if (filters) {
                    Choice(tr("Искать по", "Search by"), listOf("NAME" to tr("Название", "Name"), "AUTHOR" to tr("Автор", "Author"), "DESCRIPTION" to tr("Описание / README", "Description / README")), search, { search = it })
                    Choice(tr("Категория", "Category"), listOf("" to tr("Все", "All")) + ManifestValidation.categories.map { it to it.uppercase() }, category, { category = it })
                    OutlinedTextField(language, { language = it }, label = { Text(tr("Код языка (ru, en…)", "Language code (ru, en…)")) }, singleLine = true)
                    Choice(tr("Формат", "Format"), listOf("" to tr("Все", "All")) + listOf("gguf", "onnx", "safetensors", "pytorch", "tflite").map { it to it }, format, { format = it })
                    OutlinedTextField(quant, { quant = it }, label = { Text(tr("Квантизация по имени файла (Q4_K_M…)", "Quantization filename marker (Q4_K_M…)")) }, singleLine = true)
                    OutlinedTextField(license, { license = it }, label = { Text(tr("Лицензия (apache-2.0…)", "License (apache-2.0…)")) }, singleLine = true)
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.step2)) {
                        OutlinedTextField(minSize, { minSize = it }, label = { Text(tr("От МиБ", "Min MiB")) }, modifier = Modifier.weight(1f), singleLine = true)
                        OutlinedTextField(maxSize, { maxSize = it }, label = { Text(tr("До МиБ", "Max MiB")) }, modifier = Modifier.weight(1f), singleLine = true)
                    }
                    Meta(tr("Размер — весь репозиторий, включая варианты. Неизвестный размер исключается при фильтре. Квантизация — метка имени файла; фильтр применяется к странице.", "Size covers the whole repository, including variants. Unknown sizes are excluded when filtering. Quantization uses filename markers and filters the current page."))

                    Choice(tr("Сортировка", "Sort"), listOf("DOWNLOADS" to tr("Загрузки", "Downloads"), "POPULARITY" to tr("Популярность ♥", "Popularity ♥"), "UPDATED" to tr("Обновление", "Updated")), sort, { sort = it })
                    if (search == "DESCRIPTION") Meta(tr("Поиск по README: фильтры и сортировка внутри страницы; API выдаёт страницы по релевантности.", "README search: filters and sorting within a page; API pages use relevance order."))
                    if (category in setOf("kws", "vad")) Meta(tr("Фильтр по тегу Hub. Не все авторы отмечают KWS/VAD.", "Hub tag filter. Not all authors tag KWS/VAD."))
                }
                if (busy || preparing) {
                    StateText(if (preparing) tr("Подготовка файлов", "Preparing files") else tr("Поиск моделей", "Searching models"))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                error?.let { StateText(it, error = true) }
                result?.let {
                    if (it.warning != null) {
                        CacheStatus(it.cached, it.fetchedAt, it.warning)
                    } else if (it.cached) {
                        Meta(tr("Сохранённые результаты", "Saved results"))
                    }
                }
            }
        }
        items(result?.items.orEmpty(), key = { it.repo }) { model ->
            ModelRow(model.repo.substringAfter('/')) {
                Text(model.description?.takeIf { it.isNotBlank() } ?: categoryDescription(model.category), maxLines = 2)
                ModelFacts(model)
                Actions {
                    PrimaryAction(enabled = !preparing, onClick = { download(model) }) { Text(tr("Скачать", "Download")) }
                    TextButton(onClick = {
                        manualRequested = false
                        selectedDescription = model.description
                        selected = DiscoveryImport(model.repo)
                    }) { Text(tr("Посмотреть", "View")) }
                }
            }
        }
        if (!busy && result?.items?.isEmpty() == true) item { Empty("На этой странице совпадений нет. Измените фильтры или перейдите дальше.", "No matches on this page. Change filters or continue.") }
        item {
            Actions {
                if (history.isNotEmpty()) {
                    TextButton(enabled = !busy, onClick = {
                        cursor = history.last()
                        history = history.dropLast(1)
                    }) { Text(tr("Предыдущая", "Previous")) }
                }
                result?.next?.let { next ->
                    PrimaryAction(enabled = !busy, onClick = {
                        history = history + listOf(cursor)
                        cursor = next
                    }) { Text(tr("Следующая страница", "Next page")) }
                }
            }
        }
    }
    choices?.let { listing ->
        VariantDialog(listing, onDismiss = { choices = null }, onChoose = {
            choices = null
            install(listing, it)
        }, onManual = {
            choices = null
            manualRequested = true
            selected = DiscoveryImport(listing.repository.model.repo)
        })
    }

    if (importing) {
        DomDialog(onDismissRequest = { importing = false }, title = { Text(tr("Импорт по ссылке", "Import URL")) }, text = {
            OutlinedTextField(importText, {
                importText = it
                importError = null
            }, label = { Text(tr("Ссылка на модель или файл", "Model or file URL")) }, placeholder = { Text("https://huggingface.co/author/model") }, modifier = Modifier.fillMaxWidth(), isError = importError != null, supportingText = importError?.let { message -> { StateText(message, error = true) } })
        }, confirmButton = {
            TextButton(onClick = {
                try {
                    selected = repo.discovery().importUrl(importText.trim())
                    manualRequested = selected!!.file != null
                    selectedDescription = null
                    importing = false
                } catch (e: Exception) {
                    importError = discoveryError(e, english)
                }
            }) { Text(tr("Открыть", "Open")) }
        }, dismissButton = { focus -> TextButton(onClick = { importing = false }, modifier = focus) { Text(tr("Отмена", "Cancel")) } })
    }
}

@Composable private fun DiscoveryDetails(
    repo: OwnerRepository,
    target: DiscoveryImport,
    initialCategory: String,
    summary: String?,
    openFiles: Boolean,
    initial: DiscoveryPackageListing?,
    onInspected: (DiscoveryPackageListing) -> Unit,
    onBack: () -> Unit,
    onDownload: (DownloadPlan) -> Unit,
) {
    androidx.activity.compose.BackHandler(onBack = onBack)
    val english = LocalEnglish.current
    val scope = rememberCoroutineScope()
    var listing by remember(target) { mutableStateOf(initial) }
    var revision by remember(target) { mutableStateOf(target.revision) }
    var chosenRevision by remember(target) { mutableStateOf(target.revision) }
    var fileSection by remember(target) { mutableStateOf(openFiles) }
    var selected by remember(target) { mutableStateOf(setOfNotNull(target.file)) }
    var category by remember(target) { mutableStateOf(initialCategory) }
    var readme by remember(target) { mutableStateOf<String?>(null) }
    var fullDescription by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var choices by remember { mutableStateOf(false) }

    fun work(action: suspend () -> Unit) {
        scope.launch {
            busy = true
            error = null
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = discoveryError(e, english)
            } finally {
                busy = false
            }
        }
    }

    fun install(variant: DiscoveryPackage) {
        work {
            val current = listing!!
            val plan = withContext(Dispatchers.IO) { repo.discovery().plan(current.repository, variant.files, current.repository.model.category!!) }
            onDownload(plan)
        }
    }
    LaunchedEffect(target, chosenRevision) {
        busy = true
        error = null
        try {
            val current = if (chosenRevision == target.revision && initial != null) initial else withContext(Dispatchers.IO) { DiscoveryPackages.load(repo.discovery(), target.copy(revision = chosenRevision)) }
            listing = current
            onInspected(current)
            current.repository.model.category
                ?.let { category = it }
            selected = setOfNotNull(target.file)
            readme = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = discoveryError(e, english)
        } finally {
            busy = false
        }
    }
    LaunchedEffect(listing?.repository?.commit) {
        val current = listing ?: return@LaunchedEffect
        try {
            readme =
                withContext(Dispatchers.IO) {
                    repo
                        .discovery()
                        .readme(target.repo, current.repository.commit)
                        .items
                        .single()
                }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Optional published description; package selection remains available.
        }
    }
    val current = listing
    val model = current?.repository?.model
    DomList {
        item {
            Section(target.repo.substringAfter('/')) {
                TextButton(onClick = onBack) { Text(tr("Назад к поиску", "Back to search")) }
                Text(model?.description ?: summary ?: readme?.let(DiscoveryDescriptions::excerpt) ?: categoryDescription(model?.category))
                if (model != null) {
                    Meta(tr("Автор: ", "Author: ") + (model.author ?: "—") + " · Hugging Face")
                    ModelFacts(model, showSize = false)
                    Meta(tr("Лицензия: ", "License: ") + (model.license ?: tr("не указана", "not specified")))
                    val variants = current.variants
                    Meta(if (variants.isEmpty()) tr("Комплект требует ручного выбора", "Package needs manual selection") else tr("Варианты: ", "Variants: ") + "${variants.size} · ${tr("от", "from")} ${bytes(variants.minOf { it.sizeBytes })}")
                    PrimaryAction(enabled = !busy, onClick = {
                        when (variants.size) {
                            0 -> fileSection = true
                            1 -> install(variants.single())
                            else -> choices = true
                        }
                    }) { Text(tr("Скачать", "Download")) }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { StateText(it, error = true) }
                current?.warning?.let { Meta(tr("Сохранённые данные: ", "Saved data: ") + it) }
            }
        }
        if (current != null) {
            if (current.variants.size > 1) {
                item {
                    Section(tr("Доступные варианты", "Available variants")) {
                        current.variants.take(5).forEach { variant -> TextButton(enabled = !busy, onClick = { install(variant) }) { Text(variantLabel(variant)) } }
                        if (current.variants.size > 5) TextButton(onClick = { choices = true }) { Text(tr("Все варианты", "All variants") + " (${current.variants.size})") }
                    }
                }
            }
            item {
                Section(tr("Описание", "Description")) {
                    TextButton(onClick = { fullDescription = !fullDescription }) { Text(tr("Полное описание", "Full description")) }
                    if (fullDescription) Text(readme ?: tr("Описание недоступно", "Description unavailable"), style = MaterialTheme.typography.bodySmall)
                }
            }
            item {
                Section(tr("Дополнительно", "Advanced")) {
                    SecondaryAction(onClick = { fileSection = !fileSection }) { Text(tr("Файлы", "Files")) }
                    if (fileSection) {
                        Meta(tr("Не удалось определить нужный комплект? Выберите все необходимые веса и дополнительные файлы вручную. Совместимость неизвестна.", "Cannot determine the required package? Select all required weights and companion files manually. Compatibility unknown."))
                        Meta("Commit: ${current.repository.commit}")
                        OutlinedTextField(revision, { revision = it }, label = { Text(tr("Ревизия", "Revision")) }, singleLine = true)
                        TextButton(enabled = !busy, onClick = {
                            if (revision != chosenRevision) {
                                listing = null
                                selected = emptySet()
                                chosenRevision = revision
                            }
                        }) { Text(tr("Открыть ревизию", "Open revision")) }
                        Choice(tr("Категория", "Category"), listOf("" to tr("Выберите", "Select")) + ManifestValidation.categories.map { it to it.uppercase() }, category, { category = it })
                        val picked = current.files.filter { it.path in selected }
                        Meta(tr("Выбрано: ", "Selected: ") + "${picked.size} · ${bytes(picked.sumOf { it.size ?: 0 })}")
                        PrimaryAction(enabled = !busy && picked.isNotEmpty() && category in ManifestValidation.categories, onClick = {
                            work {
                                val plan = withContext(Dispatchers.IO) { repo.discovery().plan(current.repository, picked, category) }
                                onDownload(plan)
                            }
                        }) { Text(tr("Скачать выбранное", "Download selected")) }
                    }
                }
            }
            if (fileSection) {
                items(current.files, key = { it.path }) { file ->
                    val available = (file.size ?: 0) > 0 && runCatching { ManifestValidation.path(file.path) }.isSuccess
                    Row(Modifier.fillMaxWidth()) {
                        Checkbox(checked = file.path in selected, enabled = available && !busy, onCheckedChange = { selected = if (it) selected + file.path else selected - file.path })
                        Column(Modifier.weight(1f).padding(vertical = Space.step2)) {
                            Text(file.path, style = MaterialTheme.typography.bodySmall)
                            Meta(file.size?.let(::bytes) ?: tr("Размер неизвестен", "Size unknown"))
                        }
                    }
                }
                current.next?.let { cursor ->
                    item {
                        TextButton(enabled = !busy, onClick = {
                            work {
                                val page = withContext(Dispatchers.IO) { repo.discovery().files(target.repo, current.repository.commit, cursor) }
                                listing = current.copy(files = (current.files + page.items).distinctBy { it.path }, next = page.next)
                            }
                        }) { Text(tr("Ещё файлы", "More files")) }
                    }
                }
            }
        }
    }
    if (choices && current != null) {
        VariantDialog(current, onDismiss = { choices = false }, onChoose = {
            choices = false
            install(it)
        }, onManual = {
            choices = false
            fileSection = true
        })
    }
}

@Composable private fun VariantDialog(
    listing: DiscoveryPackageListing,
    onDismiss: () -> Unit,
    onChoose: (DiscoveryPackage) -> Unit,
    onManual: () -> Unit,
) {
    DomDialog(onDismissRequest = onDismiss, title = { Text(tr("Выберите вариант", "Choose a variant")) }, text = {
        Column {
            Text(tr("Совместимость неизвестна", "Compatibility unknown"), style = MaterialTheme.typography.bodySmall)
            Meta(tr("Лицензия: ", "License: ") + (listing.repository.model.license ?: tr("не указана", "not specified")))
            LazyColumn(Modifier.heightIn(max = 360.dp)) { items(listing.variants, key = { it.id }) { variant -> TextButton(onClick = { onChoose(variant) }, modifier = Modifier.fillMaxWidth()) { Text(variantLabel(variant)) } } }
        }
    }, confirmButton = { TextButton(onClick = onManual) { Text(tr("Выбрать файлы вручную", "Select files manually")) } }, dismissButton = { focus -> TextButton(onClick = onDismiss, modifier = focus) { Text(tr("Отмена", "Cancel")) } })
}

private fun variantLabel(variant: DiscoveryPackage): String = "${variant.format} · ${variant.quantization ?: "—"} · ${bytes(variant.sizeBytes)}"

@Composable private fun ModelFacts(
    model: DiscoveredModel,
    showSize: Boolean = true,
) {
    val language =
        model.languages
            .take(5)
            .joinToString()
            .ifBlank { tr("Языки не указаны", "Languages not specified") }
    Meta("${model.category?.uppercase() ?: tr("Категория не указана", "Category not specified")} · $language${if (model.languages.size > 5) " …" else ""}")
    val format = model.formats.joinToString().ifBlank { tr("Формат не указан", "Format not specified") }
    val size = model.sizeBytes
    Meta(format + if (showSize && size != null) " · ${tr("репозиторий", "repository")} ${bytes(size)}" else "")
    Meta(tr("Совместимость неизвестна", "Compatibility unknown"))
}

@Composable private fun CacheStatus(
    cached: Boolean,
    fetchedAt: Long,
    warning: String?,
) {
    Meta(
        (if (cached) tr("Кеш · ", "Cache · ") else tr("Сеть · ", "Network · ")) +
            java.text.DateFormat
                .getDateTimeInstance()
                .format(java.util.Date(fetchedAt)),
    )
    warning?.let { StateText(tr("Источник недоступен. Сохранённые данные: ", "Source unavailable. Saved data: ") + it, error = true) }
}

private fun discoveryError(
    e: Exception,
    english: Boolean,
): String =
    when (e) {
        is DiscoveryException -> {
            org.dom.iimodeli.sdk.DiscoveryLabels
                .error(e, english)
        }

        is CoreException -> {
            e.code.name
        }

        else -> {
            e.message?.takeIf { it in setOf("NO_TRUSTED_SHA256", "SIZE_MISMATCH", "GIT_HASH_MISMATCH") } ?: "DISCOVERY_ERROR"
        }
    }

@Composable private fun categoryDescription(category: String?): String =
    when (category) {
        "stt" -> tr("Распознавание речи", "Speech recognition")
        "tts" -> tr("Синтез речи", "Speech synthesis")
        "llm" -> tr("Генерация текста", "Text generation")
        "vlm" -> tr("Работа с изображениями и текстом", "Image and text processing")
        "kws" -> tr("Распознавание ключевых слов", "Keyword spotting")
        "vad" -> tr("Определение голосовой активности", "Voice activity detection")
        "embeddings" -> tr("Векторные представления", "Embeddings")
        else -> tr("Описание — в карточке", "Description in model details")
    }
