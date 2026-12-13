package forge.download;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import forge.util.ForkBuildInfo;

import javax.net.ssl.HttpsURLConnection;
import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Verified release downloader. Android installation is a separate, explicit user action. */
public final class ForkUpdater {
    private static final String REPO = "Cacrawfordbsc/arcane-anvil";
    private static final String BASE = "https://github.com/" + REPO;
    private static final String API = "https://api.github.com/repos/" + REPO + "/releases";
    private static final long MAX_BINARY = 2L * 1024 * 1024 * 1024;
    private static final int MAX_JSON = 4 * 1024 * 1024;
    private static final int PAGE_SIZE = 30;
    private static final int MAX_PAGES = 10;
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private static final String TITLE = "Arcane Anvil updates";

    private ForkUpdater() { }

    public enum Platform {
        LINUX("linux", "-linux.tar.bz2", "tar.bz2"),
        ANDROID("android", "-android.apk", "apk");
        final String key, suffix, format;
        Platform(String key, String suffix, String format) {
            this.key = key; this.suffix = suffix; this.format = format;
        }
    }

    public interface AndroidIdentity {
        String packageId();
        String certificateSha256() throws IOException;
        long versionCode() throws IOException;
        void verifyArchive(File apk, long expectedCode) throws IOException;
        default boolean supportsInstall() { return false; }
        default void requestInstall(File apk, long expectedCode, long size, String sha256) throws IOException {
            throw new IOException("Installation is not supported by this platform adapter");
        }
    }

    public interface Ui {
        void post(Runnable task);
        void message(String title, String message);
        void confirm(String title, String message, Consumer<Boolean> answer);
        default void confirmInstall(String title, String message, Consumer<Boolean> answer) {
            // Existing UI implementations remain download-only.
            answer.accept(false);
            message(title, message);
        }
    }

    static final class Asset {
        final String name, url, hash;
        final long size;
        Asset(String name, String url, String hash, long size) {
            this.name = name; this.url = url; this.hash = hash; this.size = size;
        }
    }

    static final class Release {
        final String version, upstream, commit;
        final Asset binary;
        final long androidCode;
        Release(String version, String upstream, String commit, Asset binary, long androidCode) {
            this.version = version; this.upstream = upstream; this.commit = commit; this.binary = binary; this.androidCode = androidCode;
        }
    }

    // UI callbacks are always dispatched by the caller's platform adapter.
    public static void start(Platform platform, File userDirectory, Ui ui) {
        start(platform, userDirectory, ui, null);
    }

    public static void start(Platform platform, File userDirectory, Ui ui, AndroidIdentity identity) {
        if (!BUSY.compareAndSet(false, true)) {
            ui.message(TITLE, "An update check or download is already running.");
            return;
        }
        worker("forge-dev-update-check", () -> {
            try {
                String current = ForkBuildInfo.getForkVersion();
                require(platform != Platform.ANDROID || identity != null, "Android signing identity unavailable.");
                boolean publicRelease = platform == Platform.LINUX || "com.arcaneanvil.app".equals(identity.packageId());
                require(platform != Platform.ANDROID || publicRelease || "forge.app.dev".equals(identity.packageId()), "Unknown Android package.");
                Release release = check(platform, publicRelease, identity);
                if (release == null) {
                    finish(ui, "Installed: v" + current + "\nNo compatible published Arcane Anvil prerelease found.");
                    return;
                }
                String versions = "Installed: v" + current + "\nAvailable: v" + release.version
                        + "\nUpstream: " + release.upstream + "\nSource: " + release.commit.substring(0, 12);
                int comparison = compareVersions(release.version, current);
                if (comparison < 0) {
                    finish(ui, versions + "\nNo newer version available. Downgrades are not offered.");
                    return;
                }
                if (identity != null && comparison > 0) {
                    require(release.androidCode > identity.versionCode(), "Newer release must increase the Android version code.");
                }
                versions += comparison == 0 ? "\nAlready at this version; you may download a verified copy."
                        : "\nA newer compatible release is available.";
                boolean offerInstall = canOfferInstall(platform, identity, comparison);
                String notice = platform == Platform.ANDROID
                        ? "\nAPK package, signing identity and version code will be checked against this installation. Android verifies the signature again during manual installation."
                        : "\nExtract manually into a new directory. Do not overwrite your running installation.";
                String details = versions + String.format(Locale.ROOT, "\nDownload: %.1f MiB", release.binary.size / 1048576.0)
                        + "\nResources may not match a newer engine." + notice
                        + (offerInstall ? "\n\nDownload and verify? You can choose whether to install afterwards."
                                : "\n\nDownload and verify only? Nothing will be installed.");
                ui.post(() -> ui.confirm(TITLE, details, accepted -> {
                    if (!accepted) { BUSY.set(false); return; }
                    worker("forge-dev-update-download", () -> {
                        try {
                            Path path = download(release.binary, userDirectory.toPath().resolve("fork-updates"), identity, release.androidCode);
                            String verified = (identity == null ? "SHA-256 and size verified." : "SHA-256, size and APK identity verified.")
                                    + " Saved to:\n" + path.toAbsolutePath();
                            if (!offerInstall) {
                                finish(ui, verified + "\n\nNo installation was attempted." + notice);
                            } else {
                                ui.post(() -> ui.confirmInstall(TITLE, verified
                                        + "\n\nInstall the verified update? Android will ask for confirmation. Finish any active game first.", install -> {
                                    try {
                                        if (install) identity.requestInstall(path.toFile(), release.androidCode, release.binary.size, release.binary.hash);
                                    } catch (Exception ex) { ui.message(TITLE, failure(ex)); }
                                    finally { BUSY.set(false); }
                                }));
                            }
                        } catch (Exception ex) { finish(ui, failure(ex)); }
                    });
                }));
            } catch (Exception ex) { finish(ui, failure(ex)); }
        });
    }

