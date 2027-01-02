'use strict';
// The web view's page: what's on the TV, its remote, and the Live TV panel. Talks only to the app that served it.

const $ = (id) => document.getElementById(id);
const PAGE = 150;
const SEPARATOR_ICONS = {
  star: '⭐', tv: '📺', news: '📰', sports: '⚽', movies: '🎬', series: '🎭', music: '🎵', kids: '🧸', documentary: '🔬',
  world: '🌍', comedy: '😀', food: '🍽️', home: '🏠', shopping: '🛒', cars: '🚗', travel: '✈️', radio: '📻', flag: '🏁', heart: '❤️',
};

let state = null;       // the last answer of /api/state
let group = null;       // the group on screen
let others = false;     // the groups and channels hidden on the TV, instead of its own; asked for only once their tab is pressed
let query = '';         // looked for in every group; without it the group is on screen
let catchupOnly = false;
let rows = [];          // the channels loaded so far
let total = 0;
let listTicket = 0;     // an answer for a list no longer wanted is dropped
let loading = false;

// ---------------------------------------------------------------- talking to the box

/** Every request carries this header: another website can't add it, so it can't use the remote. */
async function api(path, params = {}, method = 'GET') {
  const search = new URLSearchParams(Object.entries(params).filter(([, v]) => v !== null && v !== undefined));
  const answer = await fetch(`api/${path}?${search}`, { method, headers: { 'X-Nuvio-Web': '1' }, cache: 'no-store' });
  const body = await answer.json().catch(() => ({}));
  if (!answer.ok) throw new Error(body.error || `The box answered ${answer.status}`);
  return body;
}

function el(tag, className, text) {
  const e = document.createElement(tag);
  if (className) e.className = className;
  if (text !== undefined && text !== null) e.textContent = text;
  return e;
}

/** Small choices kept in this browser (not in a private window). */
function keptSetting(name) { try { return localStorage.getItem(name); } catch (e) { return null; } }
function keepSetting(name, value) { try { localStorage.setItem(name, value); } catch (e) { /* only for now */ } }

let toastTimer = 0;
function toast(text) {
  $('toast').textContent = text;
  $('toast').classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => $('toast').classList.remove('show'), 4500);
}

const clock = (ms) => new Date(ms).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', hour12: state ? !state.use24h : false });

// ---------------------------------------------------------------- picture

let shotBusy = false;
let shotAgain = false;
let shotUrl = null;

// Whether someone is here: with the TV off, a channel goes on for as long as this page is used or plays it.
let usedAt = Date.now();
for (const what of ['pointerdown', 'pointermove', 'keydown', 'wheel', 'touchmove', 'input']) addEventListener(what, () => { usedAt = Date.now(); }, { capture: true, passive: true });
const idleSeconds = () => (streaming && !$('video').paused ? 0 : Math.round((Date.now() - usedAt) / 1000));

/** A new picture of the TV. Asked for again while one is on its way: one more follows it. */
async function takeShot(quiet) {
  if (streaming || (quiet && !$('asleep').hidden)) return;
  if (shotBusy) { shotAgain = true; return; }
  shotBusy = true;
  $('refresh').disabled = true;
  try {
    const answer = await fetch(`api/shot.jpg?t=${Date.now()}`, { headers: { 'X-Nuvio-Web': '1' }, cache: 'no-store' });
    if (!answer.ok) throw new Error((await answer.json().catch(() => ({}))).error || 'No picture from the box');
    const old = shotUrl;
    shotUrl = URL.createObjectURL(await answer.blob());
    $('shot').src = shotUrl;
    if (old) URL.revokeObjectURL(old);
    if (!streaming) { $('shot').hidden = false; $('stage-note').hidden = true; }
    stageStatus(`Picture taken at ${new Date().toLocaleTimeString()}`);
  } catch (e) {
    if (!quiet) stageStatus(e.message);
    if ($('shot').hidden) $('stage-note').textContent = e.message;
  } finally {
    shotBusy = false;
    $('refresh').disabled = streaming;
    if (shotAgain) { shotAgain = false; takeShot(true); }
  }
}

function stageStatus(text) { $('stage-status').textContent = text || ''; }

let shotTimer = 0;
/** After a key or another channel: once the TV has had time to show it. */
function shotSoon(ms) { clearTimeout(shotTimer); shotTimer = setTimeout(() => takeShot(true), ms); }

// ---------------------------------------------------------------- stream

let streaming = false;
let player = null;
let retryTimer = 0;
let failures = 0;

const NO_PICTURE_S = 12;

const canPlay = (type) => !!(window.MediaSource || window.ManagedMediaSource) &&
  (window.MediaSource || window.ManagedMediaSource).isTypeSupported(type);
const VIDEO = { h264: 'video/mp4; codecs="avc1.640028"', hevc: 'video/mp4; codecs="hvc1.1.6.L120.90"' };
const AUDIO = { aac: 'audio/mp4; codecs="mp4a.40.2"', mp3: 'audio/mpeg', ac3: 'audio/mp4; codecs="ac-3"', eac3: 'audio/mp4; codecs="ec-3"' };
const NAMES = { h264: 'H.264', hevc: 'HEVC', mpeg2: 'MPEG-2', aac: 'AAC', mp3: 'MP3', mp2: 'MPEG audio (layer 2)', ac3: 'Dolby Digital (AC-3)', eac3: 'Dolby Digital Plus' };

