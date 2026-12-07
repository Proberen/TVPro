package com.fongmi.android.tv.guanying;

import android.os.SystemClock;
import android.util.LruCache;

import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.setting.SiteHealthStore;
import com.github.catvod.utils.Trans;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Incremental work per open detail. The bridge polls snapshots without waiting for any site. */
final class DetailDiscovery {
    private static final int INITIAL_SITE_BUDGET = 12;
    private static final int FALLBACK_BATCH_SIZE = 16;
    private static final Pattern HIGH_QUALITY_SITE = Pattern.compile("(?i).*(?:4k|2160|原画|原畫|蓝光|藍光|臻彩|hdr|杜比).*");
    private static final Pattern FAST_DIRECT_SITE = Pattern.compile(".*(?:直连|直鏈|秒播|闪电|虎斑|立播).*");
    private static final Pattern VERIFIED_HEIGHT = Pattern.compile("(\\d{3,5})\\s*p\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern VERIFIED_4K = Pattern.compile("4k", Pattern.CASE_INSENSITIVE);
    private final GuanyingCatalog catalog;
    private final ThreadPoolExecutor manifests = pool(4, 64), firstHttp = pool(4, 64), http = pool(8, 512), plugins = pool(6, 256);
    private final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1);
    private record Cached(long at, List<Row> rows) {}
    private final LruCache<String, Cached> cache = new LruCache<>(8);
    private Query active, drawer;
    private Runnable onDrawerChanged;
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean notifyPending;
    private long notifyScheduledAt;
    private volatile boolean inNativeScreen;
    private long latestOrder;
    private boolean closed;
    private final Runnable notifyTask = this::dispatchNotifications;

    private void dispatchNotifications() {
        String id;
        Runnable listener;
        synchronized (this) {
            notifyPending = false;
            notifyScheduledAt = 0L;
            if (closed) return;
            long now = SystemClock.elapsedRealtime();
            if (active != null) active.lastDispatchedAt = now;
            if (drawer != null) drawer.lastDispatchedAt = now;
            id = !inNativeScreen && active != null ? active.id : null;
            listener = onDrawerChanged;
        }
        if (id != null) catalog.linesChanged(id);
        if (listener != null) listener.run();
    }

    private static ThreadPoolExecutor pool(int limit, int queue) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(limit, limit, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(queue));
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    DetailDiscovery(GuanyingCatalog catalog) {
        this.catalog = catalog;
        timers.setRemoveOnCancelPolicy(true);
    }

    private record Target(GuanyingCatalog.Provider source, Site site, SiteApi.CatalogReader reader,
                          GuanyingCatalog.Session owner) {
        String siteKey() { return site == null ? "" : site.getKey(); }
    }

    private static final class Row {
        final Target target;
        final String vodId, flag, action;
        volatile JSONObject json;
        volatile String wireJson;
        final Map<String, Episode> episodes = new LinkedHashMap<>();
        final Set<String> folders = new HashSet<>();
        volatile Result detailResult;
        WorkMatcher.Work evidence;
        DirectPlayback direct;
        int version;
        boolean published;

        Row(Target target, String vodId, String flag, String action, String status, String name) throws JSONException {
            this.target = target;
            this.vodId = vodId;
            this.flag = flag;
            this.action = action;
            String id = token(target.source.id(), target.siteKey(), vodId, flag, action);
            json = new JSONObject().put("id", id).put("source", target.source.id()).put("sourceName", target.source.name())
                    .put("site", target.siteKey()).put("siteName", target.site == null ? target.source.name() : target.site.getName())
                    .put("name", name).put("status", status).put("action", action).put("episodes", new JSONArray());
        }

        Row(Row source) throws JSONException {
            target = source.target;
            vodId = source.vodId;
            flag = source.flag;
            action = source.action;
            json = new JSONObject(source.wireJson());
            episodes.putAll(source.episodes);
            folders.addAll(source.folders);
            evidence = source.evidence;
            direct = source.direct;
        }

        synchronized void markChanged(int nextVersion) {
            version = nextVersion;
            published = true;
            wireJson = null;
        }

        synchronized void copyForWrite() throws JSONException {
            if (!published) return;
            json = new JSONObject(wireJson());
            published = false;
            wireJson = null;
        }

        synchronized String wireJson() {
            if (wireJson == null) wireJson = json.toString();
            return wireJson;
        }

        synchronized JSONObject snapshot() {
            published = true;
            return json;
        }

        String id() { return json.optString("id"); }
    }

    private static final class Query {
        final String id;
        final String cacheKey;
        final JSONObject card;
        final WorkMatcher.Work work;
        final Map<String, Row> rows = new LinkedHashMap<>();
        final Map<String, Row> children = new LinkedHashMap<>();
        final Map<String, Job> jobs = new HashMap<>();
        final Map<String, Job> suspended = new LinkedHashMap<>();
        final Map<String, Job> deferred = new LinkedHashMap<>();
        final AtomicBoolean firstReadyNotified = new AtomicBoolean();
        final AtomicInteger pending = new AtomicInteger();
        final int enabledProviders;
        volatile long lastDispatchedAt = SystemClock.elapsedRealtime();
        int serial, total, completed, failed, searchSubmitted;
        boolean stopped, freshReady, fullScan;
        Row played;
        int playedCid;
        Query(long order, JSONObject card, Set<String> enabled) { this(Long.toString(order), card, enabled); }

        Query(String id, JSONObject card, Set<String> enabled) {
            this.id = id;
            this.card = card;
            this.work = WorkMatcher.work(card.optString("title"), card.optString("group"), card.optString("meta"));
            this.enabledProviders = Math.max(1, enabled.size());
            cacheKey = token(card.optString("source"), card.optString("site"), card.optString("id"), work.key(), new JSONArray(enabled).toString());
        }

        void syncPending() {
            pending.set(Math.max(0, total - completed));
        }

