"use strict";

let iptvCatalog = null;
let iptvLoading = false;
let iptvManaging = false;
let iptvPlayingChannel = null;
const iptvBusy = new Set();
const iptvApprovalSelection = new Map();
const iptvApprovalLimit = 100;
const iptvOriginNames = {IPTV_ORG: "IPTV-org", OFFICIAL: "Официальный источник", MANUAL: "Добавлен вручную"};
const iptvAdsNames = {AD_FREE_CLAIMED: "вещатель заявляет без рекламы", ADS_PRESENT: "реклама есть", UNKNOWN: "реклама неизвестна"};
const iptvAvailabilityNames = {UNCHECKED: "не проверено", AVAILABLE: "плейлист доступен", UNAVAILABLE: "проверка не прошла"};

function iptvNode(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined) node.textContent = text;
    return node;
}
function iptvButton(text, action, className = "secondary") {
    const button = iptvNode("button", className, text);
    button.type = "button";
    button.addEventListener("click", action);
    return button;
}
function iptvApproved(channel) { return channel.streams.some(stream => stream.approved); }
function iptvRussian(channel) { return channel.language === "ru" || channel.language === "rus"; }
function iptvSpec(channel, stream) { return {channelKey: channel.key, streamId: stream.id, url: stream.url}; }
function iptvApprovalKey(spec) { return JSON.stringify([spec.channelKey, spec.streamId, spec.url]); }

function renderIptvApprovalToolbar() {
    const streams = [...iptvApprovalSelection.values()];
    const channels = new Set(streams.map(spec => spec.channelKey)).size;
    const disabled = streams.length === 0 || iptvBusy.has("bulk-approve");
    byId("iptvApproveSelected").disabled = disabled;
    byId("iptvClearApprovalSelection").disabled = disabled;
    byId("iptvApprovalCount").textContent = streams.length ? `Каналов выбрано ${channels} · потоков ${streams.length}` : "";
}

function iptvApprovalCheckbox(channel, stream, caption) {
    const spec = iptvSpec(channel, stream);
    const key = iptvApprovalKey(spec);
    const label = iptvNode("label", "checkbox-label iptv-approval-choice");
    const checkbox = iptvNode("input");
    checkbox.type = "checkbox";
    checkbox.checked = iptvApprovalSelection.has(key);
    checkbox.disabled = iptvBusy.has("bulk-approve");
    checkbox.setAttribute("aria-label", `Добавить к одобрению ${channel.name} · ${stream.label || stream.id}`);
    checkbox.addEventListener("change", () => {
        const message = byId("iptvApprovalMessage");
        if (checkbox.checked && iptvApprovalSelection.size >= iptvApprovalLimit) {
            checkbox.checked = false;
            message.textContent = `За один раз можно одобрить до ${iptvApprovalLimit} потоков.`;
            return;
        }
        if (checkbox.checked) iptvApprovalSelection.set(key, spec);
        else iptvApprovalSelection.delete(key);
        message.textContent = "";
        renderIptvApprovalToolbar();
    });
    label.append(checkbox, document.createTextNode(caption));
    return label;
}

async function approveIptvSelection() {
    const streams = [...iptvApprovalSelection.values()];
    const session = device;
    if (!session || !streams.length || iptvBusy.has("bulk-approve")) return;
    iptvBusy.add("bulk-approve");
    const message = byId("iptvApprovalMessage");
    message.textContent = "Сохраняем разрешения…";
    renderIptvCatalog();
    try {
        const result = await api("/api/iptv/approve-selected", "POST", {streams, idempotencyKey: commandKey()});
        if (device !== session) return;
        if (result.approved === streams.length) iptvApprovalSelection.clear();
        await refreshIptvCatalog();
        if (device === session) message.textContent = `Разрешено потоков ${result.approved} из ${streams.length}. Каналы доступны на ТВ.`;
    } catch (error) {
        if (device === session) {
            message.textContent = iptvError(error);
            await refreshIptvCatalog();
        }
    } finally {
        iptvBusy.delete("bulk-approve");
        if (device === session) renderIptvCatalog();
    }
}