/** Reads the stream from the box and tidies it for the browser (see tidy.js) on its way to the player. */
const TidyLoader = window.mpegts && class extends mpegts.BaseLoader {
  constructor() { super('tidy-loader'); this._needStash = true; this.stop = null; }
  destroy() { if (this.stop) this.abort(); super.destroy(); }
  abort() { if (this.stop) this.stop.abort(); this.stop = null; this._status = mpegts.LoaderStatus.kComplete; }
  async open(source) {
    const stop = new AbortController();
    this.stop = stop;
    this._status = mpegts.LoaderStatus.kConnecting;
    let got = 0;
    try {
      const answer = await fetch(source.url, { cache: 'no-store', signal: stop.signal });
      if (!answer.ok) throw new Error(`The box answered ${answer.status}`);
      const tidy = new Tidy();
      const reader = answer.body.getReader();
      this._status = mpegts.LoaderStatus.kBuffering;
      for (;;) {
        const { done, value } = await reader.read();
        if (stop.signal.aborted) return;
        if (done) break;
        const chunk = tidy.push(value);
        if (!chunk.length) continue;
        const at = got;
        got += chunk.length;
        if (this._onDataArrival) this._onDataArrival(chunk.buffer, at, got);
      }
      this._status = mpegts.LoaderStatus.kComplete;
      if (this._onComplete) this._onComplete(0, got - 1);
    } catch (e) {
      if (stop.signal.aborted) return;
      this._status = mpegts.LoaderStatus.kError;
      if (this._onError) this._onError(mpegts.LoaderErrors.EXCEPTION, { code: -1, msg: e.message });
    }
  }
};

// Which player: mpegts.js starts sooner and copes with more channels; the browser's own reads the stream as HLS.
const canMpegts = !!window.mpegts && mpegts.isSupported();
const canNative = !!$('video').canPlayType('application/vnd.apple.mpegurl');
function kind() {
  const pick = $('player').value;
  if (pick === 'native') return canNative ? 'native' : null;
  if (pick === 'mpegts') return canMpegts ? 'mpegts' : null;
  return turnedTo || (canMpegts ? 'mpegts' : canNative ? 'native' : null);
}
$('player').value = keptSetting('player') || 'auto';
if (!$('player').value) $('player').value = 'auto';
if (!canNative) document.querySelector('#player [value=native]').textContent += ' — not in this browser';
if (!canMpegts) document.querySelector('#player [value=mpegts]').textContent += ' — not in this browser';
$('player').onchange = () => {
  keepSetting('player', $('player').value);
  turnedTo = null; strikes = 0;
  if (streaming) { stopStream(' '); startStream(); }
};

// Automatic goes to the other player when one gets nowhere. What a browser says it can play isn't always so on a phone.
let turnedTo = null;
let strikes = 0;
const automatic = () => $('player').value === 'auto' && canMpegts && canNative;

/** The player got nowhere, or stopped: again, with the other one after two times without a picture. The box keeps why in its log. */
function failed(why, played, quiet) {
  failures++;
  strikes = played ? 0 : strikes + (quiet ? 2 : 1);
  api('trouble', { with: kind(), why: `${why}`.slice(0, 160), played: played ? 1 : 0 }, 'POST').catch(() => {});
  if (strikes >= 2 && automatic()) { turnedTo = kind() === 'native' ? 'mpegts' : 'native'; strikes = 0; return retry('That didn\'t work here. Trying the other player…', 300); }
  retry(`Reconnecting… (${why})`);
}

function startStream() {
  if (!kind()) { stageStatus('This browser can\'t play a live stream. Try one of the apps below.'); $('elsewhere').open = true; return; }
  streaming = true;
  failures = 0;
  $('stream').textContent = 'Stop stream';
  $('refresh').disabled = true;
  drawAsleep();
  connect();
}

function stopStream(why) {
  streaming = false;
  clearTimeout(retryTimer);
  drop();
  $('video').hidden = true;
  $('radio').hidden = true;
  $('stream').textContent = 'Stream';
  $('refresh').disabled = false;
  $('shot').hidden = !shotUrl;
  $('stage-note').hidden = !!shotUrl;
  stageStatus(why || '');
  drawAsleep();
  if (!why) takeShot(true);
}

function drop() {
  if (!player) return;
  const old = player;
  player = null;
  if (old.native) { old.close(); return; }
  try { old.pause(); old.unload(); old.detachMediaElement(); old.destroy(); } catch (e) { /* already gone */ }
}

