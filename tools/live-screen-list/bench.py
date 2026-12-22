"""Can boxes, text and accessibility labels together find and click the right thing, fast enough?

python bench.py collect own|public|fresh|final  save pages with their true controls (all but own need internet)
python bench.py score [set|detector ...]  find named controls on the saved pages, without a browser
python bench.py motion <detector|text|labels|both> [seconds]  click a target that moves among lookalikes

Motion with a detector combines boxes and text. `text` and `labels` use only that one source, `both` uses
those two and holds back when they contradict each other.
"""
import json
import random
import statistics
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np

from match import Control, centre, find, fuse, holds, plain, union

HERE = Path(__file__).resolve().parent
DATA = HERE.parents[1] / "artifacts" / "screen-list"
# Confidence limits come from each author's documentation, not from these pages.
DETECTORS = {"tf-n640": 0.4, "tf-n1280": 0.4, "tf-s1280": 0.4, "uidetr": 0.35, "omni-v1": 0.05}
OWN = [("settings-nl", "settings-nl.html", True), ("orders-en", "orders-en.html", False), ("canvas", "canvas.html", False)]
PUBLIC = [
    ("github-light", "https://github.com/microsoft/vscode/issues", False),
    ("github-dark", "https://github.com/python/cpython/pulls", True),
    ("wikipedia-nl", "https://nl.wikipedia.org/wiki/Fiets", False),
    ("rijksoverheid", "https://www.rijksoverheid.nl/onderwerpen", False),
    ("nos-dark", "https://nos.nl/", True),
    ("hackernews", "https://news.ycombinator.com/", False),
    ("python-dark", "https://docs.python.org/3/library/index.html", True),
    ("mdn-dark", "https://developer.mozilla.org/en-US/docs/Web/HTML", True),
    ("excalidraw", "https://excalidraw.com/", False),
]
FRESH = [
    ("npm", "https://www.npmjs.com/package/react", False),
    ("belastingdienst", "https://www.belastingdienst.nl/wps/wcm/connect/nl/home/home", False),
    ("nu-dark", "https://www.nu.nl/", True),
    ("gitlab-dark", "https://gitlab.com/explore/projects", True),
    ("aria-patterns", "https://www.w3.org/WAI/ARIA/apg/patterns/", False),
    ("wiktionary-nl", "https://nl.wiktionary.org/wiki/WikiWoordenboek:Hoofdpagina", False),
    ("tldraw", "https://www.tldraw.com/", False),
    ("openstreetmap", "https://www.openstreetmap.org/", False),
    ("react-dark", "https://react.dev/reference/react", True),
]
FINAL = [  # Opened once, after every rule was fixed. Replace these before tuning anything again.
    ("pypi", "https://pypi.org/project/numpy/", False),
    ("photopea", "https://www.photopea.com/", False),
    ("jspaint", "https://jspaint.app/", False),
    ("knmi", "https://www.knmi.nl/nederland-nu/weer/verwachtingen", False),
    ("ns", "https://www.ns.nl/", False),
    ("svelte-dark", "https://svelte.dev/docs/svelte/overview", True),
    ("vue-dark", "https://vuejs.org/guide/introduction.html", True),
    ("postgresql", "https://www.postgresql.org/docs/current/index.html", False),
    ("wikibooks-nl", "https://nl.wikibooks.org/wiki/Hoofdpagina", False),
]
SETS = {"own": OWN, "public": PUBLIC, "fresh": FRESH, "final": FINAL}
READ_AT = 1.5
WORKER = ThreadPoolExecutor(1)  # Windows reads text on the processor while the detector uses the graphics card.
ABSENT = ["Factuur downloaden", "Export to CSV", "Vergadering plannen", "Archive conversation", "Printer toevoegen"]
TRUTH = (HERE / "pages" / "truth.js").read_text(encoding="utf-8")


def middle(values):
    return statistics.median(values) if values else float("nan")


def late(values):
    return sorted(values)[max(0, int(np.ceil(0.95 * len(values))) - 1)] if values else float("nan")


def timed(call, *args):
    start = time.perf_counter()
    result = call(*args)
    return result, 1000 * (time.perf_counter() - start)


def detector(name):
    from eyes import Detector
    return Detector(DATA / "models" / f"{name}.onnx", DETECTORS[name])


