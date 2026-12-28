#!/usr/bin/env python3
"""Checks that HWUI does not draw again what has not changed (HwuiPatch, rendering.md "What HWUI's CPU pipeline drew
again"), on testapks/shadow-fixture: twelve cards that never change, and a dot that moves for ever above them. Two instances
run, one with HWUI as Robolectric ships it (-Dapksim.hwui=stock), and each kind of shadow, in a hardware layer and not, must

 - look the same in both, to the pixel (below the dot);
 - stay outside the damage from the moving dot, which must move without leaving a trail;
 - as a path, reuse the kept masks when a full redraw is requested;
 - in a hardware layer, not be drawn at all once the layer is, and cost about what a layer without shadows does.

The window check reads the composited Mac or SDL display across a trip to Home and back.

    scripts/shadow-check.py [--gpu] [--stock] [--headless] [--engine PATH]     --stock checks HWUI as shipped, which fails"""
import argparse
from pathlib import Path
import os
import re
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
APK = ROOT / "testapks/shadow-fixture/shadow-fixture.apk"

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--stock", action="store_true")
parser.add_argument("--headless", action="store_true")
parser.add_argument("--gpu", action="store_true", help="compare host shader and bitmap outputs with CPU HWUI")
parser.add_argument("--engine", type=Path, default=ROOT / "apksim")
args = parser.parse_args()
LINUX = sys.platform.startswith("linux")
OUT = Path(tempfile.mkdtemp(prefix="apksim-shadow-"))
print(OUT, flush=True)
SHADOWS = ("none", "elevation", "roundrect", "path")


class Instance:
    def __init__(self, name, *options, window=False):
        self.log = OUT / f"{name}.log"
        env = dict(os.environ, APKSIM_HOME=str(OUT / name), APKSIM_STANDBY="0", APKSIM_NO_TRAIN="1",
                   APKSIM_NO_CORE="1", XDG_CACHE_HOME=str(OUT / name / "cache"))
        self.shots = OUT / name / "tmp"
        self.shots.mkdir(parents=True, exist_ok=True)
        mode = ["--window", "background" if LINUX else "canvas"] if window else ["--headless"]
        if args.gpu:
            mode += ["--device", "384x720px@160dpi", "--status-bar", "off", "--nav-bar", "off"]
        with self.log.open("w") as f:
            self.app = subprocess.Popen([str(args.engine.resolve()), "--no-defaults", *mode, "--control", "auto",
                                         "--jvm", "-Duser.home=" + str(OUT / name), *options, str(APK)],
                                        stdout=f, stderr=subprocess.STDOUT, env=env, cwd=OUT)
        end = time.time() + 90
        while time.time() < end and self.app.poll() is None and "first-frame" not in self.text():
            time.sleep(0.2)
        port = re.search(r"control\D+(?:127\.0\.0\.1:)?(\d{4,5})\b", self.text())
        if not port or "first-frame" not in self.text():
            self.app.terminate()
            sys.exit(f"shadow-check: {name} did not start\n{self.text()[-1500:]}")
        self.port, self.env = port[1], env

    def text(self):
        return self.log.read_text(errors="replace")

    def ask(self, *command):
        return subprocess.run([sys.executable, str(ROOT / "scripts/ctl.py"), "@" + self.port, *command], env=self.env,
                              capture_output=True, text=True).stdout

    def show(self, shadow, layer):
        self.ask("open", f"shadowfixture://show?shadow={shadow}&layer={str(layer).lower()}")
        time.sleep(1)

    def stats(self):
        return {k: int(v) for k, v in re.findall(r"(\w+)=(\d+)", self.ask("stats"))}

    def counts(self):
        """Frames, CPU ms, blurs from the kept masks and blurs computed (None where HWUI is not patched)."""
        stats = self.stats()
        blurs = re.search(r"blurred masks: (\d+) kept, (\d+) computed", self.ask("shaders"))
        return stats["frames"], stats["cpuMs"], int(blurs[1]) if blurs else None, int(blurs[2]) if blurs else None

    def quit(self):
        self.ask("quit")
        try:
            self.app.wait(10)
        except subprocess.TimeoutExpired:
            self.app.terminate()


