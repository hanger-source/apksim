#!/bin/bash
# Slot-local snapshot from AdbShell. NUL-delimited data is never shell code.
set -eu
while IFS= read -r -d '' key && IFS= read -r -d '' value; do
  if (( $# == 0 )); then
    printf '[%s]: [%s]\n' "$key" "$value"
  elif [[ "$key" == "$1" ]]; then
    printf '%s\n' "$value"
    exit 0
  fi
done < /data/local/apksim/properties
if (( $# )); then printf '%s\n' "${2-}"; fi
