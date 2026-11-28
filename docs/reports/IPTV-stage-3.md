# IPTV — этап 3: UI и родительская безопасность

Дата: 2026-11-08. Первоначальный task_id: `iptv-s3-d0d28207`.
Первая итерация исправлений S3-R1–S3-R3: `iptv-s3f1-747c58e2`.
Worktree: `/workspace/parentcast-iptv`; ветка `feat/iptv-herdr-20261108`.
Базовый commit этапа 2: `fdacbfeebc5598b0c02c04a9308f756da7d161f6`.

**Статус: первое независимое ревью дало CHANGES_REQUIRED (S3-R1–S3-R3); исправления
и новые первичные проверки завершены, повторное независимое ревью ожидается.**
Это не самостоятельный APPROVE и не заявление независимого закрытия замечаний. Этап 3 не
закоммичен. Каталоги/ручной URL/M3U, EPG, резервы, DASH/FAST/YouTube Live и «Мой детский канал»
не начинались и не отображаются как рабочие кнопки.

## Фиксация принятого этапа 2

Перед работой проверены HEAD, porcelain status, diff и SHA-256/размеры всех 15 dirty/untracked
файлов из `iptv-stage2-v3.json`: полное совпадение со snapshot
`7e8f34fbaa98c5dfcae4f3528d13f9e3e3869692544e7e60c1b3edd62ddb9726`.
Только эти 15 файлов были явно staged и создан один локальный commit
`fdacbfeebc5598b0c02c04a9308f756da7d161f6` (`feat(iptv): add native live playback`).
Identity предыдущего commit передана параметрами одной команды; Git config не менялся.
Push/PR/merge/release не выполнялись.

## Реализовано

### Родительский пульт

- Добавлен раздел **«Телевидение»** в существующий web UI: все кандидаты и «Мои каналы»,
  поиск, фильтр избранного, сортировка по имени/языку/избранному и ручной порядок ↑/↓.
- Карточка показывает название, channel+feed, язык, происхождение, рекламу, описание,
  availability/evidence и конкретный URL каждого потока. Внешние строки выводятся через
  `textContent`/значения полей, не HTML. Внешние логотипы не загружаются: используется честный
  текстовый fallback.
- Реализованы точные approve/revoke `(channelKey, streamId, URL)`, favorite, notes, language,
  move и ручной порядок с атомарным сохранением. Метаданные и проверка availability не меняют
  одобрение. По умолчанию одобрено ноль потоков.
- При ошибке записи approve/revoke/metadata runtime fail closed отключает одобрения и уведомляет
  coordinator. Отзыв текущего live останавливает его даже при IOException хранилища; R3 сохранён.

### Live state и управление

- `/api/state` и `/api/iptv/catalog` содержат live spec/intent/status/diagnostics/error.
- Существующий `/api/playback` различает live intent для PLAY/PAUSE_RESUME/STOP. Общий STOP
  остаётся STOP и не запускает прежнее видео. `/api/iptv/return-to-video` отдельно вызывает
  явный `stopLive()` с сохранением подходящей позиции и исходной группы.
- Родительские live controls: PLAY, PAUSE_RESUME, STOP и отдельный возврат к видео.
  NEXT и video timeline скрыты для эфира; seek API остаётся недоступным. Live не отображается
  как скачанный ролик и не использует video download pipeline.
- Нативный player получил live title/status/error/retry и D-pad кнопки PAUSE_RESUME/STOP/возврат.

### Детский экран

- В `MainActivity` используется `approvedChannelCards(catalog)`: создаются карточки только для
  `childVisibleChannels` и точных approved streams. Полный каталог ребёнку не передаётся.
- Крупные focusable карточки с текстовым fallback «ТВ», названием, языком и «Прямой эфир».
  D-pad/focus/click вызывает `playLive` только после повторной `isApproved` проверки.
- Пустой список объясняет, что родитель ещё не разрешил каналы. Экран поддерживает как выбор
  видеопрограмм, так и режим только телевидения; live не перекрывается библиотекой.

### Проверка подключения отдельно от просмотра

`LiveConnectivityChecker` использует тот же `LiveHttpGuard`, отдельный от player/queue:

- один вызов, до 4 охраняемых redirects, общий call timeout 10 с, без retryOnConnectionFailure;
- HTTPS/public IP/DNS/redirect-policy, отсутствие cookies/tokens/Authorization;
- принимается только HTTP 200 и тело `#EXTM3U`; читаются не более 64 КиБ, лишние байты прекращают
  проверку. Сегменты/ключи для этой проверки не скачиваются и не декодируются;
