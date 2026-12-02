package com.fongmi.android.tv.guanying;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import okhttp3.OkHttpClient;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = DirectPlaybackTest.TestApp.class)
public class DirectPlaybackTest {
    public static class TestApp extends App {
        @Override public void onCreate() { }
    }

    private static final String FIRST = "https://one.example/01/index.m3u8?sig=unchanged";
    private static final String SECOND = "https://two.example/02/episode.MP4";

    private Site site(int type) {
        Site site = App.gson().fromJson("{\"key\":\"same-site\",\"name\":\"原站\",\"header\":{\"User-Agent\":\"site-agent\",\"referer\":\"site\"}}", Site.class);
        site.setType(type);
        return site;
    }

    private DirectPlayback capture(Site site, String first) throws Exception {
        SiteApi.CatalogReader reader = new SiteApi.CatalogReader(new OkHttpClient(), (flag, url) ->
                flag.equals("hls") ? Map.of("Referer", "https://" + url.host() + "/") : null);
        Map<String, Episode> episodes = new LinkedHashMap<>();
        episodes.put("ep:1", Episode.create("第1集", first));
        episodes.put("ep:2", Episode.create("第2集", SECOND));
        return DirectPlayback.capture("qist", 17, site, reader, "original-id", "hls", "剧名", "", episodes);
    }

    @Test public void directBindingRestoresBothEpisodesOriginalIdsAndMediaHeaders() throws Exception {
        String token = capture(site(1), FIRST).save();
        DirectPlayback bound = DirectPlayback.load(token, 17, "same-site", "original-id");
        assertEquals(2, bound.detail().getVod().getFlags().get(0).getEpisodes().size());
        assertEquals("original-id", bound.detail().getVod().getId());
        assertEquals("第2集", bound.detail().getVod().getFlags().get(0).getEpisodes().get(1).getName());
        assertTrue(bound.matches("qist", "hls", FIRST));
        assertFalse(bound.matches("wex", "hls", FIRST));
        Result next = bound.player("hls", SECOND);
        assertEquals(SECOND, next.getRealUrl());
        assertEquals("same-site", next.getKey());
        assertEquals("site-agent", next.getHeader().get("User-Agent"));
        assertTrue(next.getHeader().containsValue("https://two.example/"));
        assertEquals(2, next.getHeader().size());
        assertFalse(next.needParse());
        assertEquals(FIRST, bound.player("hls", FIRST).getRealUrl());
        assertThrows(IOException.class, () -> DirectPlayback.load(token, 18, "same-site", "original-id"));
        assertThrows(IOException.class, () -> DirectPlayback.load(token, 17, "other-site", "original-id"));
        assertThrows(IOException.class, () -> DirectPlayback.load(token, 17, "same-site", "other-id"));
        assertThrows(IOException.class, () -> bound.player("other-flag", FIRST));
        assertThrows(IOException.class, () -> bound.player("hls", "https://two.example/03/episode.mp4"));
    }

    @Test public void parserPagesLocalProxiesAndTypeFourNeedTheOriginalResolver() throws Exception {
        assertNull(capture(site(1), "https://one.example/share/01"));
        assertNull(capture(site(1), "https://one.example/redirect?url=https://other.example/01.mp4"));
        assertNull(capture(site(1), "http://127.0.0.1:9978/01.m3u8"));
        assertNull(capture(site(4), FIRST));
        Site parsed = site(1);
        parsed.setPlayUrl("https://parse.example/?url=");
        assertNull(capture(parsed, FIRST));
    }
}
