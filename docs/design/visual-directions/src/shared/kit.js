/* Velvet visual directions: shared render kit.
 * Everything on screen is generated here: procedural SVG artwork, icons and a
 * synthetic catalog. No photographs, no real film titles, no network access. */
(function () {
  'use strict';

  // ---------- deterministic helpers ----------
  function rng(seed) {
    let s = seed >>> 0;
    return function () {
      s = (s + 0x6d2b79f5) >>> 0;
      let t = s;
      t = Math.imul(t ^ (t >>> 15), t | 1);
      t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
      return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
    };
  }
  function hex(c) {
    const n = parseInt(c.slice(1), 16);
    return [(n >> 16) & 255, (n >> 8) & 255, n & 255];
  }
  function mix(a, b, t) {
    const A = hex(a), B = hex(b);
    const m = A.map((v, i) => Math.round(v + (B[i] - v) * t));
    return '#' + m.map((v) => v.toString(16).padStart(2, '0')).join('');
  }
  function rgba(c, a) {
    const A = hex(c);
    return `rgba(${A[0]},${A[1]},${A[2]},${a})`;
  }
  let uid = 0;

  // ---------- procedural artwork ----------
  // pal = [skyTop, skyMid, skyLow, accent, ink]
  const scenes = {
    dunes(w, h, p, r, fx) {
      const cx = fx * w, cy = h * 0.4, rad = h * 0.17;
      let s = `<circle cx="${cx}" cy="${cy}" r="${rad * 2.6}" fill="url(#GLOW)"/>`;
      s += `<circle cx="${cx}" cy="${cy}" r="${rad}" fill="${mix(p[3], '#ffffff', 0.35)}"/>`;
      for (let i = 0; i < 5; i++) {
        const base = h * (0.52 + i * 0.1), amp = h * (0.035 + r() * 0.03);
        const f1 = (1.2 + r() * 1.4) / w * Math.PI * 2, ph = r() * 6.28;
        let d = `M0 ${h} L0 ${base}`;
        for (let x = 0; x <= w; x += w / 48) {
          d += ` L${x.toFixed(1)} ${(base + amp * Math.sin(x * f1 + ph) + amp * 0.4 * Math.sin(x * f1 * 2.7 + ph * 2)).toFixed(1)}`;
        }
        d += ` L${w} ${h} Z`;
        s += `<path d="${d}" fill="${mix(p[2], p[4], 0.25 + i * 0.19)}"/>`;
      }
      return s;
    },
    peaks(w, h, p, r, fx) {
      let s = '';
      for (let i = 0; i < 90; i++) {
        s += `<circle cx="${(r() * w).toFixed(1)}" cy="${(r() * h * 0.55).toFixed(1)}" r="${(0.6 + r() * 1.6) * (w / 1600 + 0.4)}" fill="#fff" opacity="${(0.25 + r() * 0.6).toFixed(2)}"/>`;
      }
      const mx = fx * w, my = h * 0.26;
      s += `<circle cx="${mx}" cy="${my}" r="${h * 0.3}" fill="url(#GLOW)"/>`;
      s += `<circle cx="${mx}" cy="${my}" r="${h * 0.07}" fill="${mix(p[3], '#ffffff', 0.6)}"/>`;
      for (let i = 0; i < 4; i++) {
        const base = h * (0.5 + i * 0.13), n = 9 + i * 3;
        let d = `M0 ${h} L0 ${base}`;
        for (let k = 0; k <= n; k++) {
          const x = (k / n) * w;
          const y = base - (k % 2 ? h * (0.1 + r() * 0.16) * (1 - i * 0.16) : h * r() * 0.04);
          d += ` L${x.toFixed(1)} ${y.toFixed(1)}`;
        }
        d += ` L${w} ${h} Z`;
        s += `<path d="${d}" fill="${mix(p[2], p[4], 0.2 + i * 0.26)}"/>`;
        s += `<rect x="0" y="${base - h * 0.02}" width="${w}" height="${h * 0.16}" fill="url(#FOG)" opacity="${0.5 - i * 0.1}"/>`;
      }
      return s;
    },
    city(w, h, p, r, fx) {
      const hz = h * 0.74;
      let s = `<circle cx="${fx * w}" cy="${hz}" r="${h * 0.5}" fill="url(#GLOW)"/>`;
      for (let layer = 0; layer < 2; layer++) {
        let x = -20;
        while (x < w) {
          const bw = w * (0.03 + r() * 0.05), bh = h * (0.12 + r() * (layer ? 0.3 : 0.42));
          const col = mix(p[2], p[4], layer ? 0.85 : 0.55);
          s += `<rect x="${x.toFixed(1)}" y="${(hz - bh).toFixed(1)}" width="${bw.toFixed(1)}" height="${bh.toFixed(1)}" fill="${col}"/>`;
          const cols = Math.max(2, Math.floor(bw / (w * 0.011))), rows = Math.floor(bh / (h * 0.03));
          for (let a = 0; a < cols; a++) for (let b = 1; b < rows; b++) {
            if (r() < (layer ? 0.3 : 0.16)) {
              s += `<rect x="${(x + (a + 0.3) * (bw / cols)).toFixed(1)}" y="${(hz - bh + b * h * 0.03).toFixed(1)}" width="${(bw / cols * 0.45).toFixed(1)}" height="${(h * 0.012).toFixed(1)}" fill="${mix(p[3], '#ffffff', 0.4)}" opacity="${(0.35 + r() * 0.6).toFixed(2)}"/>`;
            }
          }
          x += bw + w * 0.004;
        }
      }
      s += `<rect x="0" y="${hz}" width="${w}" height="${h - hz}" fill="${mix(p[4], '#000000', 0.3)}"/>`;
      for (let i = 0; i < 46; i++) {
        const x = r() * w;
        s += `<rect x="${x.toFixed(1)}" y="${hz}" width="${(w * 0.004 + r() * w * 0.008).toFixed(1)}" height="${(h * (0.04 + r() * 0.2)).toFixed(1)}" fill="${p[3]}" opacity="${(0.08 + r() * 0.3).toFixed(2)}"/>`;
      }
      return s;
    },
    sea(w, h, p, r, fx) {
      const hz = h * 0.58, cx = fx * w;
      let s = `<circle cx="${cx}" cy="${hz}" r="${h * 0.55}" fill="url(#GLOW)"/>`;
      s += `<circle cx="${cx}" cy="${hz}" r="${h * 0.13}" fill="${mix(p[3], '#ffffff', 0.45)}"/>`;
      s += `<rect x="0" y="${hz}" width="${w}" height="${h - hz}" fill="${mix(p[2], p[4], 0.72)}"/>`;
      for (let i = 0; i < 34; i++) {
        const y = hz + Math.pow(i / 34, 1.6) * (h - hz), ww = w * (0.05 + (i / 34) * 0.5) * (0.5 + r());
        s += `<rect x="${(cx - ww / 2 + (r() - 0.5) * w * 0.05).toFixed(1)}" y="${y.toFixed(1)}" width="${ww.toFixed(1)}" height="${(1.5 + i * 0.22).toFixed(1)}" rx="2" fill="${mix(p[3], '#ffffff', 0.3)}" opacity="${(0.7 - i * 0.016).toFixed(2)}"/>`;
      }
      const lx = cx - w * 0.2, lw = w * 0.012;
      s += `<path d="M${lx - w * 0.09} ${hz + 2} Q${lx} ${hz - h * 0.07} ${lx + w * 0.1} ${hz + 2} Z" fill="${p[4]}"/>`;
      s += `<path d="M${lx - lw} ${hz - h * 0.03} L${lx - lw * 0.6} ${hz - h * 0.22} L${lx + lw * 0.6} ${hz - h * 0.22} L${lx + lw} ${hz - h * 0.03} Z" fill="${p[4]}"/>`;
      s += `<rect x="${lx - lw * 0.9}" y="${hz - h * 0.245}" width="${lw * 1.8}" height="${h * 0.028}" fill="${mix(p[3], '#ffffff', 0.7)}"/>`;
      return s;
    },
    forest(w, h, p, r, fx) {
      let s = `<circle cx="${fx * w}" cy="${h * 0.3}" r="${h * 0.6}" fill="url(#GLOW)"/>`;
      for (let layer = 0; layer < 4; layer++) {
        const n = 16 - layer * 3, col = mix(p[2], p[4], 0.25 + layer * 0.25);
        for (let i = 0; i < n; i++) {
          const x = ((i + r()) / n) * w, th = h * (0.34 + layer * 0.14 + r() * 0.12), tw = th * 0.2;
          const y0 = h * (0.62 + layer * 0.1);
          for (let k = 0; k < 4; k++) {
            const ky = y0 - th + (k * th) / 4.6, kw = tw * (0.45 + k * 0.28);
            s += `<path d="M${x.toFixed(1)} ${ky.toFixed(1)} L${(x - kw).toFixed(1)} ${(ky + th / 3).toFixed(1)} L${(x + kw).toFixed(1)} ${(ky + th / 3).toFixed(1)} Z" fill="${col}"/>`;
          }
          s += `<rect x="${(x - tw * 0.07).toFixed(1)}" y="${(y0 - th * 0.1).toFixed(1)}" width="${(tw * 0.14).toFixed(1)}" height="${h}" fill="${col}"/>`;
        }
        if (layer < 3) s += `<rect x="0" y="${h * (0.5 + layer * 0.1)}" width="${w}" height="${h * 0.3}" fill="url(#FOG)" opacity="${0.75 - layer * 0.17}"/>`;
      }
      s += `<rect x="0" y="${h * 0.9}" width="${w}" height="${h * 0.1}" fill="${p[4]}"/>`;
      return s;
    },
    orbit(w, h, p, r, fx) {
      let s = '';
      for (let i = 0; i < 140; i++) {
        s += `<circle cx="${(r() * w).toFixed(1)}" cy="${(r() * h).toFixed(1)}" r="${(0.5 + r() * 1.5) * (w / 1600 + 0.4)}" fill="#fff" opacity="${(0.2 + r() * 0.7).toFixed(2)}"/>`;
      }
      const cx = fx * w, cy = h * 0.98, rad = Math.min(w, h) * 0.62;
      s += `<circle cx="${cx}" cy="${cy}" r="${rad * 1.35}" fill="url(#GLOW)"/>`;
      s += `<circle cx="${cx}" cy="${cy}" r="${rad}" fill="url(#PLANET)"/>`;
      s += `<circle cx="${cx}" cy="${cy}" r="${rad}" fill="none" stroke="${mix(p[3], '#ffffff', 0.5)}" stroke-width="${Math.max(2, w * 0.002)}" opacity=".85"/>`;
      s += `<ellipse cx="${cx}" cy="${cy - rad * 0.55}" rx="${rad * 1.5}" ry="${rad * 0.16}" fill="none" stroke="${p[3]}" stroke-width="${Math.max(2, w * 0.004)}" opacity=".45" transform="rotate(-14 ${cx} ${cy - rad * 0.55})"/>`;
      s += `<circle cx="${cx - rad * 0.95}" cy="${h * 0.24}" r="${rad * 0.07}" fill="${mix(p[3], '#ffffff', 0.55)}"/>`;
      return s;
    },
    road(w, h, p, r, fx) {
      const hz = h * 0.6, vx = fx * w;
      let s = `<circle cx="${vx}" cy="${hz}" r="${h * 0.5}" fill="url(#GLOW)"/>`;
      s += `<circle cx="${vx}" cy="${hz - h * 0.02}" r="${h * 0.1}" fill="${mix(p[3], '#ffffff', 0.5)}"/>`;
      for (let i = 0; i < 6; i++) {
        const x = r() * w, mw = w * (0.1 + r() * 0.16), mh = h * (0.05 + r() * 0.12);
        s += `<path d="M${x - mw} ${hz} L${x - mw * 0.75} ${hz - mh} L${x + mw * 0.7} ${hz - mh} L${x + mw} ${hz} Z" fill="${mix(p[2], p[4], 0.6)}"/>`;
      }
      s += `<rect x="0" y="${hz}" width="${w}" height="${h - hz}" fill="${mix(p[2], p[4], 0.8)}"/>`;
      s += `<path d="M${vx - 4} ${hz} L${vx + 4} ${hz} L${vx + w * 0.34} ${h} L${vx - w * 0.34} ${h} Z" fill="${mix(p[4], '#000000', 0.35)}"/>`;
      for (let i = 0; i < 7; i++) {
        const t0 = Math.pow(i / 7, 2), t1 = Math.pow((i + 0.5) / 7, 2);
        const y0 = hz + t0 * (h - hz), y1 = hz + t1 * (h - hz), w0 = 1 + t0 * w * 0.012, w1 = 1 + t1 * w * 0.012;
        s += `<path d="M${vx - w0} ${y0} L${vx + w0} ${y0} L${vx + w1} ${y1} L${vx - w1} ${y1} Z" fill="${mix(p[3], '#ffffff', 0.6)}" opacity=".8"/>`;
      }
      return s;
    },
    figure(w, h, p, r, fx) {
      const cx = fx * w, u = Math.min(w, h * 1.2);
      const hy = h * 0.4, hr = u * 0.105;
      let s = `<circle cx="${cx}" cy="${hy}" r="${u * 0.62}" fill="url(#GLOW)"/>`;
      for (let i = 0; i < 9; i++) {
        s += `<rect x="0" y="${(h * (0.12 + i * 0.1 + r() * 0.03)).toFixed(1)}" width="${w}" height="${(h * 0.006).toFixed(1)}" fill="${p[3]}" opacity="${(0.05 + r() * 0.1).toFixed(2)}"/>`;
      }
      const sh = `M${cx - u * 0.36} ${h} C${cx - u * 0.36} ${hy + hr * 2.1}, ${cx - u * 0.13} ${hy + hr * 1.75}, ${cx - u * 0.07} ${hy + hr * 1.25} L${cx + u * 0.07} ${hy + hr * 1.25} C${cx + u * 0.13} ${hy + hr * 1.75}, ${cx + u * 0.36} ${hy + hr * 2.1}, ${cx + u * 0.36} ${h} Z`;
      s += `<path d="${sh}" fill="${p[4]}" stroke="${mix(p[3], '#ffffff', 0.4)}" stroke-width="${Math.max(2, u * 0.006)}" stroke-opacity=".7"/>`;
      s += `<ellipse cx="${cx}" cy="${hy}" rx="${hr * 0.86}" ry="${hr * 1.08}" fill="${p[4]}" stroke="${mix(p[3], '#ffffff', 0.4)}" stroke-width="${Math.max(2, u * 0.006)}" stroke-opacity=".7"/>`;
      return s;
    },
    arcs(w, h, p, r, fx) {
      const cx = fx * w, cy = h * 0.72;
      let s = `<circle cx="${cx}" cy="${cy}" r="${h * 0.7}" fill="url(#GLOW)"/>`;
      for (let i = 0; i < 13; i++) {
        const rad = h * (0.08 + i * 0.075);
        s += `<circle cx="${cx}" cy="${cy}" r="${rad.toFixed(1)}" fill="none" stroke="${i % 3 ? p[3] : mix(p[3], '#ffffff', 0.7)}" stroke-width="${(h * (0.004 + r() * 0.02)).toFixed(1)}" opacity="${(0.75 - i * 0.05).toFixed(2)}" stroke-dasharray="${(rad * (1 + r() * 3)).toFixed(0)} ${(rad * (0.3 + r())).toFixed(0)}" transform="rotate(${(r() * 360).toFixed(0)} ${cx} ${cy})"/>`;
      }
      s += `<circle cx="${cx}" cy="${cy}" r="${h * 0.05}" fill="${mix(p[3], '#ffffff', 0.8)}"/>`;
      return s;
    },
  };

  /** Returns an inline SVG string. w/h set the composition aspect. */
  function art(t, w, h, o) {
    o = o || {};
    const id = 'a' + ++uid, p = t.pal, r = rng(t.seed + (o.variant || 0) * 977);
    const fx = o.fx == null ? 0.5 : o.fx;
    const body = scenes[t.scene](w, h, p, r, fx)
      .replace(/#GLOW/g, '#' + id + 'g').replace(/#FOG/g, '#' + id + 'f').replace(/#PLANET/g, '#' + id + 'p');
    const grain = o.grain === false ? '' :
      `<filter id="${id}n" x="0" y="0" width="100%" height="100%"><feTurbulence type="fractalNoise" baseFrequency="${(520 / w).toFixed(2)}" numOctaves="2" seed="${t.seed % 97}"/><feColorMatrix values="0 0 0 0 .5  0 0 0 0 .5  0 0 0 0 .5  0 0 0 .55 0"/></filter>`;
    return `<svg class="art" xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${w} ${h}" preserveAspectRatio="xMidYMid slice">
<defs>
<linearGradient id="${id}s" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="${p[0]}"/><stop offset=".55" stop-color="${p[1]}"/><stop offset="1" stop-color="${p[2]}"/></linearGradient>
<radialGradient id="${id}g"><stop offset="0" stop-color="${mix(p[3], '#ffffff', 0.25)}" stop-opacity=".75"/><stop offset=".45" stop-color="${p[3]}" stop-opacity=".22"/><stop offset="1" stop-color="${p[3]}" stop-opacity="0"/></radialGradient>
<linearGradient id="${id}f" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="${mix(p[1], '#ffffff', 0.25)}" stop-opacity="0"/><stop offset=".5" stop-color="${mix(p[1], '#ffffff', 0.25)}" stop-opacity=".55"/><stop offset="1" stop-color="${mix(p[1], '#ffffff', 0.25)}" stop-opacity="0"/></linearGradient>
<radialGradient id="${id}p" cx=".35" cy=".1" r="1"><stop offset="0" stop-color="${mix(p[3], p[1], 0.35)}"/><stop offset=".5" stop-color="${mix(p[2], p[4], 0.5)}"/><stop offset="1" stop-color="${p[4]}"/></radialGradient>
<radialGradient id="${id}v" cx=".5" cy=".5" r=".75"><stop offset=".55" stop-color="#000" stop-opacity="0"/><stop offset="1" stop-color="#000" stop-opacity=".5"/></radialGradient>
${grain}
</defs>
<rect width="${w}" height="${h}" fill="url(#${id}s)"/>
${body}
<rect width="${w}" height="${h}" fill="url(#${id}v)"/>
${grain ? `<rect width="${w}" height="${h}" filter="url(#${id}n)" opacity=".13" style="mix-blend-mode:overlay"/>` : ''}
</svg>`;
  }

  // ---------- synthetic catalog ----------
  // Invented titles and plots. Not real films or series.
  const T = [
    { id: 'meridian', t: 'Saltwater Meridian', y: '2025', kind: 'Series', g: ['Mystery', 'Drama'], r: '8.4', rt: '52 min', age: '16+', scene: 'sea', pal: ['#0b1730', '#27477a', '#e08a5b', '#ffb37a', '#07101f'], seed: 11, logo: 'serif', fx: 0.7,
      syn: 'A tide surveyor returns to the island that erased her family from its records, and finds the sea keeping a ledger of its own.' },
    { id: 'lantern', t: 'The Lantern Cartographer', y: '2024', kind: 'Movie', g: ['Adventure', 'Fantasy'], r: '7.9', rt: '2 h 11 min', age: '12+', scene: 'peaks', pal: ['#0a1026', '#23306b', '#6b5aa8', '#ffd58a', '#0a0b1c'], seed: 23, logo: 'serif', fx: 0.72,
      syn: 'A mapmaker who can only chart places by night follows a single lantern across a mountain range no one admits exists.' },
    { id: 'ashfall', t: 'Ashfall Protocol', y: '2026', kind: 'Movie', g: ['Thriller', 'Sci-Fi'], r: '7.6', rt: '1 h 58 min', age: '16+', scene: 'city', pal: ['#12060f', '#4a1230', '#b3362f', '#ff7a45', '#0b0408'], seed: 37, logo: 'cond', fx: 0.68,
      syn: 'When a city loses power for nine minutes, one traffic engineer notices that nothing came back quite the same.' },
    { id: 'orchard', t: 'Glass Orchard', y: '2023', kind: 'Movie', g: ['Drama', 'Romance'], r: '8.1', rt: '1 h 47 min', age: '12+', scene: 'forest', pal: ['#0d1f1c', '#1f4a40', '#7fb59a', '#e9f5c9', '#081311'], seed: 41, logo: 'spaced', fx: 0.66,
      syn: 'Two rival growers inherit the same greenhouse and one impossible season to keep it standing.' },
    { id: 'winters', t: 'Nine Winters North', y: '2025', kind: 'Series', g: ['Crime', 'Drama'], r: '8.7', rt: '58 min', age: '18+', scene: 'peaks', pal: ['#0c1420', '#2a3d52', '#8fa6b8', '#dfeeff', '#0a1018'], seed: 53, logo: 'cond', fx: 0.3,
      syn: 'A retired trooper is the only witness to a crime that will not be committed for nine more years.' },
    { id: 'hollow', t: 'Hollow Sun', y: '2026', kind: 'Movie', g: ['Sci-Fi', 'Adventure'], r: '8.0', rt: '2 h 24 min', age: '12+', scene: 'dunes', pal: ['#2a0f2e', '#8a2f4f', '#f08a4b', '#ffd27a', '#1a0a14'], seed: 67, logo: 'wide', fx: 0.7,
      syn: 'A desert convoy crosses a world whose star is slowly being emptied, carrying the one thing that might refill it.' },
    { id: 'tidewake', t: 'Tidewake', y: '2024', kind: 'Movie', g: ['Action', 'Thriller'], r: '7.2', rt: '1 h 52 min', age: '16+', scene: 'sea', pal: ['#041418', '#0d4750', '#17a39a', '#8ff5e0', '#031012'], seed: 71, logo: 'wide', fx: 0.4,
      syn: 'A salvage diver has one tide to raise a wreck that three governments insist never sank.' },
    { id: 'engine', t: 'The Quiet Engine', y: '2022', kind: 'Movie', g: ['Drama'], r: '8.3', rt: '2 h 02 min', age: '12+', scene: 'road', pal: ['#1c1230', '#5a2f6a', '#e0714f', '#ffc46b', '#120b1c'], seed: 83, logo: 'serif', fx: 0.5,
      syn: 'A long-haul driver and a runaway mechanic rebuild a truck, and most of a life, between two coasts.' },
    { id: 'copper', t: 'Copper Vale', y: '2025', kind: 'Series', g: ['Western', 'Drama'], r: '8.2', rt: '49 min', age: '16+', scene: 'dunes', pal: ['#241307', '#7a3c14', '#d98a3a', '#ffe0a0', '#150b04'], seed: 97, logo: 'cond', fx: 0.35,
      syn: 'A mining town votes to move itself, one building at a time, before the valley floods.' },
    { id: 'paper', t: 'Paper Satellites', y: '2026', kind: 'Series', g: ['Sci-Fi', 'Comedy'], r: '7.8', rt: '34 min', age: '12+', scene: 'orbit', pal: ['#070a1f', '#1a1f5c', '#4a3fb0', '#9ad0ff', '#04061a'], seed: 101, logo: 'geo', fx: 0.6,
      syn: 'An underfunded space agency keeps its last station alive with office supplies and stubbornness.' },
    { id: 'marrow', t: 'Marrow & Vine', y: '2023', kind: 'Movie', g: ['Horror', 'Mystery'], r: '7.1', rt: '1 h 41 min', age: '18+', scene: 'forest', pal: ['#140a12', '#3a1530', '#7a2a4a', '#ff8fa3', '#0c060a'], seed: 113, logo: 'serif', fx: 0.4,
      syn: 'A vineyard\'s oldest root cellar starts returning things its owners buried on purpose.' },
    { id: 'lullaby', t: 'Low Orbit Lullaby', y: '2024', kind: 'Movie', g: ['Animation', 'Family'], r: '8.5', rt: '1 h 36 min', age: '6+', scene: 'orbit', pal: ['#1a0b3a', '#4b2a8a', '#c05aa8', '#ffd0f0', '#10062a'], seed: 127, logo: 'geo', fx: 0.45,
      syn: 'A maintenance robot sings a broken satellite back to sleep and wakes something much larger.' },
    { id: 'kestrel', t: 'Kestrel Road', y: '2025', kind: 'Movie', g: ['Thriller', 'Crime'], r: '7.5', rt: '1 h 49 min', age: '16+', scene: 'road', pal: ['#07141c', '#17384a', '#3f7f8a', '#ffe9a8', '#050e14'], seed: 131, logo: 'spaced', fx: 0.6,
      syn: 'One wrong turn, one borrowed car, and forty miles of road that locals do not drive after dark.' },
    { id: 'lighthouse', t: 'The Ninth Lighthouse', y: '2022', kind: 'Series', g: ['Fantasy', 'Mystery'], r: '8.6', rt: '55 min', age: '12+', scene: 'sea', pal: ['#150c2a', '#3b2a70', '#8a5fc0', '#ffe2a8', '#0d0820'], seed: 149, logo: 'serif', fx: 0.62,
      syn: 'Eight lighthouses guard the coast. The ninth only appears to ships that are already lost.' },
    { id: 'emberline', t: 'Emberline', y: '2026', kind: 'Movie', g: ['Action', 'Drama'], r: '7.7', rt: '2 h 07 min', age: '16+', scene: 'figure', pal: ['#170806', '#5a1a0c', '#c8501e', '#ffb05a', '#0d0504'], seed: 151, logo: 'wide', fx: 0.5,
      syn: 'A wildfire crew chief walks the line between the blaze she can see and the one her brother started.' },
    { id: 'static', t: 'Static Bloom', y: '2025', kind: 'Series', g: ['Anime', 'Sci-Fi'], r: '8.8', rt: '24 min', age: '12+', scene: 'arcs', pal: ['#0a0720', '#2a1a6a', '#6a2ac0', '#5ff0e0', '#070418'], seed: 163, logo: 'geo', fx: 0.5,
      syn: 'In a city tuned to a single frequency, a radio repair girl hears the one station that answers back.' },
    { id: 'vantablue', t: 'Vantablue', y: '2024', kind: 'Movie', g: ['Mystery', 'Sci-Fi'], r: '7.4', rt: '1 h 55 min', age: '16+', scene: 'figure', pal: ['#020814', '#0a2350', '#1f5fd0', '#8fd0ff', '#01040c'], seed: 173, logo: 'spaced', fx: 0.5,
      syn: 'A colour chemist invents a blue so deep that people who look at it start remembering other lives.' },
    { id: 'thornfield', t: 'Thornfield Signal', y: '2023', kind: 'Series', g: ['Drama', 'History'], r: '8.0', rt: '47 min', age: '12+', scene: 'forest', pal: ['#17140a', '#4a4320', '#a89a4a', '#fff0b0', '#0e0c06'], seed: 181, logo: 'cond', fx: 0.6,
      syn: 'A rural telegraph office becomes the quiet centre of a war fought entirely in messages.' },
    { id: 'halcyon', t: 'Halcyon Drift', y: '2026', kind: 'Movie', g: ['Sci-Fi', 'Drama'], r: '8.2', rt: '2 h 16 min', age: '12+', scene: 'orbit', pal: ['#03121a', '#0d3a4a', '#2a8a90', '#b0fff0', '#020b10'], seed: 191, logo: 'wide', fx: 0.68,
      syn: 'The last crew of a generation ship debate whether to wake the passengers for a landing that may not hold.' },
    { id: 'ghosts', t: 'Northbound Ghosts', y: '2025', kind: 'Movie', g: ['Horror', 'Road'], r: '6.9', rt: '1 h 38 min', age: '18+', scene: 'road', pal: ['#0a0a12', '#22223a', '#55557a', '#d0d8ff', '#06060c'], seed: 197, logo: 'cond', fx: 0.5,
      syn: 'Every hitchhiker on this highway is heading north. None of them will say what is behind them.' },
    { id: 'sable', t: 'Sable Harbor', y: '2024', kind: 'Series', g: ['Crime', 'Thriller'], r: '8.3', rt: '51 min', age: '16+', scene: 'city', pal: ['#050d16', '#12304a', '#1f6a8a', '#ffd48a', '#030910'], seed: 211, logo: 'spaced', fx: 0.55,
      syn: 'A harbour pilot guides the wrong ship into port and becomes the only person who knows what it carried.' },
    { id: 'choir', t: 'Dust Choir', y: '2023', kind: 'Movie', g: ['Music', 'Drama'], r: '7.9', rt: '1 h 44 min', age: '12+', scene: 'dunes', pal: ['#20102a', '#5a2a5a', '#c06a7a', '#ffd8c0', '#140a1a'], seed: 223, logo: 'serif', fx: 0.55,
      syn: 'Six strangers stranded by a sandstorm find the only thing they share is a song none of them wrote.' },
  ];
  const byId = Object.fromEntries(T.map((t) => [t.id, t]));

  const episodes = [
    { n: 1, t: 'Slack Water', d: '54 min' },
    { n: 2, t: 'What the Chart Omits', d: '51 min' },
    { n: 3, t: 'Neap', d: '49 min' },
    { n: 4, t: 'The Tide Ledger', d: '52 min' },
    { n: 5, t: 'Spring Line', d: '56 min' },
    { n: 6, t: 'Low Water Mark', d: '58 min' },
  ];
  // Synthetic addon names. No real addons, hosts or hashes.
  const sources = [
    { q: '4K', hdr: 'Dolby Vision', audio: 'TrueHD 7.1 Atmos', size: '61.2 GB', codec: 'HEVC', br: '78 Mbps', addon: 'Relay', note: 'Remote server · MKV' },
    { q: '4K', hdr: 'Dolby Vision', audio: 'E-AC-3 Atmos', size: '24.8 GB', codec: 'HEVC', br: '31 Mbps', addon: 'Northwind', note: 'Remote server · MP4' },
    { q: '4K', hdr: 'HDR10', audio: 'DTS-HD MA 5.1', size: '38.4 GB', codec: 'HEVC', br: '48 Mbps', addon: 'Relay', note: 'Remote server · MKV' },
    { q: '1080p', hdr: 'SDR', audio: 'E-AC-3 5.1', size: '6.1 GB', codec: 'H.264', br: '8 Mbps', addon: 'Harbor', note: 'Direct HTTP · MP4' },
  ];

  // ---------- icons (original line set, 24px grid) ----------
  const I = {
    search: '<circle cx="11" cy="11" r="6.5"/><path d="M16 16l5 5"/>',
    home: '<path d="M3.5 11L12 3.5 20.5 11"/><path d="M5.5 9.5V20h13V9.5"/>',
    board: '<path d="M4 6h16M4 12h16M4 18h10"/>',
    compass: '<circle cx="12" cy="12" r="9"/><path d="M15.5 8.5l-2 5-5 2 2-5z"/>',
    library: '<path d="M5 4v16M9.5 4v16M14 5l4.5 14.5"/>',
    settings: '<circle cx="12" cy="12" r="3"/><path d="M12 2.5v3M12 18.5v3M2.5 12h3M18.5 12h3M5.3 5.3l2.1 2.1M16.6 16.6l2.1 2.1M5.3 18.7l2.1-2.1M16.6 7.4l2.1-2.1"/>',
    addons: '<path d="M9 4h6v3.5a2 2 0 104 0V7h1v6h-3.5a2 2 0 100 4H20v3H9v-3.5a2 2 0 10-4 0V20H4V9h1v.5a2 2 0 104 0z" transform="scale(.9) translate(1.3 1.3)"/>',
    play: '<path d="M7 4.5v15l12.5-7.5z" fill="currentColor" stroke-linejoin="round"/>',
    pause: '<rect x="6" y="4.5" width="4" height="15" rx="1" fill="currentColor"/><rect x="14" y="4.5" width="4" height="15" rx="1" fill="currentColor"/>',
    plus: '<path d="M12 5v14M5 12h14"/>',
    check: '<path d="M4.5 12.5l5 5 10-11"/>',
    bookmark: '<path d="M6.5 4h11v16.5L12 16.5l-5.5 4z"/>',
    bookmarkFilled: '<path d="M6.5 4h11v16.5L12 16.5l-5.5 4z" fill="currentColor"/>',
    info: '<circle cx="12" cy="12" r="9"/><path d="M12 11v6M12 7.5v.5"/>',
    mic: '<rect x="9" y="3" width="6" height="11" rx="3"/><path d="M5.5 11a6.5 6.5 0 0013 0M12 17.5V21M8.5 21h7"/>',
    audio: '<path d="M4 10v4M8 6v12M12 3v18M16 7v10M20 10v4"/>',
    subs: '<rect x="3" y="5" width="18" height="14" rx="3"/><path d="M7 11h4M13 11h4M7 15h7M16 15h1"/>',
    source: '<path d="M12 3l9 5-9 5-9-5z"/><path d="M3 12.5l9 5 9-5M3 17l9 5 9-5" opacity=".7"/>',
    cast: '<circle cx="9" cy="8" r="3.5"/><path d="M2.5 20a6.5 6.5 0 0113 0"/><circle cx="17.5" cy="9" r="2.5"/><path d="M17 14.5a5 5 0 014.5 5.5"/>',
    back10: '<path d="M4 12a8 8 0 108-8H7"/><path d="M10 1L6.5 4 10 7"/>',
    fwd10: '<path d="M20 12a8 8 0 11-8-8h5"/><path d="M14 1l3.5 3L14 7"/>',
    bksp: '<path d="M9 5h12v14H9l-6-7z"/><path d="M12.5 9.5l5 5M17.5 9.5l-5 5"/>',
    space: '<path d="M5 10v4h14v-4"/>',
    star: '<path d="M12 3l2.7 5.8 6.3.8-4.6 4.3 1.2 6.2L12 17.1 6.4 20.1l1.2-6.2L3 9.6l6.3-.8z" fill="currentColor"/>',
    chevR: '<path d="M9 5l7 7-7 7"/>',
    chevL: '<path d="M15 5l-7 7 7 7"/>',
    chevD: '<path d="M5 9l7 7 7-7"/>',
    close: '<path d="M6 6l12 12M18 6L6 18"/>',
    clock: '<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3.5 2"/>',
    skip: '<path d="M5 5v14l9-7z" fill="currentColor"/><path d="M17.5 5v14" stroke-width="2.6"/>',
    film: '<rect x="3" y="4" width="18" height="16" rx="2.5"/><path d="M7.5 4v16M16.5 4v16M3 9h4.5M3 15h4.5M16.5 9H21M16.5 15H21"/>',
    server: '<rect x="3.5" y="4" width="17" height="7" rx="2"/><rect x="3.5" y="13" width="17" height="7" rx="2"/><path d="M7 7.5h.5M7 16.5h.5"/>',
    heart: '<path d="M12 20s-7.5-4.6-7.5-10A4.3 4.3 0 0112 7.3 4.3 4.3 0 0119.5 10c0 5.4-7.5 10-7.5 10z"/>',
    shift: '<path d="M12 4l8 9h-4.5v6h-7v-6H4z"/>',
  };
  function icon(name, size, sw) {
    return `<svg class="ic" width="${size || 24}" height="${size || 24}" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="${sw || 1.9}" stroke-linecap="round" stroke-linejoin="round">${I[name]}</svg>`;
  }

  // ---------- small builders ----------
  function logo(t, cls) {
    return `<div class="logo logo-${t.logo} ${cls || ''}"><span>${t.t}</span></div>`;
  }
  function poster(t, o) {
    o = o || {};
    return `<div class="poster ${o.cls || ''}" ${o.attrs || ''}>${art(t, 400, 600, { fx: 0.5, variant: 1 })}<div class="poster-scrim"></div>${logo(t, 'poster-logo')}${o.inner || ''}</div>`;
  }
  function wide(t, o) {
    o = o || {};
    return `<div class="wide ${o.cls || ''}" ${o.attrs || ''}>${art(t, 800, 450, { fx: o.fx == null ? t.fx : o.fx, variant: o.variant || 0 })}${o.inner || ''}</div>`;
  }
  function backdrop(t, o) {
    o = o || {};
    return art(t, 1920, 1080, { fx: o.fx == null ? t.fx : o.fx, variant: o.variant || 0, grain: o.grain });
  }
  /** Episode still: same palette as the title, different composition. */
  function still(t, i) {
    const sc = ['figure', 'sea', 'city', 'peaks', 'forest', 'road', 'dunes'];
    return Object.assign({}, t, { scene: sc[i % sc.length], seed: t.seed + i * 13, fx: 0.3 + ((i * 37) % 40) / 100 });
  }
  function mount(html) {
    document.getElementById('screen').innerHTML = html;
  }

  window.V = { T, byId, episodes, sources, art, icon, logo, poster, wide, backdrop, still, mount, mix, rgba };
})();
