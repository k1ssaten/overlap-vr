"""Run on an isolated Windows runner, after the app, both drivers and JVM have built."""

import csv
from collections import namedtuple
import json
import math
import mmap
import os
from pathlib import Path
from queue import Empty, SimpleQueue
import statistics
import subprocess
import sys
from threading import Thread
import time
import traceback

from game import Game, hand, stations

ROOT = Path(__file__).resolve().parents[2]
RUNTIME = Path("C:/SteamVR")
TEMP = Path(os.environ["RUNNER_TEMP"])
OUT = TEMP / "chain-results"
JAVA = "io.github.haor.overlap.HeadsetKt"
NORMAL, ASLEEP, AWAKE, SINGLE, WRONG, PLAIN = range(6)
DEFAULT_CASES = ("normal", "early", "steam-restart", "sleep", "late", "pc-restart")
CASES = DEFAULT_CASES + ("plain",)
Sample = namedtuple("Sample", "seconds stage phase say title tracked left_mm right_mm")
# The headset replay ends itself with this code after 1 s without a look at its display.
STOPPED = 3


def configure(work, drivers):
    config, logs = work / "config", work / "logs"
    config.mkdir()
    logs.mkdir()
    registry = Path("openvr/openvrpaths.vrpath")
    paths = dict(config=[str(config)], log=[str(logs)], runtime=[str(RUNTIME)],
                 jsonid="vrpathreg", version=1, external_drivers=list(map(str, drivers)))
    # SteamVR uses the Windows known folder. The desktop app uses LOCALAPPDATA.
    for home in (work, Path(os.environ["LOCALAPPDATA"])):
        (home / registry).parent.mkdir(exist_ok=True)
        (home / registry).write_text(json.dumps(paths))
    settings = dict(steamvr=dict(requireHmd=False, forcedDriver="chain",
                                 activateMultipleDrivers=True, enableHomeApp=False),
                    driver_chain=dict(enable=True, loadPriority=1000),
                    driver_overlap=dict(enable=True), driver_lighthouse=dict(enable=False))
    (config / "steamvr.vrsettings").write_text(json.dumps(settings))
    data = work / "Overlap VR"
    data.mkdir()
    state = {"id": "test", "settings": {"address": "127.0.0.1", "withSteamVR": False, "together": False}}
    (data / "state.json").write_text(json.dumps(state))
    return work / registry


def launch(work):
    exe, = (ROOT / "apps/desktop/build").rglob("Overlap.exe")
    (work / "roaming").mkdir(exist_ok=True)
    env = dict(os.environ, LOCALAPPDATA=str(work), APPDATA=str(work / "roaming"),
               MYGO_LOCALE="en", OVERLAP_DESKTOP_TEST="1")
    pc = subprocess.Popen([exe], env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          text=True, encoding="utf-8")
    replies = SimpleQueue()
    collect(pc, replies)
    return pc, replies


def desktop(pc, replies, command="status"):
    check(pc, "desktop app")
    print(command, file=pc.stdin, flush=True)
    try:
        state = json.loads(replies.get(timeout=6))
    except Empty as e:
        raise RuntimeError(f"desktop did not answer {command}") from e
    if state["Error"]:
        raise RuntimeError(state["Error"])
    return state


def install():
    work = TEMP / "chain-install"
    work.mkdir()
    registry = configure(work, [ROOT / "build/player"])
    pc, replies = launch(work)
    try:
        started = time.monotonic()
        try:
            while not desktop(pc, replies)["Install"]:
                if time.monotonic() - started > 30:
                    raise RuntimeError("no install button in the desktop window")
                time.sleep(.1)
            desktop(pc, replies, "install")
            while not desktop(pc, replies)["Driver"]:
                if time.monotonic() - started > 60:
                    raise RuntimeError("the desktop app did not find its installed driver")
                time.sleep(.1)
        except (RuntimeError, OSError, ValueError):
            print("desktop app exit code:", pc.poll(), "(None: still running)")
            log = work / "Overlap VR/log.txt"
            print(log.read_text("utf-8", "replace")[-4000:] if log.exists() else "the app wrote no log")
            raise
        print(f"the first start and the driver took {time.monotonic() - started:.1f} s", flush=True)
        drivers = json.loads(registry.read_text())["external_drivers"]
        if len(drivers) != 2:
            raise RuntimeError("Expected the test provider and the installed product driver")
        if not any((Path(root) / "bin/win64/driver_overlap.dll").is_file() for root in drivers):
            raise RuntimeError("The registered Overlap driver has no driver_overlap.dll")
        return drivers
    finally:
        stop(pc)