async function connect() {
  clearTimeout(retryTimer);
  drop();
  $('radio').hidden = true;
  if (!streaming) return;
  let s;
  try { s = (await api('state')).stream; } catch (e) { return retry(e.message); }
  if (!streaming) return;
  if (s && s.recording) return stopStream(s.why);
  if (!s || !s.ready) return retry(s && s.why ? s.why : 'Waiting for the channel…');
  const video = $('video');
  const native = kind() === 'native';
  const can = (type) => !!type && (native ? !!video.canPlayType(type) : canPlay(type));
  // Radio: there's no picture to wait for.
  const radio = !s.video;
  if (!radio && !can(VIDEO[s.video])) return stopStream(`This channel's video is ${NAMES[s.video] || s.video}, which this browser can't play. The picture can still be refreshed.`);
  const plays = !!s.audio && can(AUDIO[s.audio]);
  // Sound this browser doesn't have is made into AAC on the box, where it can.
  const sound = !s.audio ? '0' : plays ? '1' : s.aac ? 'aac' : '0';
  if (radio && sound === '0') return stopStream(`This channel's sound is ${NAMES[s.audio] || s.audio}, which this browser can't play.`);
  $('shot').hidden = true;
  $('stage-note').hidden = false;
  $('stage-note').textContent = 'Starting…';
  let played = false;
  const started = () => {
    if (player !== mine) return;
    played = true;
    failures = 0;
    video.hidden = false;
    $('stage-note').hidden = true;
    $('radio').hidden = !radio;
    $('radio-name').textContent = (state && state.channel && state.channel.name) || '';
    stageStatus(sound === 'aac' ? `Streaming from the TV's playback, with its ${NAMES[s.audio] || s.audio} sound converted for this browser.`
      : !s.audio || sound === '1' ? 'Streaming from the TV\'s playback.'
        : `Streaming without sound: this channel's sound is ${NAMES[s.audio] || s.audio}, which this browser can't play.`);
  };
  let mine;
  // Not closed from inside its own event: it still has more to say then.
  const over = (then) => setTimeout(() => { if (player === mine) then(); }, 0);
  video.addEventListener('playing', started, { once: true });
  // Neither a picture nor an error: some phones' decoders just keep quiet.
  setTimeout(() => { if (player === mine && !played && streaming) { video.removeEventListener('playing', started); failed(`no picture after ${NO_PICTURE_S} seconds, state ${video.readyState}`, false, true); } }, NO_PICTURE_S * 1000);
  if (native) {
    const broke = () => over(() => failed((video.error && video.error.message) || 'the player stopped', played));
    mine = { native: true, format: s.video + s.audio, close: () => { video.removeEventListener('error', broke); video.removeEventListener('ended', broke); video.pause(); video.removeAttribute('src'); video.load(); } };
    player = mine;
    video.addEventListener('error', broke);
    video.addEventListener('ended', broke);
    video.hidden = false; // some phones don't load one that isn't on the page
    video.src = new URL(`live.m3u8?audio=${sound}&t=${Date.now()}`, location.href).href;
    begin(video, () => player === mine);
    return;
  }
  // The iPhone's kind of player needs to know that it won't be sent on to another screen.
  if (!window.MediaSource) video.disableRemotePlayback = true;
  mine = mpegts.createPlayer(
    { type: 'mpegts', isLive: true, ...(radio ? { hasVideo: false, hasAudio: true } : {}), url: new URL(`stream.ts?audio=${sound}&t=${Date.now()}`, location.href).href },
    { enableWorker: false, customLoader: TidyLoader, lazyLoad: false, autoCleanupSourceBuffer: true, autoCleanupMaxBackwardDuration: 60, autoCleanupMinBackwardDuration: 30, enableStashBuffer: true, stashInitialSize: 128 * 1024 },
  );
  player = mine;
  mine.on(mpegts.Events.ERROR, (type, detail, info) => over(() => failed([detail || type, info && info.msg].filter(Boolean).join(': '), played)));
  mine.on(mpegts.Events.LOADING_COMPLETE, () => over(() => retry('The channel changed, following it…', 300)));
  mine.attachMediaElement(video);
  video.hidden = true;
  mine.load();
  begin(video, () => player === mine);
}

function begin(video, current) {
  Promise.resolve(video.play()).catch(() => {
    if (!current()) return;
    // Sound isn't allowed before a click on the page.
    video.muted = true;
    Promise.resolve(video.play()).catch(() => {});
  });
}

function retry(text, ms) {
  drop();
  $('radio').hidden = true;
  if (!streaming) return;
  if (failures > 9) return stopStream('The stream keeps stopping. Try again, or refresh the picture.');
  $('stage-note').hidden = false;
  $('stage-note').textContent = text;
  stageStatus(text);
  clearTimeout(retryTimer);
  retryTimer = setTimeout(connect, ms || 1500);
}

/** A stream that stands still while more has come in: go to where it carries on. */
setInterval(() => {
  const v = $('video');
  if (!player || player.native || v.paused || !v.buffered.length) return;
  const last = v.buffered.length - 1;
  if (v.currentTime < v.buffered.start(last) - 0.1) v.currentTime = v.buffered.start(last) + 0.1;
}, 1500);

$('stream').onclick = () => { const last = goOn(); if (streaming) stopStream(); else if (last) zap(last); else startStream(); };
$('refresh').onclick = () => { peek(); takeShot(false); };

// ---------------------------------------------------------------- video and audio

