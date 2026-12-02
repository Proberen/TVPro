package com.fongmi.android.tv.guanying;

import android.database.Cursor;
import android.os.SystemClock;

import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Word;
import com.fongmi.android.tv.db.AppDatabase;
import com.fongmi.android.tv.utils.SearchSuggest;
import com.github.catvod.net.OkHttp;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Response;

final class GuanyingSuggestions {
    private static final int LIMIT = 8;
    private static final String TITLES = "SELECT vodName FROM ("
            + "SELECT vodName, createTime FROM History WHERE position > 0 AND instr([key], ?) != 1 "
            + "UNION ALL SELECT vodName, createTime FROM Keep WHERE type = 0 AND instr([key], ?) != 1) "
            + "WHERE instr(lower(vodName), lower(?)) > 0 GROUP BY vodName ORDER BY max(createTime) DESC LIMIT 8";

    static JSONObject read(GuanyingCatalog catalog, JSONObject args, boolean localOnly) throws JSONException {
        String term = args.optString("query").trim();
        Set<String> words = new LinkedHashSet<>();
        if (!term.isEmpty() && term.length() <= 128) {
            String push = SiteApi.PUSH + AppDatabase.SYMBOL;
            try (Cursor titles = AppDatabase.get().query(TITLES, new Object[]{push, push, term})) {
                while (titles.moveToNext()) add(words, titles.getString(0));
            }
            if (words.size() < LIMIT) {
                String pattern = term.toLowerCase(Locale.ROOT);
                for (String card : catalog.localCards()) {
                    String title = new JSONObject(card).optString("title");
                    if (title.toLowerCase(Locale.ROOT).contains(pattern)) add(words, title);
                    if (words.size() == LIMIT) break;
                }
            }
            if (!localOnly && words.size() < LIMIT && !term.contains("://")) {
                long deadline = SystemClock.elapsedRealtime() + 1700;
                appendRemote(words, term, false, deadline);
                if (words.size() < LIMIT) appendRemote(words, term, true, deadline);
            }
        }
        return new JSONObject().put("seq", args.getLong("seq")).put("items", new JSONArray(words));
    }

    private static void add(Set<String> words, String title) {
        if (title == null) return;
        String text = title.trim();
        if (!text.isEmpty() && text.length() <= 160 && !text.contains("://")) words.add(text);
    }

    private static void appendRemote(Set<String> words, String term, boolean tencent, long deadline) {
        long remaining = Math.min(1000, deadline - SystemClock.elapsedRealtime());
        if (remaining <= 0 || Thread.currentThread().isInterrupted()) return;
        try {
            Call call = OkHttp.newCall(tencent ? SearchSuggest.tencentUrl(term) : SearchSuggest.iqiyiUrl(term));
            call.timeout().timeout(remaining, TimeUnit.MILLISECONDS);
            try (Response response = call.execute()) {
                if (!response.isSuccessful() || response.body() == null || response.body().source().request(64 * 1024 + 1)) return;
                String body = response.body().string();
                List<Word.Data> rows = tencent ? SearchSuggest.parseTencent(body) : SearchSuggest.parseIqiyi(body);
                for (Word.Data word : SearchSuggest.merge(rows, List.of())) {
                    add(words, word.getTitle());
                    if (words.size() == LIMIT) break;
                }
            }
        } catch (Exception ignored) {
            // Local titles and any successful provider are still returned for this input.
        }
    }
}
