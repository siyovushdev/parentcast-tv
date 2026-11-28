# IPTV — этап 1: модель, хранилище, seed-каталог

Дата: 2026-11-08. Ветка: `feat/iptv-herdr-20261108` (worktree `/workspace/parentcast-iptv`).
База: `94e85325be02f518ed476109e463abb073a458fb` = origin/main (подтверждено координатором
через GitHub tool; `git ls-remote origin main` здесь выполнялся и завершился FAIL из-за
отсутствия credentials; авторизация не менялась, секреты не печатались).
Задание: `tasks/IPTV_HERDR.md` (новое разрешение владельца, приоритет над прежними запретами IPTV).

**Статус: этап 1 ЗАКРЫТ.** Независимое ревью Business — **APPROVE** standalone model/store/seed
по предоставленным снимкам файлов (read-only shell ревьюера недоступен; вердикт и сверка SHA
переданы координатором), все 4 замечания P1/P2 закрыты. Финальный прогон `./gradlew --no-daemon
--console=plain testDebugUnitTest assembleDebug lintDebug` — **PASS 1m7s**, 475 tests (включая
51 IPTV), 0 failures/errors/skipped; lint 0 errors, 51 warnings
(`/tmp/parentcast-iptv-toolchain/stage1-final-revoke-checks.log`). SHA всех 11 файлов совпадает
с manifest финального ревью `/tmp/parentcast-iptv-toolchain/stage1-final-review-hashes.json`.
APK: `app/build/outputs/apk/debug/app-debug.apk`, SHA-256
`3efe3d736d5caf6561abb8bdc69c3be76f578b82a083ffdc29cda058ed87db9f` (сборка ≠ доказательство
воспроизведения). H728 — NOT_RUN. Публикация: локальный commit по итогам ревью; без
push/merge/release (CLI auth отсутствует). Этап 2 не начат — ожидает конкретного задания.

## Что реализовано

Отдельный изолированный пакет `dev.siyovush.parentcast.tv.iptv`; существующие файлы,
зависимости, playback, queue, PIN/tokens не изменялись.

- Модель канала = пара `id + feedId` (channel+feed по IPTV-org). Происхождение
  (`IPTV_ORG / OFFICIAL / MANUAL`), язык (редактируется родителем — кейс Spacetoon с
  аудиодорожкой `LANGUAGE="eng"`), реклама (`AD_FREE_CLAIMED / ADS_PRESENT / UNKNOWN`),
  статус потока (`UNCHECKED / AVAILABLE / UNAVAILABLE`) с обязательным evidence у записанной
  проверки, избранное, заметки, ручной порядок.
- Одобрение — на конкретный поток; канал виден ребёнку только при наличии одобренного потока.
  По умолчанию ноль разрешённых каналов и потоков.
- Валидация URL: только HTTPS, путь `.m3u8` (HLS), без userInfo/фрагмента/
  нестандартного порта, длина ≤ 2048. Это только структурная проверка: она НЕ проверяет
  отсутствие DRM, доступность или содержимое потока. DNS/redirect/SSRF/сегменты/ключи —
  в transport-этапе.
- Хранилище: JSON version=1, temp+fsync+atomic move, отдельный файл от video queue/PIN/tokens.
  Отсутствующие опциональные поля → безопасные дефолты (`approved=false`); повреждённый JSON,
  неподдерживаемые версии, http-URL потока и неверный тип поля `streams` (объект/строка вместо
  массива) отклоняются без изменения файла.
- Seed: 6 кандидатов из утверждённого отчёта, реальные записи channel+feed из streams.json:
  RadostMoya.ru/SD, SmileTV.ru/SD, Carousel.ru/SD (smotrim.ru, «Медиавитрина»), PBSKids.us/SD,
  SpacetoonArabic.ae/SD, MBC3USA.us/SD. Все UNCHECKED, approved=false, без baked health.
  CBeebies UK (HTTP 403 в отчёте) и Majid/Baraem/Jeem (нет потоков) не включены.

## Замечания независимого ревью Business — 4, все устранены (цикл 1)

1. **P1: устаревшее одобрение после смены URL.** `approveStream(key,id)` мог одобрить заменивший
   поток B вместо просмотренного родителем A. Исправлено: `approveStream(key, streamId, expectedUrl)`
   одобряет только при точном совпадении id и текущего URL, иначе no-op; идентичность потока —
   `(id,url)`; последующий API обязан передавать reviewed URL. Регрессионные тесты:
   `approvalWithStaleUrlIsRejected`, `approvalAfterUrlUpdateDoesNotApproveTheReplacement`.
