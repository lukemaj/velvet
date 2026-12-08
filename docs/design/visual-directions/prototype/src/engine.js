/* Prototype engine shared by both directions.
 *
 * A direction describes each screen as a "view": its HTML plus named focus
 * zones. The engine owns everything a remote does with them: D-pad movement
 * inside and between zones, Enter, Back, the screen stack and its crossfade,
 * pop-up menus, and the same actions from mouse, touch and wheel.
 *
 * Artwork: the kit draws SVG with a film-grain filter. Each picture is drawn
 * once into a bitmap here, so focus and scrolling move bitmaps the way the TV
 * app will, instead of re-running the filter while things animate. */
(function () {
  'use strict';
  const $screen = document.getElementById('screen');
  const P = window.P = {};

  // ---------- stage ----------
  function fit() {
    const s = Math.min(innerWidth / 1920, innerHeight / 1080);
    $screen.style.transform = `translate(-50%, -50%) scale(${s})`;
  }
  addEventListener('resize', fit);
  fit();

  // ---------- artwork ----------
  const ART = /<svg class="art"[\s\S]*?<\/svg>/g;
  const arts = new Map();
  const artKey = (svg) => svg.replace(/\ba\d+(?=[sgfpvn]\b)/g, 'a');
  function raster(svg) {
    const [, w, h] = /viewBox="0 0 (\d+) (\d+)"/.exec(svg);
    const src = 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(svg.replace('<svg ', `<svg width="${w}" height="${h}" `));
    return new Promise((resolve) => {
      const im = new Image();
      im.onerror = () => resolve(src);
      im.onload = () => {
        try {
          const c = document.createElement('canvas');
          c.width = +w; c.height = +h;
          c.getContext('2d').drawImage(im, 0, 0, +w, +h);
          c.toBlob((b) => resolve(b ? URL.createObjectURL(b) : src), 'image/jpeg', 0.92);
        } catch (e) { resolve(src); }
      };
      im.src = src;
    });
  }
  /** Replaces every artwork SVG in an HTML string with its cached bitmap. */
  P.prep = async function (html) {
    const found = html.match(ART) || [];
    const urls = await Promise.all(found.map((svg) => {
      const k = artKey(svg);
      if (!arts.has(k)) arts.set(k, raster(svg));
      return arts.get(k);
    }));
    let i = 0;
    return html.replace(ART, () => `<img class="art" alt="" draggable="false" src="${urls[i++]}">`);
  };

  // ---------- views ----------
  const stack = [];
  let lock = false;
  const top = () => stack[stack.length - 1];
  P.top = top;

  P.push = async function (def) {
    if (lock) return;
    lock = true;
    const el = document.createElement('div');
    el.className = 'view pre ' + (def.cls || '');
    el.innerHTML = await P.prep(def.html);
    const view = Object.assign({ el, cur: null, trap: null, menuClose: null }, def);
    $screen.appendChild(el);
    if (view.init) await view.init(view);
    const prev = top();
    stack.push(view);
    el.offsetWidth;
    el.classList.remove('pre');
    if (prev) {
      if (prev.leave) prev.leave(prev);
      prev.el.classList.add('out');
      setTimeout(() => { if (top() !== prev) prev.el.classList.add('off'); }, 260);
    }
    P.focus(view, view.start);
    lock = false;
  };
  P.pop = function () {
    if (lock || stack.length < 2) return;
    const view = stack.pop();
    if (view.leave) view.leave(view);
    view.el.classList.add('pre');
    setTimeout(() => view.el.remove(), 260);
    const prev = top();
    prev.el.classList.remove('off');
    prev.el.offsetWidth;
    prev.el.classList.remove('out');
    if (prev.resume) prev.resume(prev);
    if (prev.cur) P.focus(prev, prev.cur.id, prev.cur.i);
  };
  /** Back to the first screen, whatever is open. */
  P.home = function () {
    while (stack.length > 2) { const v = stack.splice(stack.length - 2, 1)[0]; v.el.remove(); }
    P.pop();
  };

  // ---------- focus ----------
  function items(view, id) {
    const z = view.zones[id];
    if (!z || (z.on && !z.on(view))) return [];
    return [...view.el.querySelectorAll(z.sel)].filter((e) => !e.closest('.gone, [hidden]'));
  }
  P.items = items;
  P.focus = function (view, id, i) {
    const list = items(view, id);
    if (!list.length) return false;
    const z = view.zones[id];
    if (i == null) i = z.last != null && !z.fresh ? z.last : z.enter ? z.enter(view, list) : 0;
    i = Math.max(0, Math.min(list.length - 1, i));
    view.el.querySelectorAll('.focus').forEach((e) => e.classList.remove('focus'));
    list[i].classList.add('focus');
    z.last = i;
    if (view.cur && view.cur.id !== id) view.from = view.cur.id;
    view.cur = { id, i, el: list[i] };
    if (z.focus) z.focus(view, list[i], i, list);
    return true;
  };
  function move(view, dir) {
    if (!view.cur) return;
    const { id, i } = view.cur, z = view.zones[id], n = items(view, id).length, cols = z.cols || Infinity;
    let j = -1;
    if (cols === Infinity) {
      if (dir === 'left' && i > 0) j = i - 1;
      if (dir === 'right' && i < n - 1) j = i + 1;
    } else {
      const c = i % cols;
      if (dir === 'left' && c > 0) j = i - 1;
      if (dir === 'right' && c < cols - 1 && i < n - 1) j = i + 1;
      if (dir === 'up' && i - cols >= 0) j = i - cols;
      if (dir === 'down') j = i + cols < n ? i + cols : Math.floor(i / cols) < Math.floor((n - 1) / cols) ? n - 1 : -1;
    }
    if (j >= 0) return P.focus(view, id, j);
    let to = z[dir];
    if (typeof to === 'function') to = to(view);
    if (!to) return;
    [].concat(to).filter((t) => !view.trap || view.trap.includes(t)).some((t) => P.focus(view, t));
  }
  function act(view) {
    const c = view.cur, z = c && view.zones[c.id];
    if (z && z.act) z.act(view, c.el, c.i);
  }

  // ---------- input ----------
  P.input = function (k) {
    const view = top();
    if (!view || lock) return;
    if (view.key && view.key(view, k)) return;
    if (k === 'back') {
      if (view.menuClose) return view.menuClose();
      if (view.back && view.back(view)) return;
      return P.pop();
    }
    if (k === 'enter') return act(view);
    move(view, k);
  };
  const KEYS = { ArrowLeft: 'left', ArrowRight: 'right', ArrowUp: 'up', ArrowDown: 'down', Enter: 'enter', Backspace: 'back', Escape: 'back' };
  addEventListener('keydown', (e) => {
    const k = KEYS[e.key];
    if (!k || e.metaKey || e.ctrlKey || e.altKey) return;
    e.preventDefault();
    P.input(k);
  });
  $screen.addEventListener('click', (e) => {
    const view = top();
    if (!view || lock) return;
    if (view.tap && view.tap(view, e)) return;
    for (const id of view.trap || Object.keys(view.zones)) {
      const list = items(view, id), i = list.findIndex((x) => x.contains(e.target));
      if (i >= 0) { P.focus(view, id, i); return act(view); }
    }
    if (view.trap) P.input('back');
  });
  document.getElementById('hint-back').addEventListener('click', () => P.input('back'));

  // Swipe moves focus the way the content would follow a finger.
  let touch = null;
  addEventListener('touchstart', (e) => { const t = e.changedTouches[0]; touch = { x: t.clientX, y: t.clientY }; }, { passive: true });
  addEventListener('touchend', (e) => {
    if (!touch) return;
    const t = e.changedTouches[0], dx = t.clientX - touch.x, dy = t.clientY - touch.y;
    touch = null;
    if (Math.max(Math.abs(dx), Math.abs(dy)) < 36) return;
    P.input(Math.abs(dx) > Math.abs(dy) ? (dx < 0 ? 'right' : 'left') : (dy < 0 ? 'down' : 'up'));
  }, { passive: true });
  let wheelAt = 0;
  addEventListener('wheel', (e) => {
    const now = performance.now();
    if (now - wheelAt < 170 || Math.max(Math.abs(e.deltaX), Math.abs(e.deltaY)) < 8) return;
    wheelAt = now;
    P.input(Math.abs(e.deltaX) > Math.abs(e.deltaY) ? (e.deltaX > 0 ? 'right' : 'left') : (e.deltaY > 0 ? 'down' : 'up'));
  }, { passive: true });

  // ---------- helpers ----------
  /** Slides a row so item i sits `keep` places from its left edge; never past the row's end. Returns the offset. */
  P.rowTo = function (cards, list, i, width, keep) {
    const first = list[0].offsetLeft, last = list[list.length - 1];
    const x = Math.min(list[Math.max(0, i - (keep || 0))].offsetLeft - first, Math.max(0, last.offsetLeft + last.offsetWidth - first - width));
    cards.style.transform = `translateX(${-x}px)`;
    return x;
  };

  let toastEl, toastTimer;
  P.toast = function (msg) {
    if (!toastEl) { toastEl = document.createElement('div'); toastEl.className = 'toast'; $screen.appendChild(toastEl); }
    toastEl.textContent = msg;
    toastEl.offsetWidth;
    toastEl.classList.add('on');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => toastEl.classList.remove('on'), 1700);
  };

  /** A pop-up list. o: { title, items: [{ label, sub, tag }], sel, style, pick(i), closed() } */
  P.menu = function (view, o) {
    const m = document.createElement('div');
    m.className = 'menu pre';
    m.style.cssText = o.style;
    m.innerHTML = `<h4>${o.title}</h4>` + o.items.map((it, i) => `<div class="mi ${i === o.sel ? 'sel' : ''}">
      <i class="mark">${V.icon('check', 28, 3)}</i>
      <div class="mi-t"><b>${it.label}</b>${it.sub ? `<span>${it.sub}</span>` : ''}</div>${it.tag ? `<em>${it.tag}</em>` : ''}</div>`).join('');
    view.el.appendChild(m);
    m.offsetWidth;
    m.classList.remove('pre');
    const prev = view.cur, prevTrap = view.trap;
    function close() {
      m.classList.add('pre');
      setTimeout(() => m.remove(), 220);
      view.trap = prevTrap;
      view.menuClose = null;
      if (prev) P.focus(view, prev.id, prev.i);
      if (o.closed) o.closed();
    }
    view.zones.menu = { sel: '.menu:not(.pre) .mi', cols: 1, act: (v, el, i) => { close(); o.pick(i); } };
    view.trap = ['menu'];
    view.menuClose = close;
    P.focus(view, 'menu', o.sel || 0);
  };

  /** Playback shared by both players: a clock that runs, and a HUD that hides
   *  after four seconds without input and returns on the next key or tap.
   *  cfg: { dur, render(view, st), rest(st) -> zone to focus when the HUD returns } */
  P.player = function (cfg) {
    const st = { pos: 134, dur: cfg.dur, playing: true, idle: false };
    let view, tick, hideTimer;
    function arm() {
      clearTimeout(hideTimer);
      if (!st.playing) return;
      hideTimer = setTimeout(() => {
        if (view.menuClose || !st.playing) return arm();
        st.idle = true;
        view.el.classList.add('idle');
      }, 4000);
    }
    function wake() {
      st.idle = false;
      view.el.classList.remove('idle');
      P.focus(view, cfg.rest(st));
      arm();
    }
    const draw = () => cfg.render(view, st);
    return {
      st,
      inIntro: () => st.pos < D.INTRO[1],
      init(v) {
        view = v;
        draw();
        tick = setInterval(() => { if (st.playing && st.pos < st.dur) { st.pos++; draw(); } }, 1000);
        arm();
      },
      leave() { clearInterval(tick); clearTimeout(hideTimer); },
      key(v, k) {
        if (st.idle) { if (k === 'back') return false; wake(); return true; }
        arm();
        return false;
      },
      tap() {
        if (st.idle) { wake(); return true; }
        arm();
        return false;
      },
      seek(d) { st.pos = Math.max(0, Math.min(st.dur, st.pos + d)); draw(); },
      toggle() { st.playing = !st.playing; draw(); arm(); },
      skipIntro() { st.pos = D.INTRO[1]; draw(); },
    };
  };
})();