def collect(process, inbox):
    def read():
        for line in process.stdout:
            inbox.put(line.strip())
    Thread(target=read, daemon=True).start()


def stop(process):
    if process and process.poll() is None:
        process.kill()
        process.wait(5)


def check(process, what):
    if process and process.poll() is not None:
        raise RuntimeError(f"{what} exited with {process.returncode}")


class Pulse:
    """The longest time that the runner gave this process nothing. It uses no part of the product."""

    def __init__(self):
        self.longest = 0.0
        self.on = True
        Thread(target=self.beat, daemon=True).start()

    def beat(self):
        last = time.perf_counter()
        while self.on:
            time.sleep(.02)
            now = time.perf_counter()
            self.longest = max(self.longest, now - last)
            last = now


class Run:
    def __init__(self, name, drivers, label):
        self.name = name
        self.label = label
        self.pulse = Pulse()
        self.work = TEMP / ("chain-" + label)
        self.work.mkdir()
        configure(self.work, drivers)
        self.phase = mmap.mmap(-1, 1, tagname=r"Local\OverlapChainPhase")
        self.phase[0] = {"late": SINGLE, "plain": PLAIN}.get(name, NORMAL)
        self.server = self.game = self.pc = self.head = self.replies = None
        self.inbox = SimpleQueue()
        self.events = []
        self.say = "-"
        self.title = "-"
        self.code = None
        self.samples = []
        self.stage = "startup"
        self.synced_at = None
        self.zero = time.time()
        self.origin = time.perf_counter()
        self.env = dict(os.environ, CHAIN_ZERO=str(self.zero))

    def now(self):
        return time.perf_counter() - self.origin

    def start_server(self):
        server = RUNTIME / "bin/win64/vrserver.exe"
        self.server = subprocess.Popen([server, "--keepalive"], cwd=server.parent, env=self.env)
        time.sleep(4)
        check(self.server, "vrserver")
        self.game = Game(RUNTIME)

    def stop_server(self):
        if self.game:
            self.game.close()
            self.game = None
        stop(self.server)
        self.server = None

    def start_app(self):
        self.start = self.now()
        self.pc, self.replies = launch(self.work)

    def stop_app(self):
        stop(self.pc)
        self.pc = self.replies = None
        self.title = "-"

    def read(self):
        check(self.server, "vrserver")
        window = desktop(self.pc, self.replies) if self.pc else None
        if window and window["Title"] and window["Title"] != self.title:
            self.inbox.put("title " + window["Title"])
        check(self.head, "headset")
        while not self.inbox.empty():
            event = self.inbox.get()
            if event.startswith("say "):
                self.say = event.split()[1]
            elif event.startswith("title "):
                self.title = event[6:]
            elif event == "closed":
                self.say = "-"
            elif event.startswith("code "):
                self.code = event[5:]
                continue
            self.events.append(event)
            print(f"{self.now():.3f} {event}", flush=True)
        # The headset can accept only the number currently shown by this window.
        if window and self.code and self.code == window["Code"]:
            self.command("allow")
            self.code = None
        poses = self.game.read() if self.game else {}
        t = self.now()
        errors = []
        for side, model in [(-1, "chain-left"), (1, "chain-right")]:
            truth = hand(t, side, self.phase[0] == AWAKE)
            errors.append(math.dist(poses[model], truth) * 1000 if model in poses else None)
        self.samples.append(Sample(t, self.stage, self.phase[0], self.say, self.title,
                                   len(poses) if self.game else None, *errors))
        return poses

    def wait(self, seconds, what, until):
        end = self.now() + seconds
        while self.now() < end:
            poses = self.read()
            if until(poses):
                return
            time.sleep(.02)
        raise RuntimeError(f"timeout waiting for {what}, state={self.say}, poses={poses}")

    def synced(self, duration):
        self.wait(20, "sync", lambda p: self.title == "Synced" and self.say == "aligned" and len(p) == 6)
        self.synced_at = self.now()
        self.stage = "observe"
        self.wait(duration + 1, "observation", lambda p: self.now() - self.synced_at >= duration)
        if self.say != "aligned" or self.title != "Synced" or self.samples[-1].tracked != 6:
            raise RuntimeError("lost sync or tracking during observation")
        poses = self.read()
        for model, place in stations(self.phase[0] == AWAKE, self.name == "plain").items():
            off = math.dist(poses[model], place) * 1000 if model in poses else math.inf
            print(f"{model} is drawn {off:.1f} mm beside its place", flush=True)
            if off > 40:
                raise RuntimeError(f"the model of {model} is not in its place")

    def start_headset(self):
        self.head = subprocess.Popen(
            ["java", "-Xmx800m", "-XX:ActiveProcessorCount=3", "-cp",
             str(ROOT / "tools/chain/build/headset/*"), JAVA, self.name],
            env=self.env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)

        collect(self.head, self.inbox)
        # A cloud runner can need more than 5 s to start this Java process.
        self.wait(30, "headset", lambda p: "ready" in self.events)

    def command(self, word):
        print(word, file=self.head.stdin, flush=True)

    def run(self):
        if self.name == "early":
            self.start_headset()
            self.wait(8, "offline measurement", lambda p: "measured test-0" in self.events)
        self.start_server()
        expected = 5 if self.name == "late" else 6
        self.wait(5, "raw devices", lambda p: len(p) == expected)
        print("before alignment", self.samples[-1])
        if min(self.samples[-1][-2:]) < 2000:
            raise RuntimeError("missing raw space offset")
        if not self.head:
            self.start_headset()
        self.stage = "app"
        self.start_app()

        if self.name == "late":
            # The user compares the number in the PC window. A runner can need 20 s to open that window.
            self.wait(30, "pairing", lambda p: "linked" in self.events)
            self.wait(10, "first station", lambda p: "layout 1" in self.events
                      and "measured test-0" in self.events and "chain-b" not in p)
            self.phase[0] = WRONG
            self.wait(2, "second station", lambda p: "chain-b" in p)
            first = self.now()
            self.wait(4, "wrong pose", lambda p: self.now() - first >= 3)
            if "layout 2" not in self.events:
                raise RuntimeError("PC never sent the wrong layout")
            self.phase[0] = NORMAL
            self.wait(3, "corrected layout", lambda p: self.events.count("layout 2") >= 2)

        if self.name in ("steam-restart", "sleep", "pc-restart"):
            self.synced(2)
            self.synced_at = None
            self.stage = "interruption"
            if self.name == "steam-restart":
                self.stop_server()
                self.wait(8, "SteamVR disconnect", lambda p: self.say == "no_steamvr"
                          and self.title != "Synced")
                self.start = self.now()
                self.start_server()
            elif self.name == "sleep":
                self.phase[0] = ASLEEP
                self.command("sleep")
                self.wait(5, "sleep", lambda p: self.say == "asleep" and "chain-head" not in p)
                asleep = self.now()
                self.wait(3, "screen off", lambda p: self.now() - asleep >= 2)
                self.start = self.now()
                self.phase[0] = AWAKE
                self.command("wake")
                self.wait(8, "new room", lambda p: "measured test-1" in self.events)
            else:
                self.stop_app()
                self.wait(3, "disconnect", lambda p: "closed" in self.events)
                ended = self.now()
                offset = len(self.samples)
                self.wait(3, "driver hold", lambda p: self.now() - ended >= 2)
                for *_, left, right in self.samples[offset:]:
                    if left is None or right is None or max(left, right) > 30:
                        raise RuntimeError("driver lost alignment without the PC")
                self.start_app()
                self.wait(5, "reconnect", lambda p: self.events.count("linked") == 2)
            self.stage = "recovery"
        self.synced(5)

    def close(self):
        self.pulse.on = False
        self.stop_app()
        stop(self.head)
        self.stop_server()
        self.phase.close()
        with (OUT / (self.label + ".csv")).open("w", newline="") as f:
            writer = csv.writer(f)
            writer.writerow(Sample._fields)
            writer.writerows(self.samples)
        log = self.work / "Overlap VR/log.txt"
        if log.exists():
            print(log.read_text(encoding="utf-8")[-3000:])
        log = self.work / "logs/vrserver.txt"
        if log.exists():
            for line in log.read_text(errors="replace").splitlines():
                # The original driver binary still uses its old log tag.
                if any(k in line.lower() for k in ("chain", "overlap", "vrserver version")):
                    print(line)

    def result(self, completed):
        aligned = []
        wrong = offline = 0.0
        observed = 0
        for index, row in enumerate(self.samples):
            if row.title != "Synced":
                continue
            t, left, right = row.seconds, row.left_mm, row.right_mm
            dt = self.samples[index + 1].seconds - t if index + 1 < len(self.samples) else 0
            if row.tracked is None:
                # The process has exited. A stale title is observable even without game poses.
                offline += dt
                continue
            if left is not None and right is not None:
                aligned.append(max(left, right))
                if self.synced_at and t >= self.synced_at:
                    observed += 1
            if left is None or right is None or max(left, right) > 30:
                wrong += dt
        times = f"{wrong + offline:.3f} | {offline:.3f}"
        if not aligned:
            return f"| {self.label} | - | - | - | {times} | FAIL |", False
        seconds = self.synced_at - self.start if self.synced_at else math.inf
        median, worst = statistics.median(aligned), max(aligned)
        # The desktop keeps the last SteamVR head fresh for 1 s. Allow time for a UI update.
        ok = (completed and seconds <= 15 and median <= 10 and worst <= 50
              and wrong <= .1 and offline <= 1.5 and observed >= 150)
        elapsed = f"{seconds:.2f}" if math.isfinite(seconds) else "-"
        return (f"| {self.label} | {elapsed} | {median:.2f} | {worst:.2f} | {times} | "
                f"{'PASS' if ok else 'FAIL'} |"), ok