/** What the TV plays, and how it's played on this page while it streams. Only asked for while it's open. */
async function drawAbout() {
  if (!$('about').open || document.hidden) return;
  let rows;
  try { rows = (await api('info')).rows; } catch (e) { rows = []; }
  const v = $('video');
  if (rows.length && streaming && !v.hidden) {
    const drops = v.getVideoPlaybackQuality ? v.getVideoPlaybackQuality() : null;
    const ahead = v.buffered.length ? v.buffered.end(v.buffered.length - 1) - v.currentTime : 0;
    rows.push({ name: 'On this page', value: [v.videoWidth > 0 && `${v.videoWidth} × ${v.videoHeight}`, kind() === 'native' ? 'browser\'s own player' : 'mpegts.js', `${Math.max(0, Math.round(ahead))} s buffered`,
      drops && drops.droppedVideoFrames > 0 && `${drops.droppedVideoFrames} of ${drops.totalVideoFrames} frames dropped`].filter(Boolean).join(' · ') });
  }
  $('about-rows').replaceChildren(...(rows.length ? rows.flatMap((r) => [el('span', '', r.name), el('b', '', r.value)]) : [el('div', 'empty', 'Nothing is playing on the TV.')]));
}
$('about').addEventListener('toggle', drawAbout);

// ---------------------------------------------------------------- other apps

let doorsText = '';
let playlistUrl = null;

/** The links for other apps: over plain http where that's on, since few of them take the box's own certificate. */
function setLinks() {
  const doors = JSON.stringify([state.http, state.https, state.channel && state.channel.name]);
  if (doors === doorsText) return;
  doorsText = doors;
  const scheme = state.http ? 'http' : state.https ? 'https' : location.protocol.slice(0, -1);
  const port = state.http || state.https;
  const box = port ? `${location.hostname}:${port}` : location.host;
  const ts = `${scheme}://${box}/stream.ts?follow=1`;
  const hls = `${scheme}://${box}/live.m3u8`;
  const android = (more) => `intent://${box}/stream.ts?follow=1#Intent;scheme=${scheme};action=android.intent.action.VIEW;type=video/mp2t;${more}end`;
  const apps = {
    'android-vlc': android('package=org.videolan.vlc;'),
    'android-mx': android('package=com.mxtech.videoplayer.ad;'),
    'android-any': android(''),
    'ios-vlc': `vlc-x-callback://x-callback-url/stream?url=${encodeURIComponent(ts)}`,
    'ios-infuse': `infuse://x-callback-url/play?url=${encodeURIComponent(hls)}`,
    'ios-hls': hls,
  };
  for (const a of document.querySelectorAll('[data-app]')) a.href = apps[a.dataset.app];
  $('url-ts').textContent = ts;
  $('url-hls').textContent = hls;
  $('cmd-wget').textContent = `wget ${scheme === 'https' ? '--no-check-certificate ' : ''}-O live-tv.ts "${scheme}://${box}/stream.ts"`;
  // Made here instead of fetched: Chrome warns about a file that comes over plain http.
  if (playlistUrl) URL.revokeObjectURL(playlistUrl);
  const name = ((state.channel && state.channel.name) || 'Live TV').replace(/[\r\n]/g, ' ');
  playlistUrl = URL.createObjectURL(new Blob([`#EXTM3U\n#EXTINF:-1,${name}\n${ts}\n`], { type: 'audio/x-mpegurl' }));
  $('playlist').href = playlistUrl;
  $('secure').hidden = !state.https;
  $('https-only').hidden = !!state.http || !state.https;
}

{
  for (const b of document.querySelectorAll('[data-copy]')) b.onclick = async () => {
    const from = $(b.dataset.copy);
    // Browsers keep the clipboard from pages on a plain address, so the old way has to do there.
    let done = false;
    try { await navigator.clipboard.writeText(from.textContent); done = true; } catch (e) {
      const range = document.createRange(); range.selectNodeContents(from);
      const picked = getSelection(); picked.removeAllRanges(); picked.addRange(range);
      done = document.execCommand('copy');
      if (done) picked.removeAllRanges();
    }
    toast(done ? 'Copied' : 'Select it and copy it by hand');
  };
}

// ---------------------------------------------------------------- remote

// One request after the other, so a key never goes up before it went down.
let keyQueue = Promise.resolve();
const held = new Set();

function send(key, action) {
  peek();
  keyQueue = keyQueue.then(async () => {
    try {
      await api('key', { key, action }, 'POST');
      if (action !== 'down') shotSoon(450);
    } catch (e) { toast(e.message); }
  });
}

function press(key, button) {
  if (held.has(key)) return;
  held.add(key);
  if (button) button.classList.add('held');
  send(key, 'down');
}

function release(key, button) {
  if (!held.delete(key)) return;
  if (button) button.classList.remove('held');
  send(key, 'up');
}

