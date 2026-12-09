"""Builds the three Velvet icon directions: SVG masters, PNGs and index.html.

Run from the repository root:

    uv run --with uharfbuzz --with fonttools --with resvg-py \
        python design/icons/build.py --fonts <dir with fraunces.ttf and inter.ttf>

The fonts are the app's own (Fraunces and Inter, SIL OFL 1.1). All text is
converted to outlines, so the SVG files need no font to display.
Palette: Direction B "Cinema" (black, white, flat grey glass, amber #FFC55C).
"""

import argparse
import base64
import math
from pathlib import Path

import resvg_py
import uharfbuzz as hb
from fontTools.pens.boundsPen import BoundsPen
from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.transformPen import TransformPen

OUT = Path(__file__).resolve().parent
AMBER = "#FFC55C"
FONTS = {}


def text_path(font, text, size, variations, tracking=0.0):
    """Returns (path data, bounding box) for text set at the origin baseline."""
    face = hb.Face(hb.Blob.from_file_path(str(FONTS[font])))
    hbfont = hb.Font(face)
    hbfont.set_variations(variations)
    buf = hb.Buffer()
    buf.add_str(text)
    buf.guess_segment_properties()
    hb.shape(hbfont, buf, {"kern": True})
    scale = size / face.upem
    svg = SVGPathPen(None, ntos=lambda v: f"{v:.2f}")
    bounds = BoundsPen(None)
    x = 0.0
    for info, pos in zip(buf.glyph_infos, buf.glyph_positions):
        t = (scale, 0, 0, -scale, x + pos.x_offset * scale, -pos.y_offset * scale)
        hbfont.draw_glyph_with_pen(info.codepoint, TransformPen(svg, t))
        hbfont.draw_glyph_with_pen(info.codepoint, TransformPen(bounds, t))
        x += pos.x_advance * scale + tracking * size
    return svg.getCommands(), bounds.bounds


def centered_text(font, text, size, variations, cx, cy, fill, tracking=0.0, extra=""):
    d, (x0, y0, x1, y1) = text_path(font, text, size, variations, tracking)
    return (f'<path transform="translate({cx - (x0 + x1) / 2:.2f} {cy - (y0 + y1) / 2:.2f})" '
            f'd="{d}" fill="{fill}" {extra}/>')


def left_text(font, text, size, variations, x, baseline, fill, tracking=0.0):
    d, (x0, _, x1, _) = text_path(font, text, size, variations, tracking)
    return f'<path transform="translate({x - x0:.2f} {baseline:.2f})" d="{d}" fill="{fill}"/>', x1 - x0


WORDMARK = {"wght": 600, "opsz": 40}
DISPLAY = {"wght": 600, "opsz": 144, "SOFT": 50}
INTER = {"wght": 600, "opsz": 28}


def svg(w, h, inner, viewbox=None):
    return (f'<svg xmlns="http://www.w3.org/2000/svg" width="{w}" height="{h}" '
            f'viewBox="{viewbox or f"0 0 {w} {h}"}">{inner}</svg>\n')


# ---------------------------------------------------------------- A. Curtain

def curtain(w, h, p, folds, glow=0.30):
    """Velvet curtain: vertical folds in graphite, lit from below in amber."""
    total = sum(folds)
    out = [f'''<defs>
<linearGradient id="{p}f0"><stop offset="0" stop-color="#050506"/><stop offset=".34" stop-color="#3A3A42"/><stop offset=".6" stop-color="#17171B"/><stop offset="1" stop-color="#030304"/></linearGradient>
<linearGradient id="{p}f1"><stop offset="0" stop-color="#040405"/><stop offset=".46" stop-color="#2E2E35"/><stop offset=".72" stop-color="#121215"/><stop offset="1" stop-color="#020203"/></linearGradient>
<linearGradient id="{p}top" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#000" stop-opacity=".78"/><stop offset=".5" stop-color="#000" stop-opacity=".12"/><stop offset="1" stop-color="#000" stop-opacity="0"/></linearGradient>
<radialGradient id="{p}glow" cx=".5" cy="1.08" r=".78"><stop offset="0" stop-color="{AMBER}" stop-opacity="{glow}"/><stop offset=".55" stop-color="{AMBER}" stop-opacity="{glow * 0.3:.3f}"/><stop offset="1" stop-color="{AMBER}" stop-opacity="0"/></radialGradient>
</defs><rect width="{w}" height="{h}" fill="#000"/>''']
    x = 0.0
    for i, f in enumerate(folds):
        fw = f * w / total
        out.append(f'<rect x="{x:.2f}" width="{fw + 0.5:.2f}" height="{h}" fill="url(#{p}f{i % 2})"/>')
        x += fw
    out.append(f'<rect width="{w}" height="{h}" fill="url(#{p}top)"/>')
    out.append(f'<rect width="{w}" height="{h}" fill="url(#{p}glow)"/>')
    return "".join(out)


