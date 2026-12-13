package forge.download;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.testng.annotations.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import static org.testng.Assert.*;

public class ForkUpdaterShould {
    private static final String BASE = "https://github.com/Cacrawfordbsc/arcane-anvil/releases/download/v0.1.4/";
    private static final String HASH = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    private JsonObject listing(String tag, boolean draft, boolean prerelease) {
        JsonObject obj = new JsonObject();
        obj.addProperty("tag_name", tag);
        obj.addProperty("draft", draft);
        obj.addProperty("prerelease", prerelease);
        obj.add("assets", new JsonArray());
        return obj;
    }

    private JsonObject binary(JsonObject list, String suffix, String format) {
        String name = "forge-dev-v0.1.4-" + suffix;
        JsonObject remote = new JsonObject();
        remote.addProperty("name", name);
        remote.addProperty("state", "uploaded");
        remote.addProperty("browser_download_url", BASE + name);
        remote.addProperty("size", 3);
        remote.addProperty("digest", "sha256:" + HASH);
        list.getAsJsonArray("assets").add(remote);
        JsonObject obj = new JsonObject();
        obj.addProperty("name", name);
        obj.addProperty("download_url", BASE + name);
        obj.addProperty("size_bytes", 3);
        obj.addProperty("sha256", HASH);
        obj.addProperty("format", format);
        return obj;
    }

    private JsonObject manifest(JsonObject list) {
        JsonObject m = new JsonObject();
        m.addProperty("schema_version", 1);
        m.addProperty("repository", "Cacrawfordbsc/arcane-anvil");
        m.addProperty("fork_version", "0.1.4");
        m.addProperty("tag", "v0.1.4");
        m.addProperty("channel", "development");
        m.addProperty("prerelease", true);
        m.addProperty("automatic_install_allowed", false);
        m.addProperty("source_commit", "0123456789012345678901234567890123456789");
        m.addProperty("upstream_version", "2.0.17-SNAPSHOT");
        JsonObject artifacts = new JsonObject();
        artifacts.add("linux", binary(list, "linux.tar.bz2", "tar.bz2"));
        JsonObject android = binary(list, "android.apk", "apk");
        JsonObject apk = new JsonObject();
        apk.addProperty("package_id", "forge.app.dev");
        apk.addProperty("version_code", 123);
        apk.addProperty("signing_type", "development-debug");
        apk.addProperty("signing_certificate_sha256", HASH);
        android.add("apk", apk);
        artifacts.add("android", android);
        m.add("artifacts", artifacts);
        return m;
    }

    @Test public void compareNumericVersions() throws Exception {
        assertTrue(ForkUpdater.compareVersions("0.1.10", "0.1.3") > 0);
        assertEquals(ForkUpdater.compareVersions("0.1.3", "0.1.3"), 0);
        assertTrue(ForkUpdater.compareVersions("0.1.2", "0.1.3") < 0);
        expectThrows(IOException.class, () -> ForkUpdater.compareVersions("0.01.3", "0.1.3"));
    }

    @Test public void selectHighestPublishedPrerelease() throws Exception {
        JsonArray page = new JsonArray();
        page.add(listing("v0.1.3", false, true));
        page.add(listing("v0.1.10", false, true));
        page.add(listing("v0.2.0", true, true));
        page.add(listing("v0.3.0", false, false));
        page.add(listing("daily-snapshots", false, true));
        assertEquals(ForkUpdater.newerCandidate(page, null).get("tag_name").getAsString(), "v0.1.10");
    }

    @Test public void acceptBothPlatformManifests() throws Exception {
        JsonObject list = listing("v0.1.4", false, true);
        JsonObject m = manifest(list);
        assertEquals(ForkUpdater.validate(list, m, ForkUpdater.Platform.LINUX).binary.name, "forge-dev-v0.1.4-linux.tar.bz2");
        assertEquals(ForkUpdater.validate(list, m, ForkUpdater.Platform.ANDROID).binary.name, "forge-dev-v0.1.4-android.apk");
    }

