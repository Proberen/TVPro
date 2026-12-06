package com.fongmi.android.tv.nas;

import android.os.SystemClock;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Sub;
import com.fongmi.android.tv.nas.NasCacheStore.CacheTask;
import com.fongmi.android.tv.nas.NasCacheStore.CachedEntry;
import com.fongmi.android.tv.nas.NasCacheStore.SubSpec;
import com.fongmi.android.tv.nas.UgreenNasStore.NasConfig;
import com.fongmi.android.tv.service.NasCacheService;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Serial direct-to-NAS cache queue manager supporting BOTH direct HTTP(S) files and HLS (.m3u8 -> .ts + AES-128).
 *
 * Hard invariant: ZERO media bytes are ever written to local Android TV storage.
 * All media, posters, and subtitles stream straight from upstream HTTP(S) through bounded RAM buffers into UGREEN NAS.
 */
public final class NasCacheManager {

    private static final int MAX_COMPANION_BYTES = 4 * 1024 * 1024;
    private static final Set<String> DIRECT_VIDEO_EXT = Set.of("mp4", "mkv", "m4v", "mov", "webm", "ts", "flv", "avi");
    private static final Pattern DISPOSITION_EXT_RE = Pattern.compile("filename\\*?=(?:UTF-8''|\"?)[^\";]*\\.([a-zA-Z0-9]{2,5})", Pattern.CASE_INSENSITIVE);

    private static final NasCacheManager INSTANCE = new NasCacheManager();

    public static final class ResolvedStream {
        public final String url;
        public final Map<String, String> headers;
        public final List<SubSpec> subs;

        public ResolvedStream(String url, Map<String, String> headers, List<SubSpec> subs) {
            this.url = url == null ? "" : url;
            this.headers = headers == null ? new HashMap<>() : new HashMap<>(headers);
            this.subs = subs == null ? new ArrayList<>() : new ArrayList<>(subs);
        }
    }

    @FunctionalInterface
    public interface StreamResolver {
        ResolvedStream resolve(CacheTask task) throws Exception;
    }

