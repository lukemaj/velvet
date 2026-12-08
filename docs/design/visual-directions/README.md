# Velvet visual directions

Three candidate looks for Velvet on Google TV, each rendered as four exact
1920x1080 screens: Home, Title Details, Player and Search. One of them becomes
the brief for the Milestone 3 interface. This page is for choosing; nothing here
is app code.

Every screen shows one focused D-pad state. The same series, episode and source
list appear in all three directions, so differences you see are design, not
content.

| | A. Board | B. Cinema | C. Ambient |
| --- | --- | --- | --- |
| Draws on | Stremio's TV layout | Apple TV app | Streamyfin |
| Navigation | Icon rail on the left | Floating tab bar on top | Floating dock on the left |
| Artwork | Backdrop behind a preview pane | Full-bleed backdrop | Cards only, no backdrop |
| Colour | Indigo with a violet accent | Black and white | Black, accent taken from the focused title |
| Focus | Larger card, white ring, violet bloom | Larger card or white fill, deep shadow | Ring and glow in the title's colour |
| Image memory, Home / Details (estimate) | 7.4 MB / 4.7 MB | 11.7 MB / 9.2 MB | 7.5 MB / 1.4 MB |

## A. Board

**Idea:** Stremio's TV board, kept as it is and polished: a left icon rail, a
preview pane that describes whatever is focused, and rows anchored under it.

| Home | Title Details |
| --- | --- |
| ![A Home](a-board/01-home.png) | ![A Details](a-board/02-details.png) |
| **Player** | **Search** |
| ![A Player](a-board/03-player.png) | ![A Search](a-board/04-search.png) |

How it moves:

- The focused card stays at the left edge of its row; the row slides under it.
- Up and down move whole rows. The focused row stays directly under the preview
  pane and the next row's heading peeks at the bottom.
- The preview pane (title, rating, synopsis, backdrop) follows focus. It updates
  after focus rests for about 300 ms, so a fast scroll does not load a backdrop
  for every card it passes.
- On Details, seasons are tabs, episodes are a row, and streams are a row of
  large cards, as in Stremio.

Refinements over the reference: a serif title lockup, Continue Watching as
landscape cards with progress, a solid white focus ring, and one accent colour.

| Effect | Where | Cost on the TV (estimate) | Cheap form used |
| --- | --- | --- | --- |
| Blur | None | None | Not needed |
| Translucency | Two gradient scrims over the 1400x660 backdrop; progress tracks | Low: about 0.9 million pixels blended twice | Static gradient brushes drawn once per frame, no offscreen layer |
| Shadows | Focused item only: white ring plus violet bloom | Low | Ring is a stroke; bloom is a radial gradient behind the card, not a runtime shadow |
| Backdrop animation | 300 ms crossfade when focus rests on a new title | Low to medium: two backdrops blended for 300 ms, then idle | Debounce focus; never animate while a row scrolls |

Decoded bitmaps: Home holds 1 backdrop at 1280x720 (3.5 MB), 5 landscape cards
at 400x225 (1.7 MB) and 10 posters at 196x294 (2.2 MB), about **7.4 MB**.
Details holds the backdrop and 6 episode stills at 296x167, about **4.7 MB**.

## B. Cinema

**Idea:** the artwork is the interface: a full-bleed backdrop, one title lockup,
white pill buttons and a floating tab bar, in black and white so the film
supplies the colour.

| Home | Title Details |
| --- | --- |
| ![B Home](b-cinema/01-home.png) | ![B Details](b-cinema/02-details.png) |
| **Player** | **Search** |
| ![B Player](b-cinema/03-player.png) | ![B Search](b-cinema/04-search.png) |

How it moves:

- Home opens on a featured title. Down moves into Continue Watching, and the
  hero text gives way to rows.
- A focused card grows toward the viewer with a white edge and a deep shadow.
  A focused button or list row turns solid white.
- Details keeps the backdrop full screen. Sources open as a sheet on the right;
  episodes sit in a row along the bottom.
- Search uses a one-line keyboard: left and right sweep the alphabet, the mic is
  at the start of the line.

| Effect | Where | Cost on the TV (estimate) | Cheap form used |
| --- | --- | --- | --- |
| Blur | None drawn. The "glass" bar, pills and sheet are flat fills at 78 to 93% opacity | None as drawn. Real blur-behind would be high: the backdrop is captured and blurred again on every frame it changes | Flat translucent fill with a 1 px light edge |
| Translucency | Three full-width gradient scrims over the backdrop; glass fills | Medium: the most overdraw of the three, about 1.5 million pixels blended three times on Home and 2.1 million twice on Details | Static gradients. They could be merged into one pre-baked scrim image |
| Shadows | Focused card, source sheet, tab bar | Low to medium | A gradient drawn under the item; no blurred shadow at runtime |
| Backdrop animation | Hero changes between featured titles | Medium to high: two full-screen bitmaps and two full-screen blends during the fade | Advance on user input only, or decode backdrops at 1280x720 |

Decoded bitmaps: Home holds 1 backdrop at 1920x1080 (7.9 MB), 5 landscape cards
(1.7 MB) and 10 posters at 190x285 (2.1 MB), about **11.7 MB**, and about
**19.6 MB** while two backdrops crossfade. Details holds the backdrop and 6
episode stills at 316x178, about **9.2 MB**. Decoding backdrops at 1280x720
brings these to about 7.3 MB (10.8 MB in a crossfade) and 4.8 MB, at the price
of a softer image.

