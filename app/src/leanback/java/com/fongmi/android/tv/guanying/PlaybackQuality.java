package com.fongmi.android.tv.guanying;

import android.content.Context;
import android.content.SharedPreferences;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Flag;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** The player records a reported video size. This is never used as evidence of a visible first frame. */
public final class PlaybackQuality {
    private static final long TTL = TimeUnit.DAYS.toSeconds(30);
    private static final Pattern UHD = Pattern.compile("(?i)(?<![a-z0-9])(?:4k|(?:bd)?2160p?)(?![a-z0-9]|\\s*[集话話期回])|3840\\s*[x×]\\s*2160(?![0-9])");
    private static final Pattern FHD = Pattern.compile("(?i)(?<![a-z0-9])(?:bd)?1080p?(?![a-z0-9]|\\s*[集话話期回])|1920\\s*[x×]\\s*1080(?![0-9])");
    private static final Pattern HD = Pattern.compile("(?i)(?<![a-z0-9])(?:bd)?720p?(?![a-z0-9]|\\s*[集话話期回])");
    private static final Pattern BLURAY = Pattern.compile("(?i)蓝光|藍光|blu[ -]?ray|(?<![a-z0-9])bd(?:rip|remux|25|50)?(?![a-z])");
    private static final Pattern ORIGINAL = Pattern.compile("原画|原畫");

    private PlaybackQuality() {}

    private static String resolution(String text) {
        if (UHD.matcher(text).find()) return "2160p";
        if (FHD.matcher(text).find()) return "1080p";
        return HD.matcher(text).find() ? "720p" : "";
    }

    private static String format(String text) {
        boolean bluRay = BLURAY.matcher(text).find();
        if (ORIGINAL.matcher(text).find()) return bluRay ? "原画 · 蓝光" : "原画";
        return bluRay ? "蓝光" : "";
    }

    private static void claims(JSONObject item, String label) throws JSONException {
        String resolution = resolution(label), format = format(label);
        if (!resolution.isEmpty()) item.put("claimedResolution", resolution);
        if (!format.isEmpty()) item.put("claimedFormat", format);
    }

    static void episodeClaims(JSONObject item, String name) throws JSONException {
        if (!name.trim().matches("[0-9]+")) claims(item, name);
    }

    static void lineClaims(JSONObject line, Flag flag, String siteName) throws JSONException {
        String raw = flag.getFlag().equalsIgnoreCase(siteName) ? "" : flag.getFlag();
        String show = flag.getShow().equalsIgnoreCase(siteName) ? "" : flag.getShow();
        claims(line, raw + " " + show);
        String resolution = resolution(siteName), format = format(siteName);
        String hint = resolution.isEmpty() ? format : format.isEmpty() ? resolution : resolution + " · " + format;
        if (!hint.isEmpty()) line.put("siteHint", hint);
    }

    private static SharedPreferences prefs() {
        return App.get().getSharedPreferences("guanying_video_sizes", Context.MODE_PRIVATE);
    }

    private static String key(int cid, String site, String id, String flag) {
        return new JSONArray().put(cid).put(site).put(id).put(flag).toString();
    }

    public static synchronized void record(int cid, String site, String id, String flag, int width, int height) {
        if (cid < 0 || site == null || id == null || flag == null || width <= 0 || height <= 0 || width > 65535 || height > 65535) return;
        SharedPreferences prefs = prefs();
        String key = key(cid, site, id, flag);
        long now = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis());
        long old = prefs.getLong(key, 0L);
        long dimensions = (long) width << 16 | height;
        if ((old & 0xffffffffL) == dimensions && now - (old >>> 32) < 3600) return;
        SharedPreferences.Editor edit = prefs.edit();
        Map<String, ?> all = prefs.getAll();
        if (all.size() >= 200 && !all.containsKey(key)) {
            String oldest = null;
            long minimum = Long.MAX_VALUE;
            for (Map.Entry<String, ?> entry : all.entrySet()) {
                if ((long) entry.getValue() < minimum) { minimum = (long) entry.getValue(); oldest = entry.getKey(); }
            }
            if (oldest != null) edit.remove(oldest);
        }
        edit.putLong(key, (now << 32) | dimensions).apply();
    }

    static String read(int cid, String site, String id, String flag) {
        long stored = prefs().getLong(key(cid, site, id, flag), 0L);
        if (stored == 0 || TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()) - (stored >>> 32) > TTL) return "";
        return Math.min((stored >>> 16) & 0xffff, stored & 0xffff) + "p";
    }
}
