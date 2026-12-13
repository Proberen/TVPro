package com.fongmi.android.tv.guanying;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Keep;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.db.AppDatabase;
import com.fongmi.android.tv.event.RefreshEvent;
import com.fongmi.android.tv.ui.activity.VideoActivity;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

public final class GuanyingLibrary {

    private static final long REFRESH_INTERVAL = TimeUnit.MINUTES.toMillis(5);
    private static final long RETRY_INTERVAL = TimeUnit.MINUTES.toMillis(1);
    private static final int REFRESH_LIMIT = 6;
    private static final String[] CARD_FIELDS = {"source", "site", "id", "title", "poster", "remarks", "meta", "group", "canFollow", "sourceName", "siteName", "workKey", "artworkFallback", "artworkHero", "artworkThumb"};

    private final Activity activity;
    private final GuanyingCatalog catalog;
    // Only explicit subscriptions live here. FongMi owns playback positions, duration and user history deletion.
    private final SharedPreferences follows;
    private final SharedPreferences bindings;
    private final SharedPreferences dismissed;
    private final ExecutorService refresher = Executors.newSingleThreadExecutor();
    private final Set<String> pending = new HashSet<>();
    private final Map<String, Long> retryAfter = new HashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Runnable onShelfChanged;
    private volatile boolean closed;
    private final LruCache<String, Detail> details = new LruCache<>(8);
    private final LruCache<String, Hero> heroes = new LruCache<>(8);
    private record Detail(JSONObject data, JSONArray lines) {}
    private record Hero(JSONObject origin, Progress progress, String episodeKey, String label, boolean next) {}
    private record BindingsCache(PlaybackHistory index, Set<String> unresolvedSources) {}
    private BindingsCache cachedBindings;
    private Map<String, JSONObject> cachedFollows;
    private final Runnable notifyShelf = () -> {
        Runnable listener = onShelfChanged;
        if (!closed && listener != null) listener.run();
    };

    public GuanyingLibrary(Activity activity, GuanyingCatalog catalog) {
        this.activity = activity;
        this.catalog = catalog;
        follows = activity.getSharedPreferences("guanying_follows_v1", Context.MODE_PRIVATE);
        bindings = activity.getSharedPreferences("guanying_playback_bindings", Context.MODE_PRIVATE);
        dismissed = activity.getSharedPreferences("guanying_history_dismissed", Context.MODE_PRIVATE);
        EventBus.getDefault().register(this);
    }

    public void setOnShelfChanged(Runnable callback) {
        onShelfChanged = callback;
    }

    void clearDetails() {
        details.evictAll();
    }

    @Subscribe
    public void onHistorySaved(RefreshEvent event) {
        if (event.getType() == RefreshEvent.Type.HISTORY) notifyChanged();
    }

    private void notifyChanged() {
        main.removeCallbacks(notifyShelf);
        if (!closed) main.postDelayed(notifyShelf, 150);
    }

    public synchronized void close() {
        closed = true;
        onShelfChanged = null;
        cachedBindings = null;
        cachedFollows = null;
        EventBus.getDefault().unregister(this);
        main.removeCallbacks(notifyShelf);
        refresher.shutdownNow();
    }

    private synchronized BindingsCache bindingsCache() throws JSONException {
        if (cachedBindings != null) {
            boolean staleCid = false;
            for (String src : cachedBindings.unresolvedSources()) {
                if (catalog.cid(src) >= 0) { staleCid = true; break; }
            }
            if (!staleCid) return cachedBindings;
        }
        Map<String, JSONObject> byPlayback = new HashMap<>();
        Set<String> unresolvedSources = new HashSet<>();
        PlaybackHistory index = new PlaybackHistory(byPlayback);
        for (JSONObject item : followsCache().values()) index.register(physicalKey(item), item);
        for (Object raw : bindings.getAll().values()) {
            if (!(raw instanceof String text)) continue;
            JSONArray links = new JSONArray(text);
            for (int i = 0; i < links.length(); i++) {
                JSONObject link = links.getJSONObject(i);
                JSONObject origin = link.optJSONObject("origin");
                if (origin == null) continue;
                if (i == 0) index.register(physicalKey(origin), origin);
                String source = link.optString("source");
                if (catalog.cid(source) < 0) {
                    unresolvedSources.add(source);
                    continue;
                }
                String physical = physicalKey(link);
                JSONObject previous = byPlayback.get(physical);
                if (previous == null || previous.optLong("at") < link.optLong("at")) byPlayback.put(physical, link);
            }
        }
        byPlayback.forEach((physical, link) -> index.register(physical, link.optJSONObject("origin")));
        index.index();
        return cachedBindings = new BindingsCache(index, unresolvedSources);
    }

    private synchronized Map<String, JSONObject> followsCache() throws JSONException {
        if (cachedFollows != null) return cachedFollows;
        Map<String, JSONObject> parsed = new HashMap<>();
        for (Map.Entry<String, ?> entry : follows.getAll().entrySet()) {
            if (!(entry.getValue() instanceof String raw)) continue;
            parsed.put(entry.getKey(), new JSONObject(raw));
        }
        return cachedFollows = parsed;
    }

    private static boolean usableHistory(History item) {
        return item != null && item.getKey() != null && item.getPosition() > 0 && item.getCreateTime() > 0;
    }

    private static String key(String source, String site, String id) {
        return new JSONArray().put(source).put(site).put(id).toString();
    }

    private static String nativeKey(int cid, String site, String id) {
        return site + AppDatabase.SYMBOL + id + AppDatabase.SYMBOL + cid;
    }

    private static JSONObject card(JSONObject from) throws JSONException {
        JSONObject card = new JSONObject();
        for (String field : CARD_FIELDS) if (from.has(field)) card.put(field, from.get(field));
        return card;
    }

    private void checkSource(String expected) {
        if (!expected.equals(catalog.active())) throw new IllegalStateException("片源已切换，请重新打开详情");
    }

    private JSONObject detail(String source, String site, String id) throws Exception {
        Detail opened = details.get(key(source, site, id));
        if (opened != null) return opened.data();
        if (activity instanceof GuanyingActivity screen) screen.requireCatalogLock();
        JSONObject data = catalog.detailFor(source, site, id);
        if (!source.equals(data.getString("source")) || !site.equals(data.getString("site")) || !id.equals(data.getString("id")))
            throw new IllegalStateException("片源返回的条目与所选影片不一致");
        return data;
    }

