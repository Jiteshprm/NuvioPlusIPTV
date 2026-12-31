'use strict';
// The Recordings tab: the same as the Recordings page on the TV. Recording now on top, then Recorded, Scheduled and
// Series. Everything is done by the app on the box; this only shows it and asks.

let recs = null;             // the last answer of /api/recordings
let recsText = '';
let recTab = keptSetting('rec-tab') || 'recorded';
let showKey = null;          // the title open on the right
let recsOpen = false;
let recsTicket = 0;

// ---------------------------------------------------------------- Live TV | Recordings | On Demand | Sports

const PARTS = { live: 'panel', recordings: 'recordings', ondemand: 'ondemand', sports: 'sports' };
let tab = 'live';

function openTab(name) {
  tab = PARTS[name] ? name : 'live';
  recsOpen = tab === 'recordings';
  for (const [t, part] of Object.entries(PARTS)) {
    $(part).hidden = t !== tab;
    $(`tab-${t}`).setAttribute('aria-selected', String(t === tab));
  }
  keepSetting('tab', tab);
  if (recsOpen) loadRecordings(true);
  if (tab === 'ondemand') openOnDemand();
  if (tab === 'sports') openSports();
  follow(true);
}
for (const t of Object.keys(PARTS)) $(`tab-${t}`).onclick = () => openTab(t);

const isPlaying = (r) => !!state && !!state.saved && state.saved === r.id;
const playingTag = () => el('span', 'tag', 'PLAYING');

/** The recording the TV plays, open on the right. */
async function followRecording(id) {
  if (!recs || !findRecording(id)) await loadRecordings();
  if (!recs || plays.recordings() !== id) return;
  const show = recs.shows.find((s) => s.episodes.some((r) => r.id === id));
  if (show) { recTab = 'recorded'; showKey = show.key; }
  drawRecordings();
  if (!show) return;
  const [list, detail] = $('rec-body').children;
  reveal(list, list.querySelector('.on'));
  reveal(detail, detail.querySelector('.line.playing'));
}

async function loadRecordings(opened) {
  const ticket = ++recsTicket;
  try {
    const answer = await api('recordings', { opened: opened ? 1 : null });
    if (ticket !== recsTicket) return;
    const text = JSON.stringify(answer);
    if (text === recsText) return;
    recsText = text;
    recs = answer;
    drawRecordings();
  } catch (e) {
    if (ticket === recsTicket && !recs) $('rec-body').replaceChildren(el('div', 'empty', e.message));
  }
}

/** Asks the box to do something with a recording, and shows how things are after it. */
async function act(path, params, done) {
  try {
    const answer = await api(path, params, 'POST');
    if (answer.message || done) toast(answer.message || done);
    await loadRecordings();
    // Schedules are saved a moment after the answer.
    setTimeout(loadRecordings, 1200);
    return true;
  } catch (e) { toast(e.message); return false; }
}

async function play(r, what) {
  // Its file is on the box: the page has nothing to stream while it plays.
  if (what !== 'live' && streaming) stopStream('The TV plays a recording now.');
  if (await act('recording', { id: r.id, do: what }, what === 'live' ? `Switching to ${r.channel}` : `Playing ${r.title} on the TV`)) { shotSoon(3500); setTimeout(poll, 900); }
}

// ---------------------------------------------------------------- what it looks like

const TABS = ['recorded', 'scheduled', 'series'];
const EMPTY = {
  recorded: 'Nothing recorded yet. Press Record on the TV, or New recording here.',
  scheduled: 'Nothing is set to record.',
  series: 'No series are set to record. On the TV, choose Record series on a show in the guide.',
};
const dots = (...parts) => parts.filter(Boolean).join(' · ');
const button = (text, onclick, className) => { const b = el('button', className, text); b.onclick = onclick; return b; };
const dayName = (ms) => {
  const day = (t) => { const d = new Date(t); d.setHours(12, 0, 0, 0); return Math.round(d / 86400000); };
  const away = day(ms) - day(Date.now() + skew);
  const date = new Date(ms).toLocaleDateString([], { weekday: 'long', day: 'numeric', month: 'long' });
  return away === 0 ? `Today · ${date}` : away === 1 ? `Tomorrow · ${date}` : away === -1 ? `Yesterday · ${date}` : date;
};