        boolean isComplete() {
            return stopped || (pending.get() == 0 && suspended.isEmpty());
        }
    }

    @FunctionalInterface
    private interface Operation { void run(Job job) throws Exception; }

    private static final class Job {
        final Query query;
        final Target target;
        final String key;
        final String phase;
        final Operation operation;
        final ThreadPoolExecutor pool;
        Future<?> task, timeout, deadline;
        boolean finished, failed;
        Job(Query query, Target target, String phase, ThreadPoolExecutor pool, Operation operation) {
            this.query = query; this.target = target; this.phase = phase; this.pool = pool; this.operation = operation;
            key = token(target.source.id(), target.siteKey(), phase);
        }
    }

    private static String token(String... values) {
        return UUID.nameUUIDFromBytes(new JSONArray(List.of(values)).toString().getBytes(StandardCharsets.UTF_8)).toString();
    }

    synchronized JSONObject start(long order, JSONObject args) throws Exception {
        if (closed || order <= latestOrder) throw new IOException("详情已被替换");
        String source = args.optString("origin", catalog.active());
        String site = args.getString("site"), id = args.getString("id");
        JSONObject card = catalog.remembered(source, site, id);
        for (String field : List.of("title", "meta", "group", "remarks", "poster", "year"))
            if (card.optString(field).isEmpty() && !args.optString(field).isEmpty()) card.put(field, args.getString(field));
        if (card.optString("title").isEmpty() && id.startsWith("msearch:")) card.put("title", id.substring(8));
        if (card.optString("title").isBlank()) throw new IOException("缺少影片标题");
        card.put("source", source).put("site", site).put("id", id);
        invalidate();
        latestOrder = order;
        Set<String> enabled = catalog.enabled();
        Query q = active = new Query(order, card, enabled);
        Cached cached = cache.get(q.cacheKey);
        if (cached != null && SystemClock.elapsedRealtime() - cached.at < 600_000) {
            for (Row row : cached.rows) {
                Row copy = new Row(row);
                if (!copy.vodId.isEmpty() && !copy.flag.isEmpty()) {
                    String quality = PlaybackQuality.read(catalog.cid(copy.target.source.id()), copy.target.siteKey(), copy.vodId, copy.flag);
                    if (!quality.isEmpty()) copy.json.put("verifiedQuality", quality);
                }
                copy.markChanged(++q.serial);
                q.rows.put(copy.id(), copy);
            }
        }
        for (String providerId : enabled) {
            GuanyingCatalog.Provider p = catalog.provider(providerId);
            Target sourceTarget = new Target(p, null, null, null);
            if (providerId.equals("qist"))
                submit(q, sourceTarget, "bundled", manifests, job -> plan(job, catalog.manifests.bundled(), null));
            submit(q, sourceTarget, "manifest", manifests, job -> source(job, p));
        }
        return poll(q.id, 0).put("searchId", q.id);
    }

    private void source(Job job, GuanyingCatalog.Provider p) throws Exception {
        GuanyingCatalog.Session owner = GuanyingCatalog.currentResident();
        if (owner == null && !inNativeScreen && p.id().equals(catalog.active())) owner = catalog.directorySession();
        if (owner != null && owner.provider.equals(p)) {
            plan(job, new SourceManifest.Source(owner.sites, owner.reader, false), owner);
            if (!owner.lite) return;
        }
        try {
            SourceManifest.Source manifest = catalog.manifests.read(p.id(), GuanyingCatalog.downloadUrl(p));
            plan(job, manifest, null);
            if (manifest.requiresResident() && (owner == null || !owner.provider.equals(p) || owner.lite))
                offer(job, "切入插件继续查询");
        } catch (Exception error) {
            offer(job, "未读到完整配置，切入插件重查");
            throw error;
        }
    }

    private void offer(Job job, String message) throws JSONException {
        publish(job, new Row(job.target, "", "", "activate", "candidate", message));
    }

    private void plan(Job job, SourceManifest.Source source, GuanyingCatalog.Session owner) throws JSONException {
        List<Site> sites = new ArrayList<>(source.sites());
        SiteHealthStore.sortSites(sites);
        sites.sort(Comparator.comparingInt(s -> priority(s, job.query.card.optString("site"), job.target.source.defaultHome())));
        Set<String> keys = new HashSet<>();
        boolean firstDirect = true;
        int perProviderCap = Math.max(3, (INITIAL_SITE_BUDGET + job.query.enabledProviders - 1) / Math.max(1, job.query.enabledProviders));
        int providerPlanned = 0;
        for (Site site : sites) {
            boolean original = job.target.source.id().equals(job.query.card.optString("source")) && site.getKey().equals(job.query.card.optString("site"));
            boolean seed = original && !job.query.card.optString("id").startsWith("msearch:");
            if ((!seed && !site.isSearchable()) || !keys.add(site.getKey()) || site.isEmpty()
                    || (!seed && !WorkMatcher.eligible(site.getKey(), site.getName(), job.query.work.kind()))) continue;
            Target target = new Target(job.target.source, site, source.reader(), owner);
            ThreadPoolExecutor executor = site.getType() == 3 ? plugins : firstDirect ? firstHttp : http;
            if (site.getType() != 3) firstDirect = false;
            if (seed) schedule(job, target, "original", executor, child -> resolve(child, target, job.query.card.optString("id"), true, null));
            if (site.isSearchable() && !site.getKey().equalsIgnoreCase("douban") && !site.isIndex()
                    && !"push_agent".equals(site.getKey())) {
                boolean priorityWave = providerPlanned < perProviderCap;
                if (scheduleOrDefer(job, target, "search", executor, this::search, priorityWave)) providerPlanned++;
            }
        }
    }

