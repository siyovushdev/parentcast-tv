import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";
import {webcrypto} from "node:crypto";

const appSource = fs.readFileSync("app/src/main/assets/web/app.js", "utf8");
const iptvSource = fs.readFileSync("app/src/main/assets/web/iptv.js", "utf8");
const controllerSource = fs.readFileSync("app/src/main/java/dev/siyovush/parentcast/tv/web/ApiController.kt", "utf8");
const securitySource = fs.readFileSync("app/src/main/java/dev/siyovush/parentcast/tv/web/RequestSecurity.kt", "utf8");
const expectedClient = securitySource.match(/headers\["x-parentcast-client"\]\s*!=\s*"([^"]+)"/)?.[1];
assert(expectedClient);
for (const path of ["/api/iptv/catalog", "/api/iptv/approve", "/api/iptv/revoke", "/api/iptv/backup", "/api/iptv/epg-refresh", "/api/iptv/check", "/api/iptv/play", "/api/iptv/return-to-video"]) {
    assert(controllerSource.includes(`"${path}"`), `Missing Kotlin route ${path}`);
}
assert(!iptvSource.includes("innerHTML"), "External channel strings must not be inserted as HTML");
assert(!iptvSource.includes("fetch("), "IPTV must use the authenticated common API helper");
assert(!iptvSource.includes("DASH") && !iptvSource.includes("FAST") && !iptvSource.includes("YouTube Live"), "Unsupported transport controls must not be shown");

const elements = new Map();
function element(tag = "div") {
    return {
        tagName: tag.toUpperCase(), children: [], dataset: {}, attributes: {}, listeners: {},
        hidden: false, disabled: false, value: "", textContent: "", className: "",
        append(...nodes) { this.children.push(...nodes); },
        replaceChildren(...nodes) { this.children = [...nodes]; },
        addEventListener(type, callback) { (this.listeners[type] ||= []).push(callback); },
        setAttribute(name, value) { this.attributes[name] = String(value); },
        querySelectorAll() { return []; },
        get firstChild() { return this.children[0] || null; },
        get lastChild() { return this.children.at(-1) || null; },
        async click() { for (const callback of this.listeners.click || []) await callback({}); },
    };
}
const nextButton = element("button");
nextButton.dataset.playback = "NEXT";
const stored = new Map();
const requests = [];
const playerState = {queueVersion: 7, items: [], currentIndex: -1, positionMs: 0, intent: "STOP", status: "STOPPED", updatedAtMs: 0, live: null};
const live = {channelKey: "channel@SD", streamId: "one", url: "https://cdn.example/one.m3u8", intent: "PLAY", status: "BUFFERING", diagnostics: "Попытка 1", error: null};
const channel = {
    key: "channel@SD", id: "channel", feedId: "SD", name: "<img src=x onerror=alert(1)>", language: "eng",
    origin: "OFFICIAL", advertising: "UNKNOWN", description: "Family", sourceUrl: "https://example.com",
    notes: "<script>not markup</script>", favorite: false,
    epg: {available: true, current: {title: "<b>Current</b>", startMs: 1794200000000, stopMs: 1794203600000}, next: {title: "Next", startMs: 1794203600000, stopMs: 1794207200000}, stale: false, message: null},
    streams: [{id: "one", url: "https://cdn.example/one.m3u8", format: "HLS", label: "360p", approved: false, availability: "UNCHECKED", check: null}],
};
let responseCatalog = {channels: [channel], live: null, loadError: null, epgRefresh: {status: "NEVER", error: null, fetchedAtMs: null, cachedProgrammes: 0}};
const context = vm.createContext({
    document: {
        getElementById(id) { if (!elements.has(id)) elements.set(id, element()); return elements.get(id); },
        createElement(tag) { return element(tag); },
        createTextNode(text) { return {textContent: text}; },
        querySelectorAll(selector) { return selector === '[data-playback="NEXT"]' ? [nextButton] : []; },
    },
    localStorage: {getItem: key => stored.get(key) ?? null, setItem: (key, value) => stored.set(key, value), removeItem: key => stored.delete(key)},
    crypto: webcrypto,
    setInterval() {}, setTimeout() {}, clearTimeout() {},
    fetch: async (path, options) => {
        const client = Object.entries(options.headers).find(([key]) => key.toLowerCase() === "x-parentcast-client")?.[1];
        assert.equal(client, expectedClient, `Wrong client gate for ${path}`);
        const body = options.body === undefined ? undefined : JSON.parse(options.body);
        requests.push({path, method: options.method, body});
        const result = path === "/api/state" ? playerState : path === "/api/iptv/play" ? {...responseCatalog, live} : responseCatalog;
        return {ok: true, status: 200, text: async () => JSON.stringify(result)};
    },
});
vm.runInContext(appSource, context, {filename: "app.js"});
vm.runInContext(iptvSource, context, {filename: "iptv.js"});
const flush = () => new Promise(resolve => setImmediate(resolve));
const byId = id => elements.get(id);
function find(node, predicate, found = []) {
    if (!node) return found;
    if (predicate(node)) found.push(node);
    for (const child of node.children || []) find(child, predicate, found);
    return found;
}
function button(text) {
    const roots = [byId("iptvChannels")];
    const result = find(roots[0], node => node.textContent === text && node.listeners.click);
    assert(result.length, `Button not found: ${text}`);
    return result[0];
}

