package com.fongmi.android.tv.guanying;

import android.content.Context;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import okhttp3.HttpUrl;

/** Only public browse responses enter this directory. Plugin manifests and playback data have separate owners. */
final class GuanyingMetadataCache {
    private static final int MAX_PAGES = 96, MAX_PAGE_BYTES = 384 * 1024, MAX_BYTES = 4 * 1024 * 1024;
    private static final long FRESH = TimeUnit.MINUTES.toMillis(30), EXPIRES = TimeUnit.DAYS.toMillis(2);
    private static final Pattern PRIVATE_TEXT = Pattern.compile("(?i)://|@(?:headers|referer|user-agent|cookie)=|(?:token|sig|sign(?:ature)?|cookie|authorization|password)\\s*[:=]|[\\p{Cntrl}]");
    private static final Pattern PUBLIC_ID = Pattern.compile("[\\p{L}\\p{N}_./-]{1,100}");
    private static final List<String> CARD_FIELDS = List.of("source", "sourceName", "site", "siteName", "title", "remarks", "meta", "group", "workKey");
    private static GuanyingMetadataCache instance;
    private final File directory;
    private long generation;

    static synchronized GuanyingMetadataCache get(Context context) {
        if (instance == null) instance = new GuanyingMetadataCache(context);
        return instance;
    }

    private GuanyingMetadataCache(Context context) {
        directory = new File(context.getCacheDir(), "tvpro-public-catalog-v1");
    }

    static String key(String source, int cid, String site, String group, String sub, int page) {
        if (site.isEmpty() || cid < 0) return "";
        String identity = new JSONArray().put(1).put(source).put(cid).put(site).put(group).put(sub).put(page).toString();
        return UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString();
    }

    synchronized long generation() { return generation; }

    synchronized JSONObject read(String key) {
        if (key.isEmpty()) return null;
        File path = new File(directory, key);
        if (!path.isFile() || path.length() > MAX_PAGE_BYTES) return null;
        AtomicFile file = new AtomicFile(path);
        try {
            JSONObject data = new JSONObject(new String(file.readFully(), StandardCharsets.UTF_8));
            long age = System.currentTimeMillis() - data.getLong("fetchedAt");
            if (age >= 0 && age < EXPIRES) return data.put("stale", age >= FRESH);
        } catch (IOException | JSONException ignored) { }
        file.delete();
        return null;
    }

    synchronized void save(String key, long ticket, JSONObject page) {
        if (key.isEmpty() || generation != ticket) return;
        try {
            JSONObject clean = publicPage(page);
            if (clean == null) return;
            byte[] bytes = clean.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_PAGE_BYTES || (!directory.isDirectory() && !directory.mkdirs())) return;
            AtomicFile file = new AtomicFile(new File(directory, key));
            FileOutputStream stream = file.startWrite();
            try {
                stream.write(bytes);
                file.finishWrite(stream);
            } catch (IOException e) {
                file.failWrite(stream);
                return;
            }
            File[] files = files();
            Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
            long total = 0, now = System.currentTimeMillis();
            for (int i = 0; i < files.length; i++) {
                File entry = files[i];
                if (i >= MAX_PAGES || total + entry.length() > MAX_BYTES || now - entry.lastModified() >= EXPIRES) entry.delete();
                else total += entry.length();
            }
        } catch (IOException | JSONException ignored) {
            // Storage pressure or unsupported upstream metadata must not fail a live response.
        }
    }

    private static JSONObject publicPage(JSONObject page) throws JSONException {
        JSONArray items = new JSONArray(), rows = page.getJSONArray("items");
        if (rows.length() > 300) return null;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject original = rows.getJSONObject(i), card = new JSONObject();
            String id = original.getString("id");
            if (original.optBoolean("folder") || !(id.matches("[0-9]{1,20}") || id.equals("msearch:" + original.optString("title")))) return null;
            for (String field : CARD_FIELDS) {
                String value = original.optString(field);
                if (!publicText(value)) return null;
                card.put(field, value);
            }
            items.put(card.put("id", id).put("poster", publicPoster(original.optString("poster"))));
        }
        JSONObject clean = new JSONObject().put("items", items).put("fetchedAt", page.getLong("fetchedAt"));
        if (page.has("more")) clean.put("more", page.getBoolean("more"));
        if (page.has("groups")) {
            JSONArray groups = new JSONArray(), all = page.getJSONArray("groups");
            if (all.length() > 128) return null;
            for (int i = 0; i < all.length(); i++) {
                JSONObject group = all.getJSONObject(i), header = categoryLabel(group);
                if (header == null) return null;
                if (group.optBoolean("unavailable")) header.put("unavailable", true);
                JSONArray subs = new JSONArray(), original = group.getJSONArray("subs");
                if (original.length() > 256) return null;
                for (int j = 0; j < original.length(); j++) {
                    JSONObject sub = categoryLabel(original.getJSONObject(j));
                    if (sub == null) return null;
                    subs.put(sub);
                }
                groups.put(header.put("subs", subs));
            }
            clean.put("groups", groups);
        }
        return clean;
    }

    private static JSONObject categoryLabel(JSONObject input) throws JSONException {
        String id = input.getString("id"), name = input.getString("name");
        return (id.isEmpty() || PUBLIC_ID.matcher(id).matches()) && publicText(name) ? new JSONObject().put("id", id).put("name", name) : null;
    }

    private static boolean publicText(String value) {
        return value.length() <= 512 && !PRIVATE_TEXT.matcher(value).find();
    }

    static String publicPoster(String raw) {
        HttpUrl url = HttpUrl.parse(raw.startsWith("//") ? "https:" + raw : raw);
        if (url == null || url.port() != HttpUrl.defaultPort(url.scheme()) || !url.username().isEmpty()
                || !url.password().isEmpty() || url.query() != null || url.fragment() != null) return "";
        String path = url.encodedPath();
        boolean douban = url.host().endsWith(".doubanio.com") && path.matches("/view/(?:photo|celebrity)/[A-Za-z0-9_-]+/public/p?[0-9]+\\.(?:jpg|jpeg|png|webp)");
        boolean tmdb = url.host().equals("image.tmdb.org") && path.matches("/t/p/(?:w[0-9]+|original)/[A-Za-z0-9]+\\.(?:jpg|png)");
        return douban || tmdb ? url.toString() : "";
    }

    private File[] files() {
        File[] files = directory.listFiles();
        return files == null ? new File[0] : files;
    }

    synchronized long bytes() {
        long bytes = 0;
        for (File file : files()) bytes += file.length();
        return bytes;
    }

    synchronized long clear() throws IOException {
        generation++;
        for (File file : files()) if (!file.delete() && file.exists()) throw new IOException("部分片单缓存未能清除，请重试");
        return bytes();
    }
}
