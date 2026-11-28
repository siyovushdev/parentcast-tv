# IPTV — этап 5: EPG и одобренные резервы

Дата: 2026-11-09. Реализация: `iptv-s5-5da7045a`; исправления S5-R1/R2/R3:
`iptv-s5f1-5e99dbfc`; границы цепочки и суммарного XML-текста: `iptv-s5f2-66bb7620`.
Worktree: `/workspace/parentcast-iptv`; ветка `feat/iptv-herdr-20261108`.
Базовый commit этапа 4: `10633664577143efac558fe90102d4d5ddde2d7c`.

**Статус: реализация и исправления исполнителя; независимое повторное ревью ожидается.**
Это не APPROVE. Принятые этапы 1–4 сохранены. «Мой детский канал», DASH/FAST/YouTube Live,
расписания воспроизведения, новые службы и публикации не начинались. Аппаратная приёмка
отдельно разрешена только после завершения разработок и ревью; сейчас она не выполнялась.

## Фактическая проверка источника EPG

Nexus metadata index указывает публичный `https://dearbulut.github.io/iptv/epg/guide.xml.gz`,
но metadata counts не доказывают пригодную телепрограмму. Фактический production transport/parser
`Stage5NetworkIntegrationTest` получил **HTTP 404**. Источник **UNAVAILABLE**: реальные XMLTV
bytes/hash/counts/диапазон и exact matches отсутствуют и не выдумываются. В result `documents: null`,
`refreshStatus: ERROR`, `error: HTTP_404`, `status: PASS` неблокирующего сценария.
Отдельный первичный запуск: `2026-11-09T05:55:07.263Z`, 495 ms. Прежний cache сохранён:
`cachePreservedOnFailure: true`. Актуальный финальный result этапа исправлений:
`iptv-s5f1-5e99dbfc-epg-result.json`.

## EPG при доступном источнике и честное отсутствие данных

- `IptvEpgFetcher` использует существующий `LiveHttpGuard` и фиксированный whitelist URL.
  Пользовательские/local/private/file/userinfo/credentials URL не принимаются. XML channel/icon/URL
  не вызывают сетевых действий. Новых зависимостей нет.
- Потоковый XmlPullParser сопоставляет только точный `channel@feed`; одинаковый feed другого канала
  не наследует программу, похожее имя не используется. XMLTV timestamps с числовым timezone
  преобразуются в epoch; `start < stop`, длительность ≤24 ч.
- До `XmlPullParser` установлен `XmlTokenLimitInputStream`: raw text/attribute token ≤8192 байта,
  XML name ≤256. Дополнительно суммарный text+CDATA+entity между настоящими границами элементов
  ограничен тем же размером: соседние CDATA, comments и processing instructions не обнуляют
  накопление; комментарий сам не является text value, отдельный элемент начинает новый aggregate.
  Это отклоняет 1 МиБ title/attribute/name и fragmented CDATA до материализации большого значения.
  Quotes/comments/CDATA/PI, валидные escapes/entities/UTF-8 и малые read buffers сохранены.
  Это не усечение строк после парсинга; good cache при bounded error не заменяется пустым успехом.
- Остальные ограничения сохранены: compressed 16 МиБ, decompressed 64 МиБ, 100 000 channel ids,
  250 000 programmes, глубина 8, title ≤300, matched channels 200, cache programmes 2000,
  atomic cache ≤1 МиБ. DTD/ENTITY/external entities запрещены. Malformed/partial данные и gzip bomb
  отклоняются; good cache при bounded error сохраняется.
- `IptvEpgManager` выполняет fetch/parse/persist только при явном parent refresh на HTTP worker.
  Atomic replace происходит только после полного успеха. Срок cache — 6 часов; expired записи не
  выдаются за актуальные. Ошибка refresh сохраняет прежний исправный cache и показывает код ошибки.
- API возвращает только current/next, fetchedAt и статус; весь giant guide детям и вебу не отправляется.
  UI показывает «Сейчас / Далее» либо «Программа недоступна». EPG не меняет approval, не запускает,
  не останавливает и не переключает эфир.
- `IptvEpgTest`, `IptvEpgApiTest`, `Stage5ReviewRegressionTest`, `Stage5FixRegressionTest`,
  `Stage5ReviewV2BoundaryTest`, `Stage5BoundaryFixTest` — **PASS**: exact mapping/timezone/current/
  next/gaps/stale, invalid/malformed/depth, DTD/XXE, gzip hash/bomb, ранние 1 МиБ title/attribute/
  name и fragmented aggregate limits, валидные escapes/CDATA/comments/PI/UTF-8/small buffers,
  отдельные элементы, atomic failure, source whitelist, parent API и HTTP 404 без остановки live.

## Одобренные резервы

