package com.fongmi.android.tv.ui.dialog;

import android.app.Dialog;
import android.os.Build;
import android.view.Window;
import android.view.WindowManager;

import androidx.annotation.Nullable;

import com.fongmi.android.tv.utils.ResUtil;

/**
 * Safely enables native Android 12+ (API 31+) cross-window blur behind frosted
 * glass player dialogs when supported and enabled by the system compositor.
 */
public final class PlayerGlassWindow {

    private static final boolean ENABLE_CROSS_WINDOW_BLUR = false;

    private PlayerGlassWindow() {
    }

    public static void apply(@Nullable Dialog dialog) {
        if (dialog != null) apply(dialog.getWindow());
    }

    public static void apply(@Nullable Window window) {
        if (!ENABLE_CROSS_WINDOW_BLUR || window == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        try {
            WindowManager wm = window.getWindowManager();
            if (wm == null || !wm.isCrossWindowBlurEnabled()) return;
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
            window.setBackgroundBlurRadius(ResUtil.dp2px(32));
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.setBlurBehindRadius(ResUtil.dp2px(7));
            window.setAttributes(lp);
        } catch (Throwable ignored) {
        }
    }
}
