package com.fongmi.android.tv.guanying;

import android.app.Application;
import android.content.pm.PackageInfo;
import android.content.pm.Signature;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPackageManager;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import static com.fongmi.android.tv.guanying.GuanyingReleaseUpdates.compareVersions;
import static com.fongmi.android.tv.guanying.GuanyingReleaseUpdates.copyVerified;
import static com.fongmi.android.tv.guanying.GuanyingReleaseUpdates.matchesSigners;
import static com.fongmi.android.tv.guanying.GuanyingReleaseUpdates.parseRelease;
import static com.fongmi.android.tv.guanying.GuanyingReleaseUpdates.redirect;
import static com.fongmi.android.tv.guanying.GuanyingReleaseUpdates.validateUpgrade;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = Application.class)
public class GuanyingReleaseUpdatesTest {
    private static final String NAME = "TVPro-0.4.0-android-tv.apk";
    private static final String URL = "https://github.com/Proberen/TVPro/releases/download/v0.4.0/" + NAME;
    private static final String HASH = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"; // abc

    private static JSONObject asset() throws Exception {
        return new JSONObject().put("name", NAME).put("browser_download_url", URL).put("state", "uploaded")
                .put("size", 3).put("digest", "sha256:" + HASH);
    }

    private static JSONObject release(JSONObject... assets) throws Exception {
        JSONArray list = new JSONArray();
        for (JSONObject asset : assets) list.put(asset);
        return new JSONObject().put("tag_name", "v0.4.0").put("draft", false).put("prerelease", false)
                .put("published_at", "2026-12-01T00:00:00Z").put("assets", list);
    }

    private static FutureTask<JSONObject> backgroundCheck(GuanyingReleaseUpdates updates, boolean force) {
        FutureTask<JSONObject> result = new FutureTask<>(() -> updates.check(force));
        new Thread(result).start();
        return result;
    }

