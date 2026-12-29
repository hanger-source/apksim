#!/bin/bash
# Give one app its Android files and graphics devices. Keep the host PID,
# desktop and network namespaces so existing clients can find the JVM.
set -euo pipefail
here=$(cd -- "${BASH_SOURCE[0]%/*}" && pwd -P)
if ! command -v bwrap >/dev/null; then
  echo 'The Linux runtime needs bubblewrap (bwrap) for its private device filesystem.' >&2
  exit 2
fi
# Preserve merged-usr symlinks, including distributions where lib64 -> usr/lib.
mounts=()
for dir in /usr /bin /sbin /lib /lib32 /lib64 /etc /opt /sys /var /run /mnt /media /tmp; do
  if [[ -L "$dir" ]]; then
    mounts+=(--symlink "$(readlink "$dir")" "$dir")
  elif [[ -d "$dir" ]]; then
    case "$dir" in
      /run|/tmp|/mnt|/media) mounts+=(--bind "$dir" "$dir") ;;
      *) mounts+=(--ro-bind "$dir" "$dir") ;;
    esac
  fi
done
mounts+=(--bind "$HOME" "$HOME")
if [[ -d "${APKSIM_HOME:-}" && "$APKSIM_HOME" != "$HOME"/* ]]; then
  mounts+=(--bind "$APKSIM_HOME" "$APKSIM_HOME")
fi

if [[ "${GALLIUM_DRIVER:-}" == d3d12 && -c /dev/dxg && -d "$here/../work/runtime/graphics/d3d12" ]]; then
  # DXCore opens /dev/dxg. WSL's DRM nodes are vgem buffers, not graphics
  # adapters. Give the D3D12 driver just its GPU and the standard devices.
  mounts+=(--dev /dev --dev-bind /dev/dxg /dev/dxg)
else
  mounts+=(--dev-bind /dev /dev)
fi

if [[ -n "${APKSIM_ARM64_BRIDGE:-}" ]]; then
  system="$APKSIM_ARM64_BRIDGE/system"
  if [[ "$system" != /* || ! -f "$system/bin/arm64/linker64" || "$(uname -m)" != x86_64 ]]; then
    echo "The ARM64 bridge needs a Linux x86_64 host and an absolute system tree: $system" >&2
    exit 2
  fi
  # Keep the image immutable. Only the bin directory needs an extra command.
  mounts+=(--ro-bind "$system" /system --tmpfs /system/bin)
  for entry in "$system"/bin/*; do
    [[ ${entry##*/} == getprop ]] || mounts+=(--ro-bind "$entry" "/system/bin/${entry##*/}")
  done
else
  mounts+=(--tmpfs /system/bin)
fi

# exec drops the JVM's in-memory path map. Its children must resolve the same
# data slot, including when a native library runs sh rather than Runtime.exec.
exec bwrap "${mounts[@]}" --proc /proc --tmpfs /data --dir /data/local/apksim \
  --symlink /data/local/apksim/sdcard /storage/emulated/0 \
  --symlink /storage/emulated/0 /storage/self/primary --symlink /storage/emulated/0 /sdcard \
  --ro-bind "$here/linux-getprop.sh" /system/bin/getprop --remount-ro /system/bin \
  --setenv PATH "/system/bin:$PATH" --setenv APKSIM_PRIVATE_ROOT 1 -- "$@"
