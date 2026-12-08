/* Direction B, "Cinema", as an interactive prototype. The markup and classes
 * are the ones ../../src/b-cinema/app.js draws for the PNGs; this file adds
 * the screens' state and what the remote does on each. */
(function () {
  'use strict';
  const { T, byId, sources, icon, logo, poster, wide, backdrop, still } = V;
  const S = { src: 0, audio: 0, subs: 0 };
  const ROW = 1760;
  const chip = (s, cls) => `<span class="chip ${cls || ''}">${s}</span>`;
  const ids = (list) => list.map((i) => byId[i]);
  const off = (name) => P.toast(`${name} is not part of this preview`);

  // ---------- top tab bar ----------
  function tabs(active) {
    const items = ['Home', 'Movies', 'Series', 'Library', 'Addons'];
    return `<header class="top">
      <div class="wordmark">Velvet</div>
      <nav class="tabs">
        <span class="tab ico ${active === 'search' ? 'on' : ''}" data-tab="search">${icon('search', 30, 2.2)}</span>
        ${items.map((i) => `<span class="tab ${i === active ? 'on' : ''}" data-tab="${i}">${i}</span>`).join('')}
        <span class="tab ico" data-tab="Settings">${icon('settings', 30, 2)}</span>
      </nav>
      <div class="clock">21:16</div>
    </header>`;
  }
  function tabsZone(here, down) {
    return {
      sel: '.tab', down, fresh: true,
      enter: (v, list) => list.findIndex((e) => e.classList.contains('on')),
      act(v, el) {
        const k = el.dataset.tab;
        if (k === here) return;
        if (k === 'search') return P.push(searchView());
        if (k === 'Home') { P.home(); return P.focus(P.top(), 'tabs'); }
        off(k);
      },
    };
  }
  // ---------- watchlist and watched ----------
  // One fact per title, shared by Home and Details. The button names its state
  // with its icon, and with a label while it has focus.
  const ACT = {
    list: { ids: new Set(), icons: ['bookmark', 'bookmarkFilled'], labels: ['Add to Watchlist', 'On Watchlist'] },
    seen: { ids: new Set(), icons: ['check', 'check'], labels: ['Mark Watched', 'Watched'] },
  };
  const actInner = (k, t) => { const a = ACT[k], on = +a.ids.has(t.id); return `${icon(a.icons[on], 34, 2.2)}<span class="lbl">${a.labels[on]}</span>`; };
  const actBtn = (k, t) => `<div class="circle act act-${k} ${ACT[k].ids.has(t.id) ? 'on' : ''}" data-act="${k}">${actInner(k, t)}</div>`;
  function actDraw(el, t) {
    el.classList.toggle('on', ACT[el.dataset.act].ids.has(t.id));
    el.innerHTML = actInner(el.dataset.act, t);
  }
  function actToggle(el, t) {
    const set = ACT[el.dataset.act].ids;
    if (!set.delete(t.id)) set.add(t.id);
    actDraw(el, t);
  }
  const logoSize = (t, big, mid, small) => (t.t.length <= 12 ? big : t.t.length <= 18 ? mid : small);

  // ---------- Home ----------
  const FEAT = ids(['hollow', 'lantern', 'meridian', 'ashfall', 'halcyon', 'static']);
  const cwSub = (t) => { const p = D.prog[t.id]; return D.isSeries(t) ? `S${p.s} · E${p.e} · ${p.left}` : p.left; };
  const heroText = (t) => `${logo(t, 'hero-logo')}
    <div class="hero-meta"><span>${t.kind} · ${t.g.join(' · ')} · ${t.rt}</span>${chip('4K')}${chip('Dolby Vision')}${chip('Atmos')}${chip(t.age)}</div>
    <p class="hero-syn">${t.syn}</p>`;

  function homeView() {
    const rows = [
      { top: 576, cls: 'row-cw', title: 'Continue Watching', list: ids(['meridian', 'winters', 'paper', 'engine', 'lantern']) },
      { top: 878, cls: 'row-cat', title: 'Top Picks for You', list: ids(['lantern', 'ashfall', 'orchard', 'tidewake', 'lullaby', 'emberline', 'halcyon', 'choir', 'vantablue', 'kestrel']) },
      { top: 1250, cls: 'row-cat', title: 'New Series', list: T.filter(D.isSeries) },
      { top: 1622, cls: 'row-cat', title: 'Thrillers and Mysteries', list: T.filter((t) => t.g.includes('Thriller') || t.g.includes('Mystery')) },
    ];
    let feat = 0;
    const card = (r, t) => (r.cls === 'row-cw'
      ? wide(t, { cls: 'cw', attrs: `data-id="${t.id}"`, variant: 3, inner: `<div class="cw-scrim"></div>
          <div class="cw-info">${logo(t, 'cw-logo')}<span>${cwSub(t)}</span><div class="bar"><i style="width:${D.prog[t.id].p}%"></i></div></div>` })
      : poster(t, { attrs: `data-id="${t.id}"` }));
    const html = `
      <div class="page">
        <div class="bd">${FEAT.map((t, i) => `<div class="hb ${i ? '' : 'on'}">${backdrop(t, { fx: 0.7 })}</div>`).join('')}<div class="bd-scrim"></div></div>
        <section class="hero hero-home">
          <div class="hero-text" style="--logo:${logoSize(FEAT[0], 128, 100, 84)}px">${heroText(FEAT[0])}</div>
          <div class="hero-btns"><div class="pill">${icon('play', 30)}Play</div>${actBtn('list', FEAT[0])}<div class="circle">${icon('info', 34, 2)}</div></div>
        </section>
        <div class="dots">${FEAT.map((t, i) => `<i class="${i ? '' : 'on'}"></i>`).join('')}</div>
        ${rows.map((r, i) => `<section class="row ${r.cls}" data-row="${i}" style="top:${r.top}px"><h2>${r.title}</h2><div class="cards">${r.list.map((t) => card(r, t)).join('')}</div></section>`).join('')}
      </div>
      ${tabs('Home')}`;

    function scrollTo(v, row) {
      const y = row > 0 ? rows[row].top - 210 : 0;
      const page = v.el.querySelector('.page');
      page.style.transform = `translateY(${-y}px)`;
      page.classList.toggle('scrolled', row > 0);
      v.el.querySelectorAll('.row').forEach((r, i) => r.classList.toggle('above', i < row));
    }
    function feature(v, d) {
      feat = (feat + d + FEAT.length) % FEAT.length;
      v.el.querySelectorAll('.hb').forEach((e, i) => e.classList.toggle('on', i === feat));
      v.el.querySelectorAll('.dots i').forEach((e, i) => e.classList.toggle('on', i === feat));
      actDraw(v.el.querySelector('.act'), FEAT[feat]);
      const text = v.el.querySelector('.hero-text');
      text.classList.add('swap');
      setTimeout(() => {
        text.style.setProperty('--logo', logoSize(FEAT[feat], 128, 100, 84) + 'px');
        text.innerHTML = heroText(FEAT[feat]);
        text.classList.remove('swap');
      }, 140);
    }
    const zones = {
      tabs: Object.assign(tabsZone('Home', 'hero'), { focus: (v) => scrollTo(v, -1) }),
      hero: {
        sel: '.hero-btns > *', up: 'tabs', down: 'row0',
        left: (v) => feature(v, -1), right: (v) => feature(v, 1),
        focus: (v) => scrollTo(v, -1),
        act(v, el, i) {
          if (i === 0) return P.push(playerView(FEAT[feat]));
          if (i === 2) return P.push(detailsView(FEAT[feat]));
          actToggle(el, FEAT[feat]);
        },
      },
      dots: { sel: '.dots i', act: (v, el, i) => { feature(v, i - feat); P.focus(v, 'hero'); } },
    };
    rows.forEach((r, i) => {
      zones['row' + i] = {
        sel: `[data-row="${i}"] .cards > *`, up: i ? 'row' + (i - 1) : 'hero', down: 'row' + (i + 1),
        focus(v, el, n, list) { P.rowTo(el.parentNode, list, n, ROW); scrollTo(v, i); },
        act: (v, el) => P.push(detailsView(byId[el.dataset.id])),
      };
    });
    return { name: 'home', cls: 's-home', html, zones, start: 'hero', resume: (v) => actDraw(v.el.querySelector('.act'), FEAT[feat]) };
  }

  // ---------- Title Details ----------
  function detailsView(t) {
    const series = D.isSeries(t), prog = D.prog[t.id], cur = D.cur(t);
    const st = { s: cur ? cur.s : 0, e: cur ? cur.e : 0 };
    const playLabel = () => (series ? `${prog ? 'Resume' : 'Play'} S${cur.s} · E${cur.e}` : prog ? 'Resume' : 'Play');
    const srcLabel = () => `${icon('source', 30)}Source · ${sources[S.src].q} ${sources[S.src].hdr}${icon('chevR', 26, 2.6)}`;
    const sheetRows = () => sources.map((s, i) => `<div class="src">
      <div class="src-main"><b>${s.q} · ${s.hdr}</b><span>${s.audio} · ${s.size}</span></div>
      <div class="src-addon">${i === S.src ? icon('check', 30, 2.8) : ''}${D.isPcm(s, 0) ? '<u class="pcm-tag">PCM 7.1</u>' : ''}<em>${s.addon}</em></div></div>`).join('');
    function rowHtml() {
      if (!series) {
        return `<h2>More Like This</h2><div class="cards">${D.related(t, 8).map((r) => `<div class="ep" data-id="${r.id}">
          ${wide(r, { variant: 3 })}<small>${r.y} · ${r.kind}</small><b>${r.t}</b></div>`).join('')}</div>`;
      }
      const list = D.eps(t, st.s), here = prog && prog.s === st.s;
      return `<h2><span class="season">Season ${st.s} ${icon('chevD', 26, 2.6)}</span><span>${list.length} episodes</span></h2>
        <div class="cards">${list.map((e) => `<div class="ep ${here && e.n === prog.e ? 'now' : ''}">
          ${wide(still(t, e.n + ((st.s + 1) % 3) * 10), { inner: here && e.n === prog.e ? `<div class="bar inset"><i style="width:${prog.p}%"></i></div>`
            : (prog && (st.s < prog.s || (here && e.n < prog.e)) ? `<span class="seen">${icon('check', 22, 3)}</span>` : '') })}
          <small>Episode ${e.n} · ${e.d}</small><b>${e.t}</b></div>`).join('')}</div>`;
    }
    const html = `
      <div class="bd bd-full"><div class="hb on">${backdrop(t, { fx: 0.78, variant: 1 })}</div><div class="bd-scrim"></div></div>
      <section class="hero hero-details">
        <div class="hero-text" style="--logo:120px">${logo(t, 'hero-logo')}
          <div class="hero-meta"><span>${t.kind} · ${t.g.join(' · ')} · ${t.y}</span>${chip('4K')}${chip('Dolby Vision')}${chip('Atmos')}${chip(t.age)}</div>
          <p class="hero-syn">${t.syn}</p></div>
        <div class="hero-btns">
          <div class="pill play">${icon('play', 30)}${playLabel()}</div>
          <div class="pill glass source">${srcLabel()}</div>
          ${actBtn('list', t)}${actBtn('seen', t)}
        </div>
      </section>
      <section class="row row-eps">${rowHtml()}</section>
      <aside class="sheet shut">
        <h3>Choose Source</h3>
        <p>${series ? `Season ${cur.s} · Episode ${cur.e} · ${D.eps(t, cur.s)[cur.e - 1].t}` : `${t.y} · ${t.rt}`}</p>
        <div class="sheet-list">${sheetRows()}</div>
      </aside>`;

    function sheet(v, open) {
      v.el.querySelector('.sheet').classList.toggle('shut', !open);
      v.el.querySelector('.source').classList.toggle('open', open);
      v.trap = open ? ['sheet'] : null;
      if (open) P.focus(v, 'sheet', S.src); else P.focus(v, 'btns', 1);
    }
    async function redrawRow(v) {
      v.el.querySelector('.row-eps').innerHTML = await P.prep(rowHtml());
      v.zones.eps.last = null;
    }
    const zones = {
      btns: {
        sel: '.hero-btns > *', down: series ? 'season' : 'eps',
        act(v, el, i) {
          if (i === 0) return P.push(playerView(t, cur && cur.s, cur && cur.e));
          if (i === 1) return sheet(v, true);
          actToggle(el, t);
        },
      },
      season: {
        sel: '.season', up: 'btns', down: 'eps',
        act: (v) => P.menu(v, {
          title: 'Season', sel: st.s - 1, style: 'left:80px;bottom:392px;width:420px',
          items: Array.from({ length: D.seasons }, (x, i) => ({ label: `Season ${i + 1}`, sub: `${D.eps(t, i + 1).length} episodes` })),
          pick: async (i) => { st.s = i + 1; await redrawRow(v); P.focus(v, 'season'); },
        }),
      },
      eps: {
        sel: '.row-eps .cards > *', up: series ? 'season' : 'btns',
        enter: (v, list) => Math.max(0, list.findIndex((e) => e.classList.contains('now'))),
        focus: (v, el, i, list) => P.rowTo(el.parentNode, list, i, ROW),
        act: (v, el, i) => (series ? P.push(playerView(t, st.s, i + 1)) : P.push(detailsView(byId[el.dataset.id]))),
      },
      sheet: {
        sel: '.sheet .src', cols: 1, on: (v) => !!v.trap,
        act(v, el, i) {
          S.src = i; S.audio = 0;
          v.el.querySelector('.sheet-list').innerHTML = sheetRows();
          v.el.querySelector('.source').innerHTML = srcLabel();
          sheet(v, false);
        },
      },
    };
    return {
      name: 'details', cls: 's-details', html, zones, start: 'btns',
      back(v) { if (v.trap && !v.menuClose) { sheet(v, false); return true; } },
      resume(v) { v.el.querySelector('.sheet-list').innerHTML = sheetRows(); v.el.querySelector('.source').innerHTML = srcLabel(); },
    };
  }

  // ---------- Player ----------
  function playerView(t, s, e) {
    const ep = s ? D.eps(t, s)[e - 1] : null;
    const pl = P.player({
      dur: D.seconds(ep ? ep.d : t.rt),
      rest: () => (pl.inIntro() ? 'skip' : 'time'),
      render(v, st) {
        const q = (x) => v.el.querySelector(x), pct = (st.pos / st.dur) * 100, src = sources[S.src];
        q('.played').style.width = pct + '%';
        q('.thumb').style.left = `calc(${pct}% - 5px)`;
        q('.buf').style.width = Math.min(100, pct + 12.7) + '%';
        q('.intro').style.cssText = `left:${(D.INTRO[0] / st.dur) * 100}%;width:${((D.INTRO[1] - D.INTRO[0]) / st.dur) * 100}%`;
        q('.times').innerHTML = `<span>${D.clock(st.pos)}</span><span>−${D.clock(st.dur - st.pos)}</span>`;
        q('.p-state').innerHTML = `${icon(st.playing ? 'pause' : 'play', 40)}<span>${st.playing ? 'Ends at ' + D.endsAt(st.dur - st.pos) : 'Paused'}</span>`;
        q('.p-badges').innerHTML = chip(src.q, 'lg') + chip(src.hdr, 'lg')
          + (D.isPcm(src, S.audio) ? '<span class="chip lg pcm"><i></i>PCM 7.1<em>TrueHD decoded on TV</em></span>' : '');
        q('.skip').classList.toggle('gone', !pl.inIntro());
        if (!pl.inIntro() && v.cur && v.cur.id === 'skip') P.focus(v, 'time');
      },
    });
    const html = `
      <div class="frame">${backdrop(t, { fx: 0.5, variant: 2 })}<div class="frame-dim"></div></div>
      <div class="hud">
        <header class="p-top">
          <div class="p-title"><b>${t.t}</b><span>${ep ? `S${s}, E${e} · ${ep.t}` : `${t.y} · ${t.rt}`}</span></div>
          <div class="p-badges"></div>
        </header>
        <div class="skip">${icon('skip', 32)}Skip Intro</div>
        <div class="p-opts">
          <div class="opt">${icon('audio', 32)}Audio</div>
          <div class="opt">${icon('subs', 32)}Subtitles</div>
          <div class="opt">${icon('source', 32)}Source</div>
          <div class="opt">${icon('cast', 32)}Cast</div>
        </div>
        <div class="p-state"></div>
        <div class="timeline">
          <div class="track"><i class="buf"></i><i class="intro"></i><i class="played"></i><i class="thumb"></i></div>
          <div class="times"></div>
        </div>
      </div>`;
    function menu(v, o) {
      v.el.classList.add('menu-open');
      P.menu(v, Object.assign({ style: 'right:80px;bottom:292px;width:620px', closed: () => v.el.classList.remove('menu-open') }, o));
    }
    const redraw = (v) => pl.seek(0);
    const zones = {
      skip: { sel: '.skip', down: 'opts', act: (v) => { pl.skipIntro(); P.focus(v, 'time'); } },
      opts: {
        sel: '.opt', up: 'skip', down: 'time',
        act(v, el, i) {
          if (i === 0) return menu(v, { title: 'Audio', items: D.audio(sources[S.src]), sel: S.audio, pick: (n) => { S.audio = n; redraw(v); } });
          if (i === 1) return menu(v, { title: 'Subtitles', items: D.subs, sel: S.subs, pick: (n) => { S.subs = n; } });
          if (i === 2) return menu(v, { title: 'Source', sel: S.src, pick: (n) => { S.src = n; S.audio = 0; redraw(v); },
            items: sources.map((x) => ({ label: `${x.q} · ${x.hdr}`, sub: `${x.audio} · ${x.size} · ${x.addon}`, tag: D.isPcm(x, 0) ? 'PCM 7.1' : '' })) });
          off('Cast');
        },
      },
      time: { sel: '.timeline', up: 'opts', left: () => pl.seek(-10), right: () => pl.seek(10), act: () => pl.toggle() },
    };
    return { name: 'player', cls: 's-player', html, zones, start: 'skip', init: pl.init, leave: pl.leave, key: pl.key, tap: pl.tap };
  }

  // ---------- Search ----------
  function searchView() {
    let q = '', mode = 'abc', listening = null;
    const keys = () => (mode === 'abc' ? 'abcdefghijklmnopqrstuvwxyz' : "1234567890-'&:.!").split('');
    const lettersHtml = () => keys().map((k) => `<span class="k">${k}</span>`).join('');
    function resultsHtml() {
      const f = D.find(q), topList = (q ? f.hits : ids(['hollow', 'meridian', 'static', 'winters'])).slice(0, 4);
      const more = (q ? f.hits.slice(4).concat(f.rest) : T.filter((t) => !topList.includes(t))).slice(0, 12);
      if (q && !f.hits.length) return `<section class="row row-top"><h2>No results for “${q}”</h2></section>`;
      return `<section class="row row-top">
          <h2>${q ? 'Top Results' : 'Trending Now'}</h2>
          <div class="cards">${topList.map((t) => `<div class="tr" data-id="${t.id}">${wide(t, { variant: 3 })}<b>${t.t}</b><small>${t.y} · ${t.kind} · ${t.g[0]}</small></div>`).join('')}</div>
        </section>
        <section class="row row-more">
          <h2>Movies &amp; Series</h2>
          <div class="cards">${more.map((t) => poster(t, { attrs: `data-id="${t.id}"` })).join('')}</div>
        </section>`;
    }
    const html = `
      ${tabs('search')}
      <section class="query">
        <div class="q-text"><span></span><i class="caret"></i></div>
        <div class="q-hint">Movies, series, cast</div>
      </section>
      <section class="line-kb">
        <div class="mic">${icon('mic', 38, 2)}</div>
        <div class="letters">${lettersHtml()}</div>
        <div class="kb-actions"><span class="ka mode">123</span><span class="ka">${icon('space', 32, 2.2)}</span><span class="ka">${icon('bksp', 32)}</span></div>
      </section>
      <div class="rows"></div>`;

    function shift(v, down) {
      v.el.querySelector('.rows').style.transform = `translateY(${down ? -418 : 0}px)`;
      const topRow = v.el.querySelector('.row-top');
      if (topRow) topRow.classList.toggle('above', down);
    }
    async function redraw(v) {
      v.el.querySelector('.q-text span').textContent = listening ? 'Listening…' : q;
      v.el.querySelector('.q-text').classList.toggle('dim', !!listening);
      v.el.querySelector('.mic').classList.toggle('listening', !!listening);
      v.el.querySelector('.rows').innerHTML = await P.prep(resultsHtml());
      v.zones.top.last = v.zones.more.last = null;
      shift(v, false);
    }
    function listen(v) {
      if (listening) return;
      listening = setTimeout(() => { listening = null; q = 'lighthouse'; redraw(v); }, 1800);
      redraw(v);
    }
    const zones = {
      tabs: tabsZone('search', 'kb'),
      kb: {
        sel: '.mic, .k, .ka', up: 'tabs', down: ['top', 'more'],
        enter: () => 1,
        act(v, el, i) {
          const n = keys().length;
          if (i === 0) return listen(v);
          if (i <= n) q += el.textContent;
          else if (i === n + 1) {
            mode = mode === 'abc' ? '123' : 'abc';
            v.el.querySelector('.letters').innerHTML = lettersHtml();
            el.textContent = mode === 'abc' ? '123' : 'abc';
            return P.focus(v, 'kb', keys().length + 1);
          } else if (i === n + 2) { if (q && !q.endsWith(' ')) q += ' '; } else q = q.slice(0, -1);
          redraw(v);
        },
      },
      top: {
        sel: '.row-top .tr', up: 'kb', down: 'more',
        focus(v, el, i, list) { P.rowTo(el.parentNode, list, i, ROW); shift(v, false); },
        act: (v, el) => P.push(detailsView(byId[el.dataset.id])),
      },
      more: {
        sel: '.row-more .poster', up: ['top', 'kb'],
        focus(v, el, i, list) { P.rowTo(el.parentNode, list, i, ROW); shift(v, true); },
        act: (v, el) => P.push(detailsView(byId[el.dataset.id])),
      },
    };
    return { name: 'search', cls: 's-search', html, zones, start: 'kb', init: redraw };
  }

  // Draw the small cards once up front, so typing in Search never waits on artwork.
  P.prep(T.map((t) => poster(t) + wide(t, { variant: 3 })).join('')).then(() => P.push(homeView()));
})();
