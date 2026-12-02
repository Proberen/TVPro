package com.fongmi.android.tv.guanying;

import android.app.Activity;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.db.AppDatabase;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = DirectPlaybackTest.TestApp.class)
public class GuanyingExperienceTest {
    private static History watched(int cid, String site, String id, long at, long position) {
        History h = new History().cid(cid);
        h.setKey(site + AppDatabase.SYMBOL + id + AppDatabase.SYMBOL + cid);
        h.setVodName("影片" + id);
        h.setVodFlag("原线");
        h.setVodRemarks("第2集");
        h.setEpisodeUrl("https://example.invalid/02.mp4");
        h.setPosition(position);
        h.setDuration(100_000);
        h.setCreateTime(at);
        return h.save();
    }

    @Test public void heroUsesRecentRoomPlaybackAndRejectsADeletedRecord() throws Exception {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        GuanyingCatalog catalog = new GuanyingCatalog(activity);
        GuanyingLibrary library = new GuanyingLibrary(activity, catalog);
        try {
            watched(31, "film", "1", 10, 20_000);
            History partial = watched(32, "film", "2", 20, 38_000);
            watched(31, "film", "3", 30, 92_000);
            watched(31, "film", "4", 40, 0);
            watched(31, SiteApi.PUSH, "https://example.invalid/05.mp4", 50, 42_000);
            watched(31, "local", "file:///movie", 60, 55_000);
            String active = catalog.active();
            JSONObject hero = library.heroResume();
            assertEquals("native-32", hero.getJSONObject("item").getString("source"));
            assertEquals("2", hero.getJSONObject("item").getString("id"));
            assertEquals("ep:1:2", hero.getString("episodeKey"));
            assertEquals(38, hero.getInt("progress"));
            assertFalse(hero.getBoolean("next"));
            assertEquals(active, catalog.active());
            AppDatabase.get().getHistoryDao().delete(partial.getCid(), partial.getKey());
            JSONObject fallback = library.resumeHero(hero.getString("resumeKey"));
            assertTrue(fallback.getBoolean("fallback"));
            assertEquals("ep:1:2", fallback.getString("episodeKey"));
            assertThrows(IllegalStateException.class, () -> library.resumeHero("unsent-key"));
        } finally {
            library.close();
            catalog.close();
        }
    }

    @Test public void cacheClearInvalidatesInFlightWritesAndPreservesAppearance() throws Exception {
        GuanyingTheme theme = new GuanyingTheme(App.get());
        JSONObject appearance = new JSONObject().put("mode", "light").put("accent", "amber-cinema")
                .put("overrides", new JSONObject().put("navigation", "cyan-tech"));
        theme.set(appearance);
        assertThrows(JSONException.class, () -> theme.set(new JSONObject().put("overrides", new JSONObject().put("token", "secret"))));
        GuanyingMetadataCache cache = GuanyingMetadataCache.get(App.get());
        cache.clear();
        String key = GuanyingMetadataCache.key("wex", 17, "Douban", "douban_rank", "rank_list_movie/movie_top250", 1);
        long ticket = cache.generation();
        JSONObject card = new JSONObject().put("id", "21").put("title", "片名").put("poster", "https://image.tmdb.org/t/p/w500/abc.jpg?sign=private")
                .put("routes", new JSONArray().put("private-playlist"));
        JSONObject page = new JSONObject().put("fetchedAt", System.currentTimeMillis()).put("more", true).put("items", new JSONArray().put(card));
        cache.save(key, ticket, page);
        JSONObject clean = cache.read(key).getJSONArray("items").getJSONObject(0);
        assertEquals("", clean.getString("poster"));
        assertFalse(clean.has("routes"));
        assertTrue(cache.bytes() > 0);
        assertEquals(0, cache.clear());
        cache.save(key, ticket, page);
        assertNull(cache.read(key));
        assertEquals("cyan-tech", new GuanyingTheme(App.get()).get().getJSONObject("overrides").getString("navigation"));
    }

    @Test public void siteEpisodeAndPlaybackClaimsStayDistinct() throws Exception {
        JSONObject row = new JSONObject(), episode = new JSONObject();
        PlaybackQuality.lineClaims(row, Flag.create("4K站"), "4K站");
        PlaybackQuality.episodeClaims(episode, "第1080集 蓝光 原画");
        assertEquals("2160p", row.getString("siteHint"));
        assertFalse(row.has("claimedResolution"));
        assertFalse(episode.has("claimedResolution"));
        assertEquals("原画 · 蓝光", episode.getString("claimedFormat"));
        assertFalse(row.has("verifiedQuality"));
    }
}
