# Model Core — Stage 1

Реализован самостоятельный Kotlin/JVM-модуль `core`, базовый коммит `c6f9dce`.
Android, Compose, Activity, runtime и приложения-потребители ему не нужны.
Core API внутренний; SDK/AAR публично не опубликован. Android bridge Stage 2 — STAGE2.md.

## Контракт v1

Декларативный JSON: [JSON Schema v1](../core/src/main/resources/catalog/schema-v1.json),
[встроенный каталог](../core/src/main/resources/catalog/bundled-v1.json),
[типы и валидатор](../core/src/main/kotlin/org/dom/iimodeli/core/Manifest.kt),
[парсер](../core/src/main/kotlin/org/dom/iimodeli/core/JsonCodec.kt).
`schemaVersion` обязателен, поддерживается только `1`. Неизвестные поля отвергаются;
новая несовместимая структура требует новой версии схемы. JSON: строгий UTF-8,
не более 2 МиБ, глубина 24, 100000 значений, без повторных ключей, в том числе
после декодирования Unicode escapes. Лимиты действуют и для сохранённых метаданных. JSON Schema описывает структуру
для внешних инструментов; перекрёстные ограничения, безопасность URL/путей и лимиты
JSON проверяет Kotlin как исполняемый контракт. Поле `$schema` в самом feed не требуется.

| Поле модели | Смысл |
| --- | --- |
| `key` | `publisher`, стабильный `modelId`, непрозрачный upstream `version`, `variant` |
| `name`, `description` | Отображаемые название и описание |
| `category` | `stt`, `tts`, `llm`, `vlm`, `kws`, `vad`, `embeddings` либо расширение, например `org.example.reranker` |
| `family`, `versionOrder`, `revision` | Семейство, явный порядок релизов внутри модели, неизменяемая ревизия источника |
| `languages` | Список языковых тегов; проверяется переносимая синтаксическая подгруппа BCP-47, без внешнего language registry |
| `license` | ID SPDX/LicenseRef, необязательный URL и признак необходимости принятия; `null` означает отсутствие проверенных сведений |
| `format`, `quantization` | Формат и вариант точности, без allowlist семейств Захара |
| `runtimes` | Runtime ID, точные проверенные версии, ID клиентского адаптера, режимы storage, основание совместимости |
| `resources` | Известный минимум RAM и обязательное происхождение оценки; размер файлов вычисляется отдельно |
| `sources` | Именованные HTTPS-источники, revisions, зеркала, известные size/hash объекта источника и archiveRoot |
| `files` | Логический относительный путь с вложенными каталогами, размер в bytes, SHA-256, роль и ссылки на sources |
| `availability`, `evidence` | Полный пакет либо только метаданные; основания проверенных утверждений |

Неизвестная категория сохраняется и участвует в фильтрах. Совместимость неизвестного
runtime не выводится из расширения файла. Версии не предполагаются SemVer:
`versionOrder` сортируется численно, затем стабильный ключ. Несколько variants одной
версии имеют разные ключи. Для нового содержимого нужен новый ключ/revision;
установленную запись с тем же ключом импорт не перезаписывает.

`METADATA_ONLY` допускает отсутствие лицензии, файлов и runtime; импорт запрещён.
`INSTALLABLE` требует лицензию и непустой проверяемый список файлов. Это полнота
метаданных для локального импорта, а не утверждение о наличии загрузчика или runtime.
Для многофайловых пакетов сохраняется полное отображение logical path → digest;
физическое дерево весов не материализуется из этих путей. Зависимости отдельных
пакетов, точные ABI/backend/operator constraints и подписанные сетевые feeds остаются
будущими расширениями схемы; они не выводятся из RAM estimate.

## Каталоги и совместимость

[ModelRegistry](../core/src/main/kotlin/org/dom/iimodeli/core/Catalog.kt) хранит
встроенный и пользовательские feeds в `catalogs.json`. Внешний файл передаётся
в `update(origin, bytes)`; успешная замена сразу доступна без пересборки JAR/APK.
`addBundled()` загружает включённый offline feed. Нет сетевых вызовов.

`CatalogOrigin` задаёт доверие вызывающей стороной, JSON его не определяет.
`USER` разрешён только в namespace `user.*`, `BUNDLED` — вне него. Встроенный
издатель `org.dom`; пользовательский feed не может присвоить его ID. ID источника
не может сменить доверие/издателя; один издатель не обслуживается двумя feeds.
Sequence только растёт; тот же sequence разрешён лишь для равного содержимого.
Валидируется весь feed до атомарной замены. Ошибочный ввод оставляет last-known-good.
Установленные модели не зависят от последующих изменений каталога.

