package com.fongmi.android.tv.guanying;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.system.Os;

import androidx.core.content.FileProvider;

import com.fongmi.android.tv.update.UpdateHttp;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.ByteString;

/** Public TVPro releases. The bridge receives display state and cannot supply a path or URL. */
public final class GuanyingReleaseUpdates {
    private static final String LATEST = "https://api.github.com/repos/Proberen/TVPro/releases/latest";
    private static final String DOWNLOAD_BASE = "https://github.com/Proberen/TVPro/releases/download/";
    private static final long MAX_APK = 512L * 1024 * 1024;
    private static final int MAX_METADATA = 1024 * 1024;
    private static final int MAX_REDIRECTS = 3;
    private static final int MAX_VERSION_LENGTH = 255 - "TVPro--android-tv-armeabi-v7a.apk".length();
    private static final Set<String> DOWNLOAD_HOSTS = Set.of("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com");
    private static final Pattern VERSION = Pattern.compile("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)(?:\\+[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?");
    private static final Pattern DIGEST = Pattern.compile("sha256:([0-9a-fA-F]{64})");

    // Activity recreation must see the same transfer and cannot start a second writer.
    private static final Object LOCK = new Object();
    private static String state = "idle";
    private static String message = "";
    private static Release offer;
    private static boolean published;
    private static long nextAutoCheck;
    private static volatile int progress;
    private static volatile boolean cancelRequested;
    private static Call downloadCall;
    private final Context context;
    private final Call.Factory network;

    public GuanyingReleaseUpdates(Context context) {
        this(context, request -> Network.CLIENT.newCall(request));
    }

    GuanyingReleaseUpdates(Context context, Call.Factory network) {
        this.context = context.getApplicationContext();
        this.network = network;
    }

    private static final class Network {
        static final OkHttpClient CLIENT = UpdateHttp.client().newBuilder()
                .followRedirects(false).followSslRedirects(false).build();
    }

    static final class Release {
        final String version, notes, url, sha256;
        final long size;

        Release(String version, String notes, String url, String sha256, long size) {
            this.version = version;
            this.notes = notes;
            this.url = url;
            this.sha256 = sha256;
            this.size = size;
        }
    }

    /** Only these messages are suitable for display. Transport exceptions can include signed URLs. */
    private static final class UpdateFailure extends IOException {
        UpdateFailure(String message) {
            super(message);
        }
    }

    public static final class InstallPermissionRequiredException extends SecurityException {
        private InstallPermissionRequiredException() {
            super("请在系统设置中允许 TVPro 安装未知应用，返回后再次点击安装");
        }
    }

    /** A background bridge call returns the completed check. A main-thread call schedules it. */
    public JSONObject check(boolean force) {
        synchronized (LOCK) {
            if (state.equals("checking") || state.equals("downloading")
                    || !force && SystemClock.elapsedRealtime() < nextAutoCheck) return snapshot();
            setState("checking", "正在检查 TVPro 更新");
            if (Looper.myLooper() == Looper.getMainLooper()) {
                new Thread(this::checkLatest, "TVPro-check").start();
                return snapshot();
            }
        }
        return checkLatest();
    }

    private JSONObject checkLatest() {
        try {
            Release latest = fetchLatest();
            boolean newer = latest != null && compareVersions(latest.version, installed(0).versionName) > 0;
            File directory = cacheDirectory();
            pruneCache(directory, newer ? latest.sha256 + ".apk" : "");
            boolean ready = newer && hasCachedApk(directory, latest);
            synchronized (LOCK) {
                offer = newer ? latest : null;
                published = latest != null;
                nextAutoCheck = SystemClock.elapsedRealtime() + TimeUnit.HOURS.toMillis(6);
                progress = ready ? 100 : 0;
                if (ready) setState("ready", "更新已下载，可以安装");
                else if (newer) setState("available", "发现 TVPro 新版本");
                else setState("current", published ? "当前已是最新版本" : "GitHub 暂未发布 TVPro 正式版");
                return snapshot();
            }
        } catch (Exception e) {
            synchronized (LOCK) {
                offer = null;
                published = false;
                progress = 0;
                nextAutoCheck = SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(1);
                setState("error", displayError(e, "无法检查 TVPro 更新，请检查网络后重试"));
                return snapshot();
            }
        }
    }

    public JSONObject status() {
        synchronized (LOCK) {
            return snapshot();
        }
    }