    private String physicalKey(JSONObject card) {
        String source = card.optString("source"), site = card.optString("site"), id = card.optString("id");
        int cid = catalog.cid(source);
        return cid < 0 ? key(source, site, id) : nativeKey(cid, site, id);
    }

    private record Progress(JSONObject binding, History history) {}

    private Progress progress(JSONObject origin) throws JSONException {
        PlaybackHistory index = bindingsCache().index;
        String physical = physicalKey(origin);
        String work = index.identity(physical, origin);
        // A single indexed lookup across all matching aliases. Only the winner needs a full Room row.
        List<String> keys = new ArrayList<>(index.aliases(work));
        if (!keys.contains(physical)) keys.add(physical);
        long cutoff = dismissed.getLong(work, 0);
        String winning = null;
        int cid = -1;
        for (int i = 0; i < keys.size(); i += 900) {
            List<String> part = keys.subList(i, Math.min(i + 900, keys.size()));
            String marks = String.join(",", java.util.Collections.nCopies(part.size(), "?"));
            String query = "SELECT cid,[key],createTime FROM History WHERE position>0 AND createTime>? AND [key] IN (" +
                    marks + ") ORDER BY createTime DESC, [key] LIMIT 1";
            List<Object> args = new ArrayList<>();
            args.add(cutoff);
            args.addAll(part);
            try (Cursor row = AppDatabase.get().query(query, args.toArray())) {
                if (row.moveToFirst()) {
                    cid = row.getInt(0);
                    winning = row.getString(1);
                    cutoff = row.getLong(2);
                }
            }
        }
        if (winning == null) return null;
        History record = AppDatabase.get().getHistoryDao().find(cid, winning);
        if (!usableHistory(record)) return null;
        return progressFor(index, record, origin, null);
    }

    private Progress progressFor(PlaybackHistory index, History record, JSONObject origin, Map<Integer, GuanyingCatalog.Provider> sources) throws JSONException {
        JSONObject binding = index.binding(record);
        if (binding != null) return new Progress(binding, record);
        if (record.getKey().equals(physicalKey(origin))) return new Progress(origin, record);
        GuanyingCatalog.Provider provider = (sources == null ? catalog.knownSources() : sources).get(record.getCid());
        String source = provider == null ? "native-" + record.getCid() : provider.id();
        return new Progress(new JSONObject().put("source", source).put("site", record.getSiteKey()).put("id", record.getVodId()), record);
    }

    private static String episodeKey(JSONObject origin, Progress p) {
        if (p.binding.optString("flag").equals(p.history.getVodFlag()) && p.history.getVodRemarks().equals(p.binding.optString("episodeName"))
                && !p.binding.optString("episodeKey").isEmpty())
            return p.binding.optString("episodeKey");
        WorkMatcher.Work work = work(origin);
        return EpisodeAligner.key(p.history.getVodRemarks(), work.season(), work.kind().equals("movie"));
    }

    private static WorkMatcher.Work work(JSONObject origin) {
        return PlaybackHistory.work(origin);
    }

    String resumeKey(JSONObject origin, Map<String, Episode> episodes) throws JSONException {
        Progress p = progress(origin);
        if (p == null) return "";
        String key = episodeKey(origin, p);
        return episodes.containsKey(key) ? key : "";
    }

    private synchronized void remember(JSONObject origin, JSONObject binding) throws JSONException {
        String id = key(origin.getString("source"), origin.getString("site"), origin.getString("id"));
        JSONArray old = new JSONArray(bindings.getString(id, "[]"));
        JSONArray recent = new JSONArray().put(binding);
        for (int i = 0; i < old.length() && recent.length() < 4; i++) {
            JSONObject item = old.getJSONObject(i);
            if (!item.optString("source").equals(binding.optString("source")) || !item.optString("site").equals(binding.optString("site"))
                    || !item.optString("id").equals(binding.optString("id"))) recent.put(item);
        }
        SharedPreferences.Editor edit = bindings.edit();
        if (!bindings.contains(id) && bindings.getAll().size() >= 250) {
            String oldest = null;
            long time = Long.MAX_VALUE;
            for (Map.Entry<String, ?> entry : bindings.getAll().entrySet()) {
                JSONObject first = new JSONArray((String) entry.getValue()).optJSONObject(0);
                if (first != null && first.optLong("at") < time) { oldest = entry.getKey(); time = first.optLong("at"); }
            }
            if (oldest != null) edit.remove(oldest);
        }
        edit.putString(id, recent.toString()).apply();
        cachedBindings = null;
    }

    JSONObject playBound(JSONObject origin, GuanyingCatalog.Session owner, String id, String site,
                         String flag, String selectedKey, Episode ep, String nextName) throws Exception {
        return playBound(origin, owner, id, site, flag, selectedKey, ep, nextName, null);
    }

    JSONObject playBound(JSONObject origin, GuanyingCatalog.Session owner, String id, String site,
                         String flag, String selectedKey, Episode ep, String nextName, Result checkedDetail) throws Exception {
        String source = owner.provider.id();
        return launchBound(origin, owner, source, catalog.cid(source), id, site, flag, selectedKey, ep, nextName,
                null, null, null, checkedDetail);
    }

    JSONObject playDirect(JSONObject origin, String source, int cid, String id, String site, String flag,
                          String selectedKey, Episode ep, DirectPlayback direct) throws Exception {
        return playDirect(origin, source, cid, id, site, flag, selectedKey, ep, direct.save(), direct, null);
    }

    private JSONObject playDirect(JSONObject origin, String source, int cid, String id, String site, String flag,
                          String selectedKey, Episode ep, String token, DirectPlayback direct, Progress known) throws Exception {
        if (!direct.matches(source, flag, ep.getUrl())) throw new IllegalStateException("直连剧集已变更，请返回详情重新选择");
        return launchBound(origin, null, source, cid, id, site, flag, selectedKey, ep, null, token, direct, known, null);
    }

