# IPTV — этап 2: нативное playback-ядро

Дата: 2026-11-08. Первоначальный task_id: `iptv-s2-9ad176a1`.
Первая итерация исправлений R1–R6: `iptv-s2f1-9d4b9654`.
Исправление R7: `iptv-s2r7-e17ffbfd`.
Worktree: `/workspace/parentcast-iptv`; ветка `feat/iptv-herdr-20261108`.
Базовый HEAD этапа 1: `8511aa5eed924df7d90ee5888b640f61f8b112e1`.

**Статус: R1–R6 независимо CLOSED. По новому R7 внесена первая узкая правка и выполнены
первичные проверки; независимое закрытие R7 ещё не заявляется.**
Этапы UI/API, каталогов/импорта, EPG и одобренных резервов в работу не входили.
Commit/push/merge/release, ADB, установка и действия на H728 не выполнялись.

## Реализовано

- Продолжен сохранённый на паузе код; принятая модель/хранилище/seed этапа 1 не переписывались.
- Подключены `media3-exoplayer-hls:1.5.1` и `media3-datasource-okhttp:1.5.1` к уже
  использовавшейся версии Media3 1.5.1. Сохранены один `Media3PlaybackPlayer`, один ExoPlayer
  и существующий `ParentCastRuntime`; новых player/service не создано.
- `LiveStreamSpec` отделён от YouTube/VK `videoId` и `ResolvedVideo`. Запуск возможен только
  при точном совпадении `(channel+feed, stream id, URL)` с действующим родительским одобрением.
  Проверка повторяется при resume и каждом retry. `IptvRuntime.reload()` уведомляет coordinator;
  отзыв или повреждение каталога останавливает текущий эфир и его retry.
- `PlaybackCoordinator`: запуск и смена канала, LIVE PLAY/PAUSE/STOP, единый generation-токен
  для защиты от stale callbacks, отмена retry при PAUSE/STOP/смене канала/отзыве/close.
  Общий `stop()`/API STOP прекращает просмотр, оставляет STOP и не запускает старое видео.
  Отдельный явный `stopLive()` возвращает подходящие PLAY/PAUSE и позицию, применяя их только
  к актуальной программе без восстановления устаревшего целого `QueueState`.
  Естественный конец эфира не продвигает видеоочередь и не запускает другой канал.
- Live стартует с текущей точки вещания без применения позиции видео. PAUSE использует тот же
  подготовленный Media3 source и не сбрасывает позицию внутри допустимого live-окна; произвольный
  video seek API для live не открывается.
- Автоматический retry только для временной сетевой ошибки или HTTP 408/429/5xx:
  экспоненциальная пауза 1–30 с, повтор точно того же одобренного URL, сброс backoff после
  реального кадра. HTTP 4xx (кроме 408/429), decoder/parser, отзыв и различимый
  `LiveHttpGuard.PolicyException` не перезапускаются. Автоматических резервов нет.
- Отдельный live-транспорт не получает YouTube session/cookies, токены пульта или видео-загрузчик.
  OkHttp не хранит cookies; Authorization/Proxy-Authorization/Cookie/Cookie2 удаляются из каждого
  исходного и перенаправленного запроса.

## Сетевая защита HLS

`LiveHttpGuard` применяется одним `DataSource.Factory` к `HlsMediaSource`, поэтому master/variant/
audio playlist, segment/init/key проходят один interceptor и DNS:

- только HTTPS на порту 443, без userInfo и fragment; нестандартные и вложенные схемы отклоняются;
- IP-literals и каждый DNS-ответ проверяются на публичность; любой приватный/смешанный ответ
  запрещает подключение; учтены loopback/private/link-local/CGNAT/multicast/reserved,
  documentation/special-use IPv4/IPv6, IPv4-mapped, NAT64 и 6to4 с вложенным IPv4;
- автоматические redirects отключены; до 4 redirects выполняются вручную с повторной проверкой
  каждого URL и удалением credentials;
- `HlsMediaSource` не использует `DefaultDataSource` или старый progressive/cookie pipeline.

Проверки используют synthetic interceptor/DNS fixtures. Они не являются доказательством доступности
реального CDN, отсутствия DRM, прав на вещание или воспроизведения на Android/H728.

## Файлы этапа

- Config: `app/build.gradle.kts`.
- Runtime: `app/src/main/java/dev/siyovush/parentcast/tv/home/ParentCastRuntime.kt`.
- Playback: `Media3PlaybackPlayer.kt`, `PlaybackCoordinator.kt`, `PlaybackModels.kt`.
- IPTV: `IptvRuntime.kt`, `LiveHttpGuard.kt`, `LiveStreamSpec.kt`.
- Новые playback/IPTV тесты: `LivePlaybackCoordinatorTest.kt` (10),
  `LiveStage2FixesTest.kt` (10), `LiveReturnGroupRegressionTest.kt` (4),
  `LiveHttpGuardTest.kt` (9), `LiveErrorClassifierTest.kt` (4),
  `IptvRuntimeTest.kt` (2) — всего 39.

