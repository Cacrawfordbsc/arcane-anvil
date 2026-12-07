# Arcane Anvil v0.2.3 — Android test runner (phase 1)

## Scope

This opt-in developer benchmark uses the existing mobile HostedMatch spectator UI and Forge GameState loader. It is a scripted two-player Puzzle match, **not** a real Commander deck simulation and **not** a test of the human targeting interface. Storm Herd starts on the real game stack via GameState (mana payment is deliberately bypassed); Forge AI chooses targets, takes priority and plays combat. The scenario ends naturally. The runner checks actual token count, life, +1/+1 counters, successful spell/trigger resolutions and winner, rather than treating process survival as success. A fixed game-thread seed and AI profile are used; full determinism across AI threads/device builds is not guaranteed. Normal paid casting and human-input-path tests are future extensions. The memory investigation uses generic trigger workloads, not commander-specific scenarios.

Variants:

| Variant | Battlefield | Expected life after N tokens | Expected counters |
| --- | --- | ---: | ---: |
| plain | 10 Plains | N | 0 |
| warden | 10 Plains, Soul Warden | 2N | 0 |
| cleric | 10 Plains, Soul Warden, Cleric Class level 2 | 3N | N |

Opponent has 40 life and only Plains in its library. Tokens must be 40–500; each test has its own cold process, output directory and deadline. No persistent telemetry or Low Memory Mode settings are changed. The actual low-memory state is reported by Forge. Initial spectator playback speed is FAST to reduce artificial waits; it is not a headless engine run. The benchmark itself adds small logging overhead. Sampled peaks are lower bounds, not exact high-water marks.

## Build and install

Use the feature branch and apply the patch before running the commands below. Do not build in parallel or edit the manifest during a test APK build. The source manifest declares the launcher disabled and protected by android.permission.DUMP. The opt-in wrapper temporarily enables it, restores the source manifest even on ordinary build failure, and calls the usual dev build with a separate output directory. The normal Android build checks both source and packaged manifest states; a hard kill can still leave the source manifest enabled, so check it before any ordinary build. Do not publish the benchmark APK or use its output directory as a release input. Its build metadata may show a dirty suffix because the manifest is intentionally modified while building.

```sh
./build-android-test.sh
adb install --no-streaming -r "$HOME/Projects/forge/ForgeBuilds/anvil-test/latest-android.apk"
```

The package ID and signing method are unchanged, so this is an in-place upgrade (do not uninstall or clear app data). Make sure the tablet is unlocked, connected to ADB, and not playing a real game. Existing resource files should already be present; if assets require download/permission confirmation, finish ordinary startup first. Shell permission to launch the activity and read the export path still need device validation. The wrapper only builds; it never installs automatically. If an install hangs, check the existing session and APK hash before retrying. Do not accumulate install sessions.

## Run

Smoke test:

```sh
python3 android-test.py --scenario storm-herd --tokens 40 --variant plain --telemetry off --low-memory on
```

Memory A/B test (one fresh app process for each):

```sh
python3 android-test.py --scenario storm-herd --tokens 101 --variant cleric --telemetry both --low-memory on --cooldown 120
```

Batch test (only after smoke and A/B tests pass):

```sh
python3 android-test.py --tokens 40 100 250 500 --variant plain warden cleric --telemetry both --low-memory on --runs 1 --continue-on-failure --yes
```

`--device SERIAL` selects a particular connected tablet. Use `--yes` to bypass the single confirmation (the runner force-stops the app before every test; do not use it during a real game). `--timeout 900` is a per-run deadline including startup, `--interval 5` is the external sample interval plus ADB latency, `--cooldown 20` is the default post-result monitoring time, and `--output PATH` changes the PC-side root. By default, the batch stops after its first failure. Ctrl+C stops the host runner; the app may still be running, and partial run files are retained. Use `adb shell am force-stop forge.app.dev` only when you are finished with the test game.

## Trigger watchdog and failure diagnostics

The host controller starts the watchdog once the journal reports `herd_resolved` in the Warden or Cleric workload. Each increase in observed trigger count resets its clock. The default `--stall-timeout 60` detects 60 seconds without recorded trigger progress; `--stall-timeout 0` disables it. Plain games, startup, completed trigger workloads and cooldown are not watched. ADB polling latency and bounded diagnostic commands can delay detection and shutdown. The Android APK currently reports progress every ten resolutions, so a small final unreported tail may be indistinguishable from a stall until `result`. Temporary journal read failures reset the watchdog clock rather than treating an ADB outage as a game freeze. The overall deadline (`--timeout`, default 900) still applies. The watchdog needs a readable device journal and confirmation of the original PID.

```sh
python3 android-test.py --tokens 150 --variant plain warden cleric --telemetry off --low-memory on --stall-timeout 60 --timeout 300 --cooldown 10 --continue-on-failure --yes
```

Failure statuses:

