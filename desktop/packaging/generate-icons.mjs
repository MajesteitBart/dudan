import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { Resvg } from "../../tools/brand-assets/node_modules/@resvg/resvg-js/index.js";

const dir = path.dirname(fileURLToPath(import.meta.url));
const desktopDir = path.resolve(dir, "..");
const outDir = path.resolve(desktopDir, "src/main/resources/icons");
fs.mkdirSync(outDir, { recursive: true });

// High-res Windows 11 app icon (>= 48 px): full-bleed squircle matching Windows 11 taskbar proportions,
// rich cobalt-indigo depth, crisp centered white 'd', and luminous blue-violet orb without corner artifacts.
function appSvgLarge() {
  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512" width="512" height="512">
  <defs>
    <linearGradient id="tile" x1="0.1" y1="0" x2="0.9" y2="1">
      <stop offset="0" stop-color="#2B5BF5"/>
      <stop offset="0.48" stop-color="#182E96"/>
      <stop offset="1" stop-color="#0C1445"/>
    </linearGradient>
    <radialGradient id="bloom" cx="34%" cy="26%" r="68%">
      <stop offset="0" stop-color="#638BFF" stop-opacity="0.42"/>
      <stop offset="0.55" stop-color="#5C4DFF" stop-opacity="0.14"/>
      <stop offset="1" stop-color="#0C1445" stop-opacity="0"/>
    </radialGradient>
    <radialGradient id="orbHalo" cx="50%" cy="58%" r="42%">
      <stop offset="0" stop-color="#4A78FF" stop-opacity="0.38"/>
      <stop offset="1" stop-color="#4A78FF" stop-opacity="0"/>
    </radialGradient>
    <linearGradient id="rim" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0" stop-color="#ffffff" stop-opacity="0.24"/>
      <stop offset="0.45" stop-color="#ffffff" stop-opacity="0.06"/>
      <stop offset="1" stop-color="#ffffff" stop-opacity="0.02"/>
    </linearGradient>
    <linearGradient id="ink" gradientUnits="userSpaceOnUse" x1="0" y1="200" x2="0" y2="446">
      <stop offset="0" stop-color="#ffffff"/>
      <stop offset="0.7" stop-color="#f5f6ff"/>
      <stop offset="1" stop-color="#dfe4ff"/>
    </linearGradient>
    <radialGradient id="hole" gradientUnits="userSpaceOnUse" cx="419" cy="360" r="47">
      <stop offset="0.55" stop-color="#16278A"/>
      <stop offset="1" stop-color="#0B1659"/>
    </radialGradient>
    <linearGradient id="orb" gradientUnits="userSpaceOnUse" x1="393" y1="387" x2="455" y2="335">
      <stop offset="0" stop-color="#24A1FF"/>
      <stop offset="0.48" stop-color="#5C63FF"/>
      <stop offset="1" stop-color="#BD5CFF"/>
    </linearGradient>
    <radialGradient id="orbHi" gradientUnits="userSpaceOnUse" cx="433" cy="341" r="30">
      <stop offset="0" stop-color="#F5E6FF" stop-opacity="0.92"/>
      <stop offset="1" stop-color="#F5E6FF" stop-opacity="0"/>
    </radialGradient>
    <clipPath id="tileClip"><rect x="16" y="16" width="480" height="480" rx="112"/></clipPath>
  </defs>
  <rect x="16" y="16" width="480" height="480" rx="112" fill="url(#tile)"/>
  <g clip-path="url(#tileClip)">
    <rect x="16" y="16" width="480" height="480" fill="url(#bloom)"/>
    <rect x="16" y="16" width="480" height="480" fill="url(#orbHalo)"/>
    <g transform="translate(256 260) scale(1.40) translate(-419 -324)">
      <circle cx="419" cy="360" r="66" fill="none" stroke="url(#ink)" stroke-width="40"/>
      <path d="M466 360 V236 Q466 230 471 227 L506 203 V360 Z" fill="url(#ink)"/>
      <circle cx="419" cy="360" r="46.5" fill="url(#hole)"/>
      <circle cx="424" cy="362" r="32" fill="url(#orb)"/>
      <circle cx="424" cy="362" r="32" fill="url(#orbHi)"/>
    </g>
  </g>
  <rect x="17.5" y="17.5" width="477" height="477" rx="110.5" fill="none" stroke="url(#rim)" stroke-width="3"/>
</svg>`;
}

// Small taskbar and tray icon (<= 40 px): crisp full-bleed squircle, bold pure-white 'd' and vibrant orb, no rim aliasing.
function appSvgSmall(tray) {
  const pad = tray ? 4 : 10;
  const side = 512 - pad * 2;
  const rx = tray ? 124 : 114;
  const scale = tray ? 1.56 : 1.50;
  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512" width="512" height="512">
  <defs>
    <linearGradient id="tile" x1="0.08" y1="0" x2="0.92" y2="1">
      <stop offset="0" stop-color="#3366FF"/>
      <stop offset="0.5" stop-color="#1D38AD"/>
      <stop offset="1" stop-color="#101C5C"/>
    </linearGradient>
    <radialGradient id="bloom" cx="32%" cy="24%" r="70%">
      <stop offset="0" stop-color="#7AA0FF" stop-opacity="0.38"/>
      <stop offset="1" stop-color="#101C5C" stop-opacity="0"/>
    </radialGradient>
    <linearGradient id="orb" gradientUnits="userSpaceOnUse" x1="390" y1="390" x2="456" y2="332">
      <stop offset="0" stop-color="#2AB0FF"/>
      <stop offset="0.48" stop-color="#636AFF"/>
      <stop offset="1" stop-color="#C666FF"/>
    </linearGradient>
    <radialGradient id="orbHi" gradientUnits="userSpaceOnUse" cx="433" cy="341" r="31">
      <stop offset="0" stop-color="#FFFFFF" stop-opacity="0.88"/>
      <stop offset="1" stop-color="#FFFFFF" stop-opacity="0"/>
    </radialGradient>
    <clipPath id="tileClip"><rect x="${pad}" y="${pad}" width="${side}" height="${side}" rx="${rx}"/></clipPath>
  </defs>
  <rect x="${pad}" y="${pad}" width="${side}" height="${side}" rx="${rx}" fill="url(#tile)"/>
  <g clip-path="url(#tileClip)">
    <rect x="${pad}" y="${pad}" width="${side}" height="${side}" fill="url(#bloom)"/>
    <g transform="translate(256 260) scale(${scale}) translate(-419 -324)">
      <circle cx="419" cy="360" r="66" fill="none" stroke="#FFFFFF" stroke-width="43"/>
      <path d="M464 360 V236 Q464 230 469 227 L507 201 V360 Z" fill="#FFFFFF"/>
      <circle cx="419" cy="360" r="46" fill="#12227A"/>
      <circle cx="423" cy="362" r="34" fill="url(#orb)"/>
      <circle cx="423" cy="362" r="34" fill="url(#orbHi)"/>
    </g>
  </g>
</svg>`;
}

