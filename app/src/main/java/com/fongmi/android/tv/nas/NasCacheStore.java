package com.fongmi.android.tv.nas;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import com.fongmi.android.tv.App;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Metadata-only persistent store for UGREEN NAS cache tasks and completed cache index.
 * Never stores media files locally — only tiny JSON records for queue state and Detail auto-hit lookup.
 */
public final class NasCacheStore {

    private static final String PREF_NAME = "tvpro_ugreen_nas_cache";
    private static final String KEY_TASKS = "tasks_v1";
    private static final String KEY_INDEX = "index_v1";
    private static final int MAX_TASKS = 60;
    private static final int MAX_INDEX = 500;

    public static final String STATUS_QUEUED = "queued";
    public static final String STATUS_RESOLVING = "resolving";
    public static final String STATUS_DOWNLOADING = "downloading";
    public static final String STATUS_PAUSED = "paused";
    public static final String STATUS_COMPLETED = "completed";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_CANCELLED = "cancelled";

    public static final class SubSpec {
        public final String name;
        public final String url;
        public final String mime;

        public SubSpec(String name, String url, String mime) {
            this.name = name == null ? "" : name;
            this.url = url == null ? "" : url;
            this.mime = mime == null ? "" : mime;
        }

        public JSONObject toJson() throws JSONException {
            return new JSONObject().put("name", name).put("url", url).put("mime", mime);
        }

        public static SubSpec fromJson(JSONObject obj) {
            return new SubSpec(obj.optString("name"), obj.optString("url"), obj.optString("mime"));
        }
    }

    public static final class CacheTask {
        public final String id;
        public final String nasId;
        public final String nasName;
        public final String title;
        public final String workKey;
        public final String episodeKey;
        public final String episodeName;
        public final String posterUrl;
        // Source resolution metadata (supports both already-resolved direct URLs and deferred spider resolution)
        public final String sourceId;
        public final String siteKey;
        public final String vodId;
        public final String flag;
        public final String rawEpisodeUrl;
        public volatile String mediaUrl;
        public final Map<String, String> headers;
        public final List<SubSpec> subs;

        public volatile String streamType; // "direct" | "hls" | ""
        public volatile String targetDir;  // e.g. "TVPro缓存/庆余年"
        public volatile String targetRelPath; // e.g. "TVPro缓存/庆余年/第01集.mp4" or ".../第01集.hls/index.m3u8"
        public volatile String status;
        public volatile long downloadedBytes;
        public volatile long totalBytes;
        public volatile int segmentsDone;
        public volatile int segmentsTotal;
        public volatile long speedBps;
        public volatile String error;
        public final long createdAt;
        public volatile long updatedAt;

        public CacheTask(String id, String nasId, String nasName, String title, String workKey,
                         String episodeKey, String episodeName, String posterUrl,
                         String sourceId, String siteKey, String vodId, String flag, String rawEpisodeUrl,
                         String mediaUrl, Map<String, String> headers, List<SubSpec> subs,
                         String streamType, String targetDir, String targetRelPath, String status,
                         long downloadedBytes, long totalBytes, int segmentsDone, int segmentsTotal,
                         long speedBps, String error, long createdAt, long updatedAt) {
            this.id = TextUtils.isEmpty(id) ? UUID.randomUUID().toString() : id;
            this.nasId = nasId == null ? "" : nasId;
            this.nasName = nasName == null ? "绿联 NAS" : nasName;
            this.title = title == null ? "" : title;
            this.workKey = workKey == null ? "" : workKey;
            this.episodeKey = episodeKey == null ? "" : episodeKey;
            this.episodeName = episodeName == null ? "" : episodeName;
            this.posterUrl = posterUrl == null ? "" : posterUrl;
            this.sourceId = sourceId == null ? "" : sourceId;
            this.siteKey = siteKey == null ? "" : siteKey;
            this.vodId = vodId == null ? "" : vodId;
            this.flag = flag == null ? "" : flag;
            this.rawEpisodeUrl = rawEpisodeUrl == null ? "" : rawEpisodeUrl;
            this.mediaUrl = mediaUrl == null ? "" : mediaUrl;
            this.headers = headers == null ? new HashMap<>() : new HashMap<>(headers);
            this.subs = subs == null ? new ArrayList<>() : new ArrayList<>(subs);
            this.streamType = streamType == null ? "" : streamType;
            this.targetDir = targetDir == null ? "" : targetDir;
            this.targetRelPath = targetRelPath == null ? "" : targetRelPath;
            this.status = TextUtils.isEmpty(status) ? STATUS_QUEUED : status;
            this.downloadedBytes = Math.max(0L, downloadedBytes);
            this.totalBytes = Math.max(0L, totalBytes);
            this.segmentsDone = Math.max(0, segmentsDone);
            this.segmentsTotal = Math.max(0, segmentsTotal);
            this.speedBps = Math.max(0L, speedBps);
            this.error = error == null ? "" : error;
            this.createdAt = createdAt <= 0 ? System.currentTimeMillis() : createdAt;
            this.updatedAt = updatedAt <= 0 ? this.createdAt : updatedAt;
        }