def pixels(path):
    """Separate the still cards from the strip containing the moving dot, for either BMP row order."""
    if LINUX:
        from png_pixels import read_rows
        _, _, _, rows = read_rows(path)
        return b"".join(rows[180:]), b"".join(rows[:180])
    bmp = path.with_suffix(".bmp")
    subprocess.run(["sips", "-s", "format", "bmp", str(path), "--out", str(bmp)], check=True, capture_output=True)
    data = bmp.read_bytes()
    start, width, height, bits = (int.from_bytes(data[a:a + n], "little", signed=True) for a, n in ((10, 4), (18, 4), (22, 4), (28, 2)))
    row = (width * bits // 8 + 3) // 4 * 4
    strip = 180  # px: the dot is above 80 dp at density 2
    image = data[start:start + row * abs(height)]
    cut = row * strip
    return (image[:-cut], image[-cut:]) if height > 0 else (image[cut:], image[:cut])


failed = 0


def check(ok, what):
    global failed
    failed += not ok
    print(("ok   " if ok else "FAIL ") + what, flush=True)


def gpu_frames(name, *options):
    from png_pixels import read_rows
    instance = Instance(name, *options)
    try:
        instance.ask("open", "shadowfixture://gpu")
        frames = []
        for i in range(2):
            if i:
                instance.ask("tap", "96", "100")
            time.sleep(.5)
            assert instance.ask("settle", "15000").startswith("settled")
            shot = instance.shots / f"frame-{i}.png"
            instance.ask("shot", str(shot))
            w, h, channels, rows = read_rows(shot)
            assert (w, h) == (384, 720)
            def pixel(x, y):
                return tuple(rows[y][channels*x:channels*x+3])
            expected = (208, 64, 32) if i else (32, 96, 208)
            for y in (360, 600):
                check(pixel(96, y) == expected and pixel(288, y) == (64, 192, 96),
                      f"{name} frame {i} image generation in band {y}")
            check((pixel(64, 120)[0] > pixel(320, 120)[0]) == bool(i)
                  and pixel(64, 200)[2] > pixel(64, 40)[2], f"{name} frame {i} shader axes")
            if name == "gpu":
                # At the scaled hard edge Skia rounds coordinates to 1/16 texel.
                # Compare the host with exact bilinear weights at pixel centers here.
                for x in range(186, 198):
                    weight = (x + .5 - 186) / 12
                    rgb = [round(a + (b-a)*weight) for a, b in zip(expected, (64, 192, 96))]
                    check(all(abs(channel-target) <= 1 for y in range(480, 720)
                              for channel, target in zip(pixel(x, y), rgb)), f"linear edge column {x}")
            frames.append(b"".join(row if y < 480 else row[:186*channels] + row[198*channels:]
                                   for y, row in enumerate(rows)))
        report = instance.ask("shaders")
        print(report[:600])
        if name == "gpu":
            if LINUX and ("GLES renderer=unused" in report or "GLES raster unavailable" in instance.text()):
                sys.exit("GLES unavailable, no GPU result")
            check(bool(re.search(r"GPU gpuRuns=[1-9]", report)) and bool(re.search(r"GPU\(inputs\) gpuRuns=[1-9]", report)),
                  "both runtime shaders ran on the GPU")
            check(bool(re.search(r"scaled bitmaps: .*made=[1-9]", report)), "bitmap resampled")
        else:
            check("GPU gpuRuns=" not in report and "GPU(inputs)" not in report, "CPU reference")
        return frames
    finally:
        instance.quit()


if args.gpu:
    reference = gpu_frames("cpu", "--jvm", "-Dapksim.noGpu=true")
    actual = gpu_frames("gpu")
    for i, (a, b) in enumerate(zip(reference, actual)):
        error = max(abs(x-y) for x, y in zip(a, b))
        check(len(a) == len(b) and error <= 2, f"frame {i} maximum channel delta {error}")
    sys.exit(1 if failed else 0)

stock = Instance("stock", "--jvm", "-Dapksim.hwui=stock")
options = ["--jvm", "-Dapksim.hwui=stock"] if args.stock else []
ours = Instance("ours", *options)
try:
    cost = {}
    for layer in (False, True):
        for shadow in SHADOWS:
            name = shadow + (" in a layer" if layer else "")
            for i in (stock, ours):
                i.show(shadow, layer)
            a = ours.counts()
            time.sleep(1.5)
            b = ours.counts()
            frames = b[0] - a[0]
            cost[name] = (b[1] - a[1]) / max(frames, 1)
            shots = []
            for i in (stock, ours):
                shot = i.shots / (name.replace(" ", "-") + ".png")
                i.ask("shot", str(shot))
                shots.append(pixels(shot))
            reference, moving = shots
            check(reference[0] == moving[0] and len(reference[0]) > 1 << 20, f"{name}: the same cards as stock HWUI draws")
            if frames < 60:
                check(False, f"{name}: {frames} frames in 1.5 s")
            elif shadow == "path":
                kept, computed = (None, None) if b[2] is None else (b[2] - a[2], b[3] - a[3])
                check((kept, computed) == (0, 0), f"{name}: no blur in {frames} frames, got {kept} kept and {computed} computed")
                time.sleep(0.3)
                later = ours.shots / (name.replace(" ", "-") + "-later.png")
                ours.ask("shot", str(later))
                cards, dot = pixels(later)
                purple = bytes.fromhex("6a3de0" if LINUX else "e03d6a")
                check(cards == reference[0] and dot != moving[1] and
                      all(47 * 48 <= strip.count(purple) <= 48 * 48 for strip in (dot, moving[1])),
                      f"{name}: only one moving dot and no trails")
                if not layer and b[2] is not None:
                    ours.ask("redraw")
                    ours.ask("shot", str(ours.shots / "redraw.png"))
                    c = ours.counts()
                    check(c[2] - b[2] >= 11 and c[3] == b[3], f"{name}: full redraw reused the blurred masks")
    ratio = cost["path in a layer"] / cost["none in a layer"]
    check(ratio < 1.45, f"a layer with shadows costs {cost['path in a layer']:.1f} ms of CPU a frame, one without {cost['none in a layer']:.1f}: {ratio:.2f} times")
finally:
    stock.quit()
    ours.quit()

if args.headless:
    print(f"shadow-check: {failed} failed" if failed else "shadow-check: headless ok, desktop not run")
    sys.exit(1 if failed else 0)

# A plain shot comes from HWUI, before the window copy.
window = Instance("window", *options, window=True)
try:
    window.show("path", False)
    a = window.stats()
    time.sleep(1)
    b = window.stats()
    frames = b["rasters"] - a["rasters"]
    copied = b["windowCopyBytes"] - a["windowCopyBytes"]
    pictures = []
    for i in range(4):
        if i == 2:
            check(window.ask("home").strip() == "ok" and window.ask("resume").strip() == "ok", "Home and resume")
        time.sleep(0.15)
        if LINUX:
            shot = window.shots / f"screen-{i}.ppm"
            window.ask("wshot", str(shot))
            data = shot.read_bytes()
            header = re.match(rb"P6\s+(\d+)\s+(\d+)\s+255\s", data)
            w, h = map(int, header.groups())
            rgb = data[header.end():]
            assert len(rgb) == w * h * 3
            cut = 3 * w * round(180 * h / 1782)
            pictures.append((rgb[cut:], rgb[:cut]))
            continue
        shot = window.shots / f"screen-{i}.png"
        window.ask("shot", "--display", str(shot))
        pictures.append(pixels(shot))
    # After scaling the layer to the display, the edges of a 48-pixel square may be blended.
    side = round(48 * h / 1782) if LINUX else 48
    color = bytes.fromhex("6a3de0" if LINUX else "e03d6a")
    check(all(cards == pictures[0][0] and (side-2)**2 <= dot.count(color) <= (side+1)**2
              for cards, dot in pictures) and pictures[0][1] != pictures[1][1] and pictures[2][1] != pictures[3][1],
          "one moving dot over unchanged cards before and after Home")
    check(frames > 10 and 0 < copied < frames * 822 * 1782,
          f"the moving dot copied {copied} bytes in {frames} frames, a fraction of the display")
finally:
    window.quit()
print(f"shadow-check: {failed} failed" if failed else "shadow-check: ok")
sys.exit(1 if failed else 0)
