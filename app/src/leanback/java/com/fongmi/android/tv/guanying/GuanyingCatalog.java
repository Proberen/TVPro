package com.fongmi.android.tv.guanying;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.util.LruCache;

import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.api.Decoder;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.model.SearchTask;
import com.fongmi.android.tv.setting.SiteHealthStore;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Json;
import com.google.gson.JsonObject;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Pattern;

import okhttp3.HttpUrl;
import okhttp3.Response;

public final class GuanyingCatalog {
    record Provider(String id, String name, String url, String defaultHome) {
        Provider {
            if (defaultHome == null) defaultHome = "";
        }
        Provider(String id, String name, String url) {
            this(id, name, url, "");
        }
    }
    private record Browse(CatalogGroups groups, String items, long fetchedAt) {}
    private record MemoryPage(String json, long fetchedAt, long generation) {}

    private static final long MEMORY_FRESH_MS = TimeUnit.MINUTES.toMillis(5);
    private static final long MEMORY_STALE_MS = TimeUnit.MINUTES.toMillis(30);

    private static final Provider QIST = new Provider("qist", "qist", "https://cdn.jsdelivr.net/gh/qist/tvbox@master/jsm.json", "非凡");
    // The original URL remains the Room identity for existing history. Requests use the working mirror.
    private static final Provider WEX = new Provider("wex", "王二小", "https://d.kstore.dev/download/9280/wex.json", "Douban");
    private static final String WEX_DOWNLOAD = "https://9280.kstore.vip/newwex.json";
    private static final List<Provider> BUILT_INS = List.of(
            QIST,
            new Provider("ccazy", "ccAzy 直连", "https://raw.githubusercontent.com/ccAzy/juhe-tvapi/main/config.json", "zuida"),
            WEX,
            new Provider("niuhu", "牛虎", "https://raw.githubusercontent.com/niubihu1/tvbox/main/1.json", "wujin_无尽"),
            new Provider("tvboxorg", "TVboxorg 聚合", "https://raw.githubusercontent.com/TVboxorg/TVbox/main/dist/official.json", "tv_back-026_JuLiang"),
            new Provider("feimao", "肥猫", "https://6296.kstore.vip/facat.json"),
            new Provider("moyu", "摸鱼儿", "https://6800.kstore.vip/fish.json"));
    static final String WEX_CONFIG_SITE = "Wexconfig";
    private static final String LOCAL_QIST = "assets://guanying/qist-lite.json";
    private static final Object CONFIG_LOCK = new Object();
    private static final Object CID_LOCK = new Object();
    private static final ReentrantReadWriteLock RUNTIME = new ReentrantReadWriteLock(false);
    private static final ThreadPoolExecutor LOOKUPS = new ThreadPoolExecutor(8, 14, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(48));
    private static final ThreadPoolExecutor REFRESHER = new ThreadPoolExecutor(2, 4, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(48));
    static {
        LOOKUPS.allowCoreThreadTimeOut(true);
        REFRESHER.allowCoreThreadTimeOut(true);
    }
    private static final Pattern EPISODIC = Pattern.compile(".*(?:更新至|全|第)\\s*[0-9一二三四五六七八九十百]+\\s*[集话話期].*");
    private static final Pattern EPISODE_NAME = Pattern.compile("(?i)^(?:第?\\s*[0-9一二三四五六七八九十百]+\\s*[集话話期]|(?:ep?\\.?|s[0-9]+e)\\s*[0-9]+|[0-9]{1,3})(?:$|[（( ·].*)");

    static final class Session {
        final Provider provider;
        final Site home;
        final List<Site> sites;
        final boolean lite;
        boolean triedFull;
        Browse browse;
        final SiteApi.CatalogReader reader = new SiteApi.CatalogReader(null);

        Session(Provider provider, Site home, List<Site> sites, boolean lite) {
            this.provider = provider;
            this.home = home;
            this.sites = new ArrayList<>(sites);
            this.lite = lite;
        }
    }

    private static volatile Session loaded;
    private static volatile Session directory;
    private final Activity activity;
    private final SharedPreferences prefs;
    private final LruCache<String, String> cards = new LruCache<>(500);
    private final LruCache<String, String> cardTitles = new LruCache<>(500);
    private final LruCache<String, MemoryPage> pageMemory = new LruCache<>(64);
    private volatile List<Provider> cachedProviders;
    private volatile long cachedProvidersAt;
    final GuanyingMetadataCache cache;
    private final Set<String> refreshing = new HashSet<>();
    private final GuanyingLineSearch lines = new GuanyingLineSearch();
    final SourceManifest manifests;
    final DetailDiscovery discovery;
    final GuanyingArtwork artwork = new GuanyingArtwork();

    public GuanyingCatalog(Activity activity) {
        this.activity = activity;
        cache = GuanyingMetadataCache.get(activity);
        prefs = activity.getApplicationContext().getSharedPreferences("guanying_catalog", Context.MODE_PRIVATE);
        synchronized (CONFIG_LOCK) {
            if (!prefs.contains("playback")) {
                Set<String> defaults = new LinkedHashSet<>(List.of(active(), WEX.id(), "ccazy", QIST.id()));
                prefs.edit().putString("playback", new JSONArray(defaults).toString()).apply();
            }
        }
        manifests = new SourceManifest(activity);
        discovery = new DetailDiscovery(this);
    }

    public String active() {
        return prefs.getString("active", WEX.id());
    }

    public int cid(String source) {
        if (source.startsWith("native-")) {
            try { return Integer.parseInt(source.substring(7)); } catch (NumberFormatException ignored) { }
        }
        return prefs.getInt("cid." + source, -1);
    }

