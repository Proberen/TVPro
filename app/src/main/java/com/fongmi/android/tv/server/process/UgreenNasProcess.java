package com.fongmi.android.tv.server.process;

import static fi.iki.elonen.NanoHTTPD.MIME_PLAINTEXT;
import static fi.iki.elonen.NanoHTTPD.newChunkedResponse;
import static fi.iki.elonen.NanoHTTPD.newFixedLengthResponse;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.text.TextUtils;
import android.util.LruCache;

import com.fongmi.android.tv.nas.UgreenNasClient;
import com.fongmi.android.tv.nas.UgreenNasStore;
import com.fongmi.android.tv.nas.UgreenNasStore.NasConfig;
import com.fongmi.android.tv.server.Nano;
import com.fongmi.android.tv.server.impl.Process;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Response;
import fi.iki.elonen.NanoHTTPD.Response.Status;

/** Localhost streaming, artwork, and external subtitle proxy for UGREEN NAS (WebDAV + SMB2/SMB3). */
public final class UgreenNasProcess implements Process {

    private static final Pattern URI_ATTR_RE = Pattern.compile("URI=\"([^\"]+)\"");
    private static final int ART_MAX_RAW_BYTES = 10 * 1024 * 1024;
    private static final int ART_MAX_DIM = 640;

    private static final class CachedArt {
        final byte[] bytes;
        final String mime;
        CachedArt(byte[] bytes, String mime) {
            this.bytes = bytes;
            this.mime = mime;
        }
    }

