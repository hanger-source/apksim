#!/bin/bash
# Build Mesa in the target Linux ABI. Only the D3D12 vendor libraries travel
# with the engine. GLVND, WSL's libdxcore/libd3d12 and the GPU stay host-owned.
set -euo pipefail
src=$(realpath -e "${1:?Usage: build-mesa-d3d12.sh MESA_SOURCE BUILD_DIR OUTPUT_DIR}")
build=$(realpath -m "${2:?Supply a separate build directory}")
out=$(realpath -m "${3:?Supply a new component directory}")
# 26.2.6 moved buffer reclamation out of the slab manager lock.
version=26.2.8
[[ $(<"$src/VERSION") == "$version" ]] || { echo "Expected Mesa $version" >&2; exit 2; }
[[ ! -e "$out" ]] || { echo "Output exists: $out" >&2; exit 2; }

meson setup --reconfigure "$build" "$src" --prefix=/usr --libdir=lib \
  --buildtype=release --wrap-mode=nodownload -Db_ndebug=true -Doptimization=2 \
  -Dgallium-drivers=d3d12 -Dvulkan-drivers= -Dllvm=disabled \
  -Dplatforms=x11,wayland -Dglx=dri -Dglvnd=enabled -Degl=enabled \
  -Dgles1=disabled -Dgles2=enabled -Dgallium-va=disabled -Dgallium-d3d12-video=disabled \
  -Dmicrosoft-clc=disabled -Dgbm=enabled -Dbuild-tests=false -Dvalgrind=disabled
meson compile -C "$build" -j "${JOBS:-4}"
meson install -C "$build" --no-rebuild --destdir "$build/stage"

lib="$build/stage/usr/lib"
mkdir -p "$out"/{dri,gbm}
for name in libEGL_mesa.so.0 libGLX_mesa.so.0 libgbm.so.1 "libgallium-$version.so" \
            dri/d3d12_dri.so gbm/dri_gbm.so; do
  install -m 0755 "$lib/$name" "$out/$name"
done
cp -R "$src/VERSION" "$src/docs/license.rst" "$src/licenses" "$out/"
cp /usr/share/doc/mesa-libgallium/copyright "$out/licenses/Mesa-copyright"
cp "$(pkg-config --variable=prefix DirectX-Headers)/share/doc/directx-headers-dev/copyright" \
  "$out/licenses/DirectX-Headers-copyright"
