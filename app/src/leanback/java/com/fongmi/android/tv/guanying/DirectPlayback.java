package com.fongmi.android.tv.guanying;

import android.content.Context;
import android.content.SharedPreferences;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Vod;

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
import java.util.regex.Pattern;

import okhttp3.HttpUrl;

/** A source-bound playlist for public media served directly by a detached HTTP catalog. */
public final class DirectPlayback {
    private static final Pattern MEDIA_PATH = Pattern.compile(".*\\.(?:m3u8|mpd|mp4|m4v|mkv|webm|flv|ts|mov|avi|mp3|m4a|aac|flac|ogg|wav)$");
    private static final int MAX_CHARS = 256 * 1024;
    private static final int MAX_SNAPSHOTS = 8;
    private final JSONObject data;

    private DirectPlayback(JSONObject data) {
        this.data = data;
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

    private static SharedPreferences disk() {
        return App.get().getSharedPreferences("guanying_direct_playback", Context.MODE_PRIVATE);
    }

    static boolean saved(String token) {
        return disk().contains(token);
    }

    String save() throws JSONException {
        return persist(data.toString());
    }

    private static synchronized String persist(String json) throws JSONException {
        SharedPreferences disk = disk();
        JSONArray order = new JSONArray(disk.getString("order", "[]"));
        SharedPreferences.Editor edit = disk.edit();
        while (order.length() >= MAX_SNAPSHOTS) edit.remove((String) order.remove(0));
        String token = UUID.randomUUID().toString();
        edit.putString(token, json).putString("order", order.put(token).toString()).apply();
        return token;
    }

    public static DirectPlayback load(String token, int cid, String site, String id) throws IOException {
        if (token != null && !token.isEmpty()) {
            try {
                JSONObject data = new JSONObject(disk().getString(token, ""));
                if (data.getInt("cid") == cid && data.getString("site").equals(site) && data.getString("id").equals(id))
                    return new DirectPlayback(data);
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
