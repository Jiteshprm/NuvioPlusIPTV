'use strict';
// The On Demand tab: the movies and series of the playlists, by the same groups as on the TV, and played on the TV. The
// groups that are hidden on the TV have tabs of their own ("other-movie", "other-series").

const OD_PAGE = 60;
let odKind = document.querySelector(`[data-od="${keptSetting('od-kind') || ''}"]`) ? keptSetting('od-kind') : 'movie';
const odOther = () => odKind.startsWith('other-');
const odSeries = () => odKind.endsWith('series');
/** What the box is asked for: the kind, and whether of the hidden groups. */
const odAsk = (more) => ({ kind: odSeries() ? 'series' : 'movie', others: odOther() ? 1 : null, ...more });
let odGroup = '';            // '' is what was added last
let odGroups = null;
let odProviders = [];        // everyone who brings On Demand, each with a colour of its own
let odQuery = '';
let odCount = 0;
let odEnd = false;
let odTicket = 0;
let odLoading = false;
const odSeen = new Set();

async function openOnDemand() {
  if (odGroups) return;
  for (const b of document.querySelectorAll('[data-od]')) b.setAttribute('aria-selected', String(b.dataset.od === odKind));
  $('od-note').textContent = 'Loading…';
  const kind = odKind;
  try {
    const answer = await api('ondemand', odAsk());
    if (kind !== odKind) return;
    odGroups = answer.groups;
    odProviders = answer.providers || [];
    const from = [...new Set(odGroups.map((g) => g.provider).filter(Boolean))];
    $('od-note').textContent = answer.count ? `${answer.count.toLocaleString()} ${odSeries() ? 'series' : 'movies'}${from.length ? ' from' : ''}` : '';
    if (answer.count) $('od-note').append(...from.map(providerTag));
    if (!odGroups.some((g) => g.id === odGroup)) odGroup = '';
    drawOdGroups();
    if (!answer.count) { $('od-titles').replaceChildren(el('div', 'empty', odOther() ? `No ${odSeries() ? 'series' : 'movies'} here: this is for the groups that are hidden on the TV.`
      : `There are no ${odSeries() ? 'series' : 'movies'} here. Playlists with On Demand turned on bring them.`)); return; }
    loadTitles(true);
  } catch (e) { if (kind !== odKind) return; $('od-note').textContent = ''; $('od-titles').replaceChildren(el('div', 'empty', e.message)); }
}

const episodeName = (t) => (t.season && t.episode ? `Season ${t.season} episode ${t.episode}` : null);
const filmName = (t) => dots(t.name || 'something from On Demand', episodeName(t));

/** The movie or series the TV plays: its kind and its group, with the title itself in front of the group's others. */
async function followTitle(what) {
  const t = state.ondemand;
  const at = (t.others ? 'other-' : '') + (t.kind === 'series' ? 'series' : 'movie');
  if (at !== odKind) pickKind(at, t.group); else odGroup = t.group;
  if (!odGroups) await openOnDemand(); else { if (!odGroups.some((g) => g.id === odGroup)) odGroup = ''; drawOdGroups(); loadTitles(true); }
  if (plays.ondemand() === what) reveal($('od-groups'), $('od-groups').querySelector('.row.on'));
}

/** What the TV plays, in front of its group's titles and of what was added last. */
function drawOdPlaying() {
  const box = $('od-titles');
  const old = box.querySelector('.title-card.playing');
  const cards = [...box.querySelectorAll('.title-card')].filter((c) => c !== old);
  const t = state && state.ondemand;
  const what = t && t.id && `${t.id} ${episodeName(t)}`;
  if (old && old.what !== what) old.remove();
  for (const c of cards) c.hidden = false;
  if (!t || !t.id || !cards.length || odQuery || (t.others ? 'other-' : '') + (t.kind === 'series' ? 'series' : 'movie') !== odKind || (odGroup && odGroup !== t.group)) return;
  for (const c of cards) c.hidden = c.titleId === t.id;
  if (old && old.isConnected) return;
  const card = titleCard(t);
  card.what = what;
  card.classList.add('playing');
  card.insertBefore(el('span', 'tag', dots('PLAYING', episodeName(t))), card.querySelector('.name'));
  box.prepend(card);
}