vm.runInContext("device = {deviceId:'fixture', token:'synthetic-test-only'}; state = {queueVersion:7,items:[],currentIndex:-1,positionMs:0,intent:'STOP',status:'STOPPED',updatedAtMs:0,live:null};", context);
context.responseCatalog = responseCatalog;
vm.runInContext("iptvCatalog = responseCatalog; byId('iptvFilter').value = 'mine'; renderIptvCatalog();", context);
assert(byId("iptvChannels").children[0].textContent.includes("Пока нет разрешённых каналов"));

vm.runInContext("iptvManaging = true; byId('iptvFilter').value = 'all'; renderIptvCatalog();", context);
assert(find(byId("iptvChannels"), node => node.tagName === "H3")[0].textContent === channel.name);
assert(find(byId("iptvChannels"), node => node.tagName === "TEXTAREA")[0].value === channel.notes);
assert(find(byId("iptvChannels"), node => node.className === "iptv-epg")[0].textContent.includes("Сейчас: <b>Current</b>"));
assert(find(byId("iptvChannels"), node => node.className === "iptv-epg")[0].textContent.includes("Далее: Next"));

requests.length = 0;
await byId("iptvEpgRefresh").click();
await flush(); await flush();
const epgRefresh = requests.find(request => request.path === "/api/iptv/epg-refresh");
assert(epgRefresh, "Parent EPG refresh must use the authenticated route");
assert.equal(typeof epgRefresh.body.idempotencyKey, "string");

requests.length = 0;
await button("Проверить подключение").click();
await flush(); await flush();
const check = requests.find(request => request.path === "/api/iptv/check");
assert(check, "Check action must call the separate check endpoint");
assert.equal(check.body.channelKey, channel.key);
assert.equal(check.body.streamId, channel.streams[0].id);
assert.equal(check.body.url, channel.streams[0].url);
assert.equal(typeof check.body.idempotencyKey, "string");
assert(!requests.some(request => request.path === "/api/iptv/play"), "Connectivity check must not start playback");

responseCatalog = {channels: [{...channel, streams: [{...channel.streams[0], approved: true}]}], live: null, loadError: null};
context.responseCatalog = responseCatalog;
vm.runInContext("iptvCatalog = responseCatalog; renderIptvCatalog();", context);
requests.length = 0;
await button("Показать на ТВ").click();
await flush(); await flush();
const play = requests.find(request => request.path === "/api/iptv/play");
assert(play, "Approved stream must have a play action");
assert.equal(play.body.channelKey, channel.key);
assert.equal(play.body.streamId, channel.streams[0].id);
assert.equal(play.body.url, channel.streams[0].url);
assert.equal(typeof play.body.idempotencyKey, "string");

requests.length = 0;
await button("Назначить резервом").click();
await flush(); await flush();
const assignedBackup = requests.find(request => request.path === "/api/iptv/backup");
assert(assignedBackup, "Parent must explicitly assign the backup role");
assert.equal(assignedBackup.body.order, 1);

responseCatalog = {channels: [{...channel, streams: [
    {...channel.streams[0], approved: true, backupOrder: 1},
    {id: "two", url: "https://cdn.example/two.m3u8", format: "HLS", label: "720p", approved: true, backupOrder: 2, availability: "UNCHECKED", check: null},
]}], live: null, loadError: null, epgRefresh: {status: "NEVER", error: null, fetchedAtMs: null, cachedProgrammes: 0}};
context.responseCatalog = responseCatalog;
vm.runInContext("iptvCatalog = responseCatalog; renderIptvCatalog();", context);
assert(find(byId("iptvChannels"), node => node.className === "iptv-stream-title")[0].textContent.includes("одобренный резерв №1"));
assert(button("↑ Резерв").disabled);
requests.length = 0;
await button("↓ Резерв").click();
await flush(); await flush();
const movedBackup = requests.findLast(request => request.path === "/api/iptv/backup");
assert(movedBackup);
assert.equal(movedBackup.body.order, 2);
await button("Убрать из резервов").click();
await flush(); await flush();
const removedBackup = requests.findLast(request => request.path === "/api/iptv/backup");
assert(removedBackup);
assert.equal(removedBackup.body.order, 0);

context.playerState = playerState;
context.live = live;
vm.runInContext("state = {...playerState, live}; renderIptvLive();", context);
assert.equal(byId("iptvLive").hidden, false);
assert(byId("iptvLiveTitle").textContent.includes("Прямой эфир"));
assert.equal(byId("playbackTimeline").hidden, true);
assert.equal(nextButton.hidden, true);
await vm.runInContext("iptvPlayback('STOP')", context);
const stopRequest = requests.findLast(request => request.path === "/api/playback");
assert(stopRequest);
assert.equal(stopRequest.body.action, "STOP");
await vm.runInContext("iptvReturnToVideo()", context);
assert(requests.some(request => request.path === "/api/iptv/return-to-video"));
console.log("PASS: IPTV catalog, exact check/play, EPG current/next and refresh, explicit backup controls, live/video controls and safe strings (synthetic, no browser/device)");
