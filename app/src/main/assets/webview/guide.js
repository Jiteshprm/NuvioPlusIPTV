'use strict';
// The guide of one channel, on the right: the one picked in the list, or else what's on the TV. A click on a show opens
// it in its place: all that's known about it, and what OK on it offers in the TV's own list.

let guideKey = null;      // the channel picked here; null goes along with the TV
let guideText = '';
let guideTicket = 0;
let guideShown = null;    // the channel on screen
let opened = null;        // the show that's open: { channel, start, about }, what's known about it once that has come
let drawn = null;         // the last answer, to draw again from

const playingKey = () => (state && state.channel && state.channel.key) || null;

function pickGuide(key) {
  guideKey = key === playingKey() ? null : key;
  markPlaying();
  loadGuide().then(() => {
    // On a narrow screen it's below the channels.
    if (getComputedStyle($('info-col')).gridColumnStart === '1') $('info-col').scrollIntoView({ behavior: 'smooth', block: 'start' });
  });
}

/** Another channel was put on the TV from here: its guide comes along. */
function followTv() { guideKey = null; followSoon = Date.now() + 10000; }

async function loadGuide() {
  const key = guideKey || playingKey();
  const ticket = ++guideTicket;
  if (!key) { guideShown = null; guideText = ''; $('guide-head').hidden = true; $('guide').replaceChildren(el('div', 'empty', state && state.ondemand ? `The TV is playing ${filmName(state.ondemand)}. Pick a channel from the list to see its guide.` : 'Nothing is playing. Pick a channel from the list to see its guide.')); return; }
  const fresh = key !== guideShown;
  try {
    const answer = await api('guide', { channel: key });
    if (ticket !== guideTicket) return;
    const title = key === playingKey() ? state.title : null;
    const text = JSON.stringify([answer, title, key === playingKey(), Math.floor((Date.now() + skew) / 60000)]);
    if (text === guideText) return;
    guideText = text;
    guideShown = key;
    if (fresh) opened = null;
    drawn = [answer, title];
    drawGuide(answer, title, fresh);
  } catch (e) {
    if (ticket !== guideTicket || !fresh) return;
    guideShown = key; guideText = '';
    $('guide-head').hidden = true;
    $('guide').replaceChildren(el('div', 'empty', state && state.title && key === playingKey() ? `On the TV: ${state.title}` : e.message));
  }
}

const dateName = (ms) => {
  const day = (t) => new Date(t).setHours(12, 0, 0, 0);
  const away = Math.round((day(ms) - day(Date.now() + skew)) / 86400000);
  const date = new Date(ms).toLocaleDateString([], { weekday: 'short', day: 'numeric', month: 'short' });
  return away === 0 ? 'Today' : away === 1 ? 'Tomorrow' : away === -1 ? 'Yesterday' : date;
};
const MARKS = { recording: ['● Recording', 'rec'], recorded: ['Recorded', ''], scheduled: ['● Set', 'rec'], reminder: ['Reminder', ''] };

function drawGuide(g, title, fresh) {
  const now = Date.now() + skew;
  const head = $('guide-head');
  head.hidden = false;
  const mid = el('div', 'mid');
  const on = g.key === playingKey() || guideKey === null;
  const name = el('h2', '', g.name);
  if (g.catchup) name.append(catchupIcon());
  mid.append(name, el('small', '', on ? (title ? `On the TV: ${title}` : 'On the TV') : dots(g.number && String(g.number), g.group)));
  const buttons = el('div', 'buttons');
  if (!on) buttons.append(button('▶ Watch', () => zap(g), 'main'));
  const live = g.shows.find((s) => s.start <= now && s.stop > now);
  // No show to press Record on: it's asked for here.
  if (!live) buttons.append(...recordButtons(g));
  head.replaceChildren(logo(g), mid, buttons);
  if (live) { const line = el('div', 'on-now'); line.append(el('b', '', 'NOW'), el('span', '', `${live.title} · ${clock(live.start)} – ${clock(live.stop)}`)); head.append(line); }
  const list = $('guide');
  const at = list.scrollTop;
  list.replaceChildren();
  let day = null;
  for (const s of g.shows) {
    const d = dateName(s.start);
    if (d !== day) { list.append(el('div', 'date', d)); day = d; }
    list.append(showing(g, s, now));
  }
  if (!g.shows.length) list.append(el('div', 'empty', others && guideKey ? 'There is no guide for this channel: the box doesn\'t keep one for what\'s hidden on the TV.' : 'There is no guide for this channel.'));
  if (fresh) toNow(false); else list.scrollTop = at;
}

