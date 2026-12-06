package com.fongmi.android.tv.nas;

import android.text.TextUtils;

import com.fongmi.android.tv.nas.UgreenNasStore.NasConfig;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okio.BufferedSink;

/**
 * Direct-to-NAS HLS (.m3u8 -> .ts + AES-128) streaming downloader.
 *
 * - Supports master playlists (auto-selects highest BANDWIDTH variant).
 * - Supports #EXT-X-KEY METHOD=AES-128 on-the-fly decryption (explicit IV or RFC 8216 sequence IV).
 * - Supports #EXT-X-BYTERANGE and #EXT-X-MAP (fMP4 init segment).
 * - Streams directly into UGREEN NAS over SMB (single .ts file) or WebDAV (chunked .ts file, with
 *   automatic HTTP 411/501 fallback to per-segment .hls/ folder + index.m3u8).
 * - Strictly ZERO bytes written to local Android TV storage!
 */
public final class HlsStreamDownloader {

    private static final int MAX_SEGMENT_RETRY = 3;
    private static final int MAX_RAM_SEGMENT_BYTES = 32 * 1024 * 1024;
    private static final Pattern BANDWIDTH_RE = Pattern.compile("BANDWIDTH=(\\d+)");
    private static final Pattern ATTR_URI_RE = Pattern.compile("URI=\"([^\"]+)\"");
    private static final Pattern ATTR_METHOD_RE = Pattern.compile("METHOD=([^,\\s]+)");
    private static final Pattern ATTR_IV_RE = Pattern.compile("IV=(?:0x|0X)?([0-9a-fA-F]+)");
    private static final Pattern ATTR_BYTERANGE_RE = Pattern.compile("BYTERANGE=\"?(\\d+)(?:@(\\d+))?\"?");

    private HlsStreamDownloader() {
    }

    public interface HlsProgressCallback {
        void onPlan(int totalSegments);
        void onProgress(int segmentsDone, long deltaBytes);
    }

    public static final class HlsResult {
        public final String finalRelPath;
        public final long totalBytes;

        public HlsResult(String finalRelPath, long totalBytes) {
            this.finalRelPath = finalRelPath;
            this.totalBytes = totalBytes;
        }
    }

    private static final class KeySpec {
        final String method;
        final String uri;
        final byte[] explicitIv;

        KeySpec(String method, String uri, byte[] explicitIv) {
            this.method = method;
            this.uri = uri;
            this.explicitIv = explicitIv;
        }
    }

    private static final class Segment {
        final String url;
        final long sequence;
        final double duration;
        final KeySpec key;
        final String byteRangeHeader;

        Segment(String url, long sequence, double duration, KeySpec key, String byteRangeHeader) {
            this.url = url;
            this.sequence = sequence;
            this.duration = duration;
            this.key = key;
            this.byteRangeHeader = byteRangeHeader;
        }
    }

    private static final class MediaPlaylist {
        final List<Segment> segments;
        final String mapInitUrl;
        final String mapByteRangeHeader;
        final double targetDuration;

        MediaPlaylist(List<Segment> segments, String mapInitUrl, String mapByteRangeHeader, double targetDuration) {
            this.segments = segments;
            this.mapInitUrl = mapInitUrl;
            this.mapByteRangeHeader = mapByteRangeHeader;
            this.targetDuration = targetDuration;
        }
    }

