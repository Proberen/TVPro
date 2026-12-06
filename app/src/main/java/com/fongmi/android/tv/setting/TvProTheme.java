package com.fongmi.android.tv.setting;

import android.content.Context;
import android.content.SharedPreferences;

public final class TvProTheme {

    public static final String PREFS = "guanying_appearance";
    public static final String KEY_MODE = "mode";
    public static final String MODE_DARK = "dark";
    public static final String MODE_LIGHT = "light";

    private TvProTheme() {
    }

    public static boolean isLight(Context context) {
        if (context == null) return false;
        SharedPreferences prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return MODE_LIGHT.equals(prefs.getString(KEY_MODE, MODE_DARK));
    }

    public static String getMode(Context context) {
        return isLight(context) ? MODE_LIGHT : MODE_DARK;
    }
}
