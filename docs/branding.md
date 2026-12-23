# Brand assets

[Back to dudan](../README.md) · [Documentation](README.md)

The four supplied SVGs in `assets/` are the source artwork. Keep them intact when generating platform assets.

| Asset | Use |
| --- | --- |
| [Icon](../assets/dudan-icon.svg) | Standalone mark on a dark background |
| [Wordmark](../assets/dudan-wordmark.svg) | Full name, used at the top of the README |
| [App icon](../assets/dudan-app-icon.svg) | Rounded tile with the mark and colored rim |
| [Animated reveal](../assets/dudan-reveal.svg) | Logo animation; open the downloaded SVG in a browser to play it |

The three static designs also have PNG exports alongside their SVGs. The reveal stays as SVG to preserve its animation.

## Regenerate Android assets and PNGs

From the repository root:

```sh
npm ci --prefix tools/brand-assets
npm run --prefix tools/brand-assets generate
```

The generator renders the supplied paths and gradients with resvg. It writes the static PNG exports, transparent in-app marks with and without a glow, and the adaptive launcher foreground. Android supplies the launcher's outer mask, so the foreground omits the artwork's rounded tile and rim. The launcher background uses the tile's original colors.

Notification and themed launcher icons use a white silhouette of the same mark. Their path coordinates are in the generator, and once more in `desktop/packaging/generate-icons.mjs` for the Mac menu bar icon; update both if the source geometry changes. The launcher background is in `app/src/main/res/drawable/ic_launcher_background.xml`.

`DudanMark` displays the transparent mark throughout the app. It pulses while the agent works and stays still when idle.

## Regenerate the desktop icons

One script draws the desktop app's window, tray and installer icons, for Windows and macOS. It runs on either system:

```sh
npm ci --prefix tools/brand-assets
node desktop/packaging/generate-icons.mjs
```

| Output | Use |
| --- | --- |
| `desktop/packaging/dudan.ico` | Windows app and installer |
| `desktop/packaging/dudan.icns` | Mac app, in the DMG that [`macDmg`](development.md#build-the-mac-app) builds. |
| `app-*.png` in `desktop/src/main/resources/icons/` | Window icons: Windows taskbar and Alt-Tab |
| `tray-*.png` in the same folder | Windows and Linux tray |
| `tray-mac-18.png` and `tray-mac-36.png` in the same folder | Mac menu bar, on a normal and a Retina display |
| `desktop/build/ui-shots/icon-preview.png` | Preview of the Windows icons on a dark and a light taskbar; not committed |

The Mac icon is the Windows drawing on a wider canvas. A Mac icon needs empty space around it, so its tile is 824 px on a canvas of 1024 px, as in Apple's own icons. Up to 32 px it uses the small drawing, with a bolder mark. The file holds 16, 32, 128, 256 and 512 pt, each at single and double size.

The menu bar icon is a template image: only black and transparent. macOS draws it dark on a light menu bar and light on a dark one, so don't add color to it.

On a Mac, check the result with the tools that come with macOS:

```sh
iconutil -c iconset -o /tmp/dudan.iconset desktop/packaging/dudan.icns
sips -g pixelWidth -g pixelHeight /tmp/dudan.iconset/*.png
```

You get ten PNGs, from 16 to 1024 px. Open them and look at the small ones on a light and a dark background. `iconutil` draws a light rim around `icon_16x16.png` and `icon_32x32.png`; it does that with its own files too, and the rim is not in the `.icns`.
