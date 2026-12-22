// Every visible control on the page: its spoken name, whether that name is readable, and where it is.
(() => {
  if (window.__truth) return window.__truth();
  const controls = 'a[href],button,input:not([type=hidden]),select,textarea,summary,[role=button],[role=link],[role=tab],[role=checkbox],[role=menuitem],[role=switch],[role=radio]';
  const tidy = s => (s || '').replace(/\s+/g, ' ').trim();
  // Sites hide extra text for screen readers in one-pixel boxes. Nobody would ask for a name they can't see.
  const readable = e => {
    const parts = [], walk = document.createTreeWalker(e, NodeFilter.SHOW_TEXT);
    while (walk.nextNode()) {
      let hidden = false;
      for (let p = walk.currentNode.parentElement; p && !hidden; p = p === e ? null : p.parentElement) {
        const r = p.getBoundingClientRect(), s = getComputedStyle(p);
        hidden = s.display !== 'contents' && (r.width <= 1 || r.height <= 1) || s.visibility === 'hidden' || s.opacity === '0';
      }
      if (!hidden) parts.push(walk.currentNode.textContent);
    }
    return tidy(parts.join(' '));
  };
  const spelled = s => (s.match(/[\p{L}\p{N}]/gu) || []).length > 1;
  const out = [];
  for (const e of document.querySelectorAll(controls)) {
    const rects = [...e.getClientRects()].filter(r => r.width >= 6 && r.height >= 6).map(r => [r.left, r.top, r.right, r.bottom])
      .filter(r => {
        const x = (r[0] + r[2]) / 2, y = (r[1] + r[3]) / 2;
        const top = x >= 0 && y >= 0 && x < innerWidth && y < innerHeight && document.elementFromPoint(x, y);
        return top && (e.contains(top) || top.closest('label')?.contains(e) || top.contains(e) && !top.closest(controls));
      });
    if (!rects.length) continue;
    const field = e.matches('input,textarea,select');
    const pressed = field && ['submit', 'button', 'reset'].includes(e.type);
    const labelled = tidy((e.getAttribute('aria-labelledby') || '').split(' ').map(i => document.getElementById(i)?.textContent).join(' '));
    const seen = tidy(pressed ? e.value : field ? e.placeholder || e.labels?.[0]?.innerText : readable(e));
    const spoken = tidy(e.getAttribute('aria-label')) || labelled || tidy(e.querySelector('img[alt]')?.alt) || tidy(e.title) || tidy(e.querySelector('svg title')?.textContent);
    const name = spelled(seen) ? seen : spoken;
    if (!spelled(name) || name.length > 60) continue;
    out.push({ name, seen: spelled(seen), rects, goal: e.href || e.id || `${name}@${rects[0].map(Math.round)}` });
  }
  return out;
})()