function picture(x, title) {
  const box = el('span', 'poster', (title || '?').trim().slice(0, 1).toUpperCase());
  const load = (src, logoOnly) => {
    const img = new Image();
    img.alt = '';
    img.referrerPolicy = 'no-referrer';
    img.onload = () => { box.classList.toggle('logo-only', logoOnly); box.replaceChildren(img); };
    if (!logoOnly && x.logo) img.onerror = () => load(x.logo, true);
    img.src = src;
  };
  if (x.poster) load(x.poster, false); else if (x.logo) load(x.logo, true);
  return box;
}

const seen = (r) => (r.watched ? '✓ Watched' : r.resume && r.seconds ? `${Math.max(1, Math.round((r.seconds * 1000 - r.resume) / 60000))} min left` : null);
function bar(part) {
  const box = el('div', 'bar');
  const b = el('b');
  b.style.width = `${Math.max(0, Math.min(1, part || 0)) * 100}%`;
  box.append(b);
  return box;
}

function drawRecordings() {
  const counts = { recorded: recs.recorded, scheduled: recs.scheduled.length, series: recs.rules.length };
  for (const b of document.querySelectorAll('[data-rec]')) {
    b.querySelector('.n').textContent = counts[b.dataset.rec] || '';
    b.setAttribute('aria-selected', String(b.dataset.rec === recTab));
  }
  $('rec-free').textContent = recs.free || '';
  $('rec-dot').hidden = !recs.now.length;
  $('rec-now').replaceChildren(...recs.now.map(strip));

  // Drawn again when something changed: the lists stay where they were.
  const body = $('rec-body');
  const places = [...body.children].map((c) => c.scrollTop);
  const focused = body.contains(document.activeElement) ? [...body.querySelectorAll('button')].indexOf(document.activeElement) : -1;
  body.classList.toggle('two', recTab === 'recorded' && recs.shows.length > 0);
  if (!counts[recTab]) body.replaceChildren(el('div', 'card empty', EMPTY[recTab]));
  else if (recTab === 'recorded') body.replaceChildren(...drawRecorded());
  else body.replaceChildren(recTab === 'scheduled' ? drawScheduled() : drawRules());
  [...body.children].forEach((c, i) => { c.scrollTop = places[i] || 0; });
  if (focused >= 0) { const b = body.querySelectorAll('button')[focused]; if (b) b.focus({ preventScroll: true }); }
}

/** Recording now: what, until when, how far, and Watch, Live and Stop. */
function strip(r) {
  const box = el('div', 'strip');
  const what = el('div', 'what');
  what.append(el('b', '', dots(r.title, r.episode)));
  what.append(el('small', '', dots(r.channel, r.untilStopped ? `since ${clock(r.start)}, until it's stopped` : `${clock(r.start)} – ${clock(r.stop)}`, r.length ? `${r.length} recorded` : 'Starting…', r.problem)));
  box.append(el('span', 'dot'), what);
  if (isPlaying(r)) box.append(playingTag());
  box.append(bar(r.progress));
  box.append(button('Watch', () => play(r, 'play'), 'main'));
  if (!r.catchup) box.append(button('Live', () => play(r, 'live')));
  if (!r.otherTv && !r.catchup) box.append(button('End time', () => changeEnd(r.id, r.title, r.untilStopped ? null : r.ends)));
  if (!r.otherTv) box.append(button('Stop', () => confirmThen(`Stop recording “${r.title}”?`, 'What\'s recorded so far is kept.', 'Stop recording', () => act('recording', { id: r.id, do: 'stop' }, 'Stopped'))));
  box.append(moreButton(r));
  return box;
}

function moreButton(r) {
  const b = button('⋯', () => recordingMenu(r.id));
  b.title = 'More';
  b.setAttribute('aria-label', `More for ${r.title}`);
  return b;
}

