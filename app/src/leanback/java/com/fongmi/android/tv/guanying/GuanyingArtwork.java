package com.fongmi.android.tv.guanying;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.util.LruCache;
import android.webkit.WebResourceResponse;

import com.bumptech.glide.load.model.GlideUrl;
import com.bumptech.glide.load.model.LazyHeaders;
import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.utils.Task;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

final class GuanyingArtwork {
    static final String PREFIX = "/guanying-art/";
    private static final String ORIGIN = "https://appassets.androidplatform.net";
    static final Pattern HEADER = Pattern.compile("(?i)@(Headers|Referer|User-Agent|Cookie)=");
    private static final int MAX_DOWNLOAD_BYTES = 6 * 1024 * 1024;
    private static final int PASSTHROUGH_MAX_BYTES = 180 * 1024;
    private static final long DISK_MAX_BYTES = 64L * 1024 * 1024;
    private static final int DISK_MAX_FILES = 1200;

    private static final class CachedAsset {
        final byte[] bytes;
        final String mime;

        CachedAsset(byte[] bytes, String mime) {
            this.bytes = bytes;
            this.mime = mime;
        }
    }

    private static final class HostBreaker {
        int consecutiveFailures;
        long openUntilMs;
    }

    private final LruCache<String, GlideUrl> posters = new LruCache<>(4096);
    private final LruCache<String, Long> failures = new LruCache<>(512);
    private final ConcurrentHashMap<String, HostBreaker> hostBreakers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<CachedAsset>> inFlight = new ConcurrentHashMap<>();
    private static final LruCache<String, CachedAsset> encoded = new LruCache<String, CachedAsset>(16 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, CachedAsset value) {
            return Math.max(1, value.bytes.length);
        }
    };
    private static final AtomicInteger diskWritesSincePrune = new AtomicInteger();
    // Keep decode/encode parallelism <= 3 so 4-core TV CPUs always stay responsive at 60fps.
    private final Semaphore decodeSlots = new Semaphore(3);

    private static File diskDir(Context context) {
        return new File(context.getApplicationContext().getCacheDir(), "tvpro-art-v2");
    }

    static void clearCache() {
        encoded.evictAll();
        try {
            Context app = App.get();
            if (app != null) {
                File dir = diskDir(app);
                File[] files = dir.listFiles();
                if (files != null) for (File f : files) f.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    static void putEncoded(String tier, String token, byte[] bytes) {
        if (bytes == null || bytes.length == 0) return;
        encoded.put(tier + ":" + token, new CachedAsset(bytes, detectMime(bytes)));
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
        StringBuilder sig = new StringBuilder(url.toString().length() + headers.size() * 32);
        sig.append(url).append('\n');
        for (Map.Entry<String, String> e : headers.entrySet()) {
            sig.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        String token = UUID.nameUUIDFromBytes(sig.toString().getBytes(StandardCharsets.UTF_8)).toString();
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
            case "thumb" -> { width = 426; height = 240; }
            case "poster" -> { width = 320; height = 480; }
            default -> { return empty(); }
        }
        String cacheKey = tier + ":" + token;
        CachedAsset mem = encoded.get(cacheKey);
        if (mem != null) return okResponse(mem);

        File dir = diskDir(context);
        CachedAsset disk = readDisk(dir, cacheKey);
        if (disk != null) {
            encoded.put(cacheKey, disk);
            return okResponse(disk);
        }

        GlideUrl source = posters.get(token);
        Long retry = failures.get(token);
        if (source == null || (retry != null && SystemClock.elapsedRealtime() < retry)) return empty();

        HttpUrl parsedUrl = HttpUrl.parse(source.toStringUrl());
        String host = parsedUrl == null ? "" : parsedUrl.host();
        if (!host.isEmpty() && isHostOpen(host)) return empty();

        // Single-flight deduplication so duplicate Hero/Card requests never do double work!
        CompletableFuture<CachedAsset> created = new CompletableFuture<>();
        CompletableFuture<CachedAsset> existing = inFlight.putIfAbsent(cacheKey, created);
        if (existing != null) {
            try {
                CachedAsset joined = existing.get(4200, TimeUnit.MILLISECONDS);
                return joined != null ? okResponse(joined) : empty();
            } catch (Exception ignored) {
                return empty();
            }
        }

        try {
            CachedAsset asset = fetchAndProcess(dir, cacheKey, source, host, width, height);
            if (asset != null) {
                encoded.put(cacheKey, asset);
                recordHostSuccess(host);
                created.complete(asset);
                return okResponse(asset);
            }
            failures.put(token, SystemClock.elapsedRealtime() + 25_000L);
            recordHostFailure(host);
            created.complete(null);
        } catch (Exception e) {
            failures.put(token, SystemClock.elapsedRealtime() + 25_000L);
            recordHostFailure(host);
            SpiderDebug.log("tvpro-artwork", "host=%s tier=%s error=%s", host, tier, e.getClass().getSimpleName());
            created.complete(null);
        } finally {
            inFlight.remove(cacheKey, created);
        }
        return empty();
    }

    private CachedAsset fetchAndProcess(File dir, String cacheKey, GlideUrl source, String host, int targetW, int targetH) throws IOException {
        Request.Builder req = new Request.Builder().url(source.toStringUrl());
        for (Map.Entry<String, String> h : source.getHeaders().entrySet()) {
            req.header(h.getKey(), h.getValue());
        }
        byte[] raw;
        try (Response resp = OkHttp.artwork().newCall(req.build()).execute()) {
            if (!resp.isSuccessful()) return null;
            ResponseBody body = resp.body();
            if (body == null) return null;
            raw = readBounded(body.byteStream(), MAX_DOWNLOAD_BYTES);
            if (raw == null || raw.length < 16) return null;
        }

        // Fast pass-through check: inspect image dimensions without decoding full pixels!
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        String rawMime = detectMime(raw);
        boolean webSafe = "image/jpeg".equals(rawMime) || "image/webp".equals(rawMime) || "image/png".equals(rawMime);
        if (webSafe && raw.length <= PASSTHROUGH_MAX_BYTES
                && bounds.outWidth <= (int) (targetW * 1.35f)
                && bounds.outHeight <= (int) (targetH * 1.35f)) {
            CachedAsset pass = new CachedAsset(raw, rawMime);
            writeDiskAsync(dir, cacheKey, raw);
            return pass;
        }

        // Downsample and encode to compact WebP/JPEG under bounded CPU concurrency.
        boolean acquired = false;
        try {
            acquired = decodeSlots.tryAcquire(1500, TimeUnit.MILLISECONDS);
            if (!acquired) return webSafe && raw.length <= 512 * 1024 ? new CachedAsset(raw, rawMime) : null;
            BitmapFactory.Options decodeOpts = new BitmapFactory.Options();
            decodeOpts.inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, targetW, targetH);
            decodeOpts.inPreferredConfig = "image/png".equals(rawMime) ? Bitmap.Config.ARGB_8888 : Bitmap.Config.RGB_565;
            Bitmap decoded = BitmapFactory.decodeByteArray(raw, 0, raw.length, decodeOpts);
            if (decoded == null) return null;
            Bitmap scaled = decoded;
            try {
                float scale = Math.min((float) targetW / decoded.getWidth(), (float) targetH / decoded.getHeight());
                if (scale < 0.85f) {
                    int dstW = Math.max(1, Math.round(decoded.getWidth() * scale));
                    int dstH = Math.max(1, Math.round(decoded.getHeight() * scale));
                    scaled = Bitmap.createScaledBitmap(decoded, dstW, dstH, true);
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream(32 * 1024);
                Bitmap.CompressFormat fmt = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                        ? Bitmap.CompressFormat.WEBP_LOSSY
                        : Bitmap.CompressFormat.WEBP;
                String outMime = "image/webp";
                if (!scaled.compress(fmt, 80, out)) {
                    out.reset();
                    if (!scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)) return null;
                    outMime = "image/jpeg";
                }
                byte[] encodedBytes = out.toByteArray();
                writeDiskAsync(dir, cacheKey, encodedBytes);
                return new CachedAsset(encodedBytes, outMime);
            } finally {
                if (scaled != decoded) scaled.recycle();
                decoded.recycle();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (acquired) decodeSlots.release();
        }
    }

    private static int computeSampleSize(int srcW, int srcH, int reqW, int reqH) {
        int sample = 1;
        while ((srcW / (sample * 2)) >= reqW && (srcH / (sample * 2)) >= reqH) {
            sample *= 2;
        }
        return sample;
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(32 * 1024);
        byte[] buf = new byte[16 * 1024];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) return null;
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String diskName(String cacheKey) {
        return cacheKey.replace(':', '_');
    }

    private static CachedAsset readDisk(File dir, String cacheKey) {
        File file = new File(dir, diskName(cacheKey));
        if (!file.isFile() || file.length() <= 16 || file.length() > MAX_DOWNLOAD_BYTES) return null;
        try {
            byte[] bytes = new AtomicFile(file).readFully();
            if (bytes.length < 16) return null;
            file.setLastModified(System.currentTimeMillis());
            return new CachedAsset(bytes, detectMime(bytes));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeDiskAsync(File dir, String cacheKey, byte[] bytes) {
        if (bytes == null || bytes.length < 16 || bytes.length > 2 * 1024 * 1024) return;
        Task.execute(() -> {
            try {
                if (!dir.isDirectory() && !dir.mkdirs()) return;
                AtomicFile af = new AtomicFile(new File(dir, diskName(cacheKey)));
                FileOutputStream fos = af.startWrite();
                try {
                    fos.write(bytes);
                    af.finishWrite(fos);
                } catch (IOException e) {
                    af.failWrite(fos);
                    return;
                }
                if (diskWritesSincePrune.incrementAndGet() % 40 == 0) pruneDisk(dir);
            } catch (Throwable ignored) {
            }
        });
    }

    private static void pruneDisk(File dir) {
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) return;
        long total = 0;
        for (File f : files) total += f.length();
        if (files.length <= DISK_MAX_FILES && total <= DISK_MAX_BYTES) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        int remaining = files.length;
        for (File f : files) {
            if (remaining <= DISK_MAX_FILES * 3 / 4 && total <= DISK_MAX_BYTES * 3 / 4) break;
            long len = f.length();
            if (f.delete()) {
                total -= len;
                remaining--;
            }
        }
    }

    private boolean isHostOpen(String host) {
        HostBreaker b = hostBreakers.get(host);
        if (b == null) return false;
        synchronized (b) {
            return SystemClock.elapsedRealtime() < b.openUntilMs;
        }
    }

    private void recordHostSuccess(String host) {
        if (host.isEmpty()) return;
        HostBreaker b = hostBreakers.get(host);
        if (b != null) {
            synchronized (b) {
                b.consecutiveFailures = 0;
                b.openUntilMs = 0L;
            }
        }
    }

    private void recordHostFailure(String host) {
        if (host.isEmpty()) return;
        HostBreaker b = hostBreakers.computeIfAbsent(host, k -> new HostBreaker());
        synchronized (b) {
            b.consecutiveFailures++;
            if (b.consecutiveFailures >= 3) {
                b.openUntilMs = SystemClock.elapsedRealtime() + 30_000L;
                b.consecutiveFailures = 0;
            }
        }
    }

    private static String detectMime(byte[] bytes) {
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "image/webp";
        }
        if (bytes.length >= 4 && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
            return "image/png";
        }
        return "image/jpeg";
    }

    private static WebResourceResponse okResponse(CachedAsset asset) {
        return new WebResourceResponse(asset.mime, null, 200, "OK",
                Map.of("Cache-Control", "public, max-age=86400, immutable"),
                new ByteArrayInputStream(asset.bytes));
    }

    private static WebResourceResponse empty() {
        return new WebResourceResponse("image/jpeg", null, 504, "Gateway Timeout",
                Map.of("Cache-Control", "no-store"),
                new ByteArrayInputStream(new byte[0]));
    }
}
