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
for (const path of ["/api/iptv/import/manual-preview", "/api/iptv/import/m3u-preview", "/api/iptv/import/apply", "/api/iptv/import/org-preview", "/api/iptv/import/cancel-preview", "/api/iptv/reload"]) {
    assert(controllerSource.includes(`"${path}"`), `Missing import route ${path}`);
}
assert(!iptvSource.includes("innerHTML"), "Import strings must not be inserted as HTML");
assert(!iptvSource.includes("fetch("), "Import must use the common authenticated API helper");

const elements = new Map();
function element(tag = "div") {
    return {
        tagName: tag.toUpperCase(), children: [], dataset: {}, listeners: {}, attributes: {},
        hidden: false, disabled: false, value: "", textContent: "", className: "", checked: false,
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
const stored = new Map();
const requests = [];
const playerState = {queueVersion: 7, items: [], currentIndex: -1, positionMs: 0, intent: "STOP", status: "STOPPED", updatedAtMs: 0, live: null};
const manualChannel = {
    key: "manual@main", id: "manual", feedId: "main", name: "Manual <b>name</b>", language: "eng",
    origin: "MANUAL", advertising: "UNKNOWN", description: "", sourceUrl: null, logoUrl: null, notes: "", favorite: false,
    streams: [{id: "manual-stream", url: "https://cdn.example/manual.m3u8", format: "HLS", label: "720p", approved: false, availability: "UNCHECKED", check: null}],
};
const context = vm.createContext({
    document: {
        getElementById(id) { if (!elements.has(id)) elements.set(id, element()); return elements.get(id); },
        createElement(tag) { return element(tag); },
        createTextNode(text) { return {textContent: text}; },
        querySelectorAll() { return []; },
    },
    localStorage: {getItem: key => stored.get(key) ?? null, setItem: (key, value) => stored.set(key, value), removeItem: key => stored.delete(key)},
    crypto: webcrypto,
    setInterval() {}, setTimeout() {}, clearTimeout() {},
    fetch: async (path, options) => {
        const client = Object.entries(options.headers).find(([key]) => key.toLowerCase() === "x-parentcast-client")?.[1];
        assert.equal(client, expectedClient, `Wrong client gate for ${path}`);
        const body = options.body === undefined ? undefined : JSON.parse(options.body);
        requests.push({path, method: options.method, body});
        const result = path === "/api/state" ? playerState : path === "/api/iptv/import/manual-preview" ? {
            previewId: "manual-preview", kind: "MANUAL_URL", fingerprint: "manual-fingerprint", expiresAtMs: 1000,
            channels: [manualChannel],
            changes: [], issues: [],
        } : path === "/api/iptv/import/m3u-preview" ? {
            previewId: "m3u-preview", kind: "M3U", fingerprint: "m3u-fingerprint", expiresAtMs: 1000,
            channels: [channelA, channelB], changes: [], issues: [],
        } : path === "/api/iptv/reload" ? {channels: [], live: null, loadError: null}
            : {applied: true, previewId: "manual-preview"};
        return {ok: true, status: 200, text: async () => JSON.stringify(result)};
    },
});
vm.runInContext(appSource, context, {filename: "app.js"});
vm.runInContext(iptvSource, context, {filename: "iptv.js"});
const byId = id => context.document.getElementById(id);
const flush = () => new Promise(resolve => setImmediate(resolve));
function find(node, predicate, found = []) {
    if (!node) return found;
    if (predicate(node)) found.push(node);
    for (const child of node.children || []) find(child, predicate, found);
    return found;
}
const state = {deviceId: "fixture", token: "synthetic-test-only"};
vm.runInContext(`device = ${JSON.stringify(state)}; state = ${JSON.stringify(playerState)};`, context);

byId("iptvManualName").value = "Manual <b>name</b>";
byId("iptvManualLanguage").value = "eng";
byId("iptvManualUrl").value = "https://cdn.example/manual.m3u8";
await vm.runInContext("iptvImportManualPreview()", context);
await flush(); await flush();
const manual = requests.find(request => request.path === "/api/iptv/import/manual-preview");
assert(manual, "Manual preview must be called");
assert.equal(manual.body.name, "Manual <b>name</b>");
assert.equal(manual.body.language, "eng");
assert.equal(manual.body.url, "https://cdn.example/manual.m3u8");
assert.equal(typeof manual.body.idempotencyKey, "string");
assert.equal(byId("iptvImportPreview").hidden, false);
assert(find(byId("iptvImportCandidates"), node => node.tagName === "H4")[0].textContent === "Manual <b>name</b>");
assert(!requests.some(request => request.path === "/api/iptv/approve" || request.path === "/api/iptv/play"));

await vm.runInContext("iptvImportApply()", context);
await flush(); await flush();
const appliedManual = requests.find(request => request.path === "/api/iptv/import/apply");
assert(appliedManual, "Manual apply must be called");
assert.equal(appliedManual.body.previewId, "manual-preview");
assert.equal(appliedManual.body.fingerprint, "manual-fingerprint");
assert.equal(appliedManual.body.selected.length, 1);
assert.equal(appliedManual.body.selected[0].channelKey, "manual@main");
assert.equal(appliedManual.body.selected[0].streamId, "manual-stream");
assert.equal(appliedManual.body.selected[0].url, "https://cdn.example/manual.m3u8");

const channelA = {
    key: "a@main", id: "a", feedId: "main", name: "Alpha", language: "eng", origin: "MANUAL",
    advertising: "UNKNOWN", description: "", sourceUrl: null, logoUrl: null, notes: "", favorite: false,
    streams: [{id: "a-stream", url: "https://cdn.example/a.m3u8", format: "HLS", label: "360p", approved: false, availability: "UNCHECKED", check: null}],
};
const channelB = {
    key: "b@main", id: "b", feedId: "main", name: "Beta", language: "eng", origin: "MANUAL",
    advertising: "UNKNOWN", description: "", sourceUrl: null, logoUrl: null, notes: "", favorite: false,
    streams: [
        {id: "b-stream", url: "https://cdn.example/b.m3u8", format: "HLS", label: "360p", approved: false, availability: "UNCHECKED", check: null},
        {id: "b-stream-hd", url: "https://cdn.example/b-hd.m3u8", format: "HLS", label: "720p", approved: false, availability: "UNCHECKED", check: null},
    ],
};
const m3uPreview = {
    previewId: "m3u-preview", kind: "M3U", fingerprint: "m3u-fingerprint", expiresAtMs: 1000,
    channels: [channelA, channelB], changes: [], issues: [],
};
vm.runInContext(`iptvImportData = ${JSON.stringify(m3uPreview)}; renderIptvImportPreview();`, context);
assert(byId("iptvImportSummary").textContent.includes("каналов 2, потоков 3"), "Two channels with 1+2 streams must total 3");
vm.runInContext("iptvImportCheckboxes[0].checked = true; iptvImportCheckboxes[1].checked = false;", context);
requests.length = 0;
await byId("iptvImportApply").click();
await flush(); await flush();
const appliedM3u = requests.find(request => request.path === "/api/iptv/import/apply");
assert(appliedM3u, "M3U apply must be called");
assert.equal(appliedM3u.body.previewId, "m3u-preview");
assert.equal(appliedM3u.body.fingerprint, "m3u-fingerprint");
assert.equal(appliedM3u.body.selected.length, 1);
assert.equal(appliedM3u.body.selected[0].channelKey, "a@main");
assert.equal(appliedM3u.body.selected[0].streamId, "a-stream");
assert.equal(appliedM3u.body.selected[0].url, "https://cdn.example/a.m3u8");
assert(!requests.some(request => request.path === "/api/iptv/approve" || request.path === "/api/iptv/play"));
await byId("iptvImportCancelAll").click();
assert(requests.some(request => request.path === "/api/iptv/import/cancel-preview"));
await byId("iptvReload").click();
await flush(); await flush();
assert(requests.some(request => request.path === "/api/iptv/reload" && request.body.idempotencyKey));
console.log("PASS: manual/M3U preview and selected apply, stream total 3, cancel/reload API, no automatic approval/playback, safe import strings (synthetic, no browser/device)");