/** The guide again, now and once the box has saved what changed; also the channels' red dots. */
function guideAgain() {
  const again = () => { guideText = ''; loadGuide(); };
  again(); setTimeout(again, 1200);
  loadRecordings(); refreshShows();
}

/** Record, or Stop and another end, for a channel without a guide (most radio). */
function recordButtons(g) {
  const run = g.running;
  if (!run) return [button('● Record', () => recordFromNow(g.name, g.name, Date.now() + skew + 3600000, g.extra, async (title, to) => {
    const answer = await api('recordnow', { channel: g.key, title, to }, 'POST');
    toast(answer.message || 'Recording'); guideAgain();
  }), 'red')];
  return [button('■ Stop recording', () => stopRecording(run.id, guideAgain), 'red'), button('Change end', () => changeEnd(run.id, run.title, run.untilStopped ? null : run.stop, guideAgain))];
}

async function stopRecording(id, after) {
  try { await api('recording', { id, do: 'stop' }, 'POST'); toast('Recording stopped. What was recorded is kept.'); after(); } catch (e) { toast(e.message); }
}

function showing(g, s, now) {
  const live = s.start <= now && s.stop > now;
  const open = opened && opened.channel === g.key && opened.start === s.start ? opened : null;
  const row = el('div', `row showing${live ? ' live' : s.stop <= now && !s.replay ? ' gone' : ''}${open ? ' open' : ''}`);
  const top = el('button', 'top');
  top.setAttribute('aria-expanded', String(!!open));
  const mid = el('div', 'mid');
  mid.append(el('div', 'name', s.title));
  if (live) {
    mid.append(el('small', '', dots(s.episode, `${Math.max(0, Math.round((s.stop - now) / 60000))} min left`)), progress(s));
    if (s.description && !open) mid.append(el('p', '', s.description));
  } else if (s.episode) mid.append(el('small', '', s.episode));
  top.append(el('time', '', clock(s.start)), mid);
  if (MARKS[s.mark]) top.append(el('span', `mark ${MARKS[s.mark][1]}`, MARKS[s.mark][0]));
  if (s.replay) top.append(catchupIcon());
  if (live) top.append(el('span', 'badge', 'LIVE'));
  top.onclick = () => openShow(g, s, !!open);
  row.append(top);
  if (open) row.append(more(g, s, open.about));
  return row;
}

/** What's on now, with the one before it still in view. */
function toNow(smooth) {
  const list = $('guide');
  const row = list.querySelector('.live') || [...list.querySelectorAll('.showing')].find((r) => !r.classList.contains('gone') && !r.querySelector('.catchup'));
  if (row) list.scrollTo({ top: Math.max(0, row.offsetTop - 84), behavior: smooth ? 'smooth' : 'auto' });
}

let showTicket = 0;

/** Draws the guide again as it is, with another show open or none. */
function redraw() { if (drawn) { const kept = $('guide').scrollTop; drawGuide(...drawn, false); $('guide').scrollTop = kept; } }

async function openShow(g, s, close) {
  const ticket = ++showTicket;
  opened = close ? null : { channel: g.key, start: s.start, about: null };
  redraw();
  if (close) return;
  await loadShow(g, s, ticket);
  const row = $('guide').querySelector('.open');
  if (row) row.scrollIntoView({ block: 'nearest', behavior: 'smooth' });
}

async function loadShow(g, s, ticket) {
  let x;
  try { x = await api('show', { channel: g.key, start: s.start }); } catch (e) { x = { options: [], description: e.message }; }
  if (ticket !== showTicket || !opened) return;
  opened.about = x;
  redraw();
}