    /**
     * Download an HLS stream directly to the UGREEN NAS without creating any local files.
     *
     * @param baseRelPathNoExt Target path without extension, e.g. "TVPro缓存/庆余年/第01集"
     */
    public static HlsResult downloadToNas(OkHttpClient upstreamClient, NasConfig nasConfig,
                                          String playlistUrl, Map<String, String> headers,
                                          String baseRelPathNoExt,
                                          HlsProgressCallback progress,
                                          UgreenNasWriter.AbortCheck abortCheck) throws IOException {
        MediaPlaylist playlist = fetchAndParsePlaylist(upstreamClient, playlistUrl, headers, 0, abortCheck);
        if (playlist.segments.isEmpty()) {
            throw new IOException("M3U8 播放列表为空，无法缓存");
        }
        if (progress != null) progress.onPlan(playlist.segments.size());

        Map<String, byte[]> keyCache = new HashMap<>();
        boolean hasFmp4Map = !TextUtils.isEmpty(playlist.mapInitUrl);

        // fMP4 HLS (#EXT-X-MAP) stores cleanly as .hls/ folder (init.mp4 + seg_XXXXX.m4s + index.m3u8) for native playback.
        if (hasFmp4Map) {
            return downloadAsHlsFolder(upstreamClient, nasConfig, playlist, headers, keyCache, baseRelPathNoExt, progress, abortCheck);
        }

        String tsRelPath = baseRelPathNoExt + ".ts";

        // SMB: always stream decrypted TS segments directly into a single <ep>.ts file!
        if (nasConfig.isSmb()) {
            return downloadToSmbSingleTs(upstreamClient, nasConfig, playlist, headers, keyCache, tsRelPath, progress, abortCheck);
        }

        // WebDAV: try chunked streaming PUT into a single <ep>.ts file first (compatible with UGREEN Cinema!).
        // If the WebDAV server returns HTTP 411/501 (chunked PUT rejected), seamlessly fall back to per-segment .hls/ folder!
        try {
            return downloadToWebDavSingleTs(upstreamClient, nasConfig, playlist, headers, keyCache, tsRelPath, progress, abortCheck);
        } catch (UgreenNasWriter.ChunkedPutUnsupportedException unsupported) {
            return downloadAsHlsFolder(upstreamClient, nasConfig, playlist, headers, keyCache, baseRelPathNoExt, progress, abortCheck);
        }
    }