/** The titles on the left, the one picked on the right. */
function drawRecorded() {
  let shown = recs.shows.find((s) => s.key === showKey);
  if (!shown) { shown = recs.shows[0]; showKey = shown.key; }
  const list = el('div', 'card');
  for (const s of recs.shows) {
    const r = s.episodes[0];
    const fresh = s.episodes.filter((e) => !e.watched && !e.resume && !e.failed).length;
    const row = el('button', `row show${s === shown ? ' on' : ''}`);
    const mid = el('div', 'mid');
    mid.append(el('div', 'name', s.title));
    if (s.series) mid.append(el('small', '', dots(`${s.episodes.length} episodes`, fresh && `${fresh} new`)), el('small', '', dots(r.channel, s.size)));
    else {
      mid.append(el('small', '', dots(r.day, r.length)), el('small', r.failed ? 'bad' : '', r.failed ? r.problem : dots(r.channel, r.size)));
      if (r.resume && !r.watched) mid.append(bar(r.resume / 1000 / r.seconds));
    }
    row.append(picture({ poster: s.poster, logo: r.logo }, s.title), mid);
    if (!s.series && r.watched) { const b = el('span', 'badge', '✓'); b.title = 'Watched'; row.append(b); }
    if (s.episodes.some(isPlaying)) row.append(playingTag());
    row.onclick = () => { showKey = s.key; drawRecordings(); $('rec-body').children[1].scrollTop = 0; };
    list.append(row);
  }
  return [list, drawTitle(shown)];
}

function drawTitle(s) {
  const card = el('div', 'card detail');
  const head = el('div', 'head');
  const words = el('div', 'mid');
  const r = s.episodes[0];
  head.append(picture({ poster: s.poster, logo: r.logo }, s.title), words);
  words.append(el('h2', '', s.title));
  const actions = el('div', 'actions');
  if (s.series) {
    const fresh = s.episodes.filter((e) => !e.watched && !e.resume && !e.failed).length;
    words.append(el('div', 'dim', dots(`${s.episodes.length} episodes`, fresh && `${fresh} new`, s.size, r.channel)));
    // Play next: the one you're part-way through, else the oldest not watched yet.
    const byAired = [...s.episodes].filter((e) => !e.failed).sort((a, b) => a.start - b.start);
    const next = byAired.find((e) => e.resume && !e.watched) || byAired.find((e) => !e.watched) || byAired[byAired.length - 1];
    if (next) actions.append(button(`▶ Play next · ${next.episode || next.day}`, () => play(next, 'play'), 'main'));
    actions.append(button('Mark all watched', async () => { for (const e of s.episodes) if (!e.watched && !e.failed) await api('recording', { id: e.id, do: 'watched' }, 'POST').catch(() => {}); loadRecordings(); }));
    actions.append(button('Delete all', () => confirmThen(`Delete all of “${s.title}”?`, `${s.episodes.length} recordings are deleted from the box. This can't be undone.`, 'Delete all', async () => {
      for (const e of s.episodes) if (!await act('recording', { id: e.id, do: 'delete' })) return;
      toast('Deleted');
    })));
    words.append(actions);
    card.append(head, el('h3', '', 'Episodes'));
    for (const e of s.episodes) card.append(episode(e));
    return card;
  }
  if (isPlaying(r)) words.append(playingTag());
  words.append(el('div', 'dim', dots(r.episode, r.day, `${clock(r.start)} – ${clock(r.stop)}`, r.length, r.size)));
  words.append(el('div', 'dim', dots(r.channel, seen(r), r.keep && 'Kept for good', r.otherTv && 'Recorded by another TV')));
  if (r.problem) words.append(el('p', r.failed ? 'bad' : '', r.problem));
  if (r.description) words.append(el('p', '', r.description));
  if (!r.failed) {
    actions.append(button(r.resume && !r.watched ? '▶ Resume on the TV' : '▶ Play on the TV', () => play(r, 'play'), 'main'));
    if (r.resume && !r.watched) actions.append(button('From the beginning', () => play(r, 'start')));
  }
  actions.append(button('Delete', () => askToDelete(r)), moreButton(r));
  words.append(actions);
  card.append(head);
  return card;
}

function episode(r) {
  const line = el('div', `line${isPlaying(r) ? ' playing' : ''}`);
  const mid = el('div', 'mid');
  mid.append(el('div', 'name', r.episode || r.day), el('small', r.failed ? 'bad' : '', r.failed ? r.problem : dots(r.episode && r.day, r.length, r.size, seen(r), r.keep && 'Kept for good')));
  if (r.description) mid.append(el('small', '', r.description));
  if (r.resume && !r.watched) mid.append(bar(r.resume / 1000 / r.seconds));
  line.append(mid);
  if (isPlaying(r)) line.append(playingTag());
  if (!r.failed) line.append(button(r.resume && !r.watched ? '▶ Resume' : '▶ Play', () => play(r, 'play')));
  line.append(moreButton(r));
  return line;
}