def painted(window, limit=3):
    """A capture taken after the page is drawn and has stopped changing, or the last one after `limit` seconds."""
    end, last = time.time() + limit, window.grab()
    while time.time() < end:
        time.sleep(0.15)
        now = window.grab()
        if now.std() > 2 and np.array_equal(now, last):
            break
        last = now
    if last.std() <= 2:
        raise RuntimeError("the page stayed blank")
    return last


def collect(which):
    from PIL import Image
    from desktop import Page
    from eyes import Labels
    labels, pages = Labels(), DATA / "pages"
    pages.mkdir(parents=True, exist_ok=True)
    for size in ((1280, 800), (1920, 1080)):
        page = Page(DATA / f"profile-{size[0]}", size)
        for name, address, dark in SETS[which]:
            try:
                page.theme(dark)
                page.open((HERE / "pages" / address).as_uri() if which == "own" else address)
                window, times = page.window(), []
                painted(window)
                for _ in range(3):
                    controls, ms = timed(labels, window)
                    times.append(ms)
                image, truth = window.grab(), page.js(TRUTH)
                stem = f"{name}-{size[0]}"
                Image.fromarray(image).save(pages / f"{stem}.png")
                (pages / f"{stem}.json").write_text(json.dumps(dict(
                    dark=dark, set=which, truth=truth, labels_ms=times, controls=[vars(c) for c in controls]), ensure_ascii=False), encoding="utf-8")
                print(f"{stem}: {len(truth)} true controls, {len(controls)} labels in {middle(times):.0f} ms")
            except Exception as problem:
                print(f"{name}-{size[0]}: skipped, {type(problem).__name__}: {str(problem)[:120]}")
        page.send("Browser.close")
        time.sleep(0.5)


def almost(name):
    """A different thing that looks like this one: order 1043 for order 1042, projects for project."""
    if name[-1].isdigit():
        return name[:-1] + str((int(name[-1]) + 1) % 10)
    return name[:-1] if name[-1] == "s" else name + "s"


def requests(truth, seed):
    """Named controls to ask for, names that occur twice, names that are almost there and names that are not."""
    places = {}
    for t in truth:
        places.setdefault(plain(t["name"]) or t["name"], []).append(t)
    single, double = [], []
    for same in places.values():
        targets = {t["goal"] for t in same}
        (single if len(targets) == 1 else double).append(same)
    pick = random.Random(seed)
    pick.shuffle(single)
    pick.shuffle(double)
    words = [s for s in single if s[0]["seen"]][:25]
    icons = [s for s in single if not s[0]["seen"]][:10]
    present = {plain(t["name"]) for t in truth}
    return ([("words", s) for s in words] + [("icons", s) for s in icons] + [("twice", s) for s in double[:5]] +
            [("almost", [dict(name=almost(s[0]["name"]), rects=[])]) for s in words
             if len(plain(s[0]["name"])) > 3 and plain(almost(s[0]["name"])) not in present] +
            [("absent", [dict(name=n, rects=[])]) for n in ABSENT if plain(n) not in present])


def judge(pick, same, truth):
    if not pick.item:
        return "refused"
    point = pick.item.point
    hit = [(r[2] - r[0]) * (r[3] - r[1]) for t in same for r in t["rects"] if holds(r, point)]
    other = [(r[2] - r[0]) * (r[3] - r[1]) for t in truth if t not in same for r in t["rects"] if holds(r, point)]
    if hit and (not other or min(hit) <= min(other)):
        return "right" if len({t["goal"] for t in same}) == 1 else "guessed"
    return "wrong" if other else "nothing"


