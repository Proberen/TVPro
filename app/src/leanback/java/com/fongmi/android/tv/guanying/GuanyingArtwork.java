package com.fongmi.android.tv.guanying;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.util.LruCache;
import android.webkit.WebResourceResponse;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestManager;
import com.bumptech.glide.load.model.GlideUrl;
import com.bumptech.glide.load.model.LazyHeaders;
import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy;
import com.bumptech.glide.request.FutureTarget;
import com.fongmi.android.tv.bean.Site;
import com.github.catvod.crawler.SpiderDebug;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.HttpUrl;

final class GuanyingArtwork {
    static final String PREFIX = "/guanying-art/";
    private static final String ORIGIN = "https://appassets.androidplatform.net";
    static final Pattern HEADER = Pattern.compile("(?i)@(Headers|Referer|User-Agent|Cookie)=");
    private final LruCache<String, GlideUrl> posters = new LruCache<>(1024);
    private final LruCache<String, Long> failures = new LruCache<>(256);
    private static final LruCache<String, byte[]> encoded = new LruCache<String, byte[]>(8 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, byte[] value) {
            return Math.max(1, value.length);
        }
    };
    private final Semaphore loads = new Semaphore(8);

    static void clearCache() {
        encoded.evictAll();
    }

    static void putEncoded(String tier, String token, byte[] bytes) {
        encoded.put(tier + ":" + token, bytes);
    }

    void attach(JSONObject card, Site site) throws JSONException {
        String raw = card.optString("poster");
        if (raw.isEmpty() || raw.length() > 16384) return;
        Matcher match = HEADER.matcher(raw);
        int end = match.find() ? match.start() : raw.length();
        String address = raw.substring(0, end);
        HttpUrl url = HttpUrl.parse(address.startsWith("//") ? "https:" + address : address);
        if (url == null) return;
        if (!url.isHttps() && url.host().endsWith(".hdslb.com")) url = url.newBuilder().scheme("https").build();
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (url.host().endsWith(".doubanio.com")) headers.put("Referer", "https://movie.douban.com/");
        if (site != null) {
            HttpUrl api = HttpUrl.parse(site.getApi());
            for (Map.Entry<String, String> h : site.getHeader().entrySet()) {
                // Site identity headers belong to its API host. Public referrer/UA can also describe a CDN.
                if (h.getKey().equalsIgnoreCase("Referer") || h.getKey().equalsIgnoreCase("User-Agent")
                        || (api != null && api.host().equals(url.host()))) add(headers, h.getKey(), h.getValue());
            }
        }
        match.reset();
        if (match.find()) {
            while (true) {
                String key = match.group(1);
                int start = match.end();
                boolean another = match.find();
                String value = raw.substring(start, another ? match.start() : raw.length());
                if ("Headers".equalsIgnoreCase(key)) {
                    try {
                        JSONObject json = new JSONObject(value);
                        json.keys().forEachRemaining(k -> add(headers, k, json.optString(k)));
                    } catch (JSONException ignored) { }
                } else add(headers, key, value);
                if (!another) break;
            }
        }
        String token = UUID.nameUUIDFromBytes((url + "\n" + new JSONObject(headers)).getBytes(StandardCharsets.UTF_8)).toString();
        LazyHeaders.Builder builder = new LazyHeaders.Builder();
        headers.forEach(builder::setHeader);
        posters.put(token, new GlideUrl(url.toString(), builder.build()));
        card.put("artworkFallback", ORIGIN + PREFIX + "poster/" + token)
                .put("artworkThumb", ORIGIN + PREFIX + "thumb/" + token)
                .put("artworkHero", ORIGIN + PREFIX + "hero/" + token);
    }

    void restore(JSONObject card) throws JSONException {
        String value = card.optString("artworkFallback");
        if (!value.isEmpty() && posters.get(value.substring(value.lastIndexOf('/') + 1)) != null) return;
        GuanyingCatalog.Session session = GuanyingCatalog.currentResident();
        Site known = null;
        if (session != null && session.provider.id().equals(card.optString("source")))
            for (Site site : session.sites) if (site.getKey().equals(card.optString("site"))) { known = site; break; }
        attach(card, known);
    }

    private static void add(Map<String, String> headers, String key, String value) {
        if (key == null || value == null || value.isEmpty() || value.length() > 4096 || !key.matches("[A-Za-z0-9-]+")) return;
        if (!(key.equalsIgnoreCase("Referer") || key.equalsIgnoreCase("User-Agent") || key.equalsIgnoreCase("Cookie")
                || key.equalsIgnoreCase("Origin") || key.equalsIgnoreCase("Authorization") || key.equalsIgnoreCase("Accept"))) return;
        for (int i = 0; i < value.length(); i++) if (value.charAt(i) < 32 || value.charAt(i) >= 127) return;
        headers.put(key, value);
    }

    WebResourceResponse load(Context context, String path) {
        String[] parts = path.substring(PREFIX.length()).split("/", -1);
        if (parts.length != 2) return empty();
        String tier = parts[0], token = parts[1];
        int width, height;
        switch (tier) {
            case "hero" -> { width = 1280; height = 720; }
            case "thumb" -> { width = 240; height = 360; }
            case "poster" -> { width = 320; height = 480; }
            default -> { return empty(); }
        }
        String cacheKey = tier + ":" + token;
        byte[] cached = encoded.get(cacheKey);
        if (cached != null) return okResponse(cached);
        GlideUrl source = posters.get(token);
        Long retry = failures.get(token);
        if (source == null || (retry != null && SystemClock.elapsedRealtime() < retry)) return empty();
        boolean acquired = false;
        RequestManager manager = Glide.with(context.getApplicationContext());
        FutureTarget<Bitmap> target = null;
        try {
            acquired = loads.tryAcquire(3, TimeUnit.SECONDS);
            if (!acquired) return empty();
            cached = encoded.get(cacheKey);
            if (cached != null) return okResponse(cached);
            target = manager.asBitmap().load(source).downsample(DownsampleStrategy.CENTER_INSIDE).submit(width, height);
            Bitmap image = target.get(4, TimeUnit.SECONDS);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (image.compress(Bitmap.CompressFormat.JPEG, 82, bytes)) {
                byte[] jpegBytes = bytes.toByteArray();
                encoded.put(cacheKey, jpegBytes);
                return okResponse(jpegBytes);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            failures.put(token, SystemClock.elapsedRealtime() + 30_000);
            HttpUrl url = HttpUrl.parse(source.toStringUrl());
            SpiderDebug.log("tvpro-artwork", "host=%s tier=%s error=%s", url == null ? "" : url.host(), tier, e.getClass().getSimpleName());
        } finally {
            if (target != null) manager.clear(target);
            if (acquired) loads.release();
        }
        return empty();
    }

    private static WebResourceResponse okResponse(byte[] jpegBytes) {
        return new WebResourceResponse("image/jpeg", null, 200, "OK",
                Map.of("Cache-Control", "public, max-age=86400, immutable"),
                new ByteArrayInputStream(jpegBytes));
    }

    private static WebResourceResponse empty() {
        return new WebResourceResponse("image/jpeg", null, 504, "Gateway Timeout",
                Map.of("Cache-Control", "no-store"),
                new ByteArrayInputStream(new byte[0]));
    }
}
