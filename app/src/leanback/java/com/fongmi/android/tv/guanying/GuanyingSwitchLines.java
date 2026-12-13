package com.fongmi.android.tv.guanying;

import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Result;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** Incremental same-work, same-episode alternatives owned by the catalog that launched this player. */
public final class GuanyingSwitchLines {
    private static final String SESSION = "guanying.lineSession";
    private static final Map<GuanyingActivity, Owner> owners = new HashMap<>();
    private static final LruCache<String, Session> sessions = new LruCache<>(8);
    private static final Handler main = new Handler(Looper.getMainLooper());

    public interface Subscription { void cancel(); }
    private record Owner(GuanyingCatalog catalog, GuanyingLibrary library, ExecutorService worker) {}
    private record Physical(int cid, String site, String id) {}
    private static final class Session {
        final String token = UUID.randomUUID().toString();
        final JSONObject origin;
        final Owner owner;
        final Physical initial;
        volatile Physical confirmed;
        volatile Line pending;

        Session(Owner owner, JSONObject origin, Physical initial) {
            this.owner = owner;
            this.origin = origin;
            this.initial = initial;
        }
    }

    static synchronized void attach(GuanyingActivity screen, GuanyingCatalog catalog, GuanyingLibrary library) {
        owners.put(screen, new Owner(catalog, library, Executors.newSingleThreadExecutor()));
    }

    static synchronized void detach(GuanyingActivity screen) {
        Owner owner = owners.remove(screen);
        if (owner == null) return;
        owner.worker.shutdownNow();
        for (Session s : sessions.snapshot().values()) if (s.owner == owner) sessions.remove(s.token);
    }

    static synchronized void bind(GuanyingActivity screen, Intent intent, int cid, String source, JSONObject origin) {
        Owner owner = owners.get(screen);
        if (owner == null || source == null || owner.catalog.cid(source) != cid) return;
        Session s = new Session(owner, origin, new Physical(cid, intent.getStringExtra("key"), intent.getStringExtra("id")));
        sessions.put(s.token, s);
        intent.putExtra(SESSION, s.token);
    }

    static String exactEpisode(JSONObject origin, String name, String hash, List<Episode> episodes) {
        if (name == null || name.isEmpty() || hash == null || hash.isEmpty()) return "";
        WorkMatcher.Work work = WorkMatcher.work(origin.optString("title"), origin.optString("group"), origin.optString("meta"));
        Map<Episode, String> keys = EpisodeAligner.keys(episodes, work);
        String found = "";
        for (Episode ep : episodes) {
            if (!ep.getName().equals(name) || !LibraryEpisodes.fingerprint(ep.getUrl()).equals(hash)) continue;
            if (!found.isEmpty()) return "";
            found = keys.getOrDefault(ep, "");
        }
        return found;
    }

    public static final class Line {
        private final Watch watch;
        private final DetailDiscovery.Candidate row;
        private final String token;
        private final Result detail, media;

        private Line(Watch watch, DetailDiscovery.Candidate row) throws Exception {
            this.watch = watch;
            this.row = row;
            this.detail = row.direct().detail();
            this.media = row.direct().player(row.flag(), row.episode().getUrl());
            this.token = row.direct().token();
        }

        public String rowId() { return row.rowId(); }
        public String label() { return row.label(); }
        public String source() { return row.source(); }
        public int cid() { return row.cid(); }
        public String site() { return row.site(); }
        public String id() { return row.id(); }
        public String flag() { return row.flag(); }
        public String episodeName() { return row.episode().getName(); }
        public String episodeUrl() { return row.episode().getUrl(); }
        public String directToken() { return token; }
        public DirectPlayback direct() { return row.direct(); }
        public Result detail() { return detail; }
        public Result media() { return media; }
    }

    public static Subscription watch(Intent playback, int cid, String site, String id, String flag, String episodeName,
                                     String episodeHash, List<Episode> currentEpisodes, Consumer<List<Line>> onLines) {
        String token = playback.getStringExtra(SESSION);
        Session s = token == null ? null : sessions.get(token);
        Physical physical = new Physical(cid, site, id);
        Line pending = s == null ? null : s.pending;
        if (s == null || !physical.equals(s.initial) && !physical.equals(s.confirmed)
                && (pending == null || !physical.equals(new Physical(pending.cid(), pending.site(), pending.id())))) {
            // A player opened independently or navigated to a different work can use the full detail screen.
            return () -> {};
        }
        Watch watch = new Watch(s, physical, flag, onLines);
        List<Episode> episodes = new ArrayList<>(currentEpisodes);
        watch.execute(() -> {
            if (watch.cancelled) return;
            watch.episodeKey = exactEpisode(s.origin, episodeName, episodeHash, episodes);
            if (watch.episodeKey.isEmpty()) return;
            try {
                s.owner.catalog.discovery.openDrawer(watch.ticket, s.origin, watch::refresh);
                watch.refresh();
            } catch (Exception ignored) { /* Full detail remains available. */ }
        });
        return watch;
    }