Доверенная сторона должна передавать `BUNDLED` только для проверенных ею байтов;
это не криптографическое доказательство. В Stage 1 нет подписей, удалённого transport,
expiry и управления ключами. Нельзя назначать произвольному сетевому JSON доверие
`BUNDLED` по полю publisher. Подпись/anti-rollback сетевого feed — будущий этап.

Поиск по названию/описанию/ID/семейству без учёта регистра; фильтры по категории,
языку, runtime ID, лицензии, формату, семейству и издателю. Сортировки: название,
порядок версий по убыванию, сумма известных размеров по возрастанию.
Есть точный `find(key)` и `versions(publisher, modelId)`.

`ModelCompatibility.check` пересекает заявленные точные версии runtime, adapter ID
и storage mode с capability клиента. Возвращает `Eligible`, `Unknown` либо
`Incompatible` с причиной. `Eligible` означает выполнение декларативных условий;
load probe, реальная RAM и inference остаются у клиента. Фильтр runtime в каталоге
проверяет только наличие декларации, не факт установленного backend.

## Хранилище и восстановление

[StorageProvider](../core/src/main/kotlin/org/dom/iimodeli/core/Storage.kt) задаёт
`installed`, `verify`, `open`, `usage`. Есть реализация `StandaloneStorageProvider`
и контракт `SharedStorageProvider`, без ContentProvider/Binder/PFD и без fallback.
Android Shared реализован отдельно в Stage 2; ограничения и приёмка — STAGE2.md. Объект handle содержит
read-only seekable channel; логический путь никогда не трактуется как URI или
путь другого приложения. Удалённый provider должен реализовать собственную
авторизацию и lifetime согласно архитектуре.

Standalone принимает только явно переданные локальные stream factories. Не извлекает
ZIP/TAR и не исполняет содержимое файлов. Клиент передаёт ровно объявленный набор
логических файлов. Проверяются размер, SHA-256, уникальность и безопасность путей;
повторные digest с разными размерами отвергаются. Запрещены absolute/`..`/NUL,
backslash, пустые сегменты, encoded separators, case aliases, file/directory
collisions и переносимые reserved names. Нет жёсткого списка ONNX/GGUF: проверка
целостности не является проверкой безопасности графа/runtime.

```text
private-store/
  store.lock
  installed.json
  installed.json.pending       # только незавершённая публикация
  blobs/<sha256>               # CAS; Core не перезаписывает опубликованный файл
  staging/<uuid>.part
```

Алгоритм: lock → валидация → quota/free-space preflight → bounded stream/SHA-256
→ fsync файла → atomic move в CAS → fsync blobs → fsync новых метаданных → atomic
replace installed.json → fsync каталога. Старые версии сохраняются до commit новой.
Один digest занимает одну копию внутри store, даже при нескольких logical paths
или версиях. Уже существующий blob перепроверяется; повреждение не «ремонтируется»
перезаписью активного inode. Для отмены передаётся callback, проверяемый в циклах
чтения/записи и перед commit. Блокирующий чужой InputStream нельзя прервать callback;
его timeout/закрытие — ответственность вызывающей стороны.

При старте валидируются метаданные, затем удаляются только собственные regular
`staging/<uuid>.part`; незавершённый `installed.json.pending` не считается commit.
Опубликованные до сбоя orphan blobs сохраняются. Неизвестные staging entries и
symlinks приводят к ошибке; рекурсивного удаления нет. При повреждении committed
metadata возвращается `CORRUPT_METADATA`, пустой store молча не создаётся.
`verify` возвращает типизированный результат, `open` дополнительно проверяет hash.
`VERIFIED_AT_IMPORT` фиксирует прошлую проверку, не обещает вечной целостности.

`forget(key)` снимает только metadata reference. Blobs физически не удаляются;
существующий handle остаётся читаемым. GC/leases/pins и удаление весов в этот этап
не входят. Это консервативная защита файлов, а не эмуляция production Shared lease.
`usage`: referenced bytes (с повторениями), unique существующих referenced blobs,
orphan и staging bytes. Служебные JSON/lock/FS overhead в эти суммы не входят.
Отсутствующие/повреждённые файлы выявляет `verify`, не сам счётчик.

Все операции синхронные: вызывать на IO executor. Между экземплярами/процессами
локальные операции сериализует OS file lock; занятость возвращает `BUSY`.
Предполагается private directory приложения: защита от злонамеренного same-UID
процесса, одновременно меняющего дерево, невозможна через обычный Java NIO API.
Symlink ancestors проверяются до создания root; existing entries открываются с
NOFOLLOW_LINKS. Требуются локальная FS с atomic rename, locks и directory fsync;
неподдерживаемая FS даёт ошибку, не ослабленный commit.