    private static Response reply(Request request, int code, String body) {
        return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                .body(ResponseBody.create(body, null)).build();
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new IOException("fixture timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    @Test public void concurrentChecksShareOneRequestAnd404IsCachedAsUnpublished() throws Exception {
        CountDownLatch started = new CountDownLatch(1), complete = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            calls.incrementAndGet();
            assertEquals("https://api.github.com/repos/Proberen/TVPro/releases/latest", chain.request().url().toString());
            assertNull(chain.request().header("Authorization"));
            started.countDown();
            await(complete);
            return reply(chain.request(), 404, "{}");
        }).build();
        GuanyingReleaseUpdates updates = new GuanyingReleaseUpdates(RuntimeEnvironment.getApplication(), client);
        FutureTask<JSONObject> first = backgroundCheck(updates, true);
        try {
            await(started);
            assertEquals("checking", updates.check(true).getString("state"));
        } finally {
            complete.countDown();
        }
        JSONObject result = first.get(5, TimeUnit.SECONDS);
        assertEquals("current", result.getString("state"));
        assertFalse(result.getBoolean("published"));
        assertFalse(result.getBoolean("available"));
        assertEquals("current", updates.check(false).getString("state"));
        assertEquals(1, calls.get());
    }

    @Test public void duplicateDownloadsShareOneWriterAndCancellationRemovesStaging() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        PackageInfo installed = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
        installed.versionName = "0.3.0";
        ShadowPackageManager packages = Shadow.extract(app.getPackageManager());
        packages.installPackage(installed);
        CountDownLatch started = new CountDownLatch(1), complete = new CountDownLatch(1);
        AtomicInteger downloads = new AtomicInteger();
        String metadata = release(asset()).toString();
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            if (chain.request().url().host().equals("api.github.com")) return reply(chain.request(), 200, metadata);
            downloads.incrementAndGet();
            started.countDown();
            await(complete);
            return reply(chain.request(), 200, "abc");
        }).build();
        GuanyingReleaseUpdates updates = new GuanyingReleaseUpdates(app, client);
        GuanyingReleaseUpdates recreated = new GuanyingReleaseUpdates(app, client);
        assertEquals("available", backgroundCheck(updates, true).get(5, TimeUnit.SECONDS).getString("state"));
        File staged = new File(app.getCacheDir(), "tvpro-updates/pending.apk");
        assertEquals("downloading", updates.download().getString("state"));
        try {
            await(started);
            assertTrue(staged.isFile());
            assertTrue(recreated.download().getBoolean("available"));
            recreated.cancel();
        } finally {
            complete.countDown();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while ("downloading".equals(updates.status().getString("state")) && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals("available", updates.status().getString("state"));
        assertEquals(1, downloads.get());
        assertFalse(staged.exists());
    }

    @Test public void selectsOnlyTheExactUploadedTvAsset() throws Exception {
        JSONObject other = asset().put("name", "TVPro-0.4.0-mobile.apk");
        JSONObject good = asset().put("digest", "sha256:" + HASH.toUpperCase(Locale.ROOT));
        GuanyingReleaseUpdates.Release selected = parseRelease(release(other, good)
                .put("body", "<b>修复播放</b>\n[详情](https://example.org/test)"));
        assertEquals("0.4.0", selected.version);
        assertEquals("修复播放 详情", selected.notes);
        assertEquals(URL, selected.url);
        assertEquals(HASH, selected.sha256);
        assertEquals(3L, selected.size);
        assertThrows(IOException.class, () -> parseRelease(release(other)));
        assertThrows(IOException.class, () -> parseRelease(release(good, asset())));
        assertThrows(IOException.class, () -> parseRelease(release(good, asset().put("state", "new"))));
        assertThrows(IOException.class, () -> parseRelease(release(asset().put("state", "new"))));
    }

    @Test public void selectsMatchingAbiAssetAndFallsBackToUniversal() throws Exception {
        String arm64Name = "TVPro-0.4.0-android-tv-arm64-v8a.apk";
        String arm32Name = "TVPro-0.4.0-android-tv-armeabi-v7a.apk";
        String base = "https://github.com/Proberen/TVPro/releases/download/v0.4.0/";
        JSONObject arm64 = asset().put("name", arm64Name).put("browser_download_url", base + arm64Name);
        JSONObject arm32 = asset().put("name", arm32Name).put("browser_download_url", base + arm32Name);
        JSONObject universal = asset();
        JSONObject allThree = release(arm32, universal, arm64);

        GuanyingReleaseUpdates.Release picked64 = parseRelease(allThree, new String[]{"arm64-v8a", "armeabi-v7a"});
        assertEquals(base + arm64Name, picked64.url);

        GuanyingReleaseUpdates.Release picked32 = parseRelease(allThree, new String[]{"armeabi-v7a"});
        assertEquals(base + arm32Name, picked32.url);

        GuanyingReleaseUpdates.Release fallback = parseRelease(release(universal), new String[]{"arm64-v8a", "armeabi-v7a"});
        assertEquals(URL, fallback.url);

        assertThrows(IOException.class, () -> parseRelease(release(arm32), new String[]{"arm64-v8a"}));
    }

    @Test public void requiresPublishedStableSemVerAndComparesNumericComponents() throws Exception {
        assertTrue(compareVersions("0.10.0", "0.3.0") > 0);
        assertTrue(compareVersions("0.2.99", "0.3.0") < 0);
        assertEquals(0, compareVersions("0.3.0+tv.2", "0.3.0"));
        for (String tag : new String[]{"v01.0.0", "v1.0", "v0.4.0-beta.1", "v0.4.0+", "v1.0.0/next"}) {
            assertThrows(IOException.class, () -> parseRelease(release(asset()).put("tag_name", tag)));
        }
        assertThrows(IOException.class, () -> parseRelease(release(asset()).put("draft", true)));
        assertThrows(IOException.class, () -> parseRelease(release(asset()).put("prerelease", true)));
        assertThrows(IOException.class, () -> parseRelease(release(asset()).put("prerelease", "false")));
        assertThrows(IOException.class, () -> parseRelease(release(asset()).put("published_at", JSONObject.NULL)));
    }

    @Test public void requiresCanonicalInitialAssetUrl() {
        for (String url : new String[]{URL.replace("https:", "http:"), URL.replace("github.com", "github.com.evil.test"),
                URL.replace("github.com", "name@github.com"), URL.replace("github.com", "github.com:8443"),
                URL.replace("/Proberen/", "/Elsewhere/"), URL.replace("/v0.4.0/", "/v0.3.0/"), URL + "?asset=1"}) {
            assertThrows(IOException.class, () -> parseRelease(release(asset().put("browser_download_url", url))));
        }
    }

    @Test public void checksEveryRedirectBeforeRequestingIt() throws Exception {
        URI source = URI.create(URL);
        for (String host : new String[]{"github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"}) {
            String target = "https://" + host + ":443/blob?sig=from-github";
            assertEquals(target, redirect(source, target).toString());
        }
        assertEquals("https://github.com/download", redirect(source, "/download").toString());
        for (String bad : new String[]{"http://github.com/x", "//evil.test/file", "https://github.com.evil.test/x",
                "https://release-assets.githubusercontent.com:8443/x", "https://a@objects.githubusercontent.com/x",
                "https://@github.com/x", "https://api.github.com/x", "https://github.com/x#fragment", "", null}) {
            assertThrows(IOException.class, () -> redirect(source, bad));
        }
    }

    @Test public void rejectsMissingOrMalformedAssetDigestEvenWithASeparateChecksumFile() throws Exception {
        JSONObject checksum = asset().put("name", "SHA256SUMS.txt");
        for (Object digest : new Object[]{JSONObject.NULL, "", HASH, "SHA256:" + HASH, "sha256:" + HASH + "\n",
                "sha256:" + HASH.substring(1), "sha256:z" + HASH.substring(1)}) {
            IOException error = assertThrows(IOException.class, () -> parseRelease(release(asset().put("digest", digest), checksum)));
            assertTrue(error.getMessage().contains("SHA-256"));
        }
        for (Object size : new Object[]{0, -1, "3", 3.5, 512L * 1024 * 1024 + 1}) {
            assertThrows(IOException.class, () -> parseRelease(release(asset().put("size", size))));
        }
    }

    @Test public void verifiesExactStreamingLengthAndDigest() throws Exception {
        GuanyingReleaseUpdates.Release release = parseRelease(release(asset()));
        copyVerified(bytes("abc"), null, release);
        assertThrows(IOException.class, () -> copyVerified(bytes("ab"), null, release));
        assertThrows(IOException.class, () -> copyVerified(bytes("abcd"), null, release));
        IOException error = assertThrows(IOException.class, () -> copyVerified(bytes("abd"), null, release));
        assertTrue(error.getMessage().contains("SHA-256"));
    }

    private static ByteArrayInputStream bytes(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test public void requiresExactSignersOrForwardSingleSignerRotation() {
        Signature a = new Signature(new byte[]{1}), b = new Signature(new byte[]{2}), c = new Signature(new byte[]{3});
        assertTrue(matchesSigners(new Signature[]{a}, new Signature[]{b}, new Signature[]{a, b}));
        assertFalse(matchesSigners(new Signature[]{b}, new Signature[]{a}, new Signature[]{a}));
        assertFalse(matchesSigners(new Signature[]{b}, new Signature[]{c}, new Signature[]{a, c}));
        assertFalse(matchesSigners(new Signature[]{a}, new Signature[]{b}, new Signature[]{a, c}));
        assertTrue(matchesSigners(new Signature[]{a, b}, new Signature[]{b, a}, null));
        assertFalse(matchesSigners(new Signature[]{a, b}, new Signature[]{b, c}, new Signature[]{a, b, c}));
        assertFalse(matchesSigners(new Signature[]{}, new Signature[]{}, null));
    }

    private static PackageInfo info(String packageName, String version, int code, Signature signer) {
        PackageInfo result = new PackageInfo();
        result.packageName = packageName;
        result.versionName = version;
        result.versionCode = code;
        result.signatures = new Signature[]{signer};
        return result;
    }

    @Test @Config(sdk = 27) public void legacyApkMustUpgradeTheInstalledTvProIdentity() throws Exception {
        String id = "cn.guanying.tv";
        Signature key = new Signature(new byte[]{5});
        PackageInfo installed = info(id, "0.3.0", 12, key);
        validateUpgrade(installed, info(id, "0.4.0", 13, key), "0.4.0");
        assertThrows(IOException.class, () -> validateUpgrade(installed, info("other.tv", "0.4.0", 13, key), "0.4.0"));
        assertThrows(IOException.class, () -> validateUpgrade(installed, info(id, "0.4.0", 12, key), "0.4.0"));
        assertThrows(IOException.class, () -> validateUpgrade(installed, info(id, "0.3.0", 13, key), "0.3.0"));
        assertThrows(IOException.class, () -> validateUpgrade(installed, info(id, "0.2.9", 13, key), "0.2.9"));
        assertThrows(IOException.class, () -> validateUpgrade(installed, info(id, "0.4.1", 13, key), "0.4.0"));
        assertThrows(IOException.class, () -> validateUpgrade(installed, info(id, "0.4.0", 13, new Signature(new byte[]{6})), "0.4.0"));
    }
}
