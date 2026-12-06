package com.fongmi.android.tv.api.config;

import android.text.TextUtils;

import com.fongmi.android.tv.bean.Live;
import com.github.catvod.utils.Prefers;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Curated, verified IPv4-first built-in live TV sources + custom user live source persistence
 * for TVPro. Guarantees working CCTV/provincial satellite TV channels even when remote VOD
 * config URLs expire or fail TLS handshakes.
 */
public final class TvProLiveSources {

    private static final String KEY_SELECTED = "tvpro_live_selected_name";
    private static final String KEY_CUSTOM_LIST = "tvpro_live_custom_sources";
    private static final String DEFAULT_EPG = "https://epg.112114.xyz/?ch={name}&date={date}";

    public static final String PRIMARY_NAME = "TVPro 精选卫视";
    private static final String DEAD_KSTORE_WEX = "https://d.kstore.dev/download/9280/wex.json";
    private static final String LIVE_KSTORE_WEX = "https://9280.kstore.vip/newwex.json";

    private static final Gson GSON = new Gson();
    private static final Type CUSTOM_LIST_TYPE = new TypeToken<List<CustomSource>>() {}.getType();

    private TvProLiveSources() {
    }

    public static String normalizeUrl(String url) {
        if (TextUtils.isEmpty(url)) return "";
        String trimmed = url.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.equals(DEAD_KSTORE_WEX) || lower.contains("d.kstore.dev/download/9280/")) {
            return LIVE_KSTORE_WEX;
        }
        return trimmed;
    }

    public static boolean isBrokenLegacyDefault(String name) {
        if (TextUtils.isEmpty(name)) return true;
        String trimmed = name.trim();
        return trimmed.equalsIgnoreCase("Kimentanm");
    }

    public static String getSelectedName() {
        return Prefers.getString(KEY_SELECTED, "");
    }

    public static void setSelectedName(String name) {
        Prefers.put(KEY_SELECTED, name == null ? "" : name.trim());
    }

    public static List<Live> defaults() {
        List<Live> list = new ArrayList<>();
        list.add(createBuiltIn(
                PRIMARY_NAME,
                "http://193.123.86.190:14888/TV/iptv.php",
                "bingcha/1.1 (mianfeifenxiang) ",
                DEFAULT_EPG
        ));
        list.add(createBuiltIn(
                "TVPro 每日测速 IPv4",
                "https://cdn.jsdelivr.net/gh/Guovin/iptv-api@gd/output/ipv4/result.m3u",
                "",
                DEFAULT_EPG
        ));
        list.add(createBuiltIn(
                "TVPro 多线聚合 IPv4",
                "https://cdn.jsdelivr.net/gh/suxuang/myIPTV@main/ipv4.m3u",
                "",
                DEFAULT_EPG
        ));
        list.add(createBuiltIn(
                "TVPro 备用全库",
                "https://cdn.jsdelivr.net/gh/qingwen07/awesome-iptv@main/tvbox_live_all.txt",
                "",
                DEFAULT_EPG
        ));
        return list;
    }

    private static Live createBuiltIn(String name, String url, String ua, String epg) {
        Live live = new Live(name, url);
        if (!TextUtils.isEmpty(ua)) live.setUa(ua);
        if (!TextUtils.isEmpty(epg)) live.setEpg(epg);
        return live;
    }

    public static boolean isBuiltIn(String name) {
        if (TextUtils.isEmpty(name)) return false;
        for (Live item : defaults()) {
            if (name.equals(item.getName())) return true;
        }
        return false;
    }

    public static List<CustomSource> getCustomSources() {
        String raw = Prefers.getString(KEY_CUSTOM_LIST, "");
        if (TextUtils.isEmpty(raw)) return new ArrayList<>();
        try {
            List<CustomSource> parsed = GSON.fromJson(raw, CUSTOM_LIST_TYPE);
            return parsed == null ? new ArrayList<>() : new ArrayList<>(parsed);
        } catch (Exception ignored) {
            return new ArrayList<>();
        }
    }

    public static boolean isCustom(String name) {
        if (TextUtils.isEmpty(name)) return false;
        for (CustomSource src : getCustomSources()) {
            if (name.equals(src.name)) return true;
        }
        return false;
    }

    public static Live addCustomSource(String name, String url) {
        String cleanUrl = url == null ? "" : url.trim();
        if (TextUtils.isEmpty(cleanUrl)) return null;
        String cleanName = name == null ? "" : name.trim();
        final String finalName = TextUtils.isEmpty(cleanName)
                ? "自定义直播源 " + (getCustomSources().size() + 1)
                : cleanName;
        List<CustomSource> list = getCustomSources();
        list.removeIf(item -> finalName.equals(item.name) || cleanUrl.equals(item.url));
        list.add(0, new CustomSource(finalName, cleanUrl));
        Prefers.put(KEY_CUSTOM_LIST, GSON.toJson(list));
        setSelectedName(finalName);
        return createBuiltIn(finalName, cleanUrl, "", DEFAULT_EPG);
    }

    public static boolean removeCustomSource(String name) {
        if (TextUtils.isEmpty(name)) return false;
        List<CustomSource> list = getCustomSources();
        boolean removed = list.removeIf(item -> name.equals(item.name));
        if (removed) {
            Prefers.put(KEY_CUSTOM_LIST, GSON.toJson(list));
            if (name.equals(getSelectedName())) {
                setSelectedName(PRIMARY_NAME);
            }
        }
        return removed;
    }

    public static List<Live> merge(List<Live> remoteLives) {
        List<Live> merged = new ArrayList<>();
        Set<String> seenNames = new LinkedHashSet<>();
        Set<String> seenUrls = new LinkedHashSet<>();

        for (CustomSource custom : getCustomSources()) {
            if (TextUtils.isEmpty(custom.name) || TextUtils.isEmpty(custom.url)) continue;
            addUnique(merged, seenNames, seenUrls, createBuiltIn(custom.name, custom.url, "", DEFAULT_EPG));
        }

        for (Live builtIn : defaults()) {
            addUnique(merged, seenNames, seenUrls, builtIn);
        }

        if (remoteLives != null) {
            for (Live remote : remoteLives) {
                if (remote == null || remote.isEmpty()) continue;
                addUnique(merged, seenNames, seenUrls, remote);
            }
        }
        return merged;
    }

    private static void addUnique(List<Live> target, Set<String> seenNames, Set<String> seenUrls, Live live) {
        String nameKey = live.getName().trim();
        String urlKey = live.getUrl().trim().toLowerCase(Locale.ROOT);
        if (TextUtils.isEmpty(nameKey)) return;
        if (seenNames.contains(nameKey)) return;
        if (!TextUtils.isEmpty(urlKey) && seenUrls.contains(urlKey)) return;
        seenNames.add(nameKey);
        if (!TextUtils.isEmpty(urlKey)) seenUrls.add(urlKey);
        target.add(live);
    }

    public static final class CustomSource {
        public String name;
        public String url;

        public CustomSource() {
        }

        public CustomSource(String name, String url) {
            this.name = name;
            this.url = url;
        }
    }
}
