package com.fongmi.android.tv.server.process;

import android.net.Uri;
import android.text.TextUtils;
import android.util.LruCache;

import com.fongmi.android.tv.server.Nano;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.server.impl.Process;
import com.github.catvod.crawler.SpiderDebug;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Response;
import okhttp3.OkHttpClient;
import okhttp3.Request;

/**
 * Built-in zero-config multi-platform danmaku resolver served over TVPro's local Nano HTTP server.
 * Discovers official episode IDs via 360kan and pulls public barrage segments from Tencent Video,
 * MangoTV, and Bilibili, rendering standard Bilibili XML consumed by media3's BiliParser.
 */
public class BuiltInDanmaku implements Process {

    public static final String SEARCH_PATH = "/tvpro/danmaku";
    public static final String XML_PATH = "/tvpro/danmaku/xml";
    public static final String SEARCH_TEMPLATE = SEARCH_PATH + "?name={name}&episode={episode}";

    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    private static final Pattern QQ_VID = Pattern.compile("/(?:cover/[^/]+|page)/([A-Za-z0-9]+)\\.html");
    private static final Pattern MGTV_IDS = Pattern.compile("/b/(\\d+)/(\\d+)\\.html");
    private static final Pattern BILI_BV = Pattern.compile("(BV[0-9A-Za-z]{10})");
    private static final Pattern BILI_EP = Pattern.compile("/play/ep(\\d+)");
    private static final Pattern DATE_8 = Pattern.compile("(20\\d{2})[-/.]?(\\d{2})[-/.]?(\\d{2})");
    private static final Pattern DATE_4 = Pattern.compile("(?<!\\d)(\\d{2})[-/.](\\d{2})(?!\\d)");
    private static final Pattern EP_NUM = Pattern.compile("(?:第|EP|E|集|话|話|期)?\\s*0*(\\d{1,4})(?!\\d)", Pattern.CASE_INSENSITIVE);
    private static final Pattern BRACKET_TAG = Pattern.compile("[\\[【(（][^\\]】)）]{1,24}[\\]】)）]");

    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build();

    private static final ExecutorService FETCH_POOL = Executors.newFixedThreadPool(8);
    private static final LruCache<String, String> XML_CACHE = new LruCache<>(10);
    private static final LruCache<String, String> SEARCH_CACHE = new LruCache<>(24);

    @Override
    public boolean isRequest(IHTTPSession session, String url) {
        return SEARCH_PATH.equals(url) || XML_PATH.equals(url);
    }

    @Override
    public Response doResponse(IHTTPSession session, String url, Map<String, String> files) {
        try {
            Map<String, String> params = new LinkedHashMap<>(session.getParms());
            if (XML_PATH.equals(url)) {
                return serveXml(params);
            }
            return serveSearch(params);
        } catch (Throwable e) {
            SpiderDebug.log("danmaku", "builtin error url=%s err=%s", url, e.getMessage());
            return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", "[]");
        }
    }

    private Response serveSearch(Map<String, String> params) {
        String rawName = safe(params.get("name"));
        String rawEpisode = safe(params.get("episode"));
        if (rawName.isEmpty()) {
            return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", "[]");
        }
        String cacheKey = rawName + "\u0000" + rawEpisode;
        String cached = SEARCH_CACHE.get(cacheKey);
        if (cached != null) {
            return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", cached);
        }
        List<Candidate> candidates = findCandidates(rawName, rawEpisode);
        JSONArray array = new JSONArray();
        Set<String> seenUrls = new LinkedHashSet<>();
        for (Candidate c : candidates) {
            if (!seenUrls.add(c.xmlUrl)) continue;
            try {
                array.put(new JSONObject()
                        .put("name", c.label)
                        .put("source", c.source)
                        .put("url", c.xmlUrl));
            } catch (Exception ignored) {
            }
            if (array.length() >= 18) break;
        }
        String json = array.toString();
        if (array.length() > 0) SEARCH_CACHE.put(cacheKey, json);
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", json);
    }

