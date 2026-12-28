'use strict';
// Broadcast video as a browser wants it. A TV shrugs these off; a browser's decoder stops at them:
//  - Interlaced H.264 that sends every picture as two halves (fields), each on its own: put together.
//  - A stream joined in the middle, where the first pictures tell the decoder to let go of pictures from before that:
//    those orders are taken out, and pictures are counted from the one the stream was joined at. Pictures shown before
//    that one are left out when no other needs them.
// Works on the transport stream on its way to the player (see Tidy.push); anything it doesn't know passes as it came.

/** Reads the bits of a header. */
class Bits {
  constructor(bytes) { this.b = bytes; this.p = 0; }
  u(n) { let v = 0; while (n--) { if (this.p >= this.b.length * 8) throw new Error('short'); v = v * 2 + ((this.b[this.p >> 3] >> (7 - (this.p & 7))) & 1); this.p++; } return v; }
  ue() { let n = 0; while (!this.u(1)) if (++n > 31) throw new Error('ue'); return 2 ** n - 1 + this.u(n); }
  se() { const k = this.ue(); return k & 1 ? (k + 1) / 2 : -k / 2; }
}

/** Without the bytes that keep start codes from appearing inside a unit. */
function plain(b) {
  const out = new Uint8Array(b.length); let n = 0; let zeros = 0;
  for (const x of b) { if (zeros >= 2 && x === 3) { zeros = 0; continue; } out[n++] = x; zeros = x ? 0 : zeros + 1; }
  return out.subarray(0, n);
}
function guarded(b) {
  const out = new Uint8Array(b.length + (b.length >> 1) + 1); let n = 0; let zeros = 0;
  for (const x of b) { if (zeros >= 2 && x <= 3) { out[n++] = 3; zeros = 0; } out[n++] = x; zeros = x ? 0 : zeros + 1; }
  return out.subarray(0, n);
}

/** The units of a picture: [start, end) of each, without its start code. */
function units(es) {
  const out = []; let from = -1; const last = es.length - 3;
  for (let i = 0; i <= last; i++) {
    if (es[i + 2] > 1) { i += 2; continue; }
    if (es[i] || es[i + 1] || es[i + 2] !== 1) continue;
    if (from >= 0) out.push([from, es[i - 1] === 0 ? i - 1 : i]);
    from = i + 3; i += 2;
  }
  if (from >= 0) out.push([from, es.length]);
  return out;
}

const HIGH = new Set([100, 110, 122, 244, 44, 83, 86, 118, 128]);

function readSps(unit) {
  const r = new Bits(plain(unit.subarray(1))); const s = { chroma: 1, separate: 0 };
  const profile = r.u(8); r.u(16); s.id = r.ue();
  if (HIGH.has(profile)) {
    s.chroma = r.ue(); if (s.chroma === 3) s.separate = r.u(1);
    r.ue(); r.ue(); r.u(1);
    if (r.u(1)) for (let i = 0; i < (s.chroma === 3 ? 12 : 8); i++) if (r.u(1)) {
      let was = 8; let next = 8;
      for (let j = 0; j < (i < 6 ? 16 : 64); j++) { if (next) next = (was + r.se() + 256) % 256; was = next || was; }
    }
  }
  s.numBits = r.ue() + 4; s.pocType = r.ue();
  if (s.pocType === 0) s.pocBits = r.ue() + 4;
  else if (s.pocType === 1) { s.pocFixed = r.u(1); r.se(); r.se(); for (let n = r.ue(); n > 0; n--) r.se(); }
  r.ue(); r.u(1); r.ue(); r.ue(); s.frames = r.u(1);
  return s;
}

function readPps(unit) {
  const r = new Bits(plain(unit.subarray(1))); const p = { id: r.ue(), sps: r.ue() };
  p.cabac = r.u(1); p.pocInFrame = r.u(1); p.groups = r.ue();
  if (p.groups) return p; // several slice groups: never sent by a TV channel, and left alone
  p.refs = [r.ue() + 1, r.ue() + 1]; p.weighted = r.u(1); p.biWeighted = r.u(2); r.se(); r.se(); r.se(); p.deblock = r.u(1); r.u(1); p.redundant = r.u(1);
  return p;
}