function clearIptvApprovalSelection() {
    iptvApprovalSelection.clear();
    if (!device) iptvCatalog = null;
    byId("iptvApprovalMessage").textContent = "";
    renderIptvCatalog();
}
function iptvProgrammeTime(programme) {
    const options = {hour: "2-digit", minute: "2-digit"};
    return `${new Date(programme.startMs).toLocaleTimeString([], options)}–${new Date(programme.stopMs).toLocaleTimeString([], options)}`;
}
function iptvEpgText(epg) {
    if (!epg) return "Программа недоступна";
    const current = epg.current ? `Сейчас: ${epg.current.title} (${iptvProgrammeTime(epg.current)})` : "Сейчас: программа недоступна";
    const next = epg.next ? ` · Далее: ${epg.next.title} (${iptvProgrammeTime(epg.next)})` : "";
    return current + next;
}
function iptvError(error) {
    const code = error?.data?.error;
    const names = {
        CATALOG_STORAGE_ERROR: "Каталог не сохранён. Одобрения временно отключены до восстановления хранилища.",
        STREAM_OR_CHANNEL_NOT_FOUND: "Канал или точный поток не найден. Обновите каталог и выберите его заново.",
        LIVE_START_REJECTED: "Поток не запущен: одобрение отсутствует или было отозвано.",
        CHECK_IN_PROGRESS: "Другая проверка подключения ещё выполняется.",
        OPEN_PLAYER_ON_TV: "Сначала откройте ParentCast на телевизоре.",
    };
    return names[code] || apiErrorText(error);
}
async function refreshIptvCatalog() {
    if (!device || iptvLoading) return;
    iptvLoading = true;
    try {
        iptvCatalog = await api("/api/iptv/catalog", "GET");
        renderIptvCatalog();
        renderIptvLive();
        byId("iptvMessage").textContent = iptvCatalog.loadError || "";
    } catch (error) {
        byId("iptvMessage").textContent = "Не удалось получить каналы: " + iptvError(error);
    } finally {
        iptvLoading = false;
    }
}
async function iptvCommand(path, payload, success) {
    const key = path + "|" + (payload.channelKey || "") + "|" + (payload.streamId || "") + "|" + (payload.direction || "");
    if (iptvBusy.has(key)) return;
    iptvBusy.add(key);
    byId("iptvMessage").textContent = "Сохраняем…";
    try {
        const result = await api(path, "POST", {...payload, idempotencyKey: commandKey()});
        iptvCatalog = result;
        renderIptvCatalog();
        renderIptvLive();
        await refreshState();
        byId("iptvMessage").textContent = success;
    } catch (error) {
        byId("iptvMessage").textContent = iptvError(error);
        await refreshIptvCatalog();
    } finally {
        iptvBusy.delete(key);
    }
}
async function iptvPlayback(action) {
    if (iptvBusy.has("playback-" + action)) return;
    iptvBusy.add("playback-" + action);
    try {
        const result = await api("/api/playback", "POST", {action, idempotencyKey: commandKey()});
        state = result;
        renderState();
        await refreshIptvCatalog();
    } catch (error) {
        byId("iptvMessage").textContent = iptvError(error);
    } finally {
        iptvBusy.delete("playback-" + action);
    }
}
async function iptvReturnToVideo() {
    if (iptvBusy.has("return-video")) return;
    iptvBusy.add("return-video");
    try {
        const result = await api("/api/iptv/return-to-video", "POST", {idempotencyKey: commandKey()});
        iptvCatalog = result;
        renderIptvCatalog();
        await refreshState();
        byId("iptvMessage").textContent = "Возвращаем прежнюю видеопрограмму и её позицию.";
    } catch (error) {
        byId("iptvMessage").textContent = iptvError(error);
    } finally {
        iptvBusy.delete("return-video");
    }
}
function renderIptvLive() {
    const live = state ? state.live : iptvCatalog?.live;
    const playingChannel = live?.intent === "PLAY" ? live.channelKey : null;
    if (playingChannel !== iptvPlayingChannel) {
        iptvPlayingChannel = playingChannel;
        if (iptvCatalog && !iptvManaging) renderIptvCatalog();
    }
    byId("iptvLive").hidden = !live;
    byId("playbackTimeline").hidden = !!live;
    document.querySelectorAll('[data-playback="NEXT"]').forEach(button => { button.hidden = !!live; });
    if (!live) return;
    const channel = iptvCatalog?.channels?.find(item => item.key === live.channelKey);
    const title = channel?.name || live.channelKey;
    byId("iptvLiveTitle").textContent = "Прямой эфир: " + title;
    byId("currentTitle").textContent = title;
    byId("iptvLiveStatus").textContent = `${statusNames[live.status] || live.status} · ${live.intent === "PLAY" ? "воспроизведение" : live.intent === "PAUSE" ? "пауза" : "остановлено"}${live.diagnostics ? " · " + live.diagnostics : ""}`;
    byId("iptvLiveError").textContent = live.error ? `${live.error.kind || "Ошибка"}: ${live.error.diagnostic || "поток недоступен"}` : "";
    byId("iptvLivePause").textContent = live.intent === "PLAY" ? "Пауза" : "Продолжить";
    byId("queueSummary").textContent = "Прямой эфир · позиция видео сохранена отдельно · перемотка недоступна";
}
function iptvSortedChannels() {
    const query = byId("iptvSearch").value.trim().toLocaleLowerCase();
    const filter = byId("iptvFilter").value;
    const sort = iptvManaging ? byId("iptvSort").value : "favorite";
    let channels = (iptvCatalog?.channels || []).filter(channel => {
        if (!iptvManaging && !iptvApproved(channel)) return false;
        if (filter === "mine" && !iptvApproved(channel)) return false;
        if (filter === "favorites" && !channel.favorite) return false;
        if (!query) return true;
        return [channel.name, channel.language, channel.origin, channel.description, channel.notes]
            .some(value => String(value || "").toLocaleLowerCase().includes(query));
    });
    if (sort === "name") channels = channels.slice().sort((a, b) => a.name.localeCompare(b.name, "ru"));
    if (sort === "language") channels = channels.slice().sort((a, b) => a.language.localeCompare(b.language) || a.name.localeCompare(b.name, "ru"));
    if (sort === "favorite") channels = channels.slice().sort((a, b) => Number(b.favorite) - Number(a.favorite));
    return channels.sort((a, b) => Number(iptvRussian(b)) - Number(iptvRussian(a)));
}
function watchIptvStream(channel, stream) {
    iptvCommand("/api/iptv/play", iptvSpec(channel, stream), "Включаем прямой эфир. Видеопозиция сохранена.");
}
function iptvFavoriteButton(channel, compact = false) {
    const label = channel.favorite ? "Убрать из избранного" : "Добавить в избранное";
    const button = iptvButton(compact ? (channel.favorite ? "★" : "☆") : label, () => {
        iptvCommand("/api/iptv/favorite", {channelKey: channel.key, value: !channel.favorite}, "Избранное сохранено.");
    });
    button.setAttribute("aria-label", `${label}: ${channel.name}`);
    button.setAttribute("aria-pressed", String(channel.favorite));
    return button;
}
function iptvWatchCard(channel) {
    const approved = channel.streams.filter(stream => stream.approved);
    const stream = approved.find(stream => !stream.backupOrder) || approved[0];
    const card = iptvNode("article", "iptv-watch-card");
    const title = iptvNode("div", "iptv-channel-title");
    title.append(iptvNode("h3", "", channel.name));
    if (channel.epg?.current) title.append(iptvNode("p", "muted small", iptvEpgText(channel.epg)));
    const actions = iptvNode("div", "iptv-watch-actions");
    const active = iptvPlayingChannel === channel.key;
    const watch = iptvButton(active ? "Сейчас на ТВ" : "Смотреть", () => watchIptvStream(channel, stream), "");
    watch.disabled = active;
    actions.append(watch, iptvFavoriteButton(channel, true));
    card.append(title, actions);
    return card;
}
function iptvStreamRow(channel, stream) {
    const row = iptvNode("div", "iptv-stream");
    const approved = stream.approved === true;
    const backups = channel.streams.filter(item => item.approved && Number.isInteger(item.backupOrder))
        .sort((a, b) => a.backupOrder - b.backupOrder);
    const backupRole = stream.backupOrder ? ` · одобренный резерв №${stream.backupOrder}` : approved ? " · автоматический резерв не назначен" : "";
    row.append(iptvNode("p", "iptv-stream-title", `${stream.label || stream.id} · ${iptvAvailabilityNames[stream.availability] || stream.availability} · ${approved ? "разрешён ребёнку" : "не разрешён"}${backupRole}`));
    row.append(iptvNode("code", "iptv-url", stream.url));
    if (stream.check) row.append(iptvNode("p", "muted small", stream.check.evidence));
    if (stream.nexusCheck) row.append(iptvNode("p", "muted small", stream.nexusCheck.evidence));
    const actions = iptvNode("div", "controls");
    if (!approved && channel.streams.length > 1) {
        actions.append(iptvApprovalCheckbox(channel, stream, "Выбрать этот поток"));
    }
    actions.append(iptvButton(approved ? "Отозвать разрешение" : "Разрешить ребёнку", () => {
        const path = approved ? "/api/iptv/revoke" : "/api/iptv/approve";
        iptvCommand(path, iptvSpec(channel, stream), approved ? "Разрешение отозвано. Если эфир был активен, он остановлен." : "Поток разрешён ребёнку.");
    }, approved ? "danger" : ""));
    actions.append(iptvButton("Проверить подключение", () => {
        iptvCommand("/api/iptv/check", iptvSpec(channel, stream), "Проверка завершена и сохранена. HTTP 200 и манифест не доказывают воспроизведение.");
    }));
    if (approved) {
        const backup = iptvButton(stream.backupOrder ? "Убрать из резервов" : "Назначить резервом", () => {
            const order = stream.backupOrder ? 0 : backups.length + 1;
            iptvCommand("/api/iptv/backup", {...iptvSpec(channel, stream), order}, "Роль резерва сохранена. Разрешение и текущий эфир не изменены.");
        }, "secondary");
        actions.append(backup);
        if (stream.backupOrder) {
            const higher = iptvButton("↑ Резерв", () => {
                iptvCommand("/api/iptv/backup", {...iptvSpec(channel, stream), order: stream.backupOrder - 1}, "Порядок резервов сохранён.");
            }, "secondary");
            higher.disabled = stream.backupOrder <= 1;
            const lower = iptvButton("↓ Резерв", () => {
                iptvCommand("/api/iptv/backup", {...iptvSpec(channel, stream), order: stream.backupOrder + 1}, "Порядок резервов сохранён.");
            }, "secondary");
            lower.disabled = stream.backupOrder >= backups.length;
            actions.append(higher, lower);
        }
    }
    const watch = iptvButton("Показать на ТВ", () => watchIptvStream(channel, stream), "");
    watch.disabled = !approved;
    actions.append(watch);
    row.append(actions);
    return row;
}
function iptvChannelCard(channel) {
    const card = iptvNode("article", "card iptv-channel");
    const head = iptvNode("div", "iptv-channel-head");
    const fallback = Array.from(channel.name.trim())[0] || "ТВ";
    head.append(iptvNode("span", "iptv-logo", fallback));
    const title = iptvNode("div", "iptv-channel-title");
    title.append(iptvNode("h3", "", channel.name));
    title.append(iptvNode("p", "muted small", `${channel.key} · ${channel.language} · ${iptvOriginNames[channel.origin] || channel.origin} · ${iptvAdsNames[channel.advertising] || channel.advertising}`));
    head.append(title);
    head.append(iptvFavoriteButton(channel));
    card.append(head);
    if (channel.streams.length === 1 && !channel.streams[0].approved) {
        card.append(iptvApprovalCheckbox(channel, channel.streams[0], "Выбрать канал"));
    }
    if (channel.description) card.append(iptvNode("p", "muted", channel.description));
    if (channel.sourceUrl) card.append(iptvNode("p", "muted small", "Источник: " + channel.sourceUrl));
    card.append(iptvNode("p", "iptv-epg", iptvEpgText(channel.epg)));
    const order = iptvNode("div", "controls");
    const channels = iptvCatalog.channels.filter(item => iptvRussian(item) === iptvRussian(channel));
    const index = channels.findIndex(item => item.key === channel.key);
    const up = iptvButton("↑ Выше", () => iptvCommand("/api/iptv/move", {channelKey: channel.key, direction: "UP"}, "Порядок каналов сохранён."));
    up.disabled = index <= 0;
    const down = iptvButton("↓ Ниже", () => iptvCommand("/api/iptv/move", {channelKey: channel.key, direction: "DOWN"}, "Порядок каналов сохранён."));
    down.disabled = index < 0 || index >= channels.length - 1;
    order.append(up, down);
    card.append(order);
    const languageLabel = iptvNode("label", "iptv-meta-field", "Язык канала ");
    const language = iptvNode("input");
    language.value = channel.language;
    language.maxLength = 3;
    language.autocomplete = "off";
    languageLabel.append(language);
    card.append(languageLabel);
    card.append(iptvButton("Сохранить язык", () => {
        iptvCommand("/api/iptv/language", {channelKey: channel.key, language: language.value.trim()}, "Язык сохранён. Одобрения не изменены.");
    }));
    const notesLabel = iptvNode("label", "iptv-meta-field", "Заметка для семьи ");
    const notes = iptvNode("textarea");
    notes.value = channel.notes || "";
    notes.maxLength = 2000;
    notes.rows = 2;
    notesLabel.append(notes);
    card.append(notesLabel);
    card.append(iptvButton("Сохранить заметку", () => {
        iptvCommand("/api/iptv/notes", {channelKey: channel.key, notes: notes.value}, "Заметка сохранена. Одобрения не изменены.");
    }));
    channel.streams.forEach(stream => card.append(iptvStreamRow(channel, stream)));
    return card;
}
function renderIptvCatalog() {
    const container = byId("iptvChannels");
    container.replaceChildren();
    if (iptvApprovalSelection.size && iptvCatalog) {
        const available = new Set(iptvCatalog.channels.flatMap(channel =>
            channel.streams.filter(stream => !stream.approved).map(stream => iptvApprovalKey(iptvSpec(channel, stream)))));
        for (const key of iptvApprovalSelection.keys()) {
            if (!available.has(key)) iptvApprovalSelection.delete(key);
        }
    }
    renderIptvApprovalToolbar();
    if (!iptvCatalog) {
        container.append(iptvNode("p", "muted", "Загружаем каналы…"));
        return;
    }
    const epg = iptvCatalog.epgRefresh;
    byId("iptvEpgStatus").textContent = epg?.error
        ? `Программа недоступна (${epg.error}). Эфир и разрешения не изменены.`
        : epg?.fetchedAtMs
            ? `Программа обновлена ${new Date(epg.fetchedAtMs).toLocaleString()} · записей в кэше: ${epg.cachedProgrammes}`
            : "Программа ещё не обновлялась. Отсутствие EPG не мешает эфиру.";
    const channels = iptvSortedChannels();
    if (!channels.length) {
        const filter = byId("iptvFilter").value;
        const text = byId("iptvSearch").value.trim() ? "По вашему запросу ничего не найдено."
            : filter === "mine" ? "Пока нет разрешённых каналов. Добавьте их в разделе «Управление каналами»."
            : filter === "favorites" ? "Избранных каналов пока нет." : "Пока нет кандидатов. Найдите каналы или импортируйте список.";
        container.append(iptvNode("p", "muted", text));
        return;
    }
    channels.forEach(channel => container.append(iptvManaging ? iptvChannelCard(channel) : iptvWatchCard(channel)));
}

