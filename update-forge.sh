#!/usr/bin/env bash
# Arcane Anvil Dev: conservative upstream merge, with optional build/deployment.
set -Eeuo pipefail

usage() {
  cat <<'HELP'
Usage: ./update-forge.sh [--check | --build | --deploy] [--reviewed] [--device SERIAL]
  (no options)  Fetch, verify, merge and commit locally; no build or push.
  --check       Fetch and report incoming changes only; no merge/build.
  --build       Merge if needed, then build both platforms without installing APK.
  --deploy      Merge if needed, then build both and install/launch Android via ADB.
  --reviewed    Allow changes to protected files after you have reviewed them.
                Never bypasses patch checks or resolves conflicts.
  --device      ADB serial, only with --deploy.
  --help        Show this help.
HELP
}
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
mode=merge; reviewed=0; serial=''
while (( $# )); do
  case "$1" in
    --check|--build|--deploy) [[ $mode == merge ]] || die 'Choose only one of --check, --build, --deploy.'; mode=${1#--}; shift;;
    --reviewed) reviewed=1; shift;;
    --device) [[ $# -ge 2 && -n $2 && $2 != --* ]] || die '--device needs an ADB serial.'; serial=$2; shift 2;;
    -h|--help) usage; exit 0;;
    *) die "Unknown argument: $1";;
  esac
done
[[ -z $serial || $mode == deploy ]] || die '--device requires --deploy.'
for cmd in git python3 flock tee; do command -v "$cmd" >/dev/null || die "Missing command: $cmd"; done
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
cd "$ROOT"
[[ $(git rev-parse --show-toplevel) == "$ROOT" && -f pom.xml ]] || die 'Put this script in the Forge repository root.'
GIT_DIR=$(git rev-parse --absolute-git-dir)
exec 9>"$GIT_DIR/forge-update.lock"
flock -n 9 || die 'Another Forge update script is running.'
for marker in MERGE_HEAD CHERRY_PICK_HEAD REVERT_HEAD rebase-merge rebase-apply sequencer; do
  [[ ! -e $(git rev-parse --git-path "$marker") ]] || die "Git operation already in progress ($marker). Finish or abort it first."
done
[[ $(git branch --show-current) == development ]] || die 'Switch to development before updating.'
[[ -z $(git status --porcelain --untracked-files=normal) ]] || { git status --short; die 'Commit or move your changes first; this script never stashes or discards them.'; }
url=$(git config --get remote.upstream.url || true)
case "$url" in
  https://github.com/Card-Forge/forge|https://github.com/Card-Forge/forge.git|git@github.com:Card-Forge/forge.git|ssh://git@github.com/Card-Forge/forge.git) ;;
  *) die "Unexpected upstream remote: ${url:-missing}. Expected the official Card-Forge/forge repository.";;
esac
# Store logs in Git metadata, never in the working tree (avoids -dirty builds).
mkdir -p "$GIT_DIR/forge-update-logs"
LOG=$(mktemp "$GIT_DIR/forge-update-logs/update-$(date -u +%Y%m%dT%H%M%SZ)-XXXXXX.log")
exec > >(tee -a "$LOG") 2>&1
printf 'Arcane Anvil Dev upstream update | %s\nLog: %s\n' "$(date -u +%FT%TZ)" "$LOG"