/** A slice's header, with where its picture number and its orders about earlier pictures are. */
function readSlice(b, spss, ppss) {
  const idr = (b[0] & 31) === 5; const isRef = (b[0] & 0x60) !== 0;
  const r = new Bits(b); r.p = 8;
  r.ue(); const type = r.ue() % 5; const pps = ppss.get(r.ue()); const sps = pps && spss.get(pps.sps);
  if (!sps || pps.groups || type > 2) return null;
  const h = { idr, isRef, sps, pps, field: 0, bottom: 0, ops: null };
  if (sps.separate) r.u(2);
  h.numAt = r.p; h.num = r.u(sps.numBits);
  if (!sps.frames) { h.field = r.u(1); if (h.field) h.bottom = r.u(1); }
  if (idr) { r.ue(); return h; }
  if (sps.pocType === 0) { r.u(sps.pocBits); if (pps.pocInFrame && !h.field) r.se(); } else if (sps.pocType === 1 && !sps.pocFixed) { r.se(); if (pps.pocInFrame && !h.field) r.se(); }
  if (pps.redundant) r.ue();
  if (!isRef) return h;
  const B = type === 1; const I = type === 2;
  if (B) r.u(1);
  if (!I) {
    let refs = pps.refs;
    if (r.u(1)) refs = [r.ue() + 1, B ? r.ue() + 1 : 0];
    for (let list = 0; list < (B ? 2 : 1); list++) if (r.u(1)) while (r.ue() !== 3) r.ue();
    if (B ? pps.biWeighted === 1 : pps.weighted) {
      const color = sps.chroma && !sps.separate; r.ue(); if (color) r.ue();
      for (let list = 0; list < (B ? 2 : 1); list++) for (let i = 0; i < refs[list]; i++) {
        if (r.u(1)) { r.se(); r.se(); }
        if (color && r.u(1)) { r.se(); r.se(); r.se(); r.se(); }
      }
    }
  }
  h.opsAt = r.p;
  if (r.u(1)) {
    h.ops = [];
    for (let op = r.ue(); op; op = r.ue()) h.ops.push(op === 5 ? [op] : op === 3 ? [op, r.ue(), r.ue()] : [op, r.ue()]);
  }
  h.opsEnd = r.p;
  if (pps.cabac && !I) r.ue();
  r.se();
  if (pps.deblock && r.ue() !== 1) { r.se(); r.se(); }
  h.end = r.p;
  return h;
}

/** Writes bits after one another. */
class Out {
  constructor(size) { this.b = new Uint8Array(size); this.p = 0; }
  bit(v) { if (v) this.b[this.p >> 3] |= 128 >> (this.p & 7); this.p++; }
  ue(v) { const s = (v + 1).toString(2); for (let i = 1; i < s.length; i++) this.bit(0); for (const c of s) this.bit(c === '1'); }
  copy(b, from, to) {
    while (from < to && (from & 7)) { this.bit((b[from >> 3] >> (7 - (from & 7))) & 1); from++; }
    const shift = this.p & 7;
    if (from + 8 <= to) {
      const n = (to - from) >> 3; const src = b.subarray(from >> 3, (from >> 3) + n); const at = this.p >> 3;
      if (!shift) this.b.set(src, at);
      else for (let i = 0; i < n; i++) { this.b[at + i] |= src[i] >> shift; this.b[at + i + 1] = (src[i] << (8 - shift)) & 255; }
      from += n * 8; this.p += n * 8;
    }
    while (from < to) { this.bit((b[from >> 3] >> (7 - (from & 7))) & 1); from++; }
  }
}

const START = [0, 0, 0, 1];

/** When a picture is shown, in 1/90000 s. */
const shownAt = (h) => (h[7] & 128 ? ((h[9] >> 1) & 7) * 2 ** 30 + h[10] * 2 ** 22 + (h[11] >> 1) * 2 ** 15 + h[12] * 128 + (h[13] >> 1) : NaN);

