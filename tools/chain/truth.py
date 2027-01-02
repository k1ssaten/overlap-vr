"""Test cmd/truth on an isolated GitHub Windows runner, first without SteamVR and then with a person who does what it says.

Arguments: the program, and how many people there are for each error (0: only the start without SteamVR). After cable.ps1
it also listens: each instruction must be heard, and each look that counts must have its sound."""

import json
import math
import mmap
import os
from pathlib import Path
from queue import Empty, SimpleQueue
import random
import re
import shutil
import statistics
import struct
import subprocess
import sys
import time
import wave

try:
    import numpy as np
    import sounddevice
except ImportError:
    sounddevice = None  # cable.ps1 has not run

from game import Game
from run import ROOT, RUNTIME, TEMP, check, collect, configure, stop

HERE = Path(__file__).parent
OUT = TEMP / "truth-results"
FOLDER = TEMP / "手柄 误差"  # a folder like that of a user, with a space
START = (0., 1.5, 0.)  # the neck
STOP = "想再测一次"
HANDS = [(x, -.25, z) for z in (-.3, -.5, -.7) for x in (-.2, .2)]
# Where the devices are shown too far: right, up and back of the user at the beginning (mm), and a turn to the left (deg).
CASES = [("0", (0, 0, 0), 0), ("20 mm", (-20, 0, 0), 0), ("60 mm", (0, -45, -40), 0), ("20 mm, 1 deg", (12, 16, 0), 1)]


# Quaternions are w x y z. A move is a rotation and a shift.
def mul(a, b):
    return (a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3], a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2],
            a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1], a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0])


def rot(q, v):
    return mul(mul(q, (0, *v)), (q[0], -q[1], -q[2], -q[3]))[1:]


def add(a, b, k=1):
    return tuple(x + k * y for x, y in zip(a, b))


def turn(yaw, pitch=0):
    y, x = yaw / 2, pitch / 2
    return (math.cos(y) * math.cos(x), math.cos(y) * math.sin(x), math.sin(y) * math.cos(x), -math.sin(y) * math.sin(x))


def of(a, b):
    return mul(a[0], b[0]), add(rot(a[0], b[1]), a[1])


def inverse(m):
    q = (m[0][0], -m[0][1], -m[0][2], -m[0][3])
    return q, tuple(-x for x in rot(q, m[1]))


def at(m, p):
    return add(rot(m[0], p), m[1])


LIGHTHOUSE = turn(math.radians(116)), (.46, -2.57, -.37)  # as in player.cpp


class Person:
    """Moves the head and the tied tracker in player.cpp, with the same formulas."""

    def __init__(self, zero):
        self.zero = zero
        self.memory = mmap.mmap(-1, 104, tagname=r"Local\OverlapChainPerson")
        self.seq = 0
        self.a = self.b = (0., -.1, *START)
        self.begin, self.seconds = 0., 1.
        self.go(self.b, 1)

    def now(self):
        return time.time() - self.zero

    def goal(self, t):
        s = max(0, min(1, (t - self.begin) / self.seconds))
        s = s ** 3 * (10 - 15 * s + 6 * s * s)
        return tuple(x + (y - x) * s for x, y in zip(self.a, self.b))

    def go(self, goal, seconds):
        t = self.now()
        self.a, self.b, self.begin, self.seconds = self.goal(t), tuple(goal), t, seconds
        self.seq += 2
        struct.pack_into("<i", self.memory, 0, self.seq - 1)
        struct.pack_into("<12d", self.memory, 8, self.begin, self.seconds, *self.a, *self.b)
        struct.pack_into("<i", self.memory, 0, self.seq)

    def head(self, t):
        yaw, pitch, *neck = self.goal(t)
        q = turn(yaw + .006 * math.sin(1.3 * t), pitch + .006 * math.sin(1.7 * t + 1))
        sway = (.003 * math.sin(1.1 * t), .001 * math.sin(1.5 * t), .003 * math.sin(1.4 * t + 2))
        return q, add(add(neck, sway), rot(q, (0, .10, -.09)))

    def tracker(self, t):
        noise = (.0014 * math.sin(.9 * t), .0014 * math.sin(.7 * t + 1), .0014 * math.sin(.8 * t + 2))
        return add(at(self.head(t), (.03, .12, .06)), noise)