    int dataCid(String source) throws Exception {
        int cid = cid(source);
        if (cid >= 0) return cid;
        Provider p = provider(source);
        synchronized (CID_LOCK) {
            cid = cid(source);
            if (cid >= 0) return cid;
            int stored = Config.find(p.url(), p.name(), VodConfig.VOD).getId();
            prefs.edit().putInt("cid." + source, stored).apply();
            return stored;
        }
    }

    void invalidateProvidersCache() {
        cachedProviders = null;
        cachedProvidersAt = 0L;
    }

    List<Provider> providers() throws JSONException {
        List<Provider> existing = cachedProviders;
        long now = android.os.SystemClock.elapsedRealtime();
        if (existing != null && now - cachedProvidersAt < 15_000L) return existing;
        List<Provider> list = new ArrayList<>(BUILT_INS);
        JSONArray custom = new JSONArray(prefs.getString("custom", "[]"));
        for (int i = 0; i < custom.length(); i++) {
            JSONObject row = custom.getJSONObject(i);
            list.add(new Provider(row.getString("id"), row.getString("name"), row.getString("url")));
        }
        Set<String> urls = new HashSet<>();
        for (Provider p : list) urls.add(p.url());
        for (Config c : Config.getAll(VodConfig.VOD)) {
            if (!c.isEmpty() && urls.add(c.getUrl())) list.add(new Provider("native-" + c.getId(), c.getDesc(), c.getUrl(), c.getHome()));
        }
        List<Provider> immutable = java.util.Collections.unmodifiableList(list);
        cachedProviders = immutable;
        cachedProvidersAt = now;
        return immutable;
    }

    java.util.Map<Integer, Provider> knownSources() throws JSONException {
        java.util.Map<Integer, Provider> known = new HashMap<>();
        List<Provider> providers = providers();
        for (Config config : Config.getAll(VodConfig.VOD)) {
            for (Provider p : providers) {
                if (cid(p.id()) == config.getId() || p.url().equals(config.getUrl())) {
                    known.put(config.getId(), p);
                    break;
                }
            }
        }
        return known;
    }

    Provider provider(String id) throws Exception {
        for (Provider p : providers()) if (p.id().equals(id)) return p;
        throw new IOException("该片源配置不存在");
    }

    static String downloadUrl(Provider provider) {
        return provider.equals(WEX) ? WEX_DOWNLOAD : provider.url();
    }

    public JSONObject sources() throws Exception {
        JSONArray list = new JSONArray();
        for (Provider p : providers()) list.put(new JSONObject().put("id", p.id()).put("name", p.name()));
        return new JSONObject().put("active", active()).put("sources", list).put("enabledPlayback", new JSONArray(enabled()));
    }

    Set<String> enabled() throws JSONException {
        Set<String> ids = new LinkedHashSet<>();
        JSONArray saved = new JSONArray(prefs.getString("playback", "[]"));
        for (int i = 0; i < saved.length(); i++) ids.add(saved.getString(i));
        return ids;
    }

    JSONObject playbackSources(JSONArray enabled) throws Exception {
        Set<String> ids = new LinkedHashSet<>();
        for (int i = 0; i < enabled.length(); i++) ids.add(provider(enabled.getString(i)).id());
        prefs.edit().putString("playback", new JSONArray(ids).toString()).apply();
        discovery.invalidate();
        return sources();
    }

    static Session currentResident() {
        return loaded;
    }

    <T> T readResident(Session expected, Callable<T> operation) throws Exception {
        if (activity instanceof GuanyingActivity screen && screen.fastPlayback()) {
            if (!RUNTIME.readLock().tryLock()) throw new GuanyingActivity.NeedsCatalogLock();
        } else RUNTIME.readLock().lockInterruptibly();
        try {
            if (expected == null || loaded != expected || VodConfig.getCid() != cid(expected.provider.id()))
                throw new IOException("该插件的播放会话已切换，可在详情中重新切入");
            return operation.call();
        } finally {
            RUNTIME.readLock().unlock();
        }
    }

    void requireCatalogLock() throws GuanyingActivity.NeedsCatalogLock {
        if (activity instanceof GuanyingActivity screen) screen.requireCatalogLock();
    }

    void linesChanged(String id) {
        if (activity instanceof GuanyingActivity screen) screen.linesChanged(id);
    }

    Session openPlayback(String source) throws Exception {
        return openPlayback(source, false);
    }

    Session openFullPlayback(String source) throws Exception {
        return openPlayback(source, true);
    }

    Session openSiteForPlay(String source, String site) throws Exception {
        if (activity instanceof GuanyingActivity screen && screen.fastPlayback()) {
            Session current = loaded;
            if (current != null && current.provider.id().equals(source) && VodConfig.getCid() == cid(source)
                    && current.sites.stream().anyMatch(s -> s.getKey().equals(site))) return current;
            throw new GuanyingActivity.NeedsCatalogLock();
        }
        Session owner = openPlayback(source);
        if (owner.lite && owner.sites.stream().noneMatch(s -> s.getKey().equals(site))) owner = openFullPlayback(source);
        if (!SiteApi.PUSH.equals(site) && owner.sites.stream().noneMatch(s -> s.getKey().equals(site)))
            throw new IOException("原站点已不在该配置中，请选择其他线路");
        return owner;
    }

    private record CachedDetail(Session owner, long at, Result result) {}
    private final LruCache<String, CachedDetail> playDetails = new LruCache<>(6);

    Result takeDetail(Session owner, String site, String id) {
        CachedDetail entry = playDetails.remove(cardKey(owner, site, id));
        return entry != null && entry.owner == owner && android.os.SystemClock.elapsedRealtime() - entry.at < 60_000
                ? entry.result : null;
    }