    static int priority(Site site, String original, String defaultHome) {
        String key = site.getKey() == null ? "" : site.getKey();
        if (key.equals(original) || key.equals(defaultHome)) return 0;
        String name = site.getName() == null ? "" : site.getName();
        if (site.getType() != 4 && HIGH_QUALITY_SITE.matcher(name).matches()) return 1;
        if (site.getType() < 3 || FAST_DIRECT_SITE.matcher(name).matches()) return 2;
        return 3;
    }

    static boolean isVerifiedNon4K(String verifiedQuality) {
        if (verifiedQuality == null || verifiedQuality.isEmpty()) return false;
        if (VERIFIED_4K.matcher(verifiedQuality).find()) return false;
        Matcher m = VERIFIED_HEIGHT.matcher(verifiedQuality);
        if (!m.find()) return false;
        int height = Integer.parseInt(m.group(1));
        return height > 0 && height < 2160;
    }

    private static boolean isVerifiedNon4K(Row row) {
        return row != null && isVerifiedNon4K(row.json.optString("verifiedQuality"));
    }

    private static int recommendedReadyCount(Query q) {
        int count = 0;
        for (Row r : q.rows.values()) {
            if ("ready".equals(r.json.optString("status")) && !isVerifiedNon4K(r)) count++;
        }
        return count;
    }

    @FunctionalInterface
    private interface SiteRead<T> { T call(SiteApi.CatalogReader reader, Site site) throws Exception; }

    private <T> T read(Target target, SiteRead<T> operation) throws Exception {
        if (target.owner == null) return operation.call(target.reader, target.site);
        GuanyingCatalog.Session resident = GuanyingCatalog.currentResident();
        if (resident == null || !resident.provider.equals(target.source)) throw new IOException("请先切入该来源的插件");
        return catalog.readResident(resident, () -> {
            Site site = resident == target.owner ? target.site : resident.sites.stream()
                    .filter(s -> s.getKey().equals(target.siteKey())).findFirst().orElseThrow(() -> new IOException("原站点已不在配置中"));
            return operation.call(resident.reader, site);
        });
    }

    private void search(Job job) throws Exception {
        Query q = job.query;
        Target t = job.target;
        String term = Trans.t2s(q.card.optString("title"));
        long startAt = SystemClock.elapsedRealtime();
        Result result;
        try {
            result = GuanyingCatalog.checked(read(t, (reader, site) -> reader.search(site, term, "1")));
            SiteHealthStore.recordSearch(t.site, true, result.getList().size(), SystemClock.elapsedRealtime() - startAt, "");
        } catch (Exception err) {
            SiteHealthStore.recordSearch(t.site, false, 0, SystemClock.elapsedRealtime() - startAt, err.getMessage());
            throw err;
        }
        List<Vod> possible = new ArrayList<>();
        for (Vod vod : result.getList()) {
            if (requiresLogin(vod.getName()) || (match(q, vod) != WorkMatcher.Match.DIFFERENT && requiresLogin(vod.getRemarks())))
                throw new IOException("请先登录或授权网盘");
            if (vod.isAction() || vod.getId().isEmpty() || vod.getId().startsWith("msearch:")) continue;
            if (match(q, vod) != WorkMatcher.Match.DIFFERENT) possible.add(vod);
        }
        long indistinct = possible.stream().filter(v -> match(q, v) == WorkMatcher.Match.EXACT).count();
        Set<String> rawIds = new HashSet<>();
        int count = 0;
        int directResolved = 0;
        for (Vod hit : possible) {
            if (!alive(job) || !rawIds.add(hit.getId())) continue;
            WorkMatcher.Match match = match(q, hit);
            boolean ambiguous = indistinct > 1 && (q.work.year() == 0 || hit.getYear().isEmpty());
            if (match == WorkMatcher.Match.UNCERTAIN || ambiguous) {
                Row row = new Row(t, hit.getId(), "", hit.isFolder() ? "folder" : "inspect", "candidate", hit.getName());
                row.json.put("note", "需核对年份、类型或季次 " + hit.getYear() + " " + hit.getTypeName());
                if (hit.isFolder()) {
                    row.folders.add(hit.getId());
                    row.json.put("status", "folder").put("folderId", hit.getId());
                }
                publish(job, row);
            } else if (hit.isFolder()) {
                Row row = new Row(t, hit.getId(), "", "folder", "folder", hit.getName());
                row.folders.add(hit.getId());
                row.json.put("folderId", hit.getId());
                publish(job, row);
            } else if (directResolved == 0) {
                directResolved++;
                resolve(job, t, hit.getId(), false, hit);
            } else if (directResolved < 3) {
                directResolved++;
                Vod hitCopy = hit;
                String hitId = hit.getId();
                ThreadPoolExecutor resolvePool = t.site.getType() == 3 ? plugins : http;
                schedule(job, t, "resolve-" + hitId, resolvePool, child -> resolve(child, t, hitId, false, hitCopy));
            }
            if (++count >= 5) break;
        }
    }

    private static WorkMatcher.Match match(Query q, Vod hit) {
        return WorkMatcher.match(q.work, WorkMatcher.work(hit.getName(), hit.getTypeName(), hit.getYear()));
    }

    private static boolean requiresLogin(String text) {
        return text != null && text.matches("(?is).*(?:请.{0,12}(?:登录|登陆|扫码|授权)|未(?:登录|登陆|授权)|需.{0,4}授权|(?:token|cookie|登录).{0,4}(?:过期|失效)).*");
    }

