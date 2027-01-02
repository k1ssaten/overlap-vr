"""Print what a program shows in its own console window, as JSON lines, whenever it changes. Argument: process id.

Words on the standard input: "enter" presses that key in the window, "close" closes the window."""

import ctypes as c
from ctypes import wintypes as w
import json
import sys
from threading import Thread
import time

kernel = c.WinDLL("kernel32", use_last_error=True)
user = c.WinDLL("user32", use_last_error=True)


class Cell(c.Structure):
    _fields_ = [("char", c.c_wchar), ("attributes", w.WORD)]


class Info(c.Structure):
    _fields_ = [("size", w._COORD), ("cursor", w._COORD), ("attributes", w.WORD),
                ("window", w.SMALL_RECT), ("most", w._COORD)]


class Key(c.Structure):
    _fields_ = [("type", w.WORD), ("down", w.BOOL), ("repeat", w.WORD), ("key", w.WORD),
                ("scan", w.WORD), ("char", c.c_wchar), ("control", w.DWORD)]


kernel.CreateFileW.restype = w.HANDLE
kernel.CreateFileW.argtypes = [w.LPCWSTR, w.DWORD, w.DWORD, c.c_void_p, w.DWORD, w.DWORD, w.HANDLE]
kernel.GetConsoleScreenBufferInfo.argtypes = [w.HANDLE, c.POINTER(Info)]
kernel.ReadConsoleOutputW.argtypes = [w.HANDLE, c.c_void_p, w._COORD, w._COORD, c.POINTER(w.SMALL_RECT)]
kernel.WriteConsoleInputW.argtypes = [w.HANDLE, c.c_void_p, w.DWORD, c.POINTER(w.DWORD)]
kernel.GetConsoleWindow.restype = w.HWND
user.FindWindowW.restype = w.HWND
user.FindWindowW.argtypes = [w.LPCWSTR, w.LPCWSTR]
user.PostMessageW.argtypes = [w.HWND, w.UINT, w.WPARAM, w.LPARAM]


def need(ok):
    if not ok or ok == w.HANDLE(-1).value:
        raise c.WinError(c.get_last_error())
    return ok


def console(name):
    return need(kernel.CreateFileW(name, 0xC0000000, 3, None, 3, 0, None))


def screen(handle):
    info = Info()
    need(kernel.GetConsoleScreenBufferInfo(handle, c.byref(info)))
    r = info.window
    wide, high = r.Right - r.Left + 1, r.Bottom - r.Top + 1
    cells = (Cell * (wide * high))()
    need(kernel.ReadConsoleOutputW(handle, cells, w._COORD(wide, high), w._COORD(0, 0), c.byref(r)))
    lines = []
    for y in range(high):
        row = cells[y * wide:(y + 1) * wide]
        # A Chinese character takes two cells; the second one repeats it.
        lines.append("".join(x.char for x in row if not x.attributes & 0x200).rstrip(" \0"))
    return "\n".join(lines).rstrip()


def listen(keys):
    for line in sys.stdin:
        if line.strip() == "enter":
            events = (Key * 2)(Key(1, 1, 1, 13, 28, "\r", 0), Key(1, 0, 1, 13, 28, "\r", 0))
            need(kernel.WriteConsoleInputW(keys, events, 2, c.byref(w.DWORD())))
        elif line.strip() == "close":
            # Windows Terminal shows the console in a window of its own.
            title = c.create_unicode_buffer(256)
            kernel.GetConsoleTitleW(title, len(title))
            window = user.FindWindowW("CASCADIA_HOSTING_WINDOW_CLASS", title) or kernel.GetConsoleWindow()
            need(user.PostMessageW(window, 0x10, 0, 0))


def main():
    kernel.FreeConsole()
    need(kernel.AttachConsole(int(sys.argv[1])))
    handle, keys = console("CONOUT$"), console("CONIN$")
    Thread(target=listen, args=(keys,), daemon=True).start()
    last = None
    while True:
        text = screen(handle)
        # The program clears the screen and writes it again: wait until it stands still.
        time.sleep(.03)
        if text != last and text == screen(handle):
            last = text
            print(json.dumps(text), flush=True)


if __name__ == "__main__":
    main()