- `heap_exhaustion`: an OutOfMemoryError was captured in the app error event or PID-filtered logs.
- `heap_exhaustion_suspected`: watchdog expired; recent Android allocation is at least 98% of the app-reported maximum and either the last app sample was at least 99% or the latest two post-progress Android samples were at least 98%. This is evidence of heap pressure, not proof of a leak or a Java exception.
- `stalled_gameplay`: watchdog expired without that near-limit evidence.
- `process_crash`: fatal exception/signal or crash reason for the original process.
- `low_memory_kill`: Android reports a low-memory process kill; not necessarily Java heap exhaustion.
- `process_exited`: original PID disappeared, but no crash reason was confirmed.
- `timeout`: overall deadline expired without more specific evidence.

Other existing result/collection/configuration statuses remain unchanged. Before terminating a failed run, the controller attempts bounded PID-filtered logcat, exit history, meminfo, thread listing, per-thread CPU sample, and `/proc/PID/status`, then retrieves the benchmark journal and existing exports. The diagnostic directory records failures or permission denials as well. `runner_force_stop` identifies the controller's own termination attempt; it is not the reason for the preceding failure. The controller checks that the original PID is still present before force-stopping the package. `--keep-frozen` leaves the failed process running for manual inspection and cannot be used with `--continue-on-failure`. Ctrl+C continues to preserve the partial files without requesting a diagnostic force-stop. The ordinary batch stop-on-failure policy is unchanged.

### Optional Java heap snapshot

```sh
python3 android-test.py --tokens 150 --variant cleric --telemetry off --low-memory on --stall-timeout 60 --heap-dump --yes
```

`--heap-dump` attempts `adb shell am dumpheap PID` only for a failed run with the original PID still present, after the initial diagnostic snapshots. It uses a unique temporary path in `/data/local/tmp`, pulls the HPROF into `diagnostics/heap.hprof`, checks its header and transferred size (not its entire internal record structure), and removes the device copy after a successful pull. A failed attempt records the reason and remote path; a partial dump may need manual cleanup. `--heap-dump-timeout 120` bounds the dump and transfer individually. Android may refuse this on a non-debuggable APK or when the VM is exhausted; denial is recorded without replacing the gameplay failure status. Heap dumping may request GC, perturb memory, pause the process or take significant disk space. Use it only on diagnostic repeats, not ordinary timing comparisons. HPROF and diagnostic files may contain sensitive app data; keep them local and share selectively. No manifest, permissions, Java source or game engine changes are needed for this host-side update.

## Results

`~/Projects/forge/ForgeBuilds/android-tests/<timestamp>/summary.json` and `summary.csv` contain a batch summary. Each run includes `summary.json`, `memory.csv`, `meminfo.log`, `logcat.log` (target process only), `app-events.json`, `launch.txt`, and where accessible `device/` (app-written JSONL stages and optional original telemetry JSON). On errors, the runner attempts to collect Android exit-info. Missing telemetry when requested is `collection_error`, not a pass. `telemetry_valid` verifies completed journals, no dropped events and contiguous sequence numbers ending at game_end. The device-side output path is derived from Android's app-specific external files directory; the host obtains the exact path from the `ready` marker and attempts an ADB pull. If firmware denies the pull, the host still has stage markers and memory/logcat; report the failed pull rather than silently assuming success. `--cooldown` samples whatever end-of-game UI is displayed; it does not guarantee a return to the home screen. The next run starts from a fresh process regardless.

Host-only checks:

```sh
python3 -m unittest discover -s tests -p test_android_test.py -v
```

Restore the ordinary non-test build when done (same package, same data):

```sh
./build-android.sh --build-only
adb install --no-streaming -r "$HOME/Projects/forge/ForgeBuilds/latest-android.apk"
```

## Verification at patch delivery

This patch was prepared against the supplied Java source archive. Host-side parser/marker tests and a simulated ADB two-run batch passed; Java 17 syntax parsing and shell syntax checks passed. This is **not** an APK, and full Maven compilation, real-device permission/launch behaviour, actual AI gameplay, Android export retrieval and manifest packaging must still be tested on the Arch Linux build environment and tablet. No engine memory optimisation is included.

## Dedicated profiling APK

`./build-android-profile.sh` temporarily opts into both the benchmark activity and `android:debuggable="true"`, using the same dev build, signing method, package ID and unchanged largeHeap setting. It restores the source manifest on ordinary exit, including build failures. Do not build concurrently or edit the manifest during the build. A hard kill can bypass restoration; inspect the source manifest before another build. The regular build rejects unexpected source and packaged debugging flags, and the normal test APK remains non-debuggable. The profiling APK is placed in `$HOME/Projects/forge/ForgeBuilds/anvil-profile/latest-android.apk` by default; do not publish it or copy it into any release output. Any generated ProGuard mapping text found under the Android target directory is archived alongside the APK.

Install manually from Downloads if ADB installation has hung previously. Verify the installed APK hash and that `adb shell dumpsys package forge.app.dev` reports DEBUGGABLE before attempting a heap dump. Keep the tablet on a trusted ADB connection, and reinstall the ordinary non-debuggable test APK after profiling. The same application data is accessible to debugging tools; heap dumps may contain sensitive data. Do not share them without reviewing the privacy implications. Debugging and heap dumping can alter performance; retain the ordinary benchmark as the acceptance baseline. No guarantee of dump success at heap exhaustion. Milestone-based snapshots are a separate future enhancement.