for (const button of document.querySelectorAll('[data-key]')) {
  const key = button.dataset.key;
  button.addEventListener('pointerdown', (e) => {
    if (e.button) return;
    e.preventDefault();
    try { button.setPointerCapture(e.pointerId); } catch (x) { /* a made-up event */ }
    press(key, button);
  });
  for (const end of ['pointerup', 'pointercancel', 'lostpointercapture']) button.addEventListener(end, () => release(key, button));
  // Enter or Space on a button reached with Tab.
  button.addEventListener('keydown', (e) => { if ((e.key === 'Enter' || e.key === ' ') && !e.repeat) { e.preventDefault(); e.stopPropagation(); press(key, button); } else if (e.key === 'Enter') { e.preventDefault(); e.stopPropagation(); } });
  button.addEventListener('keyup', (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); release(key, button); } });
  button.addEventListener('contextmenu', (e) => e.preventDefault());
}

/** The remote put away, or back beside the picture. Put away whenever the page is opened. The keyboard works either way. */
function showRemote(on, focus) {
  document.body.classList.toggle('no-remote', !on);
  $('remote').hidden = !on;
  $('remote-show').hidden = on;
  if (focus) $(on ? 'remote-hide' : 'remote-show').focus();
}
$('remote-hide').onclick = () => showRemote(false, true);
$('remote-show').onclick = () => showRemote(true, true);
showRemote(false);

const KEYBOARD = { ArrowUp: 'up', ArrowDown: 'down', ArrowLeft: 'left', ArrowRight: 'right', Enter: 'ok', Backspace: 'back', PageUp: 'chup', PageDown: 'chdown' };
const keyboardKey = (e) => (e.ctrlKey || e.metaKey || e.altKey ? null : KEYBOARD[e.key] || (/^[0-9]$/.test(e.key) ? e.key : null));
/** Keys belong to the page itself in the search box, the lists and the video. */
const ownKeys = (t) => t.closest && t.closest('input, select, .list, video, #stage-bar, #about, #elsewhere, #remote-hide, #remote-show, #tabs, #guide-head, #recordings, #ondemand, #sports, dialog');
addEventListener('keydown', (e) => {
  const key = keyboardKey(e);
  if (!key || ownKeys(e.target)) return;
  e.preventDefault();
  if (!e.repeat) press(key, document.querySelector(`[data-key="${key}"]`));
});
addEventListener('keyup', (e) => { const key = keyboardKey(e); if (key) release(key, document.querySelector(`[data-key="${key}"]`)); });
addEventListener('blur', () => { for (const key of [...held]) release(key, document.querySelector(`[data-key="${key}"]`)); });

// ---------------------------------------------------------------- groups and channels

let groupsText = '';

const liveAsk = (more) => ({ others: others ? 1 : null, ...more });
/** The channels on screen: those of the group, or what was found in all of them (its own first). */
const channelsAsk = (more) => api('channels', liveAsk({ group, q: query || null, all: query ? 1 : null, catchup: catchupOnly ? 1 : null, ...more }));

async function loadGroups() {
  const which = others;
  const answer = await api('groups', liveAsk());
  if (which !== others) return;
  $('live-note').textContent = !others ? '' : answer.groups.length ? 'Hidden on the TV. They play, but the box keeps no guide for them.' : 'Nothing is hidden on the TV.';
  const text = JSON.stringify(answer);
  if (text === groupsText) return;
  groupsText = text;
  if (group === null || !answer.groups.some((g) => g.id === group)) group = answer.selected || null;
  const list = $('groups');
  const at = list.scrollTop;
  list.replaceChildren();
  let section = null;
  for (const g of answer.groups) {
    if (g.section && g.section !== section) list.append(el('div', 'section', g.section));
    section = g.section || section;
    const row = el('button', 'row group');
    row.dataset.id = g.id;
    row.append(el('span', 'name', (g.locked ? '🔒 ' : '') + g.title), el('span', 'n', g.count));
    row.onclick = () => {
      if (g.locked) return toast('This group is locked. Open it on the TV with the PIN.');
      group = g.id; query = ''; $('search').value = '';
      markGroup(); loadChannels(true);
    };
    list.append(row);
  }
  list.scrollTop = at;
  markGroup();
}

/** The TV's own channels, or the ones hidden there. Of the tab that's left nothing is kept. */
async function showOthers(on) {
  if (on === others) return;
  others = on;
  for (const b of document.querySelectorAll('[data-live]')) b.setAttribute('aria-selected', String((b.dataset.live === 'other') === on));
  group = null; groupsText = '';
  listTicket++; loading = false; rows = []; total = 0;
  $('groups').replaceChildren(); $('live-note').textContent = ''; $('group-name').textContent = 'Channels'; $('group-count').textContent = '';
  $('channels').replaceChildren(el('div', 'empty', 'Loading…'));
  try {
    await loadGroups();
    if (on !== others) return;
    if (group === null && !query) $('channels').replaceChildren(el('div', 'empty', on ? 'There are no hidden channels.' : 'There are no channels.')); else await loadChannels(true);
  } catch (e) { if (on === others) $('channels').replaceChildren(el('div', 'empty', e.message)); }
}
for (const b of document.querySelectorAll('[data-live]')) b.onclick = () => showOthers(b.dataset.live === 'other');

