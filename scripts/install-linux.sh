#!/bin/bash
# Install the extracted runtime as the current user.
set -euo pipefail
umask 077
root=$(cd "$(dirname "$0")/../.." && pwd -P)
cd "$root"
if [[ "$(uname -s)" != Linux ]]; then
  echo 'Run the Linux installer on Linux.' >&2
  exit 2
fi
# Match the ELF e_machine of the running host tool and the prebuilt runtime.
# The guest libraries under arm64/system are for the Android linker.
if ! cmp -s -i 18 -n 2 /proc/self/exe engine/work/runtime/libandroid_runtime.so; then
  echo "libandroid_runtime.so does not match this host ($(uname -m))." >&2
  exit 2
fi
mode=${1:-all}
case "$mode" in
  core|all) ;;
  desktop)
    if [[ ! -f engine/work/runtime/libelfloader.so ]]; then
      echo 'Install the core and desktop together with prepare all on a fresh system.' >&2
      exit 2
    fi ;;
  *) echo 'Usage: install-linux.sh [core|desktop|all]' >&2; exit 2 ;;
esac
if [[ -x "$root/jdk/bin/java" ]]; then
  export JAVA_HOME="$root/jdk"
elif [[ -n "${JAVA_HOME:-}" ]]; then
  ln -s "$(cd "$JAVA_HOME" && pwd -P)" "$root/jdk"
  export JAVA_HOME="$root/jdk"
else
  echo 'Set JAVA_HOME to your JDK 24 directory or put it under jdk/.' >&2
  exit 2
fi
export PATH="$JAVA_HOME/bin:$PATH"
if [[ "$mode" != desktop && -d "$root/arm64/system" ]]; then
  bash engine/scripts/prepare-android.sh "$root/arm64/system" "$root/engine/work/runtime"
fi
bash engine/scripts/build-linux-native.sh "$mode"
