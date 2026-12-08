/* Direction C, "Ambient", as an interactive prototype. The markup and classes
 * are the ones ../../src/c-ambient/app.js draws for the PNGs; this file adds
 * the screens' state and what the remote does on each. */
(function () {
  'use strict';
  const { T, byId, sources, icon, logo, poster, wide, backdrop, still, mix } = V;
  const S = { src: 0, audio: 0, subs: 0 };
  const ROW = 1680;
  const chip = (s, cls) => `<span class="chip ${cls || ''}">${s}</span>`;
  const ids = (list) => list.map((i) => byId[i]);
  const off = (name) => P.toast(`${name} is not part of this preview`);

  // The accent follows the focused title. One CSS variable drives ring, glow and fills.
  function ambient(t) {
    const s = document.getElementById('screen').style;
    s.setProperty('--acc', t.pal[3]);
    s.setProperty('--acc-deep', mix(t.pal[3], '#000000', 0.62));
    s.setProperty('--tint1', mix(t.pal[1], '#000000', 0.25));
    s.setProperty('--tint2', mix(t.pal[2], '#000000', 0.45));
  }

  // ---------- dock ----------
  const DOCK = [['search', 'Search'], ['home', 'Home'], ['film', 'Movies'], ['library', 'Library'], ['addons', 'Addons'], ['settings', 'Settings']];
  const dock = (active) => `<nav class="dock">${DOCK.map(([i]) => `<div class="dock-item ${i === active ? 'on' : ''}" data-k="${i}">${icon(i, 34, 2)}</div>`).join('')}</nav>`;
  function dockZone(here) {
    return {
      sel: '.dock-item', cols: 1, right: (v) => v.from, fresh: true,
      enter: (v, list) => list.findIndex((e) => e.classList.contains('on')),
      act(v, el, i) {
        const k = DOCK[i][0];
        if (k === here) return;
        if (k === 'search') return P.push(searchView());
        if (k === 'home') { P.home(); return P.focus(P.top(), 'dock'); }
        off(DOCK[i][1]);
      },
    };
  }

  // ---------- Home ----------
  function homeView() {
    const slides = ids(['static', 'copper', 'lantern', 'halcyon', 'winters', 'emberline', 'sable']);
    const rows = [
      { top: 502, cw: true, title: 'Continue watching', list: ids(['meridian', 'hollow', 'winters', 'paper', 'engine']) },
      { top: 822, title: 'Popular movies', list: ids(['ashfall', 'orchard', 'tidewake', 'lullaby', 'emberline', 'halcyon', 'choir', 'vantablue', 'kestrel', 'marrow']) },
      { top: 1190, title: 'Series to start', list: T.filter(D.isSeries) },
      { top: 1558, title: 'Because you watched Hollow Sun', list: D.related(byId.hollow, 10) },
    ];
    let slide = 2;
    function cwCard(t) {
      const p = D.prog[t.id], ep = D.isSeries(t) ? D.eps(t, p.s)[p.e - 1] : null;
      return wide(t, { cls: 'cw', attrs: `data-id="${t.id}"`, variant: 3, inner: `<div class="cw-scrim"></div>
        <div class="cw-info"><b>${ep ? 'Episode ' + p.e : t.t}</b><span>${ep ? `S${p.s}:E${p.e} · ${ep.t}` : p.left}</span></div>
        <div class="bar" style="--c:${t.pal[3]}"><i style="width:${p.p}%"></i></div>` });
    }
    const html = `
      <div class="glow glow-home"></div>
      <div class="page">
        <section class="carousel"><div class="track-x">${slides.map((t, i) => `<div class="slide" data-id="${t.id}" style="left:${i * 1408}px">${backdrop(t, { fx: 0.74 })}
          <div class="slide-shade"></div>
          <span class="tag">${icon('star', 20)}Recently added</span>
          <div class="slide-card">
            ${poster(t, { cls: 'mini' })}
            <div class="slide-text">${logo(t, 'slide-logo')}<p>${t.syn}</p>
              <div class="chips">${chip(icon('star', 20) + t.r)}${chip(t.y)}${chip(t.age)}${chip('4K · Dolby Vision')}</div></div>
          </div>
        </div>`).join('')}</div></section>
        <div class="dots">${slides.map(() => '<i></i>').join('')}</div>
        ${rows.map((r, i) => `<section class="row ${r.cw ? 'row-cw' : 'row-cat'}" data-row="${i}" style="top:${r.top}px"><h2>${r.title}</h2>
          <div class="cards">${r.list.map((t) => (r.cw ? cwCard(t) : poster(t, { attrs: `data-id="${t.id}"` }))).join('')}</div></section>`).join('')}
      </div>
      <div class="edge"></div>
      ${dock('home')}`;

    function scrollTo(v, row) {
      const y = row > 0 ? rows[row].top - 150 : 0;
      v.el.querySelector('.page').style.transform = `translateY(${-y}px)`;
      v.el.querySelectorAll('.row').forEach((r, i) => r.classList.toggle('above', i < row));
      return y;
    }
    function glow(v, x, y) {
      const g = v.el.querySelector('.glow-home');
      g.classList.toggle('gone', x == null);
      if (x != null) g.style.transform = `translate(${x - 620}px, ${y - 380}px)`;
    }
    function showSlide(v) {
      v.el.querySelector('.track-x').style.transform = `translateX(${-slide * 1408}px)`;
      v.el.querySelectorAll('.slide').forEach((e, i) => { e.classList.toggle('cur', i === slide); e.classList.toggle('prev', i < slide); });
      v.el.querySelectorAll('.dots i').forEach((e, i) => e.classList.toggle('on', i === slide));
    }
    function turn(v, d) {
      if (slide + d < 0) return 'dock';
      if (slide + d >= slides.length) return;
      slide += d;
      showSlide(v);
      P.focus(v, 'car');
    }
    const zones = {
      dock: Object.assign(dockZone('home')),
      car: {
        sel: '.slide.cur', down: 'row0', left: (v) => turn(v, -1), right: (v) => turn(v, 1),
        focus(v) { scrollTo(v, -1); glow(v); ambient(slides[slide]); },
        act: (v) => P.push(detailsView(slides[slide])),
      },
      dots: { sel: '.dots i', act: (v, el, i) => { slide = i; showSlide(v); P.focus(v, 'car'); } },
    };
    rows.forEach((r, i) => {
      zones['row' + i] = {
        sel: `[data-row="${i}"] .cards > *`, up: i ? 'row' + (i - 1) : 'car', down: 'row' + (i + 1), left: 'dock',
        focus(v, el, n, list) {
          const cards = el.parentNode, x = P.rowTo(cards, list, n, ROW, 1), y = scrollTo(v, i);
          glow(v, 184 + el.offsetLeft - list[0].offsetLeft - x + el.offsetWidth / 2, r.top - y + cards.offsetTop + el.offsetHeight / 2);
          ambient(byId[el.dataset.id]);
        },
        act: (v, el) => P.push(detailsView(byId[el.dataset.id])),
      };
    });
    return { name: 'home', cls: 's-home', html, zones, start: 'row0', init: (v) => { showSlide(v); v.zones.row0.last = 1; } };
  }

  // ---------- Title Details ----------
  function detailsView(t) {
    const series = D.isSeries(t), prog = D.prog[t.id], cur = D.cur(t);
    const st = { s: cur ? cur.s : 0 };
    const tech = () => { const s = sources[S.src]; return chip(s.q === '4K' ? '3840×2160' : '1920×1080') + chip(s.codec) + chip(s.br) + chip('24 fps') + chip(s.note.split(' · ')[1]); };
    function listHtml() {
      if (!series) {
        return `<div class="eplist-head"><span>More like this</span></div><div class="epwrap"><div class="eprows">${D.related(t, 6).map((r) => `<div class="eprow" data-id="${r.id}">
          ${wide(r, { variant: 3 })}<div class="eprow-text"><b>${r.t}</b><span>${r.y} · ${r.g[0]}</span></div></div>`).join('')}</div></div>`;
      }
      const list = D.eps(t, st.s), here = prog && prog.s === st.s;
      return `<div class="eplist-head">${chip(`Season ${st.s} ` + icon('chevD', 22, 2.6), 'lg')}<span>${list.length} episodes</span></div>
        <div class="epwrap"><div class="eprows">${list.map((e) => {
          const now = here && e.n === prog.e, seen = prog && (st.s < prog.s || (here && e.n < prog.e));
          return `<div class="eprow ${now ? 'now' : ''}">
            ${wide(still(t, e.n + ((st.s + 1) % 3) * 10), { inner: now ? `<div class="bar"><i style="width:${prog.p}%"></i></div>` : '' })}
            <div class="eprow-text"><b>${e.n}. ${e.t}</b><span>${e.d}${seen ? ' · Watched' : now ? ' · ' + prog.left : ''}</span></div></div>`;
        }).join('')}</div></div>`;
    }
    const html = `
      <div class="glow glow-details"></div>
      ${dock('home')}
      ${poster(t, { cls: 'big' })}
      <section class="info">
        <div class="chips">${chip(t.age)}${chip(icon('star', 20) + t.r)}${chip(t.y + (series ? '–' : ''))}${t.g.map((g) => chip(g)).join('')}</div>
        <h1>${t.t}</h1>
        <p class="sub">${series ? `Season ${cur.s} · Episode ${cur.e} · ${D.eps(t, cur.s)[cur.e - 1].t}` : `${t.kind} · ${t.rt}`}</p>
        <div class="play-row">
          <div class="play"><i style="width:${prog ? prog.p : 0}%"></i><span>${prog ? prog.left : 'Play'} ${icon('play', 30)}</span></div>
          <div class="round">${icon('heart', 36, 2)}</div>
          <div class="round">${icon('check', 36, 2.2)}</div>
        </div>
        <h3>Source</h3>
        ${sources.slice(0, 3).map((s) => `<div class="src">
          <i class="radio"></i>
          <div class="src-main"><b>${s.q} · ${s.hdr}</b><span>${s.audio}${D.isPcm(s, 0) ? '<u class="pcm-tag">PCM 7.1 on this TV</u>' : ''}</span></div>
          <div class="src-side"><b>${s.size}</b><span>${s.addon}</span></div></div>`).join('')}
        <div class="chips tech"></div>
      </section>
      <section class="eplist">${listHtml()}</section>`;

    function drawSource(v) {
      v.el.querySelectorAll('.info .src').forEach((e, i) => e.classList.toggle('sel', i === Math.min(S.src, 2)));
      v.el.querySelector('.tech').innerHTML = tech();
    }
    function scrollList(v, i) {
      const n = v.el.querySelectorAll('.eprow').length;
      v.el.querySelector('.eprows').style.transform = `translateY(${-Math.max(0, Math.min(i - 2, n - 5)) * 156}px)`;
    }
    const nowIndex = (v) => Math.max(0, [...v.el.querySelectorAll('.eprow')].findIndex((e) => e.classList.contains('now')));
    const zones = {
      dock: dockZone('details'),
      play: {
        sel: '.play-row > *', down: 'src', left: 'dock', right: ['ephead', 'eps'],
        act(v, el, i) {
          if (i === 0) return P.push(playerView(t, cur && cur.s, cur && cur.e));
          if (i === 1) { el.classList.toggle('liked'); return; }
          P.toast('Marked as watched');
        },
      },
      src: { sel: '.info .src', cols: 1, up: 'play', left: 'dock', right: 'eps', act: (v, el, i) => { S.src = i; S.audio = 0; drawSource(v); } },
      ephead: {
        sel: '.eplist-head .chip', left: 'play', down: 'eps',
        act: (v) => P.menu(v, {
          title: 'Season', sel: st.s - 1, style: 'left:1296px;top:170px;width:568px',
          items: Array.from({ length: D.seasons }, (x, i) => ({ label: `Season ${i + 1}`, sub: `${D.eps(t, i + 1).length} episodes` })),
          pick: async (i) => {
            st.s = i + 1;
            v.el.querySelector('.eplist').innerHTML = await P.prep(listHtml());
            v.zones.eps.last = null;
            scrollList(v, nowIndex(v));
            P.focus(v, 'ephead');
          },
        }),
      },
      eps: {
        sel: '.eprow', cols: 1, up: 'ephead', left: 'play',
        enter: nowIndex,
        focus: (v, el, i) => scrollList(v, i),
        act: (v, el, i) => (series ? P.push(playerView(t, st.s, i + 1)) : P.push(detailsView(byId[el.dataset.id]))),
      },
    };
    const refresh = (v) => { ambient(t); drawSource(v); };
    return { name: 'details', cls: 's-details', html, zones, start: 'play', init: (v) => { refresh(v); scrollList(v, nowIndex(v)); }, resume: refresh };
  }

  // ---------- Player ----------
  function playerView(t, s, e) {
    const ep = s ? D.eps(t, s)[e - 1] : null;
    const dur = D.seconds(ep ? ep.d : t.rt);
    const marks = [(D.INTRO[1] / dur) * 100, 21, 38, 55, 73, 94];
    const pl = P.player({
      dur,
      rest: () => (pl.inIntro() ? 'skip' : 'transport'),
      render(v, st) {
        const q = (x) => v.el.querySelector(x), pct = (st.pos / st.dur) * 100, src = sources[S.src];
        q('.played').style.width = pct + '%';
        q('.thumb').style.left = `calc(${pct}% - 15px)`;
        q('.buf').style.width = Math.min(100, pct + 12.7) + '%';
        q('.times').innerHTML = `<span>${D.clock(st.pos)}</span><span>−${D.clock(st.dur - st.pos)}</span>`;
        q('.ends').textContent = st.playing ? 'Ends at ' + D.endsAt(st.dur - st.pos) : 'Paused';
        q('.chapter').textContent = pl.inIntro() ? 'Intro' : 'Chapter ' + (marks.filter((m) => m <= pct).length + 1);
        const main = q('.t-btn.main');
        if (main.dataset.playing !== String(st.playing)) { main.dataset.playing = st.playing; main.innerHTML = icon(st.playing ? 'pause' : 'play', 72); }
        q('.p-chips').innerHTML = chip(src.q, 'lg') + chip(src.hdr, 'lg')
          + (D.isPcm(src, S.audio) ? `<span class="chip lg pcm">${icon('audio', 24, 2.4)}PCM 7.1<em>decoded from TrueHD</em></span>` : '');
        q('.skip').classList.toggle('gone', !pl.inIntro());
        if (!pl.inIntro() && v.cur && v.cur.id === 'skip') P.focus(v, 'transport', 1);
      },
    });
    const html = `
      <div class="frame">${backdrop(t, { fx: 0.5, variant: 2 })}<div class="frame-dim"></div></div>
      <div class="hud">
        <header class="p-top">
          <div class="round">${icon('close', 34, 2.4)}</div>
          <div class="p-title"><b>${t.t}</b><span>${ep ? `S${s}:E${e} · ${ep.t}` : `${t.y} · ${t.rt}`}</span></div>
          <div class="p-opts">
            <div class="p-opt"><div class="round">${icon('audio', 36)}</div><span>Audio</span></div>
            <div class="p-opt"><div class="round">${icon('subs', 36)}</div><span>Subtitles</span></div>
            <div class="p-opt"><div class="round">${icon('source', 36)}</div><span>Source</span></div>
            <div class="p-opt"><div class="round">${icon('cast', 36)}</div><span>Cast</span></div>
          </div>
        </header>
        <div class="p-chips"></div>
        <div class="transport">
          <div class="t-btn">${icon('back10', 60, 1.7)}</div>
          <div class="t-btn main"></div>
          <div class="t-btn">${icon('fwd10', 60, 1.7)}</div>
        </div>
        <div class="skip">Skip Intro ${icon('skip', 32)}</div>
        <div class="timeline">
          <div class="chapter"></div>
          <div class="track"><i class="buf"></i><i class="played"></i>${marks.map((x) => `<u style="left:${x}%"></u>`).join('')}<i class="thumb"></i></div>
          <div class="times"></div>
          <div class="ends"></div>
        </div>
      </div>`;
    const menu = (v, o) => P.menu(v, Object.assign({ style: 'right:56px;top:196px;width:600px' }, o));
    const redraw = () => pl.seek(0);
    const zones = {
      opts: {
        sel: '.p-top > .round, .p-opt', down: 'transport',
        enter: () => 1,
        act(v, el, i) {
          if (i === 0) return P.pop();
          if (i === 1) return menu(v, { title: 'Audio', items: D.audio(sources[S.src]), sel: S.audio, pick: (n) => { S.audio = n; redraw(); } });
          if (i === 2) return menu(v, { title: 'Subtitles', items: D.subs, sel: S.subs, pick: (n) => { S.subs = n; } });
          if (i === 3) return menu(v, { title: 'Source', sel: S.src, pick: (n) => { S.src = n; S.audio = 0; redraw(); },
            items: sources.map((x) => ({ label: `${x.q} · ${x.hdr}`, sub: `${x.audio} · ${x.size} · ${x.addon}`, tag: D.isPcm(x, 0) ? 'PCM 7.1' : '' })) });
          off('Cast');
        },
      },
      transport: {
        sel: '.t-btn', up: 'opts', down: ['skip', 'time'], enter: () => 1,
        act: (v, el, i) => (i === 1 ? pl.toggle() : pl.seek(i ? 10 : -10)),
      },
      skip: { sel: '.skip', up: 'transport', left: 'transport', down: 'time', act: (v) => { pl.skipIntro(); P.focus(v, 'transport', 1); } },
      time: { sel: '.timeline', up: ['skip', 'transport'], left: () => pl.seek(-10), right: () => pl.seek(10), act: () => pl.toggle() },
    };
    return { name: 'player', cls: 's-player', html, zones, start: 'skip', init: (v) => { ambient(t); pl.init(v); }, leave: pl.leave, key: pl.key, tap: pl.tap };
  }

  // ---------- Search ----------
  function searchView() {
    let q = '', listening = null;
    const keys = 'abcdefghijklmnopqrstuvwxyz1234567890'.split('');
    const genres = [['Mystery', 'meridian', 'mystery'], ['Sci-Fi', 'paper', 'sci'], ['Adventure', 'hollow', 'adventure'], ['Thriller', 'tidewake', 'thriller']];
    function resultsHtml() {
      const f = D.find(q), main = (q ? f.hits : ids(['hollow', 'meridian', 'static', 'winters', 'lantern'])).slice(0, 5);
      const more = (q ? f.hits.slice(5).concat(f.rest) : T.filter((t) => !main.includes(t))).slice(0, 5);
      return `<div class="res-in">
        <h2>${!q ? 'Popular' : main.length ? `Results <span>for “${q}”</span>` : `No results <span>for “${q}”</span>`}</h2>
        <div class="grid main">${main.map((t) => `<div class="res" data-id="${t.id}">${poster(t)}<b>${t.t}</b><span>${t.y} · ${t.kind}</span></div>`).join('')}</div>
        <h2 class="g-h">Genres</h2>
        <div class="genres">${genres.map(([g, id]) => `<div class="genre" style="--a:${byId[id].pal[1]};--b:${byId[id].pal[2]}">${g}</div>`).join('')}</div>
        <div class="grid more">${more.map((t) => `<div class="res" data-id="${t.id}">${poster(t)}</div>`).join('')}</div>
      </div>`;
    }
    const html = `
      <div class="glow glow-search"></div>
      ${dock('search')}
      <section class="bar-search">
        ${icon('search', 38, 2.2)}<span class="q"><span></span><i class="caret"></i></span>
        <span class="voice">Voice search</span><div class="mic">${icon('mic', 38, 2.1)}</div>
      </section>
      <section class="kb">
        <div class="keys">${keys.map((k) => `<div class="key">${k}</div>`).join('')}</div>
        <div class="keys-actions"><div class="key">${icon('space', 34, 2.2)}</div><div class="key">${icon('bksp', 34)}</div><div class="key sm">Clear</div></div>
        <h3>Recent</h3>
        <div class="chips">${chip('lighthouse', 'lg')}${chip('hollow sun', 'lg')}${chip('paper', 'lg')}</div>
      </section>
      <section class="results"></section>`;

    const shift = (v, down) => { const r = v.el.querySelector('.res-in'); if (r) r.style.transform = `translateY(${down ? -490 : 0}px)`; };
    async function redraw(v) {
      v.el.querySelector('.q > span').textContent = q;
      v.el.querySelector('.voice').textContent = listening ? 'Listening…' : 'Voice search';
      v.el.querySelector('.mic').classList.toggle('listening', !!listening);
      v.el.querySelector('.results').innerHTML = await P.prep(resultsHtml());
      v.zones.res.last = v.zones.more.last = null;
    }
    function listen(v) {
      if (listening) return;
      listening = setTimeout(() => { listening = null; q = 'lighthouse'; redraw(v); }, 1800);
      redraw(v);
    }
    const open = (v, el) => P.push(detailsView(byId[el.dataset.id]));
    const zones = {
      dock: dockZone('search'),
      bar: { sel: '.bar-search .mic', down: 'keys', act: listen },
      keys: { sel: '.keys .key', cols: 6, up: 'bar', down: 'kacts', left: 'dock', right: ['res', 'genres'], act: (v, el) => { q += el.textContent; redraw(v); } },
      kacts: {
        sel: '.keys-actions .key', up: 'keys', down: 'recent', left: 'dock', right: ['res', 'genres'],
        act(v, el, i) { q = i === 0 ? (q && !q.endsWith(' ') ? q + ' ' : q) : i === 1 ? q.slice(0, -1) : ''; redraw(v); },
      },
      recent: { sel: '.kb .chips .chip', up: 'kacts', left: 'dock', right: ['res', 'genres'], act: (v, el) => { q = el.textContent; redraw(v); } },
      res: { sel: '.grid.main .res', cols: 5, up: 'bar', down: 'genres', left: 'keys', focus: (v, el) => { shift(v, false); ambient(byId[el.dataset.id]); }, act: open },
      genres: { sel: '.genre', up: ['res', 'bar'], down: 'more', left: 'keys', focus: (v) => shift(v, false), act: (v, el, i) => { q = genres[i][2]; redraw(v).then(() => P.focus(v, 'genres', i)); } },
      more: { sel: '.grid.more .res', cols: 5, up: 'genres', left: 'keys', focus: (v, el) => { shift(v, true); ambient(byId[el.dataset.id]); }, act: open },
    };
    return { name: 'search', cls: 's-search', html, zones, start: 'keys', init: (v) => { ambient(byId.meridian); return redraw(v); } };
  }

  // Draw the small cards once up front, so typing in Search never waits on artwork.
  P.prep(T.map((t) => poster(t) + wide(t, { variant: 3 })).join('')).then(() => P.push(homeView()));
})();
