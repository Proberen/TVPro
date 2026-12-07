package com.fongmi.android.tv.nas;

import android.text.TextUtils;
import android.util.Xml;

import com.fongmi.android.tv.nas.UgreenNasStore.NasConfig;
import com.fongmi.android.tv.server.Server;
import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.protocol.commons.EnumWithValue;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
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

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import okhttp3.Credentials;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** Local LAN client for UGREEN NAS (UGOS Pro / UGOS) over WebDAV (HTTP 5005 / HTTPS 5006) and SMB2/SMB3 (445). */
public final class UgreenNasClient {

    private static final String PROPFIND_BODY =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                    + "<D:propfind xmlns:D=\"DAV:\"><D:prop>"
                    + "<D:displayname/><D:getcontentlength/><D:getlastmodified/><D:resourcetype/>"
                    + "</D:prop></D:propfind>";

    private static final Set<String> VIDEO_EXT = Set.of(
            "mp4", "mkv", "m4v", "webm", "mov", "ts", "m2ts", "m3u8", "avi", "flv", "wmv", "rmvb", "mpg", "mpeg", "3gp", "vob"
    );
    private static final Set<String> SUB_EXT = Set.of("srt", "ass", "ssa", "vtt");
    private static final Set<String> IMG_EXT = Set.of("jpg", "jpeg", "png", "webp");
    private static final Set<String> SKIP_NAMES = Set.of(".", "..", "@eaDir", "#recycle", ".DS_Store", "Thumbs.db", "$RECYCLE.BIN");
    private static final Pattern TITLE_RE = Pattern.compile("(?is)<title>(.*?)</title>");

    private static volatile OkHttpClient browseClient;
    private static volatile OkHttpClient streamClient;

    private UgreenNasClient() {
    }

    public static final class NasEntry {
        public final String name;
        public final String path;
        public final boolean dir;
        public final long size;
        public final String modified;

        public NasEntry(String name, String path, boolean dir, long size, String modified) {
            this.name = name;
            this.path = path;
            this.dir = dir;
            this.size = size;
            this.modified = modified == null ? "" : modified;
        }
    }

    public static final class BrowseResult {
        public final NasConfig config;
        public final String path;
        public final String parentPath;
        public final String folderPoster;
        public final List<FolderItem> folders;
        public final List<VideoItem> videos;

        public BrowseResult(NasConfig config, String path, String parentPath, String folderPoster,
                            List<FolderItem> folders, List<VideoItem> videos) {
            this.config = config;
            this.path = path;
            this.parentPath = parentPath;
            this.folderPoster = folderPoster;
            this.folders = folders;
            this.videos = videos;
        }

        public JSONObject toJson() throws JSONException {
            JSONArray folderArr = new JSONArray();
            for (FolderItem f : folders) {
                folderArr.put(new JSONObject()
                        .put("name", f.name)
                        .put("path", f.path)
                        .put("modified", f.modified));
            }
            JSONArray videoArr = new JSONArray();
            for (VideoItem v : videos) {
                JSONArray badgeArr = new JSONArray();
                for (String b : v.badges) badgeArr.put(b);
                JSONArray subArr = new JSONArray();
                for (SubItem s : v.subs) {
                    subArr.put(new JSONObject()
                            .put("name", s.name)
                            .put("path", s.path)
                            .put("url", s.url)
                            .put("mime", s.mime));
                }
                videoArr.put(new JSONObject()
                        .put("name", v.name)
                        .put("displayName", v.displayName)
                        .put("path", v.path)
                        .put("size", v.size)
                        .put("sizeText", formatSize(v.size))
                        .put("ext", v.ext)
                        .put("poster", v.poster)
                        .put("streamUrl", v.streamUrl)
                        .put("positionMs", v.positionMs)
                        .put("durationMs", v.durationMs)
                        .put("progressPct", v.progressPct)
                        .put("badges", badgeArr)
                        .put("subs", subArr));
            }
            return new JSONObject()
                    .put("nas", config.toClientJson())
                    .put("path", path)
                    .put("parentPath", parentPath)
                    .put("folderPoster", folderPoster)
                    .put("folders", folderArr)
                    .put("videos", videoArr);
        }
    }

    public static final class FolderItem {
        public final String name;
        public final String path;
        public final String modified;

        public FolderItem(String name, String path, String modified) {
            this.name = name;
            this.path = path;
            this.modified = modified;
        }
    }

    public static final class SubItem {
        public final String name;
        public final String path;
        public final String url;
        public final String mime;

        public SubItem(String name, String path, String url, String mime) {
            this.name = name;
            this.path = path;
            this.url = url;
            this.mime = mime;
        }
    }

    public static final class VideoItem {
        public final String name;
        public final String displayName;
        public final String path;
        public final long size;
        public final String ext;
        public final String poster;
        public final String streamUrl;
        public final long positionMs;
        public final long durationMs;
        public final int progressPct;
        public final List<String> badges;
        public final List<SubItem> subs;