    Result playbackDetail(Session owner, String site, String id) throws Exception {
        Result cached = takeDetail(owner, site, id);
        if (cached != null) return cached;
        if (activity instanceof GuanyingActivity screen) screen.requireCatalogLock();
        return checked(lookup(() -> readResident(owner, () -> SiteApi.detailContent(site, id)), "核对原线路"));
    }

    private Session openPlayback(String source, boolean full) throws Exception {
        synchronized (CONFIG_LOCK) {
            Provider wanted = provider(source);
            Session before = loaded;
            if (before != null && before.provider.equals(wanted) && (!full || !before.lite)) return before;
            if (!(activity instanceof GuanyingActivity screen) || !screen.foreground()) throw new IOException("请返回影片详情后切换插件");
            try {
                Session owner = activate(wanted, full || !wanted.equals(QIST), null);
                if (source.equals(active())) directory = owner;
                if (full && owner.lite) throw new IOException("完整配置暂不可用，直连站点仍可使用");
                return owner;
            } catch (Exception failure) {
                if (loaded == null && before != null) {
                    try {
                        Session recovered = activate(before.provider, !before.lite, null);
                        if (before.provider.id().equals(active())) directory = recovered;
                    } catch (Exception unavailable) { failure.addSuppressed(unavailable); }
                }
                throw failure;
            }
        }
    }

    public JSONObject select(String id, long order) throws Exception {
        synchronized (CONFIG_LOCK) {
            switchTo(provider(id), null, order);
            return sources();
        }
    }

    public JSONObject add(String name, String url, long order) throws Exception {
        String label = name == null ? "" : name.trim();
        if (label.isEmpty()) throw new IOException("请输入片源名称");
        HttpUrl parsed = url == null ? null : HttpUrl.parse(url.trim());
        if (parsed == null) throw new IOException("请输入完整的 HTTP 或 HTTPS 配置地址");
        String address = parsed.toString();
        synchronized (CONFIG_LOCK) {
            for (Provider p : providers()) {
                if (p.url().equals(address) || downloadUrl(p).equals(address)) return select(p.id(), order);
            }
            String id = "custom-" + UUID.nameUUIDFromBytes(address.getBytes(StandardCharsets.UTF_8));
            JSONArray custom = new JSONArray(prefs.getString("custom", "[]"));
            custom.put(new JSONObject().put("id", id).put("name", label).put("url", address));
            switchTo(new Provider(id, label, address), custom, order);
            invalidateProvidersCache();
            return sources();
        }
    }

    private void switchTo(Provider next, JSONArray custom, long order) throws Exception {
        Provider previous = provider(active());
        Session before = loaded;
        if (before != null && before.provider.equals(next)) {
            prefs.edit().putString("active", next.id()).apply();
            directory = before;
            discovery.invalidate();
            return;
        }
        if (!next.equals(QIST)) {
            // Validate the new address before disturbing the currently playable catalogue.
            try {
                JsonObject object = Json.parse(Decoder.getJson(downloadUrl(next), "GuanyingConfigCheck")).getAsJsonObject();
                String key = object.has("urls") ? "urls" : "sites";
                if (!object.has(key) || !object.get(key).isJsonArray() || object.getAsJsonArray(key).size() == 0) throw new IOException("缺少点播站点");
            } catch (Exception invalid) {
                throw new IOException("无法读取「" + next.name() + "」的点播配置，请检查地址和网络", invalid);
            }
        }
        lines.invalidate(order);
        discovery.invalidate();
        try {
            Session nextSession = activate(next, !next.equals(QIST), custom);
            prefs.edit().putString("active", next.id()).apply();
            directory = nextSession;
        } catch (Exception failed) {
            try {
                if (loaded == null) directory = activate(previous, before != null && !before.lite, null);
            } catch (Exception recovery) {
                failed.addSuppressed(recovery);
            }
            throw failed;
        }
    }

    private Session session(boolean fullQist) throws Exception {
        synchronized (CONFIG_LOCK) {
            Provider wanted = provider(active());
            Session current = loaded;
            if (current != null && current.provider.equals(wanted)) {
                if (!fullQist || !current.lite || current.triedFull) return directory = current;
            } else if (current != null && directory != null && directory.provider.equals(wanted)) {
                return directory;
            }
            if (current != null && !current.provider.equals(wanted)) throw new IOException("请返回片单后加载目录");
            if (!(activity instanceof GuanyingActivity screen) || !screen.foreground()) throw new IOException("请返回片单后重试");
            return directory = activate(wanted, fullQist, null);
        }
    }

    private Session activate(Provider p, boolean fullQist, JSONArray custom) throws Exception {
        if (!(activity instanceof GuanyingActivity screen) || !screen.canChangeRuntime()) throw new IOException("请返回片单或详情后切换来源");
        if (!RUNTIME.writeLock().tryLock(2500, TimeUnit.MILLISECONDS)) throw new IOException("插件仍在完成上一次请求，可先选直连或当前插件线路，也可稍后重试本线路");
        try {
            if (!screen.canChangeRuntime()) throw new IOException("当前播放或授权会话正在使用插件");
            return loadResident(p, fullQist, custom);
        } finally {
            RUNTIME.writeLock().unlock();
        }
    }