    private static final LruCache<String, CachedArt> ART_CACHE = new LruCache<String, CachedArt>(12 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, CachedArt value) {
            return Math.max(1, value.bytes.length);
        }
    };

    @Override
    public boolean isRequest(IHTTPSession session, String url) {
        return url.startsWith("/nas/stream") || url.startsWith("/nas/art") || url.startsWith("/nas/sub");
    }

    @Override
    public Response doResponse(IHTTPSession session, String url, Map<String, String> files) {
        Map<String, String> params = session.getParms();
        String nasId = params.get("id");
        String relPath = params.get("path");
        if (TextUtils.isEmpty(nasId) || TextUtils.isEmpty(relPath)) {
            return Nano.error(Status.BAD_REQUEST, "Missing NAS parameters");
        }
        NasConfig config = UgreenNasStore.get(nasId);
        if (config == null) {
            return Nano.error(Status.NOT_FOUND, "UGREEN NAS config not found");
        }
        String mime = UgreenNasClient.mediaMime(relPath);
        boolean headOnly = session.getMethod() == NanoHTTPD.Method.HEAD;
        boolean cacheableArt = url.startsWith("/nas/art");
        String rangeHeader = cacheableArt ? null : session.getHeaders().get("range");
        try {
            if (!headOnly && url.startsWith("/nas/stream") && "m3u8".equals(UgreenNasClient.extensionOf(relPath))) {
                return serveRewrittenM3u8(config, relPath, mime);
            }
            if (!headOnly && cacheableArt) {
                return serveDownsampledArt(config, relPath, mime);
            }
            Response resp = config.isSmb()
                    ? serveSmb(config, relPath, mime, rangeHeader, headOnly)
                    : serveWebDav(config, relPath, mime, rangeHeader, headOnly);
            if (cacheableArt) {
                resp.addHeader("Cache-Control", "public, max-age=3600");
            }
            return resp;
        } catch (Exception e) {
            return Nano.error(Status.INTERNAL_ERROR, e.getMessage() == null ? "NAS stream error" : e.getMessage());
        }
    }

    /** Downsample multi-MB NAS posters/fanart to TV-safe resolution & cache in RAM so 2GB TVs never OOM. */
    private Response serveDownsampledArt(NasConfig config, String relPath, String fallbackMime) throws IOException {
        String key = config.id + "|" + UgreenNasClient.normalizeRelativePath(relPath);
        CachedArt cached = ART_CACHE.get(key);
        if (cached != null) {
            Response r = newFixedLengthResponse(Status.OK, cached.mime, new ByteArrayInputStream(cached.bytes), cached.bytes.length);
            r.addHeader("Cache-Control", "public, max-age=3600, immutable");
            return r;
        }
        byte[] raw = readSmallNasFile(config, relPath, ART_MAX_RAW_BYTES);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
        CachedArt result;
        if (bounds.outWidth > 0 && bounds.outHeight > 0
                && (bounds.outWidth > ART_MAX_DIM || bounds.outHeight > ART_MAX_DIM || raw.length > 220 * 1024)) {
            int sample = 1;
            while ((bounds.outWidth / (sample * 2)) >= ART_MAX_DIM || (bounds.outHeight / (sample * 2)) >= ART_MAX_DIM) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap decoded = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
            if (decoded != null) {
                Bitmap scaled = decoded;
                try {
                    float ratio = Math.min((float) ART_MAX_DIM / decoded.getWidth(), (float) ART_MAX_DIM / decoded.getHeight());
                    if (ratio < 0.85f) {
                        scaled = Bitmap.createScaledBitmap(decoded, Math.max(1, Math.round(decoded.getWidth() * ratio)),
                                Math.max(1, Math.round(decoded.getHeight() * ratio)), true);
                    }
                    ByteArrayOutputStream out = new ByteArrayOutputStream(32 * 1024);
                    Bitmap.CompressFormat fmt = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                            ? Bitmap.CompressFormat.WEBP_LOSSY : Bitmap.CompressFormat.WEBP;
                    if (scaled.compress(fmt, 82, out)) {
                        result = new CachedArt(out.toByteArray(), "image/webp");
                    } else {
                        out.reset();
                        scaled.compress(Bitmap.CompressFormat.JPEG, 82, out);
                        result = new CachedArt(out.toByteArray(), "image/jpeg");
                    }
                } finally {
                    if (scaled != decoded) scaled.recycle();
                    decoded.recycle();
                }
            } else {
                result = new CachedArt(raw, fallbackMime);
            }
        } else {
            result = new CachedArt(raw, fallbackMime);
        }
        ART_CACHE.put(key, result);
        Response r = newFixedLengthResponse(Status.OK, result.mime, new ByteArrayInputStream(result.bytes), result.bytes.length);
        r.addHeader("Cache-Control", "public, max-age=3600, immutable");
        return r;
    }

    /** Rewrite relative segment/init URIs inside NAS-hosted .m3u8 playlists so ExoPlayer/MPV fetches each segment via /nas/stream. */
    private Response serveRewrittenM3u8(NasConfig config, String relPath, String mime) throws IOException {
        byte[] raw = readSmallNasFile(config, relPath, 4 * 1024 * 1024);
        String text = new String(raw, StandardCharsets.UTF_8);
        String normalized = UgreenNasClient.normalizeRelativePath(relPath);
        int slash = normalized.lastIndexOf('/');
        String dir = slash > 0 ? normalized.substring(0, slash) : "";
        String baseAddr = com.fongmi.android.tv.server.Server.get().getAddress(true);
        StringBuilder out = new StringBuilder(text.length() + 1024);
        String[] lines = text.split("\\r?\\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                out.append('\n');
                continue;
            }
            if (trimmed.startsWith("#")) {
                if (trimmed.contains("URI=\"")) {
                    Matcher m = URI_ATTR_RE.matcher(line);
                    StringBuffer sb = new StringBuffer();
                    while (m.find()) {
                        String ref = m.group(1);
                        String rewritten = rewriteNasRelativeRef(baseAddr, config.id, dir, ref);
                        m.appendReplacement(sb, Matcher.quoteReplacement("URI=\"" + rewritten + "\""));
                    }
                    m.appendTail(sb);
                    out.append(sb).append('\n');
                } else {
                    out.append(line).append('\n');
                }
            } else {
                out.append(rewriteNasRelativeRef(baseAddr, config.id, dir, trimmed)).append('\n');
            }
        }
        return newFixedLengthResponse(Status.OK, mime, out.toString());
    }

    private static String rewriteNasRelativeRef(String baseAddr, String nasId, String dir, String ref) {
        if (TextUtils.isEmpty(ref) || ref.startsWith("http://") || ref.startsWith("https://")) return ref;
        String cleanRef = UgreenNasClient.normalizeRelativePath(ref);
        String targetRel = TextUtils.isEmpty(dir) ? cleanRef : (dir + "/" + cleanRef);
        return UgreenNasClient.buildProxyUrl(baseAddr, "/nas/stream", nasId, targetRel);
    }

    private static byte[] readSmallNasFile(NasConfig config, String relPath, int maxBytes) throws IOException {
        if (config.isSmb()) {
            try (UgreenNasClient.SmbFileHandle handle = UgreenNasClient.openSmbFile(config, relPath)) {
                int len = (int) Math.min(handle.length, maxBytes);
                ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(1024, len));
                byte[] buf = new byte[32 * 1024];
                long offset = 0;
                while (offset < handle.length && bos.size() < maxBytes) {
                    int toRead = (int) Math.min(buf.length, handle.length - offset);
                    int n = handle.file.read(buf, offset, 0, toRead);
                    if (n <= 0) break;
                    bos.write(buf, 0, n);
                    offset += n;
                }
                return bos.toByteArray();
            }
        }
        try (okhttp3.Response resp = UgreenNasClient.openWebDavStream(config, relPath, null, false)) {
            if (!resp.isSuccessful() || resp.body() == null) {
                throw new IOException("WebDAV HTTP " + resp.code());
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            InputStream in = resp.body().byteStream();
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (bos.size() + n > maxBytes) throw new IOException("Playlist too large");
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    private Response serveWebDav(NasConfig config, String relPath, String mime, String rangeHeader, boolean headOnly) throws IOException {
        okhttp3.Response upstream = UgreenNasClient.openWebDavStream(config, relPath, rangeHeader, headOnly);
        int code = upstream.code();
        if (code == 416) {
            String cr = upstream.header("Content-Range");
            upstream.close();
            Response r = newFixedLengthResponse(Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "");
            if (cr != null) r.addHeader("Content-Range", cr);
            return r;
        }
        if (code < 200 || code >= 300) {
            upstream.close();
            return Nano.error(Status.NOT_FOUND, "WebDAV HTTP " + code);
        }
        Status status = code == 206 ? Status.PARTIAL_CONTENT : Status.OK;
        String contentRange = upstream.header("Content-Range");
        long contentLength = -1;
        String cl = upstream.header("Content-Length");
        if (!TextUtils.isEmpty(cl)) {
            try {
                contentLength = Long.parseLong(cl.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        if (headOnly || upstream.body() == null) {
            upstream.close();
            Response r = newFixedLengthResponse(status, mime, "");
            if (contentLength >= 0) r.addHeader("Content-Length", String.valueOf(contentLength));
            if (contentRange != null) r.addHeader("Content-Range", contentRange);
            r.addHeader("Accept-Ranges", "bytes");
            return r;
        }
        InputStream stream = new ClosingInputStream(upstream.body().byteStream(), upstream);
        Response res = contentLength >= 0
                ? newFixedLengthResponse(status, mime, stream, contentLength)
                : newChunkedResponse(status, mime, stream);
        if (contentRange != null) res.addHeader("Content-Range", contentRange);
        res.addHeader("Accept-Ranges", "bytes");
        return res;
    }

    private Response serveSmb(NasConfig config, String relPath, String mime, String rangeHeader, boolean headOnly) throws IOException {
        UgreenNasClient.SmbFileHandle handle = UgreenNasClient.openSmbFile(config, relPath);
        long totalLen = handle.length;
        long start = 0;
        long end = totalLen > 0 ? totalLen - 1 : 0;
        boolean partial = false;
        if (!TextUtils.isEmpty(rangeHeader) && rangeHeader.startsWith("bytes=")) {
            try {
                String[] parts = rangeHeader.substring(6).split("-", 2);
                if (!parts[0].isEmpty()) start = Long.parseLong(parts[0].trim());
                if (parts.length > 1 && !parts[1].isEmpty()) end = Long.parseLong(parts[1].trim());
                if (start < 0 || start >= totalLen || start > end) {
                    handle.close();
                    Response r = newFixedLengthResponse(Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "");
                    r.addHeader("Content-Range", "bytes */" + totalLen);
                    return r;
                }
                if (end >= totalLen) end = totalLen - 1;
                partial = true;
            } catch (NumberFormatException ignored) {
                start = 0;
                end = totalLen > 0 ? totalLen - 1 : 0;
            }
        }
        long length = totalLen == 0 ? 0 : (end - start + 1);
        if (headOnly || length == 0) {
            handle.close();
            Response r = newFixedLengthResponse(partial ? Status.PARTIAL_CONTENT : Status.OK, mime, "");
            r.addHeader("Content-Length", String.valueOf(length));
            if (partial) r.addHeader("Content-Range", "bytes " + start + "-" + end + "/" + totalLen);
            r.addHeader("Accept-Ranges", "bytes");
            return r;
        }
        InputStream stream = new SmbRangeInputStream(handle, start, length);
        Response res = newFixedLengthResponse(partial ? Status.PARTIAL_CONTENT : Status.OK, mime, stream, length);
        if (partial) res.addHeader("Content-Range", "bytes " + start + "-" + end + "/" + totalLen);
        res.addHeader("Accept-Ranges", "bytes");
        return res;
    }

    private static final class ClosingInputStream extends FilterInputStream {
        private final okhttp3.Response response;
        private boolean closed;

        ClosingInputStream(InputStream in, okhttp3.Response response) {
            super(in);
            this.response = response;
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            try {
                super.close();
            } finally {
                response.close();
            }
        }
    }

    /**
     * Buffered 512 KiB read-ahead stream over SMB2/3 so NanoHTTPD's hardcoded 16 KiB copy loop
     * serves from RAM instead of issuing one synchronous LAN SMB READ RPC per 16 KiB!
     */
    private static final class SmbRangeInputStream extends InputStream {
        private static final int READ_AHEAD_CHUNK = 512 * 1024;
        private final UgreenNasClient.SmbFileHandle handle;
        private final byte[] buffer = new byte[READ_AHEAD_CHUNK];
        private int bufPos = 0;
        private int bufLen = 0;
        private long offset;
        private long remaining;
        private boolean closed;

        SmbRangeInputStream(UgreenNasClient.SmbFileHandle handle, long start, long length) {
            this.handle = handle;
            this.offset = start;
            this.remaining = length;
        }

        private int refill() throws IOException {
            bufPos = 0;
            bufLen = 0;
            if (closed || remaining <= 0) return -1;
            int toRead = (int) Math.min(buffer.length, remaining);
            try {
                int read = handle.file.read(buffer, offset, 0, toRead);
                if (read <= 0) {
                    remaining = 0;
                    return -1;
                }
                offset += read;
                remaining -= read;
                bufLen = read;
                return read;
            } catch (Exception e) {
                throw new IOException("SMB read failed", e);
            }
        }

        @Override
        public int read() throws IOException {
            if (closed) return -1;
            if (bufPos >= bufLen && refill() < 0) return -1;
            return buffer[bufPos++] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (closed) return -1;
            if (len <= 0) return 0;
            if (bufPos >= bufLen && refill() < 0) return -1;
            int avail = bufLen - bufPos;
            int copy = Math.min(avail, len);
            System.arraycopy(buffer, bufPos, b, off, copy);
            bufPos += copy;
            return copy;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            handle.close();
        }
    }
}
