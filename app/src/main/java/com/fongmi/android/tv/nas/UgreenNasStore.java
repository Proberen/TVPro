package com.fongmi.android.tv.nas;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.text.TextUtils;

import com.fongmi.android.tv.App;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Persistent local configuration store for UGREEN NAS (UGOS Pro / UGOS) connections. */
public final class UgreenNasStore {

    private static final String PREF_NAME = "tvpro_ugreen_nas";
    private static final String KEY_CONFIGS = "configs";
    private static final String KEY_PROGRESS = "progress_v1";
    private static final String KEY_DEFAULT_CACHE_NAS = "default_cache_nas_v1";
    private static final int MAX_PROGRESS_ITEMS = 200;

    public static final String PROTO_WEBDAV = "webdav";
    public static final String PROTO_SMB = "smb";
    public static final String DEFAULT_CACHE_DIR = "TVPro缓存";

    public static final class NasConfig {
        public final String id;
        public final String name;
        public final String protocol;
        public final String host;
        public final int port;
        public final boolean https;
        public final String share;
        public final String basePath;
        public final String cacheDir;
        public final String username;
        public final String password;

        public NasConfig(String id, String name, String protocol, String host, int port,
                         boolean https, String share, String basePath, String username, String password) {
            this(id, name, protocol, host, port, https, share, basePath, DEFAULT_CACHE_DIR, username, password);
        }

        public NasConfig(String id, String name, String protocol, String host, int port,
                         boolean https, String share, String basePath, String cacheDir, String username, String password) {
            this.id = id;
            this.name = name;
            this.protocol = protocol;
            this.host = host;
            this.port = port;
            this.https = https;
            this.share = share;
            this.basePath = basePath;
            this.cacheDir = normalizeCacheDir(cacheDir);
            this.username = username;
            this.password = password;
        }

        public boolean isSmb() {
            return PROTO_SMB.equalsIgnoreCase(protocol);
        }

        public boolean isWebDav() {
            return !isSmb();
        }

        public int effectivePort() {
            if (port > 0 && port <= 65535) return port;
            if (isSmb()) return 445;
            return https ? 5006 : 5005;
        }

        public String protocolLabel() {
            if (isSmb()) return "SMB";
            return https ? "WebDAV HTTPS" : "WebDAV";
        }

        public JSONObject toStorageJson() throws JSONException {
            return new JSONObject()
                    .put("id", id)
                    .put("name", name)
                    .put("protocol", protocol)
                    .put("host", host)
                    .put("port", effectivePort())
                    .put("https", https)
                    .put("share", share)
                    .put("basePath", basePath)
                    .put("cacheDir", cacheDir)
                    .put("username", username)
                    .put("password", password);
        }

        public JSONObject toClientJson() throws JSONException {
            return new JSONObject()
                    .put("id", id)
                    .put("name", name)
                    .put("protocol", protocol)
                    .put("protocolLabel", protocolLabel())
                    .put("host", host)
                    .put("port", effectivePort())
                    .put("https", https)
                    .put("share", share)
                    .put("basePath", basePath)
                    .put("cacheDir", cacheDir)
                    .put("username", username)
                    .put("hasPassword", !TextUtils.isEmpty(password));
        }

        static NasConfig fromStorageJson(JSONObject obj) {
            String protocol = PROTO_SMB.equalsIgnoreCase(obj.optString("protocol")) ? PROTO_SMB : PROTO_WEBDAV;
            boolean https = PROTO_WEBDAV.equals(protocol) && obj.optBoolean("https", false);
            int defaultPort = PROTO_SMB.equals(protocol) ? 445 : (https ? 5006 : 5005);
            int port = obj.optInt("port", defaultPort);
            if (port <= 0 || port > 65535) port = defaultPort;
            return new NasConfig(
                    obj.optString("id", UUID.randomUUID().toString()),
                    obj.optString("name", "绿联 NAS"),
                    protocol,
                    obj.optString("host", "").trim(),
                    port,
                    https,
                    obj.optString("share", "").trim(),
                    normalizeBasePath(obj.optString("basePath", "")),
                    normalizeCacheDir(obj.optString("cacheDir", DEFAULT_CACHE_DIR)),
                    obj.optString("username", "").trim(),
                    obj.optString("password", "")
            );
        }
    }

    private UgreenNasStore() {
    }

    private static SharedPreferences prefs() {
        return App.get().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public static synchronized List<NasConfig> list() {
        List<NasConfig> out = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefs().getString(KEY_CONFIGS, "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.optJSONObject(i);
                if (obj != null && !TextUtils.isEmpty(obj.optString("host"))) {
                    out.add(NasConfig.fromStorageJson(obj));
                }
            }
        } catch (JSONException ignored) {
        }
        return out;
    }