/** What's set to record, by day. */
function drawScheduled() {
  const card = el('div', 'card');
  let day = '';
  for (const s of recs.scheduled) {
    const name = dayName(s.start);
    if (name !== day) card.append(el('div', 'day', name));
    day = name;
    const row = el('button', 'row show');
    const mid = el('div', 'mid');
    mid.append(el('div', 'name', dots(s.title, s.episode)), el('small', '', dots(`${clock(s.start)} – ${clock(s.stop)}`, s.channel, s.playlist)));
    if (s.note) mid.append(el('small', '', s.note));
    row.append(picture(s, s.title), mid);
    if (s.badge) row.append(el('span', 'badge', s.badge));
    row.onclick = () => scheduleMenu(s.id);
    card.append(row);
  }
  return card;
}

function drawRules() {
  const card = el('div', 'card');
  for (const r of recs.rules) {
    const row = el('button', 'row show');
    const mid = el('div', 'mid');
    mid.append(el('div', 'name', r.title), el('small', '', dots(r.line, r.channel, r.playlist)));
    if (r.next) mid.append(el('small', '', `Next: ${dayName(r.next).split(' · ')[0]}, ${clock(r.next)}`));
    row.append(picture(r, r.title), mid);
    if (r.kind !== 'series') row.append(el('span', 'badge', r.kind === 'repeat' ? 'Repeats' : 'Keyword'));
    row.onclick = () => ruleMenu(r.id);
    card.append(row);
  }
  return card;
}

for (const b of document.querySelectorAll('[data-rec]')) b.onclick = () => {
  recTab = b.dataset.rec;
  keepSetting('rec-tab', recTab);
  if (recs) { drawRecordings(); for (const c of $('rec-body').children) c.scrollTop = 0; }
};
if (!TABS.includes(recTab)) recTab = 'recorded';

// ---------------------------------------------------------------- dialogs

const dialog = $('dialog');
// A press beside it closes it.
dialog.addEventListener('mousedown', (e) => { if (e.target === dialog) { const b = dialog.getBoundingClientRect(); if (e.clientX < b.left || e.clientX > b.right || e.clientY < b.top || e.clientY > b.bottom) dialog.close(); } });

const closeRow = () => { const end = el('div', 'end'); end.append(button('Close', () => dialog.close())); return end; };

function openDialog(title, detail, ...content) {
  dialog.classList.remove('wide');
  const h = el('h2', '', title);
  h.id = 'dialog-title';
  dialog.replaceChildren(h);
  if (detail) dialog.append(el('p', '', detail));
  dialog.append(...content);
  if (!dialog.open) dialog.showModal();
}

/** [text, what it does] of each choice; it closes first. */
function menu(title, detail, choices) {
  const list = el('div', 'menu');
  for (const c of [...choices.filter(Boolean), ['Close', () => {}]]) list.append(button(c[0], () => { dialog.close(); c[1](); }));
  openDialog(title, detail, list);
}

function confirmThen(title, detail, yes, then) {
  const end = el('div', 'end');
  end.append(button('Cancel', () => dialog.close()), button(yes, () => { dialog.close(); then(); }, 'main'));
  openDialog(title, detail, end);
  end.firstChild.focus();
}

const askToDelete = (r) => confirmThen(`Delete “${dots(r.title, r.episode)}”?`, `${r.recording ? 'It stops recording, and what' : 'What'}'s recorded is deleted from the box. This can't be undone.`, 'Delete', () => act('recording', { id: r.id, do: 'delete' }, 'Deleted'));
const findRecording = (id) => [...recs.now, ...recs.shows.flatMap((s) => s.episodes)].find((r) => r.id === id);

function recordingMenu(id) {
  const r = findRecording(id);
  if (!r) return;
  const change = (what, done) => () => act('recording', { id, do: what }, done);
  menu(dots(r.title, r.episode), r.problem, [
    !r.failed && [r.resume && !r.watched ? 'Resume on the TV' : 'Play on the TV', () => play(r, 'play')],
    !r.failed && r.resume && !r.watched && ['Play from the beginning', () => play(r, 'start')],
    r.recording && !r.otherTv && ['Stop recording', change('stop', 'Stopped')],
    !r.recording && !r.failed && (r.watched ? ['Mark as not watched', change('unwatched')] : ['Mark as watched', change('watched')]),
    !r.recording && !r.failed && !r.otherTv && [r.keep ? 'Keep forever  ✓' : 'Keep forever', change(r.keep ? 'unkeep' : 'keep')],
    ['Information', () => information(r)],
    !r.recording && ['Rename', () => rename(r)],
    ['Delete', () => askToDelete(r)],
  ]);
}