# These checks deliberately fail closed if upstream refactors our custom hooks.
# They are source-level invariants, not a replacement for compilation or gameplay tests.
verify_patches() {
  python3 - <<'PY'
from pathlib import Path
import re, sys, subprocess, xml.etree.ElementTree as ET
errors = []
def read(path):
    try: return Path(path).read_text(encoding='utf-8')
    except (OSError, UnicodeError) as exc:
        errors.append(f'{path}: {exc}')
        return ''
def require(path, *patterns):
    text = read(path)
    for pattern in patterns:
        if not re.search(pattern, text, re.S):
            errors.append(f'{path}: missing expected marker {pattern}')
    return text
require('forge-game/src/main/java/forge/game/zone/MagicStack.java',
        r'\bMAX_TRIGGER_REPEATS\s*=\s*2000\s*;')
require('forge-gui/src/main/java/forge/download/AutoUpdater.java',
        r'\bALLOW_OFFICIAL_APP_UPDATES\s*=\s*false\s*;',
        r'verifyUpdateable\s*\(\s*\)\s*\{\s*if\s*\(\s*!ALLOW_OFFICIAL_APP_UPDATES\s*\)\s*\{\s*return\s+false\s*;')
require('forge-gui-mobile/src/forge/assets/AssetsDownloader.java',
        r'\bALLOW_OFFICIAL_APP_UPDATES\s*=\s*false\s*;',
        r'if\s*\(\s*connectedToInternet\s*&&\s*ALLOW_OFFICIAL_APP_UPDATES\s*\)\s*\{')
pom = 'forge-core/pom.xml'
require(pom, r'<id>generate-fork-build-info</id>', r'<id>add-fork-build-info</id>',
        r'<filter\s+token="UPSTREAM_VERSION"\s+value="\$\{project.version\}"\s*/>',
        r'<filter\s+token="GIT_COMMIT"\s+value="\$\{fork.git.commit\}\$\{fork.git.suffix\}"\s*/>',
        r'<filter\s+token="BUILD_UTC"', r'ForkBuildInfo.java.template')
try:
    xml = ET.parse(pom).getroot()
    ns = {'m': 'http://maven.apache.org/POM/4.0.0'}
    version = xml.findtext('m:properties/m:forge.fork.version', namespaces=ns) or ''
    if not re.fullmatch(r'\d+\.\d+\.\d+(?:[-+][\w.-]+)?', version):
        errors.append(f'{pom}: invalid or missing independent fork version: {version!r}')
    root = ET.parse('pom.xml').getroot()
    upstream = root.findtext('m:properties/m:versionCode', namespaces=ns)
    snapshot = root.findtext('m:properties/m:snapshotName', default='', namespaces=ns)
    if not upstream or root.findtext('m:version', namespaces=ns) != '${revision}':
        errors.append('pom.xml: upstream version structure changed; review compatibility')
    print(f'Fork version: {version}; upstream Maven version: {upstream}{snapshot or ""}')
except (ET.ParseError, OSError) as exc:
    errors.append(f'POM parse failed: {exc}')
require('forge-core/src/main/fork-build/ForkBuildInfo.java.template',
        r'@FORK_VERSION@', r'@UPSTREAM_VERSION@', r'@GIT_COMMIT@', r'@BUILD_UTC@')
require('forge-gui-desktop/src/main/java/forge/view/FView.java', r'ForkBuildInfo\.getDisplayVersion\(\)')
require('forge-gui-desktop/src/main/java/forge/menus/HelpMenu.java', r'ForkBuildInfo\.getDetails\(\)')
splash = require('forge-gui-mobile/src/forge/screens/SplashScreen.java', r'ForkBuildInfo\.getDisplayVersion\(\)')
if splash.count('ForkBuildInfo.getDisplayVersion()') < 2:
    errors.append('SplashScreen.java: expected both version display paths')
require('forge-gui-mobile/src/forge/screens/settings/SettingsPage.java', r'ForkBuildInfo\.getDetails\(\)', r'Build information')
require('forge-gui/src/main/java/forge/download/ForkUpdater.java',
        r'Cacrawfordbsc/arcane-anvil', r'automatic_install_allowed', r'copyVerified\(', r'SHA-256')
require('forge-gui-desktop/src/main/java/forge/menus/HelpMenu.java', r'ForkUpdater\.start\(')
require('forge-gui-mobile/src/forge/screens/settings/SettingsPage.java', r'ForkUpdater\.start\(')
require('forge-core/src/main/fork-build/ForkBuildInfo.java.template', r'getForkVersion\(')
require('release-forge.sh', r'--publish', r'--allow-debug-apk')
require('forge-game/src/main/java/forge/game/Game.java', r'getForkTelemetry\(', r'forkTelemetry\.finish\(')
require('forge-game/src/main/java/forge/game/GameAction.java', r'getForkTelemetry\(\)\.start\(', r'"opening_hand"', r'"kept_hand"')
require('forge-game/src/main/java/forge/game/mulligan/MulliganService.java', r'"mulligan_offer"', r'getForkTelemetry\(\)\.decision\(')
require('forge-game/src/main/java/forge/game/mulligan/AbstractMulligan.java', r'"mulligan_result"')
require('forge-game/src/main/java/forge/game/mulligan/LondonMulligan.java', r'"mulligan_redraw_before_bottom"')
require('forge-game/src/main/java/forge/game/player/Player.java', r'getForkTelemetry\(\)\.draw\(')
require('forge-game/src/main/java/forge/game/telemetry/ForkTelemetry.java', r'forge\.telemetry\.dir', r'TelemetryFile', r'game_end')
require('forge-game/src/main/java/forge/game/telemetry/TelemetryFile.java', r'MAX_EVENTS', r'dropped_events', r'Files\.move')
require('forge-gui-desktop/src/main/java/forge/menus/HelpMenu.java', r'DesktopTelemetryManager\.open\(')
require('forge-gui-mobile/src/forge/screens/settings/SettingsPage.java', r'openTelemetryManager\(')
require('forge-game/src/main/java/forge/game/telemetry/TelemetryStorage.java', r'fork-telemetry-enabled', r'exportAll')
require('forge-game/src/main/java/forge/game/phase/PhaseHandler.java', r'getForkTelemetry\(\)\.turnStarted\(')
require('forge-game/src/main/java/forge/game/zone/MagicStack.java', r'"spell_cast"', r'"spell_resolved"', r'"ability_activated"')
require('forge-game/src/main/java/forge/game/GameAction.java', r'getForkTelemetry\(\)\.zoneChanged\(')
require('forge-game/src/main/java/forge/game/player/Player.java', r'getForkTelemetry\(\)\.landPlayed\(', r'getForkTelemetry\(\)\.discarded\(')
require('forge-game/src/main/java/forge/game/Game.java', r'forkTelemetry\.playerLost\(')
require('forge-game/src/main/java/forge/game/telemetry/ForkTelemetry.java', r'game_end_hand', r'game_end_battlefield', r'build_info', r'personal_turn')
require('forge-game/src/main/java/forge/game/telemetry/TelemetryFile.java', r'telemetry_revision', r'encodeEvent')
require('forge-gui/src/main/java/forge/player/PlayerControllerHuman.java', r'playSpellAbilityWithTelemetry', r'beginCastAttempt', r'endCastAttempt')
require('forge-game/src/main/java/forge/game/telemetry/ForkTelemetry.java', r'captureStandardLog', r'spell_cast_cancelled', r'loss_reason')
require('forge-game/src/main/java/forge/game/telemetry/TelemetryFile.java', r'standard_game_log')
require('forge-gui/src/main/java/forge/model/FModel.java', r'ForkTelemetry\.configure\(')
require('forge-gui/src/main/java/forge/interfaces/IDeviceAdapter.java', r'openTelemetryManager\(')
require('forge-gui/src/main/java/forge/telemetry/TelemetrySummary.java', r'game_end')
require('forge-gui-desktop/src/main/java/forge/telemetry/DesktopTelemetryManager.java', r'exportAll')
require('forge-gui-android/src/forge/app/Main.java', r'TelemetryManagerActivity\.class')
require('forge-gui-android/src/forge/app/TelemetryManagerActivity.java', r'ACTION_CREATE_DOCUMENT', r'ACTION_SEND')
require('forge-gui-android/src/forge/app/TelemetryExportProvider.java', r'MODE_READ_ONLY')
require('forge-gui-android/src/main/AndroidManifest.xml', r'TelemetryManagerActivity', r'TelemetryExportProvider')
require('forge-gui-android/pom.xml', r'\$\{app\.id\.dev\}\.telemetryexport')
require('build-all.sh', r'build-linux\.sh', r'build-android\.sh')
require('build-linux.sh', r'windows-linux')
require('build-android.sh', r'android-dev-build', r'forge\.app\.dev', r'--build-only', r'apksigner')
for f in ('build-all.sh','build-linux.sh','build-android.sh','update-forge.sh','release-forge.sh'):
    if subprocess.run(['bash','-n',f]).returncode: errors.append(f'{f}: Bash syntax check failed')
if errors:
    print('\n'.join('FAILED: '+e for e in errors), file=sys.stderr)
    sys.exit(1)
print('Custom source markers and build script syntax: PASS')
PY
}
protected=(
  forge-gui/src/main/java/forge/player/PlayerControllerHuman.java
  forge-game/src/main/java/forge/game/phase/PhaseHandler.java
  forge-gui/src/main/java/forge/model/FModel.java
  forge-gui/src/main/java/forge/interfaces/IDeviceAdapter.java
  forge-gui/src/main/java/forge/telemetry/
  forge-gui-desktop/src/main/java/forge/telemetry/
  forge-gui-android/src/forge/app/Main.java
  forge-gui-android/src/forge/app/TelemetryManagerActivity.java
  forge-gui-android/src/forge/app/TelemetryExportProvider.java
  forge-gui-android/src/main/AndroidManifest.xml
  forge-game/src/main/java/forge/game/Game.java
  forge-game/src/main/java/forge/game/GameAction.java
  forge-game/src/main/java/forge/game/player/Player.java
  forge-game/src/main/java/forge/game/mulligan/
  forge-game/src/main/java/forge/game/telemetry/
  forge-game/src/test/java/forge/game/telemetry/
  forge-game/src/main/java/forge/game/zone/MagicStack.java
  forge-gui/src/main/java/forge/download/AutoUpdater.java
  forge-gui-mobile/src/forge/assets/AssetsDownloader.java
  forge-core/pom.xml forge-core/src/main/fork-build/
  forge-gui-desktop/src/main/java/forge/view/FView.java
  forge-gui-desktop/src/main/java/forge/menus/HelpMenu.java
  forge-gui-mobile/src/forge/screens/SplashScreen.java
  forge-gui-mobile/src/forge/screens/settings/SettingsPage.java
  forge-gui-android/pom.xml
  forge-gui/src/main/java/forge/download/ForkUpdater.java
  forge-gui/src/test/java/forge/download/ForkUpdaterShould.java
  build-all.sh build-linux.sh build-android.sh update-forge.sh release-forge.sh
)
verify_patches || die 'Current custom source failed verification. No merge attempted.'
before=$(git rev-parse HEAD)
# Keep upstream/master as a remote-tracking ref; never update the local master branch.
git fetch --no-tags upstream refs/heads/master:refs/remotes/upstream/master
upstream=$(git rev-parse --verify refs/remotes/upstream/master^{commit})
base=$(git merge-base "$before" "$upstream") || die 'No common ancestor with official Forge.'
printf 'Current development: %s\nUpstream master:     %s\nCommon ancestor:     %s\n' "$before" "$upstream" "$base"
if git merge-base --is-ancestor "$upstream" "$before"; then
  echo 'Already contains the fetched upstream commit.'
