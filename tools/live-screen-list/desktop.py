"""Run a command on a separate Windows desktop that is never shown, and drive Chrome there.

Nothing appears on screen, no window takes focus and the real mouse and keyboard are never used.
"""
import ctypes
import json
import os
import subprocess
import sys
import time
import urllib.request
from ctypes import wintypes as w
from pathlib import Path

NAME = "DudanScreenList"
CHROME = Path(os.environ.get("CHROME", r"C:\Program Files\Google\Chrome\Application\chrome.exe"))
INSIDE = "DUDAN_HIDDEN_DESKTOP"


class StartupInfo(ctypes.Structure):
    _fields_ = [("cb", w.DWORD), ("reserved", w.LPWSTR), ("desktop", w.LPWSTR), ("title", w.LPWSTR)] + \
               [(f"n{i}", w.DWORD) for i in range(8)] + \
               [("show", w.WORD), ("cb2", w.WORD), ("reserved2", ctypes.c_void_p)] + [(n, w.HANDLE) for n in ("i", "o", "e")]


class ProcessInfo(ctypes.Structure):
    _fields_ = [("process", w.HANDLE), ("thread", w.HANDLE), ("pid", w.DWORD), ("tid", w.DWORD)]


class JobLimits(ctypes.Structure):
    _fields_ = [("times", ctypes.c_int64 * 2), ("flags", w.DWORD), ("sets", ctypes.c_size_t * 2), ("active", w.DWORD),
                ("affinity", ctypes.c_size_t), ("classes", w.DWORD * 2), ("io", ctypes.c_uint64 * 6), ("memory", ctypes.c_size_t * 4)]


def run_hidden(arguments, log, timeout):
    """Start `arguments` on the hidden desktop. Everything it starts ends with it, also after a timeout."""
    user, kernel = ctypes.WinDLL("user32", use_last_error=True), ctypes.WinDLL("kernel32", use_last_error=True)
    user.CreateDesktopW.restype = kernel.CreateJobObjectW.restype = w.HANDLE
    user.CreateDesktopW.argtypes = [w.LPCWSTR, w.LPCWSTR, ctypes.c_void_p, w.DWORD, w.DWORD, ctypes.c_void_p]
    if not user.CreateDesktopW(NAME, None, None, 0, 0x10000000, None):
        raise ctypes.WinError(ctypes.get_last_error())
    job, limits = w.HANDLE(kernel.CreateJobObjectW(None, None)), JobLimits(flags=0x2000)  # end the children with the job
    if not kernel.SetInformationJobObject(job, 9, ctypes.byref(limits), ctypes.sizeof(limits)):
        raise ctypes.WinError(ctypes.get_last_error())
    start, made = StartupInfo(desktop="winsta0\\" + NAME), ProcessInfo()
    start.cb = ctypes.sizeof(start)
    os.environ[INSIDE] = str(log)
    line = ctypes.create_unicode_buffer(subprocess.list2cmdline(arguments))
    if not kernel.CreateProcessW(None, line, None, None, False, 0x08000004, None, None, ctypes.byref(start), ctypes.byref(made)):
        raise ctypes.WinError(ctypes.get_last_error())
    process = w.HANDLE(made.process)
    if not kernel.AssignProcessToJobObject(job, process):
        kernel.TerminateProcess(process, 1)
        raise ctypes.WinError(ctypes.get_last_error())
    kernel.ResumeThread(w.HANDLE(made.thread))
    late, code = kernel.WaitForSingleObject(process, int(timeout * 1000)), w.DWORD(1)
    kernel.GetExitCodeProcess(process, ctypes.byref(code))
    kernel.TerminateJobObject(job, 1)
    print(Path(log).read_text(encoding="utf-8"), end="")
    if late:
        raise SystemExit(f"Stopped after {timeout} seconds")
    return code.value


