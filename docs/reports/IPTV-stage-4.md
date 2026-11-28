# IPTV — этап 4: каталоги и импорт

Дата: 2026-11-09. Реализация: `iptv-s4-ed15179b`; исправления: `iptv-s4f1-d886c4e6`,
`iptv-s4f2-6ce83e19`, `iptv-s4f3-463855c5`; остаточные ordering-случаи:
`iptv-s4f4-ed2251e0`.
Worktree: `/workspace/parentcast-iptv`; ветка `feat/iptv-herdr-20261108`.
Базовый commit этапа 3: `fe692eeeda9f6aa7da6afa86d84e6af0e5e1ac88`.

**Статус: два новых воспроизведённых S4-R3/R11 случая исправлены исполнителем;
независимое delta-ревью ожидается.** Это не APPROVE. Девять остальных findings закрыты
независимым v4-ревью. Этап 4 не закоммичен. Этап 5, EPG, одобренные резервы,
DASH/FAST/YouTube Live и свой сервер не начинались.

## IPTV-org и Nexus

- `IptvOrgCatalogAdapter` последовательно читает четыре публичных JSON через существующий Jackson,
  строя компактные индексы вместо полных JSONArray/maps. Объединение строго по channel+feed;
  exact-feed logo приоритетнее `feed:null` default того же channel. Browser logo не загружает.
- `BoundedJsonReader` ограничивает строки, имена полей и числовые токены во время чтения, до
  материализации oversized scalar Jackson. Документ ограничен 64 МиБ, 100 000 записей, глубиной 16,
  8192 символами значения/имени и 256 вложенными значениями. URL модели остаётся ≤2048.
- В preview попадает не более 200 кандидатов и не более 20 потоков на канал. Компактный URL index
  ограничен 8 МиБ символов. Реальный streams.json с URL длиной 3190 не отменяет весь каталог.
- Nexus запрашивается только для точных одобренных IPTV-org channel+feed+stream ID+URL из текущего
  batch, до 8 detail. Manual/M3U не вызывают lookup. HTTP/network/JSON ошибки — bounded issues.
- `nexusCheck` отделён от локальной `check` и проходит adapter → preview → apply → codec/reload →
  JSON/UI. CI не доказывает домашнюю доступность, approval или воспроизведение.

## Preview, конфликты, approval и recovery

- Preview хранит входной batch и `IptvImportBase`: отображение каждого затронутого key в прежний
  channel или явный null, если key отсутствовал. Apply атомарно сравнивает expected-state с
  актуальным runtime. Два preview нового одинакового key не могут откатить более новый apply.
- Runtime публикует целостный immutable state через `volatile`. `isApproved` и чтение catalog не
  захватывают storage monitor. Disk read/write и проверки import conflicts сериализуются
  `storageLock` на HTTP worker; короткая публикация состояния использует отдельный `stateLock`.
- Линейная точка explicit revoke находится под `stateLock` до ожидания writer: каждый валидный exact
  revoke регистрирует pending и следующее per-spec revocation generation, даже если опубликованный
  `approved=false`, но первый approve ещё пишет true. Раннего `UNCHANGED` по одному published flag
  больше нет. STOP-событие отправляется до `storageLock`; disk errors остаются честными.
- Поздние import/approve/reload/metadata публикации применяют актуальный pending и не затирают более
  новые состояния. Successful approve очищает pending только если поколение отзыва не изменилось
  с начала собственной записи. Successful revoke не перезаписывает более поздний explicit approve.
  Отдельный approve после revoke остаётся возможным. Atomic expected-key conflict сохранён.
- `IptvApi` связывает runtime и coordinator. Revoke-событие `(spec, generation)` ставится через
  существующий dispatcher до общего catalog callback. Coordinator останавливает live только с тем же
  spec и более старым поколением запуска.
- Линейная точка принятия explicit play — чтение revocation generation **до approval и любого
  QueueStore write/ожидания**. Это поколение сохраняется до `prepareLive` и проверяется после задержек.
  Поэтому revoke→reapprove во время записи отменяет старую попытку play, а новый отдельный play того
  же spec после approve получает новое поколение и переживает старый callback. Resume/retry сохраняют
  поколение существующего запуска и не обходят revoke.