const PROVIDER_COLORS = ['#8ab4ff', '#ffb86b', '#7ed9a0', '#f29ac6', '#c3a6ff', '#6fd6d6'];
const providerColor = (name) => PROVIDER_COLORS[Math.max(0, odProviders.indexOf(name)) % PROVIDER_COLORS.length];
function providerTag(name) {
  const tag = el('span', 'provider', name);
  tag.style.setProperty('--by', providerColor(name));
  tag.title = `From ${name}`;
  return tag;
}

function drawOdGroups() {
  const list = $('od-groups');
  list.replaceChildren();
  let section = null;
  for (const g of [{ id: '', name: 'Recently added' }, ...odGroups]) {
    const by = g.provider || g.section;
    if (by && by !== section) { const head = el('div', 'section by'); head.append(providerTag(by)); list.append(head); section = by; }
    const row = el('button', `row group${g.id === odGroup && !odQuery ? ' on' : ''}`);
    const name = el('span', 'name', (g.locked ? '🔒 ' : '') + g.name);
    if (g.provider) { row.style.setProperty('--by', providerColor(g.provider)); row.classList.add('has-by'); name.append(el('small', '', g.provider)); }
    row.append(name, el('span', 'n', g.count));
    row.onclick = () => {
      if (g.locked) return toast('This group is locked. Open it on the TV with the PIN.');
      odGroup = g.id; odQuery = ''; $('od-search').value = '';
      for (const r of list.querySelectorAll('.row')) r.classList.toggle('on', r === row);
      loadTitles(true);
    };
    list.append(row);
  }
}

async function loadTitles(first) {
  if (!first && (odLoading || odEnd)) return;
  const ticket = ++odTicket;
  odLoading = true;
  if (first) { odCount = 0; odEnd = false; $('od-titles').scrollTop = 0; }
  const newestOfHidden = odOther() && !odGroup && !odQuery;
  try {
    const answer = await api('titles', odAsk({ group: odGroup, q: odQuery, offset: odCount, limit: OD_PAGE }));
    if (ticket !== odTicket) return;
    // The newest of the hidden groups come with their copies, which can be apart by a page.
    if (first) odSeen.clear();
    const cards = answer.titles.filter((t) => !newestOfHidden || !odSeen.has(`${t.name}|${t.year}`) && odSeen.add(`${t.name}|${t.year}`)).map(titleCard);
    if (first) $('od-titles').replaceChildren(...cards); else $('od-titles').append(...cards);
    odCount += answer.read;
    odEnd = answer.end;
    drawOdPlaying();
    if (first && !cards.length) $('od-titles').replaceChildren(el('div', 'empty', odQuery ? `Nothing found for “${odQuery}”.` : 'Nothing in this group.'));
  } catch (e) {
    if (ticket === odTicket) { if (first) $('od-titles').replaceChildren(el('div', 'empty', e.message)); else toast(e.message); }
  } finally { if (ticket === odTicket) odLoading = false; }
  if (ticket === odTicket) moreTitles();
}

/** The next ones, once the end is near. */
function moreTitles() {
  const box = $('od-titles');
  if (tab === 'ondemand' && !odEnd && box.scrollHeight - box.scrollTop - box.clientHeight < 900) loadTitles(false);
}

function titleCard(t) {
  const card = el('button', 'title-card');
  if (t.provider && odProviders.length > 1) card.append(providerTag(t.provider));
  card.append(picture(t, t.name), el('span', 'name', t.name), el('small', '', dots(t.year, t.rating && `★ ${t.rating}`)));
  card.title = t.name;
  card.titleId = t.id;
  card.onclick = () => openTitle(t);
  return card;
}