def a_bg(p):
    return curtain(432, 432, p, [46, 62, 52, 70, 56, 66, 48, 60])


def a_fg(p):
    v = centered_text("fraunces", "V", 236, DISPLAY, 216, 220, f"url(#{p}v)", extra=f'filter="url(#{p}s)"')
    return f'''<defs>
<linearGradient id="{p}v" gradientUnits="userSpaceOnUse" x1="0" y1="130" x2="0" y2="310"><stop offset="0" stop-color="#FFFFFF"/><stop offset="1" stop-color="#EDE6D8"/></linearGradient>
<filter id="{p}s" x="-30%" y="-30%" width="160%" height="170%"><feGaussianBlur in="SourceAlpha" stdDeviation="9"/><feOffset dy="10"/><feComponentTransfer><feFuncA type="linear" slope=".7"/></feComponentTransfer><feMerge><feMergeNode/><feMergeNode in="SourceGraphic"/></feMerge></filter>
</defs>{v}'''


def a_banner(p):
    folds = [30, 38, 26, 34, 40, 28, 36, 32, 40, 27, 35, 30]
    word = centered_text("fraunces", "Velvet", 74, WORDMARK, 160, 88, "#fff", tracking=-0.02,
                         extra=f'filter="url(#{p}ws)"')
    return curtain(320, 180, p, folds, glow=0.34) + f'''<defs>
<radialGradient id="{p}scrim" cx=".5" cy=".49" r=".5" gradientTransform="translate(0 .245) scale(1 .5)"><stop offset="0" stop-color="#000" stop-opacity=".62"/><stop offset="1" stop-color="#000" stop-opacity="0"/></radialGradient>
<filter id="{p}ws" x="-20%" y="-40%" width="140%" height="200%"><feGaussianBlur in="SourceAlpha" stdDeviation="4"/><feOffset dy="4"/><feComponentTransfer><feFuncA type="linear" slope=".8"/></feComponentTransfer><feMerge><feMergeNode/><feMergeNode in="SourceGraphic"/></feMerge></filter>
</defs><rect width="320" height="180" fill="url(#{p}scrim)"/>{word}'''


# ------------------------------------------------------------------- B. Fold