function information(r) {
  const at = (ms) => `${dayName(ms).split(' · ').pop()}, ${clock(ms)}`;
  menu(dots(r.title, r.episode), [
    r.description, `Channel: ${r.channel}`, `Show: ${at(r.start)} – ${clock(r.stop)}`,
    `Recorded: ${at(r.began)}${r.ended ? ` – ${clock(r.ended)}` : ''}`, r.length && `Length: ${r.length}`, r.size && `Size: ${r.size}`,
    r.catchup && 'Saved from catch-up', r.otherTv && 'Recorded by another TV', r.keep && 'Kept for good', r.problem,
  ].filter(Boolean).join('\n'), []);
}

/** A form with [fields]; [save] gives back why it can't be, or nothing. */
function form(title, detail, fields, yes, save) {
  const f = el('form');
  const error = el('p', 'error');
  error.setAttribute('role', 'alert');
  const end = el('div', 'end');
  const cancel = button('Cancel', () => dialog.close());
  cancel.type = 'button';
  const ok = el('button', 'main', yes);
  end.append(cancel, ok);
  f.append(...fields, error, end);
  f.onsubmit = async (e) => {
    e.preventDefault();
    ok.disabled = true;
    error.textContent = '';
    try { await save(); dialog.close(); loadRecordings(); setTimeout(loadRecordings, 1200); } catch (x) { error.textContent = x.message; }
    ok.disabled = false;
  };
  openDialog(title, detail, f);
}

function field(label, input) { const l = el('label', '', label); l.append(input); return l; }
function input(type, value) { const i = el('input'); i.type = type; i.value = value; i.required = true; return i; }

function rename(r) {
  const name = input('text', r.title);
  name.maxLength = 200;
  form('Rename', null, [field('Name', name)], 'Save', () => api('recording', { id: r.id, do: 'rename', title: name.value }, 'POST'));
  name.select();
}

// Days as the box counts them: 1 is Sunday, 7 Saturday.
const WEEK = [[2, 'Mon'], [3, 'Tue'], [4, 'Wed'], [5, 'Thu'], [6, 'Fri'], [7, 'Sat'], [1, 'Sun']];
const REPEATS = { never: [], daily: [1, 2, 3, 4, 5, 6, 7], weekdays: [2, 3, 4, 5, 6], weekends: [1, 7] };
const two = (n) => String(n).padStart(2, '0');

/** Name, day, times and (where it can) the days it repeats on. */
function times({ title, start, stop, days = [], canRepeat = true }) {
  const from = new Date(start);
  const to = new Date(stop);
  const name = input('text', title);
  name.maxLength = 200;
  const date = input('date', `${from.getFullYear()}-${two(from.getMonth() + 1)}-${two(from.getDate())}`);
  const begins = input('time', `${two(from.getHours())}:${two(from.getMinutes())}`);
  const ends = input('time', `${two(to.getHours())}:${two(to.getMinutes())}`);
  const pair = el('div', 'pair');
  pair.append(field('Starts', begins), field('Ends', ends));
  const fields = [field('Name', name), field('Day', date), pair];
  const boxes = [];
  const kind = el('select');
  if (canRepeat) {
    for (const [v, t] of [['never', 'Just once'], ['daily', 'Every day'], ['weekdays', 'Weekdays'], ['weekends', 'Weekends'], ['list', 'On these days']]) { const o = el('option', '', t); o.value = v; kind.append(o); }
    const same = (a) => a.length === days.length && a.every((d) => days.includes(d));
    kind.value = Object.keys(REPEATS).find((k) => same(REPEATS[k])) || 'list';
    const week = el('div', 'days');
    for (const [d, t] of WEEK) {
      const l = el('label'); const c = el('input'); c.type = 'checkbox'; c.value = d; c.checked = days.includes(d);
      l.append(c, el('span', '', t)); week.append(l); boxes.push(c);
    }
    const show = () => { week.hidden = kind.value !== 'list'; };
    kind.onchange = show;
    show();
    fields.push(field('Repeat', kind), week);
  }
  return {
    name, fields,
    read() {
      const pick = (time) => new Date(`${date.value}T${time.value}`).getTime();
      // Times that weren't touched stay as they were, to the second.
      let a = pick(begins); if (Math.floor(start / 60000) === Math.floor(a / 60000)) a = start;
      let b = pick(ends);
      if (!(a > 0) || !(b > 0)) throw new Error('Pick a day and times.');
      if (b <= a) { const next = new Date(b); next.setDate(next.getDate() + 1); b = next.getTime(); }
      if (Math.floor(stop / 60000) === Math.floor(b / 60000)) b = stop;
      const on = !canRepeat ? [] : kind.value === 'list' ? boxes.filter((c) => c.checked).map((c) => c.value) : REPEATS[kind.value];
      if (canRepeat && kind.value === 'list' && !on.length) throw new Error('Pick at least one day.');
      return { title: name.value.trim(), start: a, stop: b, days: on.join(',') };
    },
  };
}

