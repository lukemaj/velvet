/* Direction C, "Ambient": true black, rounded cards, chips, and one accent
 * colour taken from the focused title's artwork. No full-screen backdrops. */
(function () {
  'use strict';
  const { byId, episodes, sources, icon, logo, poster, wide, backdrop, still, mount, mix } = V;
  const show = byId.meridian;

  // The accent follows the focused title. One CSS variable drives ring, glow and fills.
  function ambient(t) {
    const s = document.getElementById('screen').style;
    s.setProperty('--acc', t.pal[3]);
    s.setProperty('--acc-deep', mix(t.pal[3], '#000000', 0.62));
    s.setProperty('--tint1', mix(t.pal[1], '#000000', 0.25));
    s.setProperty('--tint2', mix(t.pal[2], '#000000', 0.45));
  }
  function dock(active) {
    const items = ['search', 'home', 'film', 'library', 'addons', 'settings'];
    return `<nav class="dock">${items.map((i) => `<div class="dock-item ${i === active ? 'on' : ''}">${icon(i, 34, 2)}</div>`).join('')}</nav>`;
  }
  const chip = (s, cls) => `<span class="chip ${cls || ''}">${s}</span>`;

  const screens = {
    home() {
      const feat = byId.lantern, next = byId.halcyon, focus = byId.hollow;
      ambient(focus);
      const cw = [
        { t: show, a: 'Episode 4', b: 'S2:E4 · The Tide Ledger', p: 41 },
        { t: focus, a: 'Hollow Sun', b: '1 h 12 min left', p: 50 },
        { t: byId.winters, a: 'Episode 7', b: 'S1:E7 · Thaw', p: 84 },
        { t: byId.paper, a: 'Episode 2', b: 'S3:E2 · Stapler', p: 35 },
        { t: byId.engine, a: 'The Quiet Engine', b: '48 min left', p: 61 },
      ];
      const pop = ['ashfall', 'orchard', 'tidewake', 'lullaby', 'emberline', 'halcyon', 'choir', 'vantablue', 'kestrel', 'marrow'].map((i) => byId[i]);
      return `
      <div class="glow glow-home"></div>
      ${dock('home')}
      <section class="carousel">
        <div class="slide">${backdrop(feat, { fx: 0.74 })}
          <div class="slide-shade"></div>
          <span class="tag">${icon('star', 20)}Recently added</span>
          <div class="slide-card">
            ${poster(feat, { cls: 'mini' })}
            <div class="slide-text">${logo(feat, 'slide-logo')}<p>${feat.syn}</p>
              <div class="chips">${chip(icon('star', 20) + feat.r)}${chip(feat.y)}${chip(feat.age)}${chip('4K · Dolby Vision')}</div></div>
          </div>
        </div>
        <div class="slide next">${backdrop(next, { fx: 0.2 })}</div>
      </section>
      <div class="dots"><i></i><i></i><i class="on"></i><i></i><i></i><i></i><i></i></div>
      <section class="row row-cw">
        <h2>Continue watching</h2>
        <div class="cards">${cw.map((c, i) => wide(c.t, { cls: 'cw' + (i === 1 ? ' focus' : ''), variant: 3, inner: `
          <div class="cw-scrim"></div>
          <div class="cw-info ${i === 4 ? 'peek-hide' : ''}"><b>${c.a}</b><span>${c.b}</span></div>
          <div class="bar ${i === 4 ? 'peek-hide' : ''}" style="--c:${c.t.pal[3]}"><i style="width:${c.p}%"></i></div>` })).join('')}</div>
      </section>
      <section class="row row-cat">
        <h2>Popular movies</h2>
        <div class="cards">${pop.map((t) => poster(t)).join('')}</div>
      </section>`;
    },

    details() {
      ambient(show);
      return `
      <div class="glow glow-details"></div>
      ${dock('home')}
      ${poster(show, { cls: 'big' })}
      <section class="info">
        <div class="chips">${chip(show.age)}${chip(icon('star', 20) + show.r)}${chip(show.y + '–')}${show.g.map((g) => chip(g)).join('')}</div>
        <h1>${show.t}</h1>
        <p class="sub">Season 2 · Episode 4 · The Tide Ledger</p>
        <div class="play-row">
          <div class="play"><i style="width:41%"></i><span>31 min left ${icon('play', 30)}</span></div>
          <div class="round">${icon('heart', 36, 2)}</div>
          <div class="round">${icon('check', 36, 2.2)}</div>
        </div>
        <h3>Source</h3>
        ${sources.slice(0, 3).map((s, i) => `<div class="src ${i === 0 ? 'sel' : ''} ${i === 1 ? 'focus' : ''}">
          <i class="radio"></i>
          <div class="src-main"><b>${s.q} · ${s.hdr}</b><span>${s.audio}</span></div>
          <div class="src-side"><b>${s.size}</b><span>${s.addon}</span></div></div>`).join('')}
        <div class="chips tech">${chip('3840×2160')}${chip('HEVC')}${chip('78 Mbps')}${chip('24 fps')}${chip('MKV')}</div>
      </section>
      <section class="eplist">
        <div class="eplist-head">${chip('Season 2 ' + icon('chevD', 22, 2.6), 'lg')}<span>6 episodes</span></div>
        ${episodes.slice(1, 6).map((e) => `<div class="eprow ${e.n === 4 ? 'now' : ''}">
          ${wide(still(show, e.n), { inner: e.n === 4 ? '<div class="bar"><i style="width:41%"></i></div>' : '' })}
          <div class="eprow-text"><b>${e.n}. ${e.t}</b><span>${e.d}${e.n < 4 ? ' · Watched' : e.n === 4 ? ' · 31 min left' : ''}</span></div></div>`).join('')}
      </section>`;
    },

    player() {
      ambient(show);
      return `
      <div class="frame">${backdrop(show, { fx: 0.5, variant: 2 })}<div class="frame-dim"></div></div>
      <header class="p-top">
        <div class="round">${icon('close', 34, 2.4)}</div>
        <div class="p-title"><b>${show.t}</b><span>S2:E4 · The Tide Ledger</span></div>
        <div class="p-opts">
          <div class="p-opt"><div class="round">${icon('audio', 36)}</div><span>Audio</span></div>
          <div class="p-opt"><div class="round">${icon('subs', 36)}</div><span>Subtitles</span></div>
          <div class="p-opt"><div class="round">${icon('source', 36)}</div><span>Source</span></div>
          <div class="p-opt"><div class="round">${icon('cast', 36)}</div><span>Cast</span></div>
        </div>
      </header>
      <div class="p-chips">${chip('4K', 'lg')}${chip('Dolby Vision', 'lg')}<span class="chip lg pcm">${icon('audio', 24, 2.4)}PCM 7.1<em>decoded from TrueHD</em></span></div>
      <div class="transport">
        <div class="t-btn">${icon('back10', 60, 1.7)}</div>
        <div class="t-btn main">${icon('pause', 72)}</div>
        <div class="t-btn">${icon('fwd10', 60, 1.7)}</div>
      </div>
      <div class="skip focus">Skip Intro ${icon('skip', 32)}</div>
      <div class="timeline">
        <div class="chapter">Intro</div>
        <div class="track"><i class="buf"></i><i class="played"></i>${[5.8, 21, 38, 55, 73, 94].map((x) => `<u style="left:${x}%"></u>`).join('')}<i class="thumb"></i></div>
        <div class="times"><span>2:14</span><span>−49:46</span></div>
        <div class="ends">Ends at 21:47</div>
      </div>`;
    },

    search() {
      ambient(show);
      const keys = 'abcdefghijklmnopqrstuvwxyz1234567890'.split('');
      const res = ['tidewake', 'meridian', 'lighthouse', 'sable', 'halcyon'].map((i) => byId[i]);
      const more = ['kestrel', 'winters', 'ghosts', 'orchard', 'vantablue'].map((i) => byId[i]);
      const genres = [['Mystery', 'meridian'], ['Sci-Fi', 'paper'], ['Adventure', 'hollow'], ['Thriller', 'tidewake']];
      return `
      <div class="glow glow-search"></div>
      ${dock('search')}
      <section class="bar-search">
        ${icon('search', 38, 2.2)}<span class="q">tide<i class="caret"></i></span>
        <span class="voice">Voice search</span><div class="mic">${icon('mic', 38, 2.1)}</div>
      </section>
      <section class="kb">
        <div class="keys">${keys.map((k) => `<div class="key ${k === 'e' ? 'focus' : ''}">${k}</div>`).join('')}</div>
        <div class="keys-actions"><div class="key">${icon('space', 34, 2.2)}</div><div class="key">${icon('bksp', 34)}</div><div class="key sm">Clear</div></div>
        <h3>Recent</h3>
        <div class="chips">${chip('lighthouse', 'lg')}${chip('hollow sun', 'lg')}${chip('paper', 'lg')}</div>
      </section>
      <section class="results">
        <h2>Results <span>for “tide”</span></h2>
        <div class="grid">${res.map((t) => `<div class="res">${poster(t)}<b>${t.t}</b><span>${t.y} · ${t.kind}</span></div>`).join('')}</div>
        <h2 class="g-h">Genres</h2>
        <div class="genres">${genres.map(([g, id]) => `<div class="genre" style="--a:${byId[id].pal[1]};--b:${byId[id].pal[2]}">${g}</div>`).join('')}</div>
        <div class="grid more">${more.map((t) => `<div class="res">${poster(t)}</div>`).join('')}</div>
      </section>`;
    },
  };

  window.render = function (name) { mount(screens[name]()); };
})();