def fold_mark(p, halo=0.0):
    """A ribbon folded once into a V, in the 432 icon space.

    halo > 0 adds amber light behind the mark; the mark itself is unchanged.
    """
    left = "124,140 176,140 242,298 190,298"
    right = "308,140 256,140 190,298 242,298"
    light = ""
    if halo:
        shape = (f'<g fill="{AMBER}" stroke="{AMBER}" stroke-width="8" stroke-linejoin="round">'
                 f'<polygon points="{left}"/><polygon points="{right}"/></g>')
        light = f'''<defs>
<filter id="{p}h1" x="-80%" y="-80%" width="260%" height="260%"><feGaussianBlur stdDeviation="30"/></filter>
<filter id="{p}h2" x="-50%" y="-50%" width="200%" height="200%"><feGaussianBlur stdDeviation="12"/></filter>
</defs><g opacity="{halo * 0.7:.3f}" filter="url(#{p}h1)">{shape}</g><g opacity="{halo:.3f}" filter="url(#{p}h2)">{shape}</g>'''
    return light + f'''<defs>
<linearGradient id="{p}l" gradientUnits="userSpaceOnUse" x1="0" y1="140" x2="0" y2="298"><stop offset="0" stop-color="#FFFFFF"/><stop offset="1" stop-color="#DCDCE2"/></linearGradient>
<linearGradient id="{p}r" gradientUnits="userSpaceOnUse" x1="0" y1="140" x2="0" y2="298"><stop offset="0" stop-color="#B9B9C1"/><stop offset=".62" stop-color="#7C7C85"/><stop offset="1" stop-color="#3A3A41"/></linearGradient>
<clipPath id="{p}rc"><polygon points="{right}"/></clipPath>
<filter id="{p}b" x="-40%" y="-40%" width="180%" height="180%"><feGaussianBlur stdDeviation="9"/></filter>
<filter id="{p}d" x="-40%" y="-40%" width="180%" height="190%"><feGaussianBlur in="SourceAlpha" stdDeviation="10"/><feOffset dy="12"/><feComponentTransfer><feFuncA type="linear" slope=".75"/></feComponentTransfer><feMerge><feMergeNode/><feMergeNode in="SourceGraphic"/></feMerge></filter>
</defs><g filter="url(#{p}d)" stroke-linejoin="round" stroke-width="8">
<polygon points="{right}" fill="url(#{p}r)" stroke="url(#{p}r)"/>
<g clip-path="url(#{p}rc)"><polygon points="{left}" transform="translate(14 4)" fill="#000" opacity=".55" filter="url(#{p}b)"/></g>
<polygon points="{left}" fill="url(#{p}l)" stroke="url(#{p}l)"/>
</g>'''


def warm(p, w, h, cx, cy, strength):
    """Amber light on the background, centred behind the mark."""
    if not strength:
        return ""
    return f'''<defs><radialGradient id="{p}w" cx="{cx}" cy="{cy}" r=".42"><stop offset="0" stop-color="{AMBER}" stop-opacity="{strength}"/><stop offset=".5" stop-color="{AMBER}" stop-opacity="{strength * 0.25:.3f}"/><stop offset="1" stop-color="{AMBER}" stop-opacity="0"/></radialGradient></defs>
<rect width="{w}" height="{h}" fill="url(#{p}w)"/>'''


def b_bg(p, glow=0.0):
    return f'''<defs><radialGradient id="{p}g" cx=".5" cy=".44" r=".62"><stop offset="0" stop-color="#2E2E34"/><stop offset=".55" stop-color="#111114"/><stop offset="1" stop-color="#000"/></radialGradient></defs>
<rect width="432" height="432" fill="url(#{p}g)"/>''' + warm(p, 432, 432, .5, .52, glow)


def b_fg(p, halo=0.0):
    return fold_mark(p, halo)


def lockup(mark, mark_box, size, gap, text_fill="#fff"):
    """Mark on the left, wordmark on the right, centred in the 320x180 banner."""
    mx0, my0, mx1, my1 = mark_box
    scale = size / (my1 - my0)
    d, (x0, y0, x1, y1) = text_path("fraunces", "Velvet", 62, WORDMARK, -0.02)
    mark_w = (mx1 - mx0) * scale
    start = (320 - (mark_w + gap + (x1 - x0))) / 2
    tx, ty = start - mx0 * scale, 90 - (my0 + my1) / 2 * scale
    # The wordmark sits on the x-height band, so the lockup reads as centred.
    word = (f'<path transform="translate({start + mark_w + gap - x0:.2f} {90 - (y0 + y1) / 2 + 3:.2f})" '
            f'd="{d}" fill="{text_fill}"/>')
    return f'<g transform="translate({tx:.2f} {ty:.2f}) scale({scale:.4f})">{mark}</g>{word}'


def b_banner(p, glow=0.0, halo=0.0):
    return f'''<defs><radialGradient id="{p}g" cx=".3" cy=".46" r=".8"><stop offset="0" stop-color="#2B2B31"/><stop offset=".5" stop-color="#101013"/><stop offset="1" stop-color="#000"/></radialGradient></defs>
<rect width="320" height="180" fill="url(#{p}g)"/>''' + warm(p, 320, 180, .23, .52, glow) + lockup(
        fold_mark(p + "m", halo), (120, 136, 312, 302), 74, 20)


def fold_glow(glow, halo):
    """Direction D: B's Fold with C's amber light behind the mark."""
    return (lambda p: b_bg(p, glow), lambda p: b_fg(p, halo), lambda p: b_banner(p, glow, halo))