    private void resolve(Job job, Target t, String id, boolean trustedBinding, Vod hit) throws Exception {
        if (!alive(job)) return;
        long startAt = SystemClock.elapsedRealtime();
        Result result;
        try {
            result = GuanyingCatalog.checked(read(t, (reader, site) -> reader.detail(site, id)));
            SiteHealthStore.recordDetail(t.siteKey(), true, SystemClock.elapsedRealtime() - startAt, "");
        } catch (Exception err) {
            SiteHealthStore.recordDetail(t.siteKey(), false, SystemClock.elapsedRealtime() - startAt, err.getMessage());
            throw err;
        }
        for (Vod vod : result.getList()) {
            if (requiresLogin(vod.getName()) || requiresLogin(vod.getRemarks())) throw new IOException("请先登录或授权网盘");
            if (!vod.getId().isEmpty() && !id.equals(vod.getId())) continue;
            if (!trustedBinding) {
                if (vod.getName().isEmpty() && hit != null) vod.checkName(hit.getName());
                if (match(job.query, vod) != WorkMatcher.Match.EXACT) continue;
            }
            int season = job.query.work.season();
            for (Flag flag : vod.getFlags()) {
                if (requiresLogin(flag.getShow()) && t.source.id().equals("wex")) {
                    Row auth = new Row(t, id, flag.getFlag(), "login", "login", flag.getShow());
                    auth.json.put("job", job.key);
                    publish(job, auth);
                    continue;
                }
                if (flag.getEpisodes() == null || flag.getEpisodes().isEmpty()) continue;
                Row row = new Row(t, id, flag.getFlag(), "play", "ready", flag.getShow());
                PlaybackQuality.lineClaims(row.json, flag, t.site.getName());
                if (!trustedBinding) row.evidence = WorkMatcher.work(vod.getName(),
                        vod.getTypeName().isEmpty() && hit != null ? hit.getTypeName() : vod.getTypeName(),
                        vod.getYear().isEmpty() && hit != null ? hit.getYear() : vod.getYear());
                JSONArray episodes = row.json.getJSONArray("episodes");
                if (!trustedBinding && job.query.work.kind().equals("movie") && flag.getEpisodes().size() >= 3
                        && flag.getEpisodes().stream().filter(e -> EpisodeAligner.key(e.getName(), season, false).startsWith("ep:")).count() >= 3) continue;
                Map<Episode, String> keys = EpisodeAligner.keys(flag.getEpisodes(), job.query.work);
                for (Episode ep : flag.getEpisodes()) {
                    String key = keys.get(ep);
                    if (key == null) continue;
                    if (row.episodes.putIfAbsent(key, ep) == null) {
                        JSONObject item = new JSONObject().put("key", key).put("name", ep.getName());
                        PlaybackQuality.episodeClaims(item, ep.getName());
                        episodes.put(item);
                    }
                }
                if (episodes.length() == 0) continue;
                row.json.put("vodId", id).put("flag", flag.getFlag()).put("title", vod.getName()).put("description", vod.getContent()).put("poster", vod.getPic());
                if (t.owner == null) {
                    row.direct = DirectPlayback.capture(t.source.id(), catalog.dataCid(t.source.id()), t.site, t.reader, id,
                            row.flag, job.query.card.optString("title"), job.query.card.optString("poster"), row.episodes);
                    if (row.direct == null) row.json.put("status", "candidate").put("action", "activate")
                            .put("name", flag.getShow() + " · 需原站解析").put("note", "切入该站点后可继续选集");
                }
                if (row.evidence != null) row.json.put("year", row.evidence.year()).put("kind", row.evidence.kind());
                row.detailResult = result;
                String quality = PlaybackQuality.read(catalog.cid(t.source.id()), t.siteKey(), id, flag.getFlag());
                if (!quality.isEmpty()) row.json.put("verifiedQuality", quality);
                publish(job, row);
            }
        }
    }

    private synchronized boolean alive(Job job) {
        return (active == job.query || drawer == job.query) && !job.finished && !job.query.stopped;
    }

    private synchronized void schedule(Job parent, Target t, String phase, ThreadPoolExecutor executor, Operation work) {
        if (alive(parent)) submit(parent.query, t, phase, executor, work);
    }

    private synchronized boolean scheduleOrDefer(Job parent, Target t, String phase, ThreadPoolExecutor executor,
                                                 Operation work, boolean priorityWave) {
        if (!alive(parent)) return false;
        Query q = parent.query;
        Job candidate = new Job(q, t, phase, executor, work);
        if (q.stopped) return false;
        if (q.jobs.containsKey(candidate.key) || q.suspended.containsKey(candidate.key)) return true;
        boolean activatedWave = priorityWave && parent.phase.startsWith("activated-");
        if (q.fullScan || activatedWave || (priorityWave && q.searchSubmitted < INITIAL_SITE_BUDGET && recommendedReadyCount(q) < 6)) {
            q.deferred.remove(candidate.key);
            if ("search".equals(phase)) q.searchSubmitted++;
            submit(q, t, phase, executor, work);
            return true;
        }
        Job existing = q.deferred.get(candidate.key);
        if (existing == null || (existing.target.owner == null && t.owner != null)) {
            q.deferred.put(candidate.key, candidate);
        }
        return false;
    }

    private void drainDeferred(Query q, int limit) {
        if (q.deferred.isEmpty()) return;
        List<Job> candidates = new ArrayList<>(q.deferred.values());
        String originalSite = q.card.optString("site");
        candidates.sort(Comparator.comparingInt(j -> j.target.site == null ? 3 : priority(j.target.site, originalSite, j.target.source.defaultHome())));
        int submitted = 0;
        for (Job job : candidates) {
            if (limit > 0 && submitted >= limit) break;
            q.deferred.remove(job.key);
            if (q.jobs.containsKey(job.key) || q.suspended.containsKey(job.key)) continue;
            if ("search".equals(job.phase)) q.searchSubmitted++;
            submit(q, job.target, job.phase, job.pool, job.operation);
            submitted++;
        }
    }