    private JsonObject publicManifest(JsonObject list) {
        JsonObject m = manifest(list);
        m.addProperty("channel", "public-alpha");
        for (com.google.gson.JsonElement entry : list.getAsJsonArray("assets")) {
            JsonObject asset = entry.getAsJsonObject();
            for (String field : new String[]{"name", "browser_download_url"}) {
                asset.addProperty(field, asset.get(field).getAsString().replace("forge-dev-", "arcane-anvil-"));
            }
        }
        JsonObject artifacts = m.getAsJsonObject("artifacts");
        for (String platform : new String[]{"linux", "android"}) {
            JsonObject binary = artifacts.getAsJsonObject(platform);
            for (String field : new String[]{"name", "download_url"}) {
                binary.addProperty(field, binary.get(field).getAsString().replace("forge-dev-", "arcane-anvil-"));
            }
        }
        JsonObject apk = artifacts.getAsJsonObject("android").getAsJsonObject("apk");
        apk.addProperty("package_id", "com.arcaneanvil.app");
        apk.addProperty("signing_type", "private-release");
        apk.addProperty("version_code", 1000001004);
        return m;
    }

    private ForkUpdater.AndroidIdentity identity(String pkg, String certificate, long code) {
        return new ForkUpdater.AndroidIdentity() {
            @Override public String packageId() { return pkg; }
            @Override public String certificateSha256() { return certificate; }
            @Override public long versionCode() { return code; }
            @Override public void verifyArchive(java.io.File apk, long expectedCode) { }
        };
    }

    @Test public void offerInstallOnlyForNewerPublicAndroidRelease() {
        ForkUpdater.AndroidIdentity publicInstaller = new ForkUpdater.AndroidIdentity() {
            @Override public String packageId() { return "com.arcaneanvil.app"; }
            @Override public String certificateSha256() { return HASH; }
            @Override public long versionCode() { return 1000001003; }
            @Override public void verifyArchive(java.io.File apk, long expectedCode) { }
            @Override public boolean supportsInstall() { return true; }
        };
        assertTrue(ForkUpdater.canOfferInstall(ForkUpdater.Platform.ANDROID, publicInstaller, 1));
        assertFalse(ForkUpdater.canOfferInstall(ForkUpdater.Platform.ANDROID, publicInstaller, 0));
        assertFalse(ForkUpdater.canOfferInstall(ForkUpdater.Platform.ANDROID, publicInstaller, -1));
        assertFalse(ForkUpdater.canOfferInstall(ForkUpdater.Platform.LINUX, publicInstaller, 1));
        assertFalse(ForkUpdater.canOfferInstall(ForkUpdater.Platform.ANDROID, null, 1));
        assertFalse(ForkUpdater.canOfferInstall(ForkUpdater.Platform.ANDROID,
                identity("com.arcaneanvil.app", HASH, 1), 1));
        assertFalse(ForkUpdater.canOfferInstall(ForkUpdater.Platform.ANDROID,
                identity("forge.app.dev", HASH, 1), 1));
    }

    @Test public void acceptPublicReleaseAndRejectWrongIdentity() throws Exception {
        JsonObject list = listing("v0.1.4", false, true);
        JsonObject m = publicManifest(list);
        ForkUpdater.AndroidIdentity installed = identity("com.arcaneanvil.app", HASH, 1000001003);
        assertEquals(ForkUpdater.validate(list, m, ForkUpdater.Platform.LINUX, true, null).binary.name, "arcane-anvil-v0.1.4-linux.tar.bz2");
        assertEquals(ForkUpdater.validate(list, m, ForkUpdater.Platform.ANDROID, true, installed).androidCode, 1000001004L);
        expectThrows(IOException.class, () -> ForkUpdater.validate(list, m, ForkUpdater.Platform.ANDROID, true, null));
        expectThrows(IOException.class, () -> ForkUpdater.validate(list, m, ForkUpdater.Platform.ANDROID, true, identity("forge.app.dev", HASH, 1)));
        expectThrows(IOException.class, () -> ForkUpdater.validate(list, m, ForkUpdater.Platform.ANDROID, true, identity("com.arcaneanvil.app", "0" + HASH.substring(1), 1)));
        expectThrows(IOException.class, () -> ForkUpdater.validate(list, m, ForkUpdater.Platform.ANDROID, true, identity("com.arcaneanvil.app", HASH, 1000001005)));
        expectThrows(IOException.class, () -> ForkUpdater.validate(list, m, ForkUpdater.Platform.ANDROID, false, installed));
        m.getAsJsonObject("artifacts").getAsJsonObject("android").getAsJsonObject("apk").addProperty("signing_type", "development-debug");
        expectThrows(IOException.class, () -> ForkUpdater.validate(list, m, ForkUpdater.Platform.ANDROID, true, installed));
    }