def hidden(folder, timeout):
    """Restart the current script on the hidden desktop, unless it already runs there."""
    if log := os.environ.get(INSIDE):
        sys.stdout = sys.stderr = open(log, "a", encoding="utf-8", buffering=1)
        return
    log = Path(folder) / "run.log"
    log.write_text("", encoding="utf-8")
    raise SystemExit(run_hidden([sys.executable, *sys.argv], log, timeout))


class Page:
    """One Chrome window with a throwaway profile, driven through its debugging port."""

    def __init__(self, profile, size, dark=False):
        import websocket
        self.width, self.height = size
        chosen = Path(profile) / "DevToolsActivePort"
        chosen.unlink(missing_ok=True)
        subprocess.Popen([str(CHROME), f"--user-data-dir={profile}", "--remote-debugging-port=0",
                          "--no-first-run", "--no-default-browser-check", "--disable-extensions", "--disable-sync",
                          "--force-renderer-accessibility", "--force-device-scale-factor=1",
                          "--disable-features=CalculateNativeWinOcclusion,Translate", "--disable-backgrounding-occluded-windows",
                          "--disable-renderer-backgrounding", "--disable-background-timer-throttling", "--window-position=0,0",
                          f"--window-size={self.width + 16},{self.height + 39}", "--app=about:blank"])
        for _ in range(100):
            try:
                port = int(chosen.read_text().split()[0])
                tabs = json.load(urllib.request.urlopen(f"http://127.0.0.1:{port}/json", timeout=1))
                target = next(t for t in tabs if t["type"] == "page")
                break
            except (OSError, StopIteration, IndexError):
                time.sleep(0.1)
        else:
            raise RuntimeError("Chrome did not start")
        self._socket, self._id = websocket.create_connection(target["webSocketDebuggerUrl"], timeout=20, suppress_origin=True), 0
        self.send("Page.enable")
        self.theme(dark)

    def send(self, method, **params):
        self._id += 1
        self._socket.send(json.dumps(dict(id=self._id, method=method, params=params)))
        while (reply := json.loads(self._socket.recv())).get("id") != self._id:
            pass
        if "error" in reply:
            raise RuntimeError(f"{method}: {reply['error']}")
        return reply["result"]

    def theme(self, dark):
        self.send("Emulation.setEmulatedMedia", features=[dict(name="prefers-color-scheme", value="dark" if dark else "light")])

    def js(self, source):
        reply = self.send("Runtime.evaluate", expression=source, returnByValue=True, awaitPromise=True)
        if "exceptionDetails" in reply:
            raise RuntimeError(reply["exceptionDetails"]["exception"].get("description", "page error"))
        return reply["result"].get("value")

    def open(self, url, settle=0.4, limit=8):
        self.send("Page.navigate", url=url)
        end = time.time() + limit
        while time.time() < end and self.js("location.href=='about:blank'||document.readyState!='complete'"):
            time.sleep(0.1)
        time.sleep(settle)

    def click(self, x, y):
        for kind in ("mousePressed", "mouseReleased"):
            self.send("Input.dispatchMouseEvent", type=kind, x=x, y=y, button="left", clickCount=1)

    def window(self):
        """The page area of this window, ready to capture."""
        from eyes import Window, user32
        outer_w, inner_w, outer_h, inner_h = self.js("[outerWidth,innerWidth,outerHeight,innerHeight]")
        found = []

        @ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)
        def visit(handle, _):
            name, r = ctypes.create_unicode_buffer(64), w.RECT()
            user32.GetClassNameW(w.HWND(handle), name, 64)
            user32.GetWindowRect(w.HWND(handle), ctypes.byref(r))
            if user32.IsWindowVisible(w.HWND(handle)) and name.value == "Chrome_WidgetWin_1" and r.right - r.left == outer_w:
                found.append(handle)
            return True

        user32.EnumWindows(visit, 0)  # Only lists windows on this hidden desktop.
        if len(found) != 1:
            raise RuntimeError(f"Expected one browser window, found {len(found)}")
        side = (outer_w - inner_w) // 2
        return Window(found[0], (side, outer_h - inner_h - side), (inner_w, inner_h))