class Tidy {
  constructor() {
    this.rest = new Uint8Array(0); this.videoPid = -1; this.pmtPid = -1; this.count = 0;
    this.pes = null;      // the piece of video coming in: its packets
    this.waiting = null;  // a first half, until it's known whether the second follows
    this.spss = new Map(); this.ppss = new Map();
    this.joined = null;   // the number of the first picture, when it wasn't one to begin at
    this.since = 0; this.lastNum = 0; this.start = NaN; this.longs = false;
  }

  /** The transport stream with [bytes] added, as far as it's ready. */
  push(bytes) {
    let b = bytes;
    if (this.rest.length) { b = new Uint8Array(this.rest.length + bytes.length); b.set(this.rest); b.set(bytes, this.rest.length); }
    this.out = [];
    let i = 0;
    for (; i + 188 <= b.length; i += 188) this.packet(b.subarray(i, i + 188));
    this.rest = b.slice(i);
    // What's still being put together must not point into the browser's buffer.
    if (this.pes) this.pes.parts = this.pes.parts.map((x) => (x.buffer === b.buffer ? x.slice() : x));
    const size = this.out.reduce((n, x) => n + x.length, 0); const all = new Uint8Array(size); let at = 0;
    for (const x of this.out) { all.set(x, at); at += x.length; }
    this.out = null;
    return all;
  }

  packet(p) {
    const pid = ((p[1] & 31) << 8) | p[2]; const starts = (p[1] & 64) !== 0; const control = (p[3] >> 4) & 3;
    const at = control === 1 ? 4 : control === 3 ? 5 + p[4] : 188;
    if (pid === 0 && starts && at < 180) { const i = at + 1 + p[at] + 8; this.pmtPid = ((p[i + 2] & 31) << 8) | p[i + 3]; }
    if (pid === this.pmtPid && starts && at < 180) this.tracks(p, at + 1 + p[at]);
    if (pid !== this.videoPid) { this.out.push(p); return; }
    if (starts) { this.finish(); this.pes = { field: control === 3 && p[4] ? p.slice(5, 5 + p[4]) : null, parts: [] }; }
    if (this.pes && at < 188) this.pes.parts.push(p.subarray(at)); else if (!this.pes) this.out.push(p);
  }

  /** Only H.264 needs any of this. */
  tracks(p, i) {
    const end = Math.min(188, i + 3 + (((p[i + 1] & 15) << 8) | p[i + 2]) - 4);
    let at = i + 12 + (((p[i + 10] & 15) << 8) | p[i + 11]); let found = -1;
    while (at + 5 <= end) { if (p[at] === 0x1b) { found = ((p[at + 1] & 31) << 8) | p[at + 2]; break; } at += 5 + (((p[at + 3] & 15) << 8) | p[at + 4]); }
    this.videoPid = found;
  }

  /** One whole piece of video: a picture, or half of one. */
  finish() {
    const pes = this.pes; this.pes = null;
    if (!pes || !pes.parts.length) return;
    let all = new Uint8Array(pes.parts.reduce((n, x) => n + x.length, 0)); let at = 0;
    for (const x of pes.parts) { all.set(x, at); at += x.length; }
    const head = 9 + (all[8] || 0); const picture = { field: pes.field, head: all.slice(0, head), units: null, raw: all.subarray(head), half: null };
    try { this.tidy(picture); } catch (e) { picture.units = null; picture.half = null; }
    if (picture.useless) return;
    const first = this.waiting; this.waiting = null;
    if (first) {
      if (picture.half && first.half.num === picture.half.num && first.half.bottom !== picture.half.bottom) {
        first.units = first.units.concat(picture.units.filter((u) => (u[0] & 31) !== 9)); this.send(first); return;
      }
      this.send(first);
    }
    if (picture.half) this.waiting = picture; else this.send(picture);
  }

  tidy(picture) {
    const out = []; let slice = null;
    for (const [from, to] of units(picture.raw)) {
      const unit = picture.raw.subarray(from, to); const type = unit[0] & 31;
      if (type === 7) { const s = readSps(unit); this.spss.set(s.id, s); } else if (type === 8) { const s = readPps(unit); this.ppss.set(s.id, s); }
      if (type !== 1 && type !== 5) { out.push(unit); continue; }
      if (!slice) {
        const before = this.joined;
        slice = readSlice(plain(unit.subarray(0, 400)), this.spss, this.ppss);
        if (slice) this.follow(slice);
        const time = shownAt(picture.head);
        if (before === null && slice) this.start = time;
        if (slice && !slice.isRef && this.since <= 16 && time < this.start && time > this.start - 180000) { picture.useless = true; return; }
      }
      out.push(slice ? this.renumber(unit) : unit);
    }
    picture.units = out;
    if (slice && slice.field) picture.half = { num: slice.num, bottom: slice.bottom };
  }

