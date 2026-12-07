#!/usr/bin/env bash
# Deliberately build an opt-in benchmark APK in a separate output tree.
# Do not run concurrently with a normal build or edit the manifest during the build.
set -euo pipefail
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
cd "$ROOT"
PROFILE=0
if [[ $# == 1 && "$1" == --profile ]]; then
  PROFILE=1
elif (( $# )); then
  echo 'Usage: ./build-android-test.sh [--profile] (build only; install manually)' >&2
  exit 2
fi
manifest=forge-gui-android/src/main/AndroidManifest.xml
backup=$(mktemp)
cp -p -- "$manifest" "$backup"
restore() {
  cp -p -- "$backup" "$manifest"
  rm -f -- "$backup"
}
trap restore EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
python3 - "$manifest" "$PROFILE" <<'PY'
from pathlib import Path
import sys
p = Path(sys.argv[1])
s = p.read_text()
old = 'android:name=".AnvilTestActivity"\n            android:enabled="false"'
new = 'android:name=".AnvilTestActivity"\n            android:enabled="true"'
if s.count(old) != 1:
    raise SystemExit('Expected exactly one disabled benchmark activity; refusing to build')
s = s.replace(old, new)
if sys.argv[2] == '1':
    import xml.etree.ElementTree as ET
    ns = '{http://schemas.android.com/apk/res/android}'
    app = ET.fromstring(s).find('application')
    if app is None or app.get(ns+'debuggable') is not None or s.count('    <application\n') != 1:
        raise SystemExit('Expected application without a debuggable attribute; refusing to edit')
    s = s.replace('    <application\n', '    <application\n        android:debuggable="true"\n', 1)
p.write_text(s)
PY
if [[ "$PROFILE" == 1 ]]; then
  export FORGE_BUILD_HOME="${ANVIL_PROFILE_BUILD_HOME:-$ROOT/ForgeBuilds/anvil-profile}"
  if [[ "$(realpath -m "$FORGE_BUILD_HOME")" == "$(realpath -m "${ANVIL_TEST_BUILD_HOME:-$ROOT/ForgeBuilds/anvil-test}")" ]]; then
    echo 'Refusing to overwrite ordinary test artifacts with a profiling APK' >&2
    exit 1
  fi
else
  export FORGE_BUILD_HOME="${ANVIL_TEST_BUILD_HOME:-$ROOT/ForgeBuilds/anvil-test}"
fi
# Keep the test artifact out of the regular release build directory.
if [[ "$(realpath -m "$FORGE_BUILD_HOME")" == "$(realpath -m "$ROOT/ForgeBuilds")" ]]; then
  echo 'Refusing to use the normal release output directory' >&2
  exit 1
fi
ANVIL_TEST_BUILD=1 ANVIL_PROFILE_BUILD="$PROFILE" bash ./build-android.sh --build-only
APK="$FORGE_BUILD_HOME/latest-android.apk"
printf '\nTEST APK ONLY (never publish): %s\n' "$APK"
if [[ "$PROFILE" == 1 ]]; then
  echo 'PROFILING APK: debuggable, trusted development device only.'
fi
printf 'Install: adb install --no-streaming -r %q\n' "$APK"
