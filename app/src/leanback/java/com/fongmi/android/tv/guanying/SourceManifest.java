package com.fongmi.android.tv.guanying;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.LruCache;

import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Site;
import com.github.catvod.bean.Header;
import com.github.catvod.net.OkDns;
import com.github.catvod.net.interceptor.AuthInterceptor;
import com.github.catvod.net.interceptor.RequestInterceptor;
import com.github.catvod.net.interceptor.ResponseInterceptor;
import com.github.catvod.utils.Json;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** Detached manifests never initialize a JAR, register hosts/headers globally or bind the proxy server. */
final class SourceManifest {
    private static final long TTL = TimeUnit.HOURS.toMillis(24);
    private static final int MAX_BYTES = 1024 * 1024;
    private static final OkHttpClient DOCUMENTS = new OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS).callTimeout(5, TimeUnit.SECONDS).build();

    record Source(List<Site> sites, SiteApi.CatalogReader reader, boolean requiresResident) {}
    private record Cached(Source source, long expires) {}
    private final LruCache<String, Cached> parsed = new LruCache<>(12);
    private final Context context;
    private final SharedPreferences disk;

    SourceManifest(Context context) {
        this.context = context.getApplicationContext();
        disk = this.context.getSharedPreferences("guanying_manifests", Context.MODE_PRIVATE);
    }

    Source bundled() throws IOException {
        try (InputStream input = context.getAssets().open("guanying/qist-lite.json")) {
            return parse(okio.Okio.buffer(okio.Okio.source(input)).readUtf8(), "");
        }
    }

    Source read(String id, String url) throws IOException {
        long now = System.currentTimeMillis();
        Cached previous = parsed.get(id);
        if (previous != null && previous.expires() > now) return previous.source();
        String saved = disk.getString(id, "");
        long expires = disk.getLong("until." + id, 0L);
        if (!saved.isEmpty() && expires > now) return remember(id, saved, expires);
        try {
            HttpUrl address = HttpUrl.parse(url);
            for (int hop = 0; address != null && hop < 3; hop++) {
                try (Response response = DOCUMENTS.newCall(new Request.Builder().url(address).build()).execute()) {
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
                    // Cap persisted data even for a large collection of custom sources.
                    SharedPreferences.Editor edit = disk.edit();
                    if (!disk.contains(id) && disk.getAll().size() >= 36) {
                        String oldest = null;
                        long time = Long.MAX_VALUE;
                        for (String key : disk.getAll().keySet()) {
                            if (key.startsWith("until.") && disk.getLong(key, 0L) < time) { oldest = key.substring(6); time = disk.getLong(key, 0L); }
                        }
                        if (oldest != null) edit.remove(oldest).remove("until." + oldest).remove("base." + oldest);
                    }
                    edit.putString(id, json).putString("base." + id, base.toString()).putLong("until." + id, now + TTL).apply();
                    parsed.put(id, new Cached(source, now + TTL));
                    return source;
                }
            }
            throw new IOException("来源配置没有可读的站点清单");
        } catch (IOException | RuntimeException failure) {
            if (!saved.isEmpty()) return remember(id, saved, now + 60_000);
            throw new IOException("暂未读到来源清单，可在详情中切入该配置", failure);
        }
    }

    private Source remember(String id, String json, long expires) throws IOException {
        Source source = parse(json, disk.getString("base." + id, ""));
        parsed.put(id, new Cached(source, expires));
        return source;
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
        OkHttpClient client = DOCUMENTS.newBuilder().addInterceptor(new RequestInterceptor()).addInterceptor(new AuthInterceptor())
                .addNetworkInterceptor(headers).dns(dns).callTimeout(7, TimeUnit.SECONDS).build();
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
