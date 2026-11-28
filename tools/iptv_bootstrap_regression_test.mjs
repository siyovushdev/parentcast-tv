import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const webAssets = new URL('../app/src/main/assets/web/', import.meta.url);
const html = fs.readFileSync(new URL('index.html', webAssets), 'utf8');
const scripts = [...html.matchAll(/<script src="([^"]+)"/g)].map(match => match[1]);
assert(scripts.indexOf('/iptv.js') < scripts.indexOf('/sections.js'), 'IPTV must be ready before saved-page restoration');

function probe(page) {
  const ids = new Map();
  let refreshCalls = 0;
  class Node {
    constructor(tag = 'div') {
      this.tagName = tag.toUpperCase(); this.dataset = {}; this.children = []; this.childNodes = [];
      this.textContent = ''; this.value = ''; this.listeners = []; this.hidden = false; this.disabled = false;
      this.classList = {add() {}, remove() {}, toggle() {}}; this.style = {}; this.attributes = {};
    }
    append(...nodes) { this.children.push(...nodes); this.childNodes = this.children; }
    prepend(...nodes) { this.children.unshift(...nodes); this.childNodes = this.children; }
    before() {}
    after() {}
    insertBefore() {}
    replaceChildren(...nodes) { this.children = [...nodes]; this.childNodes = this.children; }
    remove() {}
    setAttribute(name, value) { this.attributes[name] = String(value); }
    removeAttribute(name) { delete this.attributes[name]; }
    addEventListener(type) { this.listeners.push(type); }
    querySelector() { return new Node(); }
    querySelectorAll() { return []; }
    closest() { return new Node(); }
    scrollIntoView() {}
    get firstChild() { return this.children[0] || new Node(); }
    get lastChild() { return this.children.at(-1) || new Node(); }
    get parentElement() { return new Node(); }
    get content() { return new Node(); }
    get options() { return this.children; }
  }
  function byId(id) {
    if (!ids.has(id)) ids.set(id, new Node());
    return ids.get(id);
  }
  const keys = ['remote', 'play-now', 'iptv', 'queue', 'collections', 'downloads', 'devices', 'home', 'playlist', 'local', 'add-links'];
  const sections = keys.map(key => {
    const node = new Node();
    node.querySelector = selector => {
      const child = new Node();
      if (selector === '[data-section]') child.dataset.section = key;
      return child;
    };
    return node;
  });
  byId('controlSection').querySelectorAll = selector => selector === ':scope > section' ? sections : [];
  const context = vm.createContext({
    byId,
    document: {
      documentElement: new Node(), body: new Node(),
      getElementById: byId,
      querySelector: () => new Node(), querySelectorAll: () => [],
      createElement: tag => new Node(tag), createTextNode: text => ({textContent: text}),
    },
    window: {scrollTo() {}}, device: null, state: null,
    localStorage: {
      getItem: key => key === 'parentcast.family-view.v1' ? JSON.stringify({page, theme: 'light'}) : null,
      setItem() {}, removeItem() {},
    },
    run(fn) {
      if (fn === context.refreshIptvCatalog) refreshCalls++;
      if (typeof fn === 'function') return fn();
    },
    setInterval() {}, setTimeout() {}, clearTimeout() {},
    fetch: async () => ({ok: true, status: 200, text: async () => '{}'}),
  });
  let error = null;
  try {
    for (const src of scripts) {
      if (src === '/sections.js') {
        const productionRefresh = context.refreshIptvCatalog;
        context.refreshIptvCatalog = (...args) => { refreshCalls++; return productionRefresh(...args); };
      }
      vm.runInContext(fs.readFileSync(new URL(src.slice(1), webAssets), 'utf8'), context, {filename: src});
    }
  } catch (caught) {
    error = {name: caught.name, message: caught.message, stack: caught.stack};
  }
  return {
    page, error, refreshCalls, familyPage: vm.runInContext('familyPage', context),
    controlClick: byId('controlSection').listeners.includes('click'),
    themeChange: byId('themeSelect').listeners.includes('change'),
    searchInput: byId('iptvSearch').listeners.includes('input'),
  };
}

const library = probe('library');
assert.equal(library.error, null, JSON.stringify(library));
assert(library.controlClick && library.themeChange);
const iptv = probe('iptv');
assert.equal(iptv.error, null, JSON.stringify(iptv));
assert(iptv.controlClick && iptv.themeChange && iptv.searchInput);
assert.equal(iptv.familyPage, 'iptv');
assert(iptv.refreshCalls > 0, 'Saved IPTV page must trigger the defined catalog refresh');
console.log('PASS: production script order, saved IPTV/library bootstrap, navigation handlers and catalog refresh (synthetic, no browser/network)');
