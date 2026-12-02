package com.fongmi.android.tv.guanying;

import com.fongmi.android.tv.bean.Class;
import com.fongmi.android.tv.bean.Filter;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Value;
import com.github.catvod.net.OkHttp;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import okhttp3.Response;

final class CatalogGroups {
    static final String RANK = "douban_rank";
    private static final Map<String, String> DOUBAN_FILTERS = Map.of("movie", "类型", "tv_hot", "type", "show_hot", "type",
            "rank_list_movie", "榜单", "rank_list_tv", "榜单");
    record Category(String id, String name, String type, HashMap<String, String> filters) {}
    private final Map<String, String> titles = new LinkedHashMap<>();
    private final Map<String, List<Category>> groups = new LinkedHashMap<>();

    CatalogGroups(Site site, Result result, boolean douban) {
        titles.put("movie", "电影");
        titles.put("drama", "剧集");
        titles.put("variety", "综艺");
        titles.put("anime", "动漫");
        titles.put(RANK, "豆瓣榜单");
        if (douban) addDoubanFilters(site, result);
        for (Class type : result.getTypes()) {
            String id = type.getTypeId();
            if (id.isEmpty() || type.isHome()) continue;
            if (douban && hasType(id)) continue;
            String name = type.getTypeName();
            String group = douban && isRankType(id) ? RANK : classify(name);
            if (group.isEmpty()) {
                group = "category/" + id;
                titles.put(group, name);
            }
            add(group, new Category(id, name, id, defaults(type.getFilters())));
        }
    }

    static String classify(String name) {
        if (name.contains("综艺") || name.contains("綜藝")) return "variety";
        if (name.contains("动漫") || name.contains("動畫") || name.contains("动画") || name.contains("動漫")) return "anime";
        if (name.endsWith("片") || name.equals("电影") || name.equals("電影")) return "movie";
        if (name.endsWith("剧") || name.endsWith("劇") || name.equals("剧集") || name.equals("劇集")) return "drama";
        return "";
    }

    // Douban's anime catalogue is the tv_animation value of tv_hot/type.
    // Keep each query's original type and filter key even when displayed in a different group.
    private void addDoubanFilters(Site site, Result result) {
        Map<String, List<Filter>> filters = new HashMap<>(result.getFilters());
        for (Class type : result.getTypes()) {
            if (!type.getFilters().isEmpty()) filters.put(type.getTypeId(), type.getFilters());
        }
        if (DOUBAN_FILTERS.keySet().stream().anyMatch(type -> !hasFilter(filters, type))) {
            String ext = site.getExt();
            if (ext.startsWith("http://") || ext.startsWith("https://")) {
                try (Response response = OkHttp.newCall(OkHttp.client(3500), ext, site.getHeader()).execute()) {
                    if (response.isSuccessful() && response.body() != null) {
                        JSONObject source = new JSONObject(response.body().string());
                        for (String type : DOUBAN_FILTERS.keySet()) {
                            JSONArray values = source.optJSONArray(type);
                            if (values != null && !hasFilter(filters, type)) filters.put(type, Filter.arrayFrom(values.toString()));
                        }
                    }
                } catch (Exception ignored) {
                    // Any classes returned by the spider remain independently browsable.
                }
            }
        }
        addFilterValues(filters, "movie", "movie");
        addFilterValues(filters, "tv_hot", "drama");
        addFilterValues(filters, "show_hot", "variety");
        addFilterValues(filters, "rank_list_movie", RANK);
        addFilterValues(filters, "rank_list_tv", RANK);
    }

    private static boolean hasFilter(Map<String, List<Filter>> all, String type) {
        return all.getOrDefault(type, List.of()).stream().anyMatch(filter ->
                DOUBAN_FILTERS.get(type).equals(filter.getKey()) && !filter.getValue().isEmpty());
    }

    private static boolean isRankType(String type) {
        return "rank_list_movie".equals(type) || "rank_list_tv".equals(type);
    }

    private void addFilterValues(Map<String, List<Filter>> all, String type, String group) {
        String key = DOUBAN_FILTERS.get(type);
        List<Filter> filters = all.getOrDefault(type, Collections.emptyList());
        for (Filter filter : filters) {
            if (!key.equals(filter.getKey())) continue;
            for (Value value : filter.getValue()) {
                if (value == null || value.getN().isBlank() || (RANK.equals(group) && value.getV().isEmpty())) continue;
                HashMap<String, String> query = defaults(filters);
                query.put(key, value.getV());
                String target = type.equals("tv_hot") && value.getV().equals("tv_animation") ? "anime" : group;
                String id = RANK.equals(target) ? type + "/" + value.getV() : value.getV();
                add(target, new Category(id, value.getN(), type, query));
            }
        }
    }

    private static HashMap<String, String> defaults(List<Filter> filters) {
        HashMap<String, String> value = new HashMap<>();
        for (Filter filter : filters) {
            if (filter.getInit() != null && filter.getKey() != null) value.put(filter.getKey(), filter.getInit());
        }
        return value;
    }

    private boolean hasType(String id) {
        for (List<Category> categories : groups.values()) {
            for (Category category : categories) if (id.equals(category.type())) return true;
        }
        return false;
    }

    private void add(String group, Category category) {
        groups.computeIfAbsent(group, unused -> new ArrayList<>()).add(category);
    }

    Category get(String group, String id) throws IOException {
        List<Category> categories = groups.get(group);
        if (categories != null) {
            for (Category category : categories) if (category.id().equals(id)) return category;
            if (id == null || id.isEmpty()) return categories.get(0);
        }
        throw new IOException("当前片源没有这个分类，请重新选择");
    }

    boolean hasRankings() {
        return groups.containsKey(RANK);
    }

    Category first() {
        for (String group : titles.keySet()) if (groups.containsKey(group)) return groups.get(group).get(0);
        return null;
    }

    JSONArray json() throws JSONException {
        JSONArray list = new JSONArray();
        for (Map.Entry<String, String> group : titles.entrySet()) {
            List<Category> categories = groups.get(group.getKey());
            if (categories == null && !RANK.equals(group.getKey())) continue;
            JSONArray subs = new JSONArray();
            if (categories != null) for (Category category : categories)
                subs.put(new JSONObject().put("id", category.id()).put("name", category.name()));
            JSONObject entry = new JSONObject().put("id", group.getKey()).put("name", group.getValue()).put("subs", subs);
            if (categories == null) entry.put("unavailable", true);
            list.put(entry);
        }
        return list;
    }
}