    private static HlsResult downloadToSmbSingleTs(OkHttpClient client, NasConfig nasConfig,
                                                   MediaPlaylist playlist, Map<String, String> headers,
                                                   Map<String, byte[]> keyCache, String tsRelPath,
                                                   HlsProgressCallback progress,
                                                   UgreenNasWriter.AbortCheck abortCheck) throws IOException {
        long[] totalBytes = {0L};
        byte[] buf = new byte[UgreenNasWriter.BUFFER_SIZE];
        boolean completed = false;
        try (UgreenNasWriter.SmbWriteSession session = UgreenNasWriter.openSmbWriteSession(nasConfig, tsRelPath, false)) {
            int done = 0;
            for (Segment seg : playlist.segments) {
                if (abortCheck != null) abortCheck.check();
                byte[] keyBytes = resolveKeyBytes(client, seg.key, headers, keyCache, abortCheck);
                streamSegmentWithRetry(client, seg, headers, keyBytes, abortCheck, in -> {
                    boolean wrote = false;
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (abortCheck != null) abortCheck.check();
                        if (n > 0) {
                            session.write(buf, 0, n);
                            wrote = true;
                            totalBytes[0] += n;
                            if (progress != null) progress.onProgress(-1, n);
                        }
                    }
                    return wrote;
                });
                done++;
                if (progress != null) progress.onProgress(done, 0);
            }
            session.commit();
            completed = true;
            return new HlsResult(tsRelPath, totalBytes[0]);
        } finally {
            if (!completed) {
                UgreenNasWriter.deleteQuietly(nasConfig, tsRelPath + ".part");
            }
        }
    }

    private static HlsResult downloadToWebDavSingleTs(OkHttpClient client, NasConfig nasConfig,
                                                      MediaPlaylist playlist, Map<String, String> headers,
                                                      Map<String, byte[]> keyCache, String tsRelPath,
                                                      HlsProgressCallback progress,
                                                      UgreenNasWriter.AbortCheck abortCheck) throws IOException {
        long[] totalBytes = {0L};
        UgreenNasWriter.webDavPutStreamAtomic(nasConfig, tsRelPath, -1L, "video/mp2t", sink -> {
            byte[] buf = new byte[UgreenNasWriter.BUFFER_SIZE];
            int done = 0;
            for (Segment seg : playlist.segments) {
                if (abortCheck != null) abortCheck.check();
                byte[] keyBytes = resolveKeyBytes(client, seg.key, headers, keyCache, abortCheck);
                streamSegmentWithRetry(client, seg, headers, keyBytes, abortCheck, in -> {
                    boolean wrote = false;
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (abortCheck != null) abortCheck.check();
                        if (n > 0) {
                            sink.write(buf, 0, n);
                            wrote = true;
                            totalBytes[0] += n;
                            if (progress != null) progress.onProgress(-1, n);
                        }
                    }
                    return wrote;
                });
                done++;
                if (progress != null) progress.onProgress(done, 0);
            }
        });
        return new HlsResult(tsRelPath, totalBytes[0]);
    }

    /**
     * Per-segment known-Content-Length upload directly into <baseRelPathNoExt>.hls/ on NAS.
     * Used for fMP4 HLS or WebDAV servers that reject Transfer-Encoding: chunked (HTTP 411).
     * Never writes to local storage — buffers only 1 segment at a time in RAM and uploads straight to NAS!
     */
    private static HlsResult downloadAsHlsFolder(OkHttpClient client, NasConfig nasConfig,
                                                 MediaPlaylist playlist, Map<String, String> headers,
                                                 Map<String, byte[]> keyCache, String baseRelPathNoExt,
                                                 HlsProgressCallback progress,
                                                 UgreenNasWriter.AbortCheck abortCheck) throws IOException {
        String hlsDir = baseRelPathNoExt + ".hls";
        UgreenNasWriter.ensureDirs(nasConfig, hlsDir);
        boolean hasMap = !TextUtils.isEmpty(playlist.mapInitUrl);
        String segExt = hasMap ? ".m4s" : ".ts";
        String segMime = hasMap ? "video/iso.segment" : "video/mp2t";

        long totalBytes = 0L;
        StringBuilder m3u8 = new StringBuilder();
        m3u8.append("#EXTM3U\n")
                .append("#EXT-X-VERSION:3\n")
                .append("#EXT-X-TARGETDURATION:").append((int) Math.max(1, Math.ceil(playlist.targetDuration))).append('\n')
                .append("#EXT-X-MEDIA-SEQUENCE:0\n")
                .append("#EXT-X-PLAYLIST-TYPE:VOD\n");

        if (hasMap) {
            if (abortCheck != null) abortCheck.check();
            byte[] initBytes = fetchBytesWithRetry(client, playlist.mapInitUrl, headers, playlist.mapByteRangeHeader, abortCheck);
            UgreenNasWriter.putBytes(nasConfig, hlsDir + "/init.mp4", initBytes, "video/mp4");
            totalBytes += initBytes.length;
            m3u8.append("#EXT-X-MAP:URI=\"init.mp4\"\n");
        }

        int done = 0;
        for (Segment seg : playlist.segments) {
            if (abortCheck != null) abortCheck.check();
            byte[] keyBytes = resolveKeyBytes(client, seg.key, headers, keyCache, abortCheck);
            String segFileName = String.format(Locale.US, "seg_%05d%s", done, segExt);
            String segRelPath = hlsDir + "/" + segFileName;

            // Resume-friendly: skip segments already uploaded to NAS on retry/resume!
            if (!UgreenNasWriter.exists(nasConfig, segRelPath)) {
                byte[][] holder = {null};
                streamSegmentWithRetry(client, seg, headers, keyBytes, abortCheck, in -> {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream(256 * 1024);
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (abortCheck != null) abortCheck.check();
                        if (bos.size() + n > MAX_RAM_SEGMENT_BYTES) {
                            throw new IOException("单个 HLS 分片超过 32MB，建议改用 SMB (445) 协议缓存");
                        }
                        bos.write(buf, 0, n);
                    }
                    holder[0] = bos.toByteArray();
                    return false;
                });
                byte[] segBytes = holder[0];
                UgreenNasWriter.putBytes(nasConfig, segRelPath, segBytes, segMime);
                totalBytes += segBytes.length;
                if (progress != null) progress.onProgress(-1, segBytes.length);
            }

            m3u8.append(String.format(Locale.US, "#EXTINF:%.3f,\n", seg.duration > 0 ? seg.duration : 4.0));
            m3u8.append(segFileName).append('\n');
            done++;
            if (progress != null) progress.onProgress(done, 0);
        }

        m3u8.append("#EXT-X-ENDLIST\n");
        String indexRelPath = hlsDir + "/index.m3u8";
        byte[] indexBytes = m3u8.toString().getBytes(StandardCharsets.UTF_8);
        UgreenNasWriter.putBytes(nasConfig, indexRelPath, indexBytes, "application/vnd.apple.mpegurl");
        totalBytes += indexBytes.length;
        return new HlsResult(indexRelPath, totalBytes);
    }

    @FunctionalInterface
    private interface SegmentConsumer {
        /** @return true if any bytes were already forwarded downstream (disables mid-segment retry). */
        boolean accept(InputStream decryptedStream) throws IOException;
    }

    private static void streamSegmentWithRetry(OkHttpClient client, Segment seg, Map<String, String> headers,
                                               byte[] keyBytes, UgreenNasWriter.AbortCheck abortCheck,
                                               SegmentConsumer consumer) throws IOException {
        IOException lastErr = null;
        for (int attempt = 1; attempt <= MAX_SEGMENT_RETRY; attempt++) {
            if (abortCheck != null) abortCheck.check();
            boolean forwarded = false;
            try {
                Request.Builder req = buildRequest(seg.url, headers);
                if (!TextUtils.isEmpty(seg.byteRangeHeader)) {
                    req.header("Range", seg.byteRangeHeader);
                }
                try (Response resp = client.newCall(req.build()).execute()) {
                    if (!resp.isSuccessful() || resp.body() == null) {
                        throw new IOException("分片下载失败（HTTP " + resp.code() + "）");
                    }
                    InputStream raw = resp.body().byteStream();
                    InputStream stream = wrapDecryption(raw, seg, keyBytes);
                    try {
                        forwarded = consumer.accept(stream);
                    } finally {
                        try {
                            stream.close();
                        } catch (Exception ignored) {
                        }
                    }
                    return;
                }
            } catch (UgreenNasWriter.TransferAbortedException | UgreenNasWriter.ChunkedPutUnsupportedException fatal) {
                throw fatal;
            } catch (IOException e) {
                lastErr = e;
                if (forwarded) throw e;
                if (attempt < MAX_SEGMENT_RETRY) {
                    try {
                        Thread.sleep(600L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new UgreenNasWriter.TransferAbortedException(false);
                    }
                }
            }
        }
        throw lastErr == null ? new IOException("HLS 分片下载失败") : lastErr;
    }

    private static InputStream wrapDecryption(InputStream raw, Segment seg, byte[] keyBytes) throws IOException {
        if (seg.key == null || keyBytes == null || !"AES-128".equalsIgnoreCase(seg.key.method)) {
            return raw;
        }
        try {
            byte[] iv = seg.key.explicitIv != null ? seg.key.explicitIv : sequenceToIv(seg.sequence);
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new IvParameterSpec(iv));
            return new CipherInputStream(raw, cipher);
        } catch (Exception e) {
            throw new IOException("AES-128 密流解密初始化失败：" + e.getMessage(), e);
        }
    }

    private static byte[] sequenceToIv(long sequence) {
        ByteBuffer buf = ByteBuffer.allocate(16);
        buf.putLong(0L);
        buf.putLong(sequence);
        return buf.array();
    }

    private static byte[] resolveKeyBytes(OkHttpClient client, KeySpec key, Map<String, String> headers,
                                          Map<String, byte[]> keyCache,
                                          UgreenNasWriter.AbortCheck abortCheck) throws IOException {
        if (key == null || "NONE".equalsIgnoreCase(key.method)) return null;
        if (!"AES-128".equalsIgnoreCase(key.method)) {
            throw new IOException("暂不支持加密方式 " + key.method + "（仅支持标准 AES-128 HLS）");
        }
        if (TextUtils.isEmpty(key.uri)) {
            throw new IOException("M3U8 缺少 AES-128 密钥地址");
        }
        byte[] cached = keyCache.get(key.uri);
        if (cached != null) return cached;
        byte[] fetched = fetchBytesWithRetry(client, key.uri, headers, null, abortCheck);
        if (fetched.length != 16) {
            throw new IOException("AES-128 密钥长度异常（" + fetched.length + " 字节）");
        }
        keyCache.put(key.uri, fetched);
        return fetched;
    }

    private static MediaPlaylist fetchAndParsePlaylist(OkHttpClient client, String url, Map<String, String> headers,
                                                       int depth, UgreenNasWriter.AbortCheck abortCheck) throws IOException {
        if (depth > 4) throw new IOException("M3U8 嵌套层级过多");
        if (abortCheck != null) abortCheck.check();
        Request req = buildRequest(url, headers).build();
        String finalUrl;
        String text;
        try (Response resp = client.newCall(req).execute()) {
            if (!resp.isSuccessful() || resp.body() == null) {
                throw new IOException("获取 M3U8 播放列表失败（HTTP " + resp.code() + "）");
            }
            finalUrl = resp.request().url().toString();
            byte[] raw = resp.body().bytes();
            text = new String(raw, StandardCharsets.UTF_8);
        }

        String[] lines = text.split("\\r?\\n");
        // 1. Check if this is a Master Playlist (#EXT-X-STREAM-INF)
        String bestVariantUrl = null;
        long bestBandwidth = -1L;
        boolean expectingVariantUri = false;
        long pendingBandwidth = 0L;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (trimmed.startsWith("#EXT-X-STREAM-INF:")) {
                expectingVariantUri = true;
                Matcher m = BANDWIDTH_RE.matcher(trimmed);
                pendingBandwidth = m.find() ? parseLongSafe(m.group(1), 0L) : 0L;
            } else if (expectingVariantUri && !trimmed.startsWith("#")) {
                expectingVariantUri = false;
                if (bestVariantUrl == null || pendingBandwidth > bestBandwidth) {
                    bestBandwidth = pendingBandwidth;
                    bestVariantUrl = resolveUri(finalUrl, trimmed);
                }
            }
        }
        if (bestVariantUrl != null) {
            return fetchAndParsePlaylist(client, bestVariantUrl, headers, depth + 1, abortCheck);
        }

        // 2. Parse Media Playlist
        List<Segment> segments = new ArrayList<>();
        long mediaSeq = 0L;
        double targetDuration = 6.0;
        double pendingDuration = 0.0;
        KeySpec currentKey = null;
        String mapInitUrl = null;
        String mapByteRangeHeader = null;
        String pendingByteRange = null;
        long lastByteRangeEnd = 0L;

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (trimmed.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                mediaSeq = parseLongSafe(trimmed.substring("#EXT-X-MEDIA-SEQUENCE:".length()).trim(), 0L);
            } else if (trimmed.startsWith("#EXT-X-TARGETDURATION:")) {
                targetDuration = parseDoubleSafe(trimmed.substring("#EXT-X-TARGETDURATION:".length()).trim(), 6.0);
            } else if (trimmed.startsWith("#EXT-X-KEY:")) {
                currentKey = parseKeyLine(finalUrl, trimmed);
            } else if (trimmed.startsWith("#EXT-X-MAP:")) {
                Matcher um = ATTR_URI_RE.matcher(trimmed);
                if (um.find()) {
                    mapInitUrl = resolveUri(finalUrl, um.group(1));
                }
                Matcher bm = ATTR_BYTERANGE_RE.matcher(trimmed);
                if (bm.find()) {
                    long len = parseLongSafe(bm.group(1), 0L);
                    long off = bm.group(2) != null ? parseLongSafe(bm.group(2), 0L) : 0L;
                    if (len > 0) mapByteRangeHeader = "bytes=" + off + "-" + (off + len - 1);
                }
            } else if (trimmed.startsWith("#EXT-X-BYTERANGE:")) {
                String spec = trimmed.substring("#EXT-X-BYTERANGE:".length()).trim();
                String[] parts = spec.split("@", 2);
                long len = parseLongSafe(parts[0], 0L);
                long off = parts.length > 1 ? parseLongSafe(parts[1], lastByteRangeEnd) : lastByteRangeEnd;
                if (len > 0) {
                    pendingByteRange = "bytes=" + off + "-" + (off + len - 1);
                    lastByteRangeEnd = off + len;
                }
            } else if (trimmed.startsWith("#EXTINF:")) {
                String val = trimmed.substring("#EXTINF:".length()).trim();
                int comma = val.indexOf(',');
                if (comma >= 0) val = val.substring(0, comma);
                pendingDuration = parseDoubleSafe(val, 4.0);
            } else if (!trimmed.startsWith("#")) {
                String segUrl = resolveUri(finalUrl, trimmed);
                segments.add(new Segment(segUrl, mediaSeq + segments.size(), pendingDuration, currentKey, pendingByteRange));
                pendingDuration = 0.0;
                pendingByteRange = null;
            }
        }
        return new MediaPlaylist(segments, mapInitUrl, mapByteRangeHeader, targetDuration);
    }

    private static KeySpec parseKeyLine(String baseUrl, String line) {
        Matcher mm = ATTR_METHOD_RE.matcher(line);
        String method = mm.find() ? mm.group(1).trim() : "NONE";
        if ("NONE".equalsIgnoreCase(method)) return new KeySpec("NONE", null, null);
        Matcher um = ATTR_URI_RE.matcher(line);
        String uri = um.find() ? resolveUri(baseUrl, um.group(1)) : null;
        Matcher im = ATTR_IV_RE.matcher(line);
        byte[] iv = im.find() ? parseHex16(im.group(1)) : null;
        return new KeySpec(method, uri, iv);
    }

    private static byte[] parseHex16(String hex) {
        String clean = hex.trim();
        if (clean.length() > 32) clean = clean.substring(clean.length() - 32);
        while (clean.length() < 32) clean = "0" + clean;
        byte[] out = new byte[16];
        for (int i = 0; i < 16; i++) {
            out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static byte[] fetchBytesWithRetry(OkHttpClient client, String url, Map<String, String> headers,
                                              String byteRange, UgreenNasWriter.AbortCheck abortCheck) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= MAX_SEGMENT_RETRY; attempt++) {
            if (abortCheck != null) abortCheck.check();
            try {
                Request.Builder req = buildRequest(url, headers);
                if (!TextUtils.isEmpty(byteRange)) req.header("Range", byteRange);
                try (Response resp = client.newCall(req.build()).execute()) {
                    if (!resp.isSuccessful() || resp.body() == null) {
                        throw new IOException("HTTP " + resp.code());
                    }
                    return resp.body().bytes();
                }
            } catch (IOException e) {
                last = e;
                if (attempt < MAX_SEGMENT_RETRY) {
                    try {
                        Thread.sleep(500L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new UgreenNasWriter.TransferAbortedException(false);
                    }
                }
            }
        }
        throw last == null ? new IOException("获取资源失败") : last;
    }

    private static Request.Builder buildRequest(String url, Map<String, String> headers) {
        Request.Builder b = new Request.Builder().url(url);
        boolean hasUa = false;
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                String k = e.getKey();
                String v = e.getValue();
                if (TextUtils.isEmpty(k) || v == null) continue;
                if ("user-agent".equalsIgnoreCase(k)) hasUa = true;
                if ("range".equalsIgnoreCase(k) || "host".equalsIgnoreCase(k) || "content-length".equalsIgnoreCase(k)) continue;
                b.header(k, v);
            }
        }
        if (!hasUa) {
            b.header("User-Agent", "Mozilla/5.0 (Linux; Android 14; TVPro) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36");
        }
        return b;
    }

    private static String resolveUri(String baseUrl, String ref) {
        if (TextUtils.isEmpty(ref)) return baseUrl;
        if (ref.startsWith("http://") || ref.startsWith("https://")) return ref;
        try {
            return URI.create(baseUrl).resolve(ref).toString();
        } catch (Exception ignored) {
            return ref;
        }
    }

    private static long parseLongSafe(String s, long def) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception ignored) {
            return def;
        }
    }

    private static double parseDoubleSafe(String s, double def) {
        try {
            return Double.parseDouble(s.trim());
        } catch (Exception ignored) {
            return def;
        }
    }
}