## Фактические проверки

Среда: существующие JDK 17.0.21, SDK 35, Gradle Wrapper 8.9, Node 22.23.4;
система и toolchain не изменялись.

- Промежуточный `compileDebugKotlin` — **PASS**, log
  `/home/ubuntu/team/review-handoff/iptv-s2-9ad176a1-compile.log`.
- Первый targeted-запуск новых тестов — **FAIL компиляции теста**: отсутствовал `DataSpec.EMPTY`.
  Тест исправлен на реальный `DataSpec.Builder`; повтор четырёх новых классов — **PASS**, log
  `/home/ubuntu/team/review-handoff/iptv-s2-9ad176a1-targeted-tests.log`.
- Первый полный Gradle-запуск — тесты и `assembleDebug` PASS, но **lint FAIL** на двух требуемых
  `UnstableApi` opt-in в `LiveHttpGuard`. Добавлена только необходимая аннотация; повтор — PASS.
- После усиления special-use IPv6: `LiveHttpGuardTest` — **PASS**, log
  `/home/ubuntu/team/review-handoff/iptv-s2-9ad176a1-network-test.log`.
- Финальная команда на последнем коде:
  `./gradlew --no-daemon --console=plain testDebugUnitTest assembleDebug lintDebug` — **PASS**, exit 0.
  Итог: **498 tests, 0 failures/errors/skipped**, включая 23 новых stage-2 теста и все 475 тестов
  предыдущего снимка; APK собран; lint **0 errors / 54 warnings**.
  Log: `/home/ubuntu/team/review-handoff/iptv-s2-9ad176a1-gradle.log`.
- `node tools/m2_web_contract_test.mjs` — **PASS**, 3 группы synthetic web contract checks;
  log `/home/ubuntu/team/review-handoff/iptv-s2-9ad176a1-web-contract.log`.
- `node --check app/src/main/assets/web/app.js` — **PASS**, exit 0; log
  `/home/ubuntu/team/review-handoff/iptv-s2-9ad176a1-node-check.log`.
- Реальное длительное HLS-воспроизведение, сеть CDN, DRM, права/региональность — **NOT_RUN**.
- H728, ADB, установка APK, прерывание текущего просмотра — **NOT_RUN** (запрещено заданием).

## Первая итерация исправлений R1–R6 (`iptv-s2f1-9d4b9654`)

Независимый отчёт `iptv-review2-v1-9ad176a1` подтвердил 3 P1 и 3 P2. Внесены только связанные
исправления; независимое закрытие пока не заявляется.

1. **R1:** общий `stop()` теперь вызывает безусловное завершение live/video с intent STOP,
   остановкой player и отменой retry. Автозапуск прежнего видео удалён из этой ветки.
   `stopLive()` оставлен отдельным явным возвратом к видео.
2. **R2:** из `liveReturn` удалён целый старый `QueueState`. Сохраняются только queueItemId,
   позиция, intent/finished, активная группа и отображаемый контекст. Они применяются к актуальным
   items/groups/progress/favorites/childScreen/batchReceipts только если ролик и группа ещё exist;
   удалённые данные не воскрешаются. Проверены add/replay, deletePending, group metadata,
   favorite/bookmark/childScreen, выход и повторное чтение `AtomicQueueStore`.
3. **R3:** `discardLive()` сначала отменяет retry, снимает livePrepared/liveSpec/liveReturn,
   увеличивает generation и останавливает player; только затем выполняется попытка записи.
   IOException помечается storageWarning и не оставляет эфир активным. Отдельно проверены
   failing QueueStore при общем STOP, revoke и повреждённом `IptvRuntime.reload()`.
4. **R4:** `playNow` и `selectQueued` покидают live без восстановления return-context и готовят
   выбранное видео. `clearAll`, удаление текущего через programme command и stop-ветка
   `removeGroup` также сбрасывают live context; metadata-only команды не прерывают эфир.
5. **R5:** постоянные отказы URL/DNS/redirect политики используют различимый
   `LiveHttpGuard.PolicyException`. Вложение в PlaybackException даёт `OnlineRecovery.NONE`,
   `UNSUPPORTED/LIVE_URL_POLICY`; SocketTimeoutException и HTTP 408/429/5xx сохраняют retry.
6. **R6:** local-use NAT64 блокируется по всему `64:ff9b:1::/48`. Адрес
   `64:ff9b:1:1234::a00:1` отклонён в numeric check, literal HTTPS URL и GuardedDns.

Проверки этой итерации:

