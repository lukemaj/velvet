/* Direction A, "Board": a left icon rail, a preview pane for the focused
 * title and rows anchored under it. */
(function () {
  'use strict';
  const { byId, episodes, sources, icon, logo, poster, wide, backdrop, still, mount } = V;
  const hero = byId.meridian;

  function rail(active) {
    const items = [['search', 'Search'], ['board', 'Board'], ['compass', 'Discover'], ['library', 'Library'], ['addons', 'Addons'], ['settings', 'Settings']];
    return `<nav class="rail">
      <div class="mark">V</div>
      <div class="rail-items">${items.map(([i]) => `<div class="rail-item ${i === active ? 'on' : ''}">${icon(i, 40, 2)}</div>`).join('')}</div>
    </nav>`;
  }
  function meta(t, extra) {
    return `<div class="meta"><span>${t.y}${t.kind === 'Series' ? '–' : ''}</span><span class="rate">${icon('star', 22)}${t.r}</span><span>${t.rt}</span><span class="age">${t.age}</span>${extra || ''}</div>`;
  }

  const screens = {
    home() {
      const cw = [
        { t: hero, ep: 'S2 · E4', left: '31 min left', p: 41 },
        { t: byId.hollow, ep: 'Movie', left: '1 h 12 min left', p: 50 },
        { t: byId.winters, ep: 'S1 · E7', left: '9 min left', p: 84 },
        { t: byId.paper, ep: 'S3 · E2', left: '22 min left', p: 35 },
        { t: byId.engine, ep: 'Movie', left: '48 min left', p: 61 },
      ];
      const row2 = ['winters', 'lighthouse', 'copper', 'static', 'sable', 'thornfield', 'paper', 'meridian', 'lantern'].map((i) => byId[i]);
      return `
      <div class="bd">${backdrop(hero, { fx: 0.62 })}<div class="bd-scrim"></div></div>
      ${rail('board')}
      <section class="preview">
        <div class="eyebrow">Continue watching · Season 2 · Episode 4</div>
        ${logo(hero, 'preview-logo')}
        ${meta(hero)}
        <div class="genres">${hero.g.join('  ·  ')}</div>
        <p class="syn">${hero.syn}</p>
      </section>
      <section class="row row-cw">
        <h2>Continue Watching</h2>
        <div class="cards">${cw.map((c, i) => wide(c.t, { cls: 'cw' + (i === 0 ? ' focus' : ''), variant: 3, inner: `
          <div class="cw-scrim"></div>
          <div class="cw-info">${logo(c.t, 'cw-logo')}<div class="cw-sub"><b>${c.ep}</b><span>${c.left}</span></div></div>
          <div class="bar"><i style="width:${c.p}%"></i></div>` })).join('')}</div>
      </section>
      <section class="row row-cat">
        <h2>Popular Series <span>Aurora Catalog</span></h2>
        <div class="cards">${row2.map((t) => poster(t)).join('')}</div>
      </section>`;
    },

    details() {
      return `
      <div class="bd bd-details">${backdrop(hero, { fx: 0.66, variant: 1 })}<div class="bd-scrim"></div></div>
      ${rail('board')}
      <section class="preview details-head">
        ${logo(hero, 'preview-logo')}
        ${meta(hero, `<span>${hero.g.join(' · ')}</span>`)}
        <p class="syn">${hero.syn}</p>
      </section>
      <section class="seasons">
        <div class="tabs"><span>Season 1</span><span class="on">Season 2</span><span>Specials</span></div>
        <div class="eps">${episodes.map((e) => `<div class="ep ${e.n === 4 ? 'sel' : ''}">
          ${wide(still(hero, e.n), { inner: `<span class="ep-badge">${e.n < 4 ? icon('check', 22, 3) : 'E0' + e.n}</span>${e.n === 4 ? '<div class="bar"><i style="width:41%"></i></div>' : ''}` })}
          <div class="ep-cap ${e.n === 6 ? 'peek-hide' : ''}"><b>${e.n}.</b> ${e.t}</div></div>`).join('')}</div>
      </section>
      <section class="streams">
        <h2>Streams <span>Season 2 · Episode 4 · from your remote server</span></h2>
        <div class="stream-cards">${sources.map((s, i) => `<div class="stream ${i === 1 ? 'focus' : ''}">
          <div class="stream-addon"><b>${s.addon}</b><span>${s.size}</span></div>
          <div class="stream-q"><b>${s.q} · ${s.hdr}</b><span>${s.audio}</span></div>
          <div class="stream-play">${icon('play', 34)}</div></div>`).join('')}</div>
      </section>
      <section class="actions">
        <div class="btn">${icon('plus', 28, 2.4)}Add to Library</div>
        <div class="btn">${icon('check', 28, 2.4)}Mark Season Watched</div>
        <div class="btn">${icon('film', 28)}Trailer</div>
      </section>`;
    },

    player() {
      return `
      <div class="frame">${backdrop(hero, { fx: 0.5, variant: 2 })}<div class="frame-dim"></div></div>
      <header class="p-top">
        <div class="p-back">${icon('chevL', 34, 2.4)}</div>
        <div class="p-title"><b>${hero.t}</b><span>Season 2 · Episode 4 · The Tide Ledger</span></div>
        <div class="p-badges">
          <span class="badge">4K</span><span class="badge">Dolby Vision</span>
          <span class="badge pcm">${icon('audio', 24, 2.2)}<b>PCM 7.1</b><i>TrueHD decoded on TV</i></span>
        </div>
      </header>
      <div class="skip focus">${icon('skip', 34)}Skip Intro</div>
      <div class="timeline">
        <div class="track"><i class="buf"></i><i class="intro"></i><i class="played"></i><i class="thumb"></i></div>
        <div class="times"><span>02:14</span><span>−49:46  ·  ends 21:47</span></div>
      </div>
      <footer class="p-controls">
        <div class="p-transport">
          <div class="round">${icon('back10', 36)}</div>
          <div class="round big">${icon('pause', 44)}</div>
          <div class="round">${icon('fwd10', 36)}</div>
        </div>
        <div class="p-opts">
          <div class="opt">${icon('audio', 34)}<div><span>Audio</span><b>English · TrueHD 7.1</b></div></div>
          <div class="opt">${icon('subs', 34)}<div><span>Subtitles</span><b>English</b></div></div>
          <div class="opt">${icon('source', 34)}<div><span>Source</span><b>4K DV · Relay</b></div></div>
          <div class="opt">${icon('cast', 34)}<div><span>Cast</span><b>In this episode</b></div></div>
        </div>
      </footer>`;
    },

    search() {
      const keys = 'abcdefghijklmnopqrstuvwxyz1234567890'.split('');
      const res = ['tidewake', 'meridian', 'lighthouse', 'sable', 'halcyon', 'kestrel', 'winters', 'ghosts', 'orchard', 'vantablue', 'hollow', 'paper', 'copper', 'static', 'engine'].map((i) => byId[i]);
      return `
      ${rail('search')}
      <section class="kb">
        <div class="field-row">
          <div class="field">${icon('search', 34, 2.2)}<span>tide</span><i class="caret"></i></div>
          <div class="mic">${icon('mic', 42, 2)}</div>
        </div>
        <div class="kb-hint">Press the mic to speak, or type with the D-pad</div>
        <div class="keys">${keys.map((k) => `<div class="key ${k === 'e' ? 'focus' : ''}">${k}</div>`).join('')}</div>
        <div class="keys-actions">
          <div class="key wide-key">${icon('space', 34, 2.2)}<span>Space</span></div>
          <div class="key">${icon('bksp', 36)}</div>
          <div class="key txt">Clear</div>
        </div>
        <div class="suggest"><span>tidewake</span><span>the tide ledger</span><span>tidal</span></div>
      </section>
      <section class="results">
        <h2>Results for “tide” <span>15 titles</span></h2>
        <div class="grid">${res.map((t, i) => `<div class="res">${poster(t)}${i < 10 ? `<b>${t.t}</b><span>${t.y} · ${t.kind}</span>` : ''}</div>`).join('')}</div>
      </section>`;
    },
  };

  window.render = function (name) { mount(screens[name]()); };
})();
