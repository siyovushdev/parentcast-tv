import fs from 'node:fs';
import assert from 'node:assert/strict';

const webAssets = new URL('../app/src/main/assets/web/', import.meta.url);
const sources = Object.fromEntries(['app.js', 'sections.js', 'experience.js', 'iptv.js'].map(name => [name, fs.readFileSync(new URL(name, webAssets), 'utf8')]));
function part(file, start, end) {
  const source = sources[file];
  const at = source.indexOf(start);
  const until = source.indexOf(end, at + start.length);
  assert(at >= 0 && until > at);
  return source.slice(at, until);
}
const rendering = [
  part('app.js', 'function renderState()', 'function renderPrepared()'),
  part('sections.js', 'function renderFamilyState()', 'function isPlaylistLink('),
  part('experience.js', 'function renderExperience()', 'function initializeExperience()'),
  part('iptv.js', 'function renderIptvLive()', 'function iptvSortedChannels()'),
].join('\n');

function fixture() {
  const elements = new Map();
  const byId = id => {
    if (!elements.has(id)) elements.set(id, {
      hidden: false, disabled: false, textContent: '', dataset: {},
      closest: () => ({hidden: false}),
      querySelectorAll: () => [], querySelector: () => ({disabled: false, textContent: ''}),
    });
    return elements.get(id);
  };
  const item = {videoId: 'video000001', queueItemId: 'q1', title: 'Saved video', durationSeconds: 300, ready: true};
  const state = {
    items: [item], currentIndex: 0, groups: [], currentTitle: item.title,
    intent: 'PLAY', status: 'PLAYING', localPlayback: true,
    positionMs: 42000, durationMs: 300000, bufferedPositionMs: null, updatedAtMs: 0,
    programme: {looseVideoIds: [item.videoId], stopAfterCurrent: true},
    streaming: {current: {mode: 'STREAM_SAVE', percent: 100, height: 720}}, live: null,
  };
  const thumbnails = [];
  const noOp = () => {};
  const context = {
    state, byId, statusNames: {PLAYING: 'Идёт просмотр'}, currentThumbnailId: null,
    iptvCatalog: {channels: [{key: 'channel@SD', name: 'Approved live channel'}]}, iptvManaging: false, iptvPlayingChannel: null,
    document: {querySelectorAll: () => []},
    resumeTime: x => String(x), formatDuration: x => String(x), storageSize: x => String(x),
    appendVideoThumbnail: (_container, id) => thumbnails.push(id),
    renderQueue: noOp, renderPrepared: noOp, renderTimeline: noOp, updateSelectionControls: noOp,
    programmeData: () => state.programme, programmeItem: id => state.items.find(item => item.videoId === id),
    nextProgrammeItem: () => null, nextProgrammeGroup: () => null, videoReady: item => item.ready,
    videoCanWatch: () => true, experienceBusy: false, programmeEditor: null,
    updateExperienceRows: noOp, updateSelectionToolbar: noOp, renderChildSettings: noOp,
    renderProgrammeHistory: noOp, renderOnlineQueue: noOp, syncImportFlow: noOp,
    updateSingleVideoActions: noOp, renderIptvCatalog: noOp,
  };
  function render(liveMode) {
    Object.assign(state, {
      currentTitle: liveMode ? 'channel@SD' : item.title,
      intent: liveMode ? 'STOP' : 'PLAY', localPlayback: !liveMode,
      live: liveMode ? {channelKey: 'channel@SD', streamId: 'approved', intent: 'PLAY', status: 'PLAYING', diagnostics: '', error: null} : null,
    });
    new Function(...Object.keys(context), rendering + '\nrenderState();')(...Object.values(context));
    return {
      title: byId('currentTitle').textContent,
      liveHidden: byId('iptvLive').hidden,
      timelineHidden: byId('playbackTimeline').hidden,
      streamingProgress: byId('streamingProgressText').textContent,
      streamingProgressHidden: byId('streamingProgressText').hidden,
      nextText: byId('nowNext').textContent,
      stopAfterDisabled: byId('stopAfterCurrent').disabled,
      bookmarksDisabled: byId('currentBookmarks').disabled,
      thumbnails: thumbnails.slice(),
    };
  }
  return {render, thumbnails};
}

const probe = fixture();
const video = probe.render(false);
assert.equal(video.title, 'Saved video');
assert(video.streamingProgress.includes('Сохранено для офлайн-просмотра'));
assert(video.streamingProgress.includes('100% данных'));
assert.equal(video.streamingProgressHidden, false);
assert.equal(video.nextText, 'Далее: остановка');
assert.equal(video.stopAfterDisabled, false);
assert.equal(video.bookmarksDisabled, false);
assert.deepEqual(video.thumbnails, ['video000001']);

const live = probe.render(true);
assert.equal(live.title, 'Approved live channel');
assert.equal(live.liveHidden, false);
assert.equal(live.timelineHidden, true);
assert.equal(live.streamingProgressHidden, true);
assert.equal(live.streamingProgress, '');
assert.notEqual(live.nextText, 'Далее: остановка');
assert(live.nextText.includes('Прежняя видеопозиция сохранена'));
assert.equal(live.stopAfterDisabled, true);
assert.equal(live.bookmarksDisabled, true);
assert.deepEqual(live.thumbnails, ['video000001'], 'Live must not request a new video thumbnail');

const returned = probe.render(false);
assert.equal(returned.title, 'Saved video');
assert.equal(returned.streamingProgressHidden, false);
assert(returned.streamingProgress.includes('100% данных'));
assert.equal(returned.nextText, 'Далее: остановка');
assert.equal(returned.stopAfterDisabled, false);
assert.equal(returned.bookmarksDisabled, false);
assert(returned.thumbnails.at(-1) === 'video000001', 'Video thumbnail must be restored on return');
console.log('PASS: joint production render video→live→video hides live-inapplicable video widgets and restores video metadata (synthetic, no browser)');
