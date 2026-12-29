#!/usr/bin/env python3
"""Run adapter-fixture against one engine. See testapks/adapter-fixture/README.md."""
import argparse
import errno
from contextlib import contextmanager, nullcontext
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import hashlib
import json
import os
import platform
import re
import runpy
import secrets
import shutil
import signal
import socket
import struct
import subprocess
import tempfile
import threading
import time
import zipfile
import zlib
from pathlib import Path

from png_pixels import read_png, read_rows

LINUX = platform.system() == "Linux"
X64 = platform.machine() == "x86_64"
FRAMEWORK = ("egl", "storage", "cursor", "surfaces", "bufferSize", "themeParent", "tracks", "recorder", "encoder")
PRIVATE = ("javaSdk", "properties", "shellSdk", "write", "emulated", "emulatedStat",
           "sdcard", "sdcardStat", "primary", "primaryStat")
ARCHIVED = ("android.view.View", "android.app.Activity")
HTTP_ERRORS = {"main": ("GET", "true", 503), "frame": ("GET", "false", 410),
               "image": ("GET", "false", 404), "fetch": ("POST", "false", 500)}
NATIVE = {"negative": "ok", "deps": "true/10/20/30/1/ok", "register": "200/201/200/ok",
          "relro": "ok/ok", "media": "ok"}


def digest(path):
    if not path.is_file():
        return None
    sha = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            sha.update(chunk)
    return sha.hexdigest()


def wait_for(read, ready, seconds=8):
    deadline = time.monotonic() + seconds
    while True:
        value = read()
        if ready(value) or time.monotonic() >= deadline:
            return value
        time.sleep(.15)


def window_pixels(path):
    data = path.read_bytes()
    header = re.match(rb"P6\s+(\d+)\s+(\d+)\s+255\s", data)
    if not header:
        raise ValueError("invalid wshot header")
    w, h = map(int, header.groups())
    rgb = data[header.end():]
    if len(rgb) != w*h*3:
        raise ValueError("short wshot")
    return w, h, lambda x, y: tuple(rgb[3*(y*w+x):3*(y*w+x)+3])