    private static final class Watch implements Subscription {
        final Session session;
        final Physical physical;
        final String flag, ticket = UUID.randomUUID().toString();
        volatile Consumer<List<Line>> callback;
        volatile boolean cancelled;
        private final Map<String, Line> prepared = new HashMap<>();
        private boolean queued, firstReady;
        private String episodeKey;

        Watch(Session session, Physical physical, String flag, Consumer<List<Line>> callback) {
            this.session = session;
            this.physical = physical;
            this.flag = flag;
            this.callback = callback;
        }

        void execute(Runnable task) {
            try { session.owner.worker.execute(task); }
            catch (RejectedExecutionException closed) { /* Origin was destroyed. */ }
        }

        synchronized void refresh() {
            if (queued || cancelled) return;
            queued = true;
            execute(() -> {
                synchronized (this) { queued = false; }
                if (cancelled) return;
                List<Line> lines = new ArrayList<>();
                try {
                    for (DetailDiscovery.Candidate candidate : session.owner.catalog.discovery.candidates(
                            ticket, episodeKey, physical.cid, physical.site, physical.id, flag)) {
                        if (cancelled) return;
                        Line line = prepared.get(candidate.rowId());
                        if (line == null || line.direct() != candidate.direct()) {
                            line = new Line(this, candidate);
                            prepared.put(candidate.rowId(), line);
                        }
                        lines.add(line);
                    }
                } catch (Exception invalid) { /* Previously prepared valid alternatives are still usable. */ }
                if (!firstReady && !lines.isEmpty()) {
                    firstReady = true;
                    com.fongmi.android.tv.player.PlaybackTrace.perf(ticket, "drawer-candidates-ready");
                }
                List<Line> ready = List.copyOf(lines);
                main.post(() -> {
                    Consumer<List<Line>> listener = callback;
                    if (!cancelled && listener != null) listener.accept(ready);
                });
            });
        }

        @Override public void cancel() {
            cancelled = true;
            callback = null;
            execute(() -> {
                prepared.clear();
                session.owner.catalog.discovery.closeDrawer(ticket);
            });
        }
    }

    public static boolean available(Line line) {
        if (line == null) return false;
        Session s = line.watch.session;
        if (sessions.get(s.token) != s || !s.owner.catalog.discovery.available(line.watch.ticket, line.row)) return false;
        line.direct().save();
        s.pending = line;
        return true;
    }

    public static void abandon(Line line) {
        if (line != null && line.watch.session.pending == line) line.watch.session.pending = null;
    }

    /** Capture the played episode, including automatic advances, before the adapter can switch again. */
    public static void rememberOutput(Intent playback, int cid, String source, String flag, Episode episode,
                                      List<Episode> episodes, String directToken, Executor writer) {
        String token = playback.getStringExtra(SESSION);
        Session s = token == null ? null : sessions.get(token);
        if (s == null || source == null || episode == null || episodes == null) return;
        Physical current = new Physical(cid, playback.getStringExtra("key"), playback.getStringExtra("id"));
        if (!current.equals(s.confirmed == null ? s.initial : s.confirmed)) return;
        List<Episode> items = new ArrayList<>(episodes);
        writer.execute(() -> {
            Map<Episode, String> keys = EpisodeAligner.keys(items, PlaybackHistory.work(s.origin));
            String key = keys.get(episode);
            if (key == null || key.isEmpty()) return;
            Map<String, Episode> line = new HashMap<>();
            for (Episode item : items) if (keys.containsKey(item)) line.putIfAbsent(keys.get(item), item);
            try {
                s.owner.library.rememberSelection(s.origin, source, current.site(), current.id(), flag, key,
                        episode.getName(), directToken, GuanyingLibrary.nextName(key, line));
            } catch (JSONException ignored) {}
        });
    }

    public static boolean onConfirmedFirstFrame(Line line) {
        if (line == null) return false;
        Session s = line.watch.session;
        Physical physical = new Physical(line.cid(), line.site(), line.id());
        if (sessions.get(s.token) != s || s.pending != line) return false;
        try {
            if (!s.owner.catalog.enabled().contains(line.source())) return false;
            // A paused swap can render a preview. Persist only once playback actually starts,
            // on the same sequential writer as a normal selection or an automatic next episode.
            s.confirmed = physical;
            s.pending = null;
            return true;
        } catch (JSONException invalid) { return false; }
    }

    private GuanyingSwitchLines() {}
}
