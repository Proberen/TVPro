package com.fongmi.android.tv.guanying;

import android.os.SystemClock;
import android.util.LruCache;

import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Result;

import java.util.UUID;

/** One-use, process-local ownership transfer. The player mutates its own detail and History. */
public final class GuanyingPlaybackHandoff {
    public record Snapshot(String rid, DirectPlayback direct, Result detail, Result media, History history) {}
    private record Entry(long at, int cid, String site, String id, String flag, String episodeHash, Snapshot snapshot) {}
    private static final LruCache<String, Entry> entries = new LruCache<>(8);

    static String put(int cid, String site, String id, String flag, String episodeHash, Snapshot snapshot) {
        String token = UUID.randomUUID().toString();
        entries.put(token, new Entry(SystemClock.elapsedRealtime(), cid, site, id, flag, episodeHash, snapshot));
        return token;
    }

    public static Snapshot take(String token, int cid, String site, String id, String flag, String episodeHash) {
        Entry e = token == null ? null : entries.remove(token);
        if (e == null || SystemClock.elapsedRealtime() - e.at > 30_000 || e.cid != cid || !e.site.equals(site)
                || !e.id.equals(id) || !e.flag.equals(flag) || !e.episodeHash.equals(episodeHash)) return null;
        return e.snapshot;
    }

    private GuanyingPlaybackHandoff() {}
}