  /** Counts the pictures from the one joined at. */
  follow(h) {
    if (h.idr) { this.joined = 0; this.since = Infinity; } else if (this.joined === null) { this.joined = h.sps.pocType === 1 ? 0 : h.num; this.since = h.sps.pocType === 1 ? Infinity : 0; } else {
      const size = 2 ** h.sps.numBits; this.since += (h.num - this.lastNum + size) % size;
    }
    this.lastNum = h.num;
  }

  renumber(unit) {
    const early = this.since <= 64;
    if (!this.joined && !early) return unit;
    const b = plain(unit); const h = readSlice(b, this.spss, this.ppss);
    if (!h) return unit;
    const size = 2 ** h.sps.numBits; const num = (h.num - this.joined + size) % size;
    for (let i = 0; i < h.sps.numBits; i++) {
      const at = h.numAt + i; const mask = 128 >> (at & 7);
      if (Math.floor(num / 2 ** (h.sps.numBits - 1 - i)) & 1) b[at >> 3] |= mask; else b[at >> 3] &= ~mask;
    }
    if (!early || !h.ops) return guarded(b);
    // Which picture an order is about is counted back from this one, in halves for a half.
    const known = (back) => (h.field ? Math.ceil(back / 2) : back) <= this.since;
    const ops = h.ops.filter(([op, n]) => (op === 1 || op === 3 ? known(h.field ? n : n + 1) : op === 2 ? this.longs : true));
    if (ops.some(([op]) => op === 3 || op === 6)) this.longs = true;
    if (ops.length === h.ops.length) return guarded(b);
    const out = new Out(b.length + 8);
    out.copy(b, 0, h.opsAt); out.bit(1);
    for (const op of ops) for (const v of op) out.ue(v);
    out.ue(0);
    if (h.pps.cabac) { out.copy(b, h.opsEnd, h.end); while (out.p & 7) out.bit(1); out.copy(b, (h.end + 7) & ~7, b.length * 8); } else out.copy(b, h.opsEnd, b.length * 8);
    let end = (out.p + 7) >> 3; while (end > 1 && !out.b[end - 1]) end--;
    return guarded(out.b.subarray(0, end));
  }

  send(picture) {
    const parts = picture.units ? picture.units.flatMap((u) => [START, u]) : [picture.raw];
    const head = picture.head; head[4] = 0; head[5] = 0;
    parts.unshift(head);
    const data = new Uint8Array(parts.reduce((n, x) => n + x.length, 0)); let at = 0;
    for (const x of parts) { data.set(x, at); at += x.length; }
    // The clock and the "can begin here" mark, without the filling after them.
    let field = null;
    if (picture.field) { const flags = picture.field[0]; field = flags & 0x10 ? picture.field.slice(0, 7) : picture.field.slice(0, 1); field[0] = flags & 0xf0 & (flags & 0x10 ? 0xf0 : 0xe0); }
    for (let from = 0; from < data.length;) {
      const p = new Uint8Array(188).fill(255); p[0] = 0x47; p[1] = (from ? 0 : 64) | (this.videoPid >> 8); p[2] = this.videoPid & 255;
      const mark = from ? null : field; let room = 184 - (mark ? mark.length + 1 : 0); const n = Math.min(room, data.length - from);
      const fill = room - n; p[3] = (mark || fill ? 0x30 : 0x10) | (this.count++ & 15);
      if (mark || fill) {
        p[4] = 183 - n;
        if (mark) p.set(mark, 5); else if (p[4]) p[5] = 0;
      }
      p.set(data.subarray(from, from + n), 188 - n); from += n; this.out.push(p);
    }
  }
}

if (typeof module !== 'undefined') module.exports = { Tidy };
