#!/usr/bin/env bash
# Explicit local-only profiling build; never use for public releases.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"
if (( $# )); then
  echo 'Usage: ./build-android-profile.sh (build only)' >&2
  exit 2
fi
exec bash ./build-android-test.sh --profile
