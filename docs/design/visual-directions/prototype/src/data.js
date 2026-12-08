/* Prototype data on top of the shared kit: watch progress, seasons, tracks and
 * search. Everything is invented, like the catalog it extends. */
(function () {
  'use strict';
  const { T, byId, episodes } = V;
  const D = window.D = {};

  D.prog = {
    meridian: { s: 2, e: 4, p: 41, left: '31 min left' },
    winters: { s: 1, e: 7, p: 84, left: '9 min left' },
    paper: { s: 3, e: 2, p: 35, left: '22 min left' },
    engine: { p: 61, left: '48 min left' },
    lantern: { p: 22, left: '1 h 40 min left' },
    hollow: { p: 50, left: '1 h 12 min left' },
  };
  const pool = ['Dead Reckoning', 'The Long Fetch', 'Ground Swell', 'Lee Shore', 'Soundings', 'Half Light', 'Borrowed Hours', 'Night Signals',
    'Undertow', 'A Fair Wind', 'Paper Charts', 'The Narrow Channel', 'Salt Road', 'First Frost', 'What the Map Kept', 'Slow Fuse'];
  const named = { 'winters.1.7': 'Thaw', 'paper.3.2': 'Stapler' };

  D.isSeries = (t) => t.kind === 'Series';
  D.seasons = 3;
  D.eps = function (t, s) {
    if (t.id === 'meridian' && s === 2) return episodes;
    const base = parseInt(t.rt, 10) || 50, off = t.seed + s * 5, out = [];
    for (let n = 1; n <= 8; n++) out.push({ n, t: named[`${t.id}.${s}.${n}`] || pool[(off + n) % pool.length], d: `${base + ((n * 7 + s) % 9) - 4} min` });
    return out;
  };
  /** Where Play starts for a title: its progress, or the first episode. */
  D.cur = function (t) {
    const p = D.prog[t.id];
    return D.isSeries(t) ? { s: p ? p.s : 1, e: p ? p.e : 1 } : null;
  };
  D.seconds = function (text) {
    const h = /(\d+) h/.exec(text), m = /(\d+) min/.exec(text);
    return (h ? +h[1] * 3600 : 0) + (m ? +m[1] * 60 : 0);
  };
  D.clock = function (sec) {
    sec = Math.max(0, Math.round(sec));
    const h = Math.floor(sec / 3600), m = Math.floor(sec / 60) % 60, s = String(sec % 60).padStart(2, '0');
    return h ? `${h}:${String(m).padStart(2, '0')}:${s}` : `${m}:${s}`;
  };
  /** Wall clock "Ends at", from a fixed 20:57 so the screen matches the mockup. */
  D.endsAt = function (left) {
    const t = 20 * 3600 + 57 * 60 + left;
    return `${Math.floor(t / 3600) % 24}:${String(Math.floor(t / 60) % 60).padStart(2, '0')}`;
  };
  D.INTRO = [50, 181];

  D.audio = (src) => [
    { label: 'English', sub: src.audio, tag: /TrueHD/.test(src.audio) ? 'PCM 7.1' : '' },
    { label: 'English', sub: 'AC-3 5.1' },
    { label: 'Spanish', sub: 'E-AC-3 5.1' },
    { label: 'Commentary', sub: 'AAC 2.0' },
  ];
  D.subs = [{ label: 'Off' }, { label: 'English' }, { label: 'English', sub: 'For the deaf and hard of hearing' }, { label: 'Spanish' }, { label: 'German' }];
  D.isPcm = (src, audio) => audio === 0 && /TrueHD/.test(src.audio);

  D.related = function (t, n) {
    return T.filter((x) => x !== t && x.g.some((g) => t.g.includes(g))).slice(0, n);
  };

  // Search: title matches first, then titles filed under a topic word.
  const topics = {
    tide: ['meridian', 'lighthouse', 'sable', 'halcyon'], sea: ['meridian', 'tidewake', 'lighthouse', 'sable'],
    space: ['paper', 'lullaby', 'halcyon', 'hollow'], night: ['lantern', 'kestrel', 'ghosts', 'ashfall'],
    desert: ['hollow', 'copper', 'choir'], forest: ['orchard', 'marrow', 'thornfield'], road: ['engine', 'kestrel', 'ghosts'],
  };
  D.find = function (q) {
    q = q.trim().toLowerCase();
    if (!q) return { hits: [], rest: T.slice() };
    const hits = [];
    const add = (t) => { if (!hits.includes(t)) hits.push(t); };
    T.filter((t) => t.t.toLowerCase().split(/\s+/).some((w) => w.startsWith(q))).forEach(add);
    T.filter((t) => t.t.toLowerCase().includes(q)).forEach(add);
    Object.keys(topics).filter((k) => k.startsWith(q)).forEach((k) => topics[k].forEach((id) => add(byId[id])));
    T.filter((t) => t.g.some((g) => g.toLowerCase().startsWith(q))).forEach(add);
    const rest = T.filter((t) => !hits.includes(t) && hits.some((h) => h.g.some((g) => t.g.includes(g))));
    return { hits, rest };
  };
})();