- Неуспешный import сохраняет последний достоверный runtime, atomic-файл, approval и live. Corrupt
  read и explicit revoke остаются fail closed; `/api/iptv/reload` не записывает empty поверх файла.
- После failed revoke обычный reload применяет pending к старому файлу и не восстанавливает URL.
  Запрет снимается только успешно сохранённым revoke либо новым отдельным явным approve.
- Pending и revocation generations находятся в памяти процесса. Они переживают обычный reload, но
  **не обещают durability при полностью недоступной записи и перезапуске процесса**.
- Не более 4 preview на 10 минут; expired очищаются до capacity check. AtomicIdempotencyStore хранит
  только `{previewId,fingerprint}`, replay не восстанавливает cancelled/expired preview.

## Ручной URL, M3U и API

- Ручной кандидат, preview, apply, approval и playback остаются отдельными действиями. M3U
  EXTVLCOPT/headers/cookies/команды не исполняются. Ошибка одного EXTINF — per-entry issue.
- Raw M3U ограничен 256 КиБ. Endpoint-only JSON envelope — **1 638 400 bytes**:
  `6 × 262 144 + 65 536`. Другие JSON routes остаются ≤64 КиБ. Проверяются UTF-8 bytes,
  Content-Length и Transfer-Encoding; chunked и unknown-length POST отклоняются.
- Транспорт использует прежний `LiveHttpGuard`: HTTPS/public IP/DNS/redirects, без credential
  propagation, SSRF и connection retry. Импорт не вызывает play и не меняет QueueState.
  PIN/token/Host/Origin/client-header/idempotency gates сохранены.

## Проверки

- `Stage4ReviewV4OrderingTest` — **PASS**, 3 tests: revoke во время первого approve при published
  false/no pending, revoke→reapprove во время уже принятого play с blocked QueueStore, положительный
  отдельный same-spec play после нового approve. Все assertions и executable code reviewer fixture
  сохранены; удалены только комментарии. Используются production runtime/API/coordinator,
  MainThreadDispatcher, paused Looper и управляемые stores.
- `Stage4ReviewV3ConcurrencyTest` — **PASS**, 4 tests; прежние early deny/STOP, Handler drain,
  failed-pending→approve→newer revoke, import/reload и late callback сохранены.
- Focused-запуск V4/V3/V2, runtime, STOP/PAUSE/retry/channel-change/return и controller suites:
  **10 suites / 53 tests / 0 failures / 0 errors / 0 skipped**. Лог:
  `iptv-s4f4-ed2251e0-targeted.log`.
- Это JVM/Robolectric-проверки ordering и lock-зависимости, не измерение аппаратной latency.
- Финальный снимок проверяется одним network-enabled циклом
  `./gradlew --no-daemon --console=plain testDebugUnitTest assembleDebug lintDebug --rerun-tasks`
  с `PARENTCAST_IPTV_NETWORK_TEST=1` и отдельным result path текущего task_id, затем десятью
  Node-проверками. Фактические команды, exit codes, XML totals, lint, network summary, APK и хеши
  зафиксированы во внешнем отчёте `iptv-s4f4-ed2251e0-report.md` и связанных artifacts.

Полный dirty/untracked manifest и freeze-хеши также находятся во внешнем отчёте. Исторические
результаты предыдущих попыток не подменяют этот снимок.

## Ограничения

- Synthetic DOM, JVM и Robolectric не называются реальным browser/Android UI или H728.
- HLS manifests/segments/keys, декодирование, права/региональность, длительное воспроизведение,
  Android heap/OOM и фактическая STOP/PAUSE latency — **NOT_RUN**.
- H728/ADB/install/reboot/изменение текущего просмотра — **NOT_RUN**, запрещены заданием.
- Пользовательские PIN/tokens/cookies/очередь/медиатека/playback не изменялись.
- Независимое delta-ревью — **NOT_RUN** этим исполнителем; handoff не является APPROVE.

Следующий шаг: **независимое delta-ревью S4-R3/R11**, не этап 5.
