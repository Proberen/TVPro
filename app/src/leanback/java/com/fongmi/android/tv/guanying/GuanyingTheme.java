package com.fongmi.android.tv.guanying;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.Set;

final class GuanyingTheme {
    private static final Set<String> MODES = Set.of("dark", "light");
    private static final Set<String> ACCENTS = Set.of("warm-ivory", "cyan-tech", "amber-cinema", "emerald-signal", "cobalt-pulse", "crimson-stage");
    private static final Set<String> BUTTONS = Set.of("navigation", "playback", "detail", "episodes", "category", "search", "settings");
    private final SharedPreferences prefs;

    GuanyingTheme(Context context) {
        prefs = context.getSharedPreferences("guanying_appearance", Context.MODE_PRIVATE);
    }

    int background() {
        return "light".equals(prefs.getString("mode", "dark")) ? Color.rgb(238, 242, 249) : Color.rgb(7, 10, 16);
    }

    synchronized JSONObject get() throws JSONException {
        String mode = prefs.getString("mode", "dark"), accent = prefs.getString("accent", "warm-ivory");
        JSONObject overrides = new JSONObject();
        try {
            JSONObject stored = new JSONObject(prefs.getString("overrides", "{}"));
            for (String key : BUTTONS) if (ACCENTS.contains(stored.optString(key))) overrides.put(key, stored.getString(key));
        } catch (JSONException ignored) { }
        return new JSONObject().put("mode", MODES.contains(mode) ? mode : "dark")
                .put("accent", ACCENTS.contains(accent) ? accent : "warm-ivory").put("overrides", overrides);
    }

    synchronized JSONObject set(JSONObject args) throws JSONException {
        JSONObject current = get();
        for (Iterator<String> it = args.keys(); it.hasNext();) {
            String field = it.next();
            if ("mode".equals(field)) current.put(field, value(args, field, MODES));
            else if ("accent".equals(field)) current.put(field, value(args, field, ACCENTS));
            else if ("overrides".equals(field)) {
                JSONObject input = args.getJSONObject(field), overrides = new JSONObject();
                for (Iterator<String> keys = input.keys(); keys.hasNext();) {
                    String key = keys.next();
                    if (!BUTTONS.contains(key)) throw new JSONException("未知的按钮配色分组");
                    overrides.put(key, value(input, key, ACCENTS));
                }
                current.put(field, overrides);
            } else throw new JSONException("未知的外观设置");
        }
        prefs.edit().putString("mode", current.getString("mode")).putString("accent", current.getString("accent"))
                .putString("overrides", current.getJSONObject("overrides").toString()).apply();
        return current;
    }

    private static String value(JSONObject input, String key, Set<String> allowed) throws JSONException {
        if (input.get(key) instanceof String text && allowed.contains(text)) return text;
        throw new JSONException("外观设置值无效");
    }
}