function markGroup() {
  for (const row of $('groups').querySelectorAll('.group')) row.classList.toggle('on', !query && row.dataset.id === group);
  const on = $('groups').querySelector('.group.on .name');
  $('group-name').textContent = query ? (others ? 'All hidden channels' : 'All channels') : on ? on.textContent : 'Channels';
}

/** The first channels of the group (fresh), or the ones after those already here. */
async function loadChannels(fresh) {
  if ((group === null && !query) || (loading && !fresh)) return;
  const ticket = ++listTicket;
  loading = true;
  const offset = fresh ? 0 : rows.length;
  try {
    const answer = await channelsAsk({ offset, limit: PAGE });
    if (ticket !== listTicket) return;
    total = answer.total;
    if (fresh) { rows = []; $('channels').replaceChildren(); $('channels').scrollTop = 0; }
    rows.push(...answer.channels);
    for (const c of answer.channels) addChannel(c);
    if (rows.length >= total) for (const s of answer.end || []) $('channels').append(separator(s));
    if (!rows.length) $('channels').append(el('div', 'empty', nothing()));
    $('group-count').textContent = total;
    markPlaying();
  } catch (e) {
    if (ticket === listTicket) { if (fresh) $('channels').replaceChildren(el('div', 'empty', e.message)); else toast(e.message); }
  } finally {
    if (ticket === listTicket) loading = false;
  }
}

const nothing = () => (!query ? catchupOnly ? 'No channels with catch-up in this group. Type a name to look in all of them.' : 'No channels in this group.'
  : `No ${others ? 'hidden ' : ''}channels by that name${catchupOnly ? ' with catch-up' : ''}.${others ? '' : ' Those hidden on the TV are under Other Channels.'}`);

function separator(s) {
  const e = el('div', 'sep');
  if (SEPARATOR_ICONS[s.icon]) e.append(el('i', '', SEPARATOR_ICONS[s.icon]));
  e.append(el('span', '', s.text));
  return e;
}

function logo(c) {
  const box = el('span', 'logo', c.name.replace(/^[^:|]*[:|]\s*/, '').slice(0, 1).toUpperCase());
  if (c.logo) {
    const img = new Image();
    img.loading = 'lazy';
    img.alt = '';
    img.onload = () => box.replaceChildren(img);
    img.src = c.logo;
    // A lazy picture only loads once it's in the page.
    img.style.position = 'absolute'; img.style.opacity = '0'; img.style.width = '1px'; img.style.height = '1px';
    img.addEventListener('load', () => img.removeAttribute('style'));
    box.append(img);
  }
  return box;
}

function progress(p) {
  const bar = el('div', 'bar');
  const b = el('b');
  b.style.width = `${Math.max(0, Math.min(100, ((Date.now() + skew - p.start) / Math.max(1, p.stop - p.start)) * 100))}%`;
  bar.append(b);
  return bar;
}

/** The TV's sign for a channel whose past shows can be watched. */
function catchupIcon() {
  const e = el('span', 'catchup');
  e.title = 'Catch-up';
  e.setAttribute('role', 'img');
  e.setAttribute('aria-label', 'Catch-up');
  e.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M4 12a8.5 8.5 0 1 0 2.6-6.1L4 8.4M4 4v4.4h4.4M12.5 8v4.6l3.2 1.9"/></svg>';
  return e;
}

function fillChannel(row, c) {
  row.replaceChildren();
  const pick = el('button', 'pick');
  pick.onclick = () => pickGuide(c.key);
  pick.append(el('span', 'num', c.number), logo(c));
  const mid = el('div', 'mid');
  const name = el('div', 'title');
  name.append(el('span', 'name', c.name));
  if (c.catchup) name.append(catchupIcon());
  if (c.favorite) name.append(el('span', 'star', '★'));
  mid.append(name);
  if (query) mid.append(el('div', 'where', [c.playlist, c.group].filter(Boolean).join(' · ')));
  mid.append(el('div', 'now', c.now ? `${c.now.title} · ${clock(c.now.start)} – ${clock(c.now.stop)}` : others && !query ? c.group : 'No information'));
  if (c.now) mid.append(progress(c.now));
  pick.append(mid);
  if (c.recording) { const d = el('span', 'dot'); d.title = 'Recording'; pick.append(d); }
  row.append(pick, el('span', 'tag'), watchButton(c));
}

/** Changing the TV's channel is a button of its own: a click on the channel only opens its guide. */
function watchButton(c) {
  const b = el('button', 'watch');
  b.title = `Watch ${c.name}`;
  b.setAttribute('aria-label', b.title);
  b.append(el('span', '', '▶'), el('span', 'word', ' Watch'));
  b.onclick = () => zap(c);
  return b;
}

function addChannel(c) {
  for (const s of c.separators || []) $('channels').append(separator(s));
  const row = el('div', 'row channel');
  row.channelKey = c.key;
  fillChannel(row, c);
  $('channels').append(row);
}

/** Nothing is on, with the TV off: the channel that was, to go on with here. */
const goOn = () => (state && state.asleep && state.last && kind() ? state.last : null);
const tvOff = () => !!(state && state.tv && state.tv.on === false);
/** With the TV off, what's picked here is to be watched here. */
function hereToo() { if (tvOff() && !streaming && kind()) startStream(); }