const appSizes = [16, 20, 24, 32, 40, 48, 64, 128, 256];
const icoEntries = [];
for (const px of appSizes) {
  const svg = px <= 40 ? appSvgSmall(false) : appSvgLarge();
  const png = new Resvg(svg, { fitTo: { mode: "width", value: px } }).render().asPng();
  fs.writeFileSync(path.join(outDir, `app-${px}.png`), png);
  icoEntries.push({ px, png });
}

for (const px of [16, 20, 24, 32, 40, 48, 64]) {
  const png = new Resvg(appSvgSmall(true), { fitTo: { mode: "width", value: px } }).render().asPng();
  fs.writeFileSync(path.join(outDir, `tray-${px}.png`), png);
}

// Assemble PNG-compressed Windows ICO with all 9 sizes.
const header = Buffer.alloc(6);
header.writeUInt16LE(0, 0);
header.writeUInt16LE(1, 2);
header.writeUInt16LE(icoEntries.length, 4);

const entries = Buffer.alloc(icoEntries.length * 16);
let offset = 6 + entries.length;
icoEntries.forEach((e, i) => {
  const o = i * 16;
  entries[o] = e.px >= 256 ? 0 : e.px;
  entries[o + 1] = e.px >= 256 ? 0 : e.px;
  entries[o + 2] = 0;
  entries[o + 3] = 0;
  entries.writeUInt16LE(1, o + 4);
  entries.writeUInt16LE(32, o + 6);
  entries.writeUInt32LE(e.png.length, o + 8);
  entries.writeUInt32LE(offset, o + 12);
  offset += e.png.length;
});
const ico = Buffer.concat([header, entries, ...icoEntries.map((e) => e.png)]);
fs.writeFileSync(path.resolve(dir, "dudan.ico"), ico);

// The Mac icon: the same two drawings on a wider canvas. Apple's own icons have an 824 px tile in the middle of 1024 px,
// and macOS draws an .icns as it is, so the empty border has to be in the file. Below 48 px the small drawing stays legible.
const macSvg = (px) => {
  const [svg, tile] = px < 48 ? [appSvgSmall(false), 492] : [appSvgLarge(), 480];
  const canvas = (tile * 1024) / 824;
  return svg.replace('viewBox="0 0 512 512"', `viewBox="${256 - canvas / 2} ${256 - canvas / 2} ${canvas} ${canvas}"`);
};

// 16 and 32 px go in as Apple's tools write them: the planes A, R, G and B, each run-length encoded. A byte below 128 is
// followed by that many plus one plain bytes; from 128 the next byte repeats that many minus 125 times.
function icnsArgb({ pixels, width, height }) {
  const out = [...Buffer.from("ARGB")];
  for (const channel of [3, 0, 1, 2]) {
    const plane = Array.from({ length: width * height }, (_, i) => {
      const alpha = pixels[i * 4 + 3];
      // resvg's raw colors are premultiplied, the file's are not.
      return channel === 3 || alpha === 0 ? pixels[i * 4 + channel] : Math.round((pixels[i * 4 + channel] * 255) / alpha);
    });
    const run = (i) => {
      let n = 1;
      while (n < 130 && plane[i + n] === plane[i]) n++;
      return n;
    };
    for (let i = 0; i < plane.length; ) {
      if (run(i) >= 3) {
        out.push(run(i) + 125, plane[i]);
        i += run(i);
      } else {
        const start = i;
        while (i < plane.length && i - start < 128 && run(i) < 3) i++;
        out.push(i - start - 1, ...plane.slice(start, i));
      }
    }
  }
  return Buffer.from(out);
}