async function openTitle(t) {
  const ticket = ++titleTicket;
  openDialog(t.name, 'Loading…');
  dialog.classList.add('wide');
  let x;
  try { x = await api('title', { id: t.id }); } catch (e) { if (ticket === titleTicket) openDialog(t.name, e.message, closeRow()); return; }
  if (ticket !== titleTicket || !dialog.open) return;
  const head = el('div', 'detail');
  const row = el('div', 'head');
  const words = el('div', 'mid');
  if (x.provider) words.append(providerTag(x.provider));
  words.append(el('div', 'dim', dots(x.year, x.genre, x.duration, x.rating && `★ ${x.rating}`)), el('p', '', x.plot || ''));
  row.append(picture({ poster: x.poster }, x.name), words);
  head.append(row);
  // The page a click on it opens on the TV, with Play on it.
  const page = button('Show on the TV', () => showTitle(x.id, x.name));
  const rest = [];
  if (x.episodes) { const actions = el('div', 'actions'); actions.append(page); words.append(actions); }
  if (x.episodes) rest.push(...episodesOf(x));
  else {
    const actions = el('div', 'actions');
    let copy = x.copies[0];
    actions.append(button('▶ Play on the TV', () => playTitle(copy ? copy.id : x.id, x.name), 'main'));
    if (x.copies.length > 1) {
      const pick = el('select');
      pick.setAttribute('aria-label', 'Copy');
      for (const c of x.copies) { const o = el('option', '', dots(c.label, c.detail)); o.value = c.id; pick.append(o); }
      pick.onchange = () => { copy = x.copies.find((c) => c.id === pick.value); };
      actions.append(pick);
    }
    actions.append(page);
    words.append(actions);
  }
  openDialog(x.name, null, head, ...rest, closeRow());
  dialog.classList.add('wide');
}
let titleTicket = 0;

/** A series' seasons, and the episodes of the one picked. */
function episodesOf(x) {
  if (!x.episodes.length) return [el('div', 'empty', 'The provider sent no episodes for it.')];
  const seasons = [...new Set(x.episodes.map((e) => e.season))];
  const pills = el('div', 'pills seasons');
  const list = el('div', 'episodes');
  const show = (n) => {
    for (const b of pills.children) b.setAttribute('aria-selected', String(+b.dataset.season === n));
    list.replaceChildren(...x.episodes.filter((e) => e.season === n).map((e) => {
      const line = el('div', 'line');
      const mid = el('div', 'mid');
      mid.append(el('div', 'name', `${e.episode}. ${e.title}`));
      if (e.plot) mid.append(el('small', '', e.plot));
      line.append(mid, button('▶ Play', () => playTitle(x.id, `${x.name}, season ${e.season} episode ${e.episode}`, e)));
      return line;
    }));
    list.scrollTop = 0;
  };
  for (const n of seasons) { const b = button(`Season ${n}`, () => show(n)); b.dataset.season = n; pills.append(b); }
  show(seasons[0]);
  return [pills, list];
}

async function showTitle(id, name) {
  dialog.close();
  toast(`Opening ${name} on the TV…`);
  try { await api('watch', { id, page: 1 }, 'POST'); shotSoon(3500); } catch (e) { toast(e.message); }
}

async function playTitle(id, name, episode) {
  dialog.close();
  try {
    await api('watch', { id, season: episode ? episode.season : null, episode: episode ? episode.episode : null }, 'POST');
    toast(`Playing ${name} on the TV`);
    shotSoon(5000);
    setTimeout(poll, 1500);
  } catch (e) { toast(e.message); }
}

/** Movies, Series or the hidden ones of these; [at]: the group to open there. */
function pickKind(name, at) {
  odKind = name;
  odGroup = at || ''; odGroups = null; odTicket++; odLoading = false; odEnd = true;
  $('od-groups').replaceChildren(); $('od-titles').replaceChildren(el('div', 'empty', 'Loading…'));
}
for (const b of document.querySelectorAll('[data-od]')) b.onclick = () => {
  if (odKind === b.dataset.od) return;
  pickKind(b.dataset.od);
  keepSetting('od-kind', odKind);
  openOnDemand();
};
let odTimer = 0;
$('od-search').oninput = () => {
  clearTimeout(odTimer);
  odTimer = setTimeout(() => {
    const q = $('od-search').value.trim();
    if (q === odQuery || q.length === 1) return;
    odQuery = q;
    for (const r of $('od-groups').querySelectorAll('.row')) r.classList.toggle('on', !q && r === $('od-groups').querySelector('.row'));
    if (!q) odGroup = '';
    if (odGroups) loadTitles(true);
  }, 350);
};
$('od-titles').addEventListener('scroll', moreTitles, { passive: true });