def score(chosen):
    names = [n for n in chosen if n in DETECTORS] or list(DETECTORS)
    sets = [n for n in chosen if n in SETS] or list(SETS)
    from PIL import Image
    from eyes import Reader
    reader, rows, speeds, readings = Reader(), [], {}, {}
    saved = sorted((DATA / "pages").glob("*.json"))
    pages = []
    for file in saved:
        data = json.loads(file.read_text(encoding="utf-8"))
        if data["set"] not in sets:
            continue
        image = np.asarray(Image.open(file.with_suffix(".png")).convert("RGB"))
        reader(image)
        words, ms = timed(reader, image, (0, 0), READ_AT)
        readings.setdefault(image.shape[1], []).append(ms)
        pages.append((file.stem, data, image, words, [Control(c["name"], c["kind"], tuple(c["box"])) for c in data["controls"]]))
    for name in names:
        see = detector(name)
        for _ in range(6):
            see(pages[0][2])
        for stem, data, image, words, controls in pages:
            boxes, ms = timed(see, image)
            speeds.setdefault((name, image.shape[1]), []).append(ms)
            extra, ms = timed(reader.missed, image, boxes, words)
            speeds.setdefault((name + " second read", image.shape[1]), []).append(ms)
            read = words + extra
            views = {"boxes+text": (boxes, read, []), "all three": (boxes, read, controls)}
            if name == names[0]:
                views |= {"labels only": ([], [], controls), "text only": ([], words, []), "text+labels": ([], words, controls)}
            truth = data["truth"]
            covered = sum(any(holds(b.box, centre(r)) and (b.box[2] - b.box[0]) * (b.box[3] - b.box[1]) < 6 * (r[2] - r[0]) * (r[3] - r[1])
                              for b in boxes for r in t["rects"]) for t in truth)
            rows.append(dict(kind="boxes", name=name, page=stem, set=data["set"], covered=covered, total=len(truth)))
            for view, sources in views.items():
                items = fuse(*sources)
                for group, same in requests(truth, stem):
                    pick = find(items, same[0]["name"], sources[1])
                    if sources[1] and sources[2]:
                        pick = reader.confirm(image, pick)
                    rows.append(dict(kind="ask", name=name if boxes is sources[0] else "none", view=view, page=stem, set=data["set"], dark=data["dark"],
                                     group=group, wanted=same[0]["name"], result=judge(pick, same, truth), reason=pick.reason,
                                     got=(pick.item.text or pick.item.label) if pick.item else "", disagrees=bool(pick.item and pick.item.disagrees)))
    (DATA / "score.json").write_text(json.dumps(rows, ensure_ascii=False, indent=0), encoding="utf-8")
    report(rows, speeds, readings, reader.language)


def report(rows, speeds, readings, language):
    print("text recognition", language, {k: f"{middle(v):.0f} ms median, {max(v):.0f} max" for k, v in readings.items()})
    for (name, width), ms in speeds.items():
        print(f"{name} at {width}: {middle(ms):.0f} ms median, {max(ms):.0f} max")
    for which in [k for k in SETS if any(r["set"] == k for r in rows)]:
        print(f"\n{which.upper()} PAGES")
        for name in dict.fromkeys(r["name"] for r in rows if r["kind"] == "boxes"):
            some = [r for r in rows if r["kind"] == "boxes" and r["name"] == name and r["set"] == which]
            print(f"  {name}: boxes on {sum(r['covered'] for r in some)}/{sum(r['total'] for r in some)} true controls")
        asks = [r for r in rows if r["kind"] == "ask" and r["set"] == which]
        for key in dict.fromkeys((r["name"], r["view"]) for r in asks):
            line = f"  {key[0]:9} {key[1]:12}"
            for group in ("words", "icons"):
                some = [r["result"] for r in asks if (r["name"], r["view"]) == key and r["group"] == group]
                line += f" | {group} {some.count('right')}/{len(some)} right, {some.count('wrong')} wrong, {some.count('nothing')} empty, {some.count('refused')} refused"
            for group in ("twice", "almost", "absent"):
                some = [r["result"] for r in asks if (r["name"], r["view"]) == key and r["group"] == group]
                line += f" | {group} {some.count('refused')}/{len(some)} refused"
            print(line)


def changed(old, new):
    """The part of the page that differs, or None. Looks at every fourth pixel."""
    rows, columns = np.nonzero((np.abs(old[::4, ::4].astype(np.int16) - new[::4, ::4]) > 12).any(2))
    return (columns.min() * 4, rows.min() * 4, columns.max() * 4 + 4, rows.max() * 4 + 4) if len(rows) else None


def unchanged(before, after):
    """Strict on purpose: goedkeuren and goedkeuring differ in only a few pixels."""
    return before.size > 0 and (np.abs(before.astype(np.int16) - after).max(2) > 30).mean() < 0.002


def cut(image, box, margin=0, least=(0, 0)):
    height, width = image.shape[:2]
    grow_x = max(margin, (least[0] - (box[2] - box[0])) / 2)
    grow_y = max(margin, (least[1] - (box[3] - box[1])) / 2)
    left, top = int(max(0, box[0] - grow_x)), int(max(0, box[1] - grow_y))
    return image[top:int(min(height, box[3] + grow_y)), left:int(min(width, box[2] + grow_x))], (left, top)