# ------------------------------------------------------------------- C. Beam

def beam_mark(p):
    """A V drawn by projector light: white-hot at the lens, amber as it spreads."""
    return f'''<defs>
<linearGradient id="{p}a" gradientUnits="userSpaceOnUse" x1="0" y1="304" x2="0" y2="134"><stop offset="0" stop-color="#FFFFFF"/><stop offset=".3" stop-color="#FFE2A6"/><stop offset="1" stop-color="{AMBER}"/></linearGradient>
<linearGradient id="{p}c" gradientUnits="userSpaceOnUse" x1="0" y1="304" x2="0" y2="134"><stop offset="0" stop-color="{AMBER}" stop-opacity=".62"/><stop offset=".7" stop-color="{AMBER}" stop-opacity=".12"/><stop offset="1" stop-color="{AMBER}" stop-opacity="0"/></linearGradient>
<filter id="{p}g" x="-50%" y="-50%" width="200%" height="200%"><feGaussianBlur stdDeviation="14"/></filter>
</defs>
<polygon points="136,134 296,134 216,304" fill="url(#{p}c)"/>
<polyline points="136,134 216,304 296,134" fill="none" stroke="{AMBER}" stroke-width="22" stroke-linecap="round" stroke-linejoin="round" opacity=".55" filter="url(#{p}g)"/>
<polyline points="136,134 216,304 296,134" fill="none" stroke="url(#{p}a)" stroke-width="22" stroke-linecap="round" stroke-linejoin="round"/>'''


def c_bg(p):
    return f'''<defs><radialGradient id="{p}g" cx=".5" cy=".72" r=".7"><stop offset="0" stop-color="#2A2114"/><stop offset=".5" stop-color="#0D0B08"/><stop offset="1" stop-color="#000"/></radialGradient></defs>
<rect width="432" height="432" fill="url(#{p}g)"/>'''


def c_fg(p):
    return beam_mark(p)


def c_banner(p):
    return f'''<defs><radialGradient id="{p}g" cx=".29" cy=".7" r=".75"><stop offset="0" stop-color="#2C2214"/><stop offset=".5" stop-color="#0E0C08"/><stop offset="1" stop-color="#000"/></radialGradient></defs>
<rect width="320" height="180" fill="url(#{p}g)"/>''' + lockup(beam_mark(p + "m"), (125, 123, 307, 315), 82, 18)


DIRECTIONS = [
    ("a", "Curtain", "A serif V in front of a velvet curtain, lit from below like a stage. "
     "The banner is the app's own Fraunces wordmark on the same curtain.", a_bg, a_fg, a_banner),
    ("b", "Fold", "One ribbon of fabric folded into a V: white face, grey reverse. "
     "Strictly black and white, the closest to Direction B's own screens.", b_bg, b_fg, b_banner),
    ("c", "Beam", "The V is projector light: white at the lens, amber as it spreads. "
     "The only option that leads with the amber accent.", c_bg, c_fg, c_banner),
    ("d1", "Fold, soft glow", "B's Fold mark, wordmark and black-and-white base, with C's orange-gold "
     "light behind the mark. The softer of two strengths.", *fold_glow(0.13, 0.34)),
    ("d2", "Fold, strong glow", "The same as D1 with the light turned up: a clear amber halo "
     "around the mark and a warmer background.", *fold_glow(0.26, 0.62)),
]


# ------------------------------------------------------- previews and output

def squircle(cx, cy, r, n=5.0, steps=180):
    pts = []
    for i in range(steps):
        t = 2 * math.pi * i / steps
        c, s = math.cos(t), math.sin(t)
        pts.append(f"{cx + r * math.copysign(abs(c) ** (2 / n), c):.2f},"
                   f"{cy + r * math.copysign(abs(s) ** (2 / n), s):.2f}")
    return f'<polygon points="{" ".join(pts)}"/>'


def masked(bg, fg, shape):
    """The launcher's view: the centre 72dp of the 108dp layers, masked."""
    return svg(512, 512, f'<defs><clipPath id="mask">{shape}</clipPath></defs>'
               f'<g clip-path="url(#mask)">{bg("bg")}{fg("fg")}</g>', "72 72 288 288")