function showIptvView(managing) {
    if (iptvManaging === managing) return;
    iptvManaging = managing;
    byId("iptvManagement").hidden = !managing;
    byId("iptvWatchView").classList.toggle("secondary", managing);
    byId("iptvManageView").classList.toggle("secondary", !managing);
    byId("iptvWatchView").setAttribute("aria-pressed", String(!managing));
    byId("iptvManageView").setAttribute("aria-pressed", String(managing));
    byId("iptvAllChannels").hidden = !managing;
    byId("iptvAllChannels").disabled = !managing;
    byId("iptvFilter").value = managing ? "all" : "mine";
    byId("iptvSearch").value = "";
    renderIptvCatalog();
}

byId("iptvSearch").addEventListener("input", renderIptvCatalog);
byId("iptvWatchView").addEventListener("click", () => showIptvView(false));
byId("iptvManageView").addEventListener("click", () => showIptvView(true));
byId("iptvApproveSelected").addEventListener("click", approveIptvSelection);
byId("iptvClearApprovalSelection").addEventListener("click", clearIptvApprovalSelection);
byId("iptvFilter").addEventListener("change", renderIptvCatalog);
byId("iptvSort").addEventListener("change", renderIptvCatalog);
byId("iptvRefresh").addEventListener("click", refreshIptvCatalog);
byId("iptvEpgRefresh").addEventListener("click", () => iptvCommand("/api/iptv/epg-refresh", {}, "Проверка программы завершена; её статус показан выше."));
byId("iptvLivePlay").addEventListener("click", () => iptvPlayback("PLAY"));
byId("iptvLivePause").addEventListener("click", () => iptvPlayback("PAUSE_RESUME"));
byId("iptvLiveStop").addEventListener("click", () => iptvPlayback("STOP"));
byId("iptvReturnVideo").addEventListener("click", iptvReturnToVideo);
if (device) refreshIptvCatalog();