## C. Ambient

**Idea:** Streamyfin's look moved to the TV: true black, soft rounded cards,
chips for facts, and one accent colour that follows the focused title.

| Home | Title Details |
| --- | --- |
| ![C Home](c-ambient/01-home.png) | ![C Details](c-ambient/02-details.png) |
| **Player** | **Search** |
| ![C Player](c-ambient/03-player.png) | ![C Search](c-ambient/04-search.png) |

How it moves:

- The focus ring, its glow, the progress button and the Skip Intro button take
  a colour from the focused title's poster. The colour fades when focus moves.
- Home starts with a card carousel that slides sideways, then rows.
- Details has no backdrop: poster on the left, the play button filled to the
  resume point, sources as a radio list, episodes as a list on the right.
- The player keeps transport in the centre and options in the top right, as
  Streamyfin does.

| Effect | Where | Cost on the TV (estimate) | Cheap form used |
| --- | --- | --- | --- |
| Blur | None | None | The ambient wash is a radial gradient in the title's colour, not a blurred image |
| Translucency | Info panel inside the hero card; scrims inside cards | Low: small areas | Flat fills and short gradients |
| Shadows | Focused item only: accent ring plus glow | Low | Ring is a stroke; glow is a radial gradient |
| Backdrop animation | None full screen. The hero carousel slides two 1380x392 cards | Low: a transform of two layers | No crossfade needed |
| Accent colour | One colour per title | No GPU cost. A one-time CPU step per poster | Sample a tiny copy of the poster off the main thread and store the colour with the title |

Decoded bitmaps: Home holds 2 hero slides at 1380x392 (4.1 MB), 5 landscape
cards at 372x209 (1.5 MB) and 10 posters at 180x270 (1.9 MB), about **7.5 MB**.
Details holds one poster at 380x570 and 5 episode stills at 220x124, about
**1.4 MB**.

## How the costs were estimated

Target: the reference TV in the Spec (#1). MediaTek SoC with a Mali GPU on
SkiaGL, 2.4 GB RAM, 32-bit, Compose for TV, a 1920x1080 UI surface, Coil memory
cache capped at 24 to 32 MB.

- **Nothing here is measured.** The cost classes are reasoning from pixel areas
  and layer counts in the mockups. Milestone 3 measures the chosen direction on
  the TV with its scroll benchmark.
- Memory is decoded size: width x height x 4 bytes (ARGB_8888), images decoded
  at the size they are drawn, MB meaning 2^20 bytes. The counts include one or
  two cards past the screen edge. A studio logo image, where an addon supplies
  one, adds up to about 1 MB unless it is decoded at display height.
- Coil's hardware bitmaps live in graphics memory, not the Java heap. They
  still count against the app's total memory and against the Coil cache cap.
- The player screens decode no artwork. The video runs on its own surface and
  the controls are text and vector shapes in all three directions.
- No direction uses blur. Compose can blur an element's own content on
  Android 12 and later, but blurring what lies behind an element needs a
  capture and blur pass per frame, and Velvet's minimum Android version (9) has
  no blur at all, so every "glass" surface is a flat fill.
- Focus growth is a transform on one layer in the app, which costs no layout.

Technical note: C is the lightest on Details and never holds a full-screen
bitmap; B is the heaviest because of full-screen backdrops, and its hero fade
can take most of a 24 MB image cache unless backdrops are decoded smaller. All
three fit the budget as drawn.

## References studied

Public screenshots, viewed 2026-12-08:

- Stremio for Android TV: the screenshots in
  [Stremio's Android TV announcement](https://blog.stremio.com/stremio-for-android-tv-now-in-google-play-store/)
  (board, details with seasons and stream cards, discover).
- Streamyfin: `assets/images/screenshots` in
  [streamyfin/streamyfin](https://github.com/streamyfin/streamyfin) (home,
  media details, search, player). These are the phone app.
- Apple TV app: the iPad and Vision Pro screenshots on its
  [App Store page](https://apps.apple.com/us/app/apple-tv/id1174078549). The
  page carries no Apple TV box captures.

None of the directions uses a numbered top-ten row, auto-playing previews, a
profile picker, or a dense left menu with text labels.

## What is synthetic

- Titles, plots, episode names, addon names ("Relay", "Northwind", "Harbor",
  "Aurora Catalog") and file sizes are invented.
- Artwork is generated by `src/shared/kit.js` as SVG. There are no photographs
  or studio images.
- Fonts in `src/fonts` are Latin subsets of Inter, Plus Jakarta Sans, Manrope,
  Fraunces, Bebas Neue and Unbounded, all under the SIL Open Font License
  (`src/fonts/OFL.txt`).

## Render the PNGs again

Needs Node 22 or later and Google Chrome or Chromium. No packages to install.

```sh
node render.mjs            # all three directions
node render.mjs b-cinema   # one direction
CHROME=/path/to/chrome node render.mjs
```

Each run prints the 12 file paths and overwrites the PNGs. Repeated runs give
the same images; the film-grain filter on the artwork can differ by up to 2
levels out of 255 in a few hundred pixels.

Each screen is also a page you can open in a browser, for example
`src/a-board/home.html`. A direction is one `app.js` (content and layout) and
one `style.css`; `src/shared` holds the artwork generator, icons and the
catalog.
