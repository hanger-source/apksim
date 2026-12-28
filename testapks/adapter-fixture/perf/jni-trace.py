"""Count JNI syscalls in the worker's strace log. Use untraced runs for timings."""
import collections
import re
import sys
from pathlib import Path

root = Path(sys.argv[1])
log = (root / "engine.log").read_text()
tid = re.search(r"AdapterPerf: BENCH jni (\d+) ", log)
if not tid or "BENCH_DONE" not in log:
    sys.exit("incomplete JNI benchmark")
calls = []
sites = []
site_counts = collections.Counter()
pending = None
windows = []
groups = collections.Counter()
for line in (root / ("sys." + tid[1])).read_text().splitlines():
    if "clock_gettime(CLOCK_THREAD_CPUTIME_ID," in line:
        windows.append((calls, sites))
        calls = []
        sites = []
        pending = None
    elif "AdapterPerf: BENCH " in line:
        match = re.search(r"AdapterPerf: BENCH (\S+) \d+ \d+ \d+ \d+ (\d+) ", line)
        if not match or len(windows) < 2:
            sys.exit("cannot identify batch boundaries")
        name, n = match[1], int(match[2])
        if name in ("jni", "integer"):
            # Two successive timer syscalls enclose N (or one) payload calls
            # and the entry to the ending timer itself.
            events, frames = windows[-1]
            groups[name, n, tuple(sorted(collections.Counter(events).items()))] += 1
            if name == "jni":
                site_counts.update(frames)
        windows = []
    elif " gettid() = " in line:
        pending = "gettid"
        calls.append(pending)
    elif " rt_sigprocmask(" in line:
        pending = line.split("rt_sigprocmask(")[1].split(",")[0]
        calls.append(pending)
    elif pending and line.startswith(" > ") and "berberis::" in line:
        sites.append((pending, line.strip().rsplit("/", 1)[-1]))
        pending = None
    elif not line.startswith(" > "):
        pending = None

for (name, n, counts), batches in sorted(groups.items()):
    print(f"{name} n={n}, {batches} batches, per batch {dict(counts)}")
if sum(v for k, v in groups.items() if k[0] == "jni") != 7:
    sys.exit("expected seven measured JNI batches")
for (event, frame), count in site_counts.most_common():
    print(count, event, frame)
