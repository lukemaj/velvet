/* Direction B, "Cinema": full-bleed artwork, a floating top tab bar, title
 * lockups and white pill buttons. Neutral black so the artwork carries colour. */
(function () {
  'use strict';
  const { byId, episodes, sources, icon, logo, poster, wide, backdrop, still, mount } = V;
  const show = byId.meridian;

  function tabs(active) {
    const items = ['Home', 'Movies', 'Series', 'Library', 'Addons'];
    return `<header class="top">
      <div class="wordmark">Velvet</div>
      <nav class="tabs">
        <span class="tab ico ${active === 'search' ? 'on' : ''}">${icon('search', 30, 2.2)}</span>
        ${items.map((i) => `<span class="tab ${i === active ? 'on' : ''}">${i}</span>`).join('')}
        <span class="tab ico">${icon('settings', 30, 2)}</span>
      </nav>
      <div class="clock">21:16</div>
    </header>`;
  }
  const chip = (s, cls) => `<span class="chip ${cls || ''}">${s}</span>`;

  const screens = {
    home() {
      const feat = byId.hollow;
      const cw = [
        { t: show, sub: 'S2 · E4 · 31 min left', p: 41 },
        { t: byId.winters, sub: 'S1 · E7 · 9 min left', p: 84 },
        { t: byId.paper, sub: 'S3 · E2 · 22 min left', p: 35 },
        { t: byId.engine, sub: '48 min left', p: 61 },
        { t: byId.lantern, sub: '1 h 40 min left', p: 22 },
      ];
      const picks = ['lantern', 'ashfall', 'orchard', 'tidewake', 'lullaby', 'emberline', 'halcyon', 'choir', 'vantablue', 'kestrel'].map((i) => byId[i]);
      return `
      <div class="bd">${backdrop(feat, { fx: 0.7 })}<div class="bd-scrim"></div></div>
      ${tabs('Home')}
      <section class="hero">
        ${logo(feat, 'hero-logo')}
        <div class="hero-meta"><span>${feat.kind} · ${feat.g.join(' · ')} · ${feat.rt}</span>${chip('4K')}${chip('Dolby Vision')}${chip('Atmos')}${chip(feat.age)}</div>
        <p class="hero-syn">${feat.syn}</p>
        <div class="hero-btns"><div class="pill">${icon('play', 30)}Play</div><div class="circle">${icon('plus', 34, 2.2)}</div><div class="circle">${icon('info', 34, 2)}</div></div>
      </section>
      <div class="dots"><i class="on"></i><i></i><i></i><i></i><i></i><i></i></div>
      <section class="row row-cw">
        <h2>Continue Watching</h2>
        <div class="cards">${cw.map((c, i) => wide(c.t, { cls: 'cw' + (i === 0 ? ' focus' : ''), variant: 3, inner: `
          <div class="cw-scrim"></div>
          <div class="cw-info ${i === 4 ? 'peek-hide' : ''}">${logo(c.t, 'cw-logo')}<span>${c.sub}</span><div class="bar"><i style="width:${c.p}%"></i></div></div>` })).join('')}</div>
      </section>
      <section class="row row-cat">
        <h2>Top Picks for You</h2>
        <div class="cards">${picks.map((t) => poster(t)).join('')}</div>
      </section>`;
    },

    details() {
      return `
      <div class="bd bd-full">${backdrop(show, { fx: 0.78, variant: 1 })}<div class="bd-scrim"></div></div>
      <section class="hero hero-details">
        ${logo(show, 'hero-logo')}
        <div class="hero-meta"><span>${show.kind} · ${show.g.join(' · ')} · ${show.y}</span>${chip('4K')}${chip('Dolby Vision')}${chip('Atmos')}${chip(show.age)}</div>
        <p class="hero-syn">${show.syn}</p>
        <div class="hero-btns">
          <div class="pill">${icon('play', 30)}Resume S2 · E4</div>
          <div class="pill glass open">${icon('source', 30)}Source · 4K Dolby Vision${icon('chevR', 26, 2.6)}</div>
          <div class="circle">${icon('plus', 34, 2.2)}</div><div class="circle">${icon('check', 34, 2.2)}</div>
        </div>
      </section>
      <aside class="sheet">
        <h3>Choose Source</h3>
        <p>Season 2 · Episode 4 · The Tide Ledger</p>
        ${sources.map((s, i) => `<div class="src ${i === 1 ? 'focus' : ''}">
          <div class="src-main"><b>${s.q} · ${s.hdr}</b><span>${s.audio} · ${s.size}</span></div>
          <div class="src-addon">${i === 0 ? icon('check', 30, 2.8) : ''}<em>${s.addon}</em></div></div>`).join('')}
      </aside>
      <section class="row row-eps">
        <h2>Season 2 ${icon('chevD', 26, 2.6)}<span>6 episodes</span></h2>
        <div class="cards">${episodes.map((e) => `<div class="ep ${e.n === 4 ? 'now' : ''}">
          ${wide(still(show, e.n), { inner: e.n === 4 ? '<div class="bar inset"><i style="width:41%"></i></div>' : (e.n < 4 ? `<span class="seen">${icon('check', 22, 3)}</span>` : '') })}
          <small class="${e.n === 6 ? 'peek-hide' : ''}">Episode ${e.n} · ${e.d}</small><b class="${e.n === 6 ? 'peek-hide' : ''}">${e.t}</b></div>`).join('')}</div>
      </section>`;
    },

    player() {
      return `
      <div class="frame">${backdrop(show, { fx: 0.5, variant: 2 })}<div class="frame-dim"></div></div>
      <header class="p-top">
        <div class="p-title"><b>${show.t}</b><span>S2, E4 · The Tide Ledger</span></div>
        <div class="p-badges">${chip('4K', 'lg')}${chip('Dolby Vision', 'lg')}<span class="chip lg pcm"><i></i>PCM 7.1<em>TrueHD decoded on TV</em></span></div>
      </header>
      <div class="skip focus">${icon('skip', 32)}Skip Intro</div>
      <div class="p-opts">
        <div class="opt">${icon('audio', 32)}Audio</div>
        <div class="opt">${icon('subs', 32)}Subtitles</div>
        <div class="opt">${icon('source', 32)}Source</div>
        <div class="opt">${icon('cast', 32)}Cast</div>
      </div>
      <div class="p-state">${icon('pause', 40)}<span>Ends at 21:47</span></div>
      <div class="timeline">
        <div class="track"><i class="buf"></i><i class="intro"></i><i class="played"></i><i class="thumb"></i></div>
        <div class="times"><span>2:14</span><span>−49:46</span></div>
      </div>`;
    },

    search() {
      const letters = 'abcdefghijklmnopqrstuvwxyz'.split('');
      const top = ['tidewake', 'meridian', 'lighthouse', 'sable'].map((i) => byId[i]);
      const more = ['halcyon', 'kestrel', 'winters', 'ghosts', 'orchard', 'vantablue', 'hollow', 'paper', 'copper'].map((i) => byId[i]);
      return `
      ${tabs('search')}
      <section class="query">
        <div class="q-text">tide<i class="caret"></i></div>
        <div class="q-hint">Movies, series, cast</div>
      </section>
      <section class="line-kb">
        <div class="mic">${icon('mic', 38, 2)}</div>
        <div class="letters">${letters.map((k) => `<span class="k ${k === 'e' ? 'focus' : ''}">${k}</span>`).join('')}</div>
        <div class="kb-actions"><span class="ka">123</span><span class="ka">${icon('space', 32, 2.2)}</span><span class="ka">${icon('bksp', 32)}</span></div>
      </section>
      <section class="row row-top">
        <h2>Top Results</h2>
        <div class="cards">${top.map((t) => `<div class="tr">${wide(t, { variant: 3 })}<b>${t.t}</b><small>${t.y} · ${t.kind} · ${t.g[0]}</small></div>`).join('')}</div>
      </section>
      <section class="row row-more">
        <h2>Movies &amp; Series</h2>
        <div class="cards">${more.map((t) => poster(t)).join('')}</div>
      </section>`;
    },
  };

  window.render = function (name) { mount(screens[name]()); };
})();
