package com.fongmi.android.tv.guanying;

import android.content.Context;
import android.util.AtomicFile;
import android.util.LruCache;

import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.utils.Task;
import com.github.catvod.bean.Header;
import com.github.catvod.net.OkDns;
import com.github.catvod.net.OkHttp;
import com.github.catvod.net.interceptor.AuthInterceptor;
import com.github.catvod.net.interceptor.RequestInterceptor;
import com.github.catvod.net.interceptor.ResponseInterceptor;
import com.github.catvod.utils.Json;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** Detached manifests never initialize a JAR, register hosts/headers globally or bind the proxy server. */
final class SourceManifest {
    private static final long TTL = TimeUnit.HOURS.toMillis(24);
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int MAX_DISK_FILES = 16;

    record Source(List<Site> sites, SiteApi.CatalogReader reader, boolean requiresResident) {}
    private record Cached(Source source, long expires) {}
    private final LruCache<String, Cached> parsed = new LruCache<>(16);
    private final ConcurrentHashMap<String, CompletableFuture<Source>> inFlight = new ConcurrentHashMap<>();
    private final Context context;
    private final File diskDir;
    private volatile Source cachedBundled;

    private static OkHttpClient documentClient() {
        return OkHttp.client().newBuilder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(4, TimeUnit.SECONDS)
                .callTimeout(5, TimeUnit.SECONDS)
                .build();
    }

    SourceManifest(Context context) {
        this.context = context.getApplicationContext();
        this.diskDir = new File(this.context.getCacheDir(), "tvpro-manifests-v1");
    }

    Source bundled() throws IOException {
        Source existing = cachedBundled;
        if (existing != null) return existing;
        synchronized (this) {
            existing = cachedBundled;
            if (existing != null) return existing;
            try (InputStream input = context.getAssets().open("guanying/qist-lite.json")) {
                cachedBundled = existing = parse(okio.Okio.buffer(okio.Okio.source(input)).readUtf8(), "");
                return existing;
            }
        }
    }

