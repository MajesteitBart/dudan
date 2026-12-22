"""The three sources on Windows: a box detector, Windows text recognition and accessibility labels."""
import sys

sys.coinit_flags = 0  # Labels are read on a worker thread, so COM must not be tied to one thread.

import asyncio
import ctypes
from _ctypes import COMError
import math
from ctypes import wintypes as w
from dataclasses import replace

import numpy as np
import onnxruntime as ort
from PIL import Image

from match import Box, Control, Pick, Word, centre, holds, join, overlap

user32, gdi32 = ctypes.windll.user32, ctypes.windll.gdi32
for call in (user32.GetWindowDC, gdi32.CreateCompatibleDC, gdi32.CreateDIBSection, gdi32.SelectObject):
    call.restype = ctypes.c_void_p
ort.set_default_logger_severity(3)

CONTROL_KINDS = {50000: "Button", 50002: "CheckBox", 50003: "ComboBox", 50004: "Edit", 50005: "Hyperlink",
                 50007: "ListItem", 50011: "MenuItem", 50013: "RadioButton", 50015: "Slider", 50016: "Spinner",
                 50019: "TabItem", 50024: "TreeItem", 50029: "DataItem", 50031: "SplitButton"}


class BitmapInfo(ctypes.Structure):
    _fields_ = [("size", w.DWORD), ("width", w.LONG), ("height", w.LONG), ("planes", w.WORD), ("bits", w.WORD),
                ("compression", w.DWORD), ("image", w.DWORD), ("x", w.LONG), ("y", w.LONG), ("used", w.DWORD),
                ("important", w.DWORD)]


class Window:
    """Captures one window without bringing it to the front. `inset` is where the page starts inside it."""

    def __init__(self, hwnd, inset, size):
        self.hwnd, self.inset, self.size = hwnd, inset, size
        r = w.RECT()
        user32.GetWindowRect(w.HWND(hwnd), ctypes.byref(r))
        self.origin = r.left + inset[0], r.top + inset[1]
        width, height = r.right - r.left, r.bottom - r.top
        self._dc = gdi32.CreateCompatibleDC(ctypes.c_void_p(user32.GetWindowDC(w.HWND(hwnd))))
        bits, info = ctypes.c_void_p(), BitmapInfo(40, width, -height, 1, 32)
        self._bitmap = gdi32.CreateDIBSection(ctypes.c_void_p(self._dc), ctypes.byref(info), 0, ctypes.byref(bits), None, 0)
        gdi32.SelectObject(ctypes.c_void_p(self._dc), ctypes.c_void_p(self._bitmap))
        self._pixels = np.ctypeslib.as_array(ctypes.cast(bits, ctypes.POINTER(ctypes.c_ubyte)), (height, width, 4))

    def grab(self):
        if not user32.PrintWindow(w.HWND(self.hwnd), ctypes.c_void_p(self._dc), 2):
            raise RuntimeError("The window could not be captured")
        (x, y), (width, height) = self.inset, self.size
        return self._pixels[y:y + height, x:x + width, 2::-1].copy()


class Detector:
    def __init__(self, path, confidence):
        options = ort.SessionOptions()
        options.enable_mem_pattern = False
        self.confidence = confidence
        self.net = ort.InferenceSession(str(path), options, providers=["DmlExecutionProvider", "CPUExecutionProvider"])
        self.input = self.net.get_inputs()[0]
        shape = self.input.shape
        self.height, self.width = shape[2:] if isinstance(shape[2], int) else (800, 1280)
        self.transformer = len(self.net.get_outputs()) == 2
        names = self.net.get_modelmeta().custom_metadata_map.get("names")
        self.kinds = __import__("ast").literal_eval(names) if names else {}

    def __call__(self, image):
        found = self._transformer(image) if self.transformer else self._grid(image)
        kept = []
        for b in sorted(found, key=lambda b: -b.score):
            if len(kept) < 300 and all(overlap(b.box, k.box) < 0.5 for k in kept):
                kept.append(b)
        return kept

    def _transformer(self, image):
        small = np.asarray(Image.fromarray(image).resize((self.width, self.height), Image.BILINEAR), np.float32) / 255
        small = (small - (0.485, 0.456, 0.406)) / (0.229, 0.224, 0.225)
        boxes, scores = self.net.run(None, {self.input.name: small.transpose(2, 0, 1)[None].astype(np.float32)})
        scores = 1 / (1 + np.exp(-scores[0].max(1)))
        height, width = image.shape[:2]
        return [Box(((x - a / 2) * width, (y - b / 2) * height, (x + a / 2) * width, (y + b / 2) * height), float(s))
                for (x, y, a, b), s in zip(boxes[0].tolist(), scores) if s >= self.confidence]

    def _grid(self, image):
        height, width = image.shape[:2]
        scale = min(self.width / width, self.height / height, 1)
        if scale < 1:
            image = np.asarray(Image.fromarray(image).resize((round(width * scale), round(height * scale)), Image.BILINEAR))
        sheet = np.full((self.height, self.width, 3), 114, np.uint8)
        sheet[:image.shape[0], :image.shape[1]] = image
        rows = self.net.run(None, {self.input.name: sheet.transpose(2, 0, 1)[None].astype(np.float32) / 255})[0][0].T
        best = rows[:, 4:].max(1)
        rows, best = rows[best >= self.confidence], best[best >= self.confidence]
        return [Box(((r[0] - r[2] / 2) / scale, (r[1] - r[3] / 2) / scale, (r[0] + r[2] / 2) / scale, (r[1] + r[3] / 2) / scale),
                    float(s), self.kinds.get(int(np.argmax(r[4:])), "")) for r, s in zip(rows.tolist(), best)]