    private synchronized void submit(Query q, Target t, String phase, ThreadPoolExecutor executor, Operation work) {
        Job job = new Job(q, t, phase, executor, work);
        if (q.jobs.containsKey(job.key) || q.stopped) return;
        if (inNativeScreen && t.owner != null) {
            q.suspended.put(job.key, job);
            return;
        }
        q.jobs.put(job.key, job);
        q.total++;
        q.syncPending();
        try {
            job.deadline = timers.schedule(() -> expire(job), 90, TimeUnit.SECONDS);
            job.task = executor.submit(() -> {
                synchronized (this) {
                    if (!alive(job)) return;
                    job.timeout = timers.schedule(() -> expire(job), 10, TimeUnit.SECONDS);
                }
                try {
                    work.run(job);
                    finish(job, null);
                } catch (Exception | LinkageError error) {
                    finish(job, error);
                }
            });
        } catch (RejectedExecutionException error) {
            finish(job, error);
        }
    }

    private synchronized void expire(Job job) {
        if (!alive(job)) return;
        finish(job, new TimeoutException());
        if (job.task != null) job.task.cancel(true);
    }

    private synchronized void finish(Job job, Throwable error) {
        if (!alive(job)) return;
        if (error != null) {
            job.failed = true;
            job.query.failed++;
            String reason = error.getMessage() == null ? "" : error.getMessage();
            boolean timeout = error instanceof TimeoutException || error instanceof InterruptedIOException || reason.contains("超时");
            boolean login = requiresLogin(reason) && job.target.source.id().equals("wex");
            String status = login ? "login" : timeout ? "timeout" : "unavailable";
            try {
                Row row = new Row(job.target, "", job.key, login ? "login" : "retry", status,
                        login ? "需要网盘授权" : timeout ? "查询超时" : "站点暂时不可用");
                row.json.put("note", timeout ? "可重试该站点" : reason).put("job", job.key);
                publish(job, row);
            } catch (JSONException ignored) {}
        }
        if (error == null) {
            for (Row row : job.query.rows.values()) if (job.key.equals(row.json.optString("job")) && "正在重试该站点".equals(row.json.optString("name"))) {
                try { state(job.query, row, "unavailable", "该站点已完成查询", ""); }
                catch (JSONException ignored) { }
                break;
            }
        }
        job.finished = true;
        if (job.timeout != null) job.timeout.cancel(false);
        if (job.deadline != null) job.deadline.cancel(false);
        job.query.completed++;
        job.query.syncPending();
        Query q = job.query;
        if (!q.stopped && !q.fullScan && q.pending.get() == 0 && q.suspended.isEmpty()
                && !q.deferred.isEmpty() && recommendedReadyCount(q) == 0) {
            drainDeferred(q, FALLBACK_BATCH_SIZE);
        }
        changed(q, false, q.isComplete());
    }

    private synchronized void publish(Job job, Row row) throws JSONException {
        if (alive(job)) {
            Row previousRow = job.query.rows.get(row.id());
            if (previousRow != null && "ready".equals(previousRow.json.optString("status")) && "activate".equals(row.json.optString("action"))) return;
            if (row.evidence != null) {
                for (Row previous : job.query.rows.values()) {
                    if (previous.evidence == null || WorkMatcher.match(previous.evidence, row.evidence) != WorkMatcher.Match.DIFFERENT) continue;
                    markAmbiguous(job.query, previous);
                    markAmbiguous(job.query, row);
                }
            }
            boolean ready = "ready".equals(row.json.optString("status"));
            if (ready) job.query.freshReady = true;
            boolean firstReady = ready && job.query.firstReadyNotified.compareAndSet(false, true);
            upsert(job.query, row, firstReady);
        }
    }

    private void markAmbiguous(Query q, Row row) throws JSONException {
        if ("inspect".equals(row.json.optString("action"))) return;
        row.copyForWrite();
        row.json.put("note", "同名条目有不同年份或类型，请核对 " + row.json.optString("title") + " " + row.json.optString("year"));
        row.json.put("status", "candidate").put("action", "inspect");
        row.markChanged(++q.serial);
    }

    private void upsert(Query q, Row row) {
        upsert(q, row, false);
    }

    private void upsert(Query q, Row row, boolean urgentReady) {
        row.markChanged(++q.serial);
        q.rows.put(row.id(), row);
        changed(q, urgentReady, q.isComplete());
    }

    private void changed(Query q, boolean urgentReady, boolean done) {
        if (closed) return;
        long now = SystemClock.elapsedRealtime();
        long delay;
        if (urgentReady) {
            delay = 16L;
        } else if (done || (onDrawerChanged != null && q == drawer)) {
            delay = 24L;
        } else {
            long last = q == null ? 0L : q.lastDispatchedAt;
            long elapsed = last == 0L ? 240L : Math.max(0L, now - last);
            delay = Math.max(32L, 240L - elapsed);
        }
        long targetAt = now + delay;
        if (notifyPending && targetAt >= notifyScheduledAt) return;
        if (notifyPending) main.removeCallbacks(notifyTask);
        notifyPending = true;
        notifyScheduledAt = targetAt;
        main.postDelayed(notifyTask, delay);
    }

    record Candidate(String rowId, String source, int cid, String site, String id, String flag, String label,
                     String episodeKey, Episode episode, String nextName, DirectPlayback direct) {}

    synchronized void openDrawer(String ticket, JSONObject card, Runnable listener) throws Exception {
        if (closed) throw new IOException("片单已关闭");
        if (drawer != null) cancel(drawer);
        Set<String> enabled = catalog.enabled();
        Query q = drawer = new Query(ticket, card, enabled);
        q.fullScan = true;
        onDrawerChanged = listener;
        Cached cached = cache.get(q.cacheKey);
        if (cached != null && SystemClock.elapsedRealtime() - cached.at < 60_000)
            for (Row row : cached.rows) q.rows.put(row.id(), new Row(row));
        for (String id : enabled) {
            GuanyingCatalog.Provider p = catalog.provider(id);
            Target t = new Target(p, null, null, null);
            if ("qist".equals(id))
                submit(q, t, "bundled", manifests, job -> plan(job, catalog.manifests.bundled(), null));
            submit(q, t, "manifest", manifests, job -> plan(job, catalog.manifests.read(id, GuanyingCatalog.downloadUrl(p)), null));
        }
    }

