package com.fongmi.android.tv.guanying;

import android.app.Activity;

import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.db.AppDatabase;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Map;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = DirectPlaybackTest.TestApp.class)
public class PlaybackHistoryTest {
    private static JSONObject origin(String id, String title, String year) throws Exception {
        return new JSONObject().put("source", "wex").put("site", "Douban").put("id", id)
                .put("title", title).put("group", "drama").put("meta", year).put("canFollow", true)
                .put("routes", new JSONArray());
    }

    private static History watched(int cid, String site, String episode, long at, long position) {
        History h = new History().cid(cid);
        h.setKey(site + AppDatabase.SYMBOL + "movie" + AppDatabase.SYMBOL + cid);
        h.setVodName("测试剧");
        h.setVodFlag("line");
        h.setVodRemarks(episode);
        h.setEpisodeUrl("https://example.invalid/video.mp4");
        h.setPosition(position);
        h.setDuration(100_000);
        h.setCreateTime(at);
        return h.save();
    }

    @Test public void latestBoundEpisodeWinsAcrossOriginsAndCompletionNeverResurrectsOlderSource() throws Exception {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        // Robolectric reuses the process-wide Room instance across the history tests.
        AppDatabase.get().getHistoryDao().delete();
        GuanyingCatalog catalog = new GuanyingCatalog(activity);
        GuanyingLibrary library = new GuanyingLibrary(activity, catalog);
        try {
            JSONObject a = origin("a", "测试剧", "2024");
            JSONObject b = origin("b", "测试剧", "2024").put("site", "other");
            library.rememberSelection(a, "native-41", "first", "movie", "line", "ep:1:7", "第7集", null, null);
            library.rememberSelection(b, "native-42", "second", "movie", "line", "ep:1:2", "第2集", null, null);
            watched(41, "first", "第7集", 10, 60_000);
            History newer = watched(42, "second", "第2集", 20, 20_000);
            assertEquals("native-42", library.heroResume().getJSONObject("item").getString("lastSource"));
            assertEquals(1, library.feature(true).getJSONArray("items").length());
            assertEquals(1, library.shelf().getJSONArray("watch").length());
            JSONObject detail = library.enrich(a);
            assertEquals("ep:1:2", detail.getString("lastEpisodeKey"));
            assertEquals(20, detail.getInt("progress"));
            newer.setPosition(95_000);
            newer.save();
            assertTrue(library.heroResume().isNull("item"));
            assertEquals(0, library.shelf().getJSONArray("watch").length());
            library.forgetProgress(newer);
            AppDatabase.get().getHistoryDao().delete(42, newer.getKey());
            assertEquals(0, library.feature(true).getJSONArray("items").length());
            assertTrue(library.heroResume().isNull("item"));
            assertFalse(library.enrich(origin("a", "测试剧", "2024")).has("lastEpisodeKey"));
            watched(41, "first", "第7集", 30, 24_000);
            assertEquals(24, library.heroResume().getInt("progress"));
        } finally {
            AppDatabase.get().getHistoryDao().delete();
            library.close();
            catalog.close();
        }
    }

    @Test public void yearSeasonAndCategoryRemainDistinctAndMissingYearIsNotGuessed() throws Exception {
        PlaybackHistory index = new PlaybackHistory(Map.of());
        index.register("v1", origin("a", "测试剧 第一季", "2023"));
        index.register("v2", origin("b", "测试剧 第一季", "2024"));
        index.register("s2", origin("c", "测试剧 第二季", "2024"));
        index.index();
        String v2 = index.identity("v2", new JSONObject());
        assertEquals(v2, index.identity("other", origin("d", "测试剧 第1季", "2024")));
        assertNotEquals(v2, index.identity("unknown", origin("e", "测试剧 第一季", "")));
        assertNotEquals(v2, index.identity("s2", new JSONObject()));
        assertNotEquals(v2, index.identity("v1", new JSONObject()));
        assertNotEquals(v2, index.identity("film", origin("f", "测试剧 第一季", "2024").put("group", "movie")));
    }
}