    private JSONObject launchBound(JSONObject origin, GuanyingCatalog.Session owner, String source, int cid, String id,
                                   String site, String flag, String selectedKey, Episode ep, String nextName, String token,
                                   DirectPlayback direct, Progress known, Result checkedDetail) throws Exception {
        GuanyingActivity screen = (GuanyingActivity) activity;
        GuanyingActivity.Presentation request = screen.requestPresentation();
        if (request == null || !catalog.enabled().contains(source)) throw new IllegalStateException("播放来源已切换，请重新选择");
        Progress p = known == null ? progress(origin) : known;
        long position = 0;
        if (p != null && p.history.getPosition() > 0 && !LibraryEpisodes.complete(p.history)
                && selectedKey.equals(episodeKey(origin, p))) position = p.history.getPosition();
        if (selectedKey.equals(request.seekKey()) && request.seekPosition() >= 0) position = request.seekPosition();
        Result detail = direct != null ? direct.detail() : checkedDetail != null ? checkedDetail : catalog.takeDetail(owner, site, id);
        if (detail != null && !selectedInDetail(detail, id, flag, ep)) {
            if (direct != null) throw new IllegalStateException("直连线路的集名或地址已更新，请重新选择");
            detail = null;
        }
        Result media = direct == null ? null : direct.player(flag, ep.getUrl());
        History history = p != null && p.history.getCid() == cid && nativeKey(cid, site, id).equals(p.history.getKey()) ? p.history : null;
        String handoff = GuanyingPlaybackHandoff.put(cid, site, id, flag, LibraryEpisodes.fingerprint(ep.getUrl()),
                new GuanyingPlaybackHandoff.Snapshot(request.id(), direct, detail, media, history));
        long start = position;
        FutureTask<Void> launch = new FutureTask<>(() -> {
            if (closed || !activity.hasWindowFocus() || !screen.canChangeRuntime() || cid < 0
                    || (direct == null && (GuanyingCatalog.currentResident() != owner || VodConfig.getCid() != cid)))
                throw new IllegalStateException("请返回影片详情后继续播放");
            screen.withPlaybackPresentation(request, source, origin, () -> screen.openPlaybackScreen(() ->
                    VideoActivity.startEpisode(activity, site, id, origin.optString("title"), origin.optString("poster"),
                            cid, flag, ep.getName(), ep.getUrl(), start, token, handoff)));
            return null;
        });
        java.util.concurrent.Callable<Void> present = () -> {
            activity.runOnUiThread(launch);
            try { return launch.get(); }
            catch (ExecutionException e) {
                if (e.getCause() instanceof Exception cause) throw cause;
                throw e;
            } finally { launch.cancel(false); }
        };
        if (owner == null) present.call();
        else catalog.readResident(owner, present);
        return new JSONObject().put("playing", true);
    }

    static boolean selectedInDetail(Result result, String id, String flag, Episode selected) {
        if (result.getList().size() != 1 || !id.equals(result.getVod().getId())) return false;
        for (Flag line : result.getVod().getFlags()) if (flag.equals(line.getFlag()) && line.getEpisodes() != null)
            for (Episode ep : line.getEpisodes()) if (selected.getName().equals(ep.getName()) && selected.getUrl().equals(ep.getUrl())) return true;
        return false;
    }

    void rememberSelection(JSONObject origin, String source, String site, String id, String flag, String episodeKey,
                           String episodeName, String token, String nextName) throws JSONException {
        JSONObject binding = new JSONObject().put("source", source).put("site", site).put("id", id).put("flag", flag)
                .put("episodeKey", episodeKey).put("episodeName", episodeName).put("directToken", token)
                .put("at", System.currentTimeMillis()).put("origin", card(origin));
        if (nextName != null && !nextName.isEmpty()) binding.put("nextEpisodeName", nextName);
        remember(origin, binding);
    }

    private String sourceName(String source) throws Exception {
        JSONArray sources = catalog.sources().getJSONArray("sources");
        for (int i = 0; i < sources.length(); i++) {
            JSONObject item = sources.getJSONObject(i);
            if (source.equals(item.getString("id"))) return item.getString("name");
        }
        return source;
    }

    private JSONObject snapshot(JSONObject data, JSONArray episodes, String sourceName) throws JSONException {
        return card(data).put("sourceName", sourceName).put("lines", episodes);
    }

    private static void retainMetadata(JSONObject fresh, JSONObject stored) throws JSONException {
        for (String field : CARD_FIELDS) {
            if (fresh.optString(field).isEmpty() && stored.has(field)) fresh.put(field, stored.get(field));
        }
        fresh.put("canFollow", true);
    }

    public JSONObject enrich(JSONObject data) throws Exception {
        String source = data.getString("source");
        String site = data.getString("site");
        String id = data.getString("id");
        String key = key(source, site, id);
        JSONArray lines = LibraryEpisodes.summary(data.getJSONArray("routes"));
        boolean followed;
        synchronized (this) {
            String value = follows.getString(key, null);
            followed = value != null;
            if (followed) {
                JSONObject stored = new JSONObject(value);
                retainMetadata(data, stored);
                if (!data.optBoolean("indexOnly") || stored.getJSONArray("lines").length() == 0) {
                    JSONObject fresh = snapshot(data, lines, stored.getString("sourceName"));
                    store(key, fresh, stored.getLong("followedAt"));
                }
            }
            // Keep the detail the viewer selected even if a background refresh sees a newer playlist.
            details.put(key, new Detail(new JSONObject(data.toString()), lines));
        }
        int cid = catalog.dataCid(source);
        data.put("kept", cid >= 0 && Keep.find(cid, nativeKey(cid, site, id)) != null);
        Progress last = progress(data);
        JSONObject result = LibraryEpisodes.describe(data, lines, last == null ? null : last.history, followed, true);
        result.put("historyWorkKey", bindingsCache().index.identity(physicalKey(data), data));
        decorateProgress(result, last);
        return result;
    }