    private Map<String, Row> drawerRows(Query query) {
        Map<String, Row> rows = new LinkedHashMap<>();
        if (active != null && active.cacheKey.equals(query.cacheKey)) rows.putAll(active.rows);
        // Independently resolved HTTP rows take precedence over resident-only listings for the same URI.
        for (Row row : query.rows.values()) {
            Row existing = rows.get(row.id());
            if (existing == null || !"inspect".equals(existing.json.optString("action"))) rows.put(row.id(), row);
        }
        return rows;
    }

    synchronized List<Candidate> candidates(String ticket, String episodeKey, int cid, String site, String id, String flag) throws JSONException {
        if (drawer == null || !drawer.id.equals(ticket) || closed) return List.of();
        Set<String> enabled = catalog.enabled();
        Map<String, Row> rows = drawerRows(drawer);
        List<Candidate> result = new ArrayList<>();
        for (Row row : rows.values()) {
            if (!selectable(row, enabled) || conflicting(row, rows)) continue;
            String source = row.target.source.id();
            Episode ep = row.episodes.get(episodeKey);
            int owner = catalog.cid(source);
            if (ep == null || owner < 0 || owner == cid && row.target.siteKey().equals(site) && row.vodId.equals(id) && row.flag.equals(flag)) continue;
            result.add(new Candidate(row.id(), source, owner, row.target.siteKey(), row.vodId, row.flag,
                    row.target.source.name() + " · " + row.target.site.getName() + " · " + row.json.optString("name"),
                    episodeKey, ep, GuanyingLibrary.nextName(episodeKey, row.episodes), row.direct));
        }
        return result;
    }

    private static boolean selectable(Row row, Set<String> enabled) {
        return row != null && row.direct != null && "ready".equals(row.json.optString("status"))
                && "play".equals(row.json.optString("action")) && enabled.contains(row.target.source.id());
    }

    private static boolean conflicting(Row row, Map<String, Row> rows) {
        return row.evidence != null && rows.values().stream().anyMatch(other -> other.evidence != null
                && WorkMatcher.match(row.evidence, other.evidence) == WorkMatcher.Match.DIFFERENT);
    }

    synchronized boolean available(String ticket, Candidate candidate) {
        if (drawer == null || closed || !drawer.id.equals(ticket)) return false;
        Map<String, Row> rows = drawerRows(drawer);
        Row row = rows.get(candidate.rowId());
        try {
            if (!selectable(row, catalog.enabled()) || conflicting(row, rows)) return false;
            Episode ep = row.episodes.get(candidate.episodeKey());
            return row.direct == candidate.direct() && ep != null && ep.getUrl().equals(candidate.episode().getUrl());
        } catch (JSONException invalid) { return false; }
    }

    synchronized void closeDrawer(String ticket) {
        if (drawer == null || !drawer.id.equals(ticket)) return;
        onDrawerChanged = null;
        cancel(drawer);
    }

    synchronized JSONObject poll(String id, int after) throws JSONException {
        Query q = active;
        JSONArray out = new JSONArray();
        if (q == null || !q.id.equals(id)) return new JSONObject().put("cursor", Math.max(after, 0)).put("total", 0)
                .put("completed", 0).put("failed", 0).put("deferred", 0).put("fullScan", false).put("done", true).put("lines", out);
        if (q.played != null) {
            Row selected = q.rows.get(q.played.id());
            if (selected != null) {
                String quality = PlaybackQuality.read(q.playedCid, selected.target.siteKey(), selected.vodId, selected.flag);
                if (!quality.isEmpty() && !quality.equals(selected.json.optString("verifiedQuality"))) {
                    selected.copyForWrite();
                    selected.json.put("verifiedQuality", quality);
                    selected.markChanged(++q.serial);
                }
            }
        }
        List<Row> pending = q.rows.values().stream().filter(r -> r.version > after)
                .sorted(Comparator.comparingInt(r -> r.version)).limit(48).toList();
        int cursor = Math.max(0, after);
        for (Row row : pending) { cursor = row.version; out.put(row.snapshot()); }
        return new JSONObject().put("cursor", cursor).put("total", q.total).put("completed", q.completed)
                .put("moreRows", cursor < q.serial).put("failed", q.failed)
                .put("deferred", q.deferred.size()).put("fullScan", q.fullScan)
                .put("done", (q.stopped || (q.completed >= q.total && q.suspended.isEmpty())) && cursor >= q.serial).put("lines", out);
    }

    synchronized JSONObject expand(String id) throws IOException, JSONException {
        Query q = require(id);
        q.fullScan = true;
        q.stopped = false;
        drainDeferred(q, 0);
        changed(q, false, q.isComplete());
        return new JSONObject().put("deferred", q.deferred.size()).put("total", q.total)
                .put("completed", q.completed).put("done", q.isComplete()).put("fullScan", q.fullScan);
    }

    private synchronized Query require(String id) throws IOException {
        if (active == null || !active.id.equals(id)) throw new IOException("详情已切换，请重新查询");
        return active;
    }

    private synchronized Row row(Query q, String id) throws IOException {
        Row row = q.rows.get(id);
        if (row == null) row = q.children.get(id);
        if (row == null || q != active) throw new IOException("线路已更新，请重新选择");
        return row;
    }

