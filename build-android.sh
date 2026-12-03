#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
cd "$ROOT"
[[ -f pom.xml && -d forge-gui-android ]] || { echo 'Place this script in the Forge repository root.' >&2; exit 1; }
DEPLOY=1
SERIAL=${ANDROID_SERIAL:-}
while (( $# )); do
  case "$1" in
    --build-only) DEPLOY=0; shift ;;
    --device) [[ $# -ge 2 && -n "$2" ]] || { echo '--device requires an ADB serial.' >&2; exit 2; }; SERIAL=$2; shift 2 ;;
    -h|--help) echo 'Usage: ./build-android.sh [--build-only] [--device ADB_SERIAL]'; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export MAVEN_HOME="$HOME/Tools/apache-maven-3.8.1"
export PATH="$JAVA_HOME/bin:$MAVEN_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
MAVEN="$MAVEN_HOME/bin/mvn"
ADB="$ANDROID_HOME/platform-tools/adb"
TOOLS="$ANDROID_HOME/build-tools/35.0.0"
BUILD_HOME=${FORGE_BUILD_HOME:-$HOME/ForgeBuilds}
for exe in "$JAVA_HOME/bin/java" "$MAVEN" "$TOOLS/aapt" "$TOOLS/apksigner"; do
  [[ -x "$exe" ]] || { echo "Missing executable: $exe" >&2; exit 1; }
done
mkdir -p "$BUILD_HOME/logs" "$BUILD_HOME/android"
BUILD_DIR=$(mktemp -d "$BUILD_HOME/android/$(date +%Y%m%d-%H%M%S)-XXXXXX")
LOG="$BUILD_HOME/logs/android-$(basename "$BUILD_DIR").log"
git rev-parse HEAD > "$BUILD_DIR/commit.txt"
git status --porcelain > "$BUILD_DIR/source-status.txt"
git diff HEAD > "$BUILD_DIR/source.diff"
echo "Building Android Forge. Log: $LOG"
"$MAVEN" -B clean -P android-dev-build -pl forge-gui-android -am verify \
  -Dandroid.sdk.path="$ANDROID_HOME" -Dandroid.buildToolsVersion=35.0.0 \
  -Dmaven.test.skip=true 2>&1 | tee "$LOG"
mapfile -d '' -t apks < <(find forge-gui-android/target -maxdepth 1 -type f -name '*-aligned-debugSigned.apk' -print0)
if (( ${#apks[@]} != 1 )); then
  echo "Expected exactly one debug-signed APK; found ${#apks[@]}." >&2
  printf '%s\n' "${apks[@]}" >&2
  exit 1
fi
APK="$BUILD_DIR/$(basename -- "${apks[0]}")"
cp -- "${apks[0]}" "$APK"
BADGING=$("$TOOLS/aapt" dump badging "$APK")
PACKAGE=$(printf '%s\n' "$BADGING" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
if [[ "$PACKAGE" != forge.app.dev ]]; then
  echo "Refusing deployment: expected forge.app.dev, found $PACKAGE." >&2
  exit 1
fi
"$TOOLS/apksigner" verify --verbose "$APK" 2>&1 | tee -a "$LOG"
ln -sfnT -- "$APK" "$BUILD_HOME/latest-android.apk"
printf '\nAndroid build and signature verification successful.\nAPK: %s\n' "$APK"
if (( ! DEPLOY )); then exit 0; fi
[[ -x "$ADB" ]] || { echo "ADB missing. APK preserved at $APK" >&2; exit 1; }
"$ADB" start-server
if [[ -z "$SERIAL" ]]; then
  DEVICES=$("$ADB" devices)
  mapfile -t ready < <(printf '%s\n' "$DEVICES" | awk '$2 == "device" {print $1}')
  if (( ${#ready[@]} != 1 )); then
    printf '%s\n' "$DEVICES" >&2
    echo 'Need exactly one connected device; reconnect wireless ADB or pass --device SERIAL.' >&2
    printf 'APK preserved. Install later: adb -s SERIAL install -r %q\n' "$APK" >&2
    exit 1
  fi
  SERIAL=${ready[0]}
fi
[[ $("$ADB" -s "$SERIAL" get-state) == device ]] || { echo "Device $SERIAL is not ready. APK preserved at $APK" >&2; exit 1; }
echo "Deploying to $SERIAL (retaining app data)."
"$ADB" -s "$SERIAL" install -r "$APK" 2>&1 | tee -a "$LOG"
"$ADB" -s "$SERIAL" shell am force-stop forge.app.dev
"$ADB" -s "$SERIAL" shell monkey -p forge.app.dev -c android.intent.category.LAUNCHER 1
printf '\nAndroid deployment and launch command completed.\n'