def placeholder(x, y, fill, glyph):
    return (f'<rect x="{x}" y="{y}" width="320" height="180" rx="14" fill="{fill}"/>'
            f'<g transform="translate({x + 160} {y + 90})" fill="none" stroke="#fff" stroke-opacity=".28" stroke-width="6">{glyph}</g>')


def tv_preview(banner):
    """A neutral Google TV style apps row at 1080p; the banner is shown focused."""
    tabs, x = [], 300
    for label in ("Search", "For you", "Apps", "Library"):
        on = label == "Apps"
        path, w = left_text("inter", label, 30, INTER, x, 110, "#111" if on else "#C9CCD1")
        if on:
            tabs.append(f'<rect x="{x - 28}" y="68" width="{w + 56:.1f}" height="62" rx="31" fill="#E9EBEE"/>')
        tabs.append(path)
        x += w + 76
    heading, _ = left_text("inter", "Your apps", 34, INTER, 96, 562, "#E9EBEE")
    name, _ = left_text("inter", "Velvet", 28, INTER, 96, 850, "#fff")
    fx, fy, fw, fh = 96, 606, 352, 198  # focused tile: the 320x180 banner at 1.1x
    skeleton = "".join(f'<rect x="{96 + i * 344}" y="912" width="320" height="180" rx="14" fill="#fff" fill-opacity=".05"/>'
                       for i in range(5))
    return svg(1920, 1080, f'''<defs>
<linearGradient id="tv-bg" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#15171B"/><stop offset="1" stop-color="#08090B"/></linearGradient>
<linearGradient id="tv-hero" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="#262A31"/><stop offset="1" stop-color="#15171B"/></linearGradient>
<clipPath id="tv-clip"><rect x="{fx}" y="{fy}" width="{fw}" height="{fh}" rx="16"/></clipPath>
<filter id="tv-shadow" x="-30%" y="-30%" width="160%" height="190%"><feGaussianBlur stdDeviation="22"/></filter>
</defs>
<rect width="1920" height="1080" fill="url(#tv-bg)"/>
<circle cx="140" cy="99" r="28" fill="#fff" fill-opacity=".14"/>{"".join(tabs)}
<rect x="96" y="176" width="1728" height="300" rx="24" fill="url(#tv-hero)"/>
<rect x="152" y="268" width="520" height="34" rx="17" fill="#fff" fill-opacity=".12"/>
<rect x="152" y="326" width="340" height="22" rx="11" fill="#fff" fill-opacity=".07"/>
<rect x="152" y="366" width="400" height="22" rx="11" fill="#fff" fill-opacity=".07"/>
{heading}
<rect x="{fx + 8}" y="{fy + 24}" width="{fw - 16}" height="{fh}" rx="16" fill="#000" opacity=".8" filter="url(#tv-shadow)"/>
<g clip-path="url(#tv-clip)"><svg x="{fx}" y="{fy}" width="{fw}" height="{fh}" viewBox="0 0 320 180">{banner}</svg></g>
<rect x="{fx - 5}" y="{fy - 5}" width="{fw + 10}" height="{fh + 10}" rx="20" fill="none" stroke="#fff" stroke-width="4"/>
{placeholder(476, 615, "#2B2F36", '<circle r="34"/>')}
{placeholder(820, 615, "#23262C", '<rect x="-36" y="-30" width="72" height="60" rx="12"/>')}
{name}{skeleton}''')


def render(svg_text, path, width, height):
    path.write_bytes(bytes(resvg_py.svg_to_bytes(svg_string=svg_text, width=width, height=height,
                                                 skip_system_fonts=True)))


def data_uri(path):
    return "data:image/png;base64," + base64.b64encode(path.read_bytes()).decode()