    JSONObject play(JSONObject args, GuanyingLibrary library) throws Exception {
        Query q = require(args.getString("searchId"));
        Row row = row(q, args.getString("lineId"));
        Target t = row.target;
        String action = row.json.optString("action");
        if (!"play".equals(action)) catalog.requireCatalogLock();
        if ("activate".equals(action)) {
            suspendOtherProviders(q, t.source.id());
            if (t.site != null && !row.vodId.isEmpty()) {
                GuanyingCatalog.Session owner = catalog.openSiteForPlay(t.source.id(), t.siteKey());
                Site site = owner.sites.stream().filter(item -> item.getKey().equals(t.siteKey())).findFirst()
                        .orElseThrow(() -> new IOException("原站已更新，请选择其他线路"));
                Target bound = new Target(t.source, site, owner.reader, owner);
                synchronized (this) {
                    require(q.id);
                    q.stopped = false;
                    state(q, row, "candidate", "正在原站核对线路", "");
                    submit(q, bound, "resolve-" + row.id() + "-" + q.serial, site.getType() == 3 ? plugins : http,
                            job -> resolve(job, bound, row.vodId, true, null));
                }
                return refresh();
            }
            GuanyingCatalog.Session owner = catalog.openFullPlayback(t.source.id());
            synchronized (this) {
                require(q.id);
                q.stopped = false;
                submit(q, t, "activated-" + q.serial, manifests,
                        job -> plan(job, new SourceManifest.Source(owner.sites, owner.reader, false), owner));
                state(q, row, "candidate", "已切入，正在查询影视站点", "");
            }
            return refresh();
        }
        if ("retry".equals(action) || "login".equals(action)) {
            synchronized (this) {
                require(q.id);
                Job old = q.jobs.get(row.json.optString("job"));
                if (old == null || !old.finished) return refresh();
                q.stopped = false;
                q.jobs.remove(old.key);
                if (old.failed) q.failed--;
                q.completed--; q.total--;
                q.syncPending();
                state(q, row, "candidate", "正在重试该站点", "");
                submit(q, old.target, old.phase, old.pool, old.operation);
            }
            return refresh();
        }
        if ("inspect".equals(action)) {
            if (t.owner != null) {
                suspendOtherProviders(q, t.source.id());
                catalog.openSiteForPlay(t.source.id(), t.siteKey());
            }
            synchronized (this) {
                require(q.id);
                q.stopped = false;
                submit(q, t, "inspect-" + row.id(), t.site.getType() == 3 ? plugins : http, job -> resolve(job, t, row.vodId, true, null));
            }
            return refresh();
        }
        if (!"play".equals(action) || row.episodes.isEmpty()) throw new IOException("请先打开目录或完成网盘授权");
        String key = args.optString("episodeKey");
        if (key.isEmpty() && args.optBoolean("resume")) key = library.resumeKey(q.card, row.episodes);
        if (key.isEmpty()) key = row.episodes.keySet().iterator().next();
        Episode episode = row.episodes.get(key);
        if (episode == null) throw new IOException("该线路没有所选集，请重新选集");
        String source = t.source.id();
        int cid = catalog.dataCid(source);
        JSONObject result;
        if (!"ready".equals(row.json.optString("status")) || !catalog.enabled().contains(source))
            throw new IOException("线路已更新，请重新选择");
        if (row.direct != null) {
            require(q.id);
            result = library.playDirect(q.card, source, cid, row.vodId, t.siteKey(), row.flag, key, episode, row.direct);
        } else {
            GuanyingCatalog.Session owner = catalog.openSiteForPlay(source, t.siteKey());
            suspendOtherProviders(q, source);
            require(q.id);
            result = library.playBound(q.card, owner, row.vodId, t.siteKey(), row.flag, key, episode, GuanyingLibrary.nextName(key, row.episodes), row.detailResult);
        }
        synchronized (this) {
            q.played = row;
            q.playedCid = cid;
        }
        return result;
    }

    /**
     * Build direct-to-NAS cache tasks for 1 or N episodes of a ready discovery line.
     * Pre-resolves DirectPlayback lines immediately; defers resident spider lines so URLs stay fresh.
     */
    List<com.fongmi.android.tv.nas.NasCacheStore.CacheTask> buildCacheTasks(
            JSONObject args, com.fongmi.android.tv.nas.UgreenNasStore.NasConfig nasConfig) throws Exception {
        Query q = require(args.getString("searchId"));
        Row row = row(q, args.getString("lineId"));
        if (!"play".equals(row.json.optString("action")) || row.episodes.isEmpty()) {
            throw new IOException("当前线路暂不可缓存，请选择可播放的线路");
        }
        String title = args.optString("title", q.card.optString("title"));
        if (title == null || title.trim().isEmpty()) title = row.json.optString("title", "未命名影片");
        String poster = args.optString("poster", "");
        if (poster.isEmpty()) poster = row.json.optString("poster", q.card.optString("poster", ""));
        String workKey = args.optString("workKey", q.work.key());
        String targetDir = nasConfig.cacheDir + "/" + com.fongmi.android.tv.nas.UgreenNasWriter.sanitizeName(title, "未命名影片");

        List<String> keys = new ArrayList<>();
        JSONArray epKeys = args.optJSONArray("episodeKeys");
        if (epKeys != null && epKeys.length() > 0) {
            for (int i = 0; i < epKeys.length(); i++) {
                String k = epKeys.optString(i, "");
                if (!k.isEmpty()) keys.add(k);
            }
        } else {
            String single = args.optString("episodeKey", "");
            if (!single.isEmpty()) keys.add(single);
            else keys.add(row.episodes.keySet().iterator().next());
        }

        List<com.fongmi.android.tv.nas.NasCacheStore.CacheTask> tasks = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (String key : keys) {
            Episode ep = row.episodes.get(key);
            if (ep == null) continue;
            String mediaUrl = "";
            Map<String, String> headers = new HashMap<>();
            List<com.fongmi.android.tv.nas.NasCacheStore.SubSpec> subs = new ArrayList<>();
            if (row.direct != null) {
                Result res = row.direct.player(row.flag, ep.getUrl());
                com.fongmi.android.tv.nas.NasCacheManager.ResolvedStream resolved =
                        com.fongmi.android.tv.nas.NasCacheManager.fromPlayerResult(res);
                mediaUrl = resolved.url;
                headers.putAll(resolved.headers);
                subs.addAll(resolved.subs);
            }
            tasks.add(new com.fongmi.android.tv.nas.NasCacheStore.CacheTask(
                    null,
                    nasConfig.id,
                    nasConfig.name,
                    title,
                    workKey,
                    key,
                    ep.getName(),
                    poster,
                    row.target.source.id(),
                    row.target.siteKey(),
                    row.vodId,
                    row.flag,
                    ep.getUrl(),
                    mediaUrl,
                    headers,
                    subs,
                    "",
                    targetDir,
                    "",
                    com.fongmi.android.tv.nas.NasCacheStore.STATUS_QUEUED,
                    0L, 0L, 0, 0, 0L, "", now, now
            ));
        }
        if (tasks.isEmpty()) throw new IOException("未找到所选剧集，请重新选择");
        return tasks;
    }

