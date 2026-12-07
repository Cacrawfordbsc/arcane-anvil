<p align="center">
  <img src="docs/branding/arcane-anvil-banner.png" alt="Arcane Anvil" width="860">
</p>

<h1 align="center">Arcane Anvil</h1>
<p align="center"><strong>Play. Analyse. Refine.</strong></p>
<p align="center">An independent Forge fork focused on Magic: The Gathering playtesting, game analytics and engine performance.</p>
<p align="center">
  <a href="https://github.com/Cacrawfordbsc/arcane-anvil/releases"><img alt="Releases" src="https://img.shields.io/github/v/release/Cacrawfordbsc/arcane-anvil?include_prereleases&label=prerelease&color=7954b3"></a>
  <img alt="Linux and Android" src="https://img.shields.io/badge/platforms-Linux%20%7C%20Android-7954b3">
  <img alt="Java 17" src="https://img.shields.io/badge/Java-17-7954b3">
  <img alt="GPL 3.0" src="https://img.shields.io/badge/license-GPL--3.0-7954b3">
</p>
<p align="center">
  <a href="https://github.com/Cacrawfordbsc/arcane-anvil/releases">Download</a> ·
  <a href="#features">Features</a> ·
  <a href="#engine-performance">Performance</a> ·
  <a href="#building-from-source">Build from source</a> ·
  <a href="https://github.com/Card-Forge/forge">Upstream Forge</a>
</p>

## About

