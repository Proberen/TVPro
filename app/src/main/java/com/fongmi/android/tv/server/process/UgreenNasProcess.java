package com.fongmi.android.tv.server.process;

import static fi.iki.elonen.NanoHTTPD.MIME_PLAINTEXT;
import static fi.iki.elonen.NanoHTTPD.newChunkedResponse;
import static fi.iki.elonen.NanoHTTPD.newFixedLengthResponse;

import android.text.TextUtils;

import com.fongmi.android.tv.nas.UgreenNasClient;
import com.fongmi.android.tv.nas.UgreenNasStore;
import com.fongmi.android.tv.nas.UgreenNasStore.NasConfig;
import com.fongmi.android.tv.server.Nano;
import com.fongmi.android.tv.server.impl.Process;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Response;
import fi.iki.elonen.NanoHTTPD.Response.Status;

/** Localhost streaming, artwork, and external subtitle proxy for UGREEN NAS (WebDAV + SMB2/SMB3). */
public final class UgreenNasProcess implements Process {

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

    private static final class SmbRangeInputStream extends InputStream {
        private static final int MAX_CHUNK = 256 * 1024;
        private final UgreenNasClient.SmbFileHandle handle;
        private long offset;
        private long remaining;
        private boolean closed;

        SmbRangeInputStream(UgreenNasClient.SmbFileHandle handle, long start, long length) {
            this.handle = handle;
            this.offset = start;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (closed || remaining <= 0) return -1;
            int toRead = (int) Math.min(Math.min(len, MAX_CHUNK), remaining);
            try {
                int read = handle.file.read(b, offset, off, toRead);
                if (read <= 0) {
                    remaining = 0;
                    return -1;
                }
                offset += read;
                remaining -= read;
                return read;
            } catch (Exception e) {
                throw new IOException("SMB read failed", e);
            }
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            handle.close();
        }
    }
}
