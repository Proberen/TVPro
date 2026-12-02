package com.fongmi.android.tv.guanying;

import android.text.TextUtils;
import android.util.Base64;

import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.History;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class LibraryEpisodes {

    private static final Pattern FINISHED = Pattern.compile("^(?:已?完[结結]|全集完[结結]|全\\s*\\d{1,4}\\s*集|\\d{1,4}\\s*集全)$");
    private static final Pattern NUMBERED = Pattern.compile("^(?:第\\s*|EP\\s*)?(\\d{1,4})(?:\\s*[集话話])?$", Pattern.CASE_INSENSITIVE);
    private static final ThreadLocal<MessageDigest> DIGEST = new ThreadLocal<>() {
        @Override
        protected MessageDigest initialValue() {
            try {
                return MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    };

    private LibraryEpisodes() {
    }

    public static boolean complete(History history) {
        return complete(history.getPosition(), history.getDuration());
    }

    static boolean complete(long position, long duration) {
        return duration > 0 && (double) position / duration >= 0.9;
    }

    // Signed episode URLs may change. A unique name on the selected line is still identifiable.
    public static Episode find(List<Episode> episodes, String name, String urlHash) {
        Episode named = null, hashed = null, aligned = null;
        int matches = 0, hashes = 0, alignedMatches = 0;
        String key = EpisodeAligner.key(name == null ? "" : name, 0, false);
        for (Episode episode : episodes) {
            if (!TextUtils.isEmpty(urlHash) && urlHash.equals(fingerprint(episode.getUrl()))) {
                if (episode.getName().equals(name)) return episode;
                hashed = episode;
                hashes++;
            }
            if (episode.getName().equals(name)) {
                named = episode;
                matches++;
            }
            if (EpisodeAligner.key(episode.getName(), 0, false).equals(key)) { aligned = episode; alignedMatches++; }
        }
        return hashes == 1 ? hashed : matches == 1 ? named : alignedMatches == 1 ? aligned : null;
    }

    // Keep names and short fingerprints for matching native history. Playback always resolves a fresh URL.
    static JSONArray summary(JSONArray routes) throws JSONException {
        JSONArray result = new JSONArray();
        for (int i = 0; i < routes.length(); i++) {
            JSONObject route = routes.getJSONObject(i);
            JSONArray episodes = route.getJSONArray("episodes");
            JSONArray names = new JSONArray();
            for (int j = 0; j < episodes.length(); j++) {
                JSONObject episode = episodes.getJSONObject(j);
                names.put(new JSONArray().put(episode.optString("name")).put(fingerprint(episode.optString("url"))));
            }
            result.put(new JSONObject().put("flag", route.optString("flag", route.optString("name"))).put("episodes", names));
        }
        return result;
    }

    public static String fingerprint(String url) {
        if (url.isEmpty()) return "";
        byte[] digest = DIGEST.get().digest(url.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(digest, 0, 12, Base64.NO_PADDING | Base64.NO_WRAP | Base64.URL_SAFE);
    }

    private static int find(JSONArray episodes, String name, String urlHash) throws JSONException {
        int named = -1, hashed = -1, aligned = -1;
        int matches = 0, hashes = 0, alignedMatches = 0;
        String key = EpisodeAligner.key(name, 0, false);
        for (int i = 0; i < episodes.length(); i++) {
            JSONArray entry = episodes.getJSONArray(i);
            if (!urlHash.isEmpty() && urlHash.equals(entry.getString(1))) {
                if (entry.getString(0).equals(name)) return i;
                hashed = i;
                hashes++;
            }
            if (entry.getString(0).equals(name)) {
                named = i;
                matches++;
            }
            if (EpisodeAligner.key(entry.getString(0), 0, false).equals(key)) { aligned = i; alignedMatches++; }
        }
        return hashes == 1 ? hashed : matches == 1 ? named : alignedMatches == 1 ? aligned : -1;
    }

    static int percent(History history) {
        if (history == null || history.getPosition() <= 0 || history.getDuration() <= 0) return 0;
        return (int) Math.min(100, 100.0 * history.getPosition() / history.getDuration());
    }

    // Some feeds list the newest episode first. Only reverse the next step for an unambiguous numbered run.
    private static boolean newestFirst(JSONArray episodes) throws JSONException {
        if (episodes.length() < 2) return false;
        int previous = Integer.MAX_VALUE;
        for (int i = 0; i < episodes.length(); i++) {
            Matcher match = NUMBERED.matcher(episodes.getJSONArray(i).getString(0).trim());
            if (!match.matches()) return false;
            int number = Integer.parseInt(match.group(1));
            if (number >= previous) return false;
            previous = number;
        }
        return true;
    }

    static String partialLabel(History history, boolean showEpisode) {
        String name = showEpisode ? history.getVodRemarks() : "";
        long seconds = history.getPosition() / 1000;
        String elapsed = seconds < 60 ? seconds + " 秒" : seconds / 60 + " 分钟";
        String progress = history.getDuration() > 0 ? "已看 " + percent(history) + "%" : "已看 " + elapsed;
        return name.isEmpty() ? progress : name + " · " + progress;
    }

    static JSONObject describe(JSONObject card, JSONArray routes, History history, boolean followed, boolean sameSource) throws JSONException {
        int route = -1;
        int seen = -1;
        String hash = history == null ? "" : fingerprint(history.getEpisodeUrl());
        for (int i = 0; i < routes.length(); i++) {
            JSONObject line = routes.getJSONObject(i);
            JSONArray episodes = line.getJSONArray("episodes");
            if (episodes.length() == 0) continue;
            if (route < 0) route = i;
            if (history != null && line.getString("flag").equals(history.getVodFlag())) {
                route = i;
                seen = find(episodes, history.getVodRemarks(), hash);
                break;
            }
        }
        // The old line can disappear while this site's same episode remains on another line.
        if (history != null && seen < 0) {
            for (int i = 0; i < routes.length(); i++) {
                int index = find(routes.getJSONObject(i).getJSONArray("episodes"), history.getVodRemarks(), hash);
                if (index >= 0) {
                    route = i;
                    seen = index;
                    break;
                }
            }
        }
        JSONArray episodes = route < 0 ? new JSONArray() : routes.getJSONObject(route).getJSONArray("episodes");
        boolean available = sameSource && episodes.length() > 0;
        boolean finished = seen >= 0 && complete(history);
        boolean started = seen >= 0 && history.getPosition() > 0;
        if (followed) card.put("canFollow", true);
        boolean series = card.optBoolean("canFollow");
        boolean newestFirst = series && newestFirst(episodes);
        int next = seen + (newestFirst ? -1 : 1);
        boolean hasNext = series && finished && next >= 0 && next < episodes.length();
        int first = newestFirst ? episodes.length() - 1 : 0;
        int target = hasNext ? next : seen >= 0 ? seen : first;
        String name = available ? episodes.getJSONArray(target).getString(0) : "";
        boolean partial = started && !finished;
        String play = series ? (partial ? "继续 " : "播放 ") + name : partial ? "继续播放" : "播放";
        String state;
        String label;
        if (!available) {
            state = "unavailable";
            label = sameSource ? "当前没有可用线路" : "切回 " + card.optString("sourceName", card.optString("source")) + " 可查看";
            play = "暂不可播";
        } else if (partial) {
            state = "partial";
            label = partialLabel(history, series);
        } else if (hasNext) {
            state = "new";
            label = "接着看 " + name;
        } else if (finished) {
            boolean done = !series || FINISHED.matcher(card.optString("remarks").trim()).matches();
            state = done ? "done" : "caught";
            label = done ? "已看完" : "已追平至 " + name + " · 等待更新";
            play = series ? "重播 " + name : "重新播放";
        } else {
            state = "ready";
            label = series ? "从 " + name + " 开始" : "播放";
        }
        return card.put("followed", followed).put("available", available).put("state", state)
                .put("targetRoute", Math.max(route, 0)).put("targetEpisode", target).put("playLabel", play)
                .put("label", label).put("progress", partial ? percent(history) : 0);
    }
}