def frames(cmd, folder, stage, window, check):
    expected = [(224, 64, 48) if stage == "initial" else (32, 176, 96), (24, 72, 120)]
    for layer in (["shot", "wshot"] if window else ["shot"]):
        path = folder / (stage + (".png" if layer == "shot" else ".ppm"))

        def sample():
            cmd(f"{layer} {path}")
            w, h, pixel = (read_png if layer == "shot" else window_pixels)(path)
            return [pixel(w*x//100, h*y//100)[:3] for y in (42, 76) for x in (25, 75)]

        def matches(colors):
            # Mac window capture goes through the display RGB profile. Keep shot strict.
            tolerance = 36 if layer == "wshot" and not LINUX else 12
            return all(abs(a-b) <= tolerance for rgb, ref in zip(colors, expected*2)
                       for a, b in zip(rgb, ref))

        colors = wait_for(sample, matches, 3)
        check(stage + "." + layer, matches(colors), f"expected {expected*2}, got {colors}")


READERS = ("frame", "nested", "inline")
SCROLL = ("ready", "expanded", "edges", "horizontal", "pick", "pickedEdge", "vertical", "position")


def check_pixels(cmd, path, probes, check, name, timeout=2):
    refs = [rgb for _, _, rgb in probes]

    def read():
        cmd(f"shot {path}")
        _, _, pixel = read_png(path)
        return [pixel(x, y)[:3] for x, y, _ in probes]

    def matches(colors):
        return all(abs(a-b) <= 12 for rgb, ref in zip(colors, refs) for a, b in zip(rgb, ref))

    colors = wait_for(read, matches, timeout)
    check(name, matches(colors), f"expected {refs}, got {colors}")


def wheel_axes(cmd, folder, state, check):
    # Read the native event directly, independent of WebKit's CSS scroll factor.
    received = []
    for v, h in ((0, .125), (-.25, .5), (.25, -.5)):
        cmd(f"wheel 240 40 {v} {h}")
        cmd("settle 5000")
        match = re.search(r'wheel H=([-.\d]+) V=([-.\d]+)', cmd("nodes"))
        received.append(tuple(map(float, match.groups())) if match else None)
    check("wheel.native", received == [(.125, 0), (.5, -.25), (-.5, .25)], f"H,V={received}")

    # Two half ticks right and one full tick left in the first row. No other
    # row or document may move, even when the nested scroll target changes.
    positions = []
    for delta in (.5, .5, -1):
        cmd(f"wheel 240 200 0 {delta}")
        cmd("settle 5000")
        values = state()
        positions.append(values)
        if len(positions) == 2:
            check_pixels(cmd, folder / "wheel-right.png",
                         [(460, 210, (32, 176, 96)), (460, 290, (32, 112, 192))], check, "wheel.right")
    ok = all(s and s[:5] == [1, 0, 0, 0, 0] and s[6:] == [0, 0] for s in positions)
    if ok:
        half, whole, back = (s[5] for s in positions)
        ok = 0 < half < whole and abs(whole - 2*half) <= 1 and back <= 1
    check("wheel.web", ok, f"reader states {positions}")
    if positions[1] and positions[1][5] > 20:
        check_pixels(cmd, folder / "wheel-left.png", [(460, 210, (32, 112, 192))], check, "wheel.left")


def reading(cmd, folder, check):
    for mode in READERS:
        if mode != READERS[0]:
            cmd("tap 120 40")

        def state():
            match = re.search(r"reading " + mode + r" (\d+(?:/\d+){7})", cmd("nodes"))
            return list(map(int, match[1].split("/"))) if match else []

        def expect(stage, predicate):
            ready = lambda s: bool(s) and predicate(s)
            values = wait_for(state, ready, 4)
            check(mode + "." + stage, ready(values), f"reading state {values}")
            return ready(values)

        def pixels(stage, probes):
            check_pixels(cmd, folder / f"{mode}-{stage}.png", probes, check, mode + "." + stage)

        if not expect("ready", lambda s: s == [0]*8):
            continue
        cmd("tap 180 120")
        if not expect("expanded", lambda s: s[0] == 1):
            continue
        blue, purple = (32, 112, 192), (128, 64, 176)
        pixels("edges", [(x, y, blue) for x in (44, 420) for y in (236, 316, 396)]
               + [(476, y, purple) for y in (456, 600, 690)])
        if mode == "inline":
            wheel_axes(cmd, folder, state, check)
        cmd("swipe 430 280 50 280 450")
        cmd("settle 5000")
        if expect("horizontal", lambda s: s[1:6] == [0]*5 and s[6] > 250 and s[7] == 0):
            cmd("tap 400 316")
            if expect("pick", lambda s: s[4] == 2):
                pixels("pickedEdge", [(400, 236, blue), (400, 316, (255, 206, 32)), (400, 396, blue)])
        cmd("swipe 260 665 260 195 450")
        cmd("settle 5000")
        expect("vertical", lambda s: s[1] > 200 and s[2:4] == [0, 0])
        pixels("position", [(460, 40, (24, 72, 120)), (460, 760, (24, 72, 120)),
                            (420, 280, purple)])


def damage(cmd, folder, check):
    log = folder / "engine.log"
    def trims():
        return len(re.findall(r"heap trim: (?:full|young|unavailable),", log.read_text(errors="replace")))

    def copied():
        match = re.search(r"windowCopyBytes=(\d+)", cmd("stats"))
        if not match:
            raise RuntimeError("stats lacks windowCopyBytes")
        return int(match[1])

    gray = (96, 96, 96)
    expected = [gray, gray, (32, 176, 96), (24, 72, 120)]
    points = [(68, 264), (360, 712), (64, 500), (360, 500)]
    samples = [(x, y, i) for i, (x, y) in enumerate(points)]
    for i, inset in enumerate((18, 66)):
        x, y = points[i]
        samples.extend((x+dx, y+dy, i) for dx in (-inset, inset) for dy in (-inset, inset))

    def verify(stage):
        path = folder / (stage + ".ppm")
        refs = [expected[i] for _, _, i in samples]

        def read():
            cmd(f"wshot {path}")
            w, h, pixel = window_pixels(path)
            # The macOS capture includes the title bar above the device.
            top = max(0, h - round(800*w/480))
            return [pixel(x*w//480, top + y*(h-top)//800) for x, y, _ in samples]

        def matches(colors):
            return all(abs(a-b) <= (12 if LINUX else 36) for rgb, ref in zip(colors, refs)
                       for a, b in zip(rgb, ref))

        colors = wait_for(read, matches, 3)
        check(stage, matches(colors), f"expected {refs}, got {colors}")
        return matches(colors)

    if not verify("beforeIdle"):
        return
    before = trims()
    # Start a fresh still period even when resume already took longer than the idle timeout.
    cmd("redraw")
    if wait_for(trims, lambda n: n > before) == before:
        check("idleTrim", None, "no fresh idle trim in engine.log")
        return
    check("idleTrim", True, "")
    # Restoring HWUI and refilling a desktop surface can take full frames.
    # Toggle the small patch back to gray until partial copies are observable.
    def update(i, stage, color):
        start = copied()
        x, y = points[i]
        cmd(f"tap {x} {y}")
        expected[i] = color
        if not verify(stage):
            return None
        return copied() - start

    yellow = (255, 206, 32)
    deadline = time.monotonic() + 4
    while True:
        if update(0, "wake", yellow) is None:
            return
        delta = update(0, "recovered", gray)
        if delta is None:
            return
        if 0 < delta < 480*800*4 or time.monotonic() >= deadline:
            break
    for i, (stage, color) in enumerate([("small", yellow), ("large", (192, 48, 172))]):
        delta = update(i, stage, color)
        if delta is None:
            return
        check(stage + ".partial", 0 < delta < 480*800*4, f"copied {delta} bytes")


def inline_links(cmd, folder, nodes, check):
    # Each action lives inside one text node. Use visible blue ink for the
    # subrange so this fixture check does not depend on a particular OCR engine.
    cards = re.findall(r'\[(\d+),(\d+),(\d+),(\d+)\] clickable text="(晨读|夜跑)[^"]*查看详情"', nodes)
    if [card[4] for card in cards] != ["晨读", "夜跑"]:
        check("links", False, "expected two distinct clickable text nodes with the same suffix")
        return
    path = folder / "cards.png"
    cmd(f"shot {path}")
    w, h, pixel = read_png(path)
    targets = []
    for card in cards:
        l, t, r, b = map(int, card[:4])
        ink = [(x, y) for y in range(t, min(h, b)) for x in range(l, min(w, r))
               if pixel(x, y)[2] - pixel(x, y)[0] > 120]
        if not ink:
            check("links", False, f"no visible link in {card[4]}")
            return
        xs, ys = zip(*ink)
        targets.append(((l+r)//2, (t+b)//2, (min(xs)+max(xs))//2, (min(ys)+max(ys))//2))
    for index, offset, selected, opened in [(0, 0, "晨读", "无"), (1, 2, "晨读", "夜跑 · 沿河往返"),
                                            (1, 0, "夜跑", "夜跑 · 沿河往返"), (0, 2, "夜跑", "晨读 · 从短篇开始")]:
        x, y = targets[index][offset:offset+2]
        cmd(f"tap {x} {y}")
        cmd("settle 5000")
        current = cmd("nodes")
        if "已选：" + selected not in current or "已打开：" + opened not in current:
            check("links", False, f"tap {x} {y}: expected {selected} selected, {opened} open")
            return
    check("links", True, "")


def tab_selection(cmd, check):
    def walk(nodes):
        for node in nodes:
            yield node
            yield from walk(node.get("children", []))

    def inspect():
        controls = {}
        flags = {}
        for node in walk(json.loads(cmd("ui tree"))["windows"]):
            if not node.get("clickable"):
                continue
            if node.get("text") == "阅读提醒":
                controls["阅读提醒"] = node["bounds"]
                flags["阅读提醒"] = node.get("selected", False)
            children = node.get("children", [])
            if len(children) != 2:
                continue
            icon, caption = children
            title = caption.get("text")
            if title in ("首页", "书架") and icon.get("class", "").endswith("ImageView"):
                controls[title] = node["bounds"]
                flags[title] = tuple(n.get("selected", False) for n in (node, icon, caption))
        return controls, flags

    active, inactive = (True, True, True), (False, False, False)
    stale = (False, False, True)
    for action, home, shelf, reminder in [(None, active, inactive, False),
                                          ("书架", stale, active, False),
                                          ("阅读提醒", stale, active, True),
                                          ("首页", active, inactive, True),
                                          ("阅读提醒", active, inactive, False)]:
        if action:
            left, top, right, bottom = controls[action]
            cmd(f"tap {(left+right)//2} {(top+bottom)//2}")
            cmd("settle 5000")
        controls, actual = inspect()
        expected = {"首页": home, "书架": shelf, "阅读提醒": reminder}
        if actual != expected:
            check("selection", False, f"after {action}: expected {expected}, got {actual}")
            return
    check("selection", True, "")


def exercise(cmd, folder, page, window, arm, check):
    if not page:
        nodes = wait_for(lambda: cmd("nodes"), lambda n: "DONE" in n)
        abi = "build=arm64-v8a" if arm else "build=x86_64"
        check("abi", abi in nodes, "expected " + abi)
        uname = "uname=aarch64/ok" if arm else "uname=x86_64/ok"
        check("uname", uname in nodes, "expected " + uname)
        marker = "marker=arm64-v8a/ok" if arm else "marker=x86_64/ok"
        check("marker", marker in nodes, "expected " + marker)
        for name, value in NATIVE.items():
            check(name, name + "=" + value in nodes, "expected " + name + "=" + value)
        inline_links(cmd, folder, nodes, check)
        tab_selection(cmd, check)
        return
    nodes = wait_for(lambda: cmd("nodes"), lambda n: "glyph=" in n)
    check("font", "中文 Café glyph=true" in nodes, "expected NFC and CJK glyph")
    frames(cmd, folder, "initial", window, check)
    cmd("tap 120 150")
    cmd("type Tap42")
    typed = wait_for(lambda: cmd("nodes"), lambda n: "Tap42" in n, 2)
    check("input", "Tap42" in typed, "EditText did not receive Tap42")
    cmd("tap 120 400")
    frames(cmd, folder, "clicked", window, check)
    cmd("home")
    stopped = cmd("stack")
    cmd("resume")
    nodes = wait_for(lambda: cmd("nodes"), lambda n: "RESUMED" in n)
    check("resume", "stopped" in stopped and "RESUMED" in nodes and "Tap42" in nodes,
          "expected onStop, onResume and retained text")
    frames(cmd, folder, "restored", window, check)
    if window:
        damage(cmd, folder, check)


def heap_animation(cmd, folder, check):
    def log():
        return (folder / "engine.log").read_text(errors="replace")

    def ball(name):
        path = folder / (name + ".png")
        cmd(f"shot {path}")
        pixel = read_png(path)[2]
        xs = [x for x in range(480) if min(pixel(x, 400)[:3]) > 240]
        return (xs[0] + xs[-1]) // 2 if xs else None

    if "adapter-heap collected" not in wait_for(log, lambda s: "adapter-heap collected" in s, 15):
        raise RuntimeError("missing heap collection marker")
    # Control traffic can affect both frame timing and the engine's idle policy.
    text = wait_for(log, lambda s: "adapter-heap crc32=" in s, 16)
    samples = re.findall(r"adapter-heap (peak|collected|sample) committed=(\d+) used=(\d+) frames=(\d+) "
                         r"maxGapUs=(\d+) taps=(\d+) elapsedMs=(\d+)", text)
    if [s[0] for s in samples] != ["peak", "collected"] + ["sample"] * 10:
        raise RuntimeError(f"incomplete heap samples: {samples}")
    peak, collected, *after = [tuple(map(int, s[1:])) for s in samples]
    gc = text.split("adapter-heap peak", 1)[1].split("adapter-heap collected", 1)[0]
    check("full", gc.count("Pause Full (System.gc())") == 1, f"explicit collection: {gc[-300:]}")
    check("release", peak[1] >= (144 << 20) and peak[1] - collected[1] >= (88 << 20),
          f"used bytes {peak[1]} -> {collected[1]}")
    expected = 0
    for i in range(1, 193):
        expected = zlib.crc32(bytes([i]) * (256 * 1024), expected)
    crc = re.search(r"adapter-heap crc32=(\d+)", text)
    check("live", crc and int(crc[1]) == expected, f"expected {expected}, got {crc and crc[1]}")
    frames = [s[2] for s in [collected, *after]]
    final = after[-1]
    print(f"heap committed/used bytes: peak={peak[:2]} collected={collected[:2]} final={final[:2]} "
          f"frames={final[2]-collected[2]} elapsedMs={final[5]} maxGapUs={max(s[3] for s in after)}")
    check("animation", final[5] >= 10000 and final[4] == 0 and all(b > a for a, b in zip(frames, frames[1:])),
          f"frames {frames}, taps={final[4]}, elapsedMs={final[5]}")
    first = ball("start")
    time.sleep(.25)
    second = wait_for(lambda: ball("motion"), lambda x: x is not None and x != first, 2)
    check("motion", first is not None and second is not None and first != second, f"ball x={first},{second}")
    cmd("tap 240 120")
    check_pixels(cmd, folder / "clicked.png", [(24, 160, (32, 176, 96))], check, "clicked")
    cmd("tap 240 120")
    check_pixels(cmd, folder / "responded.png", [(24, 160, (24, 72, 120))], check, "responded")


def watchdog(cmd, app, folder, mode, check):
    log = folder / "engine.log"

    def logged(text):
        return text in log.read_text(errors="replace")

    if "Watchdog ready" not in wait_for(lambda: cmd("nodes"), lambda n: "Watchdog ready" in n, 15):
        raise RuntimeError("watchdog fixture did not start")
    cmd("settle 5000")
    check_pixels(cmd, folder / "ready.png", [(240, 400, (24, 72, 120))], check, "ready")
    if mode != "block":
        # Never signal an external PID, launcher wrapper or process group.
        if not re.search(rf"\bpid={app.pid}\b", cmd("stats")):
            check("paused", None, "test JVM is not the direct child")
            return
    cmd("tap 240 400")
    work = "pause" if mode == "pause" else "block"
    if not wait_for(lambda: logged("adapter-watchdog start " + work), bool, 4):
        raise RuntimeError("missing main-thread work marker")

    def expect_anr():
        code = app.wait(timeout=8)
        check("anr", code == 11 and logged("[apksim] exit 11:") and logged("WatchdogActivity.work")
              and not logged("adapter-watchdog finished"), f"expected exit 11 in work(), got {code}")
        return 11

    if mode == "block":
        return expect_anr()

    def stopped():
        return subprocess.check_output(["ps", "-p", str(app.pid), "-o", "stat="], text=True).strip().startswith("T")

    try:
        app.send_signal(signal.SIGSTOP)
        if not wait_for(stopped, bool, 1) or logged("adapter-watchdog finished"):
            raise RuntimeError("did not stop the JVM during the measured turn")
        time.sleep(3)
    finally:
        app.send_signal(signal.SIGCONT)
    check("paused", True, "")
    if mode == "pausedBlock":
        # The suspended interval alone must not exhaust the two-second budget.
        try:
            app.wait(timeout=0.6)
        except subprocess.TimeoutExpired:
            pass
        check("grace", app.poll() is None and not logged("[apksim] exit 11:"),
              "ANR immediately after resuming the JVM")
        return expect_anr()
    finished = wait_for(lambda: logged("adapter-watchdog finished") or app.poll() is not None, bool, 6)
    if not finished or app.poll() is not None:
        check("resumed", False, f"main turn did not finish after SIGCONT, exit={app.poll()}")
        return
    check("resumed", "Watchdog resumed" in cmd("nodes"), "missing resumed text")
    check_pixels(cmd, folder / "resumed.png", [(240, 400, (32, 176, 96))], check, "paint")


PAGER_ROWS = ("pager", "snap", "list", "v2", "locked")


def pager_steps(wheel):
    for row, name in enumerate(PAGER_ROWS):
        if wheel and name == "pager":
            continue  # Classic ViewPager consumes touch, not ACTION_SCROLL.
        if name == "locked":
            yield row, "locked", 430, 50, 5
            continue
        yield row, name + ".small", 360, 260, 2
        if name == "list":
            yield row, "list.back", 260, 360, -2
        else:
            yield row, name + ".next", 430, 50, 5
            yield row, name + ".back", 50, 430, -5
            if name == "v2" and wheel:
                yield row, "v2.full.next", 430, 50, 5
                yield row, "v2.full.back", 50, 430, -8


def pager_tab(cmd, folder, check, case, start, pixel, name, expected):
    slot = int(name in ("locked", "inner"))
    # This read-only tap samples the widget, independently of the last callback.
    cmd(f"tap {120 + 240*slot} 60")

    def events():
        with (folder / "engine.log").open("rb") as log:
            log.seek(start)
            return re.findall(rf"adapter-tab {name} (\w+) (\d+) (\d+)", log.read().decode(errors="replace"))

    observed = wait_for(events, lambda rows: any(k == "read" for k, _, _ in rows), 2)
    states = "".join(value for k, value, _ in observed if k == "state")
    selected = [(a, b) for k, a, b in observed if k == "selected"]
    actual = [(a, b) for k, a, b in observed if k == "read"]
    label = f"{name} page {expected + 1}"
    color = pixel(10 + 240*slot, 60)[:3]
    expected_color = [(24, 72, 120), (32, 176, 96)][expected]
    consistent = all(page == current for page, current in selected)
    if case not in ("v2.small", "reverse", "locked"):
        consistent = consistent and bool(selected) and selected[-1][0] == str(expected)
    check(case + ".tab", consistent and actual == [(str(expected), "0")]
          and color == expected_color and label in cmd("nodes"),
          f"expected {label}, rgb={color}, getter={actual}, last selections={selected[-3:]}")
    # An exact landing can go directly idle without a settling animation.
    if name == "locked":
        valid = not states and not selected
    else:
        pattern = "1.*0$" if case == "v2.full.back" else "1.*2.*0$"
        valid = bool(re.search(pattern, states)) and all(
            current == str(expected) for k, value, current in observed if k == "state" and value == "0")
    check(case + ".states", valid, f"{name} states={states!r} (1 drag, 2 settle, 0 idle)")


def pager_motion(cmd, folder, check, wheel):
    def read():
        match = re.search(" ".join(name + r" (\d+)/(\d+)" for name in PAGER_ROWS), cmd("nodes"))
        return tuple(map(int, match.groups())) if match else None

    initial = wait_for(read, bool, 15)
    check("ready", initial == (0,) * (2 * len(PAGER_ROWS)), f"initial offsets and peaks {initial}")
    if not initial:
        return
    previous = initial
    for row, case, start, end, amount in pager_steps(wheel):
        mark = (folder / "engine.log").stat().st_size
        y = 152 + row * 144
        cmd(f"wheel 240 {y} 0 {amount}" if wheel else f"drag {start} {y} {end} {y} 350")
        time.sleep(.8 if wheel else 1.2)
        cmd("settle 5000")
        current = read()
        if not current:
            raise RuntimeError("missing pager offsets")
        offset, peak = current[row*2:row*2+2]
        path = folder / (case + ".png")
        cmd(f"shot {path}")
        pixel = read_png(path)[2]
        edges = [pixel(x, y)[:3] for x in (2, 477)]
        blue, green = (24, 72, 120), (32, 176, 96)
        if case == "list.small":
            aligned = 0 < offset < 240 and offset == peak and edges == [blue, green]
        elif case.endswith(".next"):
            aligned = offset == 480 and edges == [green, green]
        else:
            aligned = offset == 0 and edges == [blue, blue]
            if case.endswith(".small"):
                aligned = aligned and 0 < peak < 240
            if case == "locked":
                aligned = aligned and peak == 0
        isolated = all(a == b for i, (a, b) in enumerate(zip(previous, current)) if i // 2 != row)
        check(case, aligned and isolated, f"offsets/peaks {previous} -> {current}, edges {edges}")
        if row >= 3:
            pager_tab(cmd, folder, check, case, mark, pixel, PAGER_ROWS[row], int(case.endswith(".next")))
        previous = current


NESTED_PAGER = (
    ("reverse", (5, -4), (0, 0)),
    ("inner", (5,), (0, 480)),
    ("boundary", (5,), (480, 480)),
    ("outerBack", (-5,), (0, 480)),
    ("innerBack", (-5,), (0, 0)),
)


def nested_pager(cmd, folder, check):
    def state():
        m = re.search(r"outer (\d+)/(\d+) inner (\d+)/(\d+)", cmd("nodes"))
        return tuple(map(int, m.groups())) if m else None

    previous = wait_for(state, bool, 15)
    check("ready", previous == (0, 0, 0, 0), f"initial offsets/travel {previous}")
    if not previous:
        return
    for case, amounts, expected in NESTED_PAGER:
        mark = (folder / "engine.log").stat().st_size
        # Adjacent pointer positions preserve the reversal as two distinct samples.
        for i, amount in enumerate(amounts):
            cmd(f"wheel {240+i} 400 0 {amount}")
        time.sleep(.8)
        cmd("settle 5000")
        current = state()
        if not current:
            raise RuntimeError("missing nested offsets")
        outer, inner = current[1] - previous[1], current[3] - previous[3]
        if case == "reverse":
            # Must cross half a page before reversing, without completing a round trip.
            isolated = outer == 0 and 480 < inner < 960
        elif case in ("inner", "innerBack"):
            isolated = outer == 0 and inner >= 480
        else:
            isolated = outer >= 480 and inner == 0
        path = folder / (case + ".png")
        cmd(f"shot {path}")
        pixel = read_png(path)[2]
        edges = [pixel(x, 400)[:3] for x in (2, 477)]
        color = (128, 48, 112) if expected[0] else (32, 176, 96) if expected[1] else (24, 72, 120)
        check(case, isolated and current[::2] == expected and edges == [color, color],
              f"expected {expected}, offsets/travel {previous} -> {current}, edges {edges}")
        index = int(case not in ("boundary", "outerBack"))
        pager_tab(cmd, folder, check, case, mark, pixel, ("outer", "inner")[index], expected[index] // 480)
        previous = current


WINDOW_WHEEL = ("windows", "outside", "inside", "outsideBack", "insideBack")


def window_wheel(cmd, folder, check):
    def lists():
        def walk(nodes):
            for node in nodes:
                if node.get("class", "").endswith(".ScrollView"):
                    yield node["bounds"]
                yield from walk(node.get("children", []))
        return [list(walk([root])) for root in json.loads(cmd("ui tree"))["windows"]]

    def offsets():
        match = re.search(r"baseY=(\d+) panelY=(\d+)", cmd("nodes"))
        return tuple(map(int, match.groups())) if match else None

    bounds = wait_for(lists, lambda roots: len([r for r in roots if r]) >= 2, 12)
    initial = offsets()
    ready = ([[0, 64, 480, 800]] in bounds and [[220, 216, 420, 496]] in bounds
             and initial == (0, 0))
    check("windows", ready, f"scroll bounds {bounds}, offsets {initial}")
    if not ready:
        return
    previous = initial
    for stage, x, target, amount in [("outside", 100, 0, -3), ("inside", 320, 1, -3),
                                     ("outsideBack", 100, 0, 3), ("insideBack", 320, 1, 3)]:
        cmd(f"wheel {x} 340 {amount}")
        first = wait_for(offsets, lambda pos: pos and pos != previous, 1)
        time.sleep(.35)
        cmd("settle 5000")
        current = offsets()
        cmd(f"shot {folder / (stage + '.png')}")
        if current is None:
            raise RuntimeError("missing scroll offsets after " + stage)
        moved = (current[target] > previous[target] if amount < 0
                 else previous[target] > 0 and current[target] == 0)
        check(stage, moved and current == first and current[1-target] == previous[1-target] and lists() == bounds,
              f"wheel at {x},340: {previous} -> {first} -> {current}")
        previous = current


QUEUES = ("idle", "delivery", "quit", "safe", "stopped")


def queues(cmd, check):
    nodes = wait_for(lambda: cmd("nodes"), lambda s: "DONE" in s, 25)
    if "DONE" not in nodes:
        raise RuntimeError("queue activity did not finish")
    for name in QUEUES:
        if name == "idle" and "idle=BLOCKED" in nodes:
            check(name, None, "ThreadMXBean unavailable")
        else:
            check(name, name + "=OK" in nodes, "see adapter-queue in engine.log")


def framework(cmd, folder, check):
    nodes = wait_for(lambda: cmd("nodes"), lambda s: "DONE debug=" in s, 15)
    if "DONE debug=" not in nodes:
        raise RuntimeError("framework activity did not finish")
    log = folder / "engine.log"
    text = log.read_text(errors="replace")
    for name in FRAMEWORK:
        if name == "egl" and "[apksim] GLES: no OpenGL ES library" in text:
            check(name, None, "GLES library")
            continue
        if name == "encoder" and "adapter-framework encoder java.io.IOException: no H.264 encoder" in text:
            check(name, None, "H.264 encoder")
            continue
        check(name, name + "=OK" in nodes, "see adapter-framework " + name + " in engine.log")
    check("listening", "debug=false" in nodes, "listener reported a connection")
    if not shutil.which("jdb"):
        check("attached", None, "JDK jdb")
        return
    listener = r"Listening for transport dt_socket at address: (\d+)"
    port = re.search(listener, log.read_text(errors="replace"))
    if not port:
        raise RuntimeError("no loopback JDWP listener")
    with (folder / "jdb.log").open("w") as trace:
        debugger = subprocess.Popen(["jdb", "-attach", "127.0.0.1:" + port[1]], cwd=folder,
                                    stdin=subprocess.PIPE, stdout=trace, stderr=subprocess.STDOUT)
        try:
            state = wait_for(lambda: cmd("nodes"), lambda s: "debug=true" in s or debugger.poll() is not None)
            if debugger.poll() is not None:
                raise RuntimeError("debugger exited during attach, see jdb.log")
            check("attached", "debug=true" in state, "APK did not observe debugger")
            debugger.communicate(b"exit\n", timeout=6)
        finally:
            if debugger.poll() is None:
                debugger.kill()
                debugger.wait()
    if debugger.returncode or not wait_for(lambda: len(re.findall(listener, log.read_text(errors="replace"))) >= 2, bool):
        raise RuntimeError("JDWP did not resume listening")
    if "debug=true" not in state:
        return
    state = wait_for(lambda: cmd("nodes"), lambda s: "debug=false" in s)
    check("detached", "debug=false" in state, "APK still reports debugger")


def private_root(cmd, check):
    nodes = wait_for(lambda: cmd("nodes"), lambda s: "DONE" in s, 35)
    if "DONE" not in nodes:
        raise RuntimeError("private filesystem probes did not finish")
    if "NO_PRIVATE_ROOT" in nodes:
        raise RuntimeError("launcher did not enter the private root")
    for name in PRIVATE:
        check(name, name + "=OK" in nodes, "see adapter-root " + name + " in engine.log")


def reader_page(child, parent):
    return b"""<!doctype html><style>body{margin:0}</style>""" + (
        """<style>iframe{display:block;border:0;width:100%;height:100vh}</style>
        <script>
        let state;
        function report(){
          if(state) document.title='reading cross '+state+'/'+Math.round(scrollY);
        }
        onmessage=e=>{
          if(e.origin!=='CHILD' || e.source!==document.querySelector('iframe').contentWindow)return;
          state=e.data; report();
        };
        onscroll=report;
        </script>
        <iframe src="CHILD/article"></iframe><div style="height:100vh"></div>""".replace("CHILD", child)
        if child else
        """<style>button{border:0;background:#e04030;width:100%;height:80px}
        article{height:2400px;background:#8040b0}aside{position:fixed;right:0;top:0;width:40px;height:40px}</style>
        <button id="openArticle">Expand article</button><article hidden>Reading notes</article><aside></aside>
        <script>
        const article=document.querySelector('article');
        function report(){
          document.querySelector('aside').style.background=scrollY>200?'#20b060':'#184878';
          parent.postMessage(+!article.hidden+'/'+Math.round(scrollY),'PARENT');
        }
        openArticle.onclick=()=>{article.hidden=false; report()};
        onscroll=report; report();
        </script>""".replace("PARENT", parent)).encode()


SCALE_HTML = b"""<!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
<style>
body{margin:0;background:#204060}
img{display:block;width:480px;height:300px}
button{width:100%;height:90px;border:0;background:#222;color:white;
       font:bold 20px sans-serif;appearance:none;-webkit-appearance:none}
</style>
<img><button disabled>Loading</button>
<script>
const img=document.querySelector('img'), button=document.querySelector('button');
function png(w,h,alpha){
  const canvas=document.createElement('canvas');
  canvas.width=w;canvas.height=h;
  const c=canvas.getContext('2d');
  c.fillStyle='red';
  if(alpha){
    c.globalAlpha=.5;c.fillRect(4,4,w-8,h-8);
    c.globalAlpha=1;c.fillRect(8,8,w-16,h-16);
  }else c.fillRect(0,0,w,h);
  return canvas.toDataURL('image/png');
}
const cases=[
  ['1 x 1 GIF','#453377',1,1,'data:image/gif;base64,R0lGODlhAQABAPAAAP8AAAAAACwAAAAAAQABAAACAkQBADs='],
  ['1 x 1 PNG','#147044',1,1,png(1,1,false)],
  ['32 x 20 PNG','#843730',32,20,png(32,20,false)],
  ['32 x 20 alpha PNG','#246060',32,20,png(32,20,true)]
];
let index=0;
function show(){
  const [name,color,w,h,url]=cases[index];
  button.disabled=true;button.style.background='#222';
  img.onload=()=>{
    if(img.naturalWidth!==w || img.naturalHeight!==h)return;
    button.disabled=false;button.style.background=color;
    button.textContent=name+' | 480 x 300';
  };
  img.src=url;
}
button.onclick=()=>{index=(index+1)%cases.length;show()};
show();
</script>"""
SCALES = {"gif": (69, 51, 119), "pixel": (20, 112, 68), "opaque": (132, 55, 48), "alpha": (36, 96, 96)}


def scaled_images(cmd, folder, check):
    red, background, half = (255, 0, 0), (32, 64, 96), (144, 32, 48)
    for case, title in SCALES.items():
        if case != "gif":
            cmd("tap 240 545")
        path = folder / (case + ".png")
        check_pixels(cmd, path, [(12, 512, title)], check, case + ".loaded", timeout=12 if case == "gif" else 3)
        pixel = read_png(path)[2]
        # Stay within the uniform bands, away from interpolation at alpha transitions.
        corners = [(x, y) for x in (2, 477) for y in (2, 297)]
        middle = [(80, 150), (240, 80), (240, 219), (399, 150)]
        for region, points, ref in (("corners", corners, background if case == "alpha" else red),
                                    ("interior", middle, half if case == "alpha" else red),
                                    ("center", [(240, 150), (305, 150)], red)):
            colors = [pixel(x, y+200)[:3] for x, y in points]
            check(case + "." + region, all(abs(a-b) <= 12 for c in colors for a, b in zip(c, ref)),
                  f"image points {points}, expected {ref}, got {colors}")


VIDEO_HTML = b"""<!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
<style>
body{margin:0;background:#222}
button{display:block;width:100%;height:68px;background:#842020;color:white;
       font:bold 19px sans-serif;border:0;appearance:none;-webkit-appearance:none}
img{display:block;width:480px;height:320px}
body>video{position:absolute;top:120px;left:24px;width:192px;height:200px;outline:8px solid white}
section{position:relative;top:28px;left:24px;width:180px;height:130px;
        transform:translateZ(0);overflow:hidden;border-radius:8px;outline:8px solid white}
section img{position:absolute;top:0;left:0}
section video{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}
aside{position:absolute;top:560px;width:100%;height:36px;background:#842020;color:white;text-align:center}
</style>
<button>Waiting for cover and video error</button>
<img src="data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='480' height='320'%3E%3Cpath fill='%23b04828' d='M0 0h240v320H0z'/%3E%3Cpath fill='%23209070' d='M240 0h240v320H240z'/%3E%3C/svg%3E">
<video muted playsinline preload=auto></video>
<section><img><video playsinline muted autoplay></video></section>
<aside>Waiting for autoplay failure</aside>
<script>
const button=document.querySelector('button'), video=document.querySelector('video');
const cover=document.querySelector('img');
const box=document.querySelector('section'), image=box.querySelector('img');
const auto=box.querySelector('video'), marker=document.querySelector('aside');
let autoFailed=false;
function autoplayReady(){
  if(!autoFailed || !image.naturalWidth || !auto.error || auto.readyState!==0)return;
  marker.style.background='#453377';
  marker.textContent='Autoplay failed | No frame';
}
image.onload=autoplayReady;
image.src=cover.src;
auto.onerror=()=>{autoFailed=true;autoplayReady()};
auto.src='/autoplay.mp4';
let failed=false;
function ready(){
  if(!failed || !cover.naturalWidth || !video.error || video.readyState!==0)return;
  button.style.background='#453377';
  button.textContent='Video failed | Move';
  button.onclick=()=>{
    video.style.left='264px';
    box.style.left='264px';
    image.style.left='-240px';
    button.style.background='#147044';
    button.textContent='Video failed | Remove';
    button.onclick=()=>{
      video.remove();auto.remove();box.style.outline='none';
      button.style.background='#246060';button.textContent='Cover only';
    };
  };
}
cover.onload=ready;
video.onerror=()=>{failed=true;ready()};
video.src='/missing.mp4';
video.load();
</script>"""


def tls_resources(cmd, folder, check):
    log = folder / "engine.log"
    server = folder / "tls/requests.log"

    def complete(text):
        hits = server.read_text()
        return all(f"adapter-tls error {host}.apksim.test" in text or f"{host}.apksim.test GET /pixel" in hits
                   for host in ("web", "bad"))

    text = wait_for(lambda: log.read_text(errors="replace"), complete, 42)
    check("provider", "adapter-tls app provider first" in text, "app provider was not selected")
    if not complete(text):
        raise RuntimeError("TLS resources did not finish, see engine.log and tls/requests.log")
    # Keep the probes away from the native broken-image glyph.
    check_pixels(cmd, folder / "tls.png", [(80, 150, (255, 0, 0))], check, "trusted", timeout=5)
    check_pixels(cmd, folder / "tls-error.png", [(80, 450, (32, 176, 96))], check, "errorPaint", timeout=5)
    requests = server.read_text()
    text = log.read_text(errors="replace")
    check("isolated", "adapter-tls app verifier invoked" not in text and "adapter-tls retained true" in text,
          "WebView used app trust or the app lost its provider")
    check("served", "https web.apksim.test GET /pixel" in requests, "trusted image was not requested")
    check("rejected", "adapter-tls error bad.apksim.test -11" in text
          and "bad.apksim.test GET /pixel" not in requests, "expected TLS rejection before HTTP")


def inspect_video(cmd, folder, check):
    red, green, white = (176, 72, 40), (32, 144, 112), (255, 255, 255)
    for stage, title in (("failed", (69, 51, 119)), ("moved", (20, 112, 68)), ("removed", (36, 96, 96))):
        if stage != "failed":
            cmd("tap 240 234")
        path = folder / (stage + ".png")
        # The outline moves with the failed element. The image must stay visible under it.
        probes = [(12, 212, title), (20, 400, white if stage == "failed" else red),
                  (260, 400, white if stage == "moved" else green)]
        check_pixels(cmd, path, probes, check, stage, timeout=12 if stage == "failed" else 3)
        # Check that same frame. A later repaint could hide the initial black rectangle.
        pixel = read_png(path)[2]
        colors = [pixel(x, y)[:3] for x in (52, 188, 292, 428) for y in (350, 490)]
        expected = [red] * 4 + [green] * 4
        check(stage + ".cover", all(abs(a-b) <= 12 for c, ref in zip(colors, expected) for a, b in zip(c, ref)),
              f"expected {expected}, got {colors}")
        x = 24 if stage == "failed" else 264
        path = folder / ("autoplay-" + stage + ".png")
        probes = [(12, 772, (69, 51, 119)), (x-4, 680, white if stage != "removed" else (34, 34, 34))]
        check_pixels(cmd, path, probes, check, stage + ".autoplay", timeout=10 if stage == "failed" else 3)
        pixel = read_png(path)[2]
        colors = [pixel(x+dx, y)[:3] for dx in (24, 156) for y in (640, 722)]
        ref = red if stage == "failed" else green
        check(stage + ".image", all(abs(a-b) <= 12 for c in colors for a, b in zip(c, ref)),
              f"expected {ref} under autoplay, got {colors}")
    media = folder / "media.log"
    requests = media.read_text() if media.exists() else ""
    check("autoplay404", bool(re.search(r"^(GET|HEAD) /autoplay\.mp4 404$", requests, re.M)), requests)


MASK_HTML = b"""<!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
<style>
body{margin:0;color:white;background:#423d37;font:18px sans-serif}
button{display:block;width:100%;height:68px;border:0;background:#453377;color:white;
       font:bold 20px sans-serif;appearance:none;-webkit-appearance:none}
section{height:124px;position:relative;line-height:124px;padding-left:16px}
i{position:absolute;left:168px;top:14px;width:264px;height:96px;padding:18px;
  box-sizing:border-box;background:rgba(255,255,255,.48)}
.clear{-webkit-mask:linear-gradient(transparent,transparent);mask:linear-gradient(transparent,transparent)}
.solid{-webkit-mask:linear-gradient(white,white);mask:linear-gradient(white,white)}
.ring{-webkit-mask:linear-gradient(white,white) content-box,linear-gradient(white,white);
      mask:linear-gradient(white,white) content-box,linear-gradient(white,white);
      -webkit-mask-composite:xor;mask-composite:exclude}
.again button{background:#147044}.again i{left:200px}
article,.compact>section{display:none}
.compact article{display:block;margin:30px 48px;line-height:21px}
.compact button{background:#843730}.compact.again button{background:#246060}
article section,article i{width:115px;height:61px;padding:0;border-radius:7px;overflow:hidden}
article section{margin:14px 0 42px}
article .layer{transform:translateZ(0)}
article i{left:0;top:0;padding:1px;
  background:linear-gradient(rgba(255,255,255,.48),rgba(255,255,255,.48));
  -webkit-mask:linear-gradient(white,white) content-box,linear-gradient(white,white) border-box;
  mask:linear-gradient(white,white) content-box,linear-gradient(white,white) border-box;
  -webkit-mask-composite:xor;mask-composite:exclude}
article .tiles{
  -webkit-mask:linear-gradient(to right,white 50%,transparent 50%) 0 0/12px 100% repeat-x;
  mask:linear-gradient(to right,white 50%,transparent 50%) 0 0/12px 100% repeat-x}
.compact.again article{margin-left:80px}.compact.again i{left:0}
</style>
<button onclick="let next=document.body.className==='again';
 document.body.className=next?'compact':document.body.className+' again';
 document.body.className=document.body.className.trim();
 this.textContent=next?'Rounded masks | Tap to repaint':'CSS masks | Repainted'">
CSS masks | 48% white | Tap to repaint</button>
<section>No mask<i></i></section>
<section>Transparent<i class=clear></i></section>
<section>Opaque<i class=solid></i></section>
<section>XOR / exclude<i class=ring></i></section>
<article>Rounded clip | No transform
<section><i></i></section>
Rounded clip | Tap to change mask
<section class=layer onclick="const striped=this.firstElementChild.classList.toggle('tiles');
 const button=document.querySelector('button');
 button.style.background=striped?'#453377':'#147044';
 button.textContent=striped?'Repeating stripes | 12 px':'Rounded exclusion restored'"><i></i></section>
Repeating mask | 12 px
<section class=layer><i class=tiles></i></section></article>"""
MASK_STAGES = ("initial", "idle", "repaint")
MASK_CASES = ("reference", "transparent", "opaque", "exclude", "rounded", "transformed", "tiles")


def inspect_masks(cmd, folder, check):
    dark = (66, 61, 55)
    blend = tuple(round(v * .52 + 255 * .48) for v in dark)
    baseline = {}

    def near(pixel, expected, tolerance=8):
        return all(abs(v-ref) <= tolerance for v, ref in zip(pixel, expected))

    def frames(group, before, after):
        for stage in MASK_STAGES:
            moved = stage == "repaint"
            if stage == "idle":
                time.sleep(3.5)
            elif moved or group == "rounded":
                cmd("tap 240 234")
                cmd("settle 5000")
            path = folder / f"{group}-{stage}.png"

            def capture():
                cmd(f"shot {path}")
                return read_png(path)[2]

            # Use a header distinct from the Android background as a paint barrier.
            title = after if moved else before
            pixel = wait_for(capture, lambda p: near(p(12, 212), title), 12 if stage == "initial" else 3)
            yield stage, pixel, title

    def sample(stage, pixel, title, case, coords, expected):
        colors = [pixel(x, y)[:3] for x, y in coords]
        ok = near(pixel(12, 212), title) and all(near(c, ref) for c, ref in zip(colors, expected))
        if stage == "initial":
            baseline[case] = colors
        else:
            ok = ok and all(near(c, ref, 3) for c, ref in zip(colors, baseline[case]))
        check(stage + "." + case, ok,
              f"expected {expected}, initial {baseline[case]}, got {colors}, title {pixel(12, 212)[:3]}")

    for stage, pixel, title in frames("mask", (69, 51, 119), (20, 112, 68)):
        left = 200 if stage == "repaint" else 168
        for i, case in enumerate(MASK_CASES[:4]):
            y = 330 + 124*i
            coords = [(left-12, y), (left+9, y), (left+132, y), (left+132, y-39), (left+255, y)]
            edge = dark if case == "transparent" else blend
            center = dark if case in ("transparent", "exclude") else blend
            sample(stage, pixel, title, case, coords, [dark, edge, center, edge, edge])

    def stripe_points(x, y):
        return [(x + period*12 + offset, y) for period in (0, 2, 8) for offset in (3, 9)]

    for stage, pixel, title in frames("rounded", (132, 55, 48), (36, 96, 96)):
        x = 80 if stage == "repaint" else 48
        for index, case in enumerate(MASK_CASES[4:6]):
            y = 333 + 138*index
            coords = [(x, y), (x, y+30), (x+57, y+30), (x+114, y+30), (x+57, y+60)]
            sample(stage, pixel, title, case, coords, [dark, blend, dark, blend, blend])
        # Sample both halves of the first tile, two periods later and near the far edge.
        sample(stage, pixel, title, "tiles", stripe_points(x, 639), [blend, dark] * 3)

    # Keep the transformed element and its geometry, changing only its mask class.
    points = stripe_points(80, 501)
    for case, title, expected in (("switch.tiles", (69, 51, 119), [blend, dark] * 3),
                                  ("switch.restore", (20, 112, 68), [dark] * 6)):
        cmd("tap 137 501")
        probes = [(12, 212, title)] + [(x, y, ref) for (x, y), ref in zip(points, expected)]
        if case == "switch.restore":
            probes.extend([(80, 501, blend), (194, 501, blend), (137, 501, dark)])
        check_pixels(cmd, folder / (case + ".png"), probes, check, case)


MIXED_HTML = b"""<!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
<style>
body{margin:0;background:#eef2f6;font:22px sans-serif}
header{height:100px;line-height:100px;padding-left:20px}
canvas{display:block}
button{width:240px;height:100px;border:0;background:#236598;color:white;font:20px sans-serif;
       appearance:none;-webkit-appearance:none}
</style>
<header>Reading progress</header>
<canvas width=480 height=160></canvas>
<button onclick="this.textContent='Left opened'">Open left</button><button
 onclick="this.textContent='Right opened'">Open right</button>
<script>
const c=document.querySelector('canvas').getContext('2d');
c.fillStyle='#184878';c.fillRect(0,0,240,160);
c.fillStyle='#206848';c.fillRect(240,0,240,160);
c.fillStyle='white';c.font='bold 26px sans-serif';
c.fillText('Chapter 12',24,88);c.fillText('Chapter 34',264,88);
</script>"""


def mixed_page(cmd, folder, check):
    def node(x, y):
        return json.loads(cmd(f"ui at {x} {y}")).get("node") or {}

    web = wait_for(lambda: node(80, 250), lambda item: item.get("webView"), 15)
    if not web.get("webView"):
        raise RuntimeError("missing article WebView")
    query = "ui web " + web["id"] + " frame"

    def items():
        return {item["text"]: item for item in json.loads(cmd(query)).get("items", [])}

    first = wait_for(items, lambda nodes: "Open left" in nodes)
    cover = node(360, 510)
    check("article", "Reading progress" in first and first.get("Open left", {}).get("clickable")
          and cover.get("text") == "Show right side", f"items {list(first)}, overlay {cover.get('text')}")

    def capture(stage, right):
        path = folder / (stage + ".png")
        check_pixels(cmd, path, [(10, 310, (24, 72, 120)), (250, 310, right)], check, stage)
        pixel = read_png(path)[2]
        # Text ink, not just the canvas background. No OCR or font-specific glyph shapes.
        def ink(start):
            return sum(min(pixel(x, y)[:3]) > 220 for x in range(start+12, start+212) for y in range(346, 405))
        left_ink, right_ink = ink(0), ink(240)
        check(stage + ".ink", left_ink > 100 and (right_ink > 100 if stage == "revealed" else right_ink == 0),
              f"white pixels left/right {left_ink}/{right_ink}")
        return json.loads(cmd("ui hits 120 380 360 380 120 510 360 510"))["ids"]

    before = capture("covered", (128, 48, 112))
    check("targets", before == [web["id"], cover.get("id")] * 2 and cover.get("id") != web["id"],
          f"frontmost IDs {before}")
    cmd("tap 120 510")
    left = wait_for(items, lambda nodes: "Left opened" in nodes, 3)
    cmd("tap 360 510")
    wait_for(lambda: node(360, 510), lambda n: n.get("id") == web["id"], 3)
    after = capture("revealed", (32, 104, 72))
    exposed = items()
    check("dismiss", "Left opened" in left and "Open right" in exposed and after == [web["id"]] * 4,
          f"frontmost IDs {after}, items {list(exposed)}")
    cmd("tap 360 510")
    tapped = wait_for(items, lambda nodes: "Right opened" in nodes, 3)
    check("open", {"Left opened", "Right opened"}.issubset(tapped), f"items {list(tapped)}")


INSPECT = ("visible", "occlusion", "clipping", "fields", "stable", "tap", "document")
INSPECT_HTML = b"""<!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
<style>
body{margin:0;background:#eef2f6;font:18px sans-serif}
button,input,section,aside{display:block;width:320px;height:60px;box-sizing:border-box}
section{position:relative}aside{position:absolute;inset:0;background:#184878;color:white}
</style>
<button aria-selected="true" onclick="this.textContent='Opened'">Open notes</button>
<p>Visible notes</p>
<input type=search placeholder="Find notes" value="FixtureQuery42">
<input type=password placeholder="ExcludedPin" value="FixturePin42">
<section><button>CoveredItem</button><aside>Visible cover</aside></section>
<section>ParentBehindChild<aside>Visible child</aside></section>
<div style="width:60px;overflow:hidden;white-space:nowrap">Preview only ClippedSuffix</div>
<button hidden style="display:none">HiddenItem</button>
<iframe srcdoc="<button>ChildItem</button>"></iframe>"""


def inspect_web(cmd, folder, check):
    def host():
        return json.loads(cmd("ui at 120 240")).get("node") or {}

    def items(page):
        return {item.get("text"): item for item in page.get("items", [])}

    view = wait_for(host, lambda n: n.get("webView"), 15)
    if not view.get("webView"):
        raise RuntimeError("missing WebView at article position")
    query = "ui web " + view["id"]
    first = wait_for(lambda: json.loads(cmd(query)), lambda p: "Open notes" in items(p))
    button = items(first).get("Open notes", {})
    check("visible", bool(button.get("clickable") and button.get("selected")
                          and "Visible notes" in items(first)), "missing selected button or visible text")
    if not button or not first.get("page"):
        return
    # A structure read and repeated frame barriers must keep document-local IDs.
    pages = [first] + [json.loads(cmd(query + suffix)) for suffix in (" frame", " frame", "")]
    check("stable", button.get("id") is not None and all(
        p.get("page") == first["page"] and items(p).get("Open notes", {}).get("id") == button["id"]
        for p in pages), "repeated inspection changed the page or button identity")
    cmd(f"shot {folder / 'inspect.png'}")
    check("occlusion", all({"Visible cover", "Visible child"}.issubset(items(p)) and not any(
        text in json.dumps(p) for text in ("CoveredItem", "HiddenItem", "ChildItem", "ParentBehindChild"))
        for p in pages),
        "hidden, covered or child content exposed, or cover missing")
    check("clipping", all("ClippedSuffix" not in json.dumps(p) for p in pages),
          "text outside the 60px overflow clip exposed, compare inspect.png and commands.log")
    check("fields", all(items(p).get("Find notes", {}).get("field")
                        and sum(bool(i.get("field")) for i in p["items"]) == 1
                        and not any(s in json.dumps(p) for s in ("ExcludedPin", "FixturePin42", "FixtureQuery42"))
                        for p in pages), "expected only search placeholder and no field values")
    x, y, r, b = view["bounds"]
    l, t, right, bottom = button["box"]
    cmd(f"tap {x + int((l+right)*(r-x)/(2*first['width']))} {y + int((t+bottom)*(b-y)/(2*first['height']))}")
    tapped = wait_for(lambda: json.loads(cmd(query)), lambda p: "Opened" in items(p), 3)
    check("tap", tapped.get("page") == first["page"] and "Opened" in items(tapped),
          "tap after repeated frame reads did not change the button")
    cmd("tap 100 50")
    replaced = wait_for(lambda: json.loads(cmd(query + " frame")), lambda p: "New notes" in items(p), 5)
    # A local ID may be reused. Its page and ID pair must be new.
    check("document", bool(replaced.get("page") and replaced["page"] != first["page"]
                           and "New notes" in items(replaced)
                           and not {"Open notes", "Opened", "Visible notes"}.intersection(items(replaced))),
          "old document identity or contents survived replacement")


@contextmanager
def loopback(cross=False, document=None, folder=None):
    pending = threading.Event()
    release = threading.Event()

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_GET(self):
            if self.path == "/pending":
                pending.set()
                release.wait(45)
                pending.clear()
                return
            status = HTTP_ERRORS.get(self.path[1:], (None, None, 200))[2]
            body = b"error"
            if self.path in ("/missing.mp4", "/autoplay.mp4"):
                self.send_error(404, "Missing fixture video")
                if folder is not None:
                    with (folder / "media.log").open("a") as trace:
                        print(self.command, self.path, 404, file=trace)
                return
            if document is not None and self.path in ("/main", "/next"):
                status = 200
                body = document if self.path == "/main" else b"<!doctype html><button>New notes</button>"
            elif cross and self.path == "/reader" and self.server is server:
                body = reader_page(child, origin)
            elif cross and self.path == "/article" and self.server is peer:
                body = reader_page(None, origin)
            elif self.path == "/main":
                body = (b'<!doctype html><style>body{background:#8040b0}'
                        b'main{position:fixed;left:10%;right:10%;top:40%;bottom:10%;background:#e04030}</style>'
                        b'<main></main><iframe src="/frame"></iframe><img src="/image">'
                        b'<img src="/pending"><script>fetch("/fetch",{method:"POST"})</script>')
            elif self.path == "/next":
                # A bound, non-listening TCP socket times out on macOS. Close
                # it just before navigation and verify the actual OS response.
                with socket.socket() as reserved:
                    reserved.bind(("127.0.0.1", 0))
                    address = reserved.getsockname()
                with socket.socket() as client:
                    client.settimeout(1)
                    if client.connect_ex(address) != errno.ECONNREFUSED:
                        self.send_error(500, "No loopback refusal")
                        return
                body = (f'<!doctype html><body style="background:#20b060">'
                        f'<img src="http://127.0.0.1:{address[1]}/refused">').encode()
            self.send_response(status)
            self.send_header("Content-Type", "text/html")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_HEAD(self):
            if self.path in ("/missing.mp4", "/autoplay.mp4"):
                self.do_GET()
            else:
                self.send_error(405)

        do_POST = do_GET

    def bind():
        return ThreadingHTTPServer(("127.0.0.1", 0), Handler)

    with bind() as server, (bind() if cross else nullcontext()) as peer:
        origin = f"http://127.0.0.1:{server.server_port}"
        if cross:
            child = f"http://127.0.0.1:{peer.server_port}"
        workers = [threading.Thread(target=s.serve_forever, daemon=True) for s in (server, peer) if s]
        for worker in workers:
            worker.start()
        try:
            yield origin, pending
        finally:
            release.set()
            server.shutdown()
            if peer:
                peer.shutdown()
            for worker in workers:
                worker.join()


def cross_reader(cmd, folder, check):
    def state():
        match = re.search(r"reading cross (\d+)/(\d+)/(\d+)", cmd("nodes"))
        return tuple(map(int, match.groups())) if match else None

    def expect(stage, test):
        value = wait_for(state, lambda s: s and test(*s), 15 if stage == "ready" else 3)
        check(stage, bool(value and test(*value)), f"expanded/childY/outerY={value}")
        return value

    if expect("ready", lambda a, y, outer: (a, y, outer) == (0, 0, 0)) != (0, 0, 0):
        return
    cmd("tap 180 120")
    if expect("expand", lambda a, y, outer: (a, y, outer) == (1, 0, 0)) != (1, 0, 0):
        return
    def motion(stage, command, target, expected):
        cmd(command)
        cmd("settle 5000")
        position = expect(stage, lambda a, y, outer: a and target(y) and outer == 0)
        path = folder / f"cross-{stage}.png"
        def marker():
            cmd(f"shot {path}")
            return read_png(path)[2](460, 100)[:3]
        def matches(color):
            return all(abs(a-b) <= 12 for a, b in zip(color, expected))
        color = wait_for(marker, matches, 2)
        check(stage + ".marker", matches(color), str(color))
        return position

    green, blue = (32, 176, 96), (24, 72, 120)
    up = motion("up", "swipe 240 660 240 200 450", lambda y: y > 200, green)
    down = motion("down", "swipe 240 200 240 660 450", lambda y: up and up[1] > 200 and y == 0, blue)
    if down == (1, 0, 0):
        wheel = motion("wheelDown", "wheel 240 400 -6", lambda y: y > 200, green)
        motion("wheelUp", "wheel 240 400 6", lambda y: wheel and wheel[1] > 200 and y == 0, blue)


def http_callbacks(cmd, log, pending, check):
    def events():
        return re.findall(r"adapter-http (\w+ /\w+ \w+ \w+ -?\d+)", log.read_text(errors="replace"))

    if not pending.wait(12):
        raise RuntimeError("WebView did not request pending image")
    folder = log.parent
    probes = [(100, 500, (224, 64, 48)), (380, 680, (224, 64, 48)), (24, 620, (128, 64, 176))]
    check_pixels(cmd, folder / "pending.png", probes, check, "firstPaint", 5)
    wait_for(events, lambda rows: len([r for r in rows if r.startswith("http ")]) >= 4)
    if not pending.is_set():
        raise RuntimeError("pending image handler expired before replacement")
    cmd("tap 100 50")
    nodes = wait_for(lambda: cmd("nodes"), lambda n: "Replacement finished" in n)
    check("replace", "Replacement finished" in nodes, "second document did not finish")
    wait_for(events, lambda rows: any("/refused " in r for r in rows))
    cmd("settle 5000")
    check_pixels(cmd, folder / "replacement.png", [(x, y, (32, 176, 96)) for x, y, _ in probes],
                 check, "replacedPaint", 5)
    rows = events()
    for name, (method, main, status) in HTTP_ERRORS.items():
        observed = [r for r in rows if f" /{name} " in r]
        check(name, observed == [f"http /{name} {method} {main} {status}"], str(observed))
    check("cancel", not any("/pending " in r for r in rows), str(rows))
    check("refused", [r for r in rows if "/refused " in r] == ["network /refused GET false -6"], str(rows))


def pacing(cmd, folder, check):
    def output():
        return (folder / "engine.log").read_text(errors="replace")

    if "adapter-pace READY" not in wait_for(output, lambda log: "adapter-pace READY" in log, 22):
        raise RuntimeError("native pacing worker did not become ready")
    cmd("tap 120 300")
    log = wait_for(output, lambda text: "adapter-pace DONE" in text, 10)
    if "adapter-pace DONE" not in log:
        raise RuntimeError("pacing worker did not finish after input")
    samples = {key: (int(cpu), int(wall), int(gap)) for key, cpu, wall, gap in
               re.findall(r"adapter-pace (\w+) (\d+) (\d+) (\d+)", log)}
    if set(samples) != {"hostStart", "host", "guestStart", "idle", "input", "resume"}:
        raise RuntimeError("incomplete pacing samples")
    ratio = {key: cpu / wall for key, (cpu, wall, gap) in samples.items()}
    pause = re.search(r"adapter-pace DONE (\d+)", log)
    if not pause or int(pause[1]) < 90_000_000:
        raise RuntimeError("missing 90 ms pause")
    (folder / "pacing.json").write_text(json.dumps(
        dict(cpu_wall_gap_ns=samples, utilization=ratio, pause_ns=int(pause[1])), indent=2))
    summary = " ".join(f"{k}={v:.1%}" for k, v in ratio.items())
    print(summary, flush=True)
    check("tap", "Tapped" in cmd("nodes"), "tap not delivered")
    # The engine cannot classify without one busy second. Scheduling gaps
    # also release a worker, so a loaded host cannot certify this transition.
    if min(ratio["hostStart"], ratio["guestStart"]) < .8 or any(
            gap >= 50_000_000 for cpu, wall, gap in samples.values()):
        check("idle", None, "insufficient uninterrupted CPU for classification: " + summary)
        return
    check("host", ratio["host"] > ratio["hostStart"] / 2, summary)
    check("idle", ratio["idle"] < ratio["guestStart"] / 3, summary)
    check("input", 2 * ratio["idle"] < ratio["input"] < ratio["host"] * .75, summary)
    check("resume", ratio["resume"] > max(2 * ratio["input"], ratio["guestStart"] / 2), summary)


STREAM = ("crop", "reduced", "jpeg", "reconnect", "released", "restore", "replay")


@contextmanager
def frame_stream(port, token, request):
    with socket.create_connection(("127.0.0.1", port), timeout=8) as sock, sock.makefile("rb") as reader:
        sock.sendall(f"auth {token}\n".encode())
        if reader.readline().strip() != b"ok":
            raise RuntimeError("stream authentication failed")
        sock.sendall(f"stream 80 {request}\n".encode())
        answer = reader.readline().strip()
        if answer not in (b"ok stream jpeg", b"ok stream h264"):
            raise RuntimeError(f"unexpected stream response {answer!r}")

        def frame():
            size = int.from_bytes(reader.read(4), "big")
            if not 20 < size <= 4 << 20:
                raise RuntimeError(f"bad frame length {size}")
            data = reader.read(size)
            if len(data) != size:
                raise RuntimeError("truncated stream frame")
            return struct.unpack_from(">II", data), data[20:]

        yield sock, answer, frame


def stream_reader(cmd, folder, port, token, check):
    nodes = wait_for(lambda: cmd("nodes"), lambda s: "Weekly goals" in s, 15)
    if "Weekly goals" not in nodes:
        raise RuntimeError("reader fixture did not appear")
    cmd("settle 5000")
    shot = folder / "reader.png"
    cmd(f"shot {shot}")
    w, h, channels, rows = read_rows(shot)
    if (w, h) != (461, 1003):
        raise RuntimeError(f"unexpected device size {w}x{h}")
    full = (460, 1002)
    small = (w << 16 | 230, h << 16 | 500)

    @contextmanager
    def jpeg(name):
        with frame_stream(port, token, "jpeg") as (_, answer, receive):
            size, data = receive()
            (folder / (name + ".jpg")).write_bytes(data)
            if answer != b"ok stream jpeg" or size != (w, h) or not (
                    data.startswith(b"\xff\xd8") and data.endswith(b"\xff\xd9")):
                raise RuntimeError(f"invalid JPEG stream {answer!r} {size}")
            yield data

    with frame_stream(port, token, "h264 4000 still") as (video, answer, receive):
        if answer != b"ok stream h264":
            check("crop", None, "H.264 encoder unavailable")
            return

        def still(stage, size):
            deadline = time.monotonic() + 8
            key = False
            while time.monotonic() < deadline:
                try:
                    header, data = receive()
                except socket.timeout as error:
                    raise RuntimeError(f"{stage}: timeout waiting for key and still at {size}") from error
                if header != size:
                    continue
                if data[0] == 1:
                    if not data[1:].startswith((b"\0\0\1", b"\0\0\0\1")):
                        raise RuntimeError(f"{stage}: expected Annex B keyframe")
                    key = True
                if key and data[0] == 2:
                    path = folder / (stage + ".png")
                    path.write_bytes(data[1:])
                    return path
            raise RuntimeError(f"{stage}: no keyframe followed by still at {size}")

        first = still("crop", full)
        sw, sh, bpp, captured = read_rows(first)
        check("crop", (sw, sh) == full and all(
            all(line[c::bpp] == rows[y][c:sw*channels:channels] for c in range(3))
            for y, line in enumerate(captured)),
            "still differs from reader.png without the last row and column")
        with jpeg("first") as original:
            video.sendall(b"viewport 230 500\n")
        video.sendall(b"key\n")
        reduced = still("reduced", small)
        check("reduced", read_rows(reduced)[:2] == (230, 500), "wrong viewport after JPEG left")
        with jpeg("again") as second:
            check("jpeg", second == original, "different JPEG on reconnect")
            video.sendall(b"key\n")
            again = still("reconnect", full)
            check("reconnect", read_rows(again) == (sw, sh, bpp, captured), "full still lost on JPEG reconnect")
        released = still("released", small)
        check("released", read_rows(released) == read_rows(reduced), "wrong pixels after JPEG left again")
        video.sendall(b"viewport 0 0\n")
        restored = still("restore", full)
        check("restore", read_rows(restored) == (sw, sh, bpp, captured), "full pixels did not return")
        video.sendall(b"key\n")
        replay = still("replay", full)
        check("replay", replay.read_bytes() == first.read_bytes(), "different settled PNG after key")


def webkit_mapping(cmd, library, folder, check):
    pid = re.search(r"\bpid=(\d+)", cmd("stats"))
    if not pid:
        raise RuntimeError("stats lacks JVM PID for WebKit mapping check")
    try:
        lines = Path(f"/proc/{pid[1]}/maps").read_text(errors="replace").splitlines()
    except PermissionError:
        check("webkit.mapping", None, "JVM maps are not readable")
        return
    matches = [line for line in lines if "/libjfxwebkit.so" in line]
    info = library.stat()
    identity = (os.major(info.st_dev), os.minor(info.st_dev), info.st_ino)
    mapped = set()
    executable = False
    for line in matches:
        _, perms, _, device, inode, path = line.split(None, 5)
        major, minor = device.split(":")
        mapped.add((int(major, 16), int(minor, 16), int(inode)))
        executable |= "x" in perms
    # RELRO and data segments can be private writable mappings of a read-only file.
    (folder / "webkit-maps.txt").write_text(
        f"{library} device/inode={identity} mode={info.st_mode & 0o777:o}\n" + "\n".join(matches) + "\n")
    check("webkit.mapping", executable and mapped == {identity} and not info.st_mode & 0o222,
          "expected only the read-only module WebKit, see webkit-maps.txt")


def dex_mapping(cmd, state, folder, check):
    nodes = wait_for(lambda: cmd("nodes"), lambda s: "Weekly goals" in s, 15)
    check("reader", "Weekly goals" in nodes, "missing reader fixture content")
    cmd("settle 5000")
    cmd(f"shot {folder / 'screen.png'}")
    match = re.search(r"\bpid=(\d+)", cmd("stats"))
    if not match:
        raise RuntimeError("stats lacks process ID for DEX mapping check")
    pid = int(match[1])
    files = wait_for(lambda: list((state / "cache").glob("*/dex/*.dex")), bool, 3)
    if len(files) != 1:
        check("mapped", False, f"expected one saved DEX, got {len(files)}")
        return
    dex = files[0]
    if LINUX:
        observed = [line for line in Path(f"/proc/{pid}/maps").read_text().splitlines()
                    if line.endswith(" " + str(dex))]
    else:
        result = subprocess.run(["lsof", "-a", "-p", str(pid), "-Ff", "--", str(dex)],
                                capture_output=True, text=True, timeout=5)
        observed = result.stdout.splitlines()
        if result.returncode and result.stderr:
            raise RuntimeError("DEX mapping inspection failed: " + result.stderr.strip())
    (folder / "mapping.txt").write_text("\n".join(observed) + "\n")
    check("mapped", bool(observed) if LINUX else "ftxt" in observed, "see mapping.txt")


def dex_cache(args, folder, apk, check):
    with zipfile.ZipFile(apk) as source:
        if source.getinfo("classes.dex").compress_type != zipfile.ZIP_DEFLATED:
            raise ValueError("reader fixture needs compressed classes.dex")
        expected = source.read("classes.dex")
    state = folder / "state"
    state.mkdir()
    snapshots = []
    for phase in ("cold", "warm"):
        run = folder / phase
        run.mkdir()
        launch(args, run, apk, False, False, False,
               lambda k, ok, why: check(phase + "." + k, ok, why), dex_home=state)
        files = list((state / "cache").glob("*/dex/*.dex"))
        valid = len(files) == 1 and files[0].read_bytes() == expected
        check(phase + ".cache", valid, "expected original classes.dex in private cache")
        if not valid:
            return
        stat = files[0].stat()
        snapshots.append((files[0], stat.st_ino, stat.st_mtime_ns))
    check("reuse", snapshots[0] == snapshots[1], "DEX replaced or rewritten")
    cold, warm = folder / "cold", folder / "warm"
    image = read_rows(cold / "screen.png")
    check("pixels", image == read_rows(warm / "screen.png") and len(set(map(bytes, image[3]))) > 1,
          "blank or different reader screenshots")
    profile = (cold / "profile.txt").read_text()
    check("profile", "Ldev/apksim/readerfixture/MainActivity;->onCreate(" in profile
          and profile == (warm / "profile.txt").read_text(), "missing activity or different profiles")


def launch(args, folder, apk, guest, page, window, check, private=False, archive=None, http=None, scroll=False,
           dex_home=None, queue=False, web_probe=None, floating=False, watch=None, webkit=None, tls=None,
           fx_cache=None):
    env = {k: v for k, v in os.environ.items() if not k.startswith("APKSIM_") or
           k in ("APKSIM_JAVA", "APKSIM_OPENJFX", "APKSIM_GLES_DIR")}
    state = dex_home or folder / "state"
    if not dex_home:
        state.mkdir()
    env.update(APKSIM_HOME=str(state), APKSIM_STANDBY="0", APKSIM_NO_TRAIN="1",
               APKSIM_NO_DEFAULTS="1", APKSIM_NO_PIN="1",
               APKSIM_NO_CORE="1", XDG_CACHE_HOME=str(state / "cache-home"))
    if guest:
        env["APKSIM_ARM64_BRIDGE"] = str(args.bridge)
    if not page:
        env.pop("APKSIM_OPENJFX", None)
    token = secrets.token_hex(20)
    key = folder / "control.key"
    key.write_text(token)
    stream = apk.name == "reader-fixture.apk" and not dex_home
    device = "461x1003px@160dpi" if stream else "480x800px@160dpi"
    argv = [str(args.engine), "--control", "auto", "--control-token-file", str(key),
            "--device", device, "--status-bar", "off", "--nav-bar", "off",
            "--no-autofill", "--timeout", "60", "--jvm", "-Duser.home=" + str(state)]
    argv += ["--window", "background"] if window else ["--headless"]
    if dex_home:
        argv += ["--record-profile", str(folder / "profile.txt")]
    if watch:
        argv += ["--activity", "dev.apksim.adapterfixture/.WatchdogActivity", "--anr-timeout", "2",
                 "--jvm", "-Dadapter.block=" + str(watch != "pause").lower()]
    elif private:
        argv.insert(0, str(args.engine.parent / "scripts/linux-bridge-root.sh"))
        argv += ["--activity", "dev.apksim.adapterfixture/.PrivateRootActivity"]
    elif queue:
        argv += ["--activity", "dev.apksim.adapterfixture/.QueueActivity"]
    elif folder.name == "framework.heap":
        if "APKSIM_HEAP_TRIM" in os.environ:
            env["APKSIM_HEAP_TRIM"] = os.environ["APKSIM_HEAP_TRIM"]
        argv += ["--activity", "dev.apksim.adapterfixture/.HeapActivity", "--jvm", "-Xlog:gc",
                 "--jvm", "-Dapksim.heapTrim.log=true"]
    elif floating:
        argv += ["--activity", "dev.apksim.adapterfixture/.WheelActivity"]
    elif folder.name == "framework.nested":
        argv += ["--jvm", "-Dadapter.nested=true"]
    elif apk.name == "framework.apk":
        argv += ["--debug", "127.0.0.1:0", "--gles", "on"]
    elif apk.name == "profile.apk":
        env["APKSIM_TRACE_WORKERS"] = "1"
        argv += ["--activity", "dev.apksim.adapterfixture/.ProfileActivity",
                 "--jvm", "-Dadapter.pacing=true", "--jvm", "-Dapksim.idlePacing=true"]
    cross = scroll and http is not None
    if tls:
        argv += ["--activity", "dev.apksim.adapterfixture/.TlsActivity", *tls]
    elif page:
        activity = "ScrollActivity" if scroll else "PageActivity"
        argv += ["--activity", "dev.apksim.adapterfixture/." + activity]
        if web_probe is mixed_page:
            argv += ["--jvm", "-Dadapter.mixed=true"]
    if window and page:
        argv += ["--jvm", "-Dadapter.damage=true", "--jvm", "-Dapksim.heapTrim.log=true"]
    if http:
        argv += ["--jvm", "-Dadapter.http=" + http[0]]
    if archive:
        argv += ["--jvm", f"-Xlog:class+load=info:file={state}/classes.log"]
    if fx_cache:
        argv += ["--jvm", f"-Djavafx.cachedir={fx_cache}"]
    argv.append(str(apk))
    log = folder / "engine.log"
    with log.open("w") as out, (folder / "commands.log").open("w") as trace:
        print(argv, file=trace, flush=True)
        app = subprocess.Popen(argv, env=env, cwd=args.engine.parent if archive else folder,
                               stdout=out, stderr=subprocess.STDOUT)
        try:
            port = wait_for(lambda: re.search(r"\[apksim\] control port (\d+)", log.read_text(errors="replace")),
                            lambda m: m or app.poll() is not None, 30)
            if not port:
                raise RuntimeError(f"no control port, exit={app.poll()}")
            with socket.create_connection(("127.0.0.1", int(port[1])), timeout=12) as sock, \
                    sock.makefile("rw", encoding="utf-8") as channel:
                channel.write("auth " + token + "\n")
                channel.flush()
                if channel.readline().strip() != "ok":
                    raise RuntimeError("control authentication failed")

                def cmd(line):
                    print(">", line, file=trace, flush=True)
                    channel.write(line + "\n")
                    channel.flush()
                    raw = channel.readline()
                    reply = raw.strip()
                    print(reply, file=trace, flush=True)
                    if not raw or reply.startswith("error:"):
                        raise RuntimeError(f"{line}: {reply or 'EOF'}")
                    return reply

                expected_exit = 0
                try:
                    if watch:
                        expected_exit = watchdog(cmd, app, folder, watch, check) or 0
                    elif stream:
                        stream_reader(cmd, folder, int(port[1]), token, check)
                    elif dex_home:
                        dex_mapping(cmd, state, folder, check)
                    elif apk.name == "profile.apk":
                        pacing(cmd, folder, check)
                    elif cross:
                        cross_reader(cmd, folder, check)
                    elif scroll:
                        reading(cmd, folder, check)
                    elif tls:
                        tls_resources(cmd, folder, check)
                    elif web_probe:
                        web_probe(cmd, folder, check)
                    elif http:
                        http_callbacks(cmd, log, http[1], check)
                    elif private:
                        private_root(cmd, check)
                    elif queue:
                        queues(cmd, check)
                    elif folder.name == "framework.heap":
                        heap_animation(cmd, folder, check)
                    elif floating:
                        window_wheel(cmd, folder, check)
                    elif folder.name == "framework.nested":
                        nested_pager(cmd, folder, check)
                    elif apk.name == "pager.apk":
                        pager_motion(cmd, folder, check, folder.name == "framework.snap")
                    elif apk.name == "framework.apk":
                        framework(cmd, folder, check)
                    else:
                        exercise(cmd, folder, page, window, guest or not X64, check)
                    if webkit:
                        webkit_mapping(cmd, webkit, folder, check)
                finally:
                    if app.poll() is None:
                        try:
                            cmd("quit")
                        except (OSError, RuntimeError):
                            pass
            check("exit", app.wait(timeout=8) == expected_exit, f"exit={app.returncode}")
            if webkit:
                copies = list((state / ".openjfx").rglob("*.so"))
                check("webkit.cache", not copies, f"extracted libraries {copies}")
            if archive:
                loaded = (state / "classes.log").read_text(errors="replace")
                for cls in ARCHIVED:
                    sources = [line.split(" source: ", 1)[1] for line in loaded.splitlines()
                               if f"] {cls} source: " in line]
                    check(cls, bool(sources) and all(s.startswith("shared objects file") for s in sources),
                          f"{archive.name} sources={sources}")
        finally:
            if app.poll() is None:
                app.terminate()
                try:
                    app.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    app.kill()
                    app.wait()


def web_dependencies(launcher, work):
    if "--add-modules=javafx.web" not in launcher:
        return ["launcher WebView support"]
    missing = []
    fx = Path(os.getenv("APKSIM_OPENJFX", ""))
    if not fx.is_absolute() or not any(fx.glob("javafx*web*.jar")):
        missing.append("OpenJFX")
    modules = work / "javafx-modules"
    if modules.is_dir() and "--module-path=$ROOT/work/javafx-modules:" in launcher:
        for part in ("graphics", "web"):
            if not any(modules.glob(f"javafx-{part}-*-linux*.jar")):
                missing.append(f"javafx-modules/{part}")
    else:
        for jar in re.findall(r"--patch-module=javafx\.\w+=\$ROOT/work/([\w.-]+\.jar)", launcher):
            if not (work / jar).is_file():
                missing.append(jar)
    return missing


def bridge_dependencies(launcher, bridge, system):
    if not bridge or not (bridge / "lib/libdroiduin_arm64_bridge.so").is_file():
        return ["ARM64 bridge"]
    linker = "bin/arm64/linker64"
    if "scripts/linux-bridge-root.sh" not in launcher:
        return [] if (system / linker).is_file() else ["mounted /system/" + linker]
    image = bridge / "system"
    if not (image / linker).is_file():
        return ["bridge/system/" + linker]
    if system.is_dir() and system.samefile(image):
        return []
    return [] if shutil.which("bwrap") else ["bwrap"]


@contextmanager
def scenario_files(root, name, row, keep_frames):
    # Only publish evidence. Never walk the app home, TLS keys or extracted libraries.
    with tempfile.TemporaryDirectory(dir=root, prefix=".case-") as scratch:
        folder = Path(scratch) / name
        folder.mkdir()
        try:
            yield folder
        finally:
            target = root / name
            frames = keep_frames or row.get("status") != "PASS"
            for phase in ("", "cold", "warm", "tls"):
                source = folder / phase
                if not source.is_dir() or source.is_symlink():
                    continue
                for path in source.iterdir():
                    if path.is_symlink() or not path.is_file():
                        continue
                    if (path.suffix == ".log" or path.name in
                            ("mapping.txt", "webkit-maps.txt", "profile.txt", "pacing.json") or
                            (frames and path.suffix in (".png", ".jpg", ".ppm"))):
                        dest = target / phase / path.name
                        dest.parent.mkdir(parents=True, exist_ok=True)
                        path.rename(dest)
            classes = folder / "state/classes.log"
            if row.get("archive") and classes.is_file():
                target.mkdir(exist_ok=True)
                with classes.open(errors="replace") as src, (target / "classes.log").open("w") as out:
                    for line in src:
                        if any(f"] {cls} source: " in line for cls in ARCHIVED):
                            out.write(line)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apks", type=Path, nargs="?",
                        default=Path(__file__).resolve().parents[1] / "testapks/adapter-fixture")
    parser.add_argument("--engine", type=Path, default=Path(__file__).resolve().parents[1] / "apksim")
    parser.add_argument("--bridge", type=Path)
    parser.add_argument("--keep-frames", action="store_true", help="also retain screenshots of passing scenarios")
    parser.add_argument("--only", nargs="+", help="scenario IDs, e.g. native.dual web.window")
    args = parser.parse_args()
    args.engine = args.engine.resolve()
    args.apks = args.apks.resolve()
    if args.bridge:
        args.bridge = args.bridge.resolve()
    if not ((LINUX and platform.machine() in ("x86_64", "aarch64")) or
            (platform.system(), platform.machine()) == ("Darwin", "arm64")):
        parser.error("unsupported host")
    scenarios = ["native.dual", "framework", "framework.queues", "framework.wheel", "dex.cache", "stream.still"]
    scenarios += ["framework.pager", "framework.snap", "framework.nested", "framework.heap"]
    scenarios += ["watchdog.pause", "watchdog.block", "watchdog.pausedBlock"]
    if LINUX:
        scenarios.append("linux.private")
    if X64:
        scenarios += ["bridge.arm", "bridge.dual", "bridge.web", "bridge.web.window", "bridge.web.http"]
    else:
        scenarios += ["native.arm"]
    scenarios += ["web.headless", "web.window", "web.http", "web.scroll", "web.cross", "web.inspect", "web.mask", "web.video"]
    scenarios += ["web.tls", "web.mixed", "web.scale"]
    if X64:
        scenarios += ["bridge.web.scroll", "bridge.web.cross", "bridge.web.inspect", "bridge.web.mask",
                      "bridge.web.video", "bridge.web.tls", "bridge.web.mixed", "bridge.web.scale"]
    scenarios.append("native.pacing")
    if args.only and not set(args.only) <= set(scenarios):
        parser.error("available here: " + " ".join(scenarios))
    root = Path(tempfile.mkdtemp(prefix="adapter-check-")).resolve()
    print(root, flush=True)
    with tempfile.TemporaryDirectory(dir=root, prefix=".batch-") as batch:
        return run_batch(args, scenarios, root, Path(batch))


def run_batch(args, scenarios, root, batch):
    work = args.engine.parent / "work"
    launcher = args.engine.read_text(errors="replace") if LINUX and args.engine.is_file() else ""
    binaries = [args.engine, work / "apksim.jar", work / "javafx-glass.jar", work / "javafx-web.jar",
                args.apks / "arm.apk", args.apks / "dual.apk", args.apks / "framework.apk"]
    binaries += sorted((work / "runtime").glob("lib*.*"))
    archives = [p for p in (work / "framework.aot", work / "framework.jsa") if p.is_file()]
    binaries += archives
    modules = work / "javafx-modules"
    if LINUX:
        binaries += sorted(modules.glob("*.jar"))
    native_modules = sorted(modules.glob("*.so")) if LINUX else []
    split_fx = (LINUX and "--module-path=$ROOT/work/javafx-modules:" in launcher
                and (bool(native_modules) or any(modules.glob("javafx-media-*-linux*.jar"))))
    root_scripts = [args.engine.parent / "scripts" / script
                    for script in ("linux-bridge-root.sh", "linux-getprop.sh")]
    if LINUX:
        binaries += root_scripts
    if args.bridge:
        binaries += [args.bridge / "lib/libdroiduin_arm64_bridge.so"]
    results = {name: {"status": "NOT_RUN"} for name in scenarios}
    report = dict(os=platform.system(), cpu=platform.machine(), kernel=platform.release(),
                  requested_renderer=os.getenv("SDL_RENDER_DRIVER", "default"),
                  sha256={p.name: digest(p) for p in binaries}, scenarios=results)
    for library in native_modules:
        report["sha256"]["javafx-modules/" + library.name] = digest(library)
    selected = args.only or [s for s in scenarios if s != "native.pacing"]
    for name in dict.fromkeys(selected):
        guest = name.startswith("bridge.")
        page = "web" in name
        # Legacy OpenJFX extracts its own natives. Split modules must load in place.
        fx_cache = batch / "openjfx" if page and LINUX and not split_fx else None
        window = name.endswith(".window")
        archive = archives[0] if page and not window and archives else None
        webkit = modules / "libjfxwebkit.so" if split_fx and name in ("web.headless", "bridge.web") else None
        apk = args.apks / ("arm.apk" if name.endswith(".arm") or (guest and page) else "dual.apk")
        if name in ("dex.cache", "stream.still"):
            apk = Path(__file__).resolve().parents[1] / "testapks/reader-fixture/reader-fixture.apk"
            report["sha256"][apk.name] = digest(apk)
        watch = name.split(".")[1] if name.startswith("watchdog.") else None
        if watch or name in ("framework", "framework.queues", "framework.wheel", "framework.heap", "linux.private"):
            apk = args.apks / "framework.apk"
        if name == "native.pacing":
            apk = args.apks / "perf/profile.apk"
            report["sha256"][apk.name] = digest(apk)
        if name in ("framework.pager", "framework.snap", "framework.nested"):
            apk = args.apks / "pager.apk"
            report["sha256"][apk.name] = digest(apk)
        missing = [p.name for p in (apk, args.engine, work / "apksim.jar") if not p.is_file()]
        if name == "dex.cache" and not LINUX and not shutil.which("lsof"):
            missing.append("lsof")
        if guest:
            missing += bridge_dependencies(launcher, args.bridge, Path("/system"))
        if page and LINUX:
            missing += web_dependencies(launcher, work)
        if webkit and not webkit.is_file():
            missing.append("javafx-modules/libjfxwebkit.so")
        if window and LINUX and not (os.getenv("DISPLAY") or os.getenv("WAYLAND_DISPLAY")):
            missing.append("display")
        ids = ["abi", "uname", "marker", *NATIVE, "links", "selection"] if not page else [
            "font", "input", "resume",
            *(stage + "." + layer for stage in ("initial", "clicked", "restored")
              for layer in (["shot", "wshot"] if window else ["shot"]))]
        if name == "framework":
            ids = [*FRAMEWORK, "listening", "attached", "detached"]
        if name == "framework.queues":
            ids = QUEUES
        if name == "framework.heap":
            ids = ["full", "release", "live", "animation", "motion", "clicked", "responded"]
            report["heap_trim"] = os.getenv("APKSIM_HEAP_TRIM", "default")
        if name == "framework.wheel":
            ids = WINDOW_WHEEL
        if name == "framework.nested":
            ids = ["ready", *(case + suffix for case, _, _ in NESTED_PAGER for suffix in ("", ".tab", ".states"))]
        elif apk.name == "pager.apk":
            ids = ["ready"]
            for row, case, *_ in pager_steps(name == "framework.snap"):
                ids.append(case)
                if row >= 3:
                    ids.extend((case + ".tab", case + ".states"))
        if watch:
            ids = ["ready", "anr"] if watch == "block" else ["ready", "paused", "resumed", "paint"]
            if watch == "pausedBlock":
                ids = ["ready", "paused", "grace", "anr"]
            if watch != "block" and not shutil.which("ps"):
                missing.append("ps")
        if name == "stream.still":
            ids = STREAM
        if name == "linux.private":
            ids = PRIVATE
            if not shutil.which("bwrap"):
                missing.append("bwrap")
            if not root_scripts[0].is_file():
                missing.append(root_scripts[0].name)
        if name.endswith(".http"):
            ids = [*HTTP_ERRORS, "firstPaint", "replace", "replacedPaint", "cancel", "refused"]
        if name.endswith(".scroll"):
            ids = [mode + "." + stage for mode in READERS for stage in SCROLL]
            ids += ["wheel.native", "wheel.right", "wheel.web", "wheel.left"]
        cross = name.endswith(".cross")
        document = web_probe = None
        if name.endswith(".scale"):
            document, web_probe = SCALE_HTML, scaled_images
            ids = [case + "." + region for case in SCALES for region in ("loaded", "corners", "interior", "center")]
        if name.endswith(".mixed"):
            document, web_probe = MIXED_HTML, mixed_page
            ids = ["article", "covered", "covered.ink", "targets", "revealed", "revealed.ink", "dismiss", "open"]
        if name.endswith(".inspect"):
            document, web_probe = INSPECT_HTML, inspect_web
            ids = INSPECT
        if name.endswith(".mask"):
            document, web_probe = MASK_HTML, inspect_masks
            ids = [stage + "." + case for stage in MASK_STAGES for case in MASK_CASES]
            ids += ["switch.tiles", "switch.restore"]
        if name.endswith(".video"):
            document, web_probe = VIDEO_HTML, inspect_video
            ids = [stage + suffix for stage in ("failed", "moved", "removed")
                   for suffix in ("", ".cover", ".autoplay", ".image")] + ["autoplay404"]
        if name.endswith(".tls"):
            ids = ["provider", "trusted", "errorPaint", "isolated", "served", "rejected"]
            if not shutil.which("openssl"):
                missing.append("openssl")
            for fixture in ("webview-check.py", "webview-fixture.py"):
                if not Path(__file__).with_name(fixture).is_file():
                    missing.append(fixture)
        if cross:
            ids = ["ready", "expand", *(key for stage in ("up", "down", "wheelDown", "wheelUp")
                                        for key in (stage, stage + ".marker"))]
        if name == "native.pacing":
            ids = ["tap", "host", "idle", "input", "resume"]
        cases = dict.fromkeys([*ids, "exit", *(ARCHIVED if archive else ())], "NOT_RUN")
        if webkit:
            cases.update(dict.fromkeys(("webkit.mapping", "webkit.cache"), "NOT_RUN"))
        if name == "dex.cache":
            cases = dict.fromkeys([phase + "." + k for phase in ("cold", "warm")
                                   for k in ("reader", "mapped", "exit", "cache")] +
                                  ["reuse", "pixels", "profile"], "NOT_RUN")
        if window and page:
            cases.update(dict.fromkeys(["beforeIdle", "idleTrim", "wake", "recovered", "small",
                                        "large", "small.partial", "large.partial"], "NOT_RUN"))
        if window and LINUX:
            cases["renderer"] = "NOT_RUN"
        row = results[name] = dict(apk=apk.name, translated=guest, window=window, checks=cases)
        if archive:
            row["archive"] = archive.name

        def check(case, passed, reason):
            if passed is None:
                cases[case] = "BLOCKED: " + reason
            else:
                cases[case] = "PASS" if passed else "FAIL: " + reason
            print(name, case, cases[case], flush=True)

        if missing:
            row.update(status="BLOCKED", detail=missing)
        else:
            with scenario_files(root, name, row, args.keep_frames) as folder:
                try:
                    if name == "dex.cache":
                        dex_cache(args, folder, apk, check)
                    elif name.endswith(".tls"):
                        servers = runpy.run_path(str(Path(__file__).with_name("webview-check.py")))["servers"]
                        with servers(folder / "tls") as (ports, options, _):
                            if LINUX:
                                # OpenJFX's JDK HTTP client connects to the URL's port directly.
                                hosts = folder / "tls/hosts"
                                hosts.write_text("127.0.0.1 localhost web.apksim.test bad.apksim.test\n")
                                options = ["--jvm", "-Djdk.net.hosts.file=" + str(hosts),
                                           "--network-trust", str(folder / "tls/cert.pem")]
                            options += ["--jvm", f"-Dadapter.webPort={ports['https']}",
                                        "--jvm", f"-Dadapter.badPort={ports['bad']}"]
                            launch(args, folder, apk, guest, page, window, check, archive=archive, tls=options,
                                   fx_cache=fx_cache)
                    else:
                        with loopback(cross, document, folder) if cross or web_probe or name.endswith(".http") else nullcontext() as http:
                            launch(args, folder, apk, guest, page, window, check, private=name == "linux.private",
                                   archive=archive, http=http, scroll=cross or name.endswith(".scroll"),
                                   queue=name == "framework.queues", web_probe=web_probe, floating=name == "framework.wheel",
                                   watch=watch, webkit=webkit, fx_cache=fx_cache)
                    if window and LINUX:
                        log = (folder / "engine.log").read_text(errors="replace")
                        backend = re.search(r"desktop: SDL (\S+) renderer=(\S+)", log)
                        if backend:
                            row.update(display=backend[1], renderer=backend[2])
                        requested = os.getenv("SDL_RENDER_DRIVER")
                        check("renderer", backend and (not requested or backend[2] in requested.split(",")),
                              f"requested {requested or 'SDL'}, observed {row.get('renderer')}")
                    row["status"] = "PASS" if all(v == "PASS" for v in cases.values()) else "FAIL"
                    if any(v.startswith("BLOCKED:") for v in cases.values()) and not any(
                            v.startswith("FAIL:") for v in cases.values()):
                        row["status"] = "BLOCKED"
                except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired, AssertionError, zipfile.BadZipFile) as e:
                    row.update(status="ERROR", detail=str(e))
        print(name, row["status"], row.get("detail", ""), flush=True)
        (root / "results.json").write_text(json.dumps(report, indent=2) + "\n")
    states = {results[name]["status"] for name in selected}
    return 1 if states & {"FAIL", "ERROR"} else 2 if "BLOCKED" in states else 0


if __name__ == "__main__":
    raise SystemExit(main())