    private Session loadResident(Provider p, boolean fullQist, JSONArray custom) throws Exception {
        loaded = null;
        Config config = Config.find(p.url(), p.name(), VodConfig.VOD);
        boolean lite = p.equals(QIST) && !fullQist;
        Session session;
        try {
            if (p.equals(QIST) && fullQist) {
                // Avoid the native loader's long connect timeout when the public mirror is unreachable.
                try (Response probe = OkHttp.newCall(OkHttp.client(3000), p.url()).execute()) {
                    if (!probe.isSuccessful()) throw new IOException("qist 配置镜像暂不可用");
                }
            }
            session = loadConfig(p, config, lite);
        } catch (Exception failed) {
            if (!p.equals(QIST) || lite) throw failed;
            session = loadConfig(p, config, true);
            session.triedFull = true;
        }
        Config selected = VodConfig.get().getConfig().update();
        SharedPreferences.Editor edit = prefs.edit().putInt("cid." + p.id(), selected.getId());
        recordPublicSite(edit, p, session.home);
        if (custom != null) edit.putString("custom", custom.toString());
        edit.apply();
        loaded = session;
        return session;
    }

    private Session loadConfig(Provider p, Config config, boolean lite) throws IOException {
        // Keep one Room configuration id across the bundled and full qist catalogues.
        String address = lite ? LOCAL_QIST : downloadUrl(p);
        Config request = address.equals(config.getUrl()) ? config : Config.objectFrom(config.toString()).url(address);
        String defaultHome = p.defaultHome().isEmpty() ? request.getHome() : p.defaultHome();
        String preferredHome = prefs.getString("home." + p.id(), defaultHome);
        request.setHome(preferredHome);
        VodConfig nativeConfig = VodConfig.get().clear().config(request);
        nativeConfig.ensureLoaded();
        if (request != config) request.setUrl(config.getUrl());
        Site site = nativeConfig.getSite(preferredHome);
        if (site.isEmpty() && !TextUtils.equals(preferredHome, defaultHome)) site = nativeConfig.getSite(defaultHome);
        if (site.isEmpty()) site = nativeConfig.getHome();
        if (site.isEmpty() || nativeConfig.getSites().isEmpty()) throw new IOException("无法载入「" + p.name() + "」的点播配置，请检查地址和网络");
        if (!nativeConfig.getHome().equals(site)) nativeConfig.setHome(site);
        return new Session(p, site, nativeConfig.getSites(), lite);
    }

    int prepareNativeFeatures() throws Exception {
        Session session = openPlayback(active());
        return cid(session.provider.id());
    }

    boolean reconcileNativeConfig() throws Exception {
        synchronized (CONFIG_LOCK) {
            Session previous = loaded;
            if (previous != null && VodConfig.get().getSites().isEmpty()) {
                if (!(activity instanceof GuanyingActivity screen) || !screen.foreground()) return false;
                Session recovered = activate(previous.provider, !previous.lite, null);
                if (previous.provider.id().equals(active())) directory = recovered;
                return false;
            }
            return adoptNativeConfig();
        }
    }

    boolean adoptNativeConfig() throws Exception {
        synchronized (CONFIG_LOCK) {
            VodConfig nativeConfig = VodConfig.get();
            Config config = nativeConfig.getConfig();
            Site home = nativeConfig.getHome();
            List<Site> sites = nativeConfig.getSites();
            if (config.isEmpty() || config.getId() < 0 || home.isEmpty() || sites.isEmpty()) return false;
            Session previous = loaded;
            if (previous != null && previous.provider.url().equals(config.getUrl()) && cid(previous.provider.id()) == config.getId()
                    && previous.home == home && previous.sites.size() == sites.size()
                    && previous.sites.get(0) == sites.get(0)) return false;

            Provider provider = null;
            for (Provider candidate : providers()) {
                if (candidate.url().equals(config.getUrl())) {
                    provider = candidate;
                    break;
                }
            }
            SharedPreferences.Editor edit = prefs.edit();
            if (provider == null) {
                String id = "custom-" + UUID.nameUUIDFromBytes(config.getUrl().getBytes(StandardCharsets.UTF_8));
                provider = new Provider(id, config.getDesc(), config.getUrl());
                JSONArray custom = new JSONArray(prefs.getString("custom", "[]"));
                custom.put(new JSONObject().put("id", id).put("name", provider.name()).put("url", provider.url()));
                edit.putString("custom", custom.toString());
            }
            recordPublicSite(edit, provider, home);
            edit.putString("active", provider.id()).putInt("cid." + provider.id(), config.getId())
                    .putString("home." + provider.id(), home.getKey()).remove("browse." + provider.id()).remove("browse." + provider.id() + ".at").apply();
            boolean sameSites = previous != null && previous.provider.equals(provider) && previous.sites.get(0) == sites.get(0);
            Session next = new Session(provider, home, sites, sameSites && previous.lite);
            next.triedFull = sameSites && previous.triedFull;
            lines.invalidate(0);
            cards.evictAll();
            pageMemory.evictAll();
            discovery.invalidate();
            directory = loaded = next;
            return true;
        }
    }

    boolean prepareCast(Config config) throws Exception {
        synchronized (CONFIG_LOCK) {
            if (config.isEmpty()) throw new IOException("投屏使用的来源配置不可用");
            Config.find(config);
            for (Provider p : providers()) if (p.url().equals(config.getUrl())) {
                openPlayback(p.id());
                return false;
            }
            throw new IOException("投屏使用的来源配置不可用");
        }
    }

    private void current(Session session) throws IOException {
        if (directory != session || !session.provider.id().equals(active())) throw new IOException("片单已切换，请重试");
    }

    private Session wexSession() throws Exception {
        if (!WEX.id().equals(active())) throw new IOException("请先切换到王二小片源");
        Session session = session(false);
        current(session);
        if (!WEX.equals(session.provider)) throw new IOException("请先切换到王二小片源");
        return session;
    }

    int prepareWex() throws Exception {
        openPlayback(WEX.id());
        return cid(WEX.id());
    }