def straighten(rect, angle, middle_x, middle_y):
    """Scattered words make Windows assume a tilted page and report turned positions. Turn them back."""
    x, y, width, height = rect
    a, b = x + width / 2 - middle_x, y + height / 2 - middle_y
    x = middle_x + a * math.cos(angle) - b * math.sin(angle)
    y = middle_y + a * math.sin(angle) + b * math.cos(angle)
    return x - width / 2, y - height / 2, x + width / 2, y + height / 2


class Reader:
    """The text recognition that ships with Windows, in the languages installed on this PC."""

    def __init__(self):
        from winrt.windows.graphics.imaging import BitmapAlphaMode, BitmapPixelFormat, SoftwareBitmap
        from winrt.windows.media.ocr import OcrEngine
        from winrt.windows.storage.streams import DataWriter
        self._bitmap = lambda width, height: SoftwareBitmap(BitmapPixelFormat.BGRA8, width, height, BitmapAlphaMode.IGNORE)
        self._writer, self.engine = DataWriter, OcrEngine.try_create_from_user_profile_languages()
        self.language = self.engine.recognizer_language.language_tag

    def __call__(self, image, at=(0, 0), enlarge=1.0):
        """`enlarge` makes small print readable, at the cost of time."""
        if enlarge != 1:
            height, width = image.shape[:2]
            image = np.asarray(Image.fromarray(image).resize((round(width * enlarge), round(height * enlarge)), Image.BICUBIC))
        return asyncio.run(self._read(image, at, enlarge))

    def one(self, image, box):
        """Read a single small control. It needs a margin in its own colour, or Windows finds nothing."""
        left, top, right, bottom = (max(0, int(v)) for v in box)
        part = image[top:bottom, left:right]
        if min(part.shape[:2]) < 8:
            return []
        edge, (height, width) = 40, part.shape[:2]
        sheet = np.empty((height + 2 * edge, width + 2 * edge, 3), np.uint8)
        sheet[:] = np.median(part[2:-2, 2:-2].reshape(-1, 3), axis=0)
        sheet[edge + 2:edge + height - 2, edge + 2:edge + width - 2] = part[2:-2, 2:-2]
        return self(sheet, (left - edge, top - edge))

    def missed(self, image, boxes, words, most=12):
        """Read again inside boxes where the first pass found no text."""
        empty = [b for b in boxes if b.box[2] - b.box[0] >= 28 and not any(holds(b.box, centre(x.box)) for x in words)][:most]
        extra = []
        for n, b in enumerate(empty):
            extra += [Word(x.text, x.box, -1 - n) for x in self.one(image, b.box)]
        return extra

    def confirm(self, image, pick):
        """Read a control again when only its label was used, because labels can lag behind the screen."""
        if pick.item and "text" not in pick.item.sources:
            item = replace(pick.item, text=join(self.one(image, pick.item.box)))
            if item.disagrees:
                return Pick(None, "disagree")
        return pick

    async def _read(self, image, at, scale):
        height, width = image.shape[:2]
        pixels = np.full((height, width, 4), 255, np.uint8)
        pixels[:, :, :3] = image[:, :, ::-1]
        writer, bitmap = self._writer(), self._bitmap(width, height)
        writer.write_bytes(pixels.tobytes())
        bitmap.copy_from_buffer(writer.detach_buffer())
        result, words = await self.engine.recognize_async(bitmap), []
        angle = math.radians(result.text_angle or 0)
        for line, row in enumerate(result.lines):
            for word in row.words:
                r = word.bounding_rect
                box = straighten((r.x, r.y, r.width, r.height), angle, width / 2, height / 2)
                words.append(Word(word.text, tuple(v / scale + at[i % 2] for i, v in enumerate(box)), line))
        return words


class Labels:
    """Accessibility labels, read in one request. Create and use it on the same thread."""

    def __init__(self):
        import comtypes.client
        comtypes.client.GetModule("UIAutomationCore.dll")
        from comtypes.gen import UIAutomationClient as api
        self.api = comtypes.client.CreateObject("{e22ad333-b25f-460c-83d0-0581107395c9}", interface=api.IUIAutomation)
        self.cache = self.api.CreateCacheRequest()
        for prop in (30005, 30003, 30001, 30022):  # name, control type, rectangle, off screen
            self.cache.AddProperty(prop)
        self.visible = self.api.CreatePropertyCondition(30022, False)

    def __call__(self, window):
        try:
            found = self.api.ElementFromHandle(window.hwnd).FindAllBuildCache(4, self.visible, self.cache)
        except COMError:  # The app was busy changing. The next look tries again.
            return []
        (left, top), (width, height), controls = window.origin, window.size, []
        for i in range(found.Length):
            e = found.GetElement(i)
            kind, r = CONTROL_KINDS.get(e.CachedControlType), e.CachedBoundingRectangle
            box = r.left - left, r.top - top, r.right - left, r.bottom - top
            if kind and box[2] > max(box[0], 0) and box[3] > max(box[1], 0) and box[0] < width and box[1] < height:
                controls.append(Control(e.CachedName or "", kind, box))
        return controls
