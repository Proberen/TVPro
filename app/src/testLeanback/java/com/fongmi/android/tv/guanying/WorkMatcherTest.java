package com.fongmi.android.tv.guanying;

import org.junit.Test;

import java.util.List;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public class WorkMatcherTest {
    @Test public void sameTitleDoesNotMergeRemakesKindsOrSeasons() {
        var dune = WorkMatcher.work("沙丘", "movie", "2021 · 美国");
        assertEquals(WorkMatcher.Match.DIFFERENT, WorkMatcher.match(dune, WorkMatcher.work("沙丘", "电影", "1984")));
        assertEquals(WorkMatcher.Match.DIFFERENT, WorkMatcher.match(dune, WorkMatcher.work("沙丘", "欧美剧", "2021")));
        assertEquals(WorkMatcher.Match.DIFFERENT, WorkMatcher.match(dune, WorkMatcher.work("沙丘 解说", "", "2021")));
        assertEquals(WorkMatcher.Match.EXACT, WorkMatcher.match(dune, WorkMatcher.work("沙丘（2021）", "科幻片", "")));
        var season = WorkMatcher.work("谜案 第二季", "drama", "2025");
        assertEquals(WorkMatcher.Match.DIFFERENT, WorkMatcher.match(season, WorkMatcher.work("谜案 S01", "drama", "2025")));
        assertEquals(WorkMatcher.Match.UNCERTAIN, WorkMatcher.match(season, WorkMatcher.work("谜案", "drama", "2025")));
        assertEquals(WorkMatcher.Match.EXACT, WorkMatcher.match(season, WorkMatcher.work("谜案 Season 2", "drama", "2025")));
    }

    @Test public void editionAndSpecializedSitesAreDistinct() {
        assertFalse(WorkMatcher.eligible("Wexconfig", "网盘配置", "movie"));
        assertFalse(WorkMatcher.eligible("FM", "电台", "drama"));
        assertFalse(WorkMatcher.eligible("short", "短剧", "movie"));
        assertTrue(WorkMatcher.eligible("short", "短剧", "short"));
    }

    @Test public void alignDatePartEpisodeSeasonAndKeepExtrasApart() {
        assertEquals(EpisodeAligner.key("20261022-02", 0, false), EpisodeAligner.key("20261022(第2期)", 0, false));
        assertEquals(EpisodeAligner.key("2026-10-22 Part 2", 0, false), EpisodeAligner.key("20261022(第2期)", 0, false));
        assertNotEquals(EpisodeAligner.key("20261022-01", 0, false), EpisodeAligner.key("20261022-02", 0, false));
        assertNotEquals(EpisodeAligner.key("20261022上", 0, false), EpisodeAligner.key("20261022下", 0, false));
        assertEquals(EpisodeAligner.key("第十二集", 2, false), EpisodeAligner.key("S02E12", 0, false));
        assertEquals(EpisodeAligner.key("EP.03", 0, false), EpisodeAligner.key("003", 1, false));
        assertNotEquals(EpisodeAligner.key("第2集 加更", 1, false), EpisodeAligner.key("第2集", 1, false));
        assertNotEquals(EpisodeAligner.key("S01E02", 0, false), EpisodeAligner.key("S02E02", 0, false));
    }

    @Test public void successorMustExistOnTheSameLineEvenWhenListedNewestFirst() {
        var episodes = List.of("ep:1:4", "ep:1:2", "ep:1:1", "ep:2:3", "ep:1:3:花絮");
        assertEquals("ep:1:2", EpisodeAligner.successorKey("ep:1:1", episodes));
        assertEquals("", EpisodeAligner.successorKey("ep:1:2", episodes));
        assertEquals("", EpisodeAligner.successorKey("ep:1:3", episodes));
        var airDates = List.of("date:20261029:", "date:20261022:", "date:20261104:", "date:20261023::加更");
        assertEquals("date:20261029:", EpisodeAligner.successorKey("date:20261022:", airDates));
        assertEquals("", EpisodeAligner.successorKey("date:20261104:", airDates));
    }
}