else
  printf '\nIncoming upstream commits: %s\n' "$(git rev-list --count "$before..$upstream")"
  git --no-pager log -10 --oneline "$before..$upstream"
  printf '\nIncoming changes (summary):\n'
  git --no-pager diff --stat "$base" "$upstream" | tail -n 15
  printf '\nUpstream changes to root POM / Android resources / resource downloader (review compatibility):\n'
  git --no-pager diff --name-only "$base" "$upstream" -- pom.xml forge-gui-android/ forge-gui/res/ forge-gui-mobile/src/forge/assets/ | sed -n '1,30p'
fi
if [[ $mode == check ]]; then
  printf '\nProtected files changed by upstream (if any):\n'
  git --no-pager diff --name-only "$base" "$upstream" -- "${protected[@]}"
  echo 'Check only: no merge, build, deployment or push performed.'
  exit 0
fi
# A recovery ref is created before touching the working tree.
if ! git merge-base --is-ancestor "$upstream" "$before"; then
  backup="backup/pre-upstream-$(date -u +%Y%m%dT%H%M%SZ)-${before:0:12}-$$"
  git branch "$backup" "$before"
  echo "Recovery branch: $backup"
  # Disable autostash and rerere for this merge; never reuse conflict resolutions automatically.
  if ! git -c rerere.enabled=false -c merge.autostash=false merge --no-ff --no-commit "$upstream"; then
    echo 'Merge failed. Conflicted paths (if any):'
    git --no-pager diff --name-only --diff-filter=U
    if git rev-parse -q --verify MERGE_HEAD >/dev/null; then
      git merge --abort || die 'Automatic abort failed. Inspect git status; recovery branch retained.'
    fi
    die "Merge stopped; no build or deployment. Recovery: $backup. Review conflicts manually."
  fi
  # On failure, abort ONLY the merge started by this script, not any user's prior work.
  abort_merge() {
    local reason=$1
    git merge --abort || die "Abort failed. Inspect git status; recovery: $backup"
    die "$reason No build or deployment. Recovery: $backup"
  }
  changed=$(git --no-pager diff --cached --name-only HEAD -- "${protected[@]}")
  if [[ -n $changed ]]; then
    printf '\nProtected files changed in proposed merge:\n%s\n' "$changed"
    if (( ! reviewed )); then
      printf 'Review using: git diff %q %q -- <path> (upstream-only changes)\n' "$base" "$upstream"
      echo 'After reviewing, rerun with --reviewed if the changes are safe.'
      abort_merge 'Protected file changes require review.'
    fi
    echo 'Protected file review acknowledged; mandatory checks still apply.'
  fi
  verify_patches || abort_merge 'Proposed merge failed custom source checks.'
  git diff --cached --check || abort_merge 'Proposed merge failed whitespace/conflict-marker checks.'
  # Record the exact upstream hash in the merge commit and log.
  if ! git commit -m "Merge official Forge upstream ${upstream:0:12}" -m "Upstream-Commit: $upstream"; then
    abort_merge 'Merge commit failed.'
  fi
fi
verify_patches || die 'Post-merge verification failed; no build or deployment.'
[[ -z $(git status --porcelain --untracked-files=normal) ]] || die 'Working tree not clean after merge; no build or deployment.'
printf '\nDevelopment commit: %s\nIntegrated upstream: %s\n' "$(git rev-parse HEAD)" "$upstream"
if [[ $mode == build || $mode == deploy ]]; then
  if [[ $mode == build ]]; then
    bash ./build-all.sh --build-only || die 'Build failed; see build logs. Source merge retained.'
  else
    args=(); [[ -z $serial ]] || args+=(--device "$serial")
    bash ./build-all.sh "${args[@]}" || die 'Build/deployment failed; see build logs. Source merge retained.'
  fi
fi
printf '\nFinished. No GitHub push was performed. Log: %s\n' "$LOG"
echo 'Review and test both platforms, then push with: git push origin development'
echo 'Source checks do not prove gameplay or downloaded-resource compatibility.'