    Source read(String id, String url) throws IOException {
        long now = System.currentTimeMillis();
        Cached previous = parsed.get(id);
        if (previous != null && previous.expires() > now) return previous.source();

        DiskEntry saved = readDisk(id);
        if (saved != null && saved.expires > now) {
            Source source = parse(saved.json, saved.base);
            parsed.put(id, new Cached(source, saved.expires));
            return source;
        }

        CompletableFuture<Source> created = new CompletableFuture<>();
        CompletableFuture<Source> existing = inFlight.putIfAbsent(id, created);
        if (existing != null) {
            try {
                return existing.get(6, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IOException("暂未读到来源清单，可在详情中切入该配置", e);
            }
        }

        try {
            OkHttpClient client = documentClient();
            HttpUrl address = HttpUrl.parse(url);
            for (int hop = 0; address != null && hop < 3; hop++) {
                try (Response response = client.newCall(new Request.Builder().url(address).build()).execute()) {
                    if (!response.isSuccessful() || response.body() == null) throw new IOException("来源配置返回 HTTP " + response.code());
                    if (response.body().source().request(MAX_BYTES + 1L)) throw new IOException("来源配置超过读取上限");
                    String json = response.body().string();
                    HttpUrl base = response.request().url();
                    JsonObject root = Json.parse(json).getAsJsonObject();
                    if (root.has("urls") && !root.has("sites")) {
                        address = base.resolve(root.getAsJsonArray("urls").get(0).getAsJsonObject().get("url").getAsString());
                        continue;
                    }
                    Source source = parse(json, base.toString());
                    long expires = now + TTL;
                    parsed.put(id, new Cached(source, expires));
                    writeDiskAsync(id, base.toString(), expires, json);
                    created.complete(source);
                    return source;
                }
            }
            IOException empty = new IOException("来源配置没有可读的站点清单");
            created.completeExceptionally(empty);
            throw empty;
        } catch (IOException | RuntimeException failure) {
            if (saved != null && !saved.json.isEmpty()) {
                Source stale = parse(saved.json, saved.base);
                parsed.put(id, new Cached(stale, now + 60_000));
                created.complete(stale);
                return stale;
            }
            IOException wrapped = new IOException("暂未读到来源清单，可在详情中切入该配置", failure);
            created.completeExceptionally(wrapped);
            throw wrapped;
        } finally {
            inFlight.remove(id, created);
        }
    }

    private record DiskEntry(String base, long expires, String json) {}

    private File manifestFile(String id) {
        String key = UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8)).toString();
        return new File(diskDir, key + ".dat");
    }

    private DiskEntry readDisk(String id) {
        File file = manifestFile(id);
        if (!file.isFile() || file.length() > MAX_BYTES + 4096L) return null;
        try {
            String content = new String(new AtomicFile(file).readFully(), StandardCharsets.UTF_8);
            int nl1 = content.indexOf('\n');
            if (nl1 < 0) return null;
            int nl2 = content.indexOf('\n', nl1 + 1);
            if (nl2 < 0) return null;
            long expires = Long.parseLong(content.substring(0, nl1).trim());
            String base = content.substring(nl1 + 1, nl2);
            String json = content.substring(nl2 + 1);
            return json.isEmpty() ? null : new DiskEntry(base, expires, json);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void writeDiskAsync(String id, String base, long expires, String json) {
        Task.execute(() -> {
            try {
                if (!diskDir.isDirectory() && !diskDir.mkdirs()) return;
                String payload = expires + "\n" + (base == null ? "" : base) + "\n" + json;
                AtomicFile af = new AtomicFile(manifestFile(id));
                FileOutputStream fos = af.startWrite();
                try {
                    fos.write(payload.getBytes(StandardCharsets.UTF_8));
                    af.finishWrite(fos);
                } catch (IOException e) {
                    af.failWrite(fos);
                    return;
                }
                File[] files = diskDir.listFiles();
                if (files != null && files.length > MAX_DISK_FILES) {
                    Arrays.sort(files, Comparator.comparingLong(File::lastModified));
                    for (int i = 0; i < files.length - MAX_DISK_FILES; i++) files[i].delete();
                }
            } catch (Throwable ignored) {
            }
        });
    }

    private Source parse(String json, String url) throws IOException {
        JsonObject root = Json.parse(json).getAsJsonObject();
        if (!root.has("sites") || !root.get("sites").isJsonArray()) throw new IOException("来源没有点播站点清单");
        boolean needsNative = false;
        ResponseInterceptor headers = new ResponseInterceptor();
        boolean externalRules = external(root.get("headers")) || external(root.get("proxy"));
        List<Header> headerRules = externalRules ? List.of() : Header.arrayFrom(root.get("headers"));
        headers.addAll(headerRules);
        OkDns dns = new OkDns();
        List<String> hosts = Json.safeListString(root, "hosts");
        dns.addAll(hosts);
        OkHttpClient client = OkHttp.client().newBuilder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(4, TimeUnit.SECONDS)
                .callTimeout(6, TimeUnit.SECONDS)
                .addInterceptor(new RequestInterceptor())
                .addInterceptor(new AuthInterceptor())
                .addNetworkInterceptor(headers)
                .dns(dns)
                .build();
        List<Site> sites = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        HttpUrl base = HttpUrl.parse(url);
        for (JsonElement element : root.getAsJsonArray("sites")) {
            if (!element.isJsonObject()) continue;
            JsonObject raw = element.getAsJsonObject().deepCopy();
            String key = Json.safeString(raw, "key");
            if (key.isEmpty() || !seen.add(key)) continue;
            resolve(raw, "api", base);
            resolve(raw, "ext", base);
            Site site = Site.objectFrom(raw, "");
            if (!site.isSearchable() || site.isEmpty()) continue;
            HttpUrl api = HttpUrl.parse(site.getApi());
            if (externalRules || dependsOnProxy(root, api) || site.getType() == 3 || site.getType() < 0 || site.getType() > 4
                    || !remote(api) || (site.getType() == 4 && nativeExtension(site.getExt()))) {
                needsNative = true;
            } else sites.add(site);
        }
        Set<String> nativeHosts = new HashSet<>();
        for (String entry : hosts) if (entry.contains("=")) nativeHosts.add(entry.split("=", 2)[0].trim());
        for (String field : List.of("proxy", "rules")) {
            if (!root.has(field) || !root.get(field).isJsonArray()) continue;
            for (JsonElement item : root.getAsJsonArray(field))
                if (item.isJsonObject()) nativeHosts.addAll(Json.safeListString(item.getAsJsonObject(), "hosts"));
        }
        boolean externalMediaRules = externalRules || external(root.get("rules")) || external(root.get("parses"));
        List<String> parseFlags = root.has("parses") && root.get("parses").isJsonArray() && !externalMediaRules && !root.getAsJsonArray("parses").isEmpty()
                ? Json.safeListString(root, "flags") : List.of();
        SiteApi.CatalogReader reader = new SiteApi.CatalogReader(client, (flag, media) -> {
            if (externalMediaRules || parseFlags.contains(flag)) return null;
            for (String host : nativeHosts)
                if ("*".equals(host) || com.github.catvod.utils.Util.containOrMatch(media.host(), host)) return null;
            Map<String, String> matched = new HashMap<>();
            for (Header item : headerRules)
                if (com.github.catvod.utils.Util.containOrMatch(media.host(), item.getHost())) matched.putAll(Json.toMap(item.getHeader()));
            return matched;
        });
        return new Source(sites, reader, needsNative);
    }

    private static boolean external(JsonElement rules) {
        if (rules == null || rules.isJsonNull()) return false;
        if (!rules.isJsonArray()) return true;
        for (JsonElement rule : rules.getAsJsonArray()) if (!rule.isJsonObject()) return true;
        return false;
    }

    private static boolean dependsOnProxy(JsonObject root, HttpUrl api) {
        if (api == null || !root.has("proxy") || !root.get("proxy").isJsonArray()) return false;
        for (JsonElement rule : root.getAsJsonArray("proxy")) {
            for (String host : Json.safeListString(rule.getAsJsonObject(), "hosts"))
                if ("*".equals(host) || com.github.catvod.utils.Util.containOrMatch(api.host(), host)) return true;
        }
        return false;
    }

    private static boolean nativeExtension(String ext) {
        return ext.contains("proxy://") || ext.contains("assets://") || ext.contains("file://")
                || ext.contains("127.0.0.1") || ext.contains("localhost") || ext.contains("[::1]");
    }

    private static boolean remote(HttpUrl url) {
        return url != null && !url.host().equals("localhost") && !url.host().startsWith("127.") && !url.host().equals("::1");
    }

    private static void resolve(JsonObject raw, String field, HttpUrl base) {
        if (base == null || !raw.has(field) || !raw.get(field).isJsonPrimitive()) return;
        String value = raw.get(field).getAsString();
        if (value.startsWith("./") || value.startsWith("../") || value.startsWith("/")) {
            HttpUrl absolute = base.resolve(value);
            if (absolute != null) raw.addProperty(field, absolute.toString());
        }
    }
}
