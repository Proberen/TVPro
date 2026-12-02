package com.fongmi.android.tv.ui.activity;

import android.net.Uri;

import com.github.catvod.utils.Util;

import java.io.IOException;
import java.net.InetAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import fi.iki.elonen.NanoHTTPD;

/** A temporary, one-use push form. The full management server stays on loopback. */
final class LanPushSession extends NanoHTTPD {

    private static final int MAX_BODY_BYTES = 32768;
    private final String host;
    private final String path = "/" + UUID.randomUUID();
    private final AtomicBoolean accepted = new AtomicBoolean();
    private final Consumer<String> onSubmit;
    private final boolean search;

    static LanPushSession open(boolean search, Consumer<String> onSubmit) throws IOException {
        String host = Util.getIp();
        if (host.isEmpty() || !InetAddress.getByName(host).isSiteLocalAddress()) throw new IOException("LAN unavailable");
        LanPushSession session = new LanPushSession(host, search, onSubmit);
        session.start(4000, true);
        return session;
    }

    private LanPushSession(String host, boolean search, Consumer<String> onSubmit) {
        super(host, 0);
        this.host = host;
        this.search = search;
        this.onSubmit = onSubmit;
    }

    String address() {
        return origin() + path;
    }

    private String origin() {
        return "http://" + host + ":" + getListeningPort();
    }

    @Override
    public Response serve(IHTTPSession request) {
        if (!path.equals(request.getUri())) return text(Response.Status.NOT_FOUND, "Not found");
        if (accepted.get()) return text(Response.Status.GONE, "请在电视上重新打开链接播放");
        if (request.getMethod() == Method.GET) return page();
        if (request.getMethod() != Method.POST) return text(Response.Status.METHOD_NOT_ALLOWED, "Method not allowed");

        Map<String, String> headers = request.getHeaders();
        if (!origin().equals(headers.get("origin"))) return text(Response.Status.FORBIDDEN, "请通过电视端二维码发送");
        try {
            int size = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            if (size <= 0 || size > MAX_BODY_BYTES) return text(Response.Status.BAD_REQUEST, "链接长度无效");
            request.parseBody(new HashMap<>());
            String value = request.getParms().getOrDefault("value", "").trim();
            if (search && (value.isEmpty() || value.length() > 256))
                return text(Response.Status.BAD_REQUEST, "请输入搜索词，最多 256 个字符");
            if (!search && !isMediaLink(value))
                return text(Response.Status.BAD_REQUEST, "请输入 HTTP 或 HTTPS 播放链接");
            if (!accepted.compareAndSet(false, true)) return text(Response.Status.GONE, "请在电视上重新打开链接播放");
            onSubmit.accept(value);
            return text(Response.Status.OK, "已发送到 TVPro");
        } catch (Exception e) {
            return text(Response.Status.BAD_REQUEST, "读取链接失败");
        }
    }

    private static Response text(Response.Status status, String content) {
        Response response = newFixedLengthResponse(status, "text/plain; charset=utf-8", content);
        response.addHeader("Cache-Control", "no-store");
        return response;
    }

    private static boolean isMediaLink(String value) {
        Uri uri = Uri.parse(value);
        return value.length() <= 8192 && uri.getHost() != null && uri.getUserInfo() == null
                && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()));
    }

    private Response page() {
        String mode = search ? "搜索词" : "播放链接";
        String type = search ? "text" : "url";
        int maxLength = search ? 256 : 8192;
        Response response = newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", String.format(java.util.Locale.ROOT, """
                <!doctype html><html lang="zh-CN"><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <title>TVPro · %s</title>
                <style>
                :root{color-scheme:dark}body{font:18px system-ui,sans-serif;color:#f6f2e9;background:#08090b;margin:0}
                main{max-width:32rem;margin:10vh auto;padding:24px}h1{margin:0 0 24px}
                form{display:grid;gap:12px}input,button{border-radius:9px;padding:14px;font:inherit}
                input{min-width:0;border:1px solid #5d5b56;background:#202125}button{background:#f6f2e9;color:#08090b;border:0}
                </style><main><h1>发送到 TVPro</h1><form method="post">
                <label for="value">%s</label><input id="value" name="value" type="%s" required maxlength="%d">
                <button type="submit">发送</button></form></main></html>
                """, mode, mode, type, maxLength));
        response.addHeader("Cache-Control", "no-store");
        response.addHeader("Referrer-Policy", "no-referrer");
        response.addHeader("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'");
        return response;
    }
}