async function zap(c) {
  markPlaying(c.key);
  try {
    await api('zap', { channel: c.key }, 'POST');
    toast(tvOff() ? `Starting ${c.name} here, as the TV is off` : `Switching to ${c.name}`);
    hereToo();
    followTv();
    shotSoon(3000);
    setTimeout(poll, 700);
  } catch (e) { markPlaying(); toast(e.message); }
}

/** The same channel can be in a group of the user's own under another key: the one it was found by there. */
let placed = null;

function markPlaying(key) {
  const now = key || (state && state.channel && state.channel.key);
  const playing = placed && placed.of === now ? placed.key : now;
  for (const row of $('channels').querySelectorAll('.channel')) {
    const on = row.channelKey === now || row.channelKey === playing;
    row.classList.toggle('on', on);
    row.querySelector('.tag').textContent = on ? 'PLAYING' : '';
    row.querySelector('.watch').hidden = on;
    row.classList.toggle('picked', row.channelKey === guideKey);
  }
}

$('channels').addEventListener('scroll', () => {
  const l = $('channels');
  if (rows.length < total && l.scrollTop + l.clientHeight > l.scrollHeight - 600) loadChannels(false);
});
/** What's typed is looked for in every group. Empty again, the group from before is back. */
let searchTimer = 0;
function find() {
  clearTimeout(searchTimer);
  const text = $('search').value.trim();
  if (text === query) return;
  query = text;
  markGroup();
  if (group === null && !query) $('channels').replaceChildren(el('div', 'empty', others ? 'There are no hidden channels.' : 'There are no channels.')); else loadChannels(true);
}
$('search').addEventListener('input', () => { clearTimeout(searchTimer); searchTimer = setTimeout(find, 300); });
$('search').addEventListener('keydown', (e) => { if (e.key === 'Enter') find(); });
$('only-catchup').addEventListener('change', () => { catchupOnly = $('only-catchup').checked; loadChannels(true); });

// ---------------------------------------------------------------- going along with what plays

const QUIET_MS = 15000;
const followed = {};         // for each tab, what it was last put on
let followSoon = 0;          // until then it goes along at once: it was started from this page

const plays = {
  live: () => (state.channel && !state.saved ? state.channel.key : null),
  recordings: () => state.saved || null,
  ondemand: () => (state.ondemand && state.ondemand.id ? [state.ondemand.id, state.ondemand.season, state.ondemand.episode].join(' ') : null),
};
const looking = { live: () => query || $('search').value || catchupOnly, recordings: () => false, ondemand: () => odQuery || $('od-search').value };

/**
 * Puts the open tab on what the TV plays, once for each thing it plays: when the page or the tab is opened, and when the
 * TV goes on to something else. Someone who is busy in the list isn't taken away from it, nor from what they searched for.
 */
function follow(opened) {
  if (!state || !plays[tab] || dialog.open) return;
  const what = plays[tab]();
  if (!what) { if (followed[tab]) followed[tab] = null; return; }
  if (followed[tab] === what || looking[tab]()) return;
  if (followed[tab] !== undefined && !opened && Date.now() > followSoon && Date.now() - usedAt < QUIET_MS) return;
  followed[tab] = what;
  ({ live: followChannel, recordings: followRecording, ondemand: followTitle })[tab](what).catch(() => { followed[tab] = undefined; });
}

/** Scrolls [list], and nothing else, until [row] is in it. */
function reveal(list, row) {
  if (!list || !row) return;
  const l = list.getBoundingClientRect();
  const r = row.getBoundingClientRect();
  if (r.top < l.top || r.bottom > l.bottom) list.scrollTop += r.top - l.top - (l.height - r.height) / 2;
}

async function followChannel(key) {
  const at = await api('place', liveAsk({ channel: key, group }));
  if (plays.live() !== key || at.index === undefined || query || catchupOnly) return;
  placed = { of: key, key: at.key };
  if (guideKey) { followTv(); loadGuide(); }
  if (at.others !== others) await showOthers(at.others);
  if (group !== at.group) { group = at.group; markGroup(); await loadChannels(true); }
  while (rows.length <= at.index && rows.length < total) {
    const had = rows.length;
    await loadChannels(false);
    if (rows.length === had || group !== at.group) break;
  }
  markPlaying();
  if (group !== at.group) return;
  reveal($('groups'), $('groups').querySelector('.group.on'));
  reveal($('channels'), $('channels').querySelectorAll('.channel')[at.index]);
}

/** What's on now moves on: the channels in view get their shows again. */
async function refreshShows() {
  if (document.hidden || !rows.length || loading) return;
  const ticket = listTicket;
  const list = $('channels');
  const all = [...list.querySelectorAll('.channel')];
  const first = Math.max(0, all.findIndex((r) => r.offsetTop + r.offsetHeight > list.scrollTop + list.offsetTop) - 5);
  try {
    const answer = await channelsAsk({ offset: first, limit: 40 });
    if (ticket !== listTicket) return;
    answer.channels.forEach((c, i) => {
      const row = all[first + i];
      if (!row || row.channelKey !== c.key) return;
      const old = rows[first + i];
      rows[first + i] = c;
      if (JSON.stringify(old) !== JSON.stringify(c) || c.now) fillChannel(row, c);
    });
    markPlaying();
  } catch (e) { /* the next time */ }
}

