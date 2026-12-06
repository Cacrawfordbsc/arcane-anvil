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

The existing Android Maven profile builds the alternate package ID and authorities; the script stops at `package`, before the development signer bound to `verify`. It aligns the APK, signs with the local key and verifies the final package ID, manifest, signing certificate and APK signature. The benchmark activity remains present but disabled and protected, rather than being removed from the DEX. Public output is under `~/ForgeBuilds/public/`, with the verified latest APK at `~/ForgeBuilds/public/latest-android.apk`. The script never installs or publishes. A failed build does not update that link.

Before public distribution, test side-by-side installation, normal gameplay, telemetry export, resource downloads and the update downloader. The existing release packager and updater still target development artifacts: do not publish a public APK with the old release script. Public release metadata and the update-channel/package checks need a separate update, including monotonic Android versionCode policy and the pinned public certificate fingerprint. The inherited Maven Android version name remains the upstream snapshot name for now; the app's fork version remains separate.
