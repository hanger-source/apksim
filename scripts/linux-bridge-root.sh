#!/bin/bash
# Give just this process tree its Android system files. Keep the host PID,
# desktop, GPU and network namespaces so existing clients can find the JVM.
set -euo pipefail
system="${APKSIM_ARM64_BRIDGE:?}/system"
if [[ "$system" != /* || ! -f "$system/bin/arm64/linker64" || "$(uname -m)" != x86_64 ]]; then
  echo "The ARM64 bridge needs a Linux x86_64 host and an absolute system tree: $system" >&2
  exit 2
fi
if ! command -v bwrap >/dev/null; then
  echo 'The ARM64 bridge needs bubblewrap (bwrap) for its private /system.' >&2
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
exec bwrap "${mounts[@]}" --dev-bind /dev /dev --proc /proc --ro-bind "$system" /system \
  --tmpfs /data -- "$@"