2. **P2: потеря одобренных источников при обновлении.** `mergeUpdated` заменял streams целиком.
   Исправлено: одобренные потоки, исчезнувшие из внешнего обновления, сохраняются после incoming
   со своим approval/check; при возврате дубликата нет; смена URL не переносит и не разрушает
   старое одобрение; неодобренные исчезнувшие удаляются; лимит потоков/канал 10→20. Тесты:
   `approvedStreamSurvivesTemporaryDisappearanceAndReturn`,
   `sameIdWithDifferentUrlsCoexistsWithoutSharingApproval`,
   `unapprovedStreamIsDroppedWhenMissingFromUpdate`, `repeatedMergeOfSameUpdateIsIdempotent`,
   `mergeBeyondStreamLimitIsRejectedInsteadOfTruncating`, `channelStreamLimitIsEnforced`.
3. **P2: неверный тип `streams` принимался за пустой список.** `optJSONArray()?.let{}.orEmpty()`
   превращал `streams={}` или строку в пустой список, и последующая запись могла закрепить потерю.
   Исправлено: `readStreams` различает отсутствующее/null поле (совместимость, пустой список) и
   присутствующее поле неверного типа (JSONException, файл не меняется). Тесты:
   `wrongTypedStreamsFieldIsRejected`, `missingOrNullStreamsFieldDefaultsToEmpty`,
   `wrongTypedStreamsAreRejectedWithoutTouchingFile`.
4. **P2 (новая регрессия после исправления 1): отзыв одобрения по id затрагивал все URL.**
   `revokeStream(key,id)` снимал одобрение со всех потоков с одинаковым id — побочный эффект
   введённой пары `(id,url)`: каналы могут хранить одобренный A и заменивший B с одним id.
   Исправлено: `revokeStream(key, streamId, expectedUrl)` изменяет только точный поток;
   неизвестный URL ничего не меняет; ставший ненужным private `updateStream` удалён.
   Тесты: `revokeStreamAffectsOnlyTheExactUrl` (A и B одного id оба approved → отзыв A
   сохраняет B; неизвестный URL — без изменений), обновлены вызовы в
   `revokeStreamHidesChannelAgain`, `sameIdWithDifferentUrlsCoexistsWithoutSharingApproval`,
   `AtomicIptvCatalogStoreTest`.

Дополнительно по запросу: контролируемый отказ записи до замены (`failedWriteKeepsPreviousFile`,
read-only директория → IOException, прежний файл и отсутствие temp-файлов сохранены), round-trip
нескольких channels/feeds/streams с разными approval/языком/порядком
(`multipleChannelsFeedsAndStreamsRoundTrip`), безусловный seed-тест
`seedStreamsAreUncheckedWithoutBakedHealthClaims`. fsync directory после rename — UNKNOWN,
архитектуру хранения сознательно не расширяли.

## Файлы

Main (`app/src/main/java/dev/siyovush/parentcast/tv/iptv/`):
`IptvModels.kt`, `IptvStreamUrl.kt`, `IptvCatalogCodec.kt`, `AtomicIptvCatalogStore.kt`,
`IptvSeedCatalog.kt`.
Tests (`app/src/test/java/dev/siyovush/parentcast/tv/iptv/`):
`IptvCatalogTest.kt` (24), `IptvCatalogCodecTest.kt` (11), `AtomicIptvCatalogStoreTest.kt` (6),
`IptvStreamUrlTest.kt` (4), `IptvSeedCatalogTest.kt` (6) — всего 51.
Этот отчёт: `docs/reports/IPTV-stage-1.md`.

## Проверки и их точные границы

- Привязка worktree: исправлены `.git` и backlink `gitdir` (commondir `../..` уже был верным);
  `git status`, `git worktree list` — PASS. Основной working tree не изменён.
- `git ls-remote origin main` — FAIL (нет credentials); база вместо этого подтверждена
  координатором через GitHub tool: SHA совпадает с HEAD worktree.
- `curl https://iptv-org.github.io/api/streams.json` + фильтр python3 — PASS (18 637 записей).
- `curl` 6 seed-URL, Ubuntu 2026-11-08 ~11:34 UTC — все HTTP 200, валидный `#EXTM3U`
  (только manifest; варианты H.264/AAC; у Карусели live `EXT-X-MEDIA-SEQUENCE`; у Spacetoon
  аудио `LANGUAGE="eng"`). Граница: это НЕ воспроизведение, НЕ проверка DRM/прав/региональности,
  НЕ доступность из домашней сети H728; evidence зафиксирован здесь, не в seed.
