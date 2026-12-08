# Interactive prototypes: B Cinema and C Ambient

Two of the [visual directions](../README.md) as pages you can drive like the
TV, to judge how each one moves. They are for choosing a look; nothing here is
app code.

Open a file in any browser, on a laptop or a phone. Each is one self-contained
file and makes no network requests.

- [b-cinema.html](b-cinema.html): direction B, Cinema
- [c-ambient.html](c-ambient.html): direction C, Ambient

The 1920x1080 screen scales to fit the window.

## Remote

| Remote | Keyboard | Mouse or touch |
| --- | --- | --- |
| D-pad | Arrow keys | Swipe, or scroll the wheel |
| OK | Enter | Click or tap the item |
| Back | Backspace or Escape | "Back" in the bottom right corner |

## What you can do

- **Home:** move along rows and between them. In B, Left and Right on the
  hero buttons change the featured title. In C, the accent colour follows the
  focused title and the carousel slides.
- **Title Details:** Enter on any card. Choose a source (B opens a sheet on the
  right, C lists them in place), switch season, pick an episode.
- **Player:** Play or an episode. The controls hide after four seconds; Up,
  Enter or a tap brings them back. Skip Intro, Audio, Subtitles and Source
  work. The PCM badge shows only for the TrueHD source with its first audio
  track.
- **Search:** from the search icon in the menu. Type with the on-screen keys
  and the results change as you type. The mic listens for about two seconds,
  then fills in a query.

Movies, Series, Library, Addons, Settings and Cast only say they are not part
of this preview.

## What differs from the TV

- Focus glows are browser shadows here. The app will draw them as gradients,
  as the cost notes in the [directions page](../README.md) describe. Nothing
  uses blur.
- The browser shows how the motion is designed: which things move, how far and
  for how long (150 to 250 ms). It does not show how smoothly the TV will run
  it; Milestone 3 measures that on the TV.
- Titles, artwork, episodes, sources and tracks are invented, as in the PNGs.

## Rebuild

Needs Node 22 or later. No packages to install.

```sh
node build.mjs
```

It writes both HTML files from `src/` here and from `../src` (each direction's
`style.css`, the shared kit and the fonts), which it reads unchanged. Edit
those, never the HTML files.
