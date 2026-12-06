#!/usr/bin/env bash
# Arcane Anvil Dev: conservative upstream merge, with optional build/deployment.
set -Eeuo pipefail

usage() {
  cat <<'HELP'
Usage: ./update-forge.sh [--check | --verify-only | --build | --deploy] [--reviewed] [--device SERIAL]
  (no options)  Fetch, verify, merge and commit locally; no build or push.
  --check       Fetch and report incoming changes only; no merge/build.
  --verify-only Check local custom source and assets; no fetch, merge, build or push.
                Allowed on feature branches and with staged edits.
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
    --check|--verify-only|--build|--deploy) [[ $mode == merge ]] || die 'Choose only one of --check, --verify-only, --build, --deploy.'; mode=${1#--}; shift;;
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
if [[ $mode != verify-only ]]; then
  [[ $(git branch --show-current) == development ]] || die 'Switch to development before updating.'
  [[ -z $(git status --porcelain --untracked-files=normal) ]] || { git status --short; die 'Commit or move your changes first; this script never stashes or discards them.'; }
else
  echo 'Local verification only: checking current working-tree contents (including staged/unstaged edits).'
fi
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
# BEGIN ARCANE ANVIL BRANDING / MEMORY SAFEGUARDS
import hashlib
for path, patterns in {'README.md': ['^# Arcane Anvil\\b', 'docs/branding/arcane-anvil-banner\\.png', 'Card-Forge/forge'],
 'build-android.sh': ['\\[\\[\\s*"\\$PACKAGE"\\s*!=\\s*forge\\.app\\.dev\\s*\\]\\]', 'apksigner'],
 'forge-core/pom.xml': ['Arcane Anvil Dev \\$\\{forge\\.fork\\.version\\}'],
 'forge-core/src/main/fork-build/ForkBuildInfo.java.template': ['Arcane Anvil Dev v', '@FORK_VERSION@'],
 'forge-game/src/main/java/forge/game/telemetry/ForkTelemetry.java': ['captureStandardLog',
                                                                      'spell_cast_cancelled',
                                                                      'restored_to_origin',
                                                                      'loss_reason'],
 'forge-game/src/main/java/forge/game/telemetry/TelemetryFile.java': ['standard_game_log',
                                                                      'telemetry_revision'],
 'forge-gui-android/pom.xml': ['<manifestApplicationLabel>\\s*Arcane Anvil\\s*</manifestApplicationLabel>',
                               '\\$\\{app\\.id\\.dev\\}\\.telemetryexport'],
 'forge-gui-desktop/pom.xml': ['<directory>src/main/resources</directory>\\s*<filtering>false</filtering>'],
 'forge-gui-desktop/src/main/java/forge/menus/HelpMenu.java': ['About Arcane Anvil',
                                                               '/arcane_anvil/about\\.png'],
 'forge-gui-desktop/src/main/java/forge/screens/home/VHomeUI.java': ['/arcane_anvil/emblem\\.png',
                                                                     'Math\\.min\\(\\(double\\) '
                                                                     'getWidth\\(\\) / iw, \\(double\\) '
                                                                     'getHeight\\(\\) / ih\\)'],
 'forge-gui-desktop/src/main/java/forge/toolbox/FSkin.java': ['ArcaneAnvilPalette\\.isDefault\\(preferredName\\)',
                                                              'ArcaneAnvilPalette\\.rgb\\(name\\(\\)\\)',
                                                              '/arcane_anvil/background\\.png'],
 'forge-gui-desktop/src/main/java/forge/view/FNavigationBar.java': ['new FButton\\("Arcane Anvil"\\)',
                                                                    '0x7545BE',
                                                                    'btnForge\\.setRolloverEnabled\\(true\\)'],
 'forge-gui-desktop/src/main/java/forge/view/FView.java': ['ForkBuildInfo\\.getDisplayVersion\\(\\)',
                                                           '/arcane_anvil/icon\\.png'],
 'forge-gui-desktop/src/main/java/forge/view/SplashFrame.java': ['/arcane_anvil/splash\\.png',
                                                                 'Arcane Anvil is an independent fork of '
                                                                 'Forge',
                                                                 '0x7545BE'],
 'forge-gui-mobile/src/forge/Forge.java': ['forkLowMemoryMode\\s*=\\s*GuiBase\\.isAndroid\\(\\)\\s*&&\\s*getForgePreferences\\(\\)\\.getPrefBoolean\\(FPref\\.FORK_LOW_MEMORY\\)',
                                           'if \\(forkLowMemoryMode\\) cacheSize = 24;',
                                           'disposeTextures = forkLowMemoryMode \\|\\|',
                                           '!forkLowMemoryMode && textureFiltering',
                                           'logForkMemory\\('],
 'forge-gui-mobile/src/forge/animation/GifAnimation.java': ['animation = skipDecode \\? null : '
                                                            'GifDecoder\\.loadGIFAnimation',
                                                            'if \\(animation == null\\) return;'],
 'forge-gui-mobile/src/forge/assets/Assets.java': ['Forge\\.isForkLowMemoryMode\\(\\)\\s*&&\\s*"demo\\.gif"\\.equals\\(file\\.name\\(\\)\\)'],
 'forge-gui-mobile/src/forge/assets/FSkin.java': ['fallback_skin/arcane_anvil_logo\\.png',
                                                  'fallback_skin/arcane_anvil_splash\\.png',
                                                  'fallback_skin/arcane_anvil_background\\.png',
                                                  'ArcaneAnvilPalette\\.isDefault\\(preferredName\\)',
                                                  'ArcaneAnvilPalette\\.rgb\\(c\\.name\\(\\)\\)'],
 'forge-gui-mobile/src/forge/assets/ImageCache.java': ['Forge\\.isForkLowMemoryMode\\(\\)\\) capacity = '
                                                       'Math\\.min\\(capacity, 24\\)',
                                                       '!Forge\\.isForkLowMemoryMode\\(\\).*?UI_ANDROID_ORIGINAL_TEXTURE_QUALITY'],
 'forge-gui-mobile/src/forge/screens/SplashScreen.java': ['Welcome to Arcane Anvil',
                                                          'Arcane Anvil is an independent fork of Forge',
                                                          'h = getWidth\\(\\) / backgroundRatio;',
                                                          'w = getHeight\\(\\) \\* backgroundRatio;'],
 'forge-gui-mobile/src/forge/screens/home/HomeScreen.java': ['Math\\.min\\(w / iw, h / ih\\)',
                                                             'g\\.drawImage\\(logo, dx, dy, dw, dh\\)'],
 'forge-gui-mobile/src/forge/screens/settings/SettingsPage.java': ['FPref\\.FORK_LOW_MEMORY',
                                                                   'Low Memory Mode \\(restart required\\)'],
 'forge-gui/src/main/java/forge/localinstance/properties/ForgePreferences.java': ['FORK_LOW_MEMORY\\("false"\\)'],
 'forge-gui/src/main/java/forge/localinstance/skin/ArcaneAnvilPalette.java': ['class ArcaneAnvilPalette',
                                                                              'case "CLR_ACTIVE": return '
                                                                              '0x7545BE;',
                                                                              'case "CLR_TEXT": return '
                                                                              '0xEDE7F8;'],
 'release-forge.sh': ['REPO\\s*=\\s*[\'\\"]Cacrawfordbsc/arcane-anvil[\'\\"]', 'Arcane Anvil Dev']}.items():
    require(path, *patterns)

# Check the actual manifest and label resource, not just occurrences in comments.
try:
    android = '{http://schemas.android.com/apk/res/android}'
    manifest = ET.parse('forge-gui-android/src/main/AndroidManifest.xml').getroot()
    app = manifest.find('application')
    if app is None:
        errors.append('Android manifest: missing application element')
    else:
        for key, expected in {'label':'@string/arcane_anvil_app_name',
                               'icon':'@mipmap/arcane_anvil_launcher',
                               'roundIcon':'@mipmap/arcane_anvil_round'}.items():
            if app.get(android + key) != expected:
                errors.append('Android manifest: unexpected application ' + key)
        if manifest.get('package') != 'forge.app':
            errors.append('Android manifest: source package identity changed')
    strings = ET.parse('forge-gui-android/res/values/strings.xml').getroot()
    labels = [e.text for e in strings.findall('string') if e.get('name') == 'arcane_anvil_app_name']
    if labels != ['Arcane Anvil']:
        errors.append('Android strings: Arcane Anvil label missing or changed')
    # Preserve the package/label declarations from the validated Maven configuration.
    # The build script separately verifies the compiled APK has package forge.app.dev.
    for path, expected in {'forge-gui-android/pom.xml': {'app.id.dev': ['forge.app.dev'], 'manifestApplicationLabel': ['Arcane Anvil']}}.items():
        tree = ET.parse(path).getroot()
        current = {tag: sorted((e.text or '').strip() for e in tree.iter('{http://maven.apache.org/POM/4.0.0}'+tag))
                   for tag in expected}
        if current != expected:
            errors.append(path + ': Android package/label declarations changed; review and update safeguard deliberately')
except (OSError, ET.ParseError) as exc:
    errors.append('Android branding XML verification failed: ' + str(exc))

# These digests pin the approved artwork. Intentional artwork updates require an
# explicit digest update in this block; --reviewed never skips this validation.
for path, expected in {'AppIcon.png': '3160a3ceb0764867ce90381affb403dd61370435ba83ed64939db462c30f3f5d',
 'docs/branding/arcane-anvil-banner.png': '1b9d90f9b1ca6ffba3e1bef89b074b84450a415dbbb066eea786175157a766b0',
 'forge-gui-android/assets/fallback_skin/arcane_anvil_background.png': 'd91711f2d947e7296c896bdc53eff6a1a917e87d21350c3e743dc16ed6b83f73',
 'forge-gui-android/assets/fallback_skin/arcane_anvil_logo.png': '8e5d39950f77ae555a6b5ccea2f05c967ccc411c7086547193ad1e15695c17a7',
 'forge-gui-android/assets/fallback_skin/arcane_anvil_splash.png': '33c2851d85aebabacf2523ecf3913f871b1683a2179855c00ab6dbc92c20716e',
 'forge-gui-android/res/drawable-nodpi/arcane_anvil_foreground.png': '9f4a605c082c893083e470063cd4dcd630023c6f84d2a6445f3b57fb67cf402e',
 'forge-gui-android/res/mipmap-anydpi-v26/arcane_anvil_launcher.xml': 'fb0fd735abb2218744f8d35e8aaae8876b3cb92291eb1fc0bbf97c8ef42d5c25',
 'forge-gui-android/res/mipmap-anydpi-v26/arcane_anvil_round.xml': 'fb0fd735abb2218744f8d35e8aaae8876b3cb92291eb1fc0bbf97c8ef42d5c25',
 'forge-gui-android/res/mipmap-hdpi/arcane_anvil_launcher.png': 'a19596f00e5e55f5a93b95be24001961150df4cd419779552933c25aae182780',
 'forge-gui-android/res/mipmap-hdpi/arcane_anvil_round.png': 'a19596f00e5e55f5a93b95be24001961150df4cd419779552933c25aae182780',
 'forge-gui-android/res/mipmap-mdpi/arcane_anvil_launcher.png': '22e0b6f39c62586078d2fbbb42bce19127f9cd780a218f0dddb6a88c1a24a2ff',
 'forge-gui-android/res/mipmap-mdpi/arcane_anvil_round.png': '22e0b6f39c62586078d2fbbb42bce19127f9cd780a218f0dddb6a88c1a24a2ff',
 'forge-gui-android/res/mipmap-xhdpi/arcane_anvil_launcher.png': '3a1b183ba94b314ed07b42ccea5819acf4f173b87cbe995f67e2e18804a6dd1d',
 'forge-gui-android/res/mipmap-xhdpi/arcane_anvil_round.png': '3a1b183ba94b314ed07b42ccea5819acf4f173b87cbe995f67e2e18804a6dd1d',
 'forge-gui-android/res/mipmap-xxhdpi/arcane_anvil_launcher.png': '23d925cc53005de2d306fde594fddf8edc1c955d2fcf419370cfa2c6e8367250',
 'forge-gui-android/res/mipmap-xxhdpi/arcane_anvil_round.png': '23d925cc53005de2d306fde594fddf8edc1c955d2fcf419370cfa2c6e8367250',
 'forge-gui-android/res/mipmap-xxxhdpi/arcane_anvil_launcher.png': '1ecb322328754d638ccb6d4ccaba31e7c1964798d731c1f2a24a0c8e6ea1842f',
 'forge-gui-android/res/mipmap-xxxhdpi/arcane_anvil_round.png': '1ecb322328754d638ccb6d4ccaba31e7c1964798d731c1f2a24a0c8e6ea1842f',
 'forge-gui-android/res/values/arcane_anvil_colors.xml': '626c220a06ec297883e89a2fa77bff8fc114e72bce652ff0d5c5c6d40707034e',
 'forge-gui-desktop/src/main/resources/arcane_anvil/about.png': 'c20f0001e4291d763bfb01df2deefaa6b98237e96503831fd797748fa13d555a',
 'forge-gui-desktop/src/main/resources/arcane_anvil/background.png': 'd91711f2d947e7296c896bdc53eff6a1a917e87d21350c3e743dc16ed6b83f73',
 'forge-gui-desktop/src/main/resources/arcane_anvil/emblem.png': '5edf431f92342c34617dce89a5bec37b192fb10e7278975fc975df53f4b84de4',
 'forge-gui-desktop/src/main/resources/arcane_anvil/icon.png': 'a93fefe4d63cec6af25c83d7771913ebf6eb56784514c46b02c9149869751a6b',
 'forge-gui-desktop/src/main/resources/arcane_anvil/splash.png': '57f005cfdfcc6a899c6d16c41ba5a5dfc6b2c6d5941a9fb5a2e650d9a177c31a'}.items():
    try:
        asset = Path(path)
        if asset.is_symlink() or not asset.is_file():
            raise OSError('missing or not a regular file')
        if hashlib.sha256(asset.read_bytes()).hexdigest() != expected:
            errors.append(path + ': approved artwork SHA-256 changed')
    except OSError as exc:
        errors.append(path + ': ' + str(exc))
# END ARCANE ANVIL BRANDING / MEMORY SAFEGUARDS
if errors:
    print('\n'.join('FAILED: '+e for e in errors), file=sys.stderr)
    sys.exit(1)
print('Custom source markers and build script syntax: PASS')
PY
}
protected=(
  # Arcane Anvil validated fork paths (in addition to the older safeguards).
  AppIcon.png
  README.md
  docs/branding/
  docs/branding/arcane-anvil-banner.png
  forge-core/src/main/fork-build/ForkBuildInfo.java.template
  forge-game/src/main/java/forge/game/telemetry/ForkTelemetry.java
  forge-game/src/main/java/forge/game/telemetry/TelemetryFile.java
  forge-game/src/test/java/forge/game/telemetry/TelemetryCorrectionShould.java
  forge-game/src/test/java/forge/game/telemetry/TelemetryLifecycleShould.java
  forge-gui-android/assets/fallback_skin/arcane_anvil_background.png
  forge-gui-android/assets/fallback_skin/arcane_anvil_logo.png
  forge-gui-android/assets/fallback_skin/arcane_anvil_splash.png
  forge-gui-android/res/drawable-nodpi/arcane_anvil_foreground.png
  forge-gui-android/res/mipmap-anydpi-v26/arcane_anvil_launcher.xml
  forge-gui-android/res/mipmap-anydpi-v26/arcane_anvil_round.xml
  forge-gui-android/res/mipmap-hdpi/arcane_anvil_launcher.png
  forge-gui-android/res/mipmap-hdpi/arcane_anvil_round.png
  forge-gui-android/res/mipmap-mdpi/arcane_anvil_launcher.png
  forge-gui-android/res/mipmap-mdpi/arcane_anvil_round.png
  forge-gui-android/res/mipmap-xhdpi/arcane_anvil_launcher.png
  forge-gui-android/res/mipmap-xhdpi/arcane_anvil_round.png
  forge-gui-android/res/mipmap-xxhdpi/arcane_anvil_launcher.png
  forge-gui-android/res/mipmap-xxhdpi/arcane_anvil_round.png
  forge-gui-android/res/mipmap-xxxhdpi/arcane_anvil_launcher.png
  forge-gui-android/res/mipmap-xxxhdpi/arcane_anvil_round.png
  forge-gui-android/res/values/arcane_anvil_colors.xml
  forge-gui-android/res/values/strings.xml
  forge-gui-desktop/pom.xml
  forge-gui-desktop/src/main/java/forge/screens/home/VHomeUI.java
  forge-gui-desktop/src/main/java/forge/toolbox/FSkin.java
  forge-gui-desktop/src/main/java/forge/view/FNavigationBar.java
  forge-gui-desktop/src/main/java/forge/view/SplashFrame.java
  forge-gui-desktop/src/main/resources/arcane_anvil/
  forge-gui-desktop/src/main/resources/arcane_anvil/about.png
  forge-gui-desktop/src/main/resources/arcane_anvil/background.png
  forge-gui-desktop/src/main/resources/arcane_anvil/emblem.png
  forge-gui-desktop/src/main/resources/arcane_anvil/icon.png
  forge-gui-desktop/src/main/resources/arcane_anvil/splash.png
  forge-gui-mobile/src/forge/Forge.java
  forge-gui-mobile/src/forge/animation/GifAnimation.java
  forge-gui-mobile/src/forge/assets/Assets.java
  forge-gui-mobile/src/forge/assets/FSkin.java
  forge-gui-mobile/src/forge/assets/ImageCache.java
  forge-gui-mobile/src/forge/screens/home/HomeScreen.java
  forge-gui/src/main/java/forge/localinstance/properties/ForgePreferences.java
  forge-gui/src/main/java/forge/localinstance/skin/ArcaneAnvilPalette.java
  pom.xml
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
if [[ $mode == verify-only ]]; then
  echo 'Local verification passed. No fetch, merge, build, deployment or push performed.'
  exit 0
fi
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
# Do not merge a change to the running updater itself, even with --reviewed.
if ! git merge-base --is-ancestor "$upstream" "$before"; then
  if ! git diff --quiet "$base" "$upstream" -- update-forge.sh; then
    die 'Upstream changed update-forge.sh itself; review and integrate manually.'
  fi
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