/** Only an end: the next time it's that late. One that isn't touched stays as it is, to the second. */
function ending(stop) {
  const at = new Date(stop);
  const shown = `${two(at.getHours())}:${two(at.getMinutes())}`;
  const ends = input('time', shown);
  return {
    field: field('Ends', ends),
    read() {
      const now = Date.now() + skew;
      if (ends.value === shown && stop > now) return stop;
      const [h, m] = ends.value.split(':').map(Number);
      if (!(h >= 0) || !(m >= 0)) throw new Error('Pick when it ends.');
      const then = new Date(now);
      then.setHours(h, m, 0, 0);
      if (then.getTime() <= now) then.setDate(then.getDate() + 1);
      return then.getTime();
    },
  };
}

/** Another end for a recording that's running. [stop]: the one it has; none when it goes on until it's stopped. */
function changeEnd(id, title, stop, after) {
  const e = ending(stop || Math.ceil((Date.now() + skew) / 3600000) * 3600000);
  form('Change when it ends', stop ? `${title}, until ${clock(stop)} now` : `${title}, until it's stopped`, [e.field], 'Save', async () => {
    const answer = await api('recording', { id, do: 'end', stop: e.read() }, 'POST');
    toast(answer.message || 'Saved');
    if (after) after();
  });
}

/** Records from now, as Record does on the TV. [show]: what's on; [extra]: the minutes the TV's settings add. [save] does it. */
function recordFromNow(title, detail, stop, extra, save) {
  const name = input('text', title);
  name.maxLength = 200;
  const e = ending(stop);
  form('Record now', detail, [field('Name', name), e.field, ...(extra ? [el('p', 'hint', `It goes on ${extra} min longer, as set on the TV.`)] : [])], 'Record', () => save(name.value.trim(), e.read()));
}

function changeSchedule(s, all) {
  const from = all ? s.repeat : s;
  const t = times({ title: from.title, start: from.start, stop: from.stop, days: all ? s.repeat.days : [], canRepeat: all || s.canRepeat });
  form(all ? 'Change all of them' : 'Change recording', s.channel, t.fields, 'Save', async () => {
    const answer = await api('schedule', { id: s.id, do: 'change', ...t.read(), all: all ? 1 : null }, 'POST');
    toast(answer.message || 'Saved');
  });
}

function scheduleMenu(id) {
  const s = recs.scheduled.find((x) => x.id === id);
  if (!s) return;
  menu(dots(s.title, s.episode), dots(s.channel, s.playlist, `${dayName(s.start).split(' · ')[0]}, ${clock(s.start)} – ${clock(s.stop)}`), [
    s.changes && [s.repeat ? 'Change only this one' : 'Change recording', () => changeSchedule(s, false)],
    s.changes && s.repeat && [`Change all (${s.repeat.label})`, () => changeSchedule(s, true)],
    ['Cancel recording', () => act('schedule', { id, do: 'cancel' }, 'Canceled')],
  ]);
}