        public VideoItem(String name, String displayName, String path, long size, String ext,
                         String poster, String streamUrl, long positionMs, long durationMs,
                         List<String> badges, List<SubItem> subs) {
            this.name = name;
            this.displayName = displayName;
            this.path = path;
            this.size = size;
            this.ext = ext;
            this.poster = poster;
            this.streamUrl = streamUrl;
            this.positionMs = positionMs;
            this.durationMs = durationMs;
            this.progressPct = (positionMs > 0 && durationMs > 0)
                    ? (int) Math.max(1, Math.min(99, Math.round(positionMs * 100.0 / durationMs)))
                    : 0;
            this.badges = badges;
            this.subs = subs;
        }
    }

    public static final class DiscoveredDevice {
        public final String ip;
        public final String name;
        public final boolean ugreen;
        public final boolean webdavHttp;
        public final boolean webdavHttps;
        public final boolean smb;

        public DiscoveredDevice(String ip, String name, boolean ugreen,
                                boolean webdavHttp, boolean webdavHttps, boolean smb) {
            this.ip = ip;
            this.name = name;
            this.ugreen = ugreen;
            this.webdavHttp = webdavHttp;
            this.webdavHttps = webdavHttps;
            this.smb = smb;
        }

        public JSONObject toJson() throws JSONException {
            JSONArray protos = new JSONArray();
            if (webdavHttp) protos.put("WebDAV 5005");
            if (webdavHttps) protos.put("WebDAV HTTPS 5006");
            if (smb) protos.put("SMB 445");
            String preferred = webdavHttp ? UgreenNasStore.PROTO_WEBDAV
                    : (webdavHttps ? UgreenNasStore.PROTO_WEBDAV : UgreenNasStore.PROTO_SMB);
            int preferredPort = webdavHttp ? 5005 : (webdavHttps ? 5006 : 445);
            return new JSONObject()
                    .put("ip", ip)
                    .put("name", name)
                    .put("ugreen", ugreen)
                    .put("webdavHttp", webdavHttp)
                    .put("webdavHttps", webdavHttps)
                    .put("smb", smb)
                    .put("protocols", protos)
                    .put("preferredProtocol", preferred)
                    .put("preferredHttps", !webdavHttp && webdavHttps)
                    .put("preferredPort", preferredPort);
        }
    }

    /** Probe the local /24 subnet concurrently for UGREEN NAS WebDAV (5005/5006), SMB (445), and UGOS Pro UI (9999). */
    public static JSONObject scanLan() throws JSONException {
        String localIp = findLocalIpv4();
        JSONArray found = new JSONArray();
        if (TextUtils.isEmpty(localIp)) {
            return new JSONObject().put("localIp", "").put("devices", found);
        }
        String prefix = localIp.substring(0, localIp.lastIndexOf('.') + 1);
        ExecutorService pool = Executors.newFixedThreadPool(32);
        List<Future<DiscoveredDevice>> tasks = new ArrayList<>(254);
        for (int host = 1; host <= 254; host++) {
            String ip = prefix + host;
            if (ip.equals(localIp)) continue;
            tasks.add(pool.submit(() -> probeHost(ip)));
        }
        pool.shutdown();
        List<DiscoveredDevice> devices = new ArrayList<>();
        for (Future<DiscoveredDevice> task : tasks) {
            try {
                DiscoveredDevice d = task.get(6, TimeUnit.SECONDS);
                if (d != null) devices.add(d);
            } catch (Exception ignored) {
            }
        }
        pool.shutdownNow();
        devices.sort((a, b) -> {
            if (a.ugreen != b.ugreen) return a.ugreen ? -1 : 1;
            return naturalCompare(a.ip, b.ip);
        });
        for (DiscoveredDevice d : devices) found.put(d.toJson());
        return new JSONObject().put("localIp", localIp).put("devices", found);
    }

    private static DiscoveredDevice probeHost(String ip) {
        boolean p9999 = tcpOpen(ip, 9999, 220);
        boolean p5005 = tcpOpen(ip, 5005, 220);
        boolean p5006 = tcpOpen(ip, 5006, 220);
        boolean p445 = tcpOpen(ip, 445, 220);
        if (!p9999 && !p5005 && !p5006 && !p445) return null;
        boolean ugreen = false;
        String label = "局域网存储 · " + ip;
        if (p9999) {
            String title = fetchTitle(ip, 9999);
            if (!TextUtils.isEmpty(title)) {
                String lower = title.toLowerCase(Locale.ROOT);
                if (lower.contains("ugreen") || lower.contains("ugos") || title.contains("绿联")) {
                    ugreen = true;
                    label = "绿联 NAS · " + ip;
                }
            } else if (p5005 || p5006 || p445) {
                ugreen = true;
                label = "绿联 NAS (UGOS) · " + ip;
            }
        }
        if (!p5005 && !p5006 && !p445) return null;
        return new DiscoveredDevice(ip, label, ugreen, p5005, p5006, p445);
    }