    public static synchronized NasConfig get(String id) {
        if (TextUtils.isEmpty(id)) return null;
        for (NasConfig cfg : list()) {
            if (id.equals(cfg.id)) return cfg;
        }
        return null;
    }

    public static synchronized NasConfig save(NasConfig incoming) throws JSONException {
        List<NasConfig> items = list();
        NasConfig existing = get(incoming.id);
        String resolvedPassword = incoming.password;
        if (TextUtils.isEmpty(resolvedPassword) && existing != null) {
            resolvedPassword = existing.password;
        }
        String resolvedId = TextUtils.isEmpty(incoming.id) ? UUID.randomUUID().toString() : incoming.id;
        String resolvedName = TextUtils.isEmpty(incoming.name) ? ("绿联 NAS · " + incoming.host) : incoming.name.trim();
        NasConfig saved = new NasConfig(
                resolvedId,
                resolvedName,
                incoming.protocol,
                incoming.host,
                incoming.effectivePort(),
                incoming.https,
                incoming.share,
                normalizeBasePath(incoming.basePath),
                normalizeCacheDir(incoming.cacheDir),
                incoming.username,
                resolvedPassword
        );
        boolean replaced = false;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).id.equals(resolvedId)) {
                items.set(i, saved);
                replaced = true;
                break;
            }
        }
        if (!replaced) items.add(0, saved);
        persist(items);
        return saved;
    }

    public static synchronized boolean delete(String id) throws JSONException {
        if (TextUtils.isEmpty(id)) return false;
        List<NasConfig> items = list();
        boolean removed = items.removeIf(item -> id.equals(item.id));
        if (removed) {
            persist(items);
            if (id.equals(prefs().getString(KEY_DEFAULT_CACHE_NAS, ""))) {
                prefs().edit().remove(KEY_DEFAULT_CACHE_NAS).apply();
            }
        }
        return removed;
    }

    public static synchronized NasConfig defaultCacheNas() {
        List<NasConfig> items = list();
        if (items.isEmpty()) return null;
        String preferredId = prefs().getString(KEY_DEFAULT_CACHE_NAS, "");
        if (!TextUtils.isEmpty(preferredId)) {
            for (NasConfig cfg : items) {
                if (preferredId.equals(cfg.id)) return cfg;
            }
        }
        return items.get(0);
    }

    public static synchronized void setDefaultCacheNasId(String id) {
        if (TextUtils.isEmpty(id)) return;
        prefs().edit().putString(KEY_DEFAULT_CACHE_NAS, id).apply();
    }

    public static synchronized void saveProgressForStreamUrl(String streamUrl, long positionMs, long durationMs) {
        if (TextUtils.isEmpty(streamUrl) || !streamUrl.contains("/nas/stream")) return;
        try {
            Uri uri = Uri.parse(streamUrl);
            String nasId = uri.getQueryParameter("id");
            String path = uri.getQueryParameter("path");
            if (!TextUtils.isEmpty(nasId) && !TextUtils.isEmpty(path)) {
                saveProgress(nasId, path, positionMs, durationMs);
            }
        } catch (Exception ignored) {
        }
    }

    public static synchronized void saveProgress(String nasId, String relPath, long positionMs, long durationMs) {
        if (TextUtils.isEmpty(nasId) || TextUtils.isEmpty(relPath)) return;
        String key = nasId + "|" + normalizeBasePath(relPath);
        try {
            JSONObject all = new JSONObject(prefs().getString(KEY_PROGRESS, "{}"));
            boolean nearEnd = durationMs > 0 && positionMs >= 0 && (durationMs - positionMs) <= Math.min(20000L, Math.max(5000L, durationMs / 20));
            if (positionMs < 3000L || nearEnd) {
                all.remove(key);
            } else {
                all.put(key, new JSONObject()
                        .put("pos", positionMs)
                        .put("dur", Math.max(0L, durationMs))
                        .put("ts", System.currentTimeMillis()));
                trimProgress(all);
            }
            prefs().edit().putString(KEY_PROGRESS, all.toString()).apply();
        } catch (JSONException ignored) {
        }
    }

    public static synchronized long[] getProgress(String nasId, String relPath) {
        if (TextUtils.isEmpty(nasId) || TextUtils.isEmpty(relPath)) return new long[]{0L, 0L};
        String key = nasId + "|" + normalizeBasePath(relPath);
        try {
            JSONObject all = new JSONObject(prefs().getString(KEY_PROGRESS, "{}"));
            JSONObject entry = all.optJSONObject(key);
            if (entry != null) {
                return new long[]{entry.optLong("pos", 0L), entry.optLong("dur", 0L)};
            }
        } catch (JSONException ignored) {
        }
        return new long[]{0L, 0L};
    }

    private static void trimProgress(JSONObject all) {
        if (all.length() <= MAX_PROGRESS_ITEMS) return;
        String oldestKey = null;
        long oldestTs = Long.MAX_VALUE;
        for (Iterator<String> it = all.keys(); it.hasNext(); ) {
            String k = it.next();
            JSONObject entry = all.optJSONObject(k);
            long ts = entry == null ? 0L : entry.optLong("ts", 0L);
            if (ts < oldestTs) {
                oldestTs = ts;
                oldestKey = k;
            }
        }
        if (oldestKey != null) all.remove(oldestKey);
    }

    public static JSONArray listClientJson() throws JSONException {
        JSONArray array = new JSONArray();
        for (NasConfig cfg : list()) array.put(cfg.toClientJson());
        return array;
    }

    public static NasConfig fromArgs(JSONObject args) {
        String id = args.optString("id", "").trim();
        String rawProtocol = args.optString("protocol", PROTO_WEBDAV).trim().toLowerCase(Locale.ROOT);
        String protocol = PROTO_SMB.equals(rawProtocol) ? PROTO_SMB : PROTO_WEBDAV;
        boolean https = PROTO_WEBDAV.equals(protocol) && args.optBoolean("https", false);
        String host = sanitizeHost(args.optString("host", ""));
        if (TextUtils.isEmpty(host)) {
            throw new IllegalArgumentException("请输入绿联 NAS 的局域网 IP 地址");
        }
        int defaultPort = PROTO_SMB.equals(protocol) ? 445 : (https ? 5006 : 5005);
        int port = parsePort(args.optString("port", ""), defaultPort);
        String share = trimSlashes(args.optString("share", "").trim());
        if (PROTO_SMB.equals(protocol) && TextUtils.isEmpty(share)) {
            throw new IllegalArgumentException("SMB 连接请填写绿联 NAS 共享文件夹名称（如 Video / Media / home）");
        }
        String basePath = normalizeBasePath(args.optString("basePath", ""));
        String cacheDir = normalizeCacheDir(args.optString("cacheDir", DEFAULT_CACHE_DIR));
        String username = args.optString("username", "").trim();
        String password = args.optString("password", "");
        if (TextUtils.isEmpty(password) && !TextUtils.isEmpty(id) && args.optBoolean("keepPassword", true)) {
            NasConfig existing = get(id);
            if (existing != null) password = existing.password;
        }
        String name = args.optString("name", "").trim();
        if (TextUtils.isEmpty(name)) name = "绿联 NAS · " + host;
        return new NasConfig(
                TextUtils.isEmpty(id) ? UUID.randomUUID().toString() : id,
                name,
                protocol,
                host,
                port,
                https,
                share,
                basePath,
                cacheDir,
                username,
                password
        );
    }

    private static void persist(List<NasConfig> items) throws JSONException {
        JSONArray array = new JSONArray();
        for (NasConfig cfg : items) array.put(cfg.toStorageJson());
        prefs().edit().putString(KEY_CONFIGS, array.toString()).apply();
    }

    private static String sanitizeHost(String raw) {
        String s = raw == null ? "" : raw.trim();
        s = s.replaceFirst("(?i)^https?://", "");
        s = s.replaceFirst("(?i)^smb://", "");
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int colon = s.indexOf(':');
        if (colon > 0 && s.indexOf(':', colon + 1) < 0) s = s.substring(0, colon);
        return s.trim();
    }

    private static int parsePort(String raw, int fallback) {
        if (TextUtils.isEmpty(raw)) return fallback;
        try {
            int p = Integer.parseInt(raw.trim());
            return (p > 0 && p <= 65535) ? p : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    public static String normalizeBasePath(String raw) {
        if (TextUtils.isEmpty(raw)) return "";
        String cleaned = raw.trim().replace('\\', '/');
        while (cleaned.startsWith("/")) cleaned = cleaned.substring(1);
        while (cleaned.endsWith("/")) cleaned = cleaned.substring(0, cleaned.length() - 1);
        return cleaned;
    }

    public static String normalizeCacheDir(String raw) {
        String cleaned = normalizeBasePath(raw);
        if (TextUtils.isEmpty(cleaned)) return DEFAULT_CACHE_DIR;
        StringBuilder safe = new StringBuilder();
        for (String seg : cleaned.split("/")) {
            String s = seg.trim();
            if (s.isEmpty() || ".".equals(s) || "..".equals(s)) continue;
            if (safe.length() > 0) safe.append('/');
            safe.append(s);
        }
        return safe.length() == 0 ? DEFAULT_CACHE_DIR : safe.toString();
    }

    private static String trimSlashes(String raw) {
        String cleaned = raw.replace('\\', '/');
        while (cleaned.startsWith("/")) cleaned = cleaned.substring(1);
        while (cleaned.endsWith("/")) cleaned = cleaned.substring(0, cleaned.length() - 1);
        int slash = cleaned.indexOf('/');
        return slash >= 0 ? cleaned.substring(0, slash) : cleaned;
    }
}