    static boolean canOfferInstall(Platform platform, AndroidIdentity identity, int comparison) {
        return platform == Platform.ANDROID && comparison > 0 && identity != null
                && "com.arcaneanvil.app".equals(identity.packageId()) && identity.supportsInstall();
    }

    private static void worker(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
    }

    private static void finish(Ui ui, String message) {
        ui.post(() -> {
            BUSY.set(false);
            ui.message(TITLE, message);
        });
    }

    private static String failure(Exception ex) {
        // Avoid showing signed redirect URLs, remote content, or authentication details.
        if (ex instanceof UpdateException) return "Update failed: " + ex.getMessage();
        return "Update failed (" + ex.getClass().getSimpleName() + "). Check network access and free space, then retry. Nothing installed.";
    }

    private static final class UpdateException extends IOException {
        UpdateException(String message) { super(message); }
    }

    private static void require(boolean ok, String message) throws IOException {
        if (!ok) throw new UpdateException(message);
    }

    static boolean validVersion(String s) {
        return s != null && s.matches("(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})");
    }

    static int compareVersions(String a, String b) throws IOException {
        require(validVersion(a) && validVersion(b), "Unsupported version format.");
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < 3; i++) {
            int c = Integer.compare(Integer.parseInt(x[i]), Integer.parseInt(y[i]));
            if (c != 0) return c;
        }
        return 0;
    }

    private static String text(JsonObject obj, String field) throws IOException {
        JsonElement value = obj.get(field);
        require(value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString(), "Invalid metadata field: " + field);
        return value.getAsString();
    }
    private static boolean bool(JsonObject obj, String field) throws IOException {
        JsonElement value = obj.get(field);
        require(value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean(), "Invalid metadata field: " + field);
        return value.getAsBoolean();
    }
    private static long number(JsonObject obj, String field) throws IOException {
        JsonElement value = obj.get(field);
        require(value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
                && value.getAsString().matches("0|[1-9][0-9]{0,17}"), "Invalid metadata field: " + field);
        return Long.parseLong(value.getAsString());
    }
    private static JsonObject object(JsonObject obj, String field) throws IOException {
        JsonElement value = obj.get(field);
        require(value != null && value.isJsonObject(), "Invalid metadata object: " + field);
        return value.getAsJsonObject();
    }

    // GitHub list endpoint includes prereleases. Ignore drafts and non-numeric tags.
    static JsonObject newerCandidate(JsonArray page, JsonObject best) throws IOException {
        for (JsonElement value : page) {
            JsonObject item = value.getAsJsonObject();
            if (bool(item, "draft") || !bool(item, "prerelease")) continue;
            String tag = text(item, "tag_name");
            if (!tag.startsWith("v") || !validVersion(tag.substring(1))) continue;
            if (best == null || compareVersions(tag.substring(1), text(best, "tag_name").substring(1)) > 0) best = item;
        }
        return best;
    }

    static boolean hasAsset(JsonObject listing, String name) throws IOException {
        for (JsonElement entry : listing.getAsJsonArray("assets")) {
            if (name.equals(text(entry.getAsJsonObject(), "name"))) return true;
        }
        return false;
    }

    private static String binaryName(String tag, Platform platform, boolean publicRelease) {
        return (publicRelease ? "arcane-anvil-" : "forge-dev-") + tag + platform.suffix;
    }

    static JsonObject compatibleCandidate(JsonArray page, JsonObject best, Platform platform, boolean publicRelease) throws IOException {
        JsonArray candidates = new JsonArray();
        for (JsonElement value : page) {
            JsonObject item = value.getAsJsonObject();
            String tag = text(item, "tag_name");
            if (hasAsset(item, binaryName(tag, platform, publicRelease))) candidates.add(item);
        }
        return newerCandidate(candidates, best);
    }

    private static Release check(Platform platform, boolean publicRelease, AndroidIdentity identity) throws IOException {
        JsonObject best = null;
        boolean complete = false;
        for (int page = 1; page <= MAX_PAGES; page++) {
            JsonArray entries = JsonParser.parseString(readJson(API + "?per_page=" + PAGE_SIZE + "&page=" + page, null)).getAsJsonArray();
            best = compatibleCandidate(entries, best, platform, publicRelease);
            if (entries.size() < PAGE_SIZE) { complete = true; break; }
        }
        require(complete, "Too many releases to scan safely; use the GitHub releases page.");
        if (best == null) return null;
        Asset manifest = githubAsset(best, "release.json", MAX_JSON);
        JsonObject metadata = JsonParser.parseString(readJson(manifest.url, manifest)).getAsJsonObject();
        return validate(best, metadata, platform, publicRelease, identity);
    }

    private static Asset githubAsset(JsonObject release, String name, long limit) throws IOException {
        String tag = text(release, "tag_name");
        String expected = BASE + "/releases/download/" + tag + "/" + name;
        Asset result = null;
        for (JsonElement entry : release.getAsJsonArray("assets")) {
            JsonObject asset = entry.getAsJsonObject();
            if (!name.equals(text(asset, "name"))) continue;
            require(result == null, "Duplicate release asset: " + name);
            String digest = text(asset, "digest");
            long size = number(asset, "size");
            require("uploaded".equals(text(asset, "state")) && expected.equals(text(asset, "browser_download_url"))
                    && digest.matches("sha256:[0-9a-f]{64}") && size > 0 && size <= limit,
                    "Invalid GitHub asset identity, digest or size: " + name);
            result = new Asset(name, expected, digest.substring(7), size);
        }
        require(result != null, "Release is missing " + name + ".");
        return result;
    }

    static Release validate(JsonObject listing, JsonObject manifest, Platform platform) throws IOException {
        return validate(listing, manifest, platform, false, null);
    }

    static Release validate(JsonObject listing, JsonObject manifest, Platform platform, boolean publicRelease, AndroidIdentity identity) throws IOException {
        String version = text(manifest, "fork_version");
        String tag = text(listing, "tag_name");
        require(validVersion(version) && tag.equals("v" + version) && tag.equals(text(manifest, "tag"))
                && REPO.equals(text(manifest, "repository")) && number(manifest, "schema_version") == 1
                && (publicRelease ? "public-alpha" : "development").equals(text(manifest, "channel")) && bool(manifest, "prerelease")
                && bool(listing, "prerelease") && !bool(listing, "draft") && !bool(manifest, "automatic_install_allowed"),
                "Release manifest is not a supported Arcane Anvil prerelease.");
        String commit = text(manifest, "source_commit");
        String upstream = text(manifest, "upstream_version");
        require(commit.matches("[0-9a-f]{40}") && upstream.matches("[0-9A-Za-z][0-9A-Za-z.+-]{0,63}"), "Invalid source or upstream version.");
        String name = binaryName(tag, platform, publicRelease);
        Asset asset = githubAsset(listing, name, MAX_BINARY);
        JsonObject binary = object(object(manifest, "artifacts"), platform.key);
        require(name.equals(text(binary, "name")) && asset.url.equals(text(binary, "download_url"))
                && asset.size == number(binary, "size_bytes") && asset.hash.equals(text(binary, "sha256"))
                && platform.format.equals(text(binary, "format")), "Manifest and GitHub binary metadata do not match.");
        long androidCode = 0;
        if (platform == Platform.ANDROID) {
            JsonObject apk = object(binary, "apk");
            androidCode = number(apk, "version_code");
            String expectedPackage = publicRelease ? "com.arcaneanvil.app" : "forge.app.dev";
            String cert = text(apk, "signing_certificate_sha256");
            require(expectedPackage.equals(text(apk, "package_id")) && androidCode > 0 && androidCode <= 2100000000L
                    && (publicRelease ? "private-release" : "development-debug").equals(text(apk, "signing_type"))
                    && cert.matches("[0-9a-f]{64}"), "Unexpected Android package metadata.");
            require(!publicRelease || identity != null, "Public Android signing identity required.");
            if (identity != null) {
                require(expectedPackage.equals(identity.packageId()) && cert.equals(identity.certificateSha256()), "Release signer or package differs from installed application.");
                require(androidCode >= identity.versionCode(), "Android version code would downgrade the installed application.");
            }
        }
        return new Release(version, upstream, commit, asset, androidCode);
    }

    static boolean allowedUrl(URL url, boolean api) {
        if (!"https".equalsIgnoreCase(url.getProtocol()) || url.getUserInfo() != null || url.getRef() != null
                || (url.getPort() != -1 && url.getPort() != 443)) return false;
        String host = url.getHost().toLowerCase(Locale.ROOT);
        if (api) return host.equals("api.github.com") && url.getPath().equals("/repos/" + REPO + "/releases");
        return (host.equals("github.com") && url.getPath().startsWith("/" + REPO + "/releases/download/"))
                || host.equals("release-assets.githubusercontent.com") || host.equals("objects.githubusercontent.com")
                || host.equals("github-releases.githubusercontent.com");
    }

    private static HttpsURLConnection connect(String address, boolean api) throws IOException {
        URL url = new URL(address);
        for (int i = 0; i < 6; i++) {
            require(allowedUrl(url, api), "Untrusted update URL or redirect.");
            HttpsURLConnection conn = (HttpsURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("User-Agent", "Arcane-Anvil-Updater/1");
            conn.setRequestProperty("Accept-Encoding", "identity");
            if (api) conn.setRequestProperty("Accept", "application/vnd.github+json");
            boolean keep = false;
            try {
                int status = conn.getResponseCode();
                if (status == 200) { keep = true; return conn; }
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = conn.getHeaderField("Location");
                    require(!api && location != null, "Unexpected update redirect.");
                    url = new URL(url, location);
                } else throw new UpdateException("GitHub returned HTTP " + status + ". Public releases and network access are required.");
            } finally { if (!keep) conn.disconnect(); }
        }
        throw new UpdateException("Too many download redirects.");
    }

    private static String readJson(String url, Asset expected) throws IOException {
        HttpsURLConnection conn = connect(url, expected == null);
        try (InputStream input = conn.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            if (expected != null) copyVerified(input, output, expected.size, expected.hash);
            else copyLimited(input, output, MAX_JSON);
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        } finally { conn.disconnect(); }
    }

    private static void copyLimited(InputStream input, OutputStream output, long limit) throws IOException {
        byte[] buffer = new byte[65536];
        long count = 0;
        for (int n; (n = input.read(buffer)) != -1;) {
            count += n;
            require(count <= limit, "Response exceeds the expected size.");
            output.write(buffer, 0, n);
        }
    }

    /** Verify the exact bytes copied, including when staging an Android installation session. */
    public static void copyVerified(InputStream input, OutputStream output, long size, String sha256) throws IOException {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException ex) { throw new IOException(ex); }
        byte[] buffer = new byte[65536];
        long count = 0;
        for (int n; (n = input.read(buffer)) != -1;) {
            count += n;
            require(count <= size, "Download exceeds the expected size.");
            digest.update(buffer, 0, n);
            output.write(buffer, 0, n);
        }
        require(count == size, "Download size mismatch.");
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        require(hex.toString().equals(sha256), "SHA-256 mismatch. Download rejected.");
    }

    private static Path download(Asset asset, Path directory, AndroidIdentity identity, long code) throws IOException {
        Files.createDirectories(directory);
        Path target = directory.resolve(asset.name);
        // Never overwrite a pre-existing file. Verify it instead.
        if (Files.exists(target)) {
            require(Files.isRegularFile(target) && !Files.isSymbolicLink(target), "Existing download is not a regular file.");
            try (InputStream input = Files.newInputStream(target)) {
                copyVerified(input, new OutputStream() { @Override public void write(int b) { } @Override public void write(byte[] b, int o, int n) { } }, asset.size, asset.hash);
            }
            if (identity != null) identity.verifyArchive(target.toFile(), code);
            return target;
        }
        require(directory.toFile().getUsableSpace() >= asset.size, "Not enough free disk space.");
        Path partial = Files.createTempFile(directory, ".forge-update-", identity == null ? ".part" : ".apk");
        try {
            HttpsURLConnection conn = connect(asset.url, false);
            try (InputStream input = conn.getInputStream(); OutputStream output = Files.newOutputStream(partial)) {
                copyVerified(input, output, asset.size, asset.hash);
            } finally { conn.disconnect(); }
            if (identity != null) identity.verifyArchive(partial.toFile(), code);
            Files.move(partial, target); // no REPLACE_EXISTING
            return target;
        } finally { Files.deleteIfExists(partial); }
    }
}