def build_index():
    cols = []
    for key, name, idea, *_ in DIRECTIONS:
        d = OUT / key
        img = lambda f, css="": f'<img class="{css}" src="{data_uri(d / f)}" alt="{name}: {f}">'
        cols.append(f'''<section>
<h2><span>{key.upper()}</span> {name}</h2>
<p>{idea}</p>
<h3>On the TV, 1920x1080 (click for full size)</h3>
<a href="{key}/tv-preview-1920x1080.png">{img("tv-preview-1920x1080.png", "tv")}</a>
<h3>TV banner, 320x180 at 1:1 and the 640x360 asset</h3>
<div class="row">{img("banner-320x180.png", "b1")}{img("banner-640x360.png", "b2")}</div>
<h3>Launcher icon: circle and squircle, large and at 48 px</h3>
<div class="row">{img("icon-preview-circle.png", "big")}{img("icon-preview-squircle.png", "big")}{img("icon-preview-circle.png", "small")}{img("icon-preview-squircle.png", "small")}</div>
<h3>Adaptive layers, 432x432: foreground and background</h3>
<div class="row">{img("icon-foreground-432.png", "layer check")}{img("icon-background-432.png", "layer")}</div>
</section>''')
    (OUT / "index.html").write_text(f'''<!doctype html>
<html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Velvet: app icon and TV banner options</title>
<style>
body {{ margin: 0; padding: 40px; background: #0B0B0D; color: #EBEBF5; font: 16px/1.5 system-ui, sans-serif; }}
h1 {{ font-size: 28px; margin: 0 0 6px; }} .lead {{ color: #A9A9B4; max-width: 900px; margin: 0 0 32px; }}
main {{ display: grid; grid-template-columns: repeat(auto-fit, minmax(380px, 1fr)); gap: 32px; }}
section {{ background: #141417; border: 1px solid #26262B; border-radius: 18px; padding: 24px; min-width: 0; }}
h2 {{ margin: 0 0 6px; font-size: 24px; }} h2 span {{ color: #FFC55C; margin-right: 6px; }}
h3 {{ font-size: 13px; font-weight: 600; color: #A9A9B4; margin: 24px 0 10px; text-transform: uppercase; letter-spacing: .04em; }}
p {{ margin: 0; min-height: 4.5em; }} img {{ display: block; }}
.row {{ display: flex; gap: 16px; align-items: center; flex-wrap: wrap; }}
.tv {{ width: 100%; border-radius: 10px; }} .b1 {{ width: 320px; height: 180px; border-radius: 10px; }} .b2 {{ width: 100%; max-width: 640px; border-radius: 10px; }}
.big {{ width: 144px; }} .small {{ width: 48px; }} .layer {{ width: 172px; border: 1px solid #26262B; }}
.check {{ background: repeating-conic-gradient(#2a2a2e 0 25%, #1c1c20 0 50%) 0 0 / 24px 24px; }}
</style>
<h1>Velvet: app icon and TV banner options</h1>
<p class="lead">Three directions in the Direction B "Cinema" palette, plus D1 and D2: the Fold mark with the Beam glow at two strengths. Each shows the banner in a mock Google TV apps row, the banner on its own, and the launcher icon under a circle and a squircle mask. Nothing here is wired into the app.</p>
<main>{"".join(cols)}</main></html>
''')


def main():
    args = argparse.ArgumentParser()
    args.add_argument("--fonts", type=Path, required=True)
    fonts = args.parse_args().fonts
    FONTS.update(fraunces=fonts / "fraunces.ttf", inter=fonts / "inter.ttf")
    circle = '<circle cx="216" cy="216" r="144"/>'
    for key, _, _, bg, fg, banner in DIRECTIONS:
        d = OUT / key
        d.mkdir(exist_ok=True)
        masters = {
            "icon-foreground.svg": svg(432, 432, fg("fg")),
            "icon-background.svg": svg(432, 432, bg("bg")),
            "banner.svg": svg(320, 180, banner("bn")),
        }
        for name, text in masters.items():
            (d / name).write_text(text)
        render(masters["icon-foreground.svg"], d / "icon-foreground-432.png", 432, 432)
        render(masters["icon-background.svg"], d / "icon-background-432.png", 432, 432)
        render(masked(bg, fg, circle), d / "icon-preview-circle.png", 512, 512)
        render(masked(bg, fg, squircle(216, 216, 144)), d / "icon-preview-squircle.png", 512, 512)
        render(masters["banner.svg"], d / "banner-320x180.png", 320, 180)
        render(masters["banner.svg"], d / "banner-640x360.png", 640, 360)
        render(tv_preview(banner("bn")), d / "tv-preview-1920x1080.png", 1920, 1080)
    build_index()


if __name__ == "__main__":
    main()