// Assemble the .icns: 16, 32, 128, 256 and 512 pt, each at single and double size. The first two types hold ARGB, the rest PNG.
const icnsTypes = [["ic04", 16], ["ic11", 32], ["ic05", 32], ["ic12", 64], ["ic07", 128], ["ic13", 256], ["ic08", 256], ["ic14", 512], ["ic09", 512], ["ic10", 1024]];
const chunk = (type, data) => {
  const head = Buffer.alloc(8, type, "latin1");
  head.writeUInt32BE(data.length + 8, 4);
  return Buffer.concat([head, data]);
};
const icns = chunk("icns", Buffer.concat(icnsTypes.map(([type, px]) => {
  const image = new Resvg(macSvg(px), { fitTo: { mode: "width", value: px } }).render();
  return chunk(type, type === "ic04" || type === "ic05" ? icnsArgb(image) : image.asPng());
})));
fs.writeFileSync(path.resolve(dir, "dudan.icns"), icns);

// The Mac menu bar icon: black on transparent, which macOS recolors for a light or dark bar, at 18 pt in single and double size.
// The same silhouette and margins as Android's notification icon in tools/brand-assets/generate.mjs.
const menuBarSvg = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="279 184 280 280" width="280" height="280">
  <path fill-rule="evenodd" d="M333,360 a86,86 0,1 0,172,0 a86,86 0,1 0,-172,0 Z M373,360 a46,46 0,1 0,92,0 a46,46 0,1 0,-92,0 Z"/>
  <path d="M466,360 V236 Q466,230 471,227 L506,203 V360 Z"/>
  <path d="M393,362 a31,31 0,1 0,62,0 a31,31 0,1 0,-62,0 Z"/>
</svg>`;
for (const px of [18, 36]) {
  const png = new Resvg(menuBarSvg, { fitTo: { mode: "width", value: px } }).render().asPng();
  fs.writeFileSync(path.join(outDir, `tray-mac-${px}.png`), png);
}

// Generate visual verification contact sheet on both dark and light Windows 11 taskbar surfaces.
const b64 = (name) => fs.readFileSync(path.join(outDir, name)).toString("base64");
const sheetSvg = `<svg xmlns="http://www.w3.org/2000/svg" width="680" height="320" viewBox="0 0 680 320">
  <rect x="0" y="0" width="680" height="160" fill="#1E1E1E"/>
  <rect x="0" y="160" width="680" height="160" fill="#F3F3F3"/>
  ${[0, 160].map((yOff) => `
    <image href="data:image/png;base64,${b64("app-256.png")}" x="20" y="${yOff + 24}" width="112" height="112"/>
    <image href="data:image/png;base64,${b64("app-64.png")}" x="156" y="${yOff + 48}" width="64" height="64"/>
    <image href="data:image/png;base64,${b64("app-48.png")}" x="244" y="${yOff + 56}" width="48" height="48"/>
    <image href="data:image/png;base64,${b64("app-32.png")}" x="316" y="${yOff + 64}" width="32" height="32"/>
    <image href="data:image/png;base64,${b64("app-24.png")}" x="372" y="${yOff + 68}" width="24" height="24"/>
    <image href="data:image/png;base64,${b64("app-16.png")}" x="420" y="${yOff + 72}" width="16" height="16"/>
    <rect x="470" y="${yOff + 44}" width="184" height="72" rx="10" fill="${yOff === 0 ? "#2B2B2B" : "#E4E4E4"}"/>
    <image href="data:image/png;base64,${b64("tray-32.png")}" x="492" y="${yOff + 64}" width="32" height="32"/>
    <image href="data:image/png;base64,${b64("tray-24.png")}" x="548" y="${yOff + 68}" width="24" height="24"/>
    <image href="data:image/png;base64,${b64("tray-16.png")}" x="596" y="${yOff + 72}" width="16" height="16"/>
  `).join("")}
</svg>`;
const shotsDir = path.resolve(desktopDir, "build/ui-shots");
fs.mkdirSync(shotsDir, { recursive: true });
fs.writeFileSync(path.join(shotsDir, "icon-preview.png"), new Resvg(sheetSvg, { fitTo: { mode: "width", value: 1360 } }).render().asPng());
console.log(`Generated ${appSizes.length} app PNGs, 7 tray PNGs, dudan.ico (${ico.length} bytes), dudan.icns (${icns.length} bytes), 2 Mac menu bar PNGs, and icon-preview.png`);