Quota включает имеющиеся orphan blobs и все новые unique blobs; safety margin
по умолчанию 16 МиБ. Свободное место проверяется заранее, ошибки записи перехватываются.
`NO_SPACE` означает preflight/quota отказ; mid-write IOException — `STORAGE_IO`,
т.к. переносимого errno ENOSPC в Java нет. Если IO отказал после rename metadata,
commit уже мог произойти: перед повтором импорта перечитать `installed`, а не
предполагать rollback по одному факту исключения. Загрузки/resume/дисковые reservations
и архивные bombs не входят в этот stream-only API.

Ошибки: `CoreException` с `ErrorCode`; парсинг/схема/лимиты/путь/дубликаты,
trust/rollback/conflict, missing/size/hash, space/cancel/IO/corrupt/busy.
Сообщения и subject — диагностика, логика должна использовать enum.

## Начальные проверенные записи

Входы аудита: revisions, dirty paths и SHA-256 исходников
Захара/Слова. Исходники не переносились, SDK не интегрирован. Существующие host
GigaAM и ZIP entries Supertonic перепроверены потоковым SHA-256 read-only;
ни веса, ни модели других категорий не скачивались.

- GigaAM v3 CTC INT8: model 224893661 B и tokens 2007 B, HF commit
  `4fb5407ff028a69fec516cdf4c10fac9ddea7c16`, MIT из закреплённого LICENSE.
  Standalone sherpa declaration основана на адаптере/документации Захара.
  Shared только ORT C API 1.28.2, adapter `iimodeli-poc-inline-buffer` и строго
  session load из Stage 0.1, не подтверждение полноценного STT.
- Supertonic 3 RU INT8: 8 файлов, 145310775 B, архив с digest
  `82fa96f91c4ef8abaae3a14a3f4153facf88bed821d1f7331cec2700f432c427`.
  Лицензия **весов** OpenRAIL-M, не MIT sample code. URL лицензии закреплён HF
  revision, собственный license.txt имеет проверенный размер/hash.
  Runtime declaration ограничена Standalone адаптером Захара/private-TTS AAR;
  Shared не проверялся. Загрузчика release archive здесь нет.

LLM/VLM/KWS/VAD/Embeddings поддерживаются схемой и тестами; достоверных полных
пакетов для них в этом аудите не добавлено. Нет вымышленных URL/hash/license.
Неизвестные оценки RAM оставлены `null`. sherpa Shared и llama.cpp Shared
не объявляются совместимыми; матрица Stage 0.1 сохранена.

## Воспроизведение и приёмка

```sh
nix develop
just check
just gradle-check
./gradlew --no-daemon build lint
# После первоначального разрешения зависимостей:
./gradlew --offline --no-daemon build lint
```

Kotlin 2.3.20, serialization JSON 1.9.0, ktlint CLI 1.8.0, JDK21/JVM17,
Wrapper 9.3.1. [Официальная матрица Kotlin](https://kotlinlang.org/docs/whatsnew2320.html)
поддерживает Gradle до 9.3.0 включительно; 9.3.1 проверен здесь сборкой/тестами,
не выдаётся за отдельную строку upstream matrix. SHA-256 зависимостей и plugins:
[Gradle verification metadata](../gradle/verification-metadata.xml), это фиксация
первого разрешения, не независимый supply-chain аудит. Binary cache только ignored
`.local/gradle`, JDK задан pinned Nix closure из flake.lock. Сборка не читает checkout
потребителей и не требует Android SDK, runtime/AAR или модельных весов.

Unit tests покрывают схему/категории/ошибки JSON, версии/поиск/фильтры/сортировки,
compatibility, trust/rollback/last-good, CAS/read-only handles, размеры/hash,
quota/free-space, отмену/IO, metadata tampering, lock/symlinks и восстановление.
Прерывания моделируются pending/staging/orphan состояниями и отказом второго файла;
это host unit results, не power-cut или Android/device proof. Device PoC не повторялся.

Фактическая host-приёмка 2026-12-11: **19 tests, 0 failures/errors/skips**
(Manifest 5, Catalog 5, Storage 9). `just check`, `just gradle-check`,
`./gradlew --no-daemon build lint` и `./gradlew --offline --no-daemon build lint`
завершились успешно. Последний offline запуск использовал актуальные outputs/tests
предыдущего check; это не clean rebuild. Сверка после реализации подтвердила
неизменность consumer revisions, dirty paths и исходных source/metadata hashes.

## Discovery packages — Stage 4.2

`ModelDiscoveryProvider.configuration` — optional bounded known-JSON reader;
`DiscoveryPackages.load/resolve` возвращает pinned repository/inventory и точные
варианты file allowlists. Пользователь выбирает модель/вариант, после чего прежний
provider.plan/DownloadPlans/Download Engine выполняет строгую проверку и CAS install.
Recipe не меняет compatibility/trust и не запускает runtime. Интерфейс независим от
Compose и доступен через SDK. Рецепты, лимиты и приёмка.