function ruleMenu(id) {
  const r = recs.rules.find((x) => x.id === id);
  if (!r) return;
  const change = (what, value) => () => act('rule', { id, do: what, value });
  const minutes = (m, usual) => (m < 0 ? `Default (${minutes(usual)})` : m === 0 ? 'Off' : `${m} min`);
  const pick = (title, detail, what, now, choices) => () => menu(title, detail, choices.map(([v, t]) => [t + (v === now ? '  ✓' : ''), change(what, v)]));
  const detail = dots(r.channel, r.playlist, r.line);
  if (r.kind === 'repeat') { menu(r.title, detail, [['Stop repeating', () => confirmThen(`Stop recording “${r.title}”?`, 'The ones already set are canceled. What\'s recorded is kept.', 'Stop repeating', change('stop'))]]); return; }
  const kept = (n) => (n ? `The last ${n}` : 'All of them');
  menu(r.title, detail, [
    [r.kind === 'keyword' ? 'Stop this keyword' : 'Stop recording this series', () => confirmThen(`Stop recording “${r.title}”?`, 'The ones already set are canceled. What\'s recorded is kept.', 'Stop recording', change('stop'))],
    r.kind === 'series' && [`Record: ${r.newOnly ? 'new episodes only' : 'all episodes'}`, change(r.newOnly ? 'all' : 'new')],
    [`Recordings to keep: ${kept(r.keep)}`, pick('Recordings to keep', 'Older ones are deleted, right away and as new ones come.', 'keep', r.keep, [0, 1, 3, 5, 10].map((n) => [n, kept(n)]))],
    [`Start early: ${minutes(r.pre, r.defaultPre)}`, pick('Start early', r.title, 'pre', r.pre, [-1, 0, 1, 2, 5, 10, 15, 30].map((m) => [m, minutes(m, r.defaultPre)]))],
    [`Keep recording after: ${minutes(r.post, r.defaultPost)}`, pick('Keep recording after', r.title, 'post', r.post, [-1, 0, 2, 5, 10, 15, 20, 30, 45, 60].map((m) => [m, minutes(m, r.defaultPost)]))],
  ]);
}

/** New Recording: a channel (what's on the TV, unless another is looked for), then its times. [show]: a game's, filled in. */
function newRecording(show) {
  let channel = show ? show.channel : state && state.channel ? { key: state.channel.key, name: state.channel.name } : null;
  const quarter = 15 * 60000;
  const start = show ? show.start : Math.ceil((Date.now() + skew) / quarter) * quarter;
  const t = times({ title: show ? show.title : '', start, stop: show ? show.stop : start + 4 * quarter });
  t.name.required = false;
  const search = input('search', channel ? channel.name : '');
  search.placeholder = 'Search channels';
  search.required = false;
  const picks = el('div', 'picks');
  picks.hidden = true;
  const chosen = () => { t.name.placeholder = channel ? channel.name : ''; };
  let timer = 0;
  let ticket = 0;
  search.oninput = () => {
    channel = null; chosen();
    clearTimeout(timer);
    const mine = ++ticket;
    timer = setTimeout(async () => {
      const q = search.value.trim();
      if (!q) { picks.hidden = true; return; }
      const answer = await api('channels', { group: '__all__', q, limit: 40 }).catch(() => ({ channels: [] }));
      if (mine !== ticket) return;
      picks.replaceChildren(...answer.channels.map((c) => {
        const b = el('button', 'row'); b.type = 'button';
        b.append(logo(c), el('span', 'name', c.name));
        b.onclick = () => { channel = c; search.value = c.name; picks.hidden = true; chosen(); };
        return b;
      }));
      if (!answer.channels.length) picks.append(el('div', 'empty', 'No channels by that name.'));
      picks.hidden = false;
    }, 250);
  };
  chosen();
  form('New recording', null, [field('Channel', search), picks, ...t.fields], 'Record', async () => {
    if (!channel) throw new Error('Pick a channel from the list.');
    const answer = await api('record', { channel: channel.key, ...t.read() }, 'POST');
    toast(answer.message || 'Set to record');
    recTab = 'scheduled';
    keepSetting('rec-tab', recTab);
    if (recs) drawRecordings();
  });
}
$('rec-new').onclick = () => newRecording();

setInterval(() => { if (!document.hidden && recsOpen) loadRecordings(); }, 5000);
// The dot on the tab says when something is recording, also while Live TV is open.
setInterval(() => { if (!document.hidden && !recsOpen) loadRecordings(); }, 30000);
addEventListener('visibilitychange', () => { if (!document.hidden && recsOpen) loadRecordings(); });
openTab(keptSetting('tab'));
if (!recsOpen) loadRecordings();
