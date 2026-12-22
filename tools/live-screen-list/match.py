"""Join boxes, text and accessibility labels into one list, and find the one thing a request means.

Pure logic with no Windows calls. All rectangles are (left, top, right, bottom) in the same pixels.
When nothing fits, two different places fit equally well, or the visible text contradicts the label,
`find` refuses instead of guessing.
"""
import re
import unicodedata
from dataclasses import dataclass, field, replace


# Controls whose visible text is their name, so text and label have to tell the same story.
NAMED_BY_TEXT = {"Button", "Hyperlink", "MenuItem", "TabItem", "CheckBox", "RadioButton", "SplitButton", "TreeItem"}


@dataclass
class Word:
    text: str
    box: tuple
    line: int = 0


@dataclass
class Box:
    box: tuple
    score: float = 1.0
    kind: str = ""


@dataclass
class Control:
    name: str
    kind: str
    box: tuple


@dataclass
class Item:
    box: tuple
    text: str = ""
    label: str = ""
    kind: str = ""
    sources: set = field(default_factory=set)
    words: list = field(default_factory=list)

    @property
    def centre(self):
        return centre(self.box)

    @property
    def point(self):
        """Where to click: on the text nearest the middle, because the middle of a wrapped link can be empty."""
        if self.words:
            return min((centre(w.box) for w in self.words), key=lambda p: abs(p[0] - self.centre[0]) + abs(p[1] - self.centre[1]))
        return self.centre

    @property
    def disagrees(self):
        """Visible text and accessibility label both exist and neither contains the other."""
        a, b = blur(plain(self.text)), blur(plain(self.label))
        # A field shows its contents, not its name. Icons are often read as a stray letter or two.
        if self.kind not in NAMED_BY_TEXT or len(a) < 3 or not b or a in b or b in a:
            return False
        return edits(a, b, len(b) // 4) > len(b) // 4 or a[-3:] != b[-3:]


@dataclass
class Pick:
    item: Item | None
    reason: str  # exact, near, most, phrase, or a refusal: missing, ambiguous, disagree


def centre(b):
    return (b[0] + b[2]) / 2, (b[1] + b[3]) / 2


def holds(b, point):
    return b[0] <= point[0] <= b[2] and b[1] <= point[1] <= b[3]


def area(b):
    return max(0, b[2] - b[0]) * max(0, b[3] - b[1])


def overlap(a, b):
    shared = area((max(a[0], b[0]), max(a[1], b[1]), min(a[2], b[2]), min(a[3], b[3])))
    return shared / (area(a) + area(b) - shared) if shared else 0.0


def union(boxes):
    return (min(b[0] for b in boxes), min(b[1] for b in boxes), max(b[2] for b in boxes), max(b[3] for b in boxes))


def plain(text):
    folded = unicodedata.normalize("NFKD", text).casefold()
    return "".join(c for c in folded if c.isalnum())


def blur(text):
    """Letters that text recognition mixes up become the same letter."""
    for pair in (("rn", "m"), ("vv", "w"), ("l", "i"), ("q", "g"), ("1", "i"), ("0", "o")):
        text = text.replace(*pair)
    return text


def edits(a, b, limit):
    if abs(len(a) - len(b)) > limit:
        return limit + 1
    row = list(range(len(b) + 1))
    for i, x in enumerate(a, 1):
        last, row[0] = row[0], i
        for j, y in enumerate(b, 1):
            last, row[j] = row[j], min(row[j] + 1, row[j - 1] + 1, last + (x != y))
    return row[-1]


def fit(name, wanted):
    """3 exact, 2 a small reading mistake, 1 nearly the whole name, 0 no match."""
    a, b = plain(name), plain(wanted)
    if not a or not b or len(b) < 2:  # One letter is too easily a misread icon to bend the rules for.
        return 3 if name.strip() and name.strip() == wanted.strip() else 0
    if a == b:
        return 3
    # Order 1042 and order 1043 are different things, however alike they look.
    if re.findall(r"\d+", a) != re.findall(r"\d+", b):
        return 0
    a, b = blur(a), blur(b)
    # A different beginning or ending is a different word: goedkeuren and goedkeuring, project and projects.
    if a == b or len(b) >= 8 and a[:1] == b[:1] and a[-3:] == b[-3:] and edits(a, b, 1) <= 1:
        return 2
    # Whole words only: "A Assigned to me" is fine for "Assigned to me", "Projects" is not "Project".
    names, goal = ([plain(t) for t in s.split() if plain(t)] for s in (name, wanted))
    whole = any(names[i:i + len(goal)] == goal for i in range(len(names)))
    return 1 if whole and len(b) / len(a) >= 0.8 else 0


def text_lines(words):
    """Neighbouring words on one line, split at column-sized gaps."""
    runs = []
    for word in sorted(words, key=lambda w: (w.line, w.box[0])):
        last = runs[-1][-1] if runs else None
        height = word.box[3] - word.box[1]
        if last and last.line == word.line and word.box[0] - last.box[2] < 1.5 * max(height, 8):
            runs[-1].append(word)
        else:
            runs.append([word])
    return runs


def join(words):
    return " ".join(w.text for w in words)


def fuse(boxes, words, controls):
    items, taken = [], set()
    for b in sorted(boxes, key=lambda b: -b.score):
        if any(overlap(b.box, i.box) > 0.6 for i in items):
            continue
        inside = [w for w in words if holds(b.box, centre(w.box))]
        taken.update(id(w) for w in inside)
        inside.sort(key=lambda w: (w.line, w.box[0]))
        items.append(Item(b.box, join(inside), kind=b.kind, sources={"box"} | ({"text"} if inside else set()), words=inside))
    for run in text_lines([w for w in words if id(w) not in taken]):
        items.append(Item(union([w.box for w in run]), join(run), kind="Text", sources={"text"}, words=run))
    boxed = [i for i in items if "box" in i.sources]
    for c in controls:
        if not c.name.strip():
            continue
        near = [i for i in boxed if not i.label and (
            overlap(i.box, c.box) >= 0.5 or
            holds(i.box, centre(c.box)) and holds(c.box, i.centre) and area(i.box) < 4 * area(c.box) < 16 * area(i.box))]
        item = max(near, key=lambda i: overlap(i.box, c.box), default=None)
        if not item:
            item = Item(c.box)
            items.append(item)
        # Windows knows the exact edges, so take the text that is really inside them.
        inside = sorted((w for w in words if holds(c.box, centre(w.box))), key=lambda w: (w.line, w.box[0]))
        item.box, item.label, item.kind, item.words, item.text = c.box, c.name, c.kind, inside, join(inside)
        item.sources = item.sources - {"text"} | {"label"} | ({"text"} if inside else set())
    return items


def same_place(a, b):
    return holds(a.box, b.centre) or holds(b.box, a.centre)


def find(items, wanted, words=()):
    ranked = []
    for i in items:
        level = max(fit(i.text, wanted), fit(i.label, wanted))
        if level:
            # A real control wins over a caption with the same words beside it.
            ranked.append(((level, "label" in i.sources or "box" in i.sources and i.kind != "Text"), i))
    if ranked:
        top = max(rank for rank, _ in ranked)
        best = [i for rank, i in ranked if rank == top]
        if any(not same_place(best[0], i) for i in best[1:]):
            return Pick(None, "ambiguous")
        item = min(best, key=lambda i: area(i.box))
        if item.disagrees:
            return Pick(None, "disagree")
        if fit(item.text, wanted) < top[0] or fit(join(item.words), wanted) < top[0]:
            # The label matched, so other text in the box may belong to something else inside it.
            item = replace(item, words=next(iter(runs_of(item.words, wanted)), []))
        return Pick(item, {3: "exact", 2: "near", 1: "most"}[top[0]])
    buttons = [i.box for i in items if i.sources & {"box", "label"} and i.kind != "Text"]
    runs = phrase([w for w in words if not any(holds(b, centre(w.box)) for b in buttons)], wanted)
    if len(runs) == 1:
        return Pick(Item(union([w.box for w in runs[0]]), join(runs[0]), kind="Text", sources={"text"}, words=runs[0]), "phrase")
    return Pick(None, "ambiguous" if runs else "missing")


def phrase(words, wanted):
    """Places where the request appears word for word inside a sentence, such as a link.

    Short lines don't count: "Save and close" is a different button, not a place to click "Save".
    """
    if len(plain(wanted)) < 4:
        return []
    return [run for line in text_lines(words) if len(line) >= 5 for run in runs_of(line, wanted)]


def runs_of(words, wanted):
    """Neighbouring words that together spell the request, also when it continues on the next line."""
    goal, found = plain(wanted), []
    for start in range(len(words)):
        built = ""
        for end in range(start, len(words)):
            built += plain(words[end].text)
            if built and built == goal:
                found.append(words[start:end + 1])
            if not goal.startswith(built) or built == goal:
                break
    return found
