#!/bin/bash
# Launch one isolated Linux test JVM. Supply absolute engine and optional bridge paths.
set -euo pipefail
cd "$(dirname "$0")"
base=$PWD
mode=${1:?native or bridge}
out=$base/${2:?new result directory name}
mkdir -m 700 "$out"
export APKSIM_HOME=$out/state APKSIM_LOGCAT=1 APKSIM_STANDBY=0 APKSIM_NO_TRAIN=1 APKSIM_NO_CORE=1
export TMPDIR=$out XDG_CACHE_HOME=$out/cache
mkdir "$APKSIM_HOME"
unset APKSIM_ARM64_BRIDGE BERBERIS_PROFILING
args=()
if [[ ${3:-} == sample ]]; then
  gcc -shared -fPIC -O2 sample.c -o "$out/sample.so"
  args+=(--jvm "-agentpath:$out/sample.so=$out/samples")
fi
prefix=()
if [[ "$mode" == bridge ]]; then
  export APKSIM_ARM64_BRIDGE=${BRIDGE:?}
  if [[ ${3:-} == sample ]]; then
    export BERBERIS_PROFILING=${PROFILE_FILTER:-1}
  fi
  prefix=("$ENGINE/scripts/linux-bridge-root.sh" bash -ec '
    test "$(stat -f -c %T /data)" = tmpfs
    mkdir -p /data/local/tmp
    "$@"
  ' bridge)
elif [[ "$mode" != native ]]; then
  exit 2
fi
cd "$out"
trace=()
if [[ ${3:-} == trace || ${3:-} == stacks ]]; then
  # -D keeps the JVM as the driver's child. Per-thread logs isolate adapter-bench.
  trace=(strace -D -ff -ttt -n -i -s 128 -o "$out/sys")
  if [[ $3 == stacks ]]; then
    trace+=(-k --stack-trace-frame-limit=10 -e trace=gettid,rt_sigprocmask,clock_gettime,write)
  fi
fi
"${prefix[@]}" python3 - "${trace[@]}" "$ENGINE/apksim" --headless --no-autofill --control auto --timeout 45 \
  --jvm "-Duser.home=$APKSIM_HOME" "${args[@]}" --activity dev.apksim.adapterfixture/.ProfileActivity "$base/profile.apk" <<'PY'
import glob, os, re, shutil, socket, subprocess, sys, time
from pathlib import Path
with open('engine.log','w') as log:
    app = subprocess.Popen(sys.argv[1:],stdout=log,stderr=subprocess.STDOUT)
    try:
        limit = time.monotonic()+52
        while app.poll() is None and time.monotonic()<limit:
            text = Path('engine.log').read_text(errors='replace')
            if 'BENCH_DONE' in text:
                shutil.copyfile(f'/proc/{app.pid}/maps','maps')
                if os.getenv('BERBERIS_PROFILING'):
                    f = Path(f'/data/local/tmp/perf-{app.pid}.map')
                    # Our private tmpfs. The bridge can create its own map write-only.
                    if f.is_file() and f.stat().st_uid == os.getuid():
                        f.chmod(0o600)
                        shutil.copyfile(f,'jit.map')
                port = int(re.search(r'\[apksim\] control port (\d+)',text)[1])
                with socket.create_connection(('127.0.0.1',port),timeout=3) as sock:
                    sock.sendall(b'quit\n')
                    sock.recv(256)
                sys.exit(app.wait(timeout=6))
            time.sleep(.15)
        sys.exit(f'no benchmark completion, exit={app.poll()}')
    finally:
        if app.poll() is None:
            app.terminate()
            try: app.wait(timeout=4)
            except subprocess.TimeoutExpired:
                app.kill()
                app.wait()
PY