class Alignment:
    """Moves the devices as the desktop app does. The layout is that of apps/driver/src/shared.h."""

    def __init__(self):
        # The installed driver and the desktop app share this fixed mapping name.
        self.memory = mmap.mmap(-1, 4096, tagname=r"Local\overlap-driver")
        magic, version = struct.unpack_from("<II", self.memory, 0)
        if (magic, version) != (0x504C564F, 1):
            raise RuntimeError("the driver has made no memory")

    def set(self, move):
        seq, = struct.unpack_from("<I", self.memory, 40)
        struct.pack_into("<I", self.memory, 40, seq | 1)
        struct.pack_into("<I7d", self.memory, 44, 1, *move[0], *move[1])
        struct.pack_into("<I", self.memory, 40, (seq | 1) + 1)


class Ears:
    """Records what the computer plays."""

    RATE = 44100

    def __init__(self):
        index = next(i for i, d in enumerate(sounddevice.query_devices())
                     if d["name"].startswith("CABLE Output") and d["max_input_channels"])
        self.blocks = []
        self.start = None
        self.stream = sounddevice.InputStream(self.RATE, 0, index, 1, "int16", callback=self.hear)
        self.stream.start()
        time.sleep(.5)

    def hear(self, data, frames, _, __):
        if self.start is None:
            self.start = time.perf_counter() - frames / self.RATE
        self.blocks.append(data[:, 0].copy())

    def between(self, a, b):
        """The sound in this time of perf_counter."""
        every = np.concatenate(self.blocks).astype(float)
        part = every[max(0, int((a - self.start) * self.RATE)):int((b - self.start) * self.RATE)]
        return part - part.mean()

    def loud(self, a, b):
        return sum(np.abs(p).mean() > 100 for p in np.array_split(self.between(a, b), 30)) >= 3

    def tone(self, a, b, hz=1320):
        """The share of this tone in the best tenth of a second."""
        size = self.RATE // 10
        x = self.between(a, b)
        wave = np.exp(-2j * np.pi * hz * np.arange(size) / self.RATE)
        parts = [x[i:i + size] for i in range(0, len(x) - size, size // 4)]
        return max((2 * abs(p @ wave) ** 2 / size / (p @ p) for p in parts if np.abs(p).mean() > 100), default=0)

    def save(self, path, a, b):
        with wave.open(str(path), "wb") as f:
            f.setparams((1, 2, self.RATE, 0, "NONE", ""))
            f.writeframes(self.between(a, b).astype("int16").tobytes())


class Tool:
    """The program in a console window of its own, as after a double click."""

    def __init__(self, exe):
        shutil.rmtree(FOLDER, ignore_errors=True)
        FOLDER.mkdir()
        self.exe = Path(shutil.copy(exe, FOLDER))
        self.process = subprocess.Popen([self.exe], cwd=FOLDER, creationflags=subprocess.CREATE_NEW_CONSOLE)
        time.sleep(.5)
        self.reader = subprocess.Popen([sys.executable, HERE / "console.py", str(self.process.pid)],
                                       stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        self.inbox = SimpleQueue()
        collect(self.reader, self.inbox)
        self.text = ""
        self.log = []
        self.start = time.perf_counter()

    def read(self):
        """The screen, when it has changed."""
        check(self.process, "the program")
        check(self.reader, "the reader of the console")
        try:
            self.text = json.loads(self.inbox.get(timeout=.05))
        except Empty:
            return None
        self.log.append(f"--- {time.perf_counter() - self.start:.1f} s\n{self.text}\n")
        return self.text

    def wait(self, words, seconds):
        end = time.perf_counter() + seconds
        while words not in self.text:
            if time.perf_counter() > end:
                raise RuntimeError(f"it does not show {words}, but: {self.text}")
            self.read()

    def tell(self, word):
        print(word, file=self.reader.stdin, flush=True)

    def processes(self):
        ask = (f"Get-CimInstance Win32_Process -Filter \"Name='{self.exe.name}'\" | "
               "ForEach-Object { \"$($_.ProcessId) $($_.ParentProcessId) $($_.CommandLine)\" }")
        return powershell(ask).splitlines()

    def files(self):
        return sorted(p.name for p in FOLDER.iterdir())


def powershell(command):
    return subprocess.run(["pwsh", "-NoProfile", "-Command", command], capture_output=True, text=True,
                          encoding="utf-8", check=True, timeout=60).stdout


def picture(name):
    powershell(f"""Add-Type -AssemblyName System.Windows.Forms, System.Drawing
        $b = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
        $i = New-Object System.Drawing.Bitmap $b.Width, $b.Height
        [System.Drawing.Graphics]::FromImage($i).CopyFromScreen($b.Location, [System.Drawing.Point]::Empty, $b.Size)
        $i.Save('{OUT / name}.png')""")


def voice(exe):
    """The exit code of the second process, when it has to speak here."""
    process = subprocess.Popen([exe, "-voice"], stdin=subprocess.PIPE)
    process.stdin.write("看左边，停住。\tLook left.\n".encode())
    process.stdin.flush()
    try:
        print(f"the voice ends with {process.wait(5) & 0xFFFFFFFF:08x}")
    except subprocess.TimeoutExpired:
        print("the voice speaks")
    stop(process)


def plain(tool):
    """Without SteamVR it says so, has its voice and writes nothing."""
    tool.wait("连不上 SteamVR", 10)
    time.sleep(3)
    tool.read()
    running = tool.processes()
    print("processes:", *running, sep="\n  ")
    speaks = any(line.endswith("-voice") for line in running)
    told = "没有语音" in tool.text
    print("voice process:", speaks, "- told that there is no voice:", told, "- in English:", "会说英文" in tool.text)
    if speaks == told:
        raise RuntimeError("the voice does not work, and nobody is told")
    if tool.files() != [tool.exe.name] or list(Path(os.environ["TEMP"]).glob("truth-*")):
        raise RuntimeError(f"it wrote files: {tool.files()}")
    picture("no-steamvr" + ("" if told else "-voice"))


def interrupted(exe):
    """The window is closed in the middle of a sentence."""
    tool = Tool(exe)
    tool.wait("连不上 SteamVR", 10)
    time.sleep(1)
    end(tool)


def end(tool):
    """The window is closed with the mouse. Nothing may stay."""
    tool.tell("close")
    tool.process.wait(5)
    time.sleep(1)
    left = tool.processes()
    print("closed, code", tool.process.returncode, "left:", left)
    if left:
        raise RuntimeError("processes stay after the window is closed")


def redirected(exe):
    """Its output is also readable when it goes into a file."""
    path = OUT / "redirected.txt"
    with path.open("wb") as f:
        process = subprocess.Popen([exe], stdout=f, stdin=subprocess.DEVNULL)
        time.sleep(2)
        stop(process)
    if "连不上 SteamVR" not in path.read_text(encoding="utf-8"):
        raise RuntimeError("the redirected output is not UTF-8")


def measure(tool, game, person, align, shift, degrees, rng, ears):
    """One person does what the screen says. The result is a row of the table."""
    u = rng.uniform
    facing = u(-3, 3)
    neck = add(START, (u(-.4, .4), u(-.1, .1), u(-.4, .4)))
    person.go((facing, -.1, *neck), 1)
    # The wrong place of the devices, as seen by this user.
    q = turn(math.radians(degrees))
    wrong = q, add(add(neck, rot(q, neck), -1), rot(turn(facing), [x / 1000 for x in shift]))
    align.set(of(wrong, inverse(LIGHTHOUSE)))
    old = set(tool.files())
    if STOP in tool.text:
        tool.tell("enter")
    tool.wait("天花板", 15)
    begin = time.perf_counter()
    said, hint, heard, act, size, moving, shown = None, "", 0, None, 1., "", []
    looks = [[]]
    told, counted = [], []  # when an instruction came, and when a look had counted
    while STOP not in tool.text:
        now = time.perf_counter()
        if now - begin > 200:
            raise RuntimeError(f"no end: {tool.text}")
        words, *rest = [x for x in tool.text.splitlines()[1:] if x]
        if words != said:
            told.append(now)
            if moving:
                counted.append(now)
                # The last look has counted. This is what a game sees of the tied tracker at that time.
                t = person.now()
                looks[-1].append((person.head(t)[1], person.goal(t)[0]))
                seen = game.read().get("chain-waist")
                if not seen:
                    raise RuntimeError("SteamVR does not show the tracker")
                real = person.tracker(person.now())
                shown.append(math.dist(add(seen, real, -1), add(at(wrong, real), real, -1)) * 1000)
            if "走两步" in words:
                looks.append([])
            said, hint, heard, size, moving = words, "", now, 1., ""
            act = now + u(1, 2.2)
        elif rest and "再" in rest[0] and (rest[0] != hint or now - heard > 7):
            # The voice repeats a hint every 7 s.
            hint, heard, size = rest[0], now, size + .6
            act = now + u(1, 2.2)
        if act and now > act:
            act = None
            seconds = u(.5, 1.2)
            yaw, pitch = facing + u(-.08, .08), u(-.2, 0)
            part = size * (.4 if rng.random() < 1 / 6 else 1)  # every sixth look is too short at first
            if "天花板" in said:
                pitch = part * math.radians(u(20, 45))
            elif "地板" in said:
                pitch = -part * math.radians(u(24, 50))
            elif "左边" in said:
                yaw += part * math.radians(u(32, 65))
            elif "右边" in said:
                yaw -= part * math.radians(u(32, 65))
            elif "走两步" in said:
                place = len(looks) - 1
                way = part * u(.65, 1.2) * place
                side = facing + (1 if place == 1 else -1) * math.pi / 2 + u(-.6, .6)
                neck = add(neck, rot(turn(side), (0, 0, -way)))
                seconds = max(1, way / .6)
            moving = "" if "走两步" in said else said
            person.go((yaw, pitch, *neck), seconds)
        tool.read()
    seconds = time.perf_counter() - begin
    t = person.now()
    looks[-1].append((person.head(t)[1], person.goal(t)[0]))
    heard = "-"
    if ears:
        time.sleep(4)
        said = sum(ears.loud(t, t + 3) for t in told)
        rang = sum(ears.tone(t - .3, t + .9) > .5 for t in counted)
        heard = f"{said}/{len(told)}, {rang}/{len(counted)}"
        if not list(OUT.glob("*.wav")):
            ears.save(OUT / "heard.wav", begin, begin + seconds + 4)
    # The truth at the hands, in the same way as in core/truth.
    errors = []
    for one in looks:
        head = tuple(statistics.mean(x) for x in zip(*(p for p, _ in one)))
        for hand in HANDS:
            p = add(head, rot(turn(one[0][1]), hand))
            errors.append(rot(turn(-looks[0][0][1]), add(at(wrong, p), p, -1)))
    truth = tuple(statistics.mean(x) * 1000 for x in zip(*errors))
    length = statistics.mean(math.hypot(*e) for e in errors) * 1000
    # What the program says: the last line of the window, and the numbers in its file.
    last = tool.text.splitlines()[-1]
    new = sorted(set(tool.files()) - old)
    print(last, new)
    if len(new) != 2 or not all(re.fullmatch(r"truth-\d{8}-\d{6}(\.txt|-raw\.csv)", x) for x in new):
        raise RuntimeError(f"files are not as in the guide: {new}")
    report = (FOLDER / next(x for x in new if x.endswith(".txt"))).read_text(encoding="utf-8-sig")
    if last not in report:
        raise RuntimeError("the file has another sentence")
    number = re.search(r"大约 (\d+) 毫米", last)
    vector = re.search(r"合起来：.*?向右 (\S+?)，向上 (\S+?)，向自己 (\S+?)；", report)
    if not number or not vector:
        raise RuntimeError(f"no number: {last}")
    answer = tuple(map(float, vector.groups()))
    return dict(truth=truth, length=length, answer=answer, number=int(number[1]), off=math.dist(truth, answer),
                words=last.split("：")[-1], want=sides(truth), steam=max(shown), seconds=seconds, places=len(looks),
                heard=heard)


def sides(e):
    """The words of the program for this direction."""
    most = max(map(abs, e))
    return [w[x < 0] for x, w in zip(e, ("右左", "高低", "近远")) if abs(x) > most / 2]


def main():
    if os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted" or sys.platform != "win32":
        raise RuntimeError("requires a clean GitHub-hosted Windows runner")
    sys.stdout.reconfigure(encoding="utf-8")
    exe, people = Path(sys.argv[1]).resolve(), int(sys.argv[2])
    OUT.mkdir(exist_ok=True)
    redirected(exe)
    voice(exe)
    ears = Ears() if sounddevice else None
    if ears:
        interrupted(exe)
    tool = Tool(exe)
    server = game = None
    rows = []
    try:
        plain(tool)
        if people:
            work = TEMP / "truth-steamvr"
            work.mkdir()
            configure(work, [ROOT / "build/player", ROOT / "apps/desktop/resources/driver"])
            phase = mmap.mmap(-1, 1, tagname=r"Local\OverlapChainPhase")
            zero = time.time()
            person = Person(zero)
            path = RUNTIME / "bin/win64/vrserver.exe"
            server = subprocess.Popen([path, "--keepalive"], cwd=path.parent, env=dict(os.environ, CHAIN_ZERO=str(zero)))
            time.sleep(4)
            game = Game(RUNTIME)  # vrserver takes its drivers for the first program that comes
            tool.wait("没有在对齐", 20)
            align = Alignment()
            for i in range(people):
                for name, shift, degrees in CASES:
                    r = measure(tool, game, person, align, shift, degrees, random.Random(f"{i} {name}"), ears)
                    rows.append((name, r))
                    print(name, r, flush=True)
                    if i == 0:
                        picture("result-" + name.split(",")[0].replace(" ", "") + ("-turned" if degrees else ""))
        end(tool)
    finally:
        (OUT / ("console-steamvr.txt" if people else "console.txt")).write_text("\n".join(tool.log), encoding="utf-8")
        for p in FOLDER.glob("truth-*"):
            shutil.copy(p, OUT)
        stop(tool.process)
        stop(tool.reader)
        if ears:
            ears.stream.close()
        if game:
            game.close()
        stop(server)
        log = TEMP / "truth-steamvr/logs/vrserver.txt"
        if log.exists():
            shutil.copy(log, OUT)
        write(rows)
    off = [r["off"] for _, r in rows]
    if off and (statistics.median(off) > 3 or any(wrong(r) for _, r in rows)):
        raise RuntimeError("too far off, or a wrong direction")
    if ears and not all(re.fullmatch(r"(\d+)/\1, (\d+)/\2", r["heard"]) for _, r in rows):
        raise RuntimeError("something was not heard")


def wrong(r):
    """Without an error there is no direction to name."""
    return r["length"] > 5 and not all("偏" + x in r["words"] for x in r["want"][:1])


def write(rows):
    if not rows:
        return
    f = "{:+.1f} {:+.1f} {:+.1f}".format
    lines = ["| error | truth, mm | right, up, back | answer, mm | right, up, back | off, mm | words | seconds | places | SteamVR check, mm | heard |",
             "|---|---:|---|---:|---|---:|---|---:|---:|---:|---|"]
    for name, r in rows:
        lines.append(f"| {name} | {r['length']:.1f} | {f(*r['truth'])} | {r['number']} | {f(*r['answer'])} | {r['off']:.1f} | "
                     f"{r['words']} | {r['seconds']:.0f} | {r['places']} | {r['steam']:.1f} | {r['heard']} |")
    off = [r["off"] for _, r in rows]
    lines.append(f"\nMedian {statistics.median(off):.1f} mm, largest {max(off):.1f} mm, {len(off)} runs.")
    text = "\n".join(lines) + "\n"
    (OUT / "table.md").write_text(text, encoding="utf-8")
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
        summary.write(text)
    print(text)


if __name__ == "__main__":
    main()