- `./gradlew --no-daemon --console=plain testDebugUnitTest assembleDebug lintDebug`
  (первый прогон координатора, `/tmp/parentcast-iptv-toolchain/gradle-checks.log`) —
  BUILD SUCCESSFUL 4m19s; XML: 439 tests, 0 failures/errors/skipped. Граница: в тот снимок из
  IPTV вошёл только `IptvCatalogTest`=15 (11:36:18), до исправлений ревью.
- Прогон на ревизии с 50 IPTV-тестами (`/tmp/parentcast-iptv-toolchain/stage1-final-checks.log`,
  57s) — FAIL: `IptvCatalogTest.kt:278:9 Unresolved reference assertThrows`; исправлен import.
- Прогон после исправления import (`/tmp/parentcast-iptv-toolchain/stage1-verified-checks.log`,
  53s) — PASS: 474 tests (50 IPTV), 0 failures/errors/skipped; lint 0 errors, 51 warnings.
- Финальный прогон после замечания 4 (`stage1-final-revoke-checks.log`, 1m7s) — **PASS**:
  475 tests (51 IPTV), 0 failures/errors/skipped; lint 0 errors, 51 warnings; SHA 11 файлов
  совпадает с manifest финального ревью.
- H728/ADB — NOT_RUN (запрещено заданием).

## Остаточные риски

- `approveStream` при несовпадении URL — молчаливый no-op: API этапа 3 обязан передавать
  reviewed URL и перечитывать состояние для показа отказа (KDoc).
- При incoming+retained > 20 потоков `mergeUpdated` отклоняет обновление исключением: старый
  каталог сохранён, обновление не применится; наблюдать на реальных каталогах этапа 4.
- `failedWriteKeepsPreviousFile` использует read-only директорию: неприменим при запуске
  тестов от root (запись не блокируется) — при такой среде пересмотреть способ инъекции отказа.
- fsync directory после rename не реализован (UNKNOWN, отложено решением координатора).
- Доступность потоков и права стороннего воспроизведения не подтверждены; реклама внутри эфира
  разрешена владельцем и помечается честно, пропуск рекламы не обещается.

## Технические вопросы для будущего исправления (прямое поручение владельца)

Зафиксировано отдельно, без изменения Docker/конфигов сейчас:

1. **bwrap read-only sandbox не запускает shell** — из-за этого независимый ревьюер работал
   только по предоставленным снимкам файлов, без собственного read-only доступа к репозиторию.
2. **Среда сборки временная и неустойчивая к очистке:** JDK 17, SDK 35 / Build Tools 34+35,
   Gradle 8.9, Node 22 размещены в `/tmp/parentcast-iptv-toolchain` (JAVA_HOME, ANDROID_HOME /
   ANDROID_SDK_ROOT, GRADLE_USER_HOME, node/bin). Очистка `/tmp` удалит toolchain; нужно
   долговременное размещение и фиксация процедуры восстановления.
3. **Переносимость worktree между хостом и Docker не решена:** `.git` и backlink `gitdir`
   исправлены на абсолютные контейнерные пути (`/workspace/parentcast-tv/.git/worktrees/...`
   ↔ `/workspace/parentcast-iptv/.git`). При других путях монтирования на хосте привязку
   придётся править повторно; относительная или документированная схема не выбрана.

## Следующие задачи (этапы 2–5, по tasks/IPTV_HERDR.md; только после задания координатора)

- **Этап 2 — нативное воспроизведение:** Media3 1.5.1 + media3-exoplayer-hls той же версии,
  без второго плеера/службы; live на текущей точке вещания; STOP/смена канала/отмена retry/
  пауза в live-окне; возврат к прежней видеопрограмме с позицией; старые конвейеры YouTube/VK
  не менять без необходимости.
- **Этап 3 — UI и безопасность родителя:** «Телевидение» в существующем веб-пульте, «Мои каналы»
  с D-pad в детском UI, поиск/сортировка/избранное/заметки, проверка доступности отдельно от
  воспроизведения; сохранение PIN/tokens; неразрешённые каналы у детей не появляются.
- **Этап 4 — каталоги/импорт:** IPTV-org (channel+feed, отдельные logo/feed/metadata), выбранные
  сведения Nexus, ручной HTTPS URL, M3U предпросмотр; защита от SSRF и вредных URL в сегментах/
  редиректах/ключах, лимиты; сохранение предыдущего рабочего каталога; явное одобрение после
  каждого обновления.
- **Этап 5 — EPG и резервы:** EPG только после проверки реального источника, иначе честное
  «программа недоступна»; резервы — только явно одобренные родителем; DASH/FAST/YouTube Live/
  свой сервер — отдельное обоснование и согласование.

Аппаратная приёмка H728 — отдельное разрешение владельца; без ADB-install, merge, release,
reboot и системных изменений.