    private void decorateProgress(JSONObject item, Progress last) throws JSONException {
        if (last != null) {
            item.put("lastSource", last.binding.optString("source")).put("lastSite", last.binding.optString("site"))
                    .put("lastId", last.binding.optString("id")).put("lastFlag", last.history.getVodFlag()).put("lastEpisodeKey", episodeKey(item, last));
            if (last.history.getPosition() > 0 && !LibraryEpisodes.complete(last.history)) item.put("state", "partial")
                    .put("label", LibraryEpisodes.partialLabel(last.history, item.optBoolean("canFollow")))
                    .put("progress", LibraryEpisodes.percent(last.history)).put("available", true).put("playLabel", "继续播放")
                    .put("updatedAt", last.history.getCreateTime());
        } else if ("unavailable".equals(item.optString("state")) && item.optString("source").equals(catalog.active()) && !catalog.enabled().isEmpty()) {
            item.put("state", "discover").put("label", "打开详情查看播放线路").put("playLabel", "查看线路");
        }
    }

    public JSONObject setKeep(String source, String site, String id, boolean kept) throws Exception {
        if (site.isEmpty() || id.isEmpty() || site.contains(AppDatabase.SYMBOL) || id.contains(AppDatabase.SYMBOL))
            throw new IllegalArgumentException("此条目不支持收藏");
        JSONObject data = detail(source, site, id);
        int cid = catalog.dataCid(source);
        if (cid < 0) throw new IllegalStateException("片单尚未就绪");
        String key = nativeKey(cid, site, id);
        Keep keep = Keep.find(cid, key);
        if (kept && keep == null) {
            keep = new Keep();
            keep.setKey(key);
            keep.setCid(cid);
            keep.setVodPic(data.optString("poster"));
            keep.setVodName(data.getString("title"));
            keep.setSiteName(data.optString("siteName"));
            keep.setCreateTime(System.currentTimeMillis());
            keep.save();
            RefreshEvent.keep();
        } else if (!kept && keep != null) {
            keep.delete();
            RefreshEvent.keep();
        }
        return new JSONObject().put("kept", kept);
    }

    public JSONObject follow(String source, String site, String id) throws Exception {
        String key = key(source, site, id);
        synchronized (this) {
            if (follows.contains(key)) return unfollow(source, site, id);
        }
        JSONObject data = detail(source, site, id);
        if (!data.optBoolean("canFollow")) throw new IllegalStateException("此条目不支持追剧");
        JSONObject fresh = snapshot(data, LibraryEpisodes.summary(data.getJSONArray("routes")), sourceName(source));
        synchronized (this) {
            store(key, fresh, System.currentTimeMillis());
        }
        return new JSONObject().put("followed", true);
    }

    public synchronized JSONObject unfollow(String source, String site, String id) throws JSONException {
        String key = key(source, site, id);
        follows.edit().remove(key).apply();
        cachedFollows = null;
        cachedBindings = null;
        retryAfter.remove(key);
        return new JSONObject().put("followed", false);
    }

    private void store(String key, JSONObject data, long followedAt) throws JSONException {
        data.put("followedAt", followedAt).put("checkedAt", System.currentTimeMillis());
        follows.edit().putString(key, data.toString()).apply();
        cachedFollows = null;
        cachedBindings = null;
    }

