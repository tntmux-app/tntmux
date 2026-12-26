# TNTmux brand assets

The mark is three terminal tiles that overlap in a T, the way tiles overlap on
the TNTmux desktop. The front tile is the focused one, with a coral title bar.
Its output spells TNT in Morse code: a dash, a dash and a dot, a dash, and then
the cursor. On the icon, the tiles sit on an ink field, a little darker than
they are.

![TNTmux](tntmux-social-preview.png)

## Files

| File                                                       | What                                                                                                 | For                                                           |
| ---------------------------------------------------------- | ---------------------------------------------------------------------------------------------------- | ------------------------------------------------------------- |
| [`tntmux-icon.svg`](tntmux-icon.svg)                       | The app icon in a rounded square                                                                     | READMEs, web pages, a favicon                                 |
| [`tntmux-icon-512.png`](tntmux-icon-512.png)               | The app icon, a full square, 32-bit                                                                  | Google Play, which rounds the corners itself, and F-Droid     |
| [`tntmux-logo.svg`](tntmux-logo.svg)                       | The icon and the wordmark, ink text                                                                  | Light backgrounds                                             |
| [`tntmux-logo-dark.svg`](tntmux-logo-dark.svg)             | The icon and the wordmark, snow text                                                                 | Dark backgrounds                                              |
| [`tntmux-mark.svg`](tntmux-mark.svg)                       | The tiles alone, on transparent                                                                      | Light backgrounds, or near-black ones like the icon's field   |
| [`tntmux-mark-mono.svg`](tntmux-mark-mono.svg)             | The tiles' silhouettes in one color: black as an image, the text color (`currentColor`) when inlined | One-color uses: print, stickers, small marks                  |
| [`tntmux-feature-graphic.png`](tntmux-feature-graphic.png) | 1024 × 500, 24-bit, no alpha                                                                         | Google Play's feature graphic, and F-Droid's                  |
| [`tntmux-social-preview.png`](tntmux-social-preview.png)   | 1280 × 640                                                                                           | GitHub's social preview (Settings → General → Social preview) |

In the app, `android/app/src/main/res/` has:

- the adaptive launcher icon, `mipmap-anydpi/ic_launcher.xml` and
  `ic_launcher_round.xml`. Its layers are `drawable/ic_launcher_background.xml`,
  `ic_launcher_foreground.xml`, and `ic_launcher_monochrome.xml`, the last for
  themed icons on Android 13 and later;
- per-build-type dev backgrounds in
  `android/app/src/{debug,coverage,minified}/res/drawable/ic_launcher_background.xml`
  using a deep emerald radial field (`#1B5E3A` to `#0B2918`) so local builds
  stand apart from production `com.tntmux`;
- the notification's status bar icon, `drawable/ic_stat_tntmux.xml`.

A README can switch logos with the reader's theme:

```html
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/brand/tntmux-logo-dark.svg">
  <img src="docs/brand/tntmux-logo.svg" alt="TNTmux" height="72">
</picture>
```

## Colors

| Name     | Hex       | Used for                                                                     |
| -------- | --------- | ---------------------------------------------------------------------------- |
| Ink      | `#1F1B2B` | The field (a radial gradient to Ink deep), the wordmark on light backgrounds |
| Ink deep | `#0D0B12` | The field's edge                                                             |
| Tile     | `#3B3550` | Tile bodies                                                                  |
| Slate    | `#9A9EB5` | Output lines, the Morse tagline                                              |
| Bone     | `#F3ECE1` | The cursor                                                                   |
| Snow     | `#F4F1F8` | The wordmark on dark backgrounds                                             |
| Blue     | `#5D86CF` | The back left tile's title bar                                               |
| Teal     | `#1E9E8A` | The back right tile's title bar                                              |
| Coral    | `#EF5A3A` | The focused tile's title bar                                                 |

Blue, Teal, and Coral open the app's title bar palette, so tiles can look like
the icon's.

## Using the mark

- Keep the tiles as they are: their order, their colors, and the gaps between
  them.
- The gaps are cut out, so the background shows through them. Put the color mark
  on light backgrounds or on near-black ones. On anything in between, use the
  icon or the one-color mark.
- Give the mark clear space of at least a tile's title-bar height on every side.
- Add no shadows, outlines, gradients, or rotation beyond what the files have.

On the launcher icon, the four outer corners lie on one circle around the icon's
center, at 0.78 of the mask's radius: the blue tile's top left, the teal one's
top right, and the coral one's bottom corners. Google's own glyphs with corners
reach that far in a Pixel's app drawer, so the icon sits evenly among them.

Under the wordmark on the store and social images, TNT in Morse runs from the
first T's stem to the second's.

The wordmark is drawn from geometric shapes, not set in a font, so it needs no
font license and looks the same everywhere.

## Changing them

Every file here, and every icon resource that [Files](#files) lists, comes from
one geometry in [`scripts/brand/generate.py`](../../scripts/brand/generate.py).
Change the script, never the outputs, then run it. `scripts/ci/test_brand.py`
fails CI when a file and the script disagree.

```sh
scripts/brand/generate.py          # the SVGs and the Android resources
scripts/brand/generate.py --png    # also the PNGs, rendered by a local google-chrome or chromium
```

The script uses only Python's standard library, and downloads nothing.
