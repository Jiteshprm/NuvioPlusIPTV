'use strict';
// The Sports tab: the games as on the TV's Sports page, and which channels show them.

let sports = null;           // the last answer of /api/sports
let sportsText = '';
let sportsTicket = 0;
let sportsShow = keptSetting('sports-show') === 'all' ? 'all' : 'mine';
let sportsDay = 0;
let sportsKind = '';

function openSports() { drawSportsBar(); loadSports(); }

async function loadSports() {
  const ticket = ++sportsTicket;
  try {
    const answer = await api('sports', { show: sportsShow, day: sportsDay, sport: sportsKind || null });
    if (ticket !== sportsTicket) return;
    const text = JSON.stringify(answer);
    if (text === sportsText) return;
    sportsText = text;
    sports = answer;
    drawSportsBar();
    drawSports();
  } catch (e) {
    if (ticket === sportsTicket && !sports) $('sports-body').replaceChildren(el('div', 'card empty', e.message));
  }
}

const dayOffset = (n) => { const d = new Date(Date.now() + skew); d.setHours(12, 0, 0, 0); d.setDate(d.getDate() + n); return d; };

function drawSportsBar() {
  for (const b of document.querySelectorAll('[data-sports]')) b.setAttribute('aria-selected', String(b.dataset.sports === sportsShow));
  const all = sportsShow === 'all';
  $('sports-day').hidden = $('sports-kind').hidden = !all;
  $('sports-day').replaceChildren(...[-1, 0, 1, 2, 3, 4, 5, 6, 7].map((n) => {
    const o = el('option', '', n === 0 ? 'Today' : n === 1 ? 'Tomorrow' : n === -1 ? 'Yesterday' : dayOffset(n).toLocaleDateString([], { weekday: 'long', day: 'numeric', month: 'short' }));
    o.value = n; o.selected = n === sportsDay;
    return o;
  }));
  const kinds = [{ id: '', name: 'Every sport' }, ...((sports && sports.sports) || [])];
  $('sports-kind').replaceChildren(...kinds.map((k) => { const o = el('option', '', `${k.icon ? `${k.icon} ` : ''}${k.name}`); o.value = k.id; o.selected = k.id === sportsKind; return o; }));
  $('sports-note').textContent = !sports ? 'Loading…' : sports.matching ? 'Looking for channels…' : '';
}

const SECTIONS_OF = { live: 'Live now', week: 'Under way', today: 'Later today', upcoming: 'Coming up', finished: 'Finished' };

function drawSports() {
  const body = $('sports-body');
  if (!sports.sections.length) {
    const why = sports.loading ? 'Getting the games…' : sportsShow === 'all' ? 'No games on this day.'
      : sports.follows ? 'None of your teams or leagues play in the next days.' : 'You don\'t follow any teams or leagues yet. Pick them in Sports on the TV, or look at All games here.';
    body.replaceChildren(el('div', 'card empty', why));
    return;
  }
  body.replaceChildren(...sports.sections.flatMap((s) => {
    const grid = el('div', 'games');
    grid.append(...s.games.map(gameCard));
    return [el('h3', 'part', sportsShow === 'all' && s.name === 'today' ? 'Coming up' : SECTIONS_OF[s.name]), grid];
  }));
}

/** When: the clock of one that's on, its result, or when it starts. */
function gameWhen(g) {
  if (g.state !== 'pre' || !g.time) return g.status || '';
  const away = Math.round((new Date(g.start).setHours(12, 0, 0, 0) - dayOffset(0)) / 86400000);
  return `${away === 0 ? '' : away === 1 ? 'Tomorrow ' : `${new Date(g.start).toLocaleDateString([], { weekday: 'short', day: 'numeric', month: 'short' })} `}${clock(g.start)}`;
}

function crest(t) {
  const box = el('span', 'crest', t.name.slice(0, 1));
  if (t.logo) {
    const img = new Image();
    img.alt = '';
    img.referrerPolicy = 'no-referrer';
    img.onload = () => box.replaceChildren(img);
    img.src = t.logo;
  }
  return box;
}

function teams(g) {
  if (!g.sides.length) return [el('div', 'name', g.title)];
  return g.sides.map((t) => {
    const line = el('div', `team${t.winner ? ' won' : ''}`);
    line.append(crest(t), el('span', 'name', t.name));
    if (t.score) line.append(el('b', 'score', t.score));
    return line;
  });
}

function gameCard(g) {
  const card = el('button', `card game ${g.state}`);
  if (g.sides.length === 2) { card.style.setProperty('--one', g.sides[0].color || 'transparent'); card.style.setProperty('--other', g.sides[1].color || 'transparent'); }
  const top = el('div', 'top');
  top.append(el('span', 'when', gameWhen(g)), el('span', 'league', g.league || ''));
  const on = el('div', 'on', g.channels ? `${g.on}${g.channels > 1 ? ` +${g.channels - 1}` : ''}` : g.state === 'post' ? '' : 'Not found on your channels');
  if (g.playing) on.replaceChildren(el('span', 'tag', 'On the TV'), document.createTextNode(` ${g.on || ''}`));
  card.append(top, ...teams(g), on);
  card.onclick = () => openGame(g.id);
  return card;
}

/** A game's channels: each can go on the TV, or be recorded. */
async function openGame(id) {
  let g;
  try { g = await api('game', { id }); } catch (e) { toast(e.message); return; }
  const list = el('div', 'channels-of');
  for (const c of g.channels) {
    const line = el('div', 'line');
    const mid = el('div', 'mid');
    mid.append(el('div', 'name', c.name), el('small', '', dots(c.quality, c.playlist, !c.sure && 'may not be this game')));
    line.append(logo(c), mid);
    if (g.state !== 'post') {
      line.append(button(c.playing ? 'On the TV' : '▶ Watch', () => { dialog.close(); watchGame(g, c); }, c.playing ? '' : 'main'));
      if (g.time) line.append(button('● Record', () => newRecording({ channel: c, title: g.title, start: g.recordStart, stop: g.recordStop })));
    }
    list.append(line);
  }
  if (!g.channels.length) list.append(el('div', 'empty', g.state === 'post' ? 'It\'s over.' : g.matching ? 'Looking for it on your channels…' : 'It wasn\'t found on your channels.'));
  const box = el('div', `versus ${g.state}`);
  box.append(...teams(g));
  openDialog(g.sides.length ? g.title : g.league || 'Event', dots(g.sides.length && g.league, gameWhen(g), g.note, g.subtitle), box, ...(g.about ? [el('p', '', g.about)] : []), list, closeRow());
  dialog.classList.add('wide');
}

async function watchGame(g, c) {
  try {
    await api('zap', { channel: c.key, game: g.id }, 'POST');
    toast(`Switching to ${c.name}`);
    hereToo();
    shotSoon(3000);
    setTimeout(poll, 700);
    setTimeout(loadSports, 2500);
  } catch (e) { toast(e.message); }
}

for (const b of document.querySelectorAll('[data-sports]')) b.onclick = () => { sportsShow = b.dataset.sports; keepSetting('sports-show', sportsShow); sports = null; sportsText = ''; drawSportsBar(); loadSports(); };
$('sports-day').onchange = () => { sportsDay = +$('sports-day').value; loadSports(); };
$('sports-kind').onchange = () => { sportsKind = $('sports-kind').value; loadSports(); };
setInterval(() => { if (!document.hidden && tab === 'sports') loadSports(); }, 15000);
