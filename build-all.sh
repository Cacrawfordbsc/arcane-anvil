#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
if [[ ${1:-} == --help || ${1:-} == -h ]]; then
  echo 'Usage: ./build-all.sh [--build-only] [--device ADB_SERIAL]'
  exit 0
fi
# Sequential builds: Android's Maven clean can remove shared build outputs.
# The Linux script preserves its distribution before the Android build starts.
bash "$ROOT/build-linux.sh"
bash "$ROOT/build-android.sh" "$@"
echo 'Both Forge builds completed successfully.'