    private synchronized void suspendOtherProviders(Query q, String keep) throws JSONException {
        q.deferred.values().removeIf(j -> j.target.owner != null && !j.target.source.id().equals(keep));
        for (Job job : new ArrayList<>(q.jobs.values())) {
            if (job.finished || job.target.owner == null || job.target.source.id().equals(keep)) continue;
            cancelJob(job);
            q.jobs.remove(job.key);
            q.total--;
            q.syncPending();
            Target source = new Target(job.target.source, null, null, null);
            upsert(q, new Row(source, "", "", "activate", "candidate", "切回插件继续查询"));
        }
    }

    private static JSONObject refresh() throws JSONException { return new JSONObject().put("refresh", true); }

    private void state(Query q, Row row, String status, String title, String action) throws JSONException {
        row.copyForWrite();
        row.json.put("status", status).put("name", title).put("action", action);
        upsert(q, row);
    }

    JSONObject folder(JSONObject args) throws Exception {
        Query q = require(args.getString("searchId"));
        Row line = row(q, args.getString("lineId"));
        String id = args.optString("folderId");
        if (id.isEmpty()) id = line.vodId;
        synchronized (this) {
            if (!line.folders.contains(id)) throw new IOException("请选择此线路已列出的目录");
        }
        Target target = line.target;
        if (target.owner != null) {
            suspendOtherProviders(q, target.source.id());
            catalog.openSiteForPlay(target.source.id(), target.siteKey());
        }
        int page = Math.max(1, args.optInt("page", 1));
        String folderId = id;
        Result result = GuanyingCatalog.checked(read(target, (reader, site) -> reader.folder(site, folderId, page)));
        JSONArray items = new JSONArray();
        synchronized (this) {
            require(q.id);
            for (Vod v : result.getList()) {
                if (v.getId().isEmpty() || v.isAction()) continue;
                JSONObject item = new JSONObject().put("id", v.getId()).put("name", v.getName()).put("title", v.getName()).put("poster", v.getPic())
                        .put("folder", v.isFolder()).put("source", target.source.id()).put("site", target.siteKey());
                if (v.isFolder()) { line.folders.add(v.getId()); item.put("folderId", v.getId()).put("lineId", line.id()); }
                else {
                    Row child = new Row(target, v.getId(), "", "inspect", "candidate", v.getName());
                    q.children.put(child.id(), child);
                    item.put("lineId", child.id()).put("episodeKey", "");
                }
                catalog.artwork.attach(item, target.site);
                items.put(item);
            }
        }
        return new JSONObject().put("items", items).put("more", items.length() > 0 && (result.getPageCount() == 0 || page < result.getPageCount()));
    }

    synchronized void stop(String id) {
        if (active != null && active.id.equals(id)) cancel(active);
    }

    synchronized void nativeScreen(boolean paused) {
        inNativeScreen = paused;
        Query q = active;
        if (q == null || q.stopped) return;
        if (paused) {
            for (Job job : new ArrayList<>(q.jobs.values())) {
                if (job.target.owner == null || job.finished) continue;
                cancelJob(job);
                q.jobs.remove(job.key);
                q.suspended.put(job.key, job);
                q.total--;
                q.syncPending();
            }
        } else {
            GuanyingCatalog.Session owner = GuanyingCatalog.currentResident();
            for (Job job : q.suspended.values()) {
                if (owner != null && owner.provider.equals(job.target.source))
                    submit(q, job.target, job.phase, job.pool, job.operation);
                else {
                    Target source = new Target(job.target.source, null, null, null);
                    try { upsert(q, new Row(source, "", "", "activate", "candidate", "切回插件继续查询")); }
                    catch (JSONException ignored) { }
                }
            }
            q.suspended.clear();
        }
    }

    synchronized void invalidate() {
        if (active != null) cancel(active);
        active = null;
        if (drawer != null) cancel(drawer);
        drawer = null;
        onDrawerChanged = null;
    }

    private void cancel(Query q) {
        q.stopped = true;
        q.deferred.clear();
        List<Row> routes = q.rows.values().stream().filter(r -> r.action.equals("play")).limit(24).toList();
        if (!routes.isEmpty() && q.freshReady) cache.put(q.cacheKey, new Cached(SystemClock.elapsedRealtime(), routes));
        for (Job job : q.jobs.values()) {
            if (job.finished) continue;
            cancelJob(job);
        }
        manifests.purge(); firstHttp.purge(); http.purge(); plugins.purge();
    }

    private static void cancelJob(Job job) {
        job.finished = true;
        if (job.task != null) job.task.cancel(true);
        if (job.timeout != null) job.timeout.cancel(false);
        if (job.deadline != null) job.deadline.cancel(false);
    }

    synchronized void close() {
        closed = true;
        main.removeCallbacks(notifyTask);
        notifyPending = false;
        notifyScheduledAt = 0L;
        invalidate();
        manifests.shutdownNow(); firstHttp.shutdownNow(); http.shutdownNow(); plugins.shutdownNow(); timers.shutdownNow();
    }
}
