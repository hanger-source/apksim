#!/bin/bash
# Build for the running Linux ABI. Desktop presentation is an optional dependency.
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT=$PWD
source scripts/jdk.sh
out="${APKSIM_NATIVE_OUT:-$PWD/work/runtime}"
mkdir -p "$out"
cc="${CC:-cc}"
build() {
  local name=$1
  shift
  printf '  %s\n' "$name"
  "$cc" -O2 -Wall -fPIC -shared -I"$JDK/include" -I"$JDK/include/linux" \
    -o "$out/$name.so.new" "$@"
  mv -f "$out/$name.so.new" "$out/$name.so"
}
case "${1:-all}" in
  core|all)
    build libelfloader -D_GNU_SOURCE native/elfloader.c native/linux/bionic_linux.c \
      native/bionic_{common,signals,libc,fts,wchar}.c native/linux/{jnibridge_linux,arm64_bridge}.c \
      native/{jnigraphics,nativegl,externaltex,hwbuffer,assets,alooper,atrace,sharedmem,crashnotes,rawsyscalls,nativeactivity}.c \
      -ldl -lm -lpthread
    build librawslot native/linux/rawslot.c
    build libheaptrim native/heaptrim.c -ldl
    build libhwuipatch -D_GNU_SOURCE -Wl,-z,defs native/hwuipatch.c -ldl -lm -lpthread
    build libdevicepaths -D_GNU_SOURCE -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0 -fno-delete-null-pointer-checks native/devicepaths.c -ldl
    build libexpatparser -Wl,-z,defs native/expatparser.c -lexpat
    build libh264enc -O3 native/linux/h264enc_linux.c -ldl
    build libvp9enc -O3 native/linux/vp9enc_linux.c -ldl
    build libaudioenc native/linux/opusenc_linux.c -ldl
    build libstandby -D_GNU_SOURCE native/standby.c
    "$cc" -O2 -Wall -D_GNU_SOURCE -o "$out/apksim-client.new" native/apksim-client.c
    mv -f "$out/apksim-client.new" "$out/apksim-client"
    # The distribution owns FFmpeg and its updates. No libav symbols are re-exported.
    media=(-fvisibility=hidden -Wl,-z,defs -Wl,-z,noexecstack)
    build libvtdecoder "${media[@]}" native/linux/avdecoder_linux.c $(pkg-config --cflags --libs libavcodec libswscale libavutil) -lm -lpthread
    build libsimaudio "${media[@]}" native/linux/avaudio_linux.c $(pkg-config --cflags --libs libavcodec libavutil) -lm -lpthread -ldl
    ;;
  desktop) ;;
  *) echo 'Usage: scripts/build-linux-native.sh [core|desktop|all]' >&2; exit 2 ;;
esac
if [[ "${1:-all}" != core ]]; then
  pkg-config --atleast-version=3.2 sdl3 || { echo 'SDL 3.2+ development files required' >&2; exit 2; }
  build libsimwindow -Wl,-z,defs native/linux/{simwindow,wayland_scroll}.c $(pkg-config --cflags --libs sdl3 wayland-client) -lm
fi
