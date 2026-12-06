package com.fongmi.android.tv.guanying;

import android.content.Context;
import android.content.SharedPreferences;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Sub;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.nas.UgreenNasClient;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import okhttp3.HttpUrl;

/** A source-bound playlist for public media served directly by a detached HTTP catalog. */
public final class DirectPlayback {
    private static final Pattern MEDIA_PATH = Pattern.compile(".*\\.(?:m3u8|mpd|mp4|m4v|mkv|webm|flv|ts|mov|avi|mp3|m4a|aac|flac|ogg|wav)$");
    private static final int MAX_CHARS = 256 * 1024;
    private static final android.util.LruCache<String, DirectPlayback> session = new android.util.LruCache<>(32);
    private static final ThreadPoolExecutor writer = new ThreadPoolExecutor(0, 1, 20, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8));
    private static final Pattern PRIVATE_PATH = Pattern.compile("(?i)(?:auth|sign|token|secret|ticket|credential|private|expires|key=)|[a-z0-9_-]{24,}|[0-9]{9,}");
    private final String memoryToken;
    private boolean confirmed;
    private final JSONObject data;

    private DirectPlayback(JSONObject data) { this(data, UUID.randomUUID().toString(), false); }

    private DirectPlayback(JSONObject data, String token, boolean confirmed) {
        this.data = data;
        this.memoryToken = token;
        this.confirmed = confirmed;
    }

    static HttpUrl mediaUrl(String raw) {
        String lower = raw.toLowerCase(Locale.ROOT);
        if ((!lower.startsWith("https://") && !lower.startsWith("http://")) || raw.contains("|") || lower.contains("@headers=")
                || lower.contains("url=http") || lower.contains("v=http")) return null;
        HttpUrl url = HttpUrl.parse(raw);
        if (url == null || url.host().equals("localhost") || url.host().startsWith("127.") || url.host().equals("::1")
                || !MEDIA_PATH.matcher(url.encodedPath().toLowerCase(Locale.ROOT)).matches()) return null;
        return url;
    }

    static DirectPlayback capture(String source, int cid, Site site, SiteApi.CatalogReader reader, String id, String flag,
                                  String name, String poster, Map<String, Episode> episodes) throws JSONException {
        if (cid < 0 || episodes.isEmpty() || episodes.size() > 2048) return null;
        JSONArray playlist = new JSONArray();
        JSONObject headers = new JSONObject();
        int length = 0;
        for (Episode ep : episodes.values()) {
            HttpUrl media = mediaUrl(ep.getUrl());
            if (media == null) return null;
            if (!headers.has(media.host())) {
                Map<String, String> matched = reader.directHeaders(site, flag, media);
                if (matched == null) return null;
                headers.put(media.host(), new JSONObject(matched));
            }
            length += ep.getUrl().length() + ep.getName().length();
            if (length > MAX_CHARS) return null;
            playlist.put(new JSONArray().put(ep.getName()).put(ep.getUrl()));
        }
        JSONObject data = new JSONObject().put("source", source).put("cid", cid).put("site", site.getKey()).put("siteName", site.getName())
                .put("id", id).put("flag", flag).put("name", name).put("pic", poster).put("headers", headers).put("episodes", playlist);
        return data.toString().length() <= MAX_CHARS ? new DirectPlayback(data) : null;
    }

    static DirectPlayback captureNas(String nasSiteKey, String siteName, String id, String flag,
                                     String name, String poster, List<UgreenNasClient.VideoItem> videos) throws JSONException {
        if (videos == null || videos.isEmpty()) return null;
        JSONArray playlist = new JSONArray();
        JSONObject subsByUrl = new JSONObject();
        for (UgreenNasClient.VideoItem v : videos) {
            if (v == null || v.streamUrl == null || !isLocalNasStreamUrl(v.streamUrl)) continue;
            playlist.put(new JSONArray().put(v.displayName).put(v.streamUrl));
            if (v.subs != null && !v.subs.isEmpty()) {
                JSONArray subArr = new JSONArray();
                for (UgreenNasClient.SubItem s : v.subs) {
                    subArr.put(new JSONObject()
                            .put("name", s.name)
                            .put("url", s.url)
                            .put("mime", s.mime));
                }
                subsByUrl.put(v.streamUrl, subArr);
            }
        }
        if (playlist.length() == 0) return null;
        JSONObject data = new JSONObject()
                .put("nas", true)
                .put("source", nasSiteKey)
                .put("cid", 0)
                .put("site", nasSiteKey)
                .put("siteName", siteName)
                .put("id", id)
                .put("flag", flag)
                .put("name", name)
                .put("pic", poster == null ? "" : poster)
                .put("headers", new JSONObject())
                .put("episodes", playlist)
                .put("subs", subsByUrl);
        return new DirectPlayback(data);
    }

    private static boolean isLocalNasStreamUrl(String raw) {
        if (raw == null) return false;
        HttpUrl url = HttpUrl.parse(raw);
        return url != null
                && "http".equals(url.scheme())
                && "127.0.0.1".equals(url.host())
                && url.encodedPath().startsWith("/nas/stream");
    }

    private static SharedPreferences disk() {
        return App.get().getSharedPreferences("guanying_direct_playback", Context.MODE_PRIVATE);
    }

    static boolean saved(String token) {
        return session.get(token) != null || disk().contains(token);
    }

    String token() { return memoryToken; }
    String save() { session.put(memoryToken, this); return memoryToken; }

    static boolean publicAddress(String raw) {
        HttpUrl url = HttpUrl.parse(raw);
        return url != null && url.query() == null && url.fragment() == null && url.username().isEmpty()
                && url.password().isEmpty() && url.encodedPath().matches("/[A-Za-z0-9/._-]*")
                && !PRIVATE_PATH.matcher(url.encodedPath()).find();
    }

    boolean publicPlaylist() throws JSONException {
        if (data.optBoolean("nas")) return false;
        JSONObject headers = data.getJSONObject("headers");
        for (Iterator<String> it = headers.keys(); it.hasNext();) if (headers.getJSONObject(it.next()).length() > 0) return false;
        String poster = data.optString("pic"), id = data.optString("id");
        if (!poster.isEmpty() && !publicAddress(poster) || !id.matches("[A-Za-z0-9._-]{1,80}") || PRIVATE_PATH.matcher(id).find()) return false;
        JSONArray episodes = data.getJSONArray("episodes");
        for (int i = 0; i < episodes.length(); i++) if (!publicAddress(episodes.getJSONArray(i).getString(1))) return false;
        return true;
    }

    /** First verified output promotes an ordinary public playlist to the existing bounded resume store. */
    public synchronized void confirmed() {
        if (confirmed) return;
        try {
            writer.execute(() -> {
                try {
                    if (!publicPlaylist()) return;
                    SharedPreferences disk = disk();
                    JSONArray order = new JSONArray(disk.getString("order", "[]"));
                    SharedPreferences.Editor edit = disk.edit();
                    while (order.length() >= 8) edit.remove(order.remove(0).toString());
                    edit.putString(memoryToken, data.toString()).putString("order", order.put(memoryToken).toString()).apply();
                } catch (JSONException ignored) { /* A missing snapshot can be reconstructed at its original site. */ }
            });
            confirmed = true;
        } catch (RejectedExecutionException busy) { /* The current process still owns this playlist. */ }
    }

    public static DirectPlayback load(String token, int cid, String site, String id) throws IOException {
        if (token != null && !token.isEmpty()) {
            try {
                DirectPlayback memory = session.get(token);
                JSONObject data = memory != null ? memory.data : new JSONObject(disk().getString(token, ""));
                if (data.getInt("cid") == cid && data.getString("site").equals(site) && data.getString("id").equals(id))
                    return memory != null ? memory : new DirectPlayback(data, token, true);
            } catch (JSONException ignored) { }
        }
        throw new IOException("直连线路已更新，请返回详情重新选择");
    }

    boolean matches(String source, String flag, String url) throws JSONException {
        return data.getString("source").equals(source) && data.getString("flag").equals(flag) && contains(url);
    }

    public String siteName() {
        return data.optString("siteName");
    }

    private boolean contains(String url) throws JSONException {
        JSONArray episodes = data.getJSONArray("episodes");
        for (int i = 0; i < episodes.length(); i++) if (url.equals(episodes.getJSONArray(i).getString(1))) return true;
        return false;
    }

    public Result detail() throws JSONException {
        Vod item = new Vod();
        item.setId(data.getString("id"));
        item.setName(data.getString("name"));
        item.setPic(data.getString("pic"));
        Flag flag = Flag.create(data.getString("flag"));
        JSONArray episodes = data.getJSONArray("episodes");
        for (int i = 0; i < episodes.length(); i++) {
            JSONArray ep = episodes.getJSONArray(i);
            flag.getEpisodes().add(Episode.create(ep.getString(0), ep.getString(1)));
        }
        item.setFlags(new ArrayList<>(List.of(flag)));
        return Result.vod(item);
    }

    public Result player(String flag, String url) throws Exception {
        if (data.optBoolean("nas")) {
            if (!data.getString("flag").equals(flag) || !isLocalNasStreamUrl(url) || !contains(url)) {
                throw new IOException("绿联 NAS 文件列表已更新，请返回目录重新选择");
            }
            Result result = new Result();
            result.setFlag(flag);
            result.setKey(data.getString("site"));
            result.setUrl(url);
            result.setHeader(new HashMap<>());
            result.setParse(0);
            JSONObject subsByUrl = data.optJSONObject("subs");
            if (subsByUrl != null && subsByUrl.has(url)) {
                JSONArray subArr = subsByUrl.getJSONArray(url);
                List<Sub> subs = new ArrayList<>(subArr.length());
                for (int i = 0; i < subArr.length(); i++) {
                    JSONObject s = subArr.getJSONObject(i);
                    subs.add(Sub.create(s.optString("name"), s.optString("url"), "", s.optString("mime")));
                }
                if (!subs.isEmpty()) result.setSubs(subs);
            }
            return result;
        }
        HttpUrl media = mediaUrl(url);
        if (!data.getString("flag").equals(flag) || media == null || !contains(url)) throw new IOException("直连线路没有所选剧集，请返回详情重新选择");
        JSONObject stored = data.getJSONObject("headers").getJSONObject(media.host());
        Map<String, String> headers = new HashMap<>();
        for (Iterator<String> it = stored.keys(); it.hasNext();) {
            String key = it.next();
            headers.put(key, stored.getString(key));
        }
        Result result = new Result();
        result.setFlag(flag);
        result.setKey(data.getString("site"));
        result.setUrl(url);
        result.setHeader(headers);
        result.setParse(0);
        return result;
    }
}
