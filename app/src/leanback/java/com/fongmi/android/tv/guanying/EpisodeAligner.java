package com.fongmi.android.tv.guanying;

import com.fongmi.android.tv.bean.Episode;

import java.text.Normalizer;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class EpisodeAligner {
    private static final Pattern DATE = Pattern.compile("(?<!\\d)((?:19|20)\\d{2})[-/.年]?(0[1-9]|1[0-2])[-/.月]?(0[1-9]|[12]\\d|3[01])(?!\\d)");
    private static final Pattern PART = Pattern.compile("(?i)(?:^[-_.]\\s*|第\\s*|part\\s*)(\\d{1,3})(?:[期集部])?|([上中下])(?:集|期|部|篇)?");
    private static final Pattern EPISODE = Pattern.compile("(?i)^(?:s(\\d{1,3})\\s*e\\s*|ep?\\.?\\s*|第\\s*)?([\\d零一二两三四五六七八九十百]{1,5})\\s*(?:集|期|话|話|回)?$");
    private static final Pattern SPECIAL = Pattern.compile("番外|花絮|预告|先导|纯享|加更|彩蛋|特辑|特别篇");
    private static final Pattern MOVIE = Pattern.compile("(?i)^(?:正片|电影|电影正片|hd|bd|蓝光|高清|4k|1080p|2160p)$");
    private static final Pattern NUMBERED_KEY = Pattern.compile("^(ep:[0-9]{1,3}:)([0-9]{1,4})$");
    private static final Pattern DATED_KEY = Pattern.compile("^(date:[0-9]{8}:)([0-9]{1,3}|[上中下])?$");

    // Ascending and descending listings have the same successor. Extras and ambiguous names are never advanced.
    static String successorKey(String key, Collection<String> available) {
        if (!available.contains(key)) return "";
        Matcher match = NUMBERED_KEY.matcher(key);
        if (match.matches()) {
            String next = match.group(1) + (Integer.parseInt(match.group(2)) + 1);
            return available.contains(next) ? next : "";
        }
        Matcher date = DATED_KEY.matcher(key);
        if (!date.matches()) return "";
        String part = date.group(2);
        if (part == null) return available.stream().filter(k -> k.length() == key.length() && DATED_KEY.matcher(k).matches() && k.compareTo(key) > 0)
                .min(String::compareTo).orElse("");
        String prefix = date.group(1), next;
        if (part.equals("上")) next = available.contains(prefix + "中") ? prefix + "中" : prefix + "下";
        else if (part.equals("中")) next = prefix + "下";
        else if (part.equals("下")) return "";
        else next = prefix + (Integer.parseInt(part) + 1);
        return available.contains(next) ? next : "";
    }

    static Map<Episode, String> keys(List<Episode> episodes, WorkMatcher.Work work) {
        Map<Episode, String> byEpisode = new IdentityHashMap<>();
        Map<String, Integer> counts = new HashMap<>();
        long playable = episodes.stream().filter(ep -> !ep.getUrl().isEmpty() && !ep.getUrl().startsWith("msearch:")).count();
        for (Episode ep : episodes) {
            if (ep.getUrl().isEmpty() || ep.getUrl().startsWith("msearch:")) continue;
            String key = key(ep.getName(), work.season(), playable == 1 && work.kind().equals("movie"));
            counts.merge(key, 1, Integer::sum);
            byEpisode.put(ep, key);
        }
        byEpisode.replaceAll((ep, key) -> counts.get(key) > 1 ? key + ":" + LibraryEpisodes.fingerprint(ep.getUrl()) : key);
        return byEpisode;
    }

    static String key(String name, int season, boolean singleMovie) {
        String text = Normalizer.normalize(name.trim(), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        Matcher marker = SPECIAL.matcher(text);
        String special = marker.find() ? ":" + marker.group() : "";
        Matcher date = DATE.matcher(text);
        if (date.find()) {
            String remainder = text.substring(date.end()).replaceFirst("^[\\s(【\\[]+", "");
            Matcher part = PART.matcher(remainder);
            String value = "";
            if (part.find()) value = part.group(1) == null ? part.group(2) : Integer.toString(Integer.parseInt(part.group(1)));
            return "date:" + date.group(1) + date.group(2) + date.group(3) + ":" + value + special;
        }
        if (singleMovie && special.isEmpty() && (MOVIE.matcher(text).matches() || text.matches("0*1"))) return "movie";
        Matcher ep = EPISODE.matcher(SPECIAL.matcher(text).replaceAll("").trim());
        if (ep.matches()) {
            int n = WorkMatcher.number(ep.group(2));
            if (n >= 0) return "ep:" + (ep.group(1) == null ? Math.max(season, 1) : Integer.parseInt(ep.group(1))) + ":" + n + special;
        }
        return "name:" + text.replaceAll("\\s+", "");
    }
}