- Первый targeted-запуск пяти live/IPTV suites — 35 тестов, **1 FAIL**: тест ошибочно ожидал
  фиксированный queueItemId `q3` вместо случайного ID, создаваемого `addBatch`. Исправлено
  assertion на стабильные videoId, production-код по этой причине не менялся.
  Log: `/home/ubuntu/team/review-handoff/iptv-s2f1-9d4b9654-targeted.log`.
- Повтор тех же пяти suites — **35/35 PASS**, exit 0; log
  `/home/ubuntu/team/review-handoff/iptv-s2f1-9d4b9654-targeted-rerun.log`.
- `./gradlew --no-daemon --console=plain testDebugUnitTest assembleDebug lintDebug` —
  **PASS**, exit 0: **73 suites / 510 tests, 0 failures/errors/skipped**, lint
  **0 errors / 54 warnings**, APK собран. Log
  `/home/ubuntu/team/review-handoff/iptv-s2f1-9d4b9654-gradle.log`.
- `node tools/m2_web_contract_test.mjs` — **PASS**, exit 0; log
  `/home/ubuntu/team/review-handoff/iptv-s2f1-9d4b9654-web-contract.log`.
- `node --check app/src/main/assets/web/app.js` — **PASS**, exit 0; log
  `/home/ubuntu/team/review-handoff/iptv-s2f1-9d4b9654-node-check.log`.
- APK этой итерации: `app/build/outputs/apk/debug/app-debug.apk`, SHA-256
  `dba2bd8927b1db2ac573c3a58e04950f56c50ee389dd53c23195b2c8f3242720`.
- Реальные HLS/CDN/Android и H728/ADB — по-прежнему **NOT_RUN**.

## Узкое исправление R7 (`iptv-s2r7-e17ffbfd`)

R1–R6 по независимому повторному ревью **CLOSED** и не переделывались. Координатор уже
воспроизвёл R7 отдельным red-тестом; повторный red-запуск здесь не выполнялся.

В `PlaybackCoordinator.restoreLiveContext` добавлен ранний безопасный возврат только для случая,
когда исходный `activeGroupId` был непустым, но группа удалена либо больше не содержит сохранённое
видео. Теперь сохраняются актуальные items/groups/metadata/receipts и позиция ролика, но intent
остаётся STOP: нового video prepare и автоперехода в общую очередь нет. Исходный ungrouped context
(`activeGroupId=null`) и валидная исходная группа используют прежнее разрешённое поведение возврата.

Новый `LiveReturnGroupRegressionTest` содержит четыре независимых сценария:

1. исходная группа удалена целиком — STOP, q2 не запускается, позиция и актуальные данные сохранены;
2. группа осталась, но не содержит сохранённый ролик — те же безопасные гарантии;
3. исходно ungrouped возврат — прежний PLAY и законный переход к q2 сохраняются;
4. валидная исходная группа — возврат PLAY и переход только к q3 внутри группы, q2 не запускается.

Проверки:

- Targeted R7 + все прежние live/IPTV suites — **39/39 PASS**, exit 0; log
  `/home/ubuntu/team/review-handoff/iptv-s2r7-e17ffbfd-targeted.log`.
- `./gradlew --no-daemon --console=plain testDebugUnitTest assembleDebug lintDebug` —
  **PASS**, exit 0, `BUILD SUCCESSFUL in 1m 56s`: **74 suites / 514 tests,
  0 failures/errors/skipped**, lint **0 errors / 54 warnings**. Log
  `/home/ubuntu/team/review-handoff/iptv-s2r7-e17ffbfd-gradle.log`.
- `node tools/m2_web_contract_test.mjs` — **PASS**, exit 0; log
  `/home/ubuntu/team/review-handoff/iptv-s2r7-e17ffbfd-web-contract.log`.
- `node --check app/src/main/assets/web/app.js` — **PASS**, exit 0; log
  `/home/ubuntu/team/review-handoff/iptv-s2r7-e17ffbfd-node-check.log`.
- APK: `app/build/outputs/apk/debug/app-debug.apk`, SHA-256
  `1f1554077a11fbdc44a0e1fbb0197dbd0b940c9fa7afb179549ac158532c8ef4`.
- Независимое закрытие R7, реальные HLS/Android и H728/ADB — **NOT_RUN**.

## Оставшиеся риски и следующий шаг

- Нужно независимое ревью нового снимка R7; успешные тесты не заменяют APPROVE.
- Аппаратная приёмка live-window, реального retry, D-pad/UI и продолжительного воспроизведения
  остаётся отдельным разрешённым этапом; сборка этого не доказывает.
- UI/API выбора каналов пока не подключены по условию этапа 2. Каталоги/ручной URL/M3U, EPG,
  резервы, DASH/FAST/YouTube Live и «Мой детский канал» не реализовывались.
- Реклама внутри эфира допускается согласованными требованиями и не фильтруется.

Следующий шаг: **независимое ревью исправления R7**, а не переход к этапу 3.