- `IptvStream.backupOrder` по умолчанию `null`: ранее одобренные streams не становятся автоматическими
  резервами. Parent назначает роль только exact approved stream и меняет порядок отдельными кнопками
  `/api/iptv/backup` с существующими auth/Host/Origin/client/idempotency gates.
- Codec версии 2 читает версию 1 без потерь; отсутствующее поле означает `null`. Revoke очищает роль,
  повторный approve её не восстанавливает. Import сохраняет роль только при неизменном channel+feed,
  stream id и URL. Новый URL/домен получает `approved=false`, `backupOrder=null`; прежний exact approved
  source сохраняется по прежним правилам каталога.
- `IptvRuntime.approvedBackups` отдаёт актуальные одобренные резервы в parent-defined порядке.
  Ошибка записи роли не меняет каталог/approval и не останавливает live.
- `PlaybackCoordinator` выполняет не более трёх retry текущего потока в серии ошибок, затем не более
  одного запуска каждого разрешённого backup для текущего explicit play. Attempted set и exhaustion
  исключают бесконечный цикл.
- Same-URL retry и backup разделены: HTTP 404 основного HLS сохраняет `OnlineRecovery.NONE` и не
  повторяет основной URL, но разрешает separately approved backup. Допуск только для `NETWORK` failure;
  `LIVE_URL_POLICY`, decoder/unsupported и stopRequested не обходятся резервом. Classifier 404 не изменён.
- Вся незавершённая A→B→C цепочка хранится как `Map<LiveStreamSpec, Long>` обязательств, а не один
  origin. Они проверяются перед следующей ошибкой/выбором/prepare/firstframe и при revoke/catalog
  callbacks. Первый кадр принимает цепочку и очищает обязательства; revoke любого pending origin
  останавливает её, независимо от уже выбранного approved backup.
- Каждый explicit `playLive` начинает независимую попытку также при выборе текущего B: очищает
  цепочку/attempted set, сохраняет поколение на момент принятия и инвалидирует прежние player
  generations. Обычный resume/retry не создаёт попытку. Новый play после approve переживает старый
  callback, а уже принятый старый play не получает поколение более позднего revoke (R11).
- STOP/PAUSE/channel/video transition отменяют retry; stale callbacks отклоняются generation.
  QueueState и позиция прежнего видео сохраняются. Принятые R3/R11 generations сохранены.
- `IptvBackupTest`, `Stage5FallbackTest`, `Stage5ReviewRegressionTest`, `Stage5FixRegressionTest`,
  `Stage5ReviewV2BoundaryTest`, `Stage5BoundaryFixTest` и прежние playback suites — **PASS**:
  provider race, A→B→C до первого кадра, same-spec explicit play, old player errors/attempted reset,
  404 backup без primary retry, policy/stop negative, revoked backup/current, bounded exhaustion,
  STOP/PAUSE/channel transition/late callback и восстановление позиции видео.

## Версия и проверки

- `versionCode = 29`, `versionName = 0.1.0-iptv-epg-backup-beta`; только обычная debug-сборка.
  Privileged/platform signing/downgrade не выполнялись.
- Focused runtime/API/playback/stage4/stage5 regression suite — **13 suites / 70 tests / 0 failures /
  0 errors / 0 skipped**; лог `iptv-s5f2-66bb7620-targeted.log`. Все четыре новых reviewer cases
  сохранены без ослабления assertions; executable code совпадает с fixture. Обновлённый Node IPTV
  contract проверяет EPG и backup controls — **PASS**.
- После последних code+docs изменений выполняется один network-enabled
  `./gradlew --no-daemon --console=plain testDebugUnitTest assembleDebug lintDebug --rerun-tasks`
  с `PARENTCAST_IPTV_NETWORK_TEST=1` и уникальными result paths для каталогов и EPG, затем полный
  Node-набор. Фактические XML totals/lint/APK/hash/logs/exit codes находятся во внешнем отчёте
  `iptv-s5f2-66bb7620-report.md` и связанных artifacts. Полный XML не перезаписывается последующим
  узким тестом.

## Ограничения и NOT_RUN

- Реальный browser/Android UI/D-pad, HLS/segments/keys/decoding, права/региональность, Android heap/OOM,
  фактическая STOP/PAUSE/fallback latency и H728 — **NOT_RUN**.
- SSH/ADB/install/reboot/HOME/Launcher/Happ, изменение текущего просмотра и пользовательские
  PIN/tokens/cookies/очередь/медиатека — **NOT_RUN / не изменялись**.
- Реальный guide.xml.gz недоступен (404), поэтому отображение настоящей телепрограммы из него не
  подтверждено. XMLTV fixtures и production parser проверены, но не подменяют реальный источник.
- Независимое повторное ревью этапа 5 — **NOT_RUN** этим исполнителем; handoff не является APPROVE.

Следующий шаг: независимое повторное ревью этапа 5 и затем отдельно согласованная финальная
аппаратная приёмка.