- ошибки HTTP/policy/timeout/size описаны без секретных URL и технических сообщений исключений;
- success означает только получение манифеста, не декодирование или воспроизведение.
  Одновременно допускается одна проверка. Availability записывается без выдачи одобрения;
  ошибка записи результата проверки не останавливает уже разрешённый просмотр.

### API и безопасность

Добавлены `/api/iptv/catalog`, `approve`, `revoke`, `favorite`, `notes`, `language`, `move`,
`check`, `play`, `return-to-video`. Все находятся внутри существующих PIN/token/Host/Origin/
command-header проверок. POST использует существующие state-change/idempotency gates и fingerprint.
Неавторизованный запрос не читает каталог и не изменяет данные. Один `ParentCastRuntime`,
один player/service; cookies/tokens видео-конвейеров live не получает.

## Тесты и проверки

Добавлены 13 Kotlin-тестов этапа 3:

- `IptvRuntimeStage3Test` (4): default zero, exact approve/metadata/order/check persistence,
  fail-closed revoke, отсутствие остановки live при ошибке записи проверки.
- `LiveConnectivityCheckerTest` (3): bounded success, HTTP/HTML/oversize, policy/timeout и отсутствие
  credentials/secret details.
- `ChildLibraryViewTest` (2): default zero/approved-only, focus/click exact spec и пустой список.
- `IptvControllerSecurityTest` (4): 401/421/403 gates, exact approve/play/revoke, idempotency,
  metadata persistence и check без изменения player/queue/approval.

Дополнительный `tools/iptv_web_contract_test.mjs`: exact check/play payloads, отсутствие запуска
плеера при проверке, live/video controls и безопасные внешние строки — synthetic, не browser/device.

Фактические результаты:

- Промежуточный `compileDebugKotlin` — **PASS**, log
  `/home/ubuntu/team/review-handoff/iptv-s3-d0d28207-compile.log`.
- Первый targeted Kotlin запуск — **FAIL компиляции тестов**: импорт `PlaybackIntent`,
  `ApplicationProvider`; исправлены импорты и использован `RuntimeEnvironment`.
- Повторные targeted tests четырёх новых suites — **PASS**, log
  `/home/ubuntu/team/review-handoff/iptv-s3-d0d28207-targeted-rerun.log`.
- После специальной проверки записи availability — **PASS**, log
  `/home/ubuntu/team/review-handoff/iptv-s3-d0d28207-targeted-final.log`.
- Первый полный Gradle цикл — **PASS**: 527 tests, lint 0 errors / 58 warnings.
  Новые предупреждения button style/i18n были устранены.
- После перехода строк в ресурсы Robolectric упал на `Resources$NotFoundException`. Добавлен стандартный
  `testOptions.unitTests.isIncludeAndroidResources = true`; отдельный `ChildLibraryViewTest` — **PASS**,
  logs `/home/ubuntu/team/review-handoff/iptv-s3-d0d28207-child-test.log` и
  `...-child-test-rerun.log`.
- Финальная команда:
  `./gradlew --no-daemon --console=plain testDebugUnitTest assembleDebug lintDebug` — **PASS**, exit 0,
  `BUILD SUCCESSFUL in 1m 20s`: **78 suites / 527 tests / 0 failures / 0 errors / 0 skipped**;
  lint **0 errors / 53 warnings**. Log
  `/home/ubuntu/team/review-handoff/iptv-s3-d0d28207-gradle-final2.log`.
- `node tools/m2_web_contract_test.mjs` — **PASS**, три synthetic группы; log
  `/home/ubuntu/team/review-handoff/iptv-s3-d0d28207-m2-web-contract-final.log`.
- `node --check app/src/main/assets/web/app.js` — **PASS**, exit 0; log
  `/home/ubuntu/team/review-handoff/iptv-s3-d0d28207-node-check-final.log`.
- `node tools/iptv_web_contract_test.mjs` — **PASS**, exit 0; log
  `/home/ubuntu/team/review-handoff/iptv-s3-d0d28207-iptv-web-contract-final2.log`.
- APK: `app/build/outputs/apk/debug/app-debug.apk`, SHA-256
  `c95d3f9063611cb84cec38f99e5685cdcc4399bbf40c502ae38d59960ee8e693`.

