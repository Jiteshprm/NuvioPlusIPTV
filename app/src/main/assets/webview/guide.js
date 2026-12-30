'use strict';
// The guide of one channel, on the right: the one picked in the list, or else what's on the TV. A click on a show offers
// what OK on it does in the TV's own list.

let guideKey = null;      // the channel picked here; null goes along with the TV
let guideText = '';
let guideTicket = 0;
let guideShown = null;    // the channel on screen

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
function followTv() { guideKey = null; }

async function loadGuide() {
  const key = guideKey || playingKey();
  const ticket = ++guideTicket;
  if (!key) { guideShown = null; guideText = ''; $('guide-head').hidden = true; $('guide').replaceChildren(el('div', 'empty', 'Nothing is playing. Pick a channel from the list to see its guide.')); return; }
  const fresh = key !== guideShown;
  try {
    const answer = await api('guide', { channel: key });
    if (ticket !== guideTicket) return;
    const title = key === playingKey() ? state.title : null;
    const text = JSON.stringify([answer, title, key === playingKey(), Math.floor((Date.now() + skew) / 60000)]);
    if (text === guideText) return;
    guideText = text;
    guideShown = key;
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
  mid.append(el('h2', '', g.name), el('small', '', on ? (title ? `On the TV: ${title}` : 'On the TV') : dots(g.number && String(g.number), g.group)));
  const buttons = el('div', 'buttons');
  if (g.shows.some((s) => s.start <= now && s.stop > now)) buttons.append(button('Now', () => toNow(true)));
  if (!on) buttons.append(button('▶ Watch', () => zap(g), 'main'));
  head.replaceChildren(logo(g), mid, buttons);
  const list = $('guide');
  const at = list.scrollTop;
  list.replaceChildren();
  let day = null;
  for (const s of g.shows) {
    const d = dateName(s.start);
    if (d !== day) { list.append(el('div', 'date', d)); day = d; }
    list.append(showing(g, s, now));
  }
  if (!g.shows.length) list.append(el('div', 'empty', 'There is no guide for this channel.'));
  if (fresh) toNow(false); else list.scrollTop = at;
}

function showing(g, s, now) {
  const live = s.start <= now && s.stop > now;
  const row = el('button', `row showing${live ? ' live' : s.stop <= now && !s.replay ? ' gone' : ''}`);
  const mid = el('div', 'mid');
  mid.append(el('div', 'name', s.title));
  if (live) {
    mid.append(el('small', '', dots(s.episode, `${Math.max(0, Math.round((s.stop - now) / 60000))} min left`)), progress(s));
    if (s.description) mid.append(el('p', '', s.description));
  } else if (s.episode) mid.append(el('small', '', s.episode));
  row.append(el('time', '', clock(s.start)), mid);
  if (MARKS[s.mark]) row.append(el('span', `mark ${MARKS[s.mark][1]}`, MARKS[s.mark][0]));
  if (s.replay) row.append(catchupIcon());
  if (live) row.append(el('span', 'badge', 'LIVE'));
  row.onclick = () => openShow(g, s);
  return row;
}

/** What's on now, with the one before it still in view. */
function toNow(smooth) {
  const list = $('guide');
  const row = list.querySelector('.live') || [...list.querySelectorAll('.showing')].find((r) => !r.classList.contains('gone') && !r.querySelector('.catchup'));
  if (row) list.scrollTo({ top: Math.max(0, row.offsetTop - 84), behavior: smooth ? 'smooth' : 'auto' });
}

let showTicket = 0;

async function openShow(g, s) {
  const ticket = ++showTicket;
  const when = dots(dateName(s.start), `${clock(s.start)} – ${clock(s.stop)}`, g.name);
  openDialog(s.title, when, el('p', '', 'Loading…'));
  let x;
  try { x = await api('show', { channel: g.key, start: s.start }); } catch (e) { x = { options: [], description: e.message }; }
  if (ticket !== showTicket || !dialog.open) return;
  const act = async (what, more, done) => {
    const answer = await api('act', { channel: g.key, start: s.start, do: what, ...more }, 'POST');
    if (answer.message || done) toast(answer.message || done);
    guideText = '';
    // Schedules are saved a moment after the answer.
    loadGuide(); setTimeout(() => { guideText = ''; loadGuide(); }, 1200);
    if (recsOpen) loadRecordings();
  };
  const now = (what, more, done) => () => act(what, more, done).catch((e) => toast(e.message));
  const plays = (what, more) => async () => {
    try { await act(what, more, `Playing ${more && more.title ? more.title : s.title} on the TV`); followTv(); shotSoon(4000); setTimeout(poll, 900); } catch (e) { toast(e.message); }
  };
  const ask = (heading, yes, what, canRepeat) => () => {
    const t = times({ title: s.title, start: s.start, stop: s.stop, canRepeat });
    form(heading, when, t.fields, yes, async () => {
      const picked = t.read();
      await act(what, { title: picked.title, from: picked.start, to: picked.stop, days: picked.days }, what === 'playbetween' ? `Playing ${picked.title} on the TV` : null);
      if (what === 'playbetween') { followTv(); shotSoon(4000); setTimeout(poll, 900); }
    });
  };
  const own = (id, what) => async () => {
    try { await api('recording', { id, do: what }, 'POST'); toast(what === 'play' ? `Playing ${s.title} on the TV` : 'Recording stopped'); guideText = ''; loadGuide(); loadRecordings(); if (what === 'play') { shotSoon(4000); setTimeout(poll, 900); } } catch (e) { toast(e.message); }
  };
  const does = {
    watch: () => () => zap(g),
    copies: (o) => () => pickCopy(g, o.copies),
    play: () => plays('play'),
    recording: (o) => own(o.id, 'play'),
    stop: (o) => own(o.id, 'stop'),
    record: () => (x.whole ? now('record') : ask(x.past ? 'Record from catch-up' : 'Record', 'Record', 'record', !x.past)),
    cancel: () => now('cancel'),
    playbetween: () => ask('Play between', 'Play', 'playbetween', false),
    recordbetween: () => ask('Record between', 'Record', 'recordbetween', false),
    find: () => now('find', null, 'Opening it on the TV'),
    remind: () => now('remind'), unremind: () => now('unremind'), bell: () => now('bell'),
  };
  const list = el('div', 'menu');
  for (const o of x.options) {
    if (!does[o.do]) continue;
    const run = does[o.do](o);
    list.append(button(`${SIGNS[o.do] || ''}${o.label}`, () => { dialog.close(); run(); }, ['record', 'recordbetween', 'cancel', 'stop'].includes(o.do) ? 'red' : ''));
  }
  list.append(button('Close', () => dialog.close()));
  openDialog(s.title, dots(x.episode, when), ...(x.description ? [el('p', '', x.description)] : []), list);
}
const SIGNS = { watch: '▶  ', play: '▶  ', playbetween: '▶  ', recording: '▶  ', record: '●  ', recordbetween: '●  ', cancel: '●  ', stop: '■  ' };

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