    private final Object lock = new Object();
    private final List<CacheTask> tasks = new ArrayList<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tvpro-nas-cache");
        t.setDaemon(true);
        return t;
    });
    private final OkHttpClient upstreamClient;

    private volatile StreamResolver externalResolver;
    private volatile boolean workerScheduled;
    private volatile String activeTaskId;
    private volatile String abortTaskId;
    private volatile boolean abortAsPause;
    private volatile Thread workerThread;

    private NasCacheManager() {
        upstreamClient = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build();
        synchronized (lock) {
            tasks.addAll(NasCacheStore.loadTasks());
        }
    }

    public static NasCacheManager get() {
        return INSTANCE;
    }

    public void setStreamResolver(StreamResolver resolver) {
        this.externalResolver = resolver;
    }

    public void clearStreamResolver(StreamResolver resolver) {
        if (this.externalResolver == resolver) {
            this.externalResolver = null;
        }
    }

    /** Enqueue one or more episode cache tasks targeting a configured UGREEN NAS. */
    public JSONObject enqueue(List<CacheTask> incoming) throws JSONException {
        List<CacheTask> added = new ArrayList<>();
        synchronized (lock) {
            for (CacheTask t : incoming) {
                if (t == null || TextUtils.isEmpty(t.nasId)) continue;
                boolean dupActive = false;
                for (CacheTask existing : tasks) {
                    if (existing.nasId.equals(t.nasId)
                            && existing.targetDir.equals(t.targetDir)
                            && existing.episodeName.equals(t.episodeName)
                            && (NasCacheStore.STATUS_QUEUED.equals(existing.status)
                            || NasCacheStore.STATUS_RESOLVING.equals(existing.status)
                            || NasCacheStore.STATUS_DOWNLOADING.equals(existing.status))) {
                        dupActive = true;
                        break;
                    }
                }
                if (dupActive) continue;
                tasks.add(0, t);
                added.add(t);
            }
            while (tasks.size() > 60) {
                tasks.remove(tasks.size() - 1);
            }
            NasCacheStore.saveTasks(tasks);
            scheduleLocked();
        }
        JSONArray addedArr = new JSONArray();
        for (CacheTask t : added) addedArr.put(t.toClientJson());
        return snapshotJson().put("added", addedArr).put("addedCount", added.size());
    }

    public JSONObject snapshotJson() throws JSONException {
        JSONArray arr = new JSONArray();
        int activeCount = 0;
        int completedCount = 0;
        synchronized (lock) {
            for (CacheTask t : tasks) {
                arr.put(t.toClientJson());
                if (NasCacheStore.STATUS_QUEUED.equals(t.status)
                        || NasCacheStore.STATUS_RESOLVING.equals(t.status)
                        || NasCacheStore.STATUS_DOWNLOADING.equals(t.status)) {
                    activeCount++;
                } else if (NasCacheStore.STATUS_COMPLETED.equals(t.status)) {
                    completedCount++;
                }
            }
        }
        return new JSONObject()
                .put("tasks", arr)
                .put("activeCount", activeCount)
                .put("completedCount", completedCount);
    }

    public JSONObject action(String action, String taskId) throws JSONException {
        String cleanAction = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        if ("cleardone".equals(cleanAction)) {
            synchronized (lock) {
                tasks.removeIf(t -> NasCacheStore.STATUS_COMPLETED.equals(t.status)
                        || NasCacheStore.STATUS_CANCELLED.equals(t.status));
                NasCacheStore.saveTasks(tasks);
            }
            return snapshotJson();
        }
        synchronized (lock) {
            CacheTask target = findLocked(taskId);
            if (target == null) return snapshotJson();
            switch (cleanAction) {
                case "pause" -> {
                    if (taskId.equals(activeTaskId)) {
                        abortTaskId = taskId;
                        abortAsPause = true;
                        Thread wt = workerThread;
                        if (wt != null) wt.interrupt();
                    } else if (NasCacheStore.STATUS_QUEUED.equals(target.status)) {
                        target.status = NasCacheStore.STATUS_PAUSED;
                        target.speedBps = 0L;
                        target.updatedAt = System.currentTimeMillis();
                        NasCacheStore.saveTasks(tasks);
                    }
                }
                case "resume", "retry" -> {
                    if (NasCacheStore.STATUS_PAUSED.equals(target.status)
                            || NasCacheStore.STATUS_FAILED.equals(target.status)
                            || NasCacheStore.STATUS_CANCELLED.equals(target.status)) {
                        target.status = NasCacheStore.STATUS_QUEUED;
                        target.error = "";
                        target.speedBps = 0L;
                        target.updatedAt = System.currentTimeMillis();
                        NasCacheStore.saveTasks(tasks);
                        scheduleLocked();
                    }
                }
                case "cancel" -> {
                    if (taskId.equals(activeTaskId)) {
                        abortTaskId = taskId;
                        abortAsPause = false;
                        Thread wt = workerThread;
                        if (wt != null) wt.interrupt();
                    } else {
                        target.status = NasCacheStore.STATUS_CANCELLED;
                        target.speedBps = 0L;
                        target.updatedAt = System.currentTimeMillis();
                        NasCacheStore.saveTasks(tasks);
                    }
                }
                case "remove" -> {
                    if (taskId.equals(activeTaskId)) {
                        abortTaskId = taskId;
                        abortAsPause = false;
                        Thread wt = workerThread;
                        if (wt != null) wt.interrupt();
                    }
                    tasks.remove(target);
                    NasCacheStore.saveTasks(tasks);
                }
            }
        }
        return snapshotJson();
    }

    public void onNasDeleted(String nasId) {
        if (TextUtils.isEmpty(nasId)) return;
        NasCacheStore.removeIndexForNas(nasId);
        synchronized (lock) {
            for (CacheTask t : tasks) {
                if (!nasId.equals(t.nasId)) continue;
                if (t.id.equals(activeTaskId)) {
                    abortTaskId = t.id;
                    abortAsPause = false;
                    Thread wt = workerThread;
                    if (wt != null) wt.interrupt();
                } else if (NasCacheStore.STATUS_QUEUED.equals(t.status)) {
                    t.status = NasCacheStore.STATUS_CANCELLED;
                    t.error = "目标绿联 NAS 已被移除";
                }
            }
            NasCacheStore.saveTasks(tasks);
        }
    }

    private CacheTask findLocked(String id) {
        if (TextUtils.isEmpty(id)) return null;
        for (CacheTask t : tasks) {
            if (id.equals(t.id)) return t;
        }
        return null;
    }

    private CacheTask nextQueuedLocked() {
        // FIFO order: oldest queued task runs first (new tasks are added at index 0 for display).
        for (int i = tasks.size() - 1; i >= 0; i--) {
            CacheTask t = tasks.get(i);
            if (NasCacheStore.STATUS_QUEUED.equals(t.status)) return t;
        }
        return null;
    }

    private void scheduleLocked() {
        if (workerScheduled) return;
        if (nextQueuedLocked() == null) return;
        workerScheduled = true;
        worker.execute(this::runLoop);
    }

    private void runLoop() {
        workerThread = Thread.currentThread();
        try {
            while (true) {
                CacheTask task;
                synchronized (lock) {
                    task = nextQueuedLocked();
                    if (task == null) {
                        activeTaskId = null;
                        workerScheduled = false;
                        break;
                    }
                    activeTaskId = task.id;
                    if (task.id.equals(abortTaskId)) abortTaskId = null;
                }
                NasCacheService.sync(App.get(), "准备缓存：" + displayLabel(task));
                processTask(task);
                synchronized (lock) {
                    activeTaskId = null;
                    if (task.id.equals(abortTaskId)) abortTaskId = null;
                    NasCacheStore.saveTasks(tasks);
                }
            }
        } finally {
            workerThread = null;
            NasCacheService.stop(App.get());
        }
    }

    private void processTask(CacheTask task) {
        NasConfig nasConfig = UgreenNasStore.get(task.nasId);
        if (nasConfig == null) {
            markFailed(task, "目标绿联 NAS 配置不存在，请重新配置");
            return;
        }

        UgreenNasWriter.AbortCheck abortCheck = () -> {
            if (task.id.equals(abortTaskId)) {
                throw new UgreenNasWriter.TransferAbortedException(abortAsPause);
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new UgreenNasWriter.TransferAbortedException(abortAsPause);
            }
        };

        try {
            abortCheck.check();
            // Step 1: Resolve playable stream URL + headers + subs if not already pre-resolved
            if (TextUtils.isEmpty(task.mediaUrl)) {
                task.status = NasCacheStore.STATUS_RESOLVING;
                task.error = "";
                task.updatedAt = System.currentTimeMillis();
                persistQuietly();
                NasCacheService.sync(App.get(), "正在解析：" + displayLabel(task));

                ResolvedStream resolved = resolveStream(task);
                abortCheck.check();
                if (resolved == null || TextUtils.isEmpty(resolved.url)) {
                    throw new IOException("未能解析到可下载的视频直链，请切换直连或网盘线路");
                }
                task.mediaUrl = resolved.url;
                task.headers.clear();
                task.headers.putAll(resolved.headers);
                if (!resolved.subs.isEmpty()) {
                    task.subs.clear();
                    task.subs.addAll(resolved.subs);
                }
            }

            if (!task.mediaUrl.startsWith("http://") && !task.mediaUrl.startsWith("https://")) {
                throw new IOException("暂不支持该协议地址缓存，请选择 HTTP/HTTPS 直连或 M3U8 线路");
            }

            // Step 2: Ensure destination folder exists on UGREEN NAS
            String workDir = TextUtils.isEmpty(task.targetDir)
                    ? (nasConfig.cacheDir + "/" + UgreenNasWriter.sanitizeName(task.title, "未命名影片"))
                    : task.targetDir;
            task.targetDir = UgreenNasClient.normalizeRelativePath(workDir);
            UgreenNasWriter.ensureDirs(nasConfig, task.targetDir);

            String epBaseName = buildEpisodeFileBase(task.title, task.episodeName);
            String baseRelNoExt = task.targetDir + "/" + epBaseName;

            task.status = NasCacheStore.STATUS_DOWNLOADING;
            task.error = "";
            task.updatedAt = System.currentTimeMillis();
            persistQuietly();

            // Step 3: Stream directly into UGREEN NAS (HLS or Direct Single File — ZERO local temp files!)
            String finalRelPath;
            long finalSize;
            if (isLikelyHlsUrl(task.mediaUrl)) {
                task.streamType = "hls";
                HlsStreamDownloader.HlsResult res = runHlsDownload(nasConfig, task, baseRelNoExt, abortCheck);
                finalRelPath = res.finalRelPath;
                finalSize = res.totalBytes;
            } else {
                DirectResult res = runDirectOrSniffedHlsDownload(nasConfig, task, baseRelNoExt, abortCheck);
                finalRelPath = res.finalRelPath;
                finalSize = res.totalBytes;
            }

            // Step 4: Companion poster.jpg & external subtitles (best-effort, RAM -> NAS directly!)
            String posterRelPath = syncPosterToNas(nasConfig, task.targetDir, task.posterUrl, task.headers);
            syncSubtitlesToNas(nasConfig, baseRelNoExt, task.subs, task.headers);

            // Step 5: Mark completed & update local auto-hit index
            task.targetRelPath = UgreenNasClient.normalizeRelativePath(finalRelPath);
            if (finalSize > 0) {
                task.downloadedBytes = finalSize;
                if (task.totalBytes <= 0) task.totalBytes = finalSize;
            }
            task.speedBps = 0L;
            task.status = NasCacheStore.STATUS_COMPLETED;
            task.error = "";
            task.updatedAt = System.currentTimeMillis();

            NasCacheStore.recordCompleted(new CachedEntry(
                    null,
                    nasConfig.id,
                    nasConfig.name,
                    task.title,
                    task.workKey,
                    task.episodeKey,
                    task.episodeName,
                    task.targetDir,
                    task.targetRelPath,
                    posterRelPath,
                    Math.max(finalSize, task.downloadedBytes),
                    System.currentTimeMillis()
            ));
            persistQuietly();
        } catch (UgreenNasWriter.TransferAbortedException aborted) {
            Thread.interrupted(); // clear interrupt flag
            task.speedBps = 0L;
            task.status = aborted.paused ? NasCacheStore.STATUS_PAUSED : NasCacheStore.STATUS_CANCELLED;
            task.error = "";
            task.updatedAt = System.currentTimeMillis();
            if (!aborted.paused && !TextUtils.isEmpty(task.targetRelPath)) {
                UgreenNasWriter.deleteQuietly(nasConfig, task.targetRelPath + ".part");
            }
            persistQuietly();
        } catch (Exception e) {
            Thread.interrupted();
            String msg = e.getMessage();
            markFailed(task, TextUtils.isEmpty(msg) ? "缓存至绿联 NAS 失败，请重试" : msg);
        }
    }

    private HlsStreamDownloader.HlsResult runHlsDownload(NasConfig nasConfig, CacheTask task,
                                                         String baseRelNoExt,
                                                         UgreenNasWriter.AbortCheck abortCheck) throws IOException {
        SpeedMeter meter = new SpeedMeter(task);
        task.downloadedBytes = 0L;
        task.totalBytes = 0L;
        task.segmentsDone = 0;
        task.segmentsTotal = 0;
        return HlsStreamDownloader.downloadToNas(
                upstreamClient,
                nasConfig,
                task.mediaUrl,
                task.headers,
                baseRelNoExt,
                new HlsStreamDownloader.HlsProgressCallback() {
                    @Override
                    public void onPlan(int totalSegments) {
                        task.segmentsTotal = totalSegments;
                        task.updatedAt = System.currentTimeMillis();
                        NasCacheService.sync(App.get(), "缓存中：" + displayLabel(task) + " (0/" + totalSegments + ")");
                    }

                    @Override
                    public void onProgress(int segmentsDone, long deltaBytes) {
                        if (segmentsDone >= 0) task.segmentsDone = segmentsDone;
                        if (deltaBytes > 0) meter.addBytes(deltaBytes);
                        meter.maybeNotify(task);
                    }
                },
                abortCheck
        );
    }

    private static final class DirectResult {
        final String finalRelPath;
        final long totalBytes;

        DirectResult(String finalRelPath, long totalBytes) {
            this.finalRelPath = finalRelPath;
            this.totalBytes = totalBytes;
        }
    }

    private DirectResult runDirectOrSniffedHlsDownload(NasConfig nasConfig, CacheTask task,
                                                       String baseRelNoExt,
                                                       UgreenNasWriter.AbortCheck abortCheck) throws IOException {
        // Determine initial candidate extension for SMB resume probe
        String initialExt = detectExtFromUrl(task.mediaUrl);
        long resumeOffset = 0L;
        if (nasConfig.isSmb() && !TextUtils.isEmpty(task.targetRelPath) && "direct".equals(task.streamType)) {
            // If resuming an existing SMB .part, we'll inspect its exact offset inside SmbWriteSession.
            resumeOffset = Math.max(0L, task.downloadedBytes);
        }

        Request.Builder reqBuilder = buildUpstreamRequest(task.mediaUrl, task.headers);
        if (nasConfig.isSmb() && resumeOffset > 0) {
            reqBuilder.header("Range", "bytes=" + resumeOffset + "-");
        }

        try (Response resp = upstreamClient.newCall(reqBuilder.build()).execute()) {
            if (resp.code() == 416 && resumeOffset > 0) {
                // Saved offset exceeded remote size; restart cleanly from 0
                task.downloadedBytes = 0L;
                task.targetRelPath = "";
                return runDirectOrSniffedHlsDownload(nasConfig, task, baseRelNoExt, abortCheck);
            }
            if (!resp.isSuccessful() || resp.body() == null) {
                throw new IOException("视频源返回 HTTP " + resp.code() + "，请尝试切换线路后重新缓存");
            }

            String contentType = resp.header("Content-Type", "");
            String lowerCt = contentType.toLowerCase(Locale.ROOT);
            String finalUrl = resp.request().url().toString();

            if (lowerCt.contains("mpegurl") || lowerCt.contains("m3u8") || isLikelyHlsUrl(finalUrl)) {
                task.streamType = "hls";
                task.mediaUrl = finalUrl;
                resp.close();
                HlsStreamDownloader.HlsResult hls = runHlsDownload(nasConfig, task, baseRelNoExt, abortCheck);
                return new DirectResult(hls.finalRelPath, hls.totalBytes);
            }

            // Peek first 16 bytes in RAM to catch extension-less M3U8 playlists!
            PushbackInputStream peekStream = new PushbackInputStream(resp.body().byteStream(), 16);
            byte[] head = new byte[12];
            int headRead = peekStream.read(head);
            if (headRead > 0) {
                String headText = new String(head, 0, headRead, StandardCharsets.UTF_8).trim();
                if (headText.startsWith("#EXTM3U")) {
                    task.streamType = "hls";
                    task.mediaUrl = finalUrl;
                    resp.close();
                    HlsStreamDownloader.HlsResult hls = runHlsDownload(nasConfig, task, baseRelNoExt, abortCheck);
                    return new DirectResult(hls.finalRelPath, hls.totalBytes);
                }
                peekStream.unread(head, 0, headRead);
            }

            task.streamType = "direct";
            String ext = !TextUtils.isEmpty(initialExt) ? initialExt : detectExtFromResponse(finalUrl, contentType, resp.header("Content-Disposition", ""));
            String finalRelPath = baseRelNoExt + "." + ext;
            task.targetRelPath = finalRelPath;

            long contentLen = resp.body().contentLength();
            boolean gotPartial = resp.code() == 206 && resumeOffset > 0;
            long expectedTotal = gotPartial && contentLen > 0 ? (resumeOffset + contentLen) : contentLen;
            if (expectedTotal > 0) task.totalBytes = expectedTotal;

            SpeedMeter meter = new SpeedMeter(task);

            if (nasConfig.isSmb()) {
                boolean committed = false;
                try (UgreenNasWriter.SmbWriteSession session = UgreenNasWriter.openSmbWriteSession(nasConfig, finalRelPath, gotPartial)) {
                    if (gotPartial) {
                        if (session.existingLength() != resumeOffset) {
                            // Offset mismatch between recorded and actual .part; restart cleanly from 0
                            session.resetToZero();
                            task.downloadedBytes = 0L;
                            resp.close();
                            return runDirectFromZeroSmb(nasConfig, task, finalRelPath, abortCheck);
                        }
                        task.downloadedBytes = resumeOffset;
                    } else {
                        session.resetToZero();
                        task.downloadedBytes = 0L;
                    }
                    byte[] buf = new byte[UgreenNasWriter.BUFFER_SIZE];
                    int n;
                    while ((n = peekStream.read(buf)) >= 0) {
                        abortCheck.check();
                        if (n > 0) {
                            session.write(buf, 0, n);
                            meter.addBytes(n);
                            meter.maybeNotify(task);
                        }
                    }
                    session.commit();
                    committed = true;
                    return new DirectResult(finalRelPath, task.downloadedBytes);
                } finally {
                    if (!committed && !abortAsPause && task.id.equals(abortTaskId)) {
                        UgreenNasWriter.deleteQuietly(nasConfig, finalRelPath + ".part");
                    }
                }
            } else {
                task.downloadedBytes = 0L;
                long knownLen = contentLen >= 0 ? contentLen : -1L;
                String mime = UgreenNasClient.mediaMime(finalRelPath);
                UgreenNasWriter.webDavPutStreamAtomic(nasConfig, finalRelPath, knownLen, mime, sink -> {
                    UgreenNasWriter.copyToSink(peekStream, sink, delta -> {
                        meter.addBytes(delta);
                        meter.maybeNotify(task);
                    }, abortCheck);
                });
                return new DirectResult(finalRelPath, task.downloadedBytes);
            }
        }
    }

    private DirectResult runDirectFromZeroSmb(NasConfig nasConfig, CacheTask task, String finalRelPath,
                                              UgreenNasWriter.AbortCheck abortCheck) throws IOException {
        Request req = buildUpstreamRequest(task.mediaUrl, task.headers).build();
        try (Response resp = upstreamClient.newCall(req).execute()) {
            if (!resp.isSuccessful() || resp.body() == null) {
                throw new IOException("视频源返回 HTTP " + resp.code());
            }
            long len = resp.body().contentLength();
            if (len > 0) task.totalBytes = len;
            task.downloadedBytes = 0L;
            SpeedMeter meter = new SpeedMeter(task);
            try (UgreenNasWriter.SmbWriteSession session = UgreenNasWriter.openSmbWriteSession(nasConfig, finalRelPath, false)) {
                byte[] buf = new byte[UgreenNasWriter.BUFFER_SIZE];
                InputStream in = resp.body().byteStream();
                int n;
                while ((n = in.read(buf)) >= 0) {
                    abortCheck.check();
                    if (n > 0) {
                        session.write(buf, 0, n);
                        meter.addBytes(n);
                        meter.maybeNotify(task);
                    }
                }
                session.commit();
                return new DirectResult(finalRelPath, task.downloadedBytes);
            }
        }
    }

    private ResolvedStream resolveStream(CacheTask task) throws Exception {
        StreamResolver ext = externalResolver;
        if (ext != null) {
            return ext.resolve(task);
        }
        // Fallback: try direct SiteApi resolution if site is currently loaded in VodConfig
        if (!TextUtils.isEmpty(task.siteKey) && !TextUtils.isEmpty(task.rawEpisodeUrl)) {
            Site site = VodConfig.get().getSite(task.siteKey);
            if (site != null && !site.isEmpty()) {
                Result res = SiteApi.playerContent(task.siteKey, task.flag, task.rawEpisodeUrl);
                return fromPlayerResult(res);
            }
        }
        if (task.rawEpisodeUrl.startsWith("http://") || task.rawEpisodeUrl.startsWith("https://")) {
            return new ResolvedStream(task.rawEpisodeUrl, task.headers, task.subs);
        }
        throw new IOException("请返回详情页重新选择线路后再缓存");
    }

    public static ResolvedStream fromPlayerResult(Result res) throws IOException {
        if (res == null) throw new IOException("站点未返回播放地址");
        String url = res.getRealUrl();
        if (TextUtils.isEmpty(url)) {
            throw new IOException("未能获取视频地址，请切换其他线路");
        }
        if (res.needParse() && !isDirectOrHlsMediaUrl(url)) {
            throw new IOException("该线路需要网页嗅探解析，暂不支持直接缓存至 NAS，请切换直连或网盘线路");
        }
        List<SubSpec> subs = new ArrayList<>();
        for (Sub s : res.getSubs()) {
            if (s != null && !TextUtils.isEmpty(s.getUrl()) && s.getUrl().startsWith("http")) {
                subs.add(new SubSpec(s.getName(), s.getUrl(), s.getFormat()));
            }
        }
        return new ResolvedStream(url, res.getHeader(), subs);
    }

    private static boolean isDirectOrHlsMediaUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false;
        String lower = stripQuery(url).toLowerCase(Locale.ROOT);
        return lower.endsWith(".m3u8") || lower.endsWith(".mp4") || lower.endsWith(".mkv")
                || lower.endsWith(".mov") || lower.endsWith(".ts") || lower.endsWith(".webm")
                || lower.endsWith(".flv") || lower.endsWith(".m4v");
    }

    private String syncPosterToNas(NasConfig nasConfig, String targetDir, String posterUrl, Map<String, String> headers) {
        if (TextUtils.isEmpty(posterUrl) || (!posterUrl.startsWith("http://") && !posterUrl.startsWith("https://"))) {
            return "";
        }
        String posterRel = targetDir + "/poster.jpg";
        try {
            if (UgreenNasWriter.exists(nasConfig, posterRel)) return posterRel;
            byte[] img = fetchBoundedBytes(posterUrl, headers, MAX_COMPANION_BYTES);
            if (img != null && img.length > 256) {
                UgreenNasWriter.putBytes(nasConfig, posterRel, img, "image/jpeg");
                return posterRel;
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private void syncSubtitlesToNas(NasConfig nasConfig, String baseRelNoExt, List<SubSpec> subs, Map<String, String> headers) {
        if (subs == null || subs.isEmpty()) return;
        int idx = 0;
        for (SubSpec sub : subs) {
            if (sub == null || TextUtils.isEmpty(sub.url) || (!sub.url.startsWith("http://") && !sub.url.startsWith("https://"))) {
                continue;
            }
            try {
                byte[] data = fetchBoundedBytes(sub.url, headers, MAX_COMPANION_BYTES);
                if (data == null || data.length == 0) continue;
                String ext = detectSubtitleExt(sub);
                String suffix = idx == 0 ? "" : ("." + idx);
                String rel = baseRelNoExt + suffix + "." + ext;
                UgreenNasWriter.putBytes(nasConfig, rel, data, UgreenNasClient.subtitleMime(rel));
                idx++;
                if (idx >= 3) break;
            } catch (Exception ignored) {
            }
        }
    }

    private byte[] fetchBoundedBytes(String url, Map<String, String> headers, int maxBytes) throws IOException {
        Request req = buildUpstreamRequest(url, headers).build();
        try (Response resp = upstreamClient.newCall(req).execute()) {
            if (!resp.isSuccessful() || resp.body() == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            InputStream in = resp.body().byteStream();
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (bos.size() + n > maxBytes) return null;
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    private void markFailed(CacheTask task, String message) {
        task.status = NasCacheStore.STATUS_FAILED;
        task.speedBps = 0L;
        task.error = message;
        task.updatedAt = System.currentTimeMillis();
        persistQuietly();
    }

    private void persistQuietly() {
        synchronized (lock) {
            NasCacheStore.saveTasks(tasks);
        }
    }

    private static final class SpeedMeter {
        private final CacheTask task;
        private long windowStart = SystemClock.elapsedRealtime();
        private long windowBytes = 0L;
        private long lastNotifyAt = 0L;

        SpeedMeter(CacheTask task) {
            this.task = task;
        }

        void addBytes(long delta) {
            task.downloadedBytes += delta;
            windowBytes += delta;
            long now = SystemClock.elapsedRealtime();
            long elapsed = now - windowStart;
            if (elapsed >= 700L) {
                task.speedBps = (windowBytes * 1000L) / Math.max(1L, elapsed);
                task.updatedAt = System.currentTimeMillis();
                windowStart = now;
                windowBytes = 0L;
            }
        }

        void maybeNotify(CacheTask task) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastNotifyAt < 1500L) return;
            lastNotifyAt = now;
            String stat = task.segmentsTotal > 0
                    ? (task.segmentsDone + "/" + task.segmentsTotal + " · " + NasCacheStore.formatSpeed(task.speedBps))
                    : (task.progressPct() + "% · " + NasCacheStore.formatSpeed(task.speedBps));
            NasCacheService.sync(App.get(), "缓存中：" + displayLabel(task) + " (" + stat + ")");
        }
    }

    private static String displayLabel(CacheTask task) {
        if (TextUtils.isEmpty(task.episodeName) || task.episodeName.equals(task.title)) {
            return task.title;
        }
        return task.title + " · " + task.episodeName;
    }

    private static String buildEpisodeFileBase(String title, String episodeName) {
        String cleanEp = UgreenNasWriter.sanitizeName(episodeName, "");
        String cleanTitle = UgreenNasWriter.sanitizeName(title, "未命名影片");
        if (TextUtils.isEmpty(cleanEp) || "正片".equals(cleanEp) || "播放".equals(cleanEp) || "HD".equalsIgnoreCase(cleanEp)) {
            return cleanTitle;
        }
        return cleanEp;
    }

    private static Request.Builder buildUpstreamRequest(String url, Map<String, String> headers) {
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

    private static boolean isLikelyHlsUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String path = stripQuery(url).toLowerCase(Locale.ROOT);
        return path.endsWith(".m3u8") || path.contains(".m3u8/");
    }

    private static String stripQuery(String url) {
        try {
            String path = URI.create(url).getPath();
            return path == null ? url : path;
        } catch (Exception ignored) {
            int q = url.indexOf('?');
            return q >= 0 ? url.substring(0, q) : url;
        }
    }

    private static String detectExtFromUrl(String url) {
        String path = stripQuery(url);
        String ext = UgreenNasClient.extensionOf(path);
        return DIRECT_VIDEO_EXT.contains(ext) ? ext : "";
    }

    private static String detectExtFromResponse(String url, String contentType, String disposition) {
        String fromUrl = detectExtFromUrl(url);
        if (!TextUtils.isEmpty(fromUrl)) return fromUrl;
        if (!TextUtils.isEmpty(disposition)) {
            Matcher m = DISPOSITION_EXT_RE.matcher(disposition);
            if (m.find()) {
                String ext = m.group(1).toLowerCase(Locale.ROOT);
                if (DIRECT_VIDEO_EXT.contains(ext)) return ext;
            }
        }
        String ct = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (ct.contains("matroska")) return "mkv";
        if (ct.contains("quicktime")) return "mov";
        if (ct.contains("webm")) return "webm";
        if (ct.contains("mp2t")) return "ts";
        if (ct.contains("x-flv")) return "flv";
        return "mp4";
    }

    private static String detectSubtitleExt(SubSpec sub) {
        String urlExt = UgreenNasClient.extensionOf(stripQuery(sub.url));
        if (Set.of("srt", "ass", "ssa", "vtt").contains(urlExt)) return urlExt;
        String mime = sub.mime == null ? "" : sub.mime.toLowerCase(Locale.ROOT);
        if (mime.contains("vtt")) return "vtt";
        if (mime.contains("ssa") || mime.contains("ass")) return "ass";
        return "srt";
    }
}
