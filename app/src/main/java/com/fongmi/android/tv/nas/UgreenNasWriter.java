package com.fongmi.android.tv.nas;

import android.text.TextUtils;

import com.fongmi.android.tv.nas.UgreenNasStore.NasConfig;
import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;

/**
 * Direct-to-NAS streaming writer for UGREEN NAS (WebDAV + SMB2/SMB3).
 *
 * Strictly streams bytes from RAM buffers straight to the NAS over LAN —
 * ZERO media bytes or temporary files are ever written to Android TV local storage.
 */
public final class UgreenNasWriter {

    public static final int BUFFER_SIZE = 256 * 1024;
    private static final MediaType OCTET_STREAM = MediaType.parse("application/octet-stream");
    private static volatile OkHttpClient uploadClient;

    private UgreenNasWriter() {
    }

    /** Thrown when a WebDAV server rejects Transfer-Encoding: chunked PUT (HTTP 411 / 501). */
    public static final class ChunkedPutUnsupportedException extends IOException {
        public final int httpCode;

        public ChunkedPutUnsupportedException(int httpCode) {
            super("WebDAV 服务端不支持未知长度流式写入（HTTP " + httpCode + "）");
            this.httpCode = httpCode;
        }
    }

    /** Thrown when the user pauses or cancels an in-flight streaming upload. */
    public static final class TransferAbortedException extends IOException {
        public final boolean paused;

        public TransferAbortedException(boolean paused) {
            super(paused ? "已暂停" : "已取消");
            this.paused = paused;
        }
    }

    @FunctionalInterface
    public interface StreamWriter {
        void write(BufferedSink sink) throws IOException;
    }

    @FunctionalInterface
    public interface ProgressListener {
        void onBytes(long deltaBytes);
    }

    @FunctionalInterface
    public interface AbortCheck {
        void check() throws TransferAbortedException;
    }

    private static OkHttpClient getUploadClient() {
        if (uploadClient == null) {
            synchronized (UgreenNasWriter.class) {
                if (uploadClient == null) {
                    uploadClient = UgreenNasClient.getStreamClient().newBuilder()
                            .connectTimeout(12, TimeUnit.SECONDS)
                            .readTimeout(90, TimeUnit.SECONDS)
                            .writeTimeout(90, TimeUnit.SECONDS)
                            .callTimeout(0, TimeUnit.MILLISECONDS)
                            .retryOnConnectionFailure(false)
                            .build();
                }
            }
        }
        return uploadClient;
    }

    /** Probe directory creation, file write, and file delete permission inside cacheDir on UGREEN NAS. */
    public static JSONObject testWritePermission(NasConfig config, String cacheDir) throws Exception {
        String targetDir = UgreenNasStore.normalizeCacheDir(TextUtils.isEmpty(cacheDir) ? config.cacheDir : cacheDir);
        ensureDirs(config, targetDir);
        String probePath = targetDir + "/.tvpro_write_test_" + System.currentTimeMillis();
        byte[] payload = "tvpro-nas-write-ok".getBytes(StandardCharsets.UTF_8);
        putBytes(config, probePath, payload, "text/plain");
        deleteQuietly(config, probePath);
        return new JSONObject()
                .put("ok", true)
                .put("cacheDir", targetDir)
                .put("message", "写入权限正常：可缓存至 /" + targetDir);
    }

    /** Recursively create directories relative to config.basePath. */
    public static void ensureDirs(NasConfig config, String relDir) throws IOException {
        String clean = UgreenNasClient.normalizeRelativePath(relDir);
        if (TextUtils.isEmpty(clean)) return;
        if (config.isSmb()) {
            ensureSmbDirs(config, clean);
        } else {
            ensureWebDavDirs(config, clean);
        }
    }