// ---------------------------------------------------------------- keeping up

let skew = 0;
let misses = 0;

/** Whether the TV itself is on, as the box can tell from the HDMI connection. */
function drawTv() {
  const tv = state.tv;
  $('tv').hidden = !tv;
  if (!tv) return;
  const known = tv.on === true || tv.on === false;
  const day = (ms) => new Date(ms).toDateString();
  const since = !known || !tv.since ? '' : day(tv.since) === day(state.time) ? clock(tv.since)
    : `${new Date(tv.since).toLocaleDateString([], { weekday: 'short', day: 'numeric', month: 'short' })}, ${clock(tv.since)}`;
  $('tv').className = `sign ${tv.on === true ? 'on' : tv.on === false ? 'off' : ''}`;
  const text = tv.on === true ? 'TV is on' : tv.on === false ? 'TV is off' : 'TV on or off: not known yet';
  if ($('tv').textContent !== text) $('tv').textContent = text;
  $('tv').title = !known ? 'The box has to see your TV turned off and on once. Some TVs never show it.' : since ? `Since ${since}` : '';
}

let peeking = false;    // the box's own picture is wanted, although the TV is asleep

/** The sleeping TV, in place of the picture: the box stopped the channel because the TV was off. */
function drawAsleep() {
  if (!state || !state.asleep) peeking = false;
  const show = !!state && state.asleep === true && !streaming && !peeking;
  if (!streaming) { const text = goOn() ? `▶ Watch ${state.last.name} here` : 'Stream'; if ($('stream').textContent !== text) $('stream').textContent = text; }
  if (show === !$('asleep').hidden) return;
  $('asleep').hidden = !show;
  if (show) stageStatus('The TV was off for a while, so the box stopped the channel. You can still watch here: go on with it, or pick another one below.');
  else if (!streaming) { stageStatus(''); takeShot(true); }
}

/** The remote is used, or a picture asked for: show what the box shows. */
function peek() { peeking = true; drawAsleep(); }

/** A recording plays from the box's own drive: there's nothing to stream until a channel is on again. */
function drawStream() {
  const recording = !!state.stream.recording;
  if (recording && streaming) stopStream(state.stream.why);
  $('stream').disabled = recording;
  $('stream').title = recording ? state.stream.why : '';
}

/** Whether the hard drive is turning. The box tells it without waking the drive; where it can't, there's no sign. */
function drawDrive() {
  const drive = state.drive;
  $('drive').hidden = !drive;
  if (!drive) return;
  $('drive').className = `sign ${drive.asleep ? 'off' : 'on'}`;
  const text = drive.asleep ? 'Drive asleep' : 'Drive awake';
  if ($('drive').textContent !== text) $('drive').textContent = text;
  $('drive').title = drive.asleep ? 'The hard drive has stopped. It starts by itself when it\'s needed, in a few seconds.' : 'The hard drive is turning. It stops by itself when it hasn\'t been used for a while.';
}

async function poll() {
  try {
    const before = state;
    state = await api('state', { idle: idleSeconds() });
    skew = state.time - Date.now();
    misses = 0;
    $('link').textContent = state.front ? 'Connected' : 'Connected · another app is on the TV';
    $('link').className = 'on';
    // Its own player goes along with another channel, but not with another kind of sound.
    if (player && player.native && state.stream.ready && player.format !== state.stream.video + state.stream.audio) connect();
    setLinks();
    drawTv();
    drawDrive();
    drawAsleep();
    drawStream();
    drawAbout();
    const c = state.channel;
    const film = state.ondemand;
    $('playing-name').textContent = film ? filmName(film) : c ? c.name + (state.paused ? ' · paused' : state.buffering ? ' · loading' : '') : '';
    const changed = !before || (before.channel && before.channel.key) !== (c && c.key) || before.title !== state.title;
    if ((before && before.saved) !== state.saved && recs) drawRecordings();
    if (JSON.stringify(before && before.ondemand) !== JSON.stringify(film)) { drawOdPlaying(); if (!c) loadGuide(); }
    if (changed) { markPlaying(); loadGuide(); if (before) shotSoon(2500); }
    if (!before) { await loadGroups(); await loadChannels(true); takeShot(true); }
    follow();
  } catch (e) {
    if (++misses > 1) { $('link').textContent = 'Not connected'; $('link').className = 'off'; $('tv').hidden = $('drive').hidden = true; }
  }
}

setInterval(() => { if (!document.hidden) poll(); }, 2000);
setInterval(() => { if (!document.hidden) { loadGuide(); refreshShows(); } }, 30000);
setInterval(() => { if (!document.hidden && state) loadGroups().catch(() => {}); }, 60000);
addEventListener('visibilitychange', () => { if (!document.hidden) poll(); });
// The other scripts are there by then.
addEventListener('DOMContentLoaded', poll);