## Первая итерация исправлений S3-R1–S3-R3 (`iptv-s3f1-747c58e2`)

Независимый отчёт `iptv-review3-v1-d0d28207` подтвердил два P1 и один P2. Исправлены только
связанные пути; R1–R7 stage2 и требования stage3 сохранены. Независимое закрытие не заявляется.

1. **S3-R1 — сохранённая вкладка «Телевидение».** `iptv.js` теперь загружается до `sections.js`,
   поэтому `refreshIptvCatalog` определён при синхронном восстановлении `page=iptv`.
   `tools/iptv_bootstrap_regression_test.mjs` выполняет все production script tags в порядке
   index.html с сохранёнными `page=iptv` и `page=library`: инициализация, навигация и refresh — **PASS**.
2. **S3-R2 — короткое OK на ТВ.** `dispatchKeyEvent` вызывает `performClick()` только для
   фокусированных `livePauseResume/liveStop/liveReturnVideo`; стандартный long-press по-прежнему
   открывает PIN и не вызывает команду. При появлении live фокус переходит на PAUSE, при
   обновлениях сохраняется, после STOP выбор канала снова доступен. `LiveDpadDispatchTest`
   проверяет реальную Activity dispatch DOWN/UP для всех трёх кнопок, ровно один вызов,
   отсутствие click после long-press и сохранение focus. Четыре теста — **PASS**.
3. **S3-R3 — весь текущий блок различает video/live.** При live пропускается video thumbnail,
   скрываются и очищаются stream-save/offline/buffer поля, playback-extras, bookmarks,
   stop-after и next. Дополнительные `renderFamilyState`, `renderExperience`, `renderIptvLive`
   работают в одном режиме; metadata программы не удаляются. При возврате video-состояние,
   thumbnail и controls восстанавливаются. Совместный regression video→live→video — **PASS**.

Проверки этой итерации:

- Targeted `LiveDpadDispatchTest`, `ChildLibraryViewTest`, `IptvControllerSecurityTest` —
  **10/10 PASS**, log `/home/ubuntu/team/review-handoff/iptv-s3f1-747c58e2-targeted-rerun.log`.
- `node tools/iptv_bootstrap_regression_test.mjs` — **PASS**, log
  `/home/ubuntu/team/review-handoff/iptv-s3f1-747c58e2-bootstrap-rerun.log`.
- `node tools/iptv_live_render_regression_test.mjs` — **PASS**, log
  `/home/ubuntu/team/review-handoff/iptv-s3f1-747c58e2-live-render.log`.
- Финальная команда `./gradlew --no-daemon --console=plain testDebugUnitTest assembleDebug lintDebug`
  — **PASS**, exit 0, `BUILD SUCCESSFUL in 1m 24s`: **79 suites / 531 tests,
  0 failures/errors/skipped**, lint **0 errors / 53 warnings**. Log
  `/home/ubuntu/team/review-handoff/iptv-s3f1-747c58e2-gradle.log`.
- `node tools/m2_web_contract_test.mjs` и `node tools/iptv_web_contract_test.mjs` — **PASS**;
  logs `/home/ubuntu/team/review-handoff/iptv-s3f1-747c58e2-m2-web.log` и
  `/home/ubuntu/team/review-handoff/iptv-s3f1-747c58e2-iptv-web.log`.
- Повторный запуск двух regression scripts и syntax изменённых JS — **PASS**, log
  `/home/ubuntu/team/review-handoff/iptv-s3f1-747c58e2-web-regression-final.log`.
- APK: `app/build/outputs/apk/debug/app-debug.apk`, SHA-256
  `ce862886b0e7ded44a858cffc27dcde46d4940e4b646cb0b9bcab87a4bb1f122`.

## Ограничения и следующий шаг

- Реальный Android UI/D-pad, реальный браузер, HLS manifests/segments/keys, декодирование,
  длительное воспроизведение и аппаратные callback races — **NOT_RUN**.
- H728/ADB/установка/текущий просмотр/reboot — **NOT_RUN**, запрещены заданием.
- Robolectric и synthetic DOM/API проверки не доказывают аппаратное воспроизведение или реальный фокус.
- Независимое закрытие S3-R1–S3-R3 — **NOT_RUN** этим исполнителем; handoff не является APPROVE.

Следующий шаг: **повторное независимое ревью исправлений этапа 3**, не переход к этапам 4–5.
