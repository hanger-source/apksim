"""Tabulate one group of runs. Keep sampled and unsampled runs separate."""
import bisect
import collections
import re
import statistics
import struct
import sys
from pathlib import Path


def map_lookup(regions):
    regions.sort()
    starts = [lo for lo, _, _ in regions]

    def lookup(pc):
        i = bisect.bisect_right(starts, pc) - 1
        if i >= 0 and pc < regions[i][1]:
            return regions[i][2]
        return None
    return lookup


def samples(root):
    if not (root / "samples").exists():
        return []
    regions = []
    for row in (root / "maps").read_text().splitlines():
        fields = row.split(maxsplit=5)
        lo, hi = [int(x, 16) for x in fields[0].split("-")]
        regions.append((lo, hi, Path(fields[5]).name if len(fields) > 5 else "anonymous"))
    host = map_lookup(regions)
    blocks = []
    jit = root / "jit.map"
    if jit.exists():
        for row in jit.read_text().splitlines():
            addr, size, label = row.split(maxsplit=2)
            start = int(addr, 16)
            origin = re.search(r"_(lite|heavy)_0x([0-9a-f]+)", label)
            name = host(int(origin[2], 16)) if origin else None
            blocks.append((start, start + int(size, 16), "arm:" + name if name else "jit:other"))
    guest = map_lookup(blocks)
    return [(t, tid, guest(ip) or host(ip) or "unknown")
            for t, tid, ip in struct.iter_unpack("<QQQ", (root / "samples").read_bytes())]


times = collections.defaultdict(list)
hits = collections.defaultdict(collections.Counter)
checks = {}
for directory in sys.argv[1:]:
    root = Path(directory)
    data = samples(root)
    log = (root / "engine.log").read_text()
    if "BENCH_DONE" not in log or "ROUNDTRIP " not in log:
        raise ValueError("incomplete " + directory)
    if data and "ARM64 guest linker ready" in log and not (root / "jit.map").is_file():
        raise ValueError("missing guest JIT map for " + directory)
    for line in log.splitlines():
        if "AdapterPerf: SKIP " in line:
            if "SKIP icu_utf8_4095 -5" not in line or "ARM64 guest linker ready" in log:
                raise ValueError(line)
            print(line)
        if "AdapterPerf: BENCH " not in line:
            continue
        name, *numbers = line.split("BENCH ")[1].split()
        thread, start, end, cpu, count, check, result = map(int, numbers)
        if name.startswith("crc") and (check != 2500853920 * 64 or result != 2500853920 * count):
            raise ValueError(line)
        if cpu <= 0 or result < 0 or checks.setdefault(name, check) != check:
            raise ValueError(line)
        times[name].append(cpu / count)
        hits[name].update(label for t, tid, label in data if start <= t < end and tid == thread)

for name, values in times.items():
    counts = hits[name]
    total = sum(counts.values())
    print(f"{name:17} {statistics.median(values):9.2f} ns/op {len(values):2} batches"
          f" check={checks[name]} samples={total}", *[f"{k}:{v}" for k, v in counts.most_common(6)])