    private Response serveXml(Map<String, String> params) {
        String platform = safe(params.get("platform")).toLowerCase(Locale.ROOT);
        String vid = safe(params.get("vid"));
        String cid = safe(params.get("cid"));
        String key = platform + ":" + cid + ":" + vid;
        String cached = XML_CACHE.get(key);
        if (cached != null) {
            return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/xml; charset=utf-8", cached);
        }
        String xml = switch (platform) {
            case "qq" -> fetchTencentXml(vid);
            case "imgo" -> fetchMangoXml(cid, vid);
            case "bilibili" -> fetchBilibiliXml(cid, vid);
            default -> emptyXml();
        };
        if (xml != null && xml.contains("<d p=")) XML_CACHE.put(key, xml);
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/xml; charset=utf-8", xml == null ? emptyXml() : xml);
    }

    private List<Candidate> findCandidates(String rawName, String rawEpisode) {
        String cleanName = cleanTitle(rawName);
        List<Candidate> results = search360Kan(cleanName, rawEpisode);
        if (results.isEmpty() && !cleanName.equals(rawName)) {
            results = search360Kan(rawName.trim(), rawEpisode);
        }
        if (results.isEmpty()) {
            String strippedSeason = cleanName.replaceAll("第[一二三四五六七八九十0-9]+[季部].*$", "").trim();
            if (!strippedSeason.isEmpty() && !strippedSeason.equals(cleanName)) {
                results = search360Kan(strippedSeason, rawEpisode);
            }
        }
        results.sort((a, b) -> Integer.compare(b.score, a.score));
        return results;
    }

    private List<Candidate> search360Kan(String query, String episodeQuery) {
        List<Candidate> out = new ArrayList<>();
        String body = httpGet("https://api.so.360kan.com/index?force_v=1&kw=" + encode(query));
        if (body.isEmpty()) return out;
        try {
            JSONObject root = new JSONObject(body);
            JSONObject data = root.optJSONObject("data");
            if (data == null) return out;
            JSONObject longData = data.optJSONObject("longData");
            JSONArray rows = longData == null ? null : longData.optJSONArray("rows");
            if (rows == null || rows.length() == 0) return out;

            EpHint hint = parseEpisodeHint(episodeQuery);
            int limit = Math.min(rows.length(), 4);
            for (int i = 0; i < limit; i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                String title = safe(row.optString("titleTxt"));
                if (title.isEmpty()) title = safe(row.optString("title"));
                int titleScore = scoreTitle(query, title);
                if (i > 0 && titleScore < 20) continue;

                String cat = safe(row.optString("cat_id"));
                String enId = safe(row.optString("en_id"));
                JSONObject playlinks = row.optJSONObject("playlinks");
                if (playlinks == null) continue;

                List<String> sites = supportedSites(playlinks);
                for (String site : sites) {
                    Object linkVal = playlinks.opt(site);
                    if ("1".equals(cat)) {
                        String url = linkVal instanceof String s ? s : "";
                        Candidate c = buildCandidate(site, title, "正片", url, titleScore + 80);
                        if (c != null) out.add(c);
                    } else if ("3".equals(cat)) {
                        collectVariety(out, cat, enId, site, title, titleScore, hint, linkVal);
                    } else {
                        collectSeries(out, cat, enId, site, title, titleScore, hint, linkVal);
                    }
                }
            }
        } catch (Exception e) {
            SpiderDebug.log("danmaku", "360kan parse err=%s", e.getMessage());
        }
        return out;
    }

