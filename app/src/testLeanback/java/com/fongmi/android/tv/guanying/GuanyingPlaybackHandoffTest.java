package com.fongmi.android.tv.guanying;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Result;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.List;
import java.util.Map;
import okhttp3.OkHttpClient;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = DirectPlaybackTest.TestApp.class)
public class GuanyingPlaybackHandoffTest {
    private static final GuanyingPlaybackHandoff.Snapshot SNAPSHOT =
            new GuanyingPlaybackHandoff.Snapshot("1", null, new Result(), null, null);

    private static String ticket() {
        return GuanyingPlaybackHandoff.put(17, "film", "origin", "hls", "hash-2", SNAPSHOT);
    }

    @Test public void handoffIsOneUseAndBoundToPhysicalSelection() {
        String token = ticket();
        assertSame(SNAPSHOT, GuanyingPlaybackHandoff.take(token, 17, "film", "origin", "hls", "hash-2"));
        assertNull(GuanyingPlaybackHandoff.take(token, 17, "film", "origin", "hls", "hash-2"));
        assertNull(GuanyingPlaybackHandoff.take(ticket(), 18, "film", "origin", "hls", "hash-2"));
        assertNull(GuanyingPlaybackHandoff.take(ticket(), 17, "other", "origin", "hls", "hash-2"));
        assertNull(GuanyingPlaybackHandoff.take(ticket(), 17, "film", "other", "hls", "hash-2"));
        assertNull(GuanyingPlaybackHandoff.take(ticket(), 17, "film", "origin", "other", "hash-2"));
        assertNull(GuanyingPlaybackHandoff.take(ticket(), 17, "film", "origin", "hls", "hash-1"));
    }

    @Test public void openingDrawerDoesNotRegisterOrPersistAPlaylist() throws Exception {
        Site site = App.gson().fromJson("{\"key\":\"public\",\"name\":\"示例\",\"type\":1}", Site.class);
        SiteApi.CatalogReader plain = new SiteApi.CatalogReader(new OkHttpClient(), (flag, url) -> Map.of());
        String url = "https://media.example/show/02.mp4";
        Map<String, Episode> episodes = Map.of("ep:1:2", Episode.create("第2集", url));
        DirectPlayback direct = DirectPlayback.capture("source", 2, site, plain, "show", "hls", "剧名", "", episodes);
        assertTrue(direct.publicPlaylist());
        assertFalse(DirectPlayback.saved(direct.token()));
        assertEquals(direct.token(), direct.save());
        assertTrue(DirectPlayback.saved(direct.token()));
        assertFalse(App.get().getSharedPreferences("guanying_direct_playback", 0).contains(direct.token()));
        SiteApi.CatalogReader headers = new SiteApi.CatalogReader(new OkHttpClient(), (flag, media) -> Map.of("Referer", "https://origin.example/"));
        assertFalse(DirectPlayback.capture("source", 2, site, headers, "show", "hls", "剧名", "", episodes).publicPlaylist());
        assertFalse(DirectPlayback.publicAddress(url + "?sig=secret"));
        assertFalse(DirectPlayback.publicAddress("https://media.example/auth/token/02.mp4"));
        assertFalse(DirectPlayback.publicAddress("https://u:p@media.example/show/02.mp4"));
    }

    @Test public void duplicateEpisodeLabelsNeedTheOriginalMediaFingerprint() throws Exception {
        JSONObject origin = new JSONObject().put("title", "剧集").put("group", "drama");
        Episode first = Episode.create("第2集", "https://first.example/02.mp4");
        Episode other = Episode.create("第2集", "https://second.example/02.mp4");
        String hash = LibraryEpisodes.fingerprint(first.getUrl());
        assertEquals("ep:1:2", GuanyingSwitchLines.exactEpisode(origin, first.getName(), hash, List.of(first)));
        assertEquals("ep:1:2:" + hash, GuanyingSwitchLines.exactEpisode(origin, first.getName(), hash, List.of(first, other)));
        assertEquals("", GuanyingSwitchLines.exactEpisode(origin, first.getName(), "unrelated", List.of(first, other)));
        assertEquals("", GuanyingSwitchLines.exactEpisode(origin, "第1集", hash, List.of(first, other)));
    }
}
