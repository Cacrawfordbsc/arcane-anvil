#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
cd "$ROOT"
[[ -f pom.xml && -d forge-installer ]] || { echo 'Place this script in the Forge repository root.' >&2; exit 1; }
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk
export PATH="$JAVA_HOME/bin:$PATH"
MAVEN=/usr/bin/mvn
BUILD_HOME=${FORGE_BUILD_HOME:-$ROOT/ForgeBuilds}
mkdir -p "$BUILD_HOME/logs" "$BUILD_HOME/linux" "$BUILD_HOME/development-userdata" "$BUILD_HOME/development-cache"
BUILD_DIR=$(mktemp -d "$BUILD_HOME/linux/$(date +%Y%m%d-%H%M%S)-XXXXXX")
LOG="$BUILD_HOME/logs/linux-$(basename "$BUILD_DIR").log"
[[ -x "$MAVEN" && -x "$JAVA_HOME/bin/java" ]] || { echo 'Missing system Maven or Java 17.' >&2; exit 1; }
git rev-parse HEAD > "$BUILD_DIR/commit.txt"
git status --porcelain > "$BUILD_DIR/source-status.txt"
git diff HEAD > "$BUILD_DIR/source.diff"
echo "Building Linux Forge. Log: $LOG"
"$MAVEN" -B clean -P windows-linux install -DskipTests 2>&1 | tee "$LOG"
mapfile -d '' -t archives < <(find forge-installer/target -maxdepth 1 -type f -name '*.tar.bz2' -print0)
if (( ${#archives[@]} != 1 )); then
  echo "Expected exactly one desktop archive; found ${#archives[@]}." >&2
  printf '%s\n' "${archives[@]}" >&2
  exit 1
fi
cp -- "${archives[0]}" "$BUILD_DIR/"
mkdir "$BUILD_DIR/app"
tar -xjf "${archives[0]}" -C "$BUILD_DIR/app"
mapfile -d '' -t launchers < <(find "$BUILD_DIR/app" -type f -name forge.sh -print0)
if (( ${#launchers[@]} != 1 )); then
  echo "Expected one forge.sh launcher; found ${#launchers[@]}." >&2
  exit 1
fi
APP_DIR=$(dirname -- "${launchers[0]}")
# Keep the development data separate from both official Forge and the baseline.
# Preserve other supplied profile properties, if any.
PROFILE="$APP_DIR/forge.profile.properties"
if [[ -f "$PROFILE" ]]; then
  sed -i -E '/^[[:space:]]*(userDir|cacheDir)[[:space:]]*[:=]/d' "$PROFILE"
fi
printf '\nuserDir=%s/\ncacheDir=%s/\n' "$BUILD_HOME/development-userdata" "$BUILD_HOME/development-cache" >> "$PROFILE"
ln -sfnT -- "$APP_DIR" "$BUILD_HOME/latest-linux"
printf '\nLinux build successful.\nLog: %s\nLaunch with:\n  cd %q && JAVA_HOME=%q PATH=%q:"$PATH" bash forge.sh\n' "$LOG" "$BUILD_HOME/latest-linux" "$JAVA_HOME" "$JAVA_HOME/bin"