let iptvImportData = null;
let iptvImportCheckboxes = [];
const iptvImportKindNames = {IPTV_ORG: "IPTV-org и Nexus", MANUAL_URL: "Ручной URL", M3U: "M3U"};
const iptvChangeNames = {ADDED: "Добавлен", UPDATED: "Изменён", REMOVED: "Исчезнувший кандидат"};

function iptvImportError(error) {
    const code = error?.data?.error;
    const names = {
        EMPTY_IMPORT: "Нет допустимых кандидатов для импорта.",
        NO_NEW_CHANNELS: "Все найденные детские каналы уже есть в каталоге.",
        BAD_MANUAL_INPUT: "Укажите название, язык и публичный HTTPS HLS URL .m3u8.",
        MULTIPLE_SOURCES: "Выберите только один источник: ссылку или текст/файл M3U.",
        M3U_TOO_LARGE: "M3U превышает 256 КиБ.",
        RECORD_LIMIT: "Слишком много записей для одного импорта.",
        RESPONSE_TOO_LARGE: "Ответ каталога превышает установленный лимит.",
        PREVIEW_EXPIRED: "Предпросмотр устарел или уже применён. Получите его заново.",
        PREVIEW_OUTDATED: "Каналы изменились после предпросмотра. Получите новый предпросмотр; более свежие данные не откачены.",
        PREVIEW_LIMIT: "Сначала примените или отмените прежние предпросмотры кнопкой «Отменить предпросмотры».",
        SELECTION_REQUIRED: "Выберите хотя бы один поток для импорта.",
        SELECTION_INVALID: "Выбранные потоки не принадлежат этому предпросмотру.",
        IMPORT_IN_PROGRESS: "Другой импорт уже выполняется.",
        NETWORK_ERROR: "Не удалось получить данные каталога. Рабочий каталог сохранён.",
        UNSAFE_URL: "Адрес или перенаправление запрещены правилами безопасности.",
        CATALOG_STORAGE_ERROR: "Не удалось сохранить импорт. Прежний каталог и одобрения сохранены; при ошибке чтения используйте «Перечитать хранилище».",
    };
    return names[code] || (code?.startsWith("HTTP_") ? "Источник вернул ошибку " + code.slice(5) + ". Рабочий каталог сохранён." : iptvError(error));
}
async function iptvImportRequest(path, payload) {
    const result = await api(path, "POST", {...payload, idempotencyKey: commandKey()});
    iptvImportData = {...result, kidsOnly: payload.kidsOnly === true};
    renderIptvImportPreview();
}
function iptvImportStreamSelected() {
    return iptvImportCheckboxes.filter(box => box.checked).map(box => ({
        channelKey: box.dataset.channelKey,
        streamId: box.dataset.streamId,
        url: box.dataset.url,
    }));
}
function renderIptvImportPreview() {
    const preview = byId("iptvImportPreview");
    if (!iptvImportData) {
        preview.hidden = true;
        byId("iptvImportChanges").replaceChildren();
        byId("iptvImportIssues").replaceChildren();
        byId("iptvImportCandidates").replaceChildren();
        iptvImportCheckboxes = [];
        return;
    }
    preview.hidden = false;
    const data = iptvImportData;
    const streams = data.channels.reduce((sum, channel) => sum + channel.streams.length, 0);
    byId("iptvImportSummary").textContent = `${iptvImportKindNames[data.kind] || data.kind}: каналов ${data.channels.length}, потоков ${streams}. Изменений: ${data.changes.length}. Замечаний: ${data.issues.length}.`;
    const changes = byId("iptvImportChanges");
    changes.replaceChildren();
    data.changes.forEach(change => {
        changes.append(iptvNode("p", "muted small", `${iptvChangeNames[change.type] || change.type}: ${change.name} (${change.channelKey})${change.details.length ? " · " + change.details.join("; ") : ""}`));
    });
    const issues = byId("iptvImportIssues");
    issues.replaceChildren();
    data.issues.forEach(issue => {
        issues.append(iptvNode("p", "small", `${issue.code}${issue.channelKey ? " · " + issue.channelKey : ""}: ${issue.detail}`));
    });
    const candidates = byId("iptvImportCandidates");
    candidates.replaceChildren();
    iptvImportCheckboxes = [];
    data.channels.forEach(channel => {
        const card = iptvNode("article", "card iptv-import-channel");
        card.append(iptvNode("h4", "", channel.name));
        card.append(iptvNode("p", "muted small", `${channel.key} · ${channel.language} · ${channel.origin} · ${channel.advertising}`));
        if (channel.description) card.append(iptvNode("p", "muted small", channel.description));
        channel.streams.forEach(stream => {
            const label = iptvNode("label", "iptv-import-stream");
            const checkbox = iptvNode("input");
            checkbox.type = "checkbox";
            checkbox.checked = data.kind !== "M3U";
            checkbox.dataset.channelKey = channel.key;
            checkbox.dataset.streamId = stream.id;
            checkbox.dataset.url = stream.url;
            iptvImportCheckboxes.push(checkbox);
            label.append(checkbox, document.createTextNode(` ${stream.label || stream.id} · ${stream.url}`));
            card.append(label);
            if (stream.nexusCheck) card.append(iptvNode("p", "muted small", stream.nexusCheck.evidence));
        });
        candidates.append(card);
    });
    byId("iptvImportApply").textContent = data.kind === "M3U" ? "Импортировать выбранное" : "Применить предпросмотр";
    byId("iptvImportApply").disabled = streams === 0;
}
async function iptvImportOrgPreview(kidsOnly=false) {
    const key = "import-org-preview";
    if (iptvBusy.has(key)) return;
    iptvBusy.add(key);
    const button = byId(kidsOnly?"iptvKidsPreview":"iptvOrgPreview");
    const message = byId("iptvOrgPreviewMessage");
    button.disabled = true;
    button.setAttribute("aria-busy", "true");
    message.className = "message status";
    message.textContent = "Получаем ограниченный предпросмотр каталога…";
    try {
        await iptvImportRequest("/api/iptv/import/org-preview", {
            query: byId("iptvOrgQuery").value.trim(), limit: kidsOnly?500:200, ...(kidsOnly?{kidsOnly:true}:{})
        });
        const channels = iptvImportData?.channels || [];
        const streams = channels.reduce((sum, channel) => sum + channel.streams.length, 0);
        if (!streams) {
            message.textContent = channels.length
                ? "В найденных каналах нет допустимых потоков. Измените запрос; каталог не изменён."
                : "По запросу ничего не найдено. Измените запрос; каталог не изменён.";
        } else {
            message.textContent = `Предпросмотр готов: каналов ${channels.length}, потоков ${streams}. Результат показан ниже.`;
            byId("iptvImportPreview").scrollIntoView({block: "start"});
        }
    } catch (error) {
        message.className = "message error";
        message.textContent = iptvImportError(error);
    } finally {
        iptvBusy.delete(key);
        button.disabled = false;
        button.removeAttribute("aria-busy");
    }
}
async function iptvImportManualPreview() {
    try {
        await iptvImportRequest("/api/iptv/import/manual-preview", {
            name: byId("iptvManualName").value.trim(),
            language: byId("iptvManualLanguage").value.trim() || "und",
            url: byId("iptvManualUrl").value.trim(),
        });
        byId("iptvMessage").textContent = "Кандидат готов. Одобрение и воспроизведение остаются отдельными действиями.";
    } catch (error) {
        byId("iptvMessage").textContent = iptvImportError(error);
    }
}
async function iptvImportM3uPreview() {
    try {
        const text = byId("iptvM3uText").value;
        const url = byId("iptvM3uUrl").value.trim();
        if (text.trim() && url) {
            byId("iptvMessage").textContent = "Выберите либо ссылку, либо текст/файл M3U, не оба источника.";
            return;
        }
        await iptvImportRequest("/api/iptv/import/m3u-preview", {text, url, query: byId("iptvOrgQuery").value.trim(), limit: 200});
        byId("iptvMessage").textContent = "Выберите потоки для импорта. Внешние директивы не выполняются.";
    } catch (error) {
        byId("iptvMessage").textContent = iptvImportError(error);
    }
}
async function iptvImportApply() {
    if (!iptvImportData) return;
    const selected = iptvImportStreamSelected();
    if (iptvImportData.kind === "M3U" && !selected.length) {
        byId("iptvMessage").textContent = "Выберите хотя бы один поток для импорта.";
        return;
    }
    try {
        await api("/api/iptv/import/apply", "POST", {
            previewId: iptvImportData.previewId,
            fingerprint: iptvImportData.fingerprint,
            ...(iptvImportData.kidsOnly && selected.length===iptvImportCheckboxes.length ? {} : {selected}),
            idempotencyKey: commandKey(),
        });
        iptvImportData = null;
        renderIptvImportPreview();
        await refreshIptvCatalog();
        byId("iptvMessage").textContent = "Каталог обновлён. Разрешения и текущий просмотр не изменены автоматически.";
    } catch (error) {
        byId("iptvMessage").textContent = iptvImportError(error);
    }
}
function iptvReadM3uFile() {
    const file = byId("iptvM3uFile").files?.[0];
    if (!file) return;
    if (file.size > 262144) {
        byId("iptvMessage").textContent = "Файл превышает 256 КиБ и не будет прочитан.";
        byId("iptvM3uFile").value = "";
        return;
    }
    const reader = new FileReader();
    reader.addEventListener("load", () => {
        byId("iptvM3uText").value = String(reader.result || "");
        byId("iptvMessage").textContent = "Файл прочитан локально. Нажмите «Прочитать и показать».";
    });
    reader.addEventListener("error", () => {
        byId("iptvMessage").textContent = "Не удалось прочитать файл. Выберите другой файл M3U.";
    });
    reader.readAsText(file, "UTF-8");
}