    Result wexSetup() throws Exception {
        Site site = VodConfig.get().getSite(WEX_CONFIG_SITE);
        if (site.isEmpty()) throw new IOException("王二小当前没有提供网盘配置");
        Session owner = loaded;
        Result result = checked(lookup(() -> readResident(owner, () -> SiteApi.homeContent(site)), "读取网盘配置"));
        if (result.getTypes().isEmpty()) throw new IOException("王二小暂未返回可用的网盘配置");
        return result;
    }

    private static <T> T lookup(Callable<T> task, String operation) throws Exception {
        Future<T> future;
        try {
            future = LOOKUPS.submit(task);
        } catch (RejectedExecutionException e) {
            throw new IOException("片源正在处理其他请求，请稍后重试", e);
        }
        try {
            return future.get(25, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new IOException(operation + "超时，请重试", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception error) throw error;
            throw new IOException(operation + "失败", e.getCause());
        } finally {
            future.cancel(true);
        }
    }

    private static void recordPublicSite(SharedPreferences.Editor edit, Provider provider, Site site) {
        String key = "publicSite." + provider.id();
        if (site != null && !site.isEmpty()) edit.putString(key, site.getKey());
        else edit.remove(key);
    }

    private static boolean douban(Site site) {
        return "Douban".equalsIgnoreCase(site.getKey());
    }

    private static boolean publicDirectory(Provider provider, Site site) {
        return provider != null && site != null && !site.isEmpty();
    }

    private String pageKey(String source, String group, String sub, int page) {
        String siteKey = prefs.getString("publicSite." + source, "");
        if (siteKey.isEmpty()) siteKey = prefs.getString("home." + source, "");
        return GuanyingMetadataCache.key(source, cid(source), siteKey, group, sub, page);
    }

    private Session activeSession(String source) {
        Session s = directory;
        if (s != null && s.provider.id().equals(source)) return s;
        s = loaded;
        return s != null && s.provider.id().equals(source) ? s : null;
    }

    private String memoryPageKey(String source, String group, String sub, int page) {
        Session s = activeSession(source);
        String siteKey = s != null ? s.home.getKey() : prefs.getString("publicSite." + source, "");
        if (siteKey.isEmpty()) siteKey = prefs.getString("home." + source, "");
        return GuanyingMetadataCache.key(source, cid(source), siteKey, group, sub, page);
    }

    private JSONObject readMemoryPage(String key, String source, String group, String sub, int page, long ticket, boolean allowRefresh) {
        if (key.isEmpty()) return null;
        MemoryPage entry = pageMemory.get(key);
        if (entry == null) return null;
        long age = System.currentTimeMillis() - entry.fetchedAt();
        if (entry.generation() != ticket || age < 0 || age > MEMORY_STALE_MS) {
            pageMemory.remove(key);
            return null;
        }
        try {
            boolean stale = age > MEMORY_FRESH_MS;
            JSONObject data = restorePage(new JSONObject(entry.json())).put("stale", stale);
            if (stale && allowRefresh) refreshPage(key, source, group, sub, page, ticket);
            return data;
        } catch (JSONException ignored) {
            pageMemory.remove(key);
            return null;
        }
    }

    public JSONObject home() throws Exception {
        String source = active();
        long ticket = cache.generation();
        String memKey = memoryPageKey(source, "", "", 0);
        JSONObject cached = readMemoryPage(memKey, source, "", "", 0, ticket, true);
        if (cached != null) return cached;
        String key = pageKey(source, "", "", 0);
        JSONObject saved = cache.read(key);
        if (saved != null) {
            if (saved.optBoolean("stale")) refreshPage(key, source, "", "", 0, ticket);
            return restorePage(saved);
        }
        try {
            // A successful slow plugin read can still warm the cache after the first-screen deadline.
            return LOOKUPS.submit(() -> fetchPage(source, "", "", 0, ticket)).get(6, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            throw new IOException("片单加载较慢，可重试或切换到 qist 直连片单", timeout);
        } catch (ExecutionException error) {
            if (error.getCause() instanceof Exception cause) throw cause;
            throw new IOException("片单读取失败", error);
        }
    }

    private JSONObject restorePage(JSONObject page) throws JSONException {
        JSONArray rows = page.getJSONArray("items");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject card = rows.getJSONObject(i);
            if (card.optString("poster").isEmpty()) {
                JSONObject old = remembered(card.getString("source"), card.getString("site"), card.getString("id"));
                card.put("poster", old.optString("poster"));
            }
            artwork.restore(card);
            String key = cardKey(card.optString("source"), card.optString("site"), card.optString("id"));
            if (cards.get(key) == null) cards.put(key, card.toString());
            String title = card.optString("title").trim();
            if (!title.isEmpty()) cardTitles.put(key, title);
        }
        return page;
    }

    Session directorySession() throws Exception {
        return session(false);
    }

    private Session browseSession() throws Exception {
        Session current = loaded;
        if (current != null && !current.provider.id().equals(active())) return directory = openPlayback(active());
        Session selected = session(false);
        if (selected == loaded) return selected;
        return directory = openPlayback(active());
    }

    private Browse browse(Session s) throws Exception {
        synchronized (s) {
            current(s);
            long now = System.currentTimeMillis();
            if (s.browse != null && now >= s.browse.fetchedAt() && now - s.browse.fetchedAt() < 300_000) return s.browse;
            Result result = checked(lookup(() -> readResident(s, () -> SiteApi.homeContent(s.home)), "读取首页"));
            CatalogGroups groups = new CatalogGroups(s.home, result, douban(s.home));
            JSONArray rows = items(s, s.home, result, "", true);
            CatalogGroups.Category first = groups.first();
            if (rows.length() == 0 && first != null) {
                try {
                    Result page = readCategory(s, first, 1);
                    rows = items(s, s.home, page, "", false);
                } catch (IOException ignored) {
                    // A failed first page must still leave the other real categories accessible.
                }
            }
            if (rows.length() == 0 && first == null) throw new IOException("片源没有返回首页或分类，请重试或切换片源");
            current(s);
            return s.browse = new Browse(groups, rows.toString(), System.currentTimeMillis());
        }
    }

    private Result readCategory(Session s, CatalogGroups.Category category, int page) throws Exception {
        return checked(lookup(() -> readResident(s, () -> SiteApi.categoryContent(s.home.getKey(), category.type(), Integer.toString(page), true, new HashMap<>(category.filters()))), "读取分类"));
    }

    public JSONObject category(String group, String sub, int page, boolean refresh) throws Exception {
        String source = active();
        long ticket = cache.generation();
        String memKey = memoryPageKey(source, group, sub, page);
        if (!refresh) {
            JSONObject cached = readMemoryPage(memKey, source, group, sub, page, ticket, true);
            if (cached != null) return cached;
        }
        String key = pageKey(source, group, sub, page);
        JSONObject saved = cache.read(key);
        if (!refresh && saved != null) {
            if (saved.optBoolean("stale")) refreshPage(key, source, group, sub, page, ticket);
            return restorePage(saved);
        }
        try {
            return fetchPage(source, group, sub, page, ticket);
        } catch (Exception error) {
            if (!active().equals(source)) throw error;
            if (saved != null && key.equals(pageKey(source, group, sub, page))) return restorePage(saved).put("stale", true);
            JSONObject fallback = readMemoryPage(memKey, source, group, sub, page, ticket, false);
            if (fallback != null) return fallback.put("stale", true);
            throw error;
        }
    }

    private JSONObject fetchPage(String source, String group, String sub, int page, long ticket) throws Exception {
        if (!source.equals(active())) throw new IOException("片单已切换，请重试");
        Session s = browseSession();
        if (!s.provider.id().equals(source)) throw new IOException("片单已切换，请重试");
        Browse browse = browse(s);
        JSONObject result = new JSONObject();
        if (page == 0) {
            result.put("items", new JSONArray(browse.items())).put("groups", browse.groups().json()).put("fetchedAt", browse.fetchedAt());
        } else if (CatalogGroups.RANK.equals(group) && !browse.groups().hasRankings()) {
            current(s);
            return result.put("items", new JSONArray()).put("more", false).put("unavailable", true);
        } else {
            CatalogGroups.Category selected = browse.groups().get(group, sub);
            Result data = readCategory(s, selected, page);
            String cardGroup = CatalogGroups.RANK.equals(group) ? ("rank_list_movie".equals(selected.type()) ? "movie" : "") : group;
            JSONArray items = items(s, s.home, data, cardGroup, false);
            result.put("items", items).put("more", items.length() > 0 && more(data, page)).put("fetchedAt", System.currentTimeMillis());
        }
        current(s);
        cacheDirectory(s, source, group, sub, page, ticket, result);
        return result;
    }

    private void cacheDirectory(Session s, String source, String group, String sub, int page, long ticket, JSONObject data) {
        String cacheKey = GuanyingMetadataCache.key(source, cid(source), s.home.getKey(), group, sub, page);
        if (cacheKey.isEmpty() || ticket != cache.generation()) return;
        String serialized = data.toString();
        long fetchedAt = data.optLong("fetchedAt", System.currentTimeMillis());
        pageMemory.put(cacheKey, new MemoryPage(serialized, fetchedAt, ticket));
        try {
            REFRESHER.execute(() -> {
                try {
                    cache.save(cacheKey, ticket, new JSONObject(serialized));
                } catch (JSONException ignored) { }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    private void refreshPage(String key, String source, String group, String sub, int page, long ticket) {
        if (!(activity instanceof GuanyingActivity screen)) return;
        synchronized (refreshing) {
            if (refreshing.size() >= 2 || !refreshing.add(key)) return;
        }
        try {
            REFRESHER.execute(() -> {
                try {
                    screen.refreshCatalog(() -> {
                        Session owner = loaded;
                        if (source.equals(active()) && (owner == null || owner.provider.id().equals(source)))
                            fetchPage(source, group, sub, page, ticket);
                        return null;
                    });
                } catch (Exception ignored) {
                    // A warm page stays available while the catalog or player owns the runtime.
                } finally {
                    synchronized (refreshing) { refreshing.remove(key); }
                }
            });
        } catch (RejectedExecutionException ignored) {
            synchronized (refreshing) { refreshing.remove(key); }
        }
    }

    public JSONObject search(String query, int page) throws Exception {
        String term = query == null ? "" : query.trim();
        if (term.isEmpty()) return new JSONObject().put("items", new JSONArray()).put("more", false);
        Session s = browseSession();
        int number = Math.max(1, page);
        CatalogSearch.Search read = site -> readResident(s, () -> SiteApi.searchContent(site, term, false, Integer.toString(number)));
        List<CatalogSearch.Hits> results = new ArrayList<>();
        if (s.home.isSearchable()) {
            Result pageResult = checked(lookup(() -> read.read(s.home), "搜索片单"));
            results.add(new CatalogSearch.Hits(s.home, pageResult));
        } else {
            // Some metadata indexes disable text search. Search only film sites in this directory.
            results = CatalogSearch.run(s.home, s.sites, read);
        }
        current(s);
        JSONArray rows = new JSONArray();
        Set<String> works = new HashSet<>();
        boolean more = false;
        for (CatalogSearch.Hits hit : results) {
            JSONArray hits = items(s, hit.site(), hit.result(), "", false);
            for (int i = 0; i < hits.length(); i++) {
                JSONObject card = hits.getJSONObject(i);
                String key = card.getString("workKey");
                if (works.add(key)) rows.put(card);
            }
            more |= more(hit.result(), number);
        }
        return new JSONObject().put("items", rows).put("more", more);
    }

    JSONObject lineStart(long order, String query) throws Exception {
        String term = searchTerm(query);
        Session s = wexSession();
        int configId = cid(WEX.id());
        List<Site> sites = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (Site site : s.sites) {
            if (searchable(site) && keys.add(site.getKey())) sites.add(site);
        }
        SiteHealthStore.sortSites(sites);
        return lines.start(order, sites, site -> readResident(s, SearchTask.create(site, term, false)),
                () -> loaded == s && WEX.id().equals(active()) && configId >= 0 && VodConfig.getCid() == configId,
                (site, result) -> lineItems(s, site, checked(result), 1)
                        .put("site", site.getKey()).put("name", site.getName()));
    }

    JSONObject linePoll(String id, int after) throws IOException, JSONException {
        return lines.poll(id, after);
    }

    void lineStop(String id) {
        lines.stop(id);
    }

    void close() {
        pageMemory.evictAll();
        lines.close();
        discovery.close();
    }

    JSONObject linePage(String key, String query, int page) throws Exception {
        String term = searchTerm(query);
        Session s = wexSession();
        Site site = searchSite(s, key);
        Result result = checked(lookup(() -> readResident(s, SearchTask.create(site, term, false, Integer.toString(page))), "读取站点结果"));
        current(s);
        return lineItems(s, site, result, page);
    }

    JSONObject folder(String key, String id, int page) throws Exception {
        if (id.isEmpty()) throw new IOException("网盘目录地址为空");
        Session s = wexSession();
        Site site = searchSite(s, key);
        Result result = checked(lookup(
                () -> readResident(s, () -> SiteApi.categoryContent(site.getKey(), id, Integer.toString(page), true, new HashMap<>())),
                "读取网盘目录"));
        current(s);
        return lineItems(s, site, result, page);
    }

    private static String searchTerm(String query) throws IOException {
        String term = query.trim();
        if (term.isEmpty()) throw new IOException("请输入要搜索的片名");
        return term;
    }

    private static boolean searchable(Site site) {
        return site.isSearchable() && !site.getKey().isEmpty() && !SiteApi.PUSH.equals(site.getKey());
    }

    private static Site searchSite(Session session, String key) throws IOException {
        for (Site site : session.sites) {
            if (key.equals(site.getKey()) && searchable(site)) return site;
        }
        throw new IOException("该站点在当前片源中不可用");
    }

    private JSONObject lineItems(Session s, Site site, Result result, int page) throws JSONException {
        JSONArray rows = items(s, site, result, "", false, true);
        return new JSONObject().put("items", rows).put("more", rows.length() > 0 && more(result, page));
    }

    static Result checked(Result result) throws IOException {
        if (result.hasMsg() && result.getList().isEmpty() && result.getTypes().isEmpty()) throw new IOException(result.getMsg());
        return result;
    }

    private static boolean more(Result result, int page) {
        return !result.getList().isEmpty() && (result.getPageCount() == 0 || result.getPageCount() > page);
    }

    private JSONArray items(Session s, Site site, Result result, String group, boolean home) throws JSONException {
        return items(s, site, result, group, home, false);
    }

    private JSONArray items(Session s, Site site, Result result, String group, boolean home, boolean includeFolders) throws JSONException {
        JSONArray rows = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (Vod vod : result.getList()) {
            boolean folder = vod.isFolder();
            if ((folder && (!includeFolders || vod.getId().isEmpty())) || vod.isAction() || vod.getName().isEmpty()) continue;
            if (home && !site.getCategories().isEmpty() && !vod.getTypeName().isEmpty() && !site.getCategories().contains(vod.getTypeName())) continue;
            // Native msearch entries open a title search, and some spiders reuse the bare "msearch:" id.
            String id = vod.getId();
            if (!folder && (id.isEmpty() || id.startsWith("msearch:"))) id = "msearch:" + vod.getName();
            if (!seen.add(id)) continue;
            JSONObject row = item(s, site, id, vod, group);
            if (folder) row.put("folder", true);
            else cards.put(cardKey(s, site.getKey(), id), row.toString());
            rows.put(row);
        }
        return rows;
    }

    private String cardKey(Session s, String site, String id) {
        return cardKey(s.provider.id(), site, id);
    }

    private String cardKey(String source, String site, String id) {
        return source + "\u001f" + site + "\u001f" + id;
    }

    JSONObject remembered(String source, String site, String id) throws JSONException {
        String value = cards.get(cardKey(source, site, id));
        return value == null ? new JSONObject() : new JSONObject(value);
    }

    Collection<String> localCards() {
        return cards.snapshot().values();
    }

    Collection<String> localTitles() {
        return cardTitles.snapshot().values();
    }

    void rememberCard(JSONObject item) {
        String key = cardKey(item.optString("source"), item.optString("site"), item.optString("id"));
        cards.put(key, item.toString());
        String title = item.optString("title").trim();
        if (!title.isEmpty()) cardTitles.put(key, title);
    }

    void prefetchEnabledManifests() {
        try {
            REFRESHER.execute(() -> {
                try {
                    Set<String> enabledIds = enabled();
                    for (Provider p : providers()) {
                        if (!enabledIds.contains(p.id())) continue;
                        if (QIST.equals(p)) manifests.bundled();
                        else manifests.read(p.id(), downloadUrl(p));
                    }
                } catch (Throwable ignored) { }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    JSONObject detailFor(String origin, String site, String id) throws Exception {
        if (origin.equals(active())) return detail(site, id);
        JSONObject card = remembered(origin, site, id);
        if (card.length() == 0) throw new IOException("原片单条目已失效，请重新打开");
        return indexDetail(card);
    }

    private JSONObject item(Session s, Site site, String id, Vod vod, String group) throws JSONException {
        List<String> meta = new ArrayList<>(3);
        for (String value : List.of(vod.getYear(), vod.getArea(), vod.getTypeName())) if (!value.isEmpty()) meta.add(value);
        JSONObject card = new JSONObject().put("id", id).put("site", site.getKey()).put("siteName", site.getName())
                .put("source", s.provider.id()).put("sourceName", s.provider.name()).put("title", vod.getName())
                .put("poster", vod.getPic()).put("remarks", vod.getRemarks()).put("meta", TextUtils.join(" · ", meta))
                .put("group", group.isEmpty() ? CatalogGroups.classify(vod.getTypeName()) : group);
        artwork.attach(card, site);
        String work = s.provider.equals(WEX) && site.getKey().equals("Douban") && id.matches("[0-9]+")
                ? "catalog:" + s.provider.id() + ":" + id
                : "fp:" + WorkMatcher.work(vod.getName(), card.optString("group"), card.optString("meta")).key();
        card.put("workKey", work);
        return card;
    }

    public JSONObject detail(String site, String id) throws Exception {
        Session s = session(false);
        Site target = s.sites.stream().filter(it -> it.getKey().equals(site)).findFirst().orElseGet(Site::new);
        // A shelf entry from a previous full qist session may belong to a site outside its bundled catalogue.
        if (target.isEmpty() && SiteApi.PUSH.equals(site)) {
            target.setKey(site);
            target.setName("链接播放");
        } else if (target.isEmpty() && s.lite && loaded == s && activity.hasWindowFocus()) {
            s = session(true);
            target = VodConfig.get().getSite(site);
        }
        if (target.isEmpty() || id.isEmpty()) throw new IOException("影片所在的站点当前不可用");
        String saved = cards.get(cardKey(s, site, id));
        JSONObject card = saved == null ? new JSONObject() : new JSONObject(saved);
        if (id.startsWith("msearch:") || (s != loaded && card.length() > 0)) {
            if (card.length() == 0) {
                Vod indexed = new Vod();
                indexed.setName(id.substring("msearch:".length()));
                card = item(s, target, id, indexed, "");
            }
            current(s);
            return indexDetail(card);
        }
        Session origin = s;
        Result result = checked(lookup(() -> readResident(origin, () -> SiteApi.detailContent(site, id)), "读取影片详情"));
        current(s);
        if (result.getList().isEmpty()) {
            if (s.provider.equals(WEX) && site.equals("Douban") && card.length() > 0) return indexDetail(card);
            throw new IOException("该站点没有返回影片详情");
        }
        Vod vod = result.getVod();
        JSONObject data = item(s, target, id, vod, card.optString("group"));
        for (String field : List.of("title", "poster", "remarks", "meta")) {
            if (data.optString(field).isEmpty()) data.put(field, card.optString(field));
        }
        JSONArray routes = new JSONArray();
        WorkMatcher.Work work = WorkMatcher.work(data.optString("title"), data.optString("group"), data.optString("meta"));
        boolean hasSeriesEpisodes = false;
        for (Flag flag : vod.getFlags()) {
            JSONArray episodes = new JSONArray();
            int numbered = 0;
            if (flag.getEpisodes() != null) {
                java.util.Map<Episode, String> keys = EpisodeAligner.keys(flag.getEpisodes(), work);
                for (Episode ep : flag.getEpisodes()) {
                    String key = keys.get(ep);
                    if (key == null) continue;
                    JSONObject entry = new JSONObject().put("key", key).put("name", ep.getName()).put("url", ep.getUrl());
                    PlaybackQuality.episodeClaims(entry, ep.getName());
                    episodes.put(entry);
                    if (EPISODE_NAME.matcher(ep.getName()).matches()) numbered++;
                }
            }
            if (numbered > 1) hasSeriesEpisodes = true;
            if (episodes.length() > 0) {
                JSONObject route = new JSONObject().put("name", flag.getShow()).put("flag", flag.getFlag()).put("episodes", episodes);
                PlaybackQuality.lineClaims(route, flag, target.getName());
                String quality = PlaybackQuality.read(cid(s.provider.id()), site, id, flag.getFlag());
                if (!quality.isEmpty()) route.put("verifiedQuality", quality);
                routes.put(route);
            }
        }
        if (result.getList().size() == 1 && id.equals(vod.getId()) && routes.length() > 0)
            playDetails.put(cardKey(s, site, id), new CachedDetail(s, android.os.SystemClock.elapsedRealtime(), result));
        return data.put("description", vod.getContent()).put("routes", routes).put("canFollow", serial(data, hasSeriesEpisodes));
    }

    private static boolean serial(JSONObject data, boolean hasSeriesEpisodes) {
        String group = data.optString("group");
        return group.equals("drama") || group.equals("anime") || group.equals("variety")
                || EPISODIC.matcher(data.optString("remarks")).matches() || (!group.equals("movie") && hasSeriesEpisodes);
    }

    private static JSONObject indexDetail(JSONObject card) throws JSONException {
        return card.put("description", "").put("routes", new JSONArray()).put("indexOnly", true).put("canFollow", serial(card, false));
    }
}