    private static void setState(String value, String text) {
        state = value;
        message = text;
    }

    private static JSONObject snapshot() {
        try {
            return new JSONObject().put("state", state).put("available", offer != null)
                    .put("version", offer == null ? "" : offer.version).put("notes", offer == null ? "" : offer.notes)
                    .put("size", offer == null ? 0L : offer.size).put("published", published)
                    .put("progress", progress).put("message", message);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String displayError(Exception e, String fallback) {
        if (e instanceof UpdateFailure) return e.getMessage();
        if (e instanceof InterruptedIOException) return "请求超时，请稍后重试";
        return fallback;
    }

    private Release fetchLatest() throws IOException {
        Request request = request(LATEST, "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28").build();
        Call call = network.newCall(request);
        call.timeout().timeout(20, TimeUnit.SECONDS);
        try (Response response = call.execute()) {
            int code = response.code();
            if (code == 404) return null;
            if (code == 403 || code == 429) throw new UpdateFailure("GitHub 暂时限制检查，请稍后重试");
            if (code != 200) throw new UpdateFailure("GitHub 版本查询失败（HTTP " + code + "）");
            ResponseBody body = response.body();
            if (body == null || body.contentLength() > MAX_METADATA) throw new UpdateFailure("GitHub 版本信息大小异常");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            InputStream input = body.byteStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = input.read(buffer)) != -1;) {
                if (bytes.size() + n > MAX_METADATA) throw new UpdateFailure("GitHub 版本信息过大");
                bytes.write(buffer, 0, n);
            }
            try {
                return parseRelease(new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8)));
            } catch (JSONException e) {
                throw new UpdateFailure("GitHub 版本信息格式错误");
            }
        }
    }

    private static Request.Builder request(String url, String accept) {
        return new Request.Builder().url(url).header("User-Agent", "TVPro-Updates/1")
                .header("Accept", accept).header("Cache-Control", "no-cache");
    }

    static Release parseRelease(JSONObject data) throws IOException {
        return parseRelease(data, Build.SUPPORTED_ABIS);
    }

    static Release parseRelease(JSONObject data, String[] supportedAbis) throws IOException {
        if (!Boolean.FALSE.equals(data.opt("draft")) || !Boolean.FALSE.equals(data.opt("prerelease"))
                || text(data, "published_at").isEmpty()) throw new UpdateFailure("此版本尚未正式发布");
        String tag = text(data, "tag_name");
        String version = tag.startsWith("v") ? tag.substring(1) : tag;
        if (version.length() > MAX_VERSION_LENGTH || !VERSION.matcher(version).matches()) throw new UpdateFailure("正式版标签的版本号无效");
        JSONArray assets = data.optJSONArray("assets");
        String filename = null;
        JSONObject match = null;
        for (String candidate : candidateFilenames(version, supportedAbis)) {
            JSONObject found = findSingleAsset(assets, candidate);
            if (found != null) {
                filename = candidate;
                match = found;
                break;
            }
        }
        if (match == null || !"uploaded".equals(match.opt("state"))) throw new UpdateFailure("正式版缺少已上传的 TVPro 电视安装包");
        String url = text(match, "browser_download_url");
        String exact = DOWNLOAD_BASE + tag + "/" + filename;
        if (!url.equals(exact) && !url.equals(exact.replace("+", "%2B"))) throw new UpdateFailure("安装包地址与 TVPro 仓库或版本不符");
        Object size = match.opt("size");
        if (!(size instanceof Integer || size instanceof Long)) throw new UpdateFailure("安装包大小无效");
        long bytes = ((Number) size).longValue();
        if (bytes <= 0 || bytes > MAX_APK) throw new UpdateFailure("安装包大小超出允许范围（最大 512 MiB）");
        Matcher digest = DIGEST.matcher(text(match, "digest"));
        if (!digest.matches()) throw new UpdateFailure("安装包缺少有效的 GitHub SHA-256 摘要，无法下载");
        return new Release(version, shortNotes(text(data, "body")), url, digest.group(1).toLowerCase(Locale.ROOT), bytes);
    }

    private static java.util.List<String> candidateFilenames(String version, String[] supportedAbis) {
        java.util.ArrayList<String> candidates = new java.util.ArrayList<>(3);
        String preferredAbi = preferredAbi(supportedAbis);
        if (preferredAbi != null) candidates.add("TVPro-" + version + "-android-tv-" + preferredAbi + ".apk");
        candidates.add("TVPro-" + version + "-android-tv.apk");
        return candidates;
    }

    private static String preferredAbi(String[] supportedAbis) {
        if (supportedAbis == null) return null;
        boolean hasArm64 = false;
        boolean hasArm32 = false;
        for (String abi : supportedAbis) {
            if ("arm64-v8a".equals(abi)) hasArm64 = true;
            else if ("armeabi-v7a".equals(abi)) hasArm32 = true;
        }
        if (hasArm64) return "arm64-v8a";
        if (hasArm32) return "armeabi-v7a";
        return null;
    }

    private static JSONObject findSingleAsset(JSONArray assets, String filename) throws IOException {
        JSONObject match = null;
        for (int i = 0; assets != null && i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null || !filename.equals(asset.opt("name"))) continue;
            if (match != null) throw new UpdateFailure("同一版本存在多个同名 TVPro 安装包");
            match = asset;
        }
        return match;
    }

    private static String text(JSONObject data, String key) {
        Object value = data.opt(key);
        return value instanceof String ? (String) value : "";
    }

    private static String shortNotes(String body) {
        String notes = body.substring(0, Math.min(body.length(), 4096)).replaceAll("<[^>]*>|[<>]", "")
                .replaceAll("\\[([^\\]\\r\\n]+)\\]\\([^)]*\\)", "$1").replaceAll("(?i)[a-z][a-z0-9+.-]*://\\S+", "")
                .replaceAll("[\\s\\p{Cntrl}\\p{Cf}]+", " ").trim();
        return notes.codePointCount(0, notes.length()) > 400 ? notes.substring(0, notes.offsetByCodePoints(0, 400)) + "…" : notes;
    }

    static int compareVersions(String left, String right) throws IOException {
        Matcher a = VERSION.matcher(left == null ? "" : left);
        Matcher b = VERSION.matcher(right == null ? "" : right);
        if (!a.matches() || !b.matches()) throw new UpdateFailure("无法识别 TVPro 正式版版本号");
        for (int i = 1; i <= 3; i++) {
            String x = a.group(i), y = b.group(i);
            int order = Integer.compare(x.length(), y.length());
            if (order == 0) order = x.compareTo(y);
            if (order != 0) return order;
        }
        return 0;
    }

    public JSONObject download() {
        synchronized (LOCK) {
            if (offer == null || state.equals("checking") || state.equals("downloading") || state.equals("ready")) return snapshot();
            Release release = offer;
            cancelRequested = false;
            progress = 0;
            setState("downloading", "正在下载 TVPro 更新");
            new Thread(() -> downloadRelease(release), "TVPro-download").start();
            return snapshot();
        }
    }

    public JSONObject cancel() {
        synchronized (LOCK) {
            if (state.equals("downloading")) {
                cancelRequested = true;
                if (downloadCall != null) downloadCall.cancel();
                message = "正在取消下载";
            }
            return snapshot();
        }
    }

    private void downloadRelease(Release release) {
        File partial = null;
        try {
            File directory = cacheDirectory();
            if (!directory.isDirectory() && !directory.mkdir()) throw new UpdateFailure("无法创建更新缓存目录");
            partial = cacheFile(directory, "pending.apk");
            File target = cacheFile(directory, release.sha256 + ".apk");
            try (FileOutputStream output = new FileOutputStream(partial)) {
                fetchApk(release, output);
                output.getFD().sync();
            }
            requireActive();
            verifyArchive(partial, release);
            synchronized (LOCK) {
                requireActive();
                Os.rename(partial.getPath(), target.getPath());
                downloadCall = null;
                progress = 100;
                setState("ready", "更新已下载，可以安装");
            }
        } catch (Exception e) {
            // Finish cleanup before permitting a retry to open the same staging file.
            boolean cleaned = partial == null || !partial.exists() || partial.delete();
            synchronized (LOCK) {
                downloadCall = null;
                progress = 0;
                if (!cleaned) setState("error", "无法清理未完成的下载，请检查缓存空间");
                else if (cancelRequested) setState("available", "已取消下载");
                else setState("error", displayError(e, "更新下载失败，请检查网络和存储空间后重试"));
            }
        }
    }

    private static void requireActive() throws IOException {
        if (cancelRequested) throw new UpdateFailure("已取消下载");
    }

    private void fetchApk(Release release, OutputStream output) throws IOException {
        URI url = URI.create(release.url);
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(15);
        for (int redirects = 0; ; redirects++) {
            Call call = network.newCall(request(url.toASCIIString(), "application/octet-stream")
                    .header("Accept-Encoding", "identity").build());
            call.timeout().deadlineNanoTime(deadline);
            synchronized (LOCK) {
                requireActive();
                downloadCall = call;
            }
            try (Response response = call.execute()) {
                if (response.isRedirect()) {
                    if (redirects >= MAX_REDIRECTS) throw new UpdateFailure("安装包下载跳转过多");
                    url = redirect(url, response.header("Location"));
                    continue;
                }
                if (response.code() != 200) throw new UpdateFailure("安装包下载失败（HTTP " + response.code() + "）");
                ResponseBody body = response.body();
                if (body == null || body.contentLength() != -1 && body.contentLength() != release.size)
                    throw new UpdateFailure("安装包响应长度与发布信息不符");
                copyVerified(body.byteStream(), output, release);
                return;
            }
        }
    }

    static URI redirect(URI from, String location) throws IOException {
        if (location != null && !location.isEmpty() && location.length() <= 8192) {
            try {
                URI to = from.resolve(new URI(location));
                String host = to.getHost();
                if ("https".equalsIgnoreCase(to.getScheme()) && to.getRawUserInfo() == null && to.getRawFragment() == null
                        && (to.getPort() == -1 || to.getPort() == 443) && host != null
                        && DOWNLOAD_HOSTS.contains(host.toLowerCase(Locale.ROOT))) return to;
            } catch (URISyntaxException ignored) {
                // The raw Location can contain a signed URL; never expose it in an error.
            }
        }
        throw new UpdateFailure("安装包下载跳转地址不受支持");
    }

    /** A null output verifies an existing private APK without updating download state. */
    static void copyVerified(InputStream input, OutputStream output, Release release) throws IOException {
        MessageDigest hash;
        try {
            hash = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        for (int n; (n = input.read(buffer)) != -1;) {
            total += n;
            if (total > release.size) throw new UpdateFailure("安装包超出发布大小");
            hash.update(buffer, 0, n);
            if (output != null) {
                requireActive();
                output.write(buffer, 0, n);
                progress = (int) Math.min(99, total * 100 / release.size);
            }
        }
        if (total != release.size) throw new UpdateFailure("安装包下载不完整");
        if (!release.sha256.equals(ByteString.of(hash.digest()).hex())) throw new UpdateFailure("安装包 SHA-256 摘要校验失败");
    }

    private File cacheDirectory() throws IOException {
        return cacheFile(context.getCacheDir().getCanonicalFile(), "tvpro-updates");
    }

    private static File cacheFile(File parent, String name) throws IOException {
        File file = new File(parent, name);
        if (!file.equals(file.getCanonicalFile())) throw new UpdateFailure("更新缓存路径无效");
        return file;
    }

    // A completed check owns this private directory while no download can be writing to it.
    private static void pruneCache(File directory, String keep) {
        File[] obsolete = directory.listFiles((dir, name) -> name.equals("pending.apk")
                || !name.equals(keep) && name.matches("[0-9a-f]{64}\\.apk"));
        if (obsolete != null) for (File file : obsolete) file.delete();
    }

    private boolean hasCachedApk(File directory, Release release) throws IOException {
        File file = cacheFile(directory, release.sha256 + ".apk");
        if (!file.exists()) return false;
        try {
            verifyCachedApk(file, release);
            return true;
        } catch (UpdateFailure invalid) {
            if (!file.delete()) throw new UpdateFailure("无法清理无效的更新缓存");
            return false;
        }
    }

    private void verifyCachedApk(File file, Release release) throws IOException {
        if (!file.isFile() || file.length() != release.size) throw new UpdateFailure("安装包缺失或不完整，请重新下载");
        try (InputStream input = new FileInputStream(file)) {
            copyVerified(input, null, release);
        }
        verifyArchive(file, release);
    }

    /** Call off the UI thread. Only the caller launches the returned system confirmation UI. */
    public Intent installIntent() throws IOException {
        Release release;
        synchronized (LOCK) {
            if (!state.equals("ready") || offer == null) throw new UpdateFailure("请先下载并校验 TVPro 更新");
            release = offer;
        }
        File file;
        try {
            file = cacheFile(cacheDirectory(), release.sha256 + ".apk");
            verifyCachedApk(file, release);
        } catch (Exception e) {
            String reason = displayError(e, "无法验证更新缓存，请重新下载");
            synchronized (LOCK) {
                if (offer == release && state.equals("ready")) {
                    progress = 0;
                    setState("error", reason);
                }
            }
            throw new UpdateFailure(reason);
        }
        synchronized (LOCK) {
            if (offer != release || !state.equals("ready")) throw new UpdateFailure("更新状态已改变，请重新选择安装");
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.getPackageManager().canRequestPackageInstalls())
            throw new InstallPermissionRequiredException();
        Uri uri;
        try {
            uri = FileProvider.getUriForFile(context, context.getPackageName() + ".provider", file);
        } catch (IllegalArgumentException e) {
            throw new UpdateFailure("系统未能读取 TVPro 安装包");
        }
        Intent intent = new Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(uri, "application/vnd.android.package-archive");
        intent.setClipData(ClipData.newRawUri("TVPro", uri));
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            return systemActivity(intent, true);
        } catch (ActivityNotFoundException missing) {
            return systemActivity(intent.setAction(Intent.ACTION_VIEW), true);
        }
    }

    public Intent permissionIntent() {
        Intent intent = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", context.getPackageName(), null))
                : new Intent(Settings.ACTION_SECURITY_SETTINGS);
        return systemActivity(intent, false);
    }

    private Intent systemActivity(Intent intent, boolean installer) {
        PackageManager manager = context.getPackageManager();
        for (ResolveInfo result : manager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY | PackageManager.MATCH_SYSTEM_ONLY)) {
            ActivityInfo activity = result.activityInfo;
            if (activity != null && activity.exported && (!installer || manager.checkPermission(Manifest.permission.INSTALL_PACKAGES,
                    activity.packageName) == PackageManager.PERMISSION_GRANTED)) return intent.setClassName(activity.packageName, activity.name);
        }
        throw new ActivityNotFoundException(installer ? "找不到支持此安装包的系统安装器" : "找不到系统安装权限设置");
    }

    private PackageInfo installed(int flags) throws IOException {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), flags);
        } catch (PackageManager.NameNotFoundException e) {
            throw new UpdateFailure("无法读取当前 TVPro 版本");
        }
    }

    private void verifyArchive(File file, Release release) throws IOException {
        int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo archive = context.getPackageManager().getPackageArchiveInfo(file.getPath(), flags);
        validateUpgrade(installed(flags), archive, release.version);
    }

    @SuppressWarnings("deprecation")
    static void validateUpgrade(PackageInfo installed, PackageInfo apk, String version) throws IOException {
        if (apk == null || !installed.packageName.equals(apk.packageName)) throw new UpdateFailure("安装包与当前 TVPro 包名不符");
        if (!version.equals(apk.versionName) || compareVersions(version, installed.versionName) <= 0)
            throw new UpdateFailure("安装包版本与正式版或当前版本不符");
        boolean modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P;
        long currentCode = modern ? installed.getLongVersionCode() : installed.versionCode;
        long nextCode = modern ? apk.getLongVersionCode() : apk.versionCode;
        if (nextCode <= currentCode) throw new UpdateFailure("安装包 versionCode 未高于当前版本");
        boolean signed;
        if (modern) {
            signed = installed.signingInfo != null && apk.signingInfo != null && matchesSigners(installed.signingInfo.getApkContentsSigners(),
                    apk.signingInfo.getApkContentsSigners(), apk.signingInfo.getSigningCertificateHistory());
        } else {
            signed = matchesSigners(installed.signatures, apk.signatures, null);
        }
        if (!signed) throw new UpdateFailure("安装包签名与当前 TVPro 不兼容，无法升级");
    }

    static boolean matchesSigners(Signature[] current, Signature[] next, Signature[] nextHistory) {
        if (current == null || next == null || current.length == 0 || next.length == 0) return false;
        HashSet<Signature> a = new HashSet<>(Arrays.asList(current)), b = new HashSet<>(Arrays.asList(next));
        if (a.size() != current.length || b.size() != next.length || a.contains(null) || b.contains(null)) return false;
        if (a.equals(b)) return true;
        // Only the candidate's platform-verified forward lineage may authorize rotation.
        return current.length == 1 && next.length == 1 && nextHistory != null && nextHistory.length > 1
                && next[0].equals(nextHistory[nextHistory.length - 1]) && Arrays.asList(nextHistory).contains(current[0]);
    }
}