/** What's under an open show: all of its description, and the buttons for what can be done with it. */
function more(g, s, x) {
  const box = el('div', 'more');
  if (!x) { box.append(el('p', '', 'Loading…')); return box; }
  const when = dots(dateName(s.start), `${clock(s.start)} – ${clock(s.stop)}`, g.name);
  box.append(el('small', '', `${clock(s.start)} – ${clock(s.stop)} · ${Math.round((s.stop - s.start) / 60000)} min`), el('p', '', x.description || 'There is no description.'));
  // Schedules are saved a moment after the answer. Its buttons change with it.
  const changed = () => {
    const again = () => { if (opened && opened.start === s.start) loadShow(g, s, showTicket); };
    guideAgain(); again(); setTimeout(again, 1200);
  };
  const act = async (what, more, done) => {
    const answer = await api('act', { channel: g.key, start: s.start, do: what, ...more }, 'POST');
    if (answer.message || done) toast(answer.message || done);
    changed();
  };
  const now = (what, more, done) => () => act(what, more, done).catch((e) => toast(e.message));
  const plays = (what, more) => async () => {
    try { await act(what, more, `Playing ${more && more.title ? more.title : s.title} on the TV`); followTv(); hereToo(); shotSoon(4000); setTimeout(poll, 900); } catch (e) { toast(e.message); }
  };
  const ask = (heading, yes, what, canRepeat) => () => {
    const t = times({ title: s.title, start: s.start, stop: s.stop, canRepeat });
    form(heading, when, t.fields, yes, async () => {
      const picked = t.read();
      await act(what, { title: picked.title, from: picked.start, to: picked.stop, days: picked.days }, what === 'playbetween' ? `Playing ${picked.title} on the TV` : null);
      if (what === 'playbetween') { followTv(); hereToo(); shotSoon(4000); setTimeout(poll, 900); }
    });
  };
  const own = (id) => async () => {
    try { await api('recording', { id, do: 'play' }, 'POST'); toast(`Playing ${s.title} on the TV`); changed(); shotSoon(4000); setTimeout(poll, 900); } catch (e) { toast(e.message); }
  };
  const live = s.start <= Date.now() + skew && s.stop > Date.now() + skew;
  const does = {
    watch: () => () => zap(g),
    copies: (o) => () => pickCopy(g, o.copies),
    play: () => plays('play'),
    recording: (o) => own(o.id),
    stop: (o) => () => stopRecording(o.id, changed),
    end: (o) => () => changeEnd(o.id, o.title, o.untilStopped ? null : o.stop, changed),
    record: () => (live ? () => recordFromNow(s.title, when, s.stop, x.extra, (title, to) => act('record', { title, to })) : x.whole ? now('record') : ask(x.past ? 'Record from catch-up' : 'Record', 'Record', 'record', !x.past)),
    cancel: () => now('cancel'),
    playbetween: () => ask('Play between', 'Play', 'playbetween', false),
    recordbetween: () => ask('Record between', 'Record', 'recordbetween', false),
    find: () => now('find', null, 'Opening it on the TV'),
    remind: () => now('remind'), unremind: () => now('unremind'), bell: () => now('bell'),
  };
  const list = el('div', 'options');
  x.options.forEach((o, i) => {
    if (!does[o.do]) return;
    list.append(button(`${SIGNS[o.do] || ''}${o.label}`, does[o.do](o), ['record', 'recordbetween', 'cancel', 'stop'].includes(o.do) ? 'red' : i === 0 && o.do !== 'find' ? 'main' : ''));
  });
  if (list.children.length) box.append(list);
  return box;
}
const SIGNS = { end: '◷ ', watch: '▶ ', play: '▶ ', playbetween: '▶ ', recording: '▶ ', record: '● ', recordbetween: '● ', cancel: '● ', stop: '■ ' };

/** The same channel from elsewhere, or in another quality. */
function pickCopy(g, copies) {
  const list = el('div', 'channels-of');
  for (const c of copies) {
    const line = el('div', 'line');
    const mid = el('div', 'mid');
    mid.append(el('div', 'name', c.name), el('small', '', c.playlist || ''));
    line.append(logo(c), mid, button('▶ Watch', () => { dialog.close(); zap(c); }, 'main'));
    list.append(line);
  }
  openDialog(g.name, 'Backups', list, closeRow());
  dialog.classList.add('wide');
}