def main():
    if sys.platform != "win32" or not TEMP.is_absolute():
        raise RuntimeError("requires a clean Windows runner with an absolute RUNNER_TEMP")
    # SteamVR reads the runner's own profile. Never replace an existing registration.
    registry = Path(os.environ["LOCALAPPDATA"]) / "openvr/openvrpaths.vrpath"
    registry.parent.mkdir(exist_ok=True)
    registry.touch(exist_ok=False)
    try:
        return measure()
    finally:
        registry.unlink(missing_ok=True)


def measure():
    OUT.mkdir()
    drivers = install()
    table = ["| case | sync s | median mm | worst mm | false sync s | of which server off s | result |",
             "|---|---:|---:|---:|---:|---:|---|"]
    passed = True
    for name in sys.argv[1:] or DEFAULT_CASES:
        if name not in CASES:
            raise ValueError(name)
        for label in (name, name + "-again"):
            print(f"--- {label}", flush=True)
            run = Run(name, drivers, label)
            completed = False
            try:
                run.run()
                completed = True
            except Exception:
                traceback.print_exc()
            finally:
                run.close()
            row, ok = run.result(completed)
            print(f"the longest stop of the runner: {run.pulse.longest:.2f} s")
            stopped = run.head and run.head.returncode == STOPPED
            if stopped:
                row = row.removesuffix(" |") + ", the runner stopped the replay |"
            table.append(row)
            print(row)
            report = "\n".join(table) + "\n"
            if summary := os.environ.get("GITHUB_STEP_SUMMARY"):
                Path(summary).write_text(report)
            (OUT / "summary.md").write_text(report)
            if not stopped:
                break
        passed &= ok
    return int(not passed)


if __name__ == "__main__":
    sys.exit(main())