Arcane Anvil is an independently maintained fork of [Forge](https://github.com/Card-Forge/forge), the open-source rules engine and game simulator for Magic: The Gathering.

Originally created to collect more meaningful data from Commander playtesting, the project has grown to include structured game telemetry, automated regression testing, mobile memory optimisations and a dedicated development release system.

The aim is to make Forge a more useful environment for developing decks, understanding gameplay and investigating performance bottlenecks, while retaining the rules engine and gameplay features that make the original project possible.

Arcane Anvil is an early-stage project for Linux and Android. The v0.2.3 Public Alpha is intended for community testing, not as a replacement for official upstream Forge releases.

## Features

### Playtesting and analytics

Optional game telemetry captures structured data that can be analysed outside the application, including:

- Personal and global turn progression, land plays and zone transitions.
- Spell casts and resolutions, activated abilities and cancelled casting attempts.
- Commander format identification, player elimination reasons and game outcomes.
- Final hands and battlefield snapshots, plus the standard game log.
- Local recording history, individual JSON exports and batch ZIP exports.

Telemetry is intended for reviewing deck performance, identifying recurring gameplay patterns and comparing deck revisions. Exported data can be processed with Python or other analysis tools. Recordings are optional; review exported files before sharing them, especially if they contain decklists or player information.

### Android Low Memory Mode

An optional, persistent setting reduces the memory cost of graphics resources and startup loading. It is particularly useful on devices with constrained memory.

### Independent identity and updates

- Arcane Anvil artwork, launcher icons, splash screens and a violet-charcoal Classic interface palette.
- Independent fork versioning and build identification.
- A fork-specific update checker with checksum verification and user-controlled installation.
- Separate development installation identity and safeguards for upstream integration.

## Engine performance

### Android resource optimisation — available in v0.2.2

Low Memory Mode reduces graphics and native memory requirements. Initial testing on a 4 GB Android tablet reported a 53.3% reduction in startup proportional set size (PSS). Results will vary by device and configuration. This feature is distinct from the shared Java engine optimisation below.

### Game-state snapshot lifecycle — v0.2.3 Public Alpha

Large battlefields and repeated replacement effects can put considerable pressure on the Java heap. Heap profiling identified a reference chain in which historical battlefield snapshots could remain reachable through copied replacement abilities.

The first correction scopes the lifetime of historical state references for eligible synchronous numeric replacement effects, preserving the previous context after resolution. It does not increase the Java heap limit, suppress triggers or introduce card-specific workarounds. The correction resides in the shared game engine, so rebuilt Linux applications also receive it; equivalent Linux performance gains have not yet been measured.

#### Initial Android benchmark

150 Pegasus tokens with Soul Warden and level-two Cleric Class; 512 MiB Java heap limit, Low Memory Mode enabled, telemetry disabled, seed 42. Figures are peak sampled Android Java heap allocation, not total process RAM.

| Workload | Before | After | Result after correction |
| --- | ---: | ---: | --- |
| 150 tokens only | 244.4 MiB | 251.7 MiB | Pass |
| 150 tokens + lifegain triggers | 262.7 MiB | 256.8 MiB | Pass |
| 150 tokens + lifegain and counter triggers | 507.2 MiB | 229.0 MiB | Pass |

The previously stalling scenario completed all 300 trigger resolutions, with approximately **55% lower peak sampled Java allocation**. All five targeted Java regression tests passed.

#### Extended Android stress testing

All five workload sizes completed successfully using Soul Warden and level-two Cleric Class, with telemetry disabled and Low Memory Mode enabled.

| Tokens | Trigger resolutions | Peak sampled Java allocation | Final sampled Java allocation | Result |
| ---: | ---: | ---: | ---: | --- |
| 150 | 300 | 227.0 MiB | 182.8 MiB | Pass |
| 200 | 400 | 235.4 MiB | 187.1 MiB | Pass |
| 250 | 500 | 249.0 MiB | 191.1 MiB | Pass |
| 350 | 700 | 271.3 MiB | 198.9 MiB | Pass |
| 500 | 1,000 | 292.5 MiB | 215.0 MiB | Pass |

The 500-token scenario verified 500 lifegain resolutions, 500 counter-trigger resolutions, 500 counters placed and a final life total of 1,500. Peak Java allocation was 57.1% of the unchanged 512 MiB heap limit. Memory remained broadly stable across approximately 50 minutes of gameplay; the full run reached its result in approximately 51 minutes including startup. An initial watchdog stop was overcome by allowing a longer progress timeout, without changing the engine.

These are controlled development benchmarks, not a guarantee of performance in every game. Larger workloads still incur considerable processing time. The benchmark used an AI-controlled Android scenario; equivalent Linux performance gains and a comparative post-correction heap profile have not yet been measured.

## Download and installation

Visit the [GitHub Releases page](https://github.com/Cacrawfordbsc/arcane-anvil/releases) and select the appropriate Public Alpha release for your platform. Check the release notes for changes and compatibility information.

Verify downloaded packages against the supplied `SHA256SUMS` file. On Linux, from the directory containing the downloaded files:

```bash
sha256sum -c SHA256SUMS --ignore-missing
```

### Linux

1. Install Java 17.
2. Extract the Linux distribution into a new directory.
3. Open a terminal in the extracted application directory and run:

   ```bash
   bash forge.sh
   ```

Use a separate user/cache profile if you want to keep development decks and settings isolated from your upstream Forge installation.

### Android

1. Download the Android APK from the selected release.
2. Open it on your device and authorise installation from that source if required.
3. Install as an update when upgrading a compatible existing Arcane Anvil installation.

The public Android package ID is `com.arcaneanvil.app`, privately signed by the maintainer. It installs separately from the older debug-signed `forge.app.dev` development package; data is not migrated automatically. Updates require the same signing certificate and a compatible version code. Back up important decks and settings before upgrading. Do not uninstall or clear application data merely to work around an installation error. The update checker verifies download checksums and package/signing identity on Android; installation remains manual.

Some game resources are still downloaded from upstream Forge infrastructure. Compatibility with future upstream resource changes is not guaranteed.

## Building from source

The supplied development scripts target an Arch Linux build environment. Requirements include Git, Java 17 and Maven. For Android, the scripts additionally expect Maven 3.8.1 in `~/Tools/apache-maven-3.8.1`, the Android SDK in `~/Android/Sdk`, and Build Tools 35.0.0. Install the required SDK platform and platform-tools as well. Adjust the script paths to suit other environments.

```bash
git clone https://github.com/Cacrawfordbsc/arcane-anvil.git
cd arcane-anvil
git checkout development
```

For a reproducible published build, check out the corresponding release tag instead. The `master` branch is intended for public release source; `development` contains upcoming work.

| Command | Purpose |
| --- | --- |
| `./build-linux.sh` | Build the Linux distribution |
| `./build-android.sh --build-only` | Build and verify the development Android APK without deploying |
| `./build-android-release.sh` | Maintainer-only public Android build with a local private signing key (see [signing guide](docs/android-release-signing.md)) |
| `./build-all.sh --build-only` | Build both platforms without deploying to Android |

With the default script configuration, build output is stored under `~/Projects/forge/ForgeBuilds/`, with convenient `latest-linux` and `latest-android.apk` paths. Build logs and source revision information are recorded for reproducibility.

## Developer testing — v0.2.3

Arcane Anvil includes a dedicated Android benchmark runner designed to reproduce demanding engine workloads on real devices using ADB, including wireless ADB.

The runner supports deterministic scenarios, cold-start comparisons, memory sampling, progress watchdogs, gameplay assertions and diagnostic collection. Dedicated profiling builds can additionally capture Java heap dumps.

| Build | Command | Benchmark activity enabled | Debuggable |
| --- | --- | --- | --- |
| Ordinary | `./build-android.sh --build-only` | No | No |
| Test | `./build-android-test.sh` | Yes | No |
| Profiling | `./build-android-profile.sh` | Yes | Yes |

Test and profiling APKs must not be distributed as public releases. They use the same development package identity and signing method; do not uninstall the existing app to switch between compatible builds. Install the test APK before running a benchmark.

Example reproducible benchmark:

```bash
python3 android-test.py \
  --scenario storm-herd \
  --tokens 150 \
  --variant plain warden cleric \
  --telemetry off \
  --low-memory on \
  --stall-timeout 60 \
  --timeout 300 \
  --yes
```

**Warning:** Each cold-start benchmark force-stops the application. Never run it during a real game. Allow longer progress and overall timeouts for larger scenarios, since slow processing can otherwise be classified as a stall. Heap dumps may contain game data; keep them private unless reviewed.

See `docs/android-test-runner.md` for additional options and diagnostic details.

## Development roadmap

- Continue validating the shared snapshot lifecycle correction across diverse rules interactions and measure Linux performance.
- Investigate CPU costs and scaling in large trigger-heavy games using profiling evidence.
- Extend automated regression coverage and improve progress diagnostics.
- Improve telemetry coverage, recording resilience and analysis workflows.
- Maintain upstream compatibility while keeping fork-specific changes isolated.

## Known limitations

Arcane Anvil is a development project. Some complex or unusually large games may still encounter slowdowns, memory pressure or rules issues. Telemetry may be incomplete if the application terminates unexpectedly; mana payment reversals are not yet explicitly captured. Older installations may require a manual update. The new branding does not replace every inherited Forge interface asset.

## Contributing and reporting issues

Feedback, reproducible bug reports and contributions are welcome. When reporting a problem, include the Arcane Anvil version and build commit, platform, reproduction steps and relevant logs. For performance reports, include device specifications, scenario configuration and available memory measurements. Remove personal data from diagnostic files before sharing.

Use the [repository](https://github.com/Cacrawfordbsc/arcane-anvil) and its available contribution channels for fork-specific work. General Forge questions and upstream contributions are best directed to the original [Forge project](https://github.com/Card-Forge/forge), its [documentation](https://github.com/Card-Forge/forge/wiki) and community. Preserve upstream copyright and licence notices when contributing.

## Credits and licence

Arcane Anvil builds on the work of the Forge developers and contributors. The original project and its community deserve full credit for the underlying rules engine, game simulator and card implementations.

- Upstream: [Card-Forge/forge](https://github.com/Card-Forge/forge)
- Upstream project website: [card-forge.github.io/forge](https://card-forge.github.io/forge/)
- Licence: GNU General Public License v3; see the repository's licence and copyright notices.

Magic: The Gathering is a trademark of Wizards of the Coast. Arcane Anvil is an unofficial, independently maintained project and is not affiliated with, sponsored by or endorsed by Wizards of the Coast. All third-party trademarks and artwork remain the property of their respective owners.