    @Test public void selectOnlyCompatibleChannelAssets() throws Exception {
        JsonObject dev = listing("v0.1.4", false, true);
        manifest(dev);
        JsonObject pub = listing("v0.1.4", false, true);
        publicManifest(pub);
        JsonArray page = new JsonArray();
        page.add(dev);
        page.add(pub);
        assertSame(ForkUpdater.compatibleCandidate(page, null, ForkUpdater.Platform.ANDROID, true), pub);
        assertSame(ForkUpdater.compatibleCandidate(page, null, ForkUpdater.Platform.ANDROID, false), dev);
        assertSame(ForkUpdater.compatibleCandidate(page, null, ForkUpdater.Platform.LINUX, true), pub);
    }

    @Test public void rejectUnsafeManifest() {
        JsonObject list = listing("v0.1.4", false, true);
        JsonObject m = manifest(list);
        m.addProperty("automatic_install_allowed", true);
        expectThrows(IOException.class, () -> ForkUpdater.validate(list, m, ForkUpdater.Platform.LINUX));
        m.addProperty("automatic_install_allowed", false);
        m.addProperty("repository", "somebody/forge");
        expectThrows(IOException.class, () -> ForkUpdater.validate(list, m, ForkUpdater.Platform.LINUX));
        m.addProperty("repository", "Cacrawfordbsc/arcane-anvil");
        JsonObject a = m.getAsJsonObject("artifacts").getAsJsonObject("android");
        a.getAsJsonObject("apk").addProperty("package_id", "forge.app");
        expectThrows(IOException.class, () -> ForkUpdater.validate(list, m, ForkUpdater.Platform.ANDROID));
        a.getAsJsonObject("apk").addProperty("package_id", "forge.app.dev");
        a.addProperty("sha256", "0" + HASH.substring(1));
        expectThrows(IOException.class, () -> ForkUpdater.validate(list, m, ForkUpdater.Platform.ANDROID));
        a.addProperty("sha256", HASH);
        a.addProperty("download_url", "https://example.org/forge.apk");
        expectThrows(IOException.class, () -> ForkUpdater.validate(list, m, ForkUpdater.Platform.ANDROID));
        a.addProperty("download_url", BASE + "forge-dev-v0.1.4-android.apk");
        a.addProperty("size_bytes", 4);
        expectThrows(IOException.class, () -> ForkUpdater.validate(list, m, ForkUpdater.Platform.ANDROID));
    }

    @Test public void rejectRedirectsOutsideTrustedHosts() throws Exception {
        assertTrue(ForkUpdater.allowedUrl(new URL(BASE + "release.json"), false));
        assertTrue(ForkUpdater.allowedUrl(new URL("https://release-assets.githubusercontent.com/asset?token=example"), false));
        assertFalse(ForkUpdater.allowedUrl(new URL("http://github.com/Cacrawfordbsc/arcane-anvil/releases/download/v0.1.4/release.json"), false));
        assertFalse(ForkUpdater.allowedUrl(new URL("https://github.com.example.org/asset"), false));
        assertFalse(ForkUpdater.allowedUrl(new URL("https://github.com/Other/forge/releases/download/v0.1.4/release.json"), false));
        assertFalse(ForkUpdater.allowedUrl(new URL("https://user@release-assets.githubusercontent.com/asset"), false));
    }

    private void copy(String text, long size, String hash) throws Exception {
        ForkUpdater.copyVerified(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), new ByteArrayOutputStream(), size, hash);
    }

    @Test public void verifyBytesAndRejectCorruption() throws Exception {
        copy("abc", 3, HASH);
        expectThrows(IOException.class, () -> copy("abd", 3, HASH));
        expectThrows(IOException.class, () -> copy("ab", 3, HASH));
        expectThrows(IOException.class, () -> copy("abcd", 3, HASH));
    }
}