async function iptvImportCancelAll() {
    if (iptvBusy.has("import-cancel")) return;
    iptvBusy.add("import-cancel");
    try {
        await api("/api/iptv/import/cancel-preview", "POST", {idempotencyKey: commandKey()});
        iptvImportData = null;
        renderIptvImportPreview();
        byId("iptvMessage").textContent = "Предпросмотры отменены. Каталог и просмотр не изменены.";
    } catch (error) {
        byId("iptvMessage").textContent = iptvImportError(error);
    } finally {
        iptvBusy.delete("import-cancel");
    }
}
byId("iptvOrgPreview").addEventListener("click",()=>iptvImportOrgPreview());
byId("iptvKidsPreview").addEventListener("click",()=>iptvImportOrgPreview(true));
byId("iptvManualPreview").addEventListener("click", iptvImportManualPreview);
byId("iptvM3uPreview").addEventListener("click", iptvImportM3uPreview);
byId("iptvImportApply").addEventListener("click", iptvImportApply);
byId("iptvImportCancelAll").addEventListener("click", iptvImportCancelAll);
byId("iptvReload").addEventListener("click", () => iptvCommand("/api/iptv/reload", {}, "Каталог перечитан без перезаписи сохранённых данных."));
byId("iptvM3uFile").addEventListener("change", iptvReadM3uFile);