    /** Check whether a file exists on the NAS (relative to config.basePath). */
    public static boolean exists(NasConfig config, String relPath) {
        String clean = UgreenNasClient.normalizeRelativePath(relPath);
        if (TextUtils.isEmpty(clean)) return false;
        if (config.isSmb()) {
            String fullPath = UgreenNasClient.joinPath(config.basePath, clean);
            String smbPath = fullPath.replace('/', '\\');
            try (SMBClient client = new SMBClient(UgreenNasClient.smbConfig());
                 Connection conn = client.connect(config.host, config.effectivePort());
                 Session session = conn.authenticate(UgreenNasClient.smbAuth(config));
                 DiskShare share = (DiskShare) session.connectShare(config.share)) {
                return share.fileExists(smbPath);
            } catch (Exception ignored) {
                return false;
            }
        }
        try (Response resp = UgreenNasClient.openWebDavStream(config, clean, null, true)) {
            return resp.isSuccessful();
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Best-effort delete a single file on the NAS (relative to config.basePath). */
    public static void deleteQuietly(NasConfig config, String relPath) {
        String clean = UgreenNasClient.normalizeRelativePath(relPath);
        if (TextUtils.isEmpty(clean)) return;
        if (config.isSmb()) {
            String fullPath = UgreenNasClient.joinPath(config.basePath, clean);
            String smbPath = fullPath.replace('/', '\\');
            try (SMBClient client = new SMBClient(UgreenNasClient.smbConfig());
                 Connection conn = client.connect(config.host, config.effectivePort());
                 Session session = conn.authenticate(UgreenNasClient.smbAuth(config));
                 DiskShare share = (DiskShare) session.connectShare(config.share)) {
                if (share.fileExists(smbPath)) share.rm(smbPath);
            } catch (Exception ignored) {
            }
            return;
        }
        try {
            String fullPath = UgreenNasClient.joinPath(config.basePath, clean);
            String url = UgreenNasClient.buildWebDavUrl(config, fullPath, false);
            Request.Builder req = new Request.Builder()
                    .url(url)
                    .delete()
                    .header("User-Agent", "TVPro-UGREEN-WebDAV/1.0");
            UgreenNasClient.addBasicAuth(req, config);
            try (Response ignored = getUploadClient().newCall(req.build()).execute()) {
                // Best effort
            }
        } catch (Exception ignored) {
        }
    }

    /** Write a small RAM byte array directly to NAS (for posters, subtitles, playlists, single HLS segments). */
    public static void putBytes(NasConfig config, String relPath, byte[] data, String contentType) throws IOException {
        String clean = UgreenNasClient.normalizeRelativePath(relPath);
        String parent = UgreenNasClient.parentOf(clean);
        if (!TextUtils.isEmpty(parent)) ensureDirs(config, parent);

        if (config.isSmb()) {
            String fullPath = UgreenNasClient.joinPath(config.basePath, clean);
            String smbPath = fullPath.replace('/', '\\');
            try (SMBClient client = new SMBClient(UgreenNasClient.smbConfig());
                 Connection conn = client.connect(config.host, config.effectivePort());
                 Session session = conn.authenticate(UgreenNasClient.smbAuth(config));
                 DiskShare share = (DiskShare) session.connectShare(config.share);
                 File file = share.openFile(
                         smbPath,
                         EnumSet.of(AccessMask.FILE_WRITE_DATA, AccessMask.FILE_READ_ATTRIBUTES),
                         EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                         SMB2ShareAccess.ALL,
                         SMB2CreateDisposition.FILE_OVERWRITE_IF,
                         null)) {
                int off = 0;
                while (off < data.length) {
                    int chunk = Math.min(BUFFER_SIZE, data.length - off);
                    file.write(data, off, off, chunk);
                    off += chunk;
                }
                file.flush();
            } catch (SMBApiException e) {
                throw translateSmbError(e, "SMB 写入文件失败");
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("SMB 写入失败：" + UgreenNasClient.friendlyNetError(e), e);
            }
            return;
        }

        String fullPath = UgreenNasClient.joinPath(config.basePath, clean);
        String url = UgreenNasClient.buildWebDavUrl(config, fullPath, false);
        MediaType mt = TextUtils.isEmpty(contentType) ? OCTET_STREAM : MediaType.parse(contentType);
        Request.Builder req = new Request.Builder()
                .url(url)
                .put(RequestBody.create(data, mt))
                .header("User-Agent", "TVPro-UGREEN-WebDAV/1.0");
        UgreenNasClient.addBasicAuth(req, config);
        try (Response resp = getUploadClient().newCall(req.build()).execute()) {
            checkWebDavWriteResponse(resp, false);
        } catch (IOException e) {
            throw e;
        }
    }

    /**
     * Stream an upstream InputStream directly into a WebDAV file (writing to .part first, then MOVE to final).
     * Never touches local device storage.
     */
    public static void webDavPutStreamAtomic(NasConfig config, String finalRelPath, long knownContentLength,
                                             String contentType, StreamWriter writer) throws IOException {
        String cleanFinal = UgreenNasClient.normalizeRelativePath(finalRelPath);
        String parent = UgreenNasClient.parentOf(cleanFinal);
        if (!TextUtils.isEmpty(parent)) ensureWebDavDirs(config, parent);

        String partRel = cleanFinal + ".part";
        String fullPart = UgreenNasClient.joinPath(config.basePath, partRel);
        String partUrl = UgreenNasClient.buildWebDavUrl(config, fullPart, false);
        MediaType mt = TextUtils.isEmpty(contentType) ? OCTET_STREAM : MediaType.parse(contentType);

        RequestBody body = new RequestBody() {
            @Override
            public MediaType contentType() {
                return mt;
            }

            @Override
            public long contentLength() {
                return knownContentLength >= 0 ? knownContentLength : -1L;
            }

            @Override
            public boolean isOneShot() {
                return true;
            }

            @Override
            public void writeTo(BufferedSink sink) throws IOException {
                writer.write(sink);
                sink.flush();
            }
        };

        Request.Builder req = new Request.Builder()
                .url(partUrl)
                .put(body)
                .header("User-Agent", "TVPro-UGREEN-WebDAV/1.0");
        UgreenNasClient.addBasicAuth(req, config);

        boolean ok = false;
        try (Response resp = getUploadClient().newCall(req.build()).execute()) {
            checkWebDavWriteResponse(resp, knownContentLength < 0);
            ok = true;
        } finally {
            if (!ok) {
                deleteQuietly(config, partRel);
            }
        }

        moveWebDav(config, partRel, cleanFinal);
    }

    /** Utility to pump an InputStream into a BufferedSink with 256KB RAM buffer, progress tracking, and abort checks. */
    public static long copyToSink(InputStream in, BufferedSink sink, ProgressListener progress, AbortCheck abortCheck) throws IOException {
        byte[] buf = new byte[BUFFER_SIZE];
        long copied = 0;
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (abortCheck != null) abortCheck.check();
            if (n > 0) {
                sink.write(buf, 0, n);
                copied += n;
                if (progress != null) progress.onBytes(n);
            }
        }
        return copied;
    }

    private static void ensureWebDavDirs(NasConfig config, String relDir) throws IOException {
        String[] segments = relDir.split("/");
        StringBuilder cur = new StringBuilder();
        for (String seg : segments) {
            if (TextUtils.isEmpty(seg)) continue;
            if (cur.length() > 0) cur.append('/');
            cur.append(seg);
            String fullPath = UgreenNasClient.joinPath(config.basePath, cur.toString());
            String url = UgreenNasClient.buildWebDavUrl(config, fullPath, true);
            Request.Builder req = new Request.Builder()
                    .url(url)
                    .method("MKCOL", RequestBody.create(new byte[0], null))
                    .header("User-Agent", "TVPro-UGREEN-WebDAV/1.0");
            UgreenNasClient.addBasicAuth(req, config);
            try (Response resp = UgreenNasClient.getBrowseClient().newCall(req.build()).execute()) {
                int code = resp.code();
                if (code == 200 || code == 201 || code == 204 || code == 301 || code == 405) {
                    continue; // Created or already exists
                }
                if (code == 401 || code == 403) {
                    throw new IOException("当前绿联 NAS 账号无写入权限，请在 UGOS「控制面板 → 共享文件夹」授予读写权限（HTTP " + code + "）");
                }
                if (code == 507) {
                    throw new IOException("绿联 NAS 磁盘空间不足（HTTP 507）");
                }
                throw new IOException("无法在绿联 NAS 创建目录 /" + cur + "（HTTP " + code + "）");
            }
        }
    }

    private static void moveWebDav(NasConfig config, String fromRel, String toRel) throws IOException {
        String fromFull = UgreenNasClient.joinPath(config.basePath, fromRel);
        String toFull = UgreenNasClient.joinPath(config.basePath, toRel);
        String fromUrl = UgreenNasClient.buildWebDavUrl(config, fromFull, false);
        String toUrl = UgreenNasClient.buildWebDavUrl(config, toFull, false);
        Request.Builder req = new Request.Builder()
                .url(fromUrl)
                .method("MOVE", null)
                .header("Destination", toUrl)
                .header("Overwrite", "T")
                .header("User-Agent", "TVPro-UGREEN-WebDAV/1.0");
        UgreenNasClient.addBasicAuth(req, config);
        try (Response resp = UgreenNasClient.getBrowseClient().newCall(req.build()).execute()) {
            int code = resp.code();
            if (code >= 200 && code < 300) return;
            throw new IOException("绿联 NAS WebDAV 重命名文件失败（HTTP " + code + "）");
        }
    }

    private static void checkWebDavWriteResponse(Response resp, boolean wasChunked) throws IOException {
        int code = resp.code();
        if (code >= 200 && code < 300) return;
        if (wasChunked && (code == 411 || code == 501)) {
            throw new ChunkedPutUnsupportedException(code);
        }
        if (code == 401 || code == 403) {
            throw new IOException("绿联 NAS 账号无写入权限，请检查共享文件夹读写权限（HTTP " + code + "）");
        }
        if (code == 507) {
            throw new IOException("绿联 NAS 存储空间不足（HTTP 507）");
        }
        throw new IOException("写入绿联 NAS 失败（WebDAV HTTP " + code + "）");
    }

    // ==================== SMB2 / SMB3 Direct Streaming Write Session ====================

    private static void ensureSmbDirs(NasConfig config, String relDir) throws IOException {
        if (TextUtils.isEmpty(config.share)) {
            throw new IOException("请先填写绿联 NAS SMB 共享文件夹名称");
        }
        try (SMBClient client = new SMBClient(UgreenNasClient.smbConfig());
             Connection conn = client.connect(config.host, config.effectivePort());
             Session session = conn.authenticate(UgreenNasClient.smbAuth(config));
             DiskShare share = (DiskShare) session.connectShare(config.share)) {
            ensureSmbDirsOnShare(share, config.basePath, relDir);
        } catch (SMBApiException e) {
            throw translateSmbError(e, "SMB 创建目录失败");
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("无法连接绿联 NAS SMB：" + UgreenNasClient.friendlyNetError(e), e);
        }
    }

    private static void ensureSmbDirsOnShare(DiskShare share, String basePath, String relDir) {
        String full = UgreenNasClient.joinPath(basePath, relDir);
        if (TextUtils.isEmpty(full)) return;
        String[] segments = full.split("/");
        StringBuilder cur = new StringBuilder();
        for (String seg : segments) {
            if (TextUtils.isEmpty(seg)) continue;
            if (cur.length() > 0) cur.append('\\');
            cur.append(seg);
            String p = cur.toString();
            if (!share.folderExists(p)) {
                share.mkdir(p);
            }
        }
    }

    /** Open a resumable streaming SMB write session directly to <finalRelPath>.part on UGREEN NAS. */
    public static SmbWriteSession openSmbWriteSession(NasConfig config, String finalRelPath, boolean allowResume) throws IOException {
        if (TextUtils.isEmpty(config.share)) {
            throw new IOException("请先填写绿联 NAS SMB 共享文件夹名称");
        }
        String cleanFinal = UgreenNasClient.normalizeRelativePath(finalRelPath);
        String parent = UgreenNasClient.parentOf(cleanFinal);
        String partRel = cleanFinal + ".part";
        String partSmb = UgreenNasClient.joinPath(config.basePath, partRel).replace('/', '\\');
        String finalSmb = UgreenNasClient.joinPath(config.basePath, cleanFinal).replace('/', '\\');

        SMBClient client = null;
        Connection conn = null;
        Session session = null;
        DiskShare share = null;
        File file = null;
        try {
            client = new SMBClient(UgreenNasClient.smbConfig());
            conn = client.connect(config.host, config.effectivePort());
            session = conn.authenticate(UgreenNasClient.smbAuth(config));
            share = (DiskShare) session.connectShare(config.share);
            if (!TextUtils.isEmpty(parent)) {
                ensureSmbDirsOnShare(share, config.basePath, parent);
            }
            file = share.openFile(
                    partSmb,
                    EnumSet.of(AccessMask.FILE_WRITE_DATA, AccessMask.FILE_READ_ATTRIBUTES, AccessMask.DELETE),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN_IF,
                    null
            );
            long existingLen = 0L;
            if (allowResume) {
                try {
                    existingLen = Math.max(0L, file.getFileInformation().getStandardInformation().getEndOfFile());
                } catch (Exception ignored) {
                    existingLen = 0L;
                }
            } else {
                file.setLength(0L);
            }
            return new SmbWriteSession(client, conn, session, share, file, partSmb, finalSmb, existingLen);
        } catch (SMBApiException e) {
            UgreenNasClient.closeQuietly(file);
            UgreenNasClient.closeQuietly(share);
            UgreenNasClient.closeQuietly(session);
            UgreenNasClient.closeQuietly(conn);
            UgreenNasClient.closeQuietly(client);
            throw translateSmbError(e, "SMB 打开写入文件失败");
        } catch (Exception e) {
            UgreenNasClient.closeQuietly(file);
            UgreenNasClient.closeQuietly(share);
            UgreenNasClient.closeQuietly(session);
            UgreenNasClient.closeQuietly(conn);
            UgreenNasClient.closeQuietly(client);
            throw new IOException("SMB 打开写入文件失败：" + UgreenNasClient.friendlyNetError(e), e);
        }
    }

    public static final class SmbWriteSession implements AutoCloseable {
        private final SMBClient client;
        private final Connection connection;
        private final Session session;
        private final DiskShare share;
        private final File file;
        private final String partSmbPath;
        private final String finalSmbPath;
        private long offset;
        private boolean closed;

        SmbWriteSession(SMBClient client, Connection connection, Session session, DiskShare share,
                        File file, String partSmbPath, String finalSmbPath, long initialOffset) {
            this.client = client;
            this.connection = connection;
            this.session = session;
            this.share = share;
            this.file = file;
            this.partSmbPath = partSmbPath;
            this.finalSmbPath = finalSmbPath;
            this.offset = initialOffset;
        }

        public long existingLength() {
            return offset;
        }

        public void resetToZero() throws IOException {
            try {
                file.setLength(0L);
                offset = 0L;
            } catch (Exception e) {
                throw new IOException("SMB 重置文件长度失败：" + e.getMessage(), e);
            }
        }

        public void write(byte[] buf, int off, int len) throws IOException {
            if (len <= 0) return;
            try {
                int written = 0;
                while (written < len) {
                    int n = (int) file.write(buf, offset, off + written, len - written);
                    if (n <= 0) throw new IOException("SMB 写入中断（返回 0 字节）");
                    offset += n;
                    written += n;
                }
            } catch (SMBApiException e) {
                throw translateSmbError(e, "SMB 写入数据失败");
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("SMB 写入数据失败：" + e.getMessage(), e);
            }
        }

        public void commit() throws IOException {
            try {
                file.flush();
                try {
                    file.rename(finalSmbPath, true);
                } catch (SMBApiException first) {
                    // Some SMB implementations reject replace-on-rename if target already exists.
                    if (share.fileExists(finalSmbPath)) {
                        share.rm(finalSmbPath);
                    }
                    file.rename(finalSmbPath, true);
                }
            } catch (SMBApiException e) {
                throw translateSmbError(e, "SMB 完成写入并重命名失败");
            } catch (Exception e) {
                throw new IOException("SMB 完成写入失败：" + e.getMessage(), e);
            }
        }

        public void deletePartQuietly() {
            try {
                file.deleteOnClose();
            } catch (Exception ignored) {
                try {
                    if (share.fileExists(partSmbPath)) share.rm(partSmbPath);
                } catch (Exception ignored2) {
                }
            }
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            UgreenNasClient.closeQuietly(file);
            UgreenNasClient.closeQuietly(share);
            UgreenNasClient.closeQuietly(session);
            UgreenNasClient.closeQuietly(connection);
            UgreenNasClient.closeQuietly(client);
        }
    }

    private static IOException translateSmbError(SMBApiException e, String prefix) {
        String status = e.getStatus() == null ? "" : e.getStatus().name().toUpperCase(Locale.ROOT);
        if (status.contains("ACCESS_DENIED") || status.contains("LOGON_FAILURE")) {
            return new IOException("绿联 NAS SMB 账号无写入权限，请在 UGOS「控制面板 → 共享文件夹」授予读写权限", e);
        }
        if (status.contains("DISK_FULL")) {
            return new IOException("绿联 NAS 磁盘空间不足", e);
        }
        if (status.contains("BAD_NETWORK_NAME")) {
            return new IOException("SMB 共享文件夹不存在，请检查共享名配置", e);
        }
        return new IOException(prefix + "：" + e.getMessage(), e);
    }

    /** Sanitize a title or episode name into a safe cross-platform NAS file/folder name. */
    public static String sanitizeName(String raw, String fallback) {
        if (TextUtils.isEmpty(raw)) return fallback;
        String s = raw.trim()
                .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
        while (s.startsWith(".")) s = s.substring(1).trim();
        while (s.endsWith(".")) s = s.substring(0, s.length() - 1).trim();
        if (s.length() > 80) s = s.substring(0, 80).trim();
        return TextUtils.isEmpty(s) ? fallback : s;
    }
}
