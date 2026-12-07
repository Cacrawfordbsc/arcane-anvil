# Public Android release signing

The development, benchmark and profiling scripts still use `forge.app.dev` and the existing development signing identity. The new public build uses `com.arcaneanvil.app` and an owner-controlled PKCS#12 keystore. The public APK has a separate package identity; it is not an in-place upgrade from development. On Android 11+ the existing app-specific OBB paths should separate the two installations; older Android versions may share the existing external Forge directory. Back up decks and settings before testing either version.

## Local setup (one time)

Keep the private key outside the Git checkout. Use the same release certificate for future releases. Do not copy it or its passwords to GitHub, CI, source archives or build logs.

```bash
chmod 700 "$HOME/.config/arcane-anvil/signing"
chmod 600 "$HOME/.config/arcane-anvil/signing/release.p12"
/usr/lib/jvm/java-17-openjdk/bin/keytool -exportcert \
  -keystore "$HOME/.config/arcane-anvil/signing/release.p12" \
  -storetype PKCS12 -alias arcane-anvil \
  -file "$HOME/.config/arcane-anvil/signing/release-cert.der"
sha256sum "$HOME/.config/arcane-anvil/signing/release-cert.der"
```

The DER certificate and its hash are public information, not the private key. Record the hash independently and do not regenerate the certificate when changing builds. The build checks the APK's signer against this certificate. No password is stored; apksigner prompts interactively after the build.

## Build only

From a clean, committed checkout, with no concurrent Maven/test build:

```bash
./build-android-release.sh
```

The existing Android Maven profile builds the alternate package ID and authorities; the script stops at `package`, before the development signer bound to `verify`. It aligns the APK, signs with the local key and verifies the final package ID, manifest, signing certificate and APK signature. The benchmark activity remains present but disabled and protected, rather than being removed from the DEX. Public output is under `~/Projects/forge/ForgeBuilds/public/`, with the verified latest APK at `~/Projects/forge/ForgeBuilds/public/latest-android.apk`. The script never installs or publishes. A failed build does not update that link.

Before public distribution, test side-by-side installation, normal gameplay, telemetry export, resource downloads and the update downloader. Public Android builds derive a monotonic version code from the fork version: `1000000000 + major*1000000 + minor*1000 + patch` (v0.2.3 = 1000002003). The APK is rejected if Maven produces a different code. Before upgrading an earlier test public APK, check its installed version code with `adb shell dumpsys package com.arcaneanvil.app | grep versionCode`. Do not uninstall to resolve a downgrade; investigate instead. The inherited Android version name may still identify the upstream snapshot; the fork version is shown inside the app.

## Package and publish

Only the clean `master` branch can package or publish. Build and package from the final committed source, with the private key available locally:

```bash
./release-forge.sh --build
cd ~/Projects/forge/ForgeBuilds/releases/v0.2.3
sha256sum -c SHA256SUMS
```

The script copies the original Linux installer archive and the privately signed public APK into the release directory and creates `release.json`, `SHA256SUMS` and release notes. Inspect all files and install the exact packaged APK for final validation. It never publishes during packaging. From the repository root, after the final checks pass:

```bash
./release-forge.sh --publish
```

Publication requires an authenticated GitHub CLI, a pushed master commit and matching clean build records. It creates a tag and draft prerelease, verifies server asset digests, then publishes the prerelease. It does not force-push, overwrite an existing release or accept a debug APK. The updater recognises the `public-alpha` channel and `arcane-anvil-vX.Y.Z-*` assets; Android compares the release metadata and downloaded APK identity with its installed certificate and package. Installation remains manual. Older development updaters may need a manual update; the development package does not receive the public APK as an in-place upgrade. If a release draft already exists, inspect it manually rather than deleting it or moving a release tag.
