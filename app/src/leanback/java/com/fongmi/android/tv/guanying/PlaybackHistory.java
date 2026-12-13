package com.fongmi.android.tv.guanying;

import com.fongmi.android.tv.bean.History;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A view over Room's physical keys. Never merge or delete the source records themselves. */
final class PlaybackHistory {
    private final Map<String, WorkMatcher.Work> works = new HashMap<>();
    private final Map<String, Set<WorkMatcher.Work>> titles = new HashMap<>();
    private final Map<String, List<String>> aliases = new HashMap<>();
    private final Map<String, JSONObject> bindings;

    PlaybackHistory(Map<String, JSONObject> bindings) {
        this.bindings = bindings;
    }

    void register(String physical, JSONObject card) {
        WorkMatcher.Work work = work(card);
        if (!work.name().isEmpty()) works.put(physical, work);
    }

    void index() {
        for (WorkMatcher.Work work : works.values())
            titles.computeIfAbsent(work.name(), ignored -> new HashSet<>()).add(work);
        works.forEach((key, work) -> aliases.computeIfAbsent(identity(work), ignored -> new ArrayList<>()).add(key));
    }

    static WorkMatcher.Work work(JSONObject origin) {
        return WorkMatcher.work(origin.optString("title"), origin.optString("group"), origin.optString("meta"));
    }

    // Discovery tolerates a year difference. History cannot: a remake must not inherit a seek position.
    private String identity(WorkMatcher.Work work) {
        WorkMatcher.Work match = null;
        for (WorkMatcher.Work candidate : titles.getOrDefault(work.name(), Set.of())) {
            if (work.season() != candidate.season()) continue;
            if (work.year() != 0 && work.year() != candidate.year()) continue;
            if (!work.kind().isEmpty() && !work.kind().equals(candidate.kind())) continue;
            if (candidate.equals(work)) continue;
            if (match != null) return work.key();
            match = candidate;
        }
        return match == null ? work.key() : match.key();
    }

    String identity(String physical, JSONObject card) {
        WorkMatcher.Work known = works.get(physical);
        WorkMatcher.Work work = known == null ? work(card) : known;
        return work.name().isEmpty() ? physical : identity(work);
    }

    String identity(History record) {
        WorkMatcher.Work known = works.get(record.getKey());
        if (known != null) return identity(known);
        String title = record.getVodName();
        if (title == null || title.isBlank()) return record.getKey();
        WorkMatcher.Work work = WorkMatcher.work(title, "", "");
        return work.name().isEmpty() ? record.getKey() : identity(work);
    }

    List<String> aliases(String identity) {
        return aliases.getOrDefault(identity, List.of());
    }

    JSONObject binding(History record) {
        return bindings.get(record.getKey());
    }
}