def locate(frame, area, see, read, labels, window, target, careful, source=""):
    """Where the target is on this frame, or None. The careful look reads small print and unread buttons too."""
    if source == "labels":
        return find(fuse([], [], labels(window)), target).item
    part, at = cut(frame, area, 24, (320, 120))
    reading = WORKER.submit(read, part, at, READ_AT if careful else 1)
    boxes, controls = see(frame) if see else [], labels(window) if labels else []
    words = reading.result()
    if careful:
        words += read.missed(frame, boxes, words)
    return read.confirm(frame, find(fuse(boxes, words, controls), target, words)).item


def motion(source, seconds=20):
    from desktop import Page
    from eyes import Labels, Reader
    page = Page(DATA / "profile-motion", (1280, 800))
    page.open((HERE / "pages" / "motion.html").as_uri())
    window, read = page.window(), Reader()
    see, labels = detector(source) if source in DETECTORS else None, Labels() if source in ("labels", "both") else None
    target, frame, spent, dropped = page.js("target"), window.grab(), {"locate": [], "check": []}, 0
    everything = (0, 0, 1280, 800)
    for _ in range(5):
        locate(frame, everything, see, read, labels, window, "warm up", False, source)
    page.js("begin()")
    end = time.perf_counter() + seconds
    pending, tries, clicked = None, 0, None
    while time.perf_counter() < end:
        fresh = window.grab()
        area = changed(frame, fresh)
        frame, tries = fresh, 0 if area else tries
        pending = union([a for a in (area, pending) if a]) if area or pending else None
        if area:
            clicked = None
        elif clicked and time.perf_counter() - clicked > 0.15:
            pending, tries, clicked = everything, 0, None  # The click changed nothing, so it missed. Look again.
        if not pending:
            continue
        found, ms = timed(locate, frame, pending, see, read, labels, window, target, tries > 0, source)
        tries += 1
        spent["locate"].append(ms)
        if not found:
            pending = pending if tries < 2 else None  # One more, careful look at a screen that stays the same.
            continue
        # The page may have changed while this was working, so the very last step is to look again.
        start = time.perf_counter()
        now = window.grab()
        same = unchanged(cut(frame, found.box, 4)[0], cut(now, found.box, 4)[0])
        spent["check"].append(1000 * (time.perf_counter() - start))
        if not same:
            dropped += 1
            frame, pending, tries = now, everything, 0
            continue
        page.click(*found.point)
        pending, clicked = None, time.perf_counter()
    log = page.js("results()")
    page.send("Browser.close")
    hits = [r for r in log if r["hit"]]
    reaction = [r["hit"] - r["changed"] for r in hits]
    swapped = [r for r in log if r["swapped"]]
    result = dict(source=source, rounds=len(log), hits=len(hits), missed=len(log) - len(hits),
                  wrong=[ms for r in log for ms in r["wrong"]], empty=sum(len(r["empty"]) for r in log), dropped=dropped, swaps=len(swapped),
                  reaction=[round(r) for r in reaction])
    with open(DATA / "motion.jsonl", "a", encoding="utf-8") as out:
        out.write(json.dumps(result) + "\n")
    print(f"{source:9} {result['hits']}/{result['rounds']} hits | reaction median {middle(reaction):.0f} ms, p95 {late(reaction):.0f}, "
          f"within 150 ms {sum(r <= 150 for r in reaction)}/{len(reaction)} | wrong {len(result['wrong'])}, ms after the change {result['wrong']}, {len(swapped)} swaps | "
          f"empty {result['empty']} | held back {dropped} | locate {middle(spent['locate']):.0f} ms, check {middle(spent['check']):.0f} ms")


def main():
    command, rest = sys.argv[1], sys.argv[2:]
    DATA.mkdir(parents=True, exist_ok=True)
    if command == "score":
        return score(rest)
    from desktop import hidden
    hidden(DATA, 100)
    if command == "collect":
        collect(rest[0] if rest else "own")
    elif command == "motion":
        motion(rest[0], float(rest[1]) if len(rest) > 1 else 20)


if __name__ == "__main__":
    main()