    private static boolean tcpOpen(String host, int port, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static String fetchTitle(String ip, int port) {
        try {
            Request req = new Request.Builder()
                    .url("http://" + ip + ":" + port + "/")
                    .header("User-Agent", "TVPro-UGREEN-Discovery")
                    .build();
            OkHttpClient shortClient = getBrowseClient().newBuilder()
                    .connectTimeout(400, TimeUnit.MILLISECONDS)
                    .readTimeout(500, TimeUnit.MILLISECONDS)
                    .build();
            try (Response resp = shortClient.newCall(req).execute()) {
                if (resp.body() == null) return "";
                byte[] bytes = resp.body().bytes();
                String body = new String(bytes, 0, Math.min(bytes.length, 4096), StandardCharsets.UTF_8);
                Matcher m = TITLE_RE.matcher(body);
                return m.find() ? m.group(1).trim() : "";
            }
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String findLocalIpv4() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback() || iface.isVirtual()) continue;
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && addr.isSiteLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    /** Test connectivity and root directory access for a UGREEN NAS config. */
    public static JSONObject testConnection(NasConfig config) throws Exception {
        List<NasEntry> entries = listRawEntries(config, "");
        int dirs = 0;
        int videos = 0;
        for (NasEntry e : entries) {
            if (e.dir) dirs++;
            else if (VIDEO_EXT.contains(extensionOf(e.name))) videos++;
        }
        return new JSONObject()
                .put("ok", true)
                .put("folders", dirs)
                .put("videos", videos)
                .put("message", "连接成功：发现 " + dirs + " 个文件夹、" + videos + " 个视频");
    }

    private static final long BROWSE_CACHE_TTL_MS = 45_000L;
    private static final class CachedBrowse {
        final long fetchedAt;
        final BrowseResult result;
        CachedBrowse(long fetchedAt, BrowseResult result) {
            this.fetchedAt = fetchedAt;
            this.result = result;
        }
    }
    private static final android.util.LruCache<String, CachedBrowse> BROWSE_CACHE = new android.util.LruCache<>(32);

    public static void invalidateBrowseCache(String nasId) {
        if (TextUtils.isEmpty(nasId)) {
            BROWSE_CACHE.evictAll();
            return;
        }
        String prefix = nasId + "|";
        for (String key : BROWSE_CACHE.snapshot().keySet()) {
            if (key.startsWith(prefix)) BROWSE_CACHE.remove(key);
        }
    }

    /** Browse a folder on UGREEN NAS and enrich video items with badges, artwork, subtitles, and proxy URLs. */
    public static BrowseResult browse(NasConfig config, String relativePath) throws Exception {
        return browse(config, relativePath, false);
    }

    public static BrowseResult browse(NasConfig config, String relativePath, boolean forceRefresh) throws Exception {
        Server.get().start();
        String normalized = normalizeRelativePath(relativePath);
        String cacheKey = config.id + "|" + config.host + ":" + config.effectivePort() + "|" + config.share + "|" + normalized;
        if (!forceRefresh) {
            CachedBrowse cached = BROWSE_CACHE.get(cacheKey);
            if (cached != null && android.os.SystemClock.elapsedRealtime() - cached.fetchedAt < BROWSE_CACHE_TTL_MS) {
                return cached.result;
            }
        }
        List<NasEntry> raw = listRawEntries(config, normalized);

        String folderPosterPath = "";
        Map<String, String> imageByBase = new HashMap<>();
        List<NasEntry> subEntries = new ArrayList<>();
        List<NasEntry> dirEntries = new ArrayList<>();
        List<NasEntry> vidEntries = new ArrayList<>();

        for (NasEntry e : raw) {
            if (e.dir) {
                dirEntries.add(e);
                continue;
            }
            String ext = extensionOf(e.name);
            if (VIDEO_EXT.contains(ext)) {
                vidEntries.add(e);
            } else if (SUB_EXT.contains(ext)) {
                subEntries.add(e);
            } else if (IMG_EXT.contains(ext)) {
                String lower = e.name.toLowerCase(Locale.ROOT);
                String base = stripExtension(lower);
                if (base.equals("poster") || base.equals("folder") || base.equals("cover")) {
                    if (TextUtils.isEmpty(folderPosterPath) || base.equals("poster")) {
                        folderPosterPath = e.path;
                    }
                } else if (base.equals("fanart") && TextUtils.isEmpty(folderPosterPath)) {
                    folderPosterPath = e.path;
                }
                imageByBase.put(base, e.path);
            }
        }

        dirEntries.sort((a, b) -> naturalCompare(a.name, b.name));
        vidEntries.sort((a, b) -> naturalCompare(a.name, b.name));
        subEntries.sort((a, b) -> naturalCompare(a.name, b.name));

        String baseAddr = Server.get().getAddress(true);
        String folderPosterUrl = TextUtils.isEmpty(folderPosterPath) ? "" : buildProxyUrl(baseAddr, "/nas/art", config.id, folderPosterPath);

        List<FolderItem> folders = new ArrayList<>(dirEntries.size());
        for (NasEntry d : dirEntries) {
            folders.add(new FolderItem(d.name, d.path, d.modified));
        }

        List<VideoItem> videos = new ArrayList<>(vidEntries.size());
        boolean singleVideo = vidEntries.size() == 1;
        for (NasEntry v : vidEntries) {
            String ext = extensionOf(v.name);
            String base = stripExtension(v.name);
            String lowerBase = base.toLowerCase(Locale.ROOT);
            String artPath = imageByBase.get(lowerBase);
            if (TextUtils.isEmpty(artPath)) artPath = imageByBase.get(lowerBase + "-poster");
            String posterUrl = !TextUtils.isEmpty(artPath)
                    ? buildProxyUrl(baseAddr, "/nas/art", config.id, artPath)
                    : folderPosterUrl;

            List<SubItem> matchedSubs = new ArrayList<>();
            for (NasEntry s : subEntries) {
                String sLower = stripExtension(s.name).toLowerCase(Locale.ROOT);
                if (singleVideo || sLower.equals(lowerBase) || sLower.startsWith(lowerBase + ".") || sLower.startsWith(lowerBase + "_") || sLower.startsWith(lowerBase + "-")) {
                    matchedSubs.add(new SubItem(
                            s.name,
                            s.path,
                            buildProxyUrl(baseAddr, "/nas/sub", config.id, s.path),
                            subtitleMime(s.name)
                    ));
                }
            }

            long[] savedProg = UgreenNasStore.getProgress(config.id, v.path);
            videos.add(new VideoItem(
                    v.name,
                    cleanDisplayTitle(base),
                    v.path,
                    v.size,
                    ext.toUpperCase(Locale.ROOT),
                    posterUrl,
                    buildProxyUrl(baseAddr, "/nas/stream", config.id, v.path),
                    savedProg[0],
                    savedProg[1],
                    extractMediaBadges(v.name, ext),
                    matchedSubs
            ));
        }

        String parentPath = parentOf(normalized);
        BrowseResult result = new BrowseResult(config, normalized, parentPath, folderPosterUrl, folders, videos);
        BROWSE_CACHE.put(cacheKey, new CachedBrowse(android.os.SystemClock.elapsedRealtime(), result));
        return result;
    }

    public static List<NasEntry> listRawEntries(NasConfig config, String relativePath) throws Exception {
        if (config.isSmb()) return listSmb(config, relativePath);
        return listWebDav(config, relativePath);
    }

    // ==================== WebDAV ====================

    private static List<NasEntry> listWebDav(NasConfig config, String relativePath) throws Exception {
        String fullPath = joinPath(config.basePath, relativePath);
        String url = buildWebDavUrl(config, fullPath, true);
        Request.Builder req = new Request.Builder()
                .url(url)
                .method("PROPFIND", RequestBody.create(PROPFIND_BODY, MediaType.parse("application/xml; charset=utf-8")))
                .header("Depth", "1")
                .header("User-Agent", "TVPro-UGREEN-WebDAV/1.0");
        addBasicAuth(req, config);
        try (Response resp = getBrowseClient().newCall(req.build()).execute()) {
            int code = resp.code();
            if (code == 401 || code == 403) {
                throw new IOException("WebDAV 账号或密码错误，请在绿联 NAS「控制面板 → 文件服务 → WebDAV」确认账号与权限");
            }
            if (code == 404) {
                throw new IOException("目录不存在，请检查绿联 NAS 起始目录路径");
            }
            if (code == 405) {
                throw new IOException("该端口未开启 WebDAV 服务（绿联默认 HTTP 5005 / HTTPS 5006）");
            }
            if (code < 200 || code >= 300) {
                throw new IOException("WebDAV 请求失败（HTTP " + code + "）");
            }
            byte[] xml = resp.body() == null ? new byte[0] : resp.body().bytes();
            return parsePropfindXml(xml, config.basePath, fullPath);
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().contains("WebDAV")) throw e;
            throw new IOException("无法连接绿联 NAS（" + config.host + ":" + config.effectivePort() + "）：" + friendlyNetError(e), e);
        }
    }

    private static List<NasEntry> parsePropfindXml(byte[] xml, String basePath, String requestedFullPath) throws Exception {
        List<NasEntry> entries = new ArrayList<>();
        String selfDecoded = normalizeComparePath(requestedFullPath);
        String baseDecoded = normalizeComparePath(basePath);

        XmlPullParser parser = Xml.newPullParser();
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
        parser.setInput(new ByteArrayInputStream(xml), "UTF-8");

        boolean inResponse = false;
        boolean inResourceType = false;
        String currentTag = null;
        String href = "";
        String displayName = "";
        String modified = "";
        long size = 0;
        boolean isDir = false;

        int event = parser.getEventType();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String name = localName(parser.getName());
                if ("response".equals(name)) {
                    inResponse = true;
                    inResourceType = false;
                    href = "";
                    displayName = "";
                    modified = "";
                    size = 0;
                    isDir = false;
                } else if (inResponse) {
                    if ("resourcetype".equals(name)) {
                        inResourceType = true;
                    } else if (inResourceType && "collection".equals(name)) {
                        isDir = true;
                    } else {
                        currentTag = name;
                    }
                }
            } else if (event == XmlPullParser.TEXT && inResponse && currentTag != null) {
                String text = parser.getText();
                if (text != null) {
                    switch (currentTag) {
                        case "href" -> href += text;
                        case "displayname" -> displayName += text;
                        case "getlastmodified" -> modified += text;
                        case "getcontentlength" -> {
                            try {
                                size = Long.parseLong(text.trim());
                            } catch (NumberFormatException ignored) {
                            }
                        }
                    }
                }
            } else if (event == XmlPullParser.END_TAG) {
                String name = localName(parser.getName());
                if ("resourcetype".equals(name)) {
                    inResourceType = false;
                } else if ("response".equals(name) && inResponse) {
                    inResponse = false;
                    String decodedPath = extractDecodedPath(href.trim());
                    String normalized = normalizeComparePath(decodedPath);
                    if (!normalized.equals(selfDecoded)) {
                        String relFromBase = stripBasePrefix(normalized, baseDecoded);
                        String entryName = lastSegment(normalized);
                        if (TextUtils.isEmpty(entryName)) entryName = displayName.trim();
                        if (!TextUtils.isEmpty(entryName) && !SKIP_NAMES.contains(entryName) && !entryName.startsWith("._")) {
                            entries.add(new NasEntry(entryName, relFromBase, isDir, size, modified.trim()));
                        }
                    }
                }
                currentTag = null;
            }
            event = parser.next();
        }
        return entries;
    }

    public static Response openWebDavStream(NasConfig config, String relativePath, String rangeHeader, boolean headOnly) throws IOException {
        String fullPath = joinPath(config.basePath, normalizeRelativePath(relativePath));
        String url = buildWebDavUrl(config, fullPath, false);
        Request.Builder req = new Request.Builder()
                .url(url)
                .header("User-Agent", "TVPro-UGREEN-WebDAV/1.0");
        if (headOnly) req.head();
        if (!TextUtils.isEmpty(rangeHeader)) req.header("Range", rangeHeader);
        addBasicAuth(req, config);
        return getStreamClient().newCall(req.build()).execute();
    }

    static void addBasicAuth(Request.Builder req, NasConfig config) {
        if (!TextUtils.isEmpty(config.username)) {
            req.header("Authorization", Credentials.basic(config.username, config.password, StandardCharsets.UTF_8));
        }
    }

    public static String buildWebDavUrl(NasConfig config, String fullPath, boolean trailingSlash) {
        String scheme = config.https ? "https" : "http";
        StringBuilder sb = new StringBuilder();
        sb.append(scheme).append("://").append(config.host).append(':').append(config.effectivePort());
        String clean = normalizeRelativePath(fullPath);
        if (TextUtils.isEmpty(clean)) {
            sb.append('/');
        } else {
            for (String seg : clean.split("/")) {
                if (seg.isEmpty()) continue;
                sb.append('/').append(encodePathSegment(seg));
            }
            if (trailingSlash) sb.append('/');
        }
        return sb.toString();
    }

    // ==================== SMB2 / SMB3 ====================

    public static final class SmbFileHandle implements AutoCloseable {
        public final SMBClient client;
        public final Connection connection;
        public final Session session;
        public final DiskShare share;
        public final File file;
        public final long length;

        private final boolean pooled;

        SmbFileHandle(SMBClient client, Connection connection, Session session, DiskShare share, File file, long length) {
            this(client, connection, session, share, file, length, false);
        }

        SmbFileHandle(SMBClient client, Connection connection, Session session, DiskShare share, File file, long length, boolean pooled) {
            this.client = client;
            this.connection = connection;
            this.session = session;
            this.share = share;
            this.file = file;
            this.length = length;
            this.pooled = pooled;
        }

        @Override
        public void close() {
            closeQuietly(file);
            if (!pooled) {
                closeQuietly(share);
                closeQuietly(session);
                closeQuietly(connection);
                closeQuietly(client);
            }
        }
    }

    private static volatile SMBClient sharedSmbClient;
    private static final java.util.concurrent.ConcurrentHashMap<String, PooledSmbShare> SMB_SHARE_POOL = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class PooledSmbShare {
        final Connection connection;
        final Session session;
        final DiskShare share;
        volatile long lastUsedMs;

        PooledSmbShare(Connection connection, Session session, DiskShare share) {
            this.connection = connection;
            this.session = session;
            this.share = share;
            this.lastUsedMs = android.os.SystemClock.elapsedRealtime();
        }

        boolean isHealthy() {
            try {
                return connection != null && connection.isConnected() && share != null && share.isConnected();
            } catch (Throwable ignored) {
                return false;
            }
        }

        void close() {
            closeQuietly(share);
            closeQuietly(session);
            closeQuietly(connection);
        }
    }

    private static SMBClient getSharedSmbClient() {
        SMBClient c = sharedSmbClient;
        if (c == null) {
            synchronized (UgreenNasClient.class) {
                c = sharedSmbClient;
                if (c == null) {
                    sharedSmbClient = c = new SMBClient(smbConfig());
                }
            }
        }
        return c;
    }

    private static String smbPoolKey(NasConfig config) {
        return config.host + ":" + config.effectivePort() + "|" + config.share + "|"
                + config.username + "|" + (config.password == null ? 0 : config.password.hashCode());
    }

    private static PooledSmbShare acquirePooledShare(NasConfig config) throws IOException {
        String key = smbPoolKey(config);
        PooledSmbShare existing = SMB_SHARE_POOL.get(key);
        if (existing != null && existing.isHealthy()) {
            existing.lastUsedMs = android.os.SystemClock.elapsedRealtime();
            return existing;
        }
        synchronized (SMB_SHARE_POOL) {
            existing = SMB_SHARE_POOL.get(key);
            if (existing != null && existing.isHealthy()) {
                existing.lastUsedMs = android.os.SystemClock.elapsedRealtime();
                return existing;
            }
            if (existing != null) {
                SMB_SHARE_POOL.remove(key, existing);
                existing.close();
            }
            Connection conn = null;
            Session session = null;
            DiskShare share = null;
            try {
                conn = getSharedSmbClient().connect(config.host, config.effectivePort());
                session = conn.authenticate(smbAuth(config));
                share = (DiskShare) session.connectShare(config.share);
                PooledSmbShare fresh = new PooledSmbShare(conn, session, share);
                SMB_SHARE_POOL.put(key, fresh);
                return fresh;
            } catch (Exception e) {
                closeQuietly(share);
                closeQuietly(session);
                closeQuietly(conn);
                if (e instanceof IOException io) throw io;
                throw new IOException(e.getMessage(), e);
            }
        }
    }

    private static void evictPooledShare(NasConfig config, PooledSmbShare broken) {
        String key = smbPoolKey(config);
        synchronized (SMB_SHARE_POOL) {
            if (SMB_SHARE_POOL.remove(key, broken)) {
                broken.close();
            }
        }
    }

    static SmbConfig smbConfig() {
        return SmbConfig.builder()
                .withReadBufferSize(1024 * 1024)
                .withWriteBufferSize(1024 * 1024)
                .withMultiProtocolNegotiate(true)
                .withDfsEnabled(false)
                .withTimeout(15, TimeUnit.SECONDS)
                .withSoTimeout(30, TimeUnit.SECONDS)
                .build();
    }

    static AuthenticationContext smbAuth(NasConfig config) {
        if (TextUtils.isEmpty(config.username)) return AuthenticationContext.anonymous();
        return new AuthenticationContext(config.username, config.password.toCharArray(), "");
    }

    private static List<NasEntry> listSmb(NasConfig config, String relativePath) throws Exception {
        if (TextUtils.isEmpty(config.share)) {
            throw new IOException("请填写绿联 NAS SMB 共享文件夹名称（如 Video / Media / home）");
        }
        String fullPath = joinPath(config.basePath, relativePath);
        String smbDir = fullPath.replace('/', '\\');
        PooledSmbShare pooled = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                pooled = acquirePooledShare(config);
                List<FileIdBothDirectoryInformation> raw = pooled.share.list(smbDir);
                List<NasEntry> entries = new ArrayList<>();
                for (FileIdBothDirectoryInformation info : raw) {
                    String name = info.getFileName();
                    if (TextUtils.isEmpty(name) || SKIP_NAMES.contains(name) || name.startsWith("._")) continue;
                    boolean isDir = EnumWithValue.EnumUtils.isSet(info.getFileAttributes(), FileAttributes.FILE_ATTRIBUTE_DIRECTORY);
                    String entryRel = TextUtils.isEmpty(relativePath) ? name : (relativePath + "/" + name);
                    entries.add(new NasEntry(name, entryRel, isDir, info.getEndOfFile(), ""));
                }
                return entries;
            } catch (SMBApiException e) {
                String status = e.getStatus() == null ? "" : e.getStatus().name();
                if (status.contains("LOGON_FAILURE") || status.contains("ACCESS_DENIED")) {
                    if (pooled != null) evictPooledShare(config, pooled);
                    throw new IOException("SMB 账号或密码错误，请检查绿联 NAS 账户与共享文件夹访问权限", e);
                }
                if (status.contains("BAD_NETWORK_NAME")) {
                    if (pooled != null) evictPooledShare(config, pooled);
                    throw new IOException("共享文件夹「" + config.share + "」不存在，请确认绿联 NAS 共享文件夹名称", e);
                }
                if (attempt == 0 && pooled != null) {
                    evictPooledShare(config, pooled);
                    continue;
                }
                throw new IOException("SMB 访问失败：" + e.getMessage(), e);
            } catch (Exception e) {
                if (pooled != null) evictPooledShare(config, pooled);
                if (attempt == 0) continue;
                throw new IOException("无法连接绿联 NAS SMB（" + config.host + ":" + config.effectivePort() + "）：" + friendlyNetError(e), e);
            }
        }
        throw new IOException("无法连接绿联 NAS SMB");
    }

    public static SmbFileHandle openSmbFile(NasConfig config, String relativePath) throws IOException {
        String fullPath = joinPath(config.basePath, normalizeRelativePath(relativePath));
        String smbPath = fullPath.replace('/', '\\');
        PooledSmbShare pooled = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            File file = null;
            try {
                pooled = acquirePooledShare(config);
                file = pooled.share.openFile(
                        smbPath,
                        EnumSet.of(AccessMask.FILE_READ_DATA, AccessMask.FILE_READ_ATTRIBUTES),
                        null,
                        SMB2ShareAccess.ALL,
                        SMB2CreateDisposition.FILE_OPEN,
                        null
                );
                long len = file.getFileInformation().getStandardInformation().getEndOfFile();
                return new SmbFileHandle(getSharedSmbClient(), pooled.connection, pooled.session, pooled.share, file, len, true);
            } catch (SMBApiException e) {
                closeQuietly(file);
                String status = e.getStatus() == null ? "" : e.getStatus().name();
                boolean fileLevelError = status.contains("OBJECT_NAME_NOT_FOUND")
                        || status.contains("OBJECT_PATH_NOT_FOUND")
                        || status.contains("ACCESS_DENIED")
                        || status.contains("SHARING_VIOLATION");
                if (fileLevelError) {
                    throw new IOException("SMB 打开文件失败：" + e.getMessage(), e);
                }
                if (pooled != null) evictPooledShare(config, pooled);
                if (attempt == 0) continue;
                throw new IOException("SMB 打开文件失败：" + e.getMessage(), e);
            } catch (Exception e) {
                closeQuietly(file);
                if (pooled != null) evictPooledShare(config, pooled);
                if (attempt == 0) continue;
                throw new IOException("SMB 打开文件失败：" + e.getMessage(), e);
            }
        }
        throw new IOException("SMB 打开文件失败");
    }

    // ==================== HTTP Clients (LAN self-signed TLS only) ====================

    static OkHttpClient getBrowseClient() {
        if (browseClient == null) {
            synchronized (UgreenNasClient.class) {
                if (browseClient == null) {
                    browseClient = buildLanHttpClient(6, 20);
                }
            }
        }
        return browseClient;
    }

    static OkHttpClient getStreamClient() {
        if (streamClient == null) {
            synchronized (UgreenNasClient.class) {
                if (streamClient == null) {
                    streamClient = buildLanHttpClient(8, 0);
                }
            }
        }
        return streamClient;
    }

    private static final okhttp3.ConnectionPool LAN_POOL = new okhttp3.ConnectionPool(16, 2, TimeUnit.MINUTES);

    private static OkHttpClient buildLanHttpClient(long connectSec, long readSec) {
        okhttp3.Dispatcher dispatcher = new okhttp3.Dispatcher();
        dispatcher.setMaxRequests(64);
        dispatcher.setMaxRequestsPerHost(16);
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectionPool(LAN_POOL)
                .connectTimeout(connectSec, TimeUnit.SECONDS)
                .readTimeout(readSec, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true);
        try {
            X509TrustManager lanTrust = new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            };
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(null, new TrustManager[]{lanTrust}, new SecureRandom());
            builder.sslSocketFactory(ssl.getSocketFactory(), lanTrust);
            builder.hostnameVerifier((hostname, session) -> isPrivateLanHost(hostname));
        } catch (Exception ignored) {
        }
        return builder.build();
    }

    public static boolean isPrivateLanHost(String host) {
        if (TextUtils.isEmpty(host)) return false;
        String h = host.toLowerCase(Locale.ROOT);
        if (h.equals("localhost") || h.equals("127.0.0.1") || h.startsWith("192.168.") || h.startsWith("10.")
                || h.endsWith(".local") || h.endsWith(".lan")) return true;
        if (h.startsWith("172.")) {
            String[] parts = h.split("\\.");
            if (parts.length >= 2) {
                try {
                    int second = Integer.parseInt(parts[1]);
                    return second >= 16 && second <= 31;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return false;
    }

    // ==================== Metadata & Path Helpers ====================

    public static String buildProxyUrl(String baseAddr, String endpoint, String nasId, String relPath) {
        String name = lastSegment(normalizeRelativePath(relPath));
        String suffix = TextUtils.isEmpty(name) ? "" : ("/" + encodePathSegment(name));
        return baseAddr + endpoint + suffix
                + "?id=" + encodeQuery(nasId)
                + "&path=" + encodeQuery(relPath);
    }

    public static List<String> extractMediaBadges(String filename, String ext) {
        List<String> badges = new ArrayList<>();
        String upper = filename.toUpperCase(Locale.ROOT);
        if (upper.contains("4320P") || upper.contains("8K")) badges.add("8K");
        else if (upper.contains("2160P") || upper.contains("4K") || upper.contains("UHD")) badges.add("4K");
        else if (upper.contains("1080P")) badges.add("1080P");
        else if (upper.contains("720P")) badges.add("720P");

        if (upper.contains("DOVI") || upper.contains("DOLBY.VISION") || upper.contains("DOLBY VISION")
                || upper.matches(".*\\bDV\\b.*")) {
            badges.add("杜比视界");
        } else if (upper.contains("HDR10+") || upper.contains("HDR10PLUS")) {
            badges.add("HDR10+");
        } else if (upper.contains("HDR")) {
            badges.add("HDR");
        }

        if (upper.contains("REMUX")) badges.add("REMUX");
        else if (upper.contains("BLURAY") || upper.contains("BLU-RAY") || upper.contains("BDRIP")) badges.add("蓝光");

        if (upper.contains("ATMOS")) badges.add("全景声");
        else if (upper.contains("TRUEHD") || upper.contains("DTS-HD") || upper.contains("DTSHD")) badges.add("无损音轨");

        if (!TextUtils.isEmpty(ext) && badges.size() < 4) badges.add(ext.toUpperCase(Locale.ROOT));
        return badges;
    }

    public static String cleanDisplayTitle(String baseName) {
        String s = baseName.replace('.', ' ').replace('_', ' ').trim();
        s = s.replaceAll("\\s+", " ");
        return TextUtils.isEmpty(s) ? baseName : s;
    }

    public static String formatSize(long bytes) {
        if (bytes <= 0) return "";
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        if (bytes >= 1024L * 1024) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        return String.format(Locale.US, "%d KB", Math.max(1, bytes / 1024));
    }

    public static String subtitleMime(String name) {
        String ext = extensionOf(name);
        return switch (ext) {
            case "srt" -> "application/x-subrip";
            case "ass", "ssa" -> "text/x-ssa";
            case "vtt" -> "text/vtt";
            default -> "application/x-subrip";
        };
    }

    public static String mediaMime(String name) {
        String ext = extensionOf(name);
        return switch (ext) {
            case "mp4", "m4v" -> "video/mp4";
            case "mkv" -> "video/x-matroska";
            case "webm" -> "video/webm";
            case "mov" -> "video/quicktime";
            case "ts", "m2ts" -> "video/mp2t";
            case "m3u8" -> "application/vnd.apple.mpegurl";
            case "m4s" -> "video/iso.segment";
            case "avi" -> "video/x-msvideo";
            case "flv" -> "video/x-flv";
            case "wmv" -> "video/x-ms-wmv";
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "webp" -> "image/webp";
            case "srt" -> "application/x-subrip";
            case "ass", "ssa" -> "text/x-ssa";
            case "vtt" -> "text/vtt";
            default -> "application/octet-stream";
        };
    }

    public static String extensionOf(String name) {
        if (TextUtils.isEmpty(name)) return "";
        int dot = name.lastIndexOf('.');
        return (dot >= 0 && dot < name.length() - 1) ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    public static String normalizeRelativePath(String path) {
        if (TextUtils.isEmpty(path)) return "";
        String cleaned = path.trim().replace('\\', '/');
        while (cleaned.startsWith("/")) cleaned = cleaned.substring(1);
        while (cleaned.endsWith("/")) cleaned = cleaned.substring(0, cleaned.length() - 1);
        return cleaned;
    }

    static String joinPath(String base, String rel) {
        String b = normalizeRelativePath(base);
        String r = normalizeRelativePath(rel);
        if (b.isEmpty()) return r;
        if (r.isEmpty()) return b;
        return b + "/" + r;
    }

    public static String parentOf(String rel) {
        if (TextUtils.isEmpty(rel)) return "";
        int slash = rel.lastIndexOf('/');
        return slash > 0 ? rel.substring(0, slash) : "";
    }

    private static String extractDecodedPath(String href) {
        String raw = href;
        try {
            if (raw.startsWith("http://") || raw.startsWith("https://")) {
                raw = URI.create(raw).getRawPath();
            }
        } catch (Exception ignored) {
        }
        try {
            return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8.name());
        } catch (Exception ignored) {
            return raw;
        }
    }

    private static String normalizeComparePath(String path) {
        return normalizeRelativePath(path);
    }

    private static String stripBasePrefix(String fullNormalized, String baseNormalized) {
        if (TextUtils.isEmpty(baseNormalized)) return fullNormalized;
        if (fullNormalized.equals(baseNormalized)) return "";
        if (fullNormalized.startsWith(baseNormalized + "/")) {
            return fullNormalized.substring(baseNormalized.length() + 1);
        }
        return fullNormalized;
    }

    private static String lastSegment(String normalized) {
        if (TextUtils.isEmpty(normalized)) return "";
        int idx = normalized.lastIndexOf('/');
        return idx >= 0 ? normalized.substring(idx + 1) : normalized;
    }

    private static String localName(String tag) {
        if (tag == null) return "";
        int colon = tag.indexOf(':');
        return (colon >= 0 ? tag.substring(colon + 1) : tag).toLowerCase(Locale.ROOT);
    }

    private static String encodePathSegment(String segment) {
        try {
            return URLEncoder.encode(segment, StandardCharsets.UTF_8.name()).replace("+", "%20");
        } catch (Exception e) {
            return segment;
        }
    }

    private static String encodeQuery(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return "";
        }
    }

    static String friendlyNetError(Throwable e) {
        String msg = e.getMessage();
        if (msg == null || msg.isEmpty()) return "网络连接超时，请确认设备在同一局域网";
        String lower = msg.toLowerCase(Locale.ROOT);
        if (lower.contains("refused")) return "端口未开放，请在绿联 NAS 控制面板开启对应文件服务";
        if (lower.contains("timeout") || lower.contains("timed out")) return "连接超时，请检查局域网 IP 是否正确";
        if (lower.contains("unreachable") || lower.contains("no route")) return "无法访问该局域网地址，请确认在同一网段";
        return msg;
    }

    public static int naturalCompare(String a, String b) {
        if (a == null) a = "";
        if (b == null) b = "";
        int ia = 0, ib = 0, la = a.length(), lb = b.length();
        while (ia < la && ib < lb) {
            char ca = a.charAt(ia), cb = b.charAt(ib);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                while (ia < la && a.charAt(ia) == '0') ia++;
                while (ib < lb && b.charAt(ib) == '0') ib++;
                int sa = ia, sb = ib;
                while (ia < la && Character.isDigit(a.charAt(ia))) ia++;
                while (ib < lb && Character.isDigit(b.charAt(ib))) ib++;
                int lenDiff = (ia - sa) - (ib - sb);
                if (lenDiff != 0) return lenDiff;
                for (int i = 0; i < ia - sa; i++) {
                    int d = a.charAt(sa + i) - b.charAt(sb + i);
                    if (d != 0) return d;
                }
            } else {
                int d = Character.toLowerCase(ca) - Character.toLowerCase(cb);
                if (d != 0) return d;
                ia++;
                ib++;
            }
        }
        return (la - ia) - (lb - ib);
    }

    static void closeQuietly(AutoCloseable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Exception ignored) {
        }
    }
}