    private void collectVariety(List<Candidate> out, String cat, String enId, String site, String title,
                                int titleScore, EpHint hint, Object inlineLinks) {
        List<JSONObject> episodes = new ArrayList<>();
        if (!enId.isEmpty()) {
            String yearParam = hint.year > 0 ? "&year=" + hint.year : "";
            String detailUrl = "https://api.web.360kan.com/v1/detail?cat=" + encode(cat)
                    + "&id=" + encode(enId) + "&site=" + encode(site) + yearParam;
            JSONArray defaultEps = fetchDetailVarietyEpisodes(detailUrl);
            if ((defaultEps == null || defaultEps.length() == 0) && !yearParam.isEmpty()) {
                defaultEps = fetchDetailVarietyEpisodes("https://api.web.360kan.com/v1/detail?cat=" + encode(cat)
                        + "&id=" + encode(enId) + "&site=" + encode(site));
            }
            if (defaultEps != null) {
                for (int i = 0; i < defaultEps.length(); i++) {
                    JSONObject ep = defaultEps.optJSONObject(i);
                    if (ep != null) episodes.add(ep);
                }
            }
        }
        if (episodes.isEmpty() && inlineLinks instanceof JSONArray arr) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject ep = arr.optJSONObject(i);
                if (ep != null) episodes.add(ep);
            }
        }
        List<Candidate> scored = new ArrayList<>();
        for (JSONObject ep : episodes) {
            String url = safe(ep.optString("url"));
            String period = safe(ep.optString("period"));
            String pubdate = safe(ep.optString("pubdate"));
            String epName = safe(ep.optString("name"));
            String epNum = safe(ep.optString("playlink_num"));
            int epScore = scoreVarietyEpisode(hint, period, pubdate, epName, epNum);
            String labelEp = !period.isEmpty() && !epName.isEmpty() ? period + " " + epName
                    : !epName.isEmpty() ? epName : !period.isEmpty() ? period : "第" + epNum + "期";
            Candidate c = buildCandidate(site, title, labelEp, url, titleScore + epScore);
            if (c != null) scored.add(c);
        }
        scored.sort((a, b) -> Integer.compare(b.score, a.score));
        for (int i = 0; i < Math.min(scored.size(), 8); i++) out.add(scored.get(i));
    }

    private JSONArray fetchDetailVarietyEpisodes(String url) {
        String body = httpGet(url);
        if (body.isEmpty()) return null;
        try {
            JSONObject data = new JSONObject(body).optJSONObject("data");
            if (data == null) return null;
            JSONArray def = data.optJSONArray("defaultepisode");
            if (def != null && def.length() > 0) return def;
            JSONObject all = data.optJSONObject("allepidetail");
            if (all != null) {
                for (Iterator<String> it = all.keys(); it.hasNext(); ) {
                    JSONArray arr = all.optJSONArray(it.next());
                    if (arr != null && arr.length() > 0) return arr;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void collectSeries(List<Candidate> out, String cat, String enId, String site, String title,
                               int titleScore, EpHint hint, Object inlineLink) {
        int wanted = hint.number > 0 ? hint.number : 1;
        int start = Math.max(1, wanted - 2);
        int end = Math.max(start + 9, wanted + 2);
        List<Candidate> scored = new ArrayList<>();
        if (!enId.isEmpty()) {
            String detailUrl = "https://api.web.360kan.com/v1/detail?cat=" + encode(cat)
                    + "&id=" + encode(enId) + "&site=" + encode(site) + "&start=" + start + "&end=" + end;
            String body = httpGet(detailUrl);
            if (!body.isEmpty()) {
                try {
                    JSONObject data = new JSONObject(body).optJSONObject("data");
                    JSONObject all = data == null ? null : data.optJSONObject("allepidetail");
                    JSONArray eps = all == null ? null : all.optJSONArray(site);
                    if (eps != null) {
                        for (int i = 0; i < eps.length(); i++) {
                            JSONObject ep = eps.optJSONObject(i);
                            if (ep == null) continue;
                            String url = safe(ep.optString("url"));
                            String numStr = safe(ep.optString("playlink_num"));
                            int num = parseInt(numStr, -1);
                            int epScore = num == wanted ? 100 : (num > 0 ? Math.max(0, 40 - Math.abs(num - wanted) * 8) : 10);
                            String epLabel = num > 0 ? "第" + num + "集" : safe(ep.optString("name"));
                            Candidate c = buildCandidate(site, title, epLabel, url, titleScore + epScore);
                            if (c != null) scored.add(c);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }
        if (scored.isEmpty() && inlineLink instanceof String url && !url.isEmpty()) {
            Candidate c = buildCandidate(site, title, hint.raw.isEmpty() ? "第1集" : hint.raw, url, titleScore + 30);
            if (c != null) scored.add(c);
        }
        scored.sort((a, b) -> Integer.compare(b.score, a.score));
        for (int i = 0; i < Math.min(scored.size(), 5); i++) out.add(scored.get(i));
    }

    private Candidate buildCandidate(String site, String title, String epLabel, String pageUrl, int score) {
        if (pageUrl.isEmpty()) return null;
        String base = Server.get().getAddress(XML_PATH);
        if ("qq".equals(site)) {
            Matcher m = QQ_VID.matcher(pageUrl);
            if (!m.find()) return null;
            String vid = m.group(1);
            String xmlUrl = base + "?platform=qq&vid=" + encode(vid);
            return new Candidate(title + " · " + epLabel, "腾讯视频", xmlUrl, score + 10);
        }
        if ("imgo".equals(site)) {
            Matcher m = MGTV_IDS.matcher(pageUrl);
            if (!m.find()) return null;
            String cid = m.group(1);
            String vid = m.group(2);
            String xmlUrl = base + "?platform=imgo&cid=" + encode(cid) + "&vid=" + encode(vid);
            return new Candidate(title + " · " + epLabel, "芒果TV", xmlUrl, score + 10);
        }
        if ("bilibili".equals(site)) {
            Matcher bv = BILI_BV.matcher(pageUrl);
            Matcher ep = BILI_EP.matcher(pageUrl);
            if (bv.find()) {
                String xmlUrl = base + "?platform=bilibili&vid=" + encode(bv.group(1));
                return new Candidate(title + " · " + epLabel, "哔哩哔哩", xmlUrl, score + 8);
            }
            if (ep.find()) {
                String xmlUrl = base + "?platform=bilibili&cid=" + encode("ep" + ep.group(1));
                return new Candidate(title + " · " + epLabel, "哔哩哔哩", xmlUrl, score + 8);
            }
        }
        return null;
    }

    private String fetchTencentXml(String vid) {
        if (vid.isEmpty()) return emptyXml();
        String baseJson = httpGet("https://dm.video.qq.com/barrage/base/" + encode(vid));
        if (baseJson.isEmpty()) return emptyXml();
        try {
            JSONObject root = new JSONObject(baseJson);
            JSONObject segIndex = root.optJSONObject("segment_index");
            if (segIndex == null || segIndex.length() == 0) return emptyXml();
            List<Map.Entry<Long, String>> segments = new ArrayList<>();
            for (Iterator<String> it = segIndex.keys(); it.hasNext(); ) {
                String k = it.next();
                JSONObject seg = segIndex.optJSONObject(k);
                if (seg == null) continue;
                String name = safe(seg.optString("segment_name"));
                if (!name.isEmpty()) segments.add(Map.entry(parseLong(k, 0L), name));
            }
            segments.sort(Comparator.comparingLong(Map.Entry::getKey));
            int maxSegs = 90;
            List<String> selected = new ArrayList<>();
            if (segments.size() <= maxSegs) {
                for (var e : segments) selected.add(e.getValue());
            } else {
                double step = (double) segments.size() / maxSegs;
                for (int i = 0; i < maxSegs; i++) selected.add(segments.get((int) (i * step)).getValue());
            }
            List<Callable<List<BarrageItem>>> tasks = new ArrayList<>(selected.size());
            for (String segName : selected) {
                tasks.add(() -> parseTencentSegment(vid, segName));
            }
            List<BarrageItem> all = collectParallel(tasks, 5000);
            return buildXml(all);
        } catch (Exception e) {
            SpiderDebug.log("danmaku", "tencent err vid=%s msg=%s", vid, e.getMessage());
            return emptyXml();
        }
    }

    private List<BarrageItem> parseTencentSegment(String vid, String segName) {
        List<BarrageItem> list = new ArrayList<>();
        String body = httpGet("https://dm.video.qq.com/barrage/segment/" + encode(vid) + "/" + segName);
        if (body.isEmpty()) return list;
        try {
            JSONArray arr = new JSONObject(body).optJSONArray("barrage_list");
            if (arr == null) return list;
            int cap = Math.min(arr.length(), 80);
            int step = arr.length() > cap ? Math.max(1, arr.length() / cap) : 1;
            for (int i = 0; i < arr.length() && list.size() < cap; i += step) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj == null) continue;
                String text = safe(obj.optString("content"));
                if (text.isEmpty()) continue;
                long ms = parseLong(obj.optString("time_offset"), 0L);
                int color = parseTencentColor(obj.optString("content_style"));
                list.add(new BarrageItem(ms, 1, color, text));
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    private int parseTencentColor(String styleJson) {
        if (TextUtils.isEmpty(styleJson)) return 0xFFFFFF;
        try {
            JSONObject style = new JSONObject(styleJson);
            String hex = safe(style.optString("color"));
            if (hex.startsWith("#")) hex = hex.substring(1);
            if (hex.length() == 6) return Integer.parseInt(hex, 16) & 0xFFFFFF;
        } catch (Exception ignored) {
        }
        return 0xFFFFFF;
    }

    private String fetchMangoXml(String cid, String vid) {
        if (cid.isEmpty() || vid.isEmpty()) return emptyXml();
        String ctlUrl = "https://galaxy.bz.mgtv.com/getctlbarrage?version=8.1.39&abroad=0&uuid=&os=10.15.7&vst=3.0&mac=&platform=0&vid="
                + encode(vid) + "&cid=" + encode(cid);
        String ctlBody = httpGet(ctlUrl);
        if (ctlBody.isEmpty()) return emptyXml();
        try {
            JSONObject data = new JSONObject(ctlBody).optJSONObject("data");
            if (data == null) return emptyXml();
            String cdnVer = safe(data.optString("cdn_version"));
            String cdnList = safe(data.optString("cdn_list"));
            if (cdnVer.isEmpty() || cdnList.isEmpty()) return emptyXml();
            String host = cdnList.split(",")[0].trim();
            if (host.isEmpty()) return emptyXml();

            List<BarrageItem> all = new ArrayList<>();
            int maxMinutes = 120;
            int batchSize = 12;
            for (int start = 0; start < maxMinutes && all.size() < 5000; start += batchSize) {
                int end = Math.min(maxMinutes, start + batchSize);
                List<Callable<List<BarrageItem>>> tasks = new ArrayList<>(end - start);
                for (int minute = start; minute < end; minute++) {
                    final int m = minute;
                    tasks.add(() -> parseMangoMinute(host, cdnVer, m));
                }
                List<BarrageItem> batch = collectParallel(tasks, 5000 - all.size());
                if (batch.isEmpty() && start > 0) break;
                all.addAll(batch);
            }
            return buildXml(all);
        } catch (Exception e) {
            SpiderDebug.log("danmaku", "mango err cid=%s vid=%s msg=%s", cid, vid, e.getMessage());
            return emptyXml();
        }
    }

    private List<BarrageItem> parseMangoMinute(String host, String cdnVer, int minute) {
        List<BarrageItem> list = new ArrayList<>();
        String body = httpGet("https://" + host + "/" + cdnVer + "/" + minute + ".json");
        if (body.isEmpty()) return list;
        try {
            JSONObject data = new JSONObject(body).optJSONObject("data");
            JSONArray items = data == null ? null : data.optJSONArray("items");
            if (items == null) return list;
            int cap = Math.min(items.length(), 70);
            int step = items.length() > cap ? Math.max(1, items.length() / cap) : 1;
            for (int i = 0; i < items.length() && list.size() < cap; i += step) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                String text = safe(item.optString("content"));
                if (text.isEmpty()) continue;
                long ms = item.optLong("time", minute * 60_000L);
                int color = 0xFFFFFF;
                JSONObject v2 = item.optJSONObject("v2_color");
                if (v2 != null) {
                    JSONObject left = v2.optJSONObject("color_left");
                    if (left != null) {
                        int r = clampByte(left.optInt("r", 255));
                        int g = clampByte(left.optInt("g", 255));
                        int b = clampByte(left.optInt("b", 255));
                        color = (r << 16) | (g << 8) | b;
                    }
                }
                list.add(new BarrageItem(ms, 1, color, text));
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    private String fetchBilibiliXml(String cidParam, String bvid) {
        try {
            String cid = "";
            if (cidParam.startsWith("ep")) {
                String epId = cidParam.substring(2);
                String body = httpGet("https://api.bilibili.com/pgc/view/web/season?ep_id=" + encode(epId));
                JSONObject result = new JSONObject(body).optJSONObject("result");
                JSONArray eps = result == null ? null : result.optJSONArray("episodes");
                if (eps != null) {
                    for (int i = 0; i < eps.length(); i++) {
                        JSONObject ep = eps.optJSONObject(i);
                        if (ep != null && epId.equals(String.valueOf(ep.optLong("id")))) {
                            cid = String.valueOf(ep.optLong("cid"));
                            break;
                        }
                    }
                }
            } else if (!bvid.isEmpty()) {
                String body = httpGet("https://api.bilibili.com/x/web-interface/view?bvid=" + encode(bvid));
                JSONObject data = new JSONObject(body).optJSONObject("data");
                if (data != null && data.optLong("cid") > 0) cid = String.valueOf(data.optLong("cid"));
            } else if (!cidParam.isEmpty()) {
                cid = cidParam;
            }
            if (cid.isEmpty()) return emptyXml();
            byte[] bytes = httpGetBytes("https://comment.bilibili.com/" + encode(cid) + ".xml");
            if (bytes.length == 0) return emptyXml();
            String xml = maybeInflate(bytes);
            return xml.contains("<d p=") ? xml : emptyXml();
        } catch (Exception e) {
            SpiderDebug.log("danmaku", "bilibili err=%s", e.getMessage());
            return emptyXml();
        }
    }

    private static String maybeInflate(byte[] bytes) {
        String plain = new String(bytes, StandardCharsets.UTF_8);
        if (plain.trim().startsWith("<")) return plain;
        try (InflaterInputStream in = new InflaterInputStream(new java.io.ByteArrayInputStream(bytes), new Inflater(true));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toString(StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            return plain;
        }
    }

    private List<BarrageItem> collectParallel(List<Callable<List<BarrageItem>>> tasks, int cap) {
        List<BarrageItem> out = new ArrayList<>();
        if (tasks.isEmpty() || cap <= 0) return out;
        try {
            List<Future<List<BarrageItem>>> futures = FETCH_POOL.invokeAll(tasks, 9, TimeUnit.SECONDS);
            for (Future<List<BarrageItem>> f : futures) {
                if (!f.isDone() || f.isCancelled()) continue;
                try {
                    List<BarrageItem> chunk = f.get();
                    if (chunk != null) {
                        for (BarrageItem item : chunk) {
                            out.add(item);
                            if (out.size() >= cap) return out;
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return out;
    }

    private static String buildXml(List<BarrageItem> items) {
        if (items.isEmpty()) return emptyXml();
        items.sort(Comparator.comparingLong(a -> a.timeMs));
        StringBuilder sb = new StringBuilder(items.size() * 64 + 64);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><i>");
        for (BarrageItem item : items) {
            double sec = Math.max(0.0, item.timeMs / 1000.0);
            sb.append("<d p=\"")
                    .append(String.format(Locale.US, "%.2f", sec))
                    .append(',').append(item.mode)
                    .append(",25,")
                    .append(item.color)
                    .append(",0,0,0,0\">")
                    .append(escapeXml(item.text))
                    .append("</d>");
        }
        sb.append("</i>");
        return sb.toString();
    }

    private static String emptyXml() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><i></i>";
    }

    private static String escapeXml(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') continue;
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&apos;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static List<String> supportedSites(JSONObject playlinks) {
        List<String> sites = new ArrayList<>();
        for (String preferred : new String[]{"qq", "imgo", "bilibili"}) {
            if (playlinks.has(preferred)) sites.add(preferred);
        }
        return sites;
    }

    private static String cleanTitle(String raw) {
        String s = safe(raw);
        s = BRACKET_TAG.matcher(s).replaceAll(" ");
        s = s.replaceAll("\\s*(?:4K|2160P|1080P|720P|HD|BD|HDR|杜比|国语|粤语|中字|更新至.*|全\\d+集).*$", "");
        s = s.replaceAll("\\s+", " ").trim();
        return s.isEmpty() ? safe(raw) : s;
    }

    private static int scoreTitle(String query, String candidate) {
        String q = normalizeKey(query);
        String c = normalizeKey(candidate);
        if (q.isEmpty() || c.isEmpty()) return 0;
        if (q.equals(c)) return 100;
        if (c.startsWith(q) || q.startsWith(c)) return 70 - Math.min(30, Math.abs(c.length() - q.length()) * 4);
        if (c.contains(q) || q.contains(c)) return 45;
        return 0;
    }

    private static String normalizeKey(String s) {
        return safe(s).toLowerCase(Locale.ROOT).replaceAll("[\\s·•：:：\\-—_《》【】()（）!！?？,，.。]", "");
    }

    private static EpHint parseEpisodeHint(String episode) {
        String raw = safe(episode);
        int year = 0;
        String dateNorm = "";
        Matcher m8 = DATE_8.matcher(raw);
        if (m8.find()) {
            year = parseInt(m8.group(1), 0);
            dateNorm = m8.group(1) + "-" + m8.group(2) + "-" + m8.group(3);
        } else {
            Matcher m4 = DATE_4.matcher(raw);
            if (m4.find()) dateNorm = m4.group(1) + "-" + m4.group(2);
        }
        int num = -1;
        if (dateNorm.isEmpty()) {
            Matcher mn = EP_NUM.matcher(raw);
            if (mn.find()) num = parseInt(mn.group(1), -1);
        }
        List<String> tags = new ArrayList<>();
        for (String tag : new String[]{"加更", "抢鲜", "纯享", "先导", "衍生", "超前", "上", "下", "中"}) {
            if (raw.contains(tag)) tags.add(tag);
        }
        return new EpHint(raw, year, dateNorm, num, tags);
    }

    private static int scoreVarietyEpisode(EpHint hint, String period, String pubdate, String epName, String epNum) {
        int score = 10;
        String combined = (period + " " + pubdate + " " + epName).toLowerCase(Locale.ROOT);
        if (!hint.dateNorm.isEmpty()) {
            if (combined.contains(hint.dateNorm)) score += 100;
            else if (hint.dateNorm.length() == 10 && combined.contains(hint.dateNorm.substring(5))) score += 70;
            else {
                int diff = dateDistanceDays(hint.dateNorm, !pubdate.isEmpty() ? pubdate : period);
                if (diff == 1) score += 60;
                else if (diff == 2) score += 35;
            }
        } else if (hint.number > 0 && parseInt(epNum, -1) == hint.number) {
            score += 80;
        }
        for (String tag : hint.tags) {
            if (epName.contains(tag) || period.contains(tag)) score += 25;
        }
        if (hint.tags.isEmpty() && !epName.contains("加更") && !epName.contains("抢鲜") && !epName.contains("先导")) {
            score += 10;
        }
        return score;
    }

    private static int dateDistanceDays(String target, String candidate) {
        Matcher m1 = DATE_8.matcher(target);
        Matcher m2 = DATE_8.matcher(candidate);
        if (!m1.find() || !m2.find()) return 999;
        int y1 = parseInt(m1.group(1), 0), mo1 = parseInt(m1.group(2), 0), d1 = parseInt(m1.group(3), 0);
        int y2 = parseInt(m2.group(1), 0), mo2 = parseInt(m2.group(2), 0), d2 = parseInt(m2.group(3), 0);
        if (y1 != y2) return 999;
        return Math.abs((mo1 * 31 + d1) - (mo2 * 31 + d2));
    }

    private static String httpGet(String url) {
        byte[] bytes = httpGetBytes(url);
        return bytes.length == 0 ? "" : new String(bytes, StandardCharsets.UTF_8);
    }

    private static byte[] httpGetBytes(String url) {
        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Accept-Encoding", "identity")
                .build();
        try (okhttp3.Response res = CLIENT.newCall(req).execute()) {
            if (!res.isSuccessful() || res.body() == null) return new byte[0];
            try (InputStream in = res.body().byteStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                int total = 0;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    total += n;
                    if (total > 4 * 1024 * 1024) break;
                }
                return out.toByteArray();
            }
        } catch (IOException ignored) {
            return new byte[0];
        }
    }

    private static String encode(String s) {
        return URLEncoder.encode(safe(s), StandardCharsets.UTF_8);
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private static int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(safe(s));
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private static long parseLong(String s, long fallback) {
        try {
            return Long.parseLong(safe(s));
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private static int clampByte(int v) {
        return Math.max(0, Math.min(255, v));
    }

    private record EpHint(String raw, int year, String dateNorm, int number, List<String> tags) {}
    private record Candidate(String label, String source, String xmlUrl, int score) {}
    private record BarrageItem(long timeMs, int mode, int color, String text) {}
}
