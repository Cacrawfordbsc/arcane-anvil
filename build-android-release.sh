#!/usr/bin/env bash
# Public APK only. No deployment, no publishing, no passwords in Maven or Git.
set -euo pipefail
set +x
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
cd "$ROOT"
if [[ $# == 1 && ( "$1" == --help || "$1" == -h ) ]]; then
  echo 'Usage: ./build-android-release.sh (build and sign locally; never installs or publishes)'
  exit 0
fi
[[ $# == 0 ]] || { echo 'Unexpected arguments; see --help.' >&2; exit 2; }
fail() { echo "ERROR: $*" >&2; exit 1; }
[[ ${ANVIL_TEST_BUILD:-0} == 0 && ${ANVIL_PROFILE_BUILD:-0} == 0 ]] || fail 'Cannot sign benchmark or profiling builds.'
[[ -z $(git status --porcelain --untracked-files=normal) ]] || fail 'Commit intended changes before building a public APK.'
COMMIT=$(git rev-parse HEAD)
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export MAVEN_HOME="$HOME/Tools/apache-maven-3.8.1"
export PATH="$JAVA_HOME/bin:$MAVEN_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
TOOLS="$ANDROID_HOME/build-tools/35.0.0"
MAVEN="$MAVEN_HOME/bin/mvn"
SIGN_DIR="$HOME/.config/arcane-anvil/signing"
KEY="$SIGN_DIR/release.p12"
CERT="$SIGN_DIR/release-cert.der"
PACKAGE=com.arcaneanvil.app
VERSION_CODE=$(python3 scripts/verify-public-apk.py --version-code forge-core/pom.xml)
# This directory is deliberately distinct from ordinary, test and profiling outputs.
BUILD_HOME="$HOME/ForgeBuilds/public"
for exe in "$JAVA_HOME/bin/java" "$MAVEN" "$TOOLS/aapt" "$TOOLS/apksigner" "$TOOLS/zipalign"; do
  [[ -x "$exe" ]] || fail "Missing executable: $exe"
done
[[ -f "$KEY" && -f "$CERT" ]] || fail 'Missing release.p12 or release-cert.der; see docs/android-release-signing.md.'
[[ ! -L "$KEY" && ! -L "$CERT" ]] || fail 'Signing files must not be symlinks.'
[[ $(stat -c %a "$KEY") == 600 || $(stat -c %a "$KEY") == 400 ]] || fail 'Set keystore permissions to 600 or 400.'
[[ -t 0 && -t 1 ]] || fail 'Run from an interactive terminal for the signing password prompt.'
python3 scripts/verify-public-apk.py --source forge-gui-android/src/main/AndroidManifest.xml
umask 077
mkdir -p "$BUILD_HOME/logs" "$BUILD_HOME/android"
[[ $(realpath "$BUILD_HOME") == "$(realpath "$HOME")/ForgeBuilds/public" ]] || fail 'Unexpected public output location (symlink?).'
BUILD_DIR=$(mktemp -d "$BUILD_HOME/android/$(date +%Y%m%d-%H%M%S)-XXXXXX")
LOG="$BUILD_HOME/logs/android-$(basename "$BUILD_DIR").log"
printf '%s\n' "$COMMIT" > "$BUILD_DIR/commit.txt"
git status --porcelain > "$BUILD_DIR/source-status.txt"
git diff HEAD > "$BUILD_DIR/source.diff"
# The existing Maven profile sets package ID and provider authorities from app.id.dev.
# Stop at package: its embedded debug signer is bound to verify, not package.
# No keystore or password is passed to Maven.
echo "Building public Android package. Log: $LOG"
"$MAVEN" -B clean -P android-dev-build -pl forge-gui-android -am package \
  -Dapp.id.dev="$PACKAGE" -Dandroid.manifest.versionCode="$VERSION_CODE" -Dandroid.manifest.versionCodeUpdateFromVersion=false -Dandroid.sdk.path="$ANDROID_HOME" \
  -Dandroid.buildToolsVersion=35.0.0 -Dmaven.test.skip=true 2>&1 | tee "$LOG"
[[ $(git rev-parse HEAD) == "$COMMIT" && -z $(git status --porcelain --untracked-files=normal) ]] || fail 'Source changed during build; inspect before signing.'
# Only accept the expected main APK. If packaging changes upstream, fail closed.
mapfile -d '' -t candidates < <(find forge-gui-android/target -maxdepth 1 -type f -name 'forge-dev-android-*.apk' -print0)
if (( ${#candidates[@]} != 1 )); then
  printf 'APK candidates:\n' >&2; printf '%s\n' "${candidates[@]}" >&2
  fail 'Expected one APK from Maven package; inspect target before signing.'
fi
INPUT=${candidates[0]}
[[ "$INPUT" != *debugSigned* ]] || fail 'Unexpected debug-signed Maven output.'
"$TOOLS/aapt" dump badging "$INPUT" > "$BUILD_DIR/badging.txt"
"$TOOLS/aapt" dump xmltree "$INPUT" AndroidManifest.xml > "$BUILD_DIR/manifest.txt"
python3 scripts/verify-public-apk.py --manifest "$BUILD_DIR/manifest.txt" --badging "$BUILD_DIR/badging.txt" --expected-code "$VERSION_CODE"
TMP=$(mktemp -d "$BUILD_DIR/.signing-XXXXXX")
trap 'rm -rf -- "$TMP"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
"$TOOLS/zipalign" -P 16 -f 4 "$INPUT" "$TMP/aligned.apk"
# apksigner prompts directly. Passwords are not written to logs, arguments, env or files.
echo 'Enter the private release keystore password when prompted.'
"$TOOLS/apksigner" sign --ks "$KEY" --ks-type PKCS12 --ks-key-alias arcane-anvil \
  --out "$TMP/signed.apk" "$TMP/aligned.apk" </dev/tty
"$TOOLS/zipalign" -c -P 16 4 "$TMP/signed.apk"
"$TOOLS/apksigner" verify --verbose --print-certs "$TMP/signed.apk" > "$BUILD_DIR/signature.txt"
"$TOOLS/aapt" dump badging "$TMP/signed.apk" > "$BUILD_DIR/badging.txt"
"$TOOLS/aapt" dump xmltree "$TMP/signed.apk" AndroidManifest.xml > "$BUILD_DIR/manifest.txt"
python3 scripts/verify-public-apk.py --manifest "$BUILD_DIR/manifest.txt" --badging "$BUILD_DIR/badging.txt" --expected-code "$VERSION_CODE" \
  --signature "$BUILD_DIR/signature.txt" --certificate "$CERT" | tee -a "$LOG"
[[ $(git rev-parse HEAD) == "$COMMIT" && -z $(git status --porcelain --untracked-files=normal) ]] || fail 'Source changed during signing.'
APK="$BUILD_DIR/arcane-anvil-public.apk"
mv -- "$TMP/signed.apk" "$APK"
sha256sum "$APK" > "$BUILD_DIR/SHA256SUMS"
ln -sfnT -- "$APK" "$BUILD_HOME/latest-android.apk"
printf '\nPrivate-signed public APK: %s\nCommit: %s\nNo installation or publication performed.\n' "$APK" "$COMMIT"