    public JSONObject play(String site, String id, int route, int episode, boolean resume) throws Exception {
        String source = catalog.active();
        if (resume) {
            JSONObject origin = catalog.remembered(source, site, id).put("source", source).put("site", site).put("id", id);
            Progress p = progress(origin);
            if (p != null && p.binding.has("origin") && !LibraryEpisodes.complete(p.history)) {
                JSONObject stored = p.binding.getJSONObject("origin");
                String originalSite = p.binding.getString("site"), physicalId = p.binding.getString("id");
                String physicalSource = p.binding.getString("source");
                if (p.binding.has("directToken")) return resumeDirect(stored, p, episodeKey(stored, p));
                GuanyingCatalog.Session owner = catalog.openSiteForPlay(physicalSource, originalSite);
                return launchBound(stored, owner, physicalSource, p.history.getCid(), physicalId, originalSite, p.history.getVodFlag(),
                        episodeKey(stored, p), p.history.getEpisode(), null, null, null, p, null);
            }
        }
        JSONObject data = detail(source, site, id);
        JSONArray routes = data.getJSONArray("routes");
        if (resume) {
            Progress last = progress(data);
            JSONObject target = LibraryEpisodes.describe(card(data), LibraryEpisodes.summary(routes),
                    last == null ? null : last.history, follows.contains(key(source, site, id)), true);
            route = target.getInt("targetRoute");
            episode = target.getInt("targetEpisode");
        }
        JSONObject line = routes.optJSONObject(route);
        JSONObject selected = line == null ? null : line.getJSONArray("episodes").optJSONObject(episode);
        if (selected == null) throw new IllegalArgumentException("所选线路或剧集已不可用");
        GuanyingCatalog.Session owner = catalog.openSiteForPlay(source, site);
        Episode ep = Episode.create(selected.optString("name"), selected.optString("url"));
        String selectedKey = selected.getString("key");
        JSONArray entries = line.getJSONArray("episodes");
        Map<String, String> labels = new HashMap<>();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.getJSONObject(i);
            labels.put(entry.getString("key"), entry.getString("name"));
        }
        return playBound(data, owner, id, site, line.optString("flag", line.optString("name")), selectedKey, ep,
                labels.get(EpisodeAligner.successorKey(selectedKey, labels.keySet())));
    }

    private JSONObject resumeDirect(JSONObject origin, Progress p, String key) throws Exception {
        String source = p.binding.getString("source"), siteKey = p.binding.getString("site"), id = p.binding.getString("id");
        int cid = p.history.getCid();
        String flag = p.history.getVodFlag(), token = p.binding.getString("directToken");
        if (DirectPlayback.saved(token)) {
            DirectPlayback saved = DirectPlayback.load(token, cid, siteKey, id);
            if (key.equals(episodeKey(origin, p)) && saved.matches(source, flag, p.history.getEpisodeUrl()))
                return playDirect(origin, source, cid, id, siteKey, flag, key, p.history.getEpisode(), token, saved, p);
            Map<String, Episode> episodes = originalLine(saved.detail(), id, flag, work(origin));
            if (matchesResume(origin, p, key, episodes)) return playDirect(origin, source, cid, id, siteKey, flag, key, episodes.get(key), token, saved, p);
        }
        // Playlists are bounded. The history keeps the permanent identity, so reopen only its original site and VOD.
        if (activity instanceof GuanyingActivity screen) screen.requireCatalogLock();
        GuanyingCatalog.Provider provider = catalog.provider(source);
        SourceManifest.Source manifest = source.equals("qist") ? catalog.manifests.bundled() : null;
        if (manifest == null || manifest.sites().stream().noneMatch(site -> site.getKey().equals(siteKey)))
            manifest = catalog.manifests.read(source, GuanyingCatalog.downloadUrl(provider));
        for (Site site : manifest.sites()) {
            if (!site.getKey().equals(siteKey)) continue;
            Map<String, Episode> episodes = originalLine(manifest.reader().detail(site, id), id, flag, work(origin));
            if (!matchesResume(origin, p, key, episodes)) continue;
            DirectPlayback binding = DirectPlayback.capture(source, cid, site, manifest.reader(), id, flag,
                    origin.optString("title"), origin.optString("poster"), episodes);
            if (binding != null) return playDirect(origin, source, cid, id, siteKey, flag, key, episodes.get(key), binding.save(), binding, p);
        }
        throw new IllegalStateException("原线路或剧集已更新，请返回影片详情重新选择");
    }

    static String nextName(String key, Map<String, Episode> line) {
        Episode next = line.get(EpisodeAligner.successorKey(key, line.keySet()));
        return next == null ? "" : next.getName();
    }

    private static boolean matchesResume(JSONObject origin, Progress progress, String selected, Map<String, Episode> line) {
        String seen = episodeKey(origin, progress);
        return line.containsKey(selected) && (selected.equals(seen) || selected.equals(EpisodeAligner.successorKey(seen, line.keySet())));
    }

    private static Map<String, Episode> originalLine(Result result, String id, String flag, WorkMatcher.Work work) {
        Map<String, Episode> episodes = new LinkedHashMap<>();
        boolean matched = false;
        for (Vod vod : result.getList()) {
            if (!id.equals(vod.getId())) continue;
            for (Flag line : vod.getFlags()) {
                if (!flag.equals(line.getFlag()) || line.getEpisodes() == null) continue;
                if (matched) return Map.of();
                matched = true;
                Map<Episode, String> keys = EpisodeAligner.keys(line.getEpisodes(), work);
                for (Episode ep : line.getEpisodes()) if (keys.containsKey(ep)) episodes.putIfAbsent(keys.get(ep), ep);
            }
        }
        return episodes;
    }

    private static final String HISTORY_COLUMNS = "SELECT cid, [key], position, duration, createTime, vodName, vodFlag, vodRemarks, episodeUrl, vodPic ";

    private static History historyRow(Cursor row) {
        int cid = row.getInt(0);
        History record = new History().cid(cid);
        record.setKey(row.getString(1));
        record.setPosition(row.getLong(2));
        record.setDuration(row.getLong(3));
        record.setCreateTime(row.getLong(4));
        record.setVodName(row.getString(5));
        record.setVodFlag(row.getString(6));
        record.setVodRemarks(row.getString(7));
        record.setEpisodeUrl(row.getString(8));
        record.setVodPic(row.getString(9));
        return record;
    }

    // Keep the home query bounded. Older subscriptions can fall outside the recent window.
    private List<History> recentHistory(PlaybackHistory index, List<JSONObject> subscriptions) {
        List<History> rows = new ArrayList<>();
        String query = HISTORY_COLUMNS + "FROM History WHERE position > 0 AND createTime > 0 ORDER BY createTime DESC, [key] LIMIT 240";
        try (Cursor recent = AppDatabase.get().query(query, new Object[0])) {
            while (recent.moveToNext()) rows.add(historyRow(recent));
        }
        Set<String> pending = new HashSet<>();
        for (JSONObject item : subscriptions) {
            String physical = physicalKey(item);
            pending.add(physical);
            pending.addAll(index.aliases(index.identity(physical, item)));
        }
        for (History h : rows) pending.remove(h.getKey());
        List<String> keys = new ArrayList<>(pending);
        for (int i = 0; i < keys.size(); i += 900) {
            List<String> part = keys.subList(i, Math.min(i + 900, keys.size()));
            String marks = String.join(",", java.util.Collections.nCopies(part.size(), "?"));
            String sql = HISTORY_COLUMNS + "FROM History WHERE position > 0 AND [key] IN (" + marks + ")";
            try (Cursor older = AppDatabase.get().query(sql, part.toArray())) {
                while (older.moveToNext()) rows.add(historyRow(older));
            }
        }
        return rows;
    }

    JSONObject heroResume() throws JSONException {
        JSONObject result = new JSONObject().put("item", JSONObject.NULL).put("resumeKey", "").put("episodeKey", "")
                .put("episodeLabel", "").put("progress", 0).put("next", false);
        String sql = HISTORY_COLUMNS
                + "FROM History WHERE position > 0 AND duration > 0 AND createTime > 0 AND vodName != '' "
                + "AND vodFlag != '' AND vodRemarks != '' AND instr([key], ?) != 1 ORDER BY createTime DESC, [key] LIMIT 40";
        AppDatabase db = AppDatabase.get();
        try (Cursor recent = db.query(sql, new Object[]{SiteApi.PUSH + AppDatabase.SYMBOL})) {
            if (!recent.moveToFirst()) return result;
            Map<Integer, GuanyingCatalog.Provider> sources = null;
            PlaybackHistory index = bindingsCache().index;
            Set<String> seen = new HashSet<>();
            do {
                History record = historyRow(recent);
                int cid = record.getCid();
                if (!mediaHistory(record)) continue;
                String work = index.identity(record);
                if (!seen.add(work) || dismissed.getLong(work, 0) >= record.getCreateTime()) continue;
                if (record.getPosition() < 15_000L && LibraryEpisodes.percent(record) < 2) continue;
                if (sources == null) sources = catalog.knownSources();
                Hero hero = hero(record, sources.get(cid), index.binding(record));
                if (hero == null) continue;
                hero.origin.put("historyWorkKey", work);
                String token = UUID.randomUUID().toString();
                heroes.put(token, hero);
                return result.put("item", hero.origin).put("resumeKey", token).put("episodeKey", hero.episodeKey)
                        .put("episodeLabel", hero.label).put("progress", hero.next ? 0 : LibraryEpisodes.percent(record)).put("next", hero.next);
            } while (recent.moveToNext());
        }
        return result;
    }

    private static boolean mediaHistory(History h) {
        if (h == null || h.getKey() == null || h.getKey().indexOf(AppDatabase.SYMBOL) <= 0) return false;
        String site = h.getSiteKey(), id = h.getVodId(), name = h.getVodName();
        return !site.isEmpty() && !SiteApi.PUSH.equals(site) && !id.isEmpty() && h.getKey().equals(nativeKey(h.getCid(), site, id))
                && name != null && !name.isBlank() && !name.contains("://") && h.getVodFlag() != null && !h.getVodFlag().isBlank()
                && !h.getVodRemarks().isBlank() && h.getPosition() > 0 && h.getDuration() > 0
                && !site.equalsIgnoreCase("local") && !site.equalsIgnoreCase("ugreen_nas") && !site.contains("本地") && WorkMatcher.eligible(site, "", WorkMatcher.work(name, "", site).kind())
                && !id.matches("(?i)^(?:file:|content:|smb:|/).*") && !h.getEpisodeUrl().matches("(?i)^(?:file:|content:|smb:).*");
    }

    private Hero hero(History h, GuanyingCatalog.Provider provider, JSONObject link) throws JSONException {
        String site = h.getSiteKey(), id = h.getVodId(), name = h.getVodName();
        String source = provider == null ? "native-" + h.getCid() : provider.id();
        String physical = key(source, site, id);
        boolean finished = LibraryEpisodes.complete(h);
        if (finished && link == null && details.get(physical) == null && !followsCache().containsKey(physical)) return null;
        JSONObject origin = link == null ? nativeCard(provider, h.getCid(), h.getKey(), name, h.getVodPic(), h.getCreateTime()) : card(link.getJSONObject("origin"));
        if (origin == null || origin.optString("title").isBlank()) return null;
        if (link == null) link = new JSONObject().put("source", source).put("site", site).put("id", id);
        Progress p = new Progress(link, h);
        String seen = episodeKey(origin, p), selected = seen, label = h.getVodRemarks();
        if (seen.isEmpty() || "name:".equals(seen)) return null;
        if (finished) {
            WorkMatcher.Work work = work(origin);
            label = knownSuccessor(work, p, physical, seen);
            if (label.isEmpty()) return null;
            selected = EpisodeAligner.key(label, work.season(), false);
        }
        origin.put("lastSource", source).put("lastSite", site).put("lastId", id).put("lastFlag", h.getVodFlag())
                .put("lastEpisodeKey", seen).put("updatedAt", h.getCreateTime());
        if (origin.optString("poster").isEmpty() && h.getVodPic() != null) origin.put("poster", h.getVodPic());
        catalog.artwork.restore(origin);
        catalog.rememberCard(origin);
        return new Hero(origin, p, selected, label, finished);
    }

    private String knownSuccessor(WorkMatcher.Work work, Progress p, String physical, String seen) throws JSONException {
        JSONObject binding = p.binding;
        String flag = p.history.getVodFlag();
        if (flag.equals(binding.optString("flag")) && seen.equals(binding.optString("episodeKey"))) {
            String name = binding.optString("nextEpisodeName");
            String key = EpisodeAligner.key(name, work.season(), false);
            if (!name.isEmpty() && key.equals(EpisodeAligner.successorKey(seen, List.of(seen, key)))) return name;
        }
        if (binding.has("directToken")) {
            try {
                String id = binding.getString("id");
                DirectPlayback saved = DirectPlayback.load(binding.getString("directToken"), p.history.getCid(), binding.getString("site"), id);
                Map<String, Episode> episodes = originalLine(saved.detail(), id, flag, work);
                String name = nextName(seen, episodes);
                if (!name.isEmpty()) return name;
            } catch (java.io.IOException ignored) {
                // An evicted direct playlist can still have a locally known follow/detail summary.
            }
        }
        Detail opened = details.get(physical);
        JSONArray lines = opened == null ? null : opened.lines;
        if (lines == null || lines.length() == 0) {
            JSONObject saved = followsCache().get(physical);
            if (saved == null) return "";
            lines = saved.getJSONArray("lines");
        }
        for (int i = 0; i < lines.length(); i++) {
            JSONObject line = lines.getJSONObject(i);
            if (!flag.equals(line.getString("flag"))) continue;
            JSONArray episodes = line.getJSONArray("episodes");
            Map<String, String> labels = new HashMap<>();
            for (int j = 0; j < episodes.length(); j++) {
                String label = episodes.getJSONArray(j).getString(0);
                String key = EpisodeAligner.key(label, work.season(), false);
                labels.merge(key, label, (first, duplicate) -> "");
            }
            if (!labels.getOrDefault(seen, "").isEmpty()) return labels.getOrDefault(EpisodeAligner.successorKey(seen, labels.keySet()), "");
        }
        return "";
    }

    JSONObject resumeHero(String token) throws Exception {
        Hero hero = heroes.get(token);
        if (hero == null) throw new IllegalStateException("续播记录已更新，请返回首页");
        JSONObject fallback = new JSONObject().put("fallback", true).put("episodeKey", hero.episodeKey);
        History before = hero.progress.history;
        Progress latest = progress(hero.origin);
        if (latest == null || !before.getKey().equals(latest.history.getKey())) return fallback;
        History current = latest.history;
        // Exit writes can refresh the same episode after the home card was painted.
        if (!mediaHistory(current) || current.getCreateTime() <= 0 || hero.next != LibraryEpisodes.complete(current)
                || !before.getVodFlag().equals(current.getVodFlag())
                || !before.getVodRemarks().equals(current.getVodRemarks()) || !before.getEpisodeUrl().equals(current.getEpisodeUrl())) return fallback;
        JSONObject link = hero.progress.binding;
        Progress progress = new Progress(link, current);
        String source = link.getString("source"), site = link.getString("site"), id = link.getString("id");
        GuanyingCatalog.Provider owner = catalog.knownSources().get(current.getCid());
        if (owner == null || !owner.id().equals(source) || !catalog.enabled().contains(source)
                || !(activity instanceof GuanyingActivity screen) || !screen.canChangeRuntime()) return fallback;
        try {
            if (link.has("directToken")) {
                resumeDirect(hero.origin, progress, hero.episodeKey);
            } else {
                GuanyingCatalog.Session session = catalog.openSiteForPlay(source, site);
                if (catalog.cid(source) != current.getCid()) return fallback;
                Result detail = catalog.playbackDetail(session, site, id);
                Map<String, Episode> line = originalLine(detail, id, current.getVodFlag(), work(hero.origin));
                if (!matchesResume(hero.origin, progress, hero.episodeKey, line)) return fallback;
                launchBound(hero.origin, session, source, current.getCid(), id, site, current.getVodFlag(), hero.episodeKey,
                        line.get(hero.episodeKey), nextName(hero.episodeKey, line), null, null, progress, detail);
            }
            return new JSONObject().put("opened", true);
        } catch (InterruptedException | GuanyingActivity.NeedsCatalogLock interrupted) {
            throw interrupted;
        } catch (Exception unavailable) {
            return fallback;
        }
    }

    private static String historyIdentity(PlaybackHistory index, History h) {
        return index.binding(h) != null || mediaHistory(h) ? index.identity(h) : h.getKey();
    }

    private Map<String, History> latestHistory(PlaybackHistory index, List<History> rows) {
        Map<String, History> latest = new HashMap<>();
        for (History h : rows) {
            if (h.getKey() == null) continue;
            String work = historyIdentity(index, h);
            if (dismissed.contains(work) && dismissed.getLong(work, 0) >= h.getCreateTime()) continue;
            History old = latest.get(work);
            if (old == null || (usableHistory(h) != usableHistory(old) ? usableHistory(h)
                    : h.getCreateTime() > old.getCreateTime() || h.getCreateTime() == old.getCreateTime()
                    && h.getKey().compareTo(old.getKey()) < 0)) latest.put(work, h);
        }
        return latest;
    }

    List<History> historyForManagement(int cid) {
        List<History> rows = History.get(cid);
        try {
            PlaybackHistory index = bindingsCache().index;
            Map<String, History> latest = latestHistory(index, AppDatabase.get().getHistoryDao().findAll());
            // The native management dialog can only launch items from its resident site.
            List<History> visible = new ArrayList<>();
            for (History h : rows) {
                History winner = latest.get(historyIdentity(index, h));
                if (winner != null && h.getKey().equals(winner.getKey())) visible.add(h);
            }
            return visible;
        } catch (JSONException invalid) {
            return rows;
        }
    }

    void forgetProgress(History item) {
        forgetProgress(List.of(item));
    }

    // Deletion is still owned by FongMi. Hide older copies without deleting another site's Room data.
    void forgetProgress(List<History> items) {
        try {
            PlaybackHistory index = bindingsCache().index;
            SharedPreferences.Editor edit = dismissed.edit();
            for (History h : items) {
                String work = historyIdentity(index, h);
                edit.putLong(work, Math.max(h.getCreateTime(), dismissed.getLong(work, 0)));
            }
            edit.apply();
        } catch (JSONException invalid) {
            // A corrupt binding must not prevent deletion of the physical history.
        }
    }

    public JSONObject shelf() throws Exception {
        String source = catalog.active();
        int cid = catalog.cid(source);
        PlaybackHistory index = bindingsCache().index;
        Map<Integer, GuanyingCatalog.Provider> known = catalog.knownSources();
        List<JSONObject> watch = new ArrayList<>();
        List<JSONObject> following = new ArrayList<>();
        List<JSONObject> toRefresh = new ArrayList<>();
        List<JSONObject> subscriptions = new ArrayList<>(followsCache().values());
        Map<String, History> records = latestHistory(index, recentHistory(index, subscriptions));
        subscriptions.sort(Comparator.comparing((JSONObject o) -> !source.equals(o.optString("source")))
                .thenComparing(Comparator.comparingLong((JSONObject o) -> o.optLong("followedAt")).reversed()));
        Set<String> followed = new HashSet<>();
        for (JSONObject stored : subscriptions) {
            boolean active = source.equals(stored.getString("source"));
            String work = index.identity(physicalKey(stored), stored);
            if (!followed.add(work)) continue;
            History h = records.remove(work);
            if (!usableHistory(h)) h = null;
            if (!active && h != null && !LibraryEpisodes.complete(h)) {
                JSONObject link = index.binding(h);
                JSONObject origin = link == null ? null : link.optJSONObject("origin");
                if (origin != null && source.equals(origin.optString("source"))) {
                    JSONObject item = card(origin).put("followed", true).put("historyWorkKey", work);
                    decorateProgress(item, new Progress(link, h));
                    catalog.artwork.restore(item);
                    watch.add(item);
                    continue;
                }
            }
            JSONObject item = LibraryEpisodes.describe(card(stored), stored.getJSONArray("lines"), h, true, active);
            item.put("historyWorkKey", work).put("updatedAt", Math.max(stored.getLong("followedAt"), h == null ? 0 : h.getCreateTime()));
            if (active) {
                decorateProgress(item, h == null ? null : progressFor(index, h, stored, known));
                toRefresh.add(stored);
            }
            catalog.artwork.restore(item);
            String state = item.getString("state");
            if (state.equals("new") || state.equals("partial") || state.equals("ready")) watch.add(item);
            else following.add(item);
        }
        GuanyingCatalog.Provider activeProvider = known.get(cid);
        for (Map.Entry<String, History> entry : records.entrySet()) {
            History h = entry.getValue();
            if (!usableHistory(h) || LibraryEpisodes.complete(h)) continue;
            JSONObject link = index.binding(h);
            JSONObject origin = link == null ? null : link.optJSONObject("origin");
            if (origin == null || !source.equals(origin.optString("source"))) {
                if (h.getCid() != cid) continue;
                origin = nativeCard(activeProvider, cid, h.getKey(), h.getVodName(), h.getVodPic(), h.getCreateTime());
                if (origin == null) continue;
            }
            JSONObject item = card(origin).put("followed", false).put("historyWorkKey", entry.getKey());
            decorateProgress(item, new Progress(link == null ? origin : link, h));
            catalog.artwork.restore(item);
            watch.add(item);
        }
        Comparator<JSONObject> recentFirst = Comparator.comparingLong((JSONObject o) -> o.optLong("updatedAt")).reversed();
        watch.sort(Comparator.comparingInt(GuanyingLibrary::priority).thenComparing(recentFirst));
        following.sort(Comparator.comparingInt(GuanyingLibrary::priority).thenComparing(recentFirst));
        toRefresh.sort(Comparator.comparingLong(o -> o.optLong("checkedAt")));
        for (JSONObject stored : toRefresh) scheduleRefresh(stored);
        checkSource(source);
        return new JSONObject().put("watch", new JSONArray(watch)).put("following", new JSONArray(following));
    }

    static String displayTitle(String name, String id) {
        String title = name == null || name.isBlank() ? id : name.trim();
        if (title == null || title.isBlank()) return "外部媒体";
        if (!title.matches("(?is)^(?:https?|content|file|smb|rtsp|rtmp|magnet|thunder|ed2k):.*")) return title;
        android.net.Uri uri = android.net.Uri.parse(title);
        String last = uri.isHierarchical() ? uri.getLastPathSegment() : null;
        if (last != null && !last.isBlank() && last.length() <= 80 && !last.matches("(?i)[0-9a-f._-]{24,}")) return last;
        return uri.getHost() == null ? "外部媒体" : "链接播放 · " + uri.getHost();
    }

    JSONObject feature(boolean history) throws Exception {
        Map<Integer, GuanyingCatalog.Provider> known = catalog.knownSources();
        List<JSONObject> items = new ArrayList<>();
        if (history) {
            PlaybackHistory index = bindingsCache().index;
            for (Map.Entry<String, History> entry : latestHistory(index, AppDatabase.get().getHistoryDao().findAll()).entrySet()) {
                History h = entry.getValue();
                JSONObject link = index.binding(h);
                JSONObject origin = link == null ? null : link.optJSONObject("origin");
                // Reopening a history card must not replace the catalog identity with a playback mirror.
                JSONObject item = origin != null && catalog.active().equals(origin.optString("source"))
                        ? card(origin).put("updatedAt", h.getCreateTime())
                        : nativeCard(known.get(h.getCid()), h.getCid(), h.getKey(), h.getVodName(), h.getVodPic(), h.getCreateTime());
                if (item != null) items.add(item.put("historyWorkKey", entry.getKey()).put("remarks", h.getVodRemarks()).put("label", h.getPosition() <= 0 ? "尚无播放进度" :
                        LibraryEpisodes.complete(h) ? "已看完" : LibraryEpisodes.partialLabel(h, true)).put("progress", LibraryEpisodes.percent(h)));
            }
        } else {
            for (Keep k : Keep.getVod()) {
                JSONObject item = nativeCard(known.get(k.getCid()), k.getCid(), k.getKey(), k.getVodName(), k.getVodPic(), k.getCreateTime());
                if (item != null) items.add(item.put("kept", true).put("siteName", k.getSiteName()));
            }
        }
        items.sort(Comparator.comparingLong((JSONObject it) -> it.optLong("updatedAt")).reversed());
        return new JSONObject().put("items", new JSONArray(items));
    }

    private JSONObject nativeCard(GuanyingCatalog.Provider source, int cid, String key, String name, String poster, long at) throws JSONException {
        if (key == null) return null;
        int split = key.indexOf(AppDatabase.SYMBOL);
        String suffix = AppDatabase.SYMBOL + cid;
        if (split < 1 || !key.endsWith(suffix) || key.length() <= split + AppDatabase.SYMBOL.length() + suffix.length()) return null;
        String site = key.substring(0, split), id = key.substring(split + AppDatabase.SYMBOL.length(), key.length() - suffix.length());
        String sourceId = source == null ? "native-" + cid : source.id();
        JSONObject item = catalog.remembered(sourceId, site, id).put("source", sourceId).put("sourceName", source == null ? "历史片源" : source.name())
                .put("site", site).put("siteName", site).put("id", id).put("title", displayTitle(name, id))
                .put("poster", poster == null ? "" : poster).put("updatedAt", at).put("available", source != null);
        catalog.artwork.restore(item);
        catalog.rememberCard(item);
        return item;
    }

    private static int priority(JSONObject item) {
        return switch (item.optString("state")) {
            case "new", "unavailable" -> 0;
            case "caught", "ready" -> 1;
            case "partial" -> item.optBoolean("followed") ? 1 : 2;
            default -> 2;
        };
    }

    private synchronized void scheduleRefresh(JSONObject stored) throws JSONException {
        long now = System.currentTimeMillis();
        if (closed || pending.size() >= REFRESH_LIMIT || now - stored.getLong("checkedAt") < REFRESH_INTERVAL) return;
        String source = stored.getString("source");
        String site = stored.getString("site");
        String id = stored.getString("id");
        if (id.startsWith("msearch:")) return;
        String key = key(source, site, id);
        if (retryAfter.getOrDefault(key, 0L) > now || !pending.add(key)) return;
        refresher.execute(() -> {
            try {
                if (closed || App.activity() != activity) return;
                checkSource(source);
                JSONObject data = catalog.detail(site, id);
                if (data.optBoolean("indexOnly")) return;
                if (!source.equals(data.getString("source")) || !site.equals(data.getString("site")) || !id.equals(data.getString("id"))) return;
                JSONObject fresh = snapshot(data, LibraryEpisodes.summary(data.getJSONArray("routes")), stored.getString("sourceName"));
                synchronized (this) {
                    if (closed || !source.equals(catalog.active())) return;
                    String current = follows.getString(key, null);
                    if (current == null || !current.equals(stored.toString())) return;
                    JSONObject old = new JSONObject(current);
                    retainMetadata(fresh, old);
                    long followedAt = old.getLong("followedAt");
                    old.remove("followedAt");
                    old.remove("checkedAt");
                    boolean changed = !old.toString().equals(fresh.toString());
                    store(key, fresh, followedAt);
                    retryAfter.remove(key);
                    if (changed) notifyChanged();
                }
            } catch (Exception e) {
                // A source timeout leaves the last successful episode list available.
                synchronized (this) { retryAfter.put(key, System.currentTimeMillis() + RETRY_INTERVAL); }
            } finally {
                synchronized (this) { pending.remove(key); }
            }
        });
    }
}