        public int progressPct() {
            if (STATUS_COMPLETED.equals(status)) return 100;
            if (segmentsTotal > 0) {
                return (int) Math.max(0, Math.min(99, Math.round(segmentsDone * 100.0 / segmentsTotal)));
            }
            if (totalBytes > 0) {
                return (int) Math.max(0, Math.min(99, Math.round(downloadedBytes * 100.0 / totalBytes)));
            }
            return 0;
        }

        public JSONObject toStorageJson() throws JSONException {
            JSONObject hdr = new JSONObject();
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) hdr.put(e.getKey(), e.getValue());
            }
            JSONArray subArr = new JSONArray();
            for (SubSpec s : subs) subArr.put(s.toJson());
            return new JSONObject()
                    .put("id", id)
                    .put("nasId", nasId)
                    .put("nasName", nasName)
                    .put("title", title)
                    .put("workKey", workKey)
                    .put("episodeKey", episodeKey)
                    .put("episodeName", episodeName)
                    .put("posterUrl", posterUrl)
                    .put("sourceId", sourceId)
                    .put("siteKey", siteKey)
                    .put("vodId", vodId)
                    .put("flag", flag)
                    .put("rawEpisodeUrl", rawEpisodeUrl)
                    .put("mediaUrl", mediaUrl)
                    .put("headers", hdr)
                    .put("subs", subArr)
                    .put("streamType", streamType)
                    .put("targetDir", targetDir)
                    .put("targetRelPath", targetRelPath)
                    .put("status", status)
                    .put("downloadedBytes", downloadedBytes)
                    .put("totalBytes", totalBytes)
                    .put("segmentsDone", segmentsDone)
                    .put("segmentsTotal", segmentsTotal)
                    .put("error", error)
                    .put("createdAt", createdAt)
                    .put("updatedAt", updatedAt);
        }

        public JSONObject toClientJson() throws JSONException {
            return new JSONObject()
                    .put("id", id)
                    .put("nasId", nasId)
                    .put("nasName", nasName)
                    .put("title", title)
                    .put("workKey", workKey)
                    .put("episodeKey", episodeKey)
                    .put("episodeName", episodeName)
                    .put("streamType", streamType)
                    .put("targetDir", targetDir)
                    .put("targetRelPath", targetRelPath)
                    .put("status", status)
                    .put("downloadedBytes", downloadedBytes)
                    .put("totalBytes", totalBytes)
                    .put("downloadedText", UgreenNasClient.formatSize(downloadedBytes))
                    .put("totalText", UgreenNasClient.formatSize(totalBytes))
                    .put("segmentsDone", segmentsDone)
                    .put("segmentsTotal", segmentsTotal)
                    .put("progressPct", progressPct())
                    .put("speedBps", speedBps)
                    .put("speedText", formatSpeed(speedBps))
                    .put("error", error)
                    .put("createdAt", createdAt)
                    .put("updatedAt", updatedAt);
        }

        static CacheTask fromStorageJson(JSONObject obj) {
            Map<String, String> hdr = new HashMap<>();
            JSONObject hObj = obj.optJSONObject("headers");
            if (hObj != null) {
                for (Iterator<String> it = hObj.keys(); it.hasNext(); ) {
                    String k = it.next();
                    hdr.put(k, hObj.optString(k));
                }
            }
            List<SubSpec> subList = new ArrayList<>();
            JSONArray sArr = obj.optJSONArray("subs");
            if (sArr != null) {
                for (int i = 0; i < sArr.length(); i++) {
                    JSONObject s = sArr.optJSONObject(i);
                    if (s != null) subList.add(SubSpec.fromJson(s));
                }
            }
            String st = obj.optString("status", STATUS_PAUSED);
            // Any in-flight status restored after app restart becomes paused for clean user resume.
            if (STATUS_DOWNLOADING.equals(st) || STATUS_RESOLVING.equals(st) || STATUS_QUEUED.equals(st)) {
                st = STATUS_PAUSED;
            }
            return new CacheTask(
                    obj.optString("id"),
                    obj.optString("nasId"),
                    obj.optString("nasName", "绿联 NAS"),
                    obj.optString("title"),
                    obj.optString("workKey"),
                    obj.optString("episodeKey"),
                    obj.optString("episodeName"),
                    obj.optString("posterUrl"),
                    obj.optString("sourceId"),
                    obj.optString("siteKey"),
                    obj.optString("vodId"),
                    obj.optString("flag"),
                    obj.optString("rawEpisodeUrl"),
                    obj.optString("mediaUrl"),
                    hdr,
                    subList,
                    obj.optString("streamType"),
                    obj.optString("targetDir"),
                    obj.optString("targetRelPath"),
                    st,
                    obj.optLong("downloadedBytes", 0L),
                    obj.optLong("totalBytes", 0L),
                    obj.optInt("segmentsDone", 0),
                    obj.optInt("segmentsTotal", 0),
                    0L,
                    obj.optString("error"),
                    obj.optLong("createdAt", System.currentTimeMillis()),
                    obj.optLong("updatedAt", System.currentTimeMillis())
            );
        }
    }

    public static final class CachedEntry {
        public final String id;
        public final String nasId;
        public final String nasName;
        public final String title;
        public final String normalizedTitle;
        public final String workKey;
        public final String episodeKey;
        public final String episodeName;
        public final String targetDir;
        public final String relPath;
        public final String posterRelPath;
        public final long sizeBytes;
        public final long completedAt;

        public CachedEntry(String id, String nasId, String nasName, String title, String workKey,
                           String episodeKey, String episodeName, String targetDir, String relPath,
                           String posterRelPath, long sizeBytes, long completedAt) {
            this.id = TextUtils.isEmpty(id) ? UUID.randomUUID().toString() : id;
            this.nasId = nasId == null ? "" : nasId;
            this.nasName = nasName == null ? "绿联 NAS" : nasName;
            this.title = title == null ? "" : title;
            this.normalizedTitle = normalizeTitle(this.title);
            this.workKey = workKey == null ? "" : workKey;
            this.episodeKey = episodeKey == null ? "" : episodeKey;
            this.episodeName = episodeName == null ? "" : episodeName;
            this.targetDir = UgreenNasClient.normalizeRelativePath(targetDir);
            this.relPath = UgreenNasClient.normalizeRelativePath(relPath);
            this.posterRelPath = UgreenNasClient.normalizeRelativePath(posterRelPath);
            this.sizeBytes = Math.max(0L, sizeBytes);
            this.completedAt = completedAt <= 0 ? System.currentTimeMillis() : completedAt;
        }

        public JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("id", id)
                    .put("nasId", nasId)
                    .put("nasName", nasName)
                    .put("title", title)
                    .put("workKey", workKey)
                    .put("episodeKey", episodeKey)
                    .put("episodeName", episodeName)
                    .put("targetDir", targetDir)
                    .put("relPath", relPath)
                    .put("posterRelPath", posterRelPath)
                    .put("sizeBytes", sizeBytes)
                    .put("sizeText", UgreenNasClient.formatSize(sizeBytes))
                    .put("completedAt", completedAt);
        }

        static CachedEntry fromJson(JSONObject obj) {
            return new CachedEntry(
                    obj.optString("id"),
                    obj.optString("nasId"),
                    obj.optString("nasName", "绿联 NAS"),
                    obj.optString("title"),
                    obj.optString("workKey"),
                    obj.optString("episodeKey"),
                    obj.optString("episodeName"),
                    obj.optString("targetDir"),
                    obj.optString("relPath"),
                    obj.optString("posterRelPath"),
                    obj.optLong("sizeBytes", 0L),
                    obj.optLong("completedAt", 0L)
            );
        }
    }

    private NasCacheStore() {
    }

    private static SharedPreferences prefs() {
        return App.get().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public static synchronized List<CacheTask> loadTasks() {
        List<CacheTask> list = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(prefs().getString(KEY_TASKS, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) list.add(CacheTask.fromStorageJson(o));
            }
        } catch (JSONException ignored) {
        }
        return list;
    }

    public static synchronized void saveTasks(List<CacheTask> tasks) {
        try {
            JSONArray arr = new JSONArray();
            int limit = Math.min(tasks.size(), MAX_TASKS);
            for (int i = 0; i < limit; i++) {
                arr.put(tasks.get(i).toStorageJson());
            }
            prefs().edit().putString(KEY_TASKS, arr.toString()).apply();
        } catch (JSONException ignored) {
        }
    }

    public static synchronized List<CachedEntry> loadIndex() {
        List<CachedEntry> list = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(prefs().getString(KEY_INDEX, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && !TextUtils.isEmpty(o.optString("relPath"))) {
                    list.add(CachedEntry.fromJson(o));
                }
            }
        } catch (JSONException ignored) {
        }
        return list;
    }

    public static synchronized void recordCompleted(CachedEntry entry) {
        List<CachedEntry> items = loadIndex();
        items.removeIf(e -> e.nasId.equals(entry.nasId) && e.relPath.equals(entry.relPath));
        items.add(0, entry);
        while (items.size() > MAX_INDEX) items.remove(items.size() - 1);
        persistIndex(items);
    }

    public static synchronized void removeIndexForNas(String nasId) {
        if (TextUtils.isEmpty(nasId)) return;
        List<CachedEntry> items = loadIndex();
        if (items.removeIf(e -> nasId.equals(e.nasId))) {
            persistIndex(items);
        }
    }

    public static synchronized void removeIndexEntry(String nasId, String relPath) {
        String norm = UgreenNasClient.normalizeRelativePath(relPath);
        List<CachedEntry> items = loadIndex();
        if (items.removeIf(e -> e.nasId.equals(nasId) && e.relPath.equals(norm))) {
            persistIndex(items);
        }
    }

    /** Fast local index lookup for Detail page auto-hit ("NAS 本地秒播"). */
    public static synchronized List<CachedEntry> findMatches(String workKey, String title) {
        List<UgreenNasStore.NasConfig> savedNas = UgreenNasStore.list();
        if (savedNas.isEmpty()) return List.of();
        Map<String, String> liveNasNames = new HashMap<>();
        for (UgreenNasStore.NasConfig cfg : savedNas) liveNasNames.put(cfg.id, cfg.name);

        String normTitle = normalizeTitle(title);
        String cleanWorkKey = workKey == null ? "" : workKey.trim();
        if (TextUtils.isEmpty(cleanWorkKey) && TextUtils.isEmpty(normTitle)) return List.of();

        List<CachedEntry> matches = new ArrayList<>();
        Set<String> seenRel = new HashSet<>();
        for (CachedEntry e : loadIndex()) {
            String liveName = liveNasNames.get(e.nasId);
            if (liveName == null) continue;
            boolean workMatch = !TextUtils.isEmpty(cleanWorkKey) && cleanWorkKey.equals(e.workKey);
            boolean titleMatch = !TextUtils.isEmpty(normTitle) && normTitle.equals(e.normalizedTitle);
            if (workMatch || titleMatch) {
                String dedupKey = e.nasId + "|" + e.relPath;
                if (seenRel.add(dedupKey)) {
                    matches.add(new CachedEntry(
                            e.id, e.nasId, liveName, e.title, e.workKey,
                            e.episodeKey, e.episodeName, e.targetDir, e.relPath,
                            e.posterRelPath, e.sizeBytes, e.completedAt
                    ));
                }
            }
        }
        matches.sort((a, b) -> UgreenNasClient.naturalCompare(
                TextUtils.isEmpty(a.episodeName) ? a.relPath : a.episodeName,
                TextUtils.isEmpty(b.episodeName) ? b.relPath : b.episodeName
        ));
        return matches;
    }

    private static void persistIndex(List<CachedEntry> items) {
        try {
            JSONArray arr = new JSONArray();
            for (CachedEntry e : items) arr.put(e.toJson());
            prefs().edit().putString(KEY_INDEX, arr.toString()).apply();
        } catch (JSONException ignored) {
        }
    }

    public static String normalizeTitle(String title) {
        if (TextUtils.isEmpty(title)) return "";
        String s = Normalizer.normalize(title, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).trim();
        s = s.replaceAll("[（(\\[【]\\s*(?:19\\d{2}|20\\d{2}|4k|蓝光|高清|1080p|2160p|国语(?:版)?|粤语(?:版)?|中字)\\s*[）)\\]】]", "");
        s = s.replaceAll("[\\p{P}\\p{Z}\\s·]+", "");
        return s;
    }

    public static String formatSpeed(long bps) {
        if (bps <= 0) return "";
        if (bps >= 1024L * 1024) {
            return String.format(Locale.US, "%.1f MB/s", bps / (1024.0 * 1024.0));
        }
        return String.format(Locale.US, "%d KB/s", Math.max(1, bps / 1024));
    }
}
