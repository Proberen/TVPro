package com.fongmi.android.tv.ui.dialog;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.guanying.GuanyingSwitchLines.Line;
import com.fongmi.android.tv.utils.ResUtil;

import java.util.List;
import java.util.function.Consumer;

/** A focusable overlay in the current Activity. The video Surface stays attached. */
public final class LineSwitchDialog extends Dialog {
    private final LinearLayout rows;
    private final TextView all;
    private final Consumer<Line> select;

    public LineSwitchDialog(Activity activity, String episode, Consumer<Line> select, Runnable more) {
        super(activity);
        this.select = select;
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        int padding = ResUtil.dp2px(20);
        panel.setPadding(padding, padding, padding, padding);
        boolean light = com.fongmi.android.tv.setting.TvProTheme.isLight(activity);
        panel.setBackgroundResource(light ? R.drawable.shape_player_child_sheet_panel_light : R.drawable.shape_player_child_sheet_panel);
        TextView title = new TextView(activity);
        title.setText("换源  ·  " + episode);
        title.setTextColor(light ? 0xF5101522 : ContextCompat.getColor(activity, R.color.guanying_text));
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setMaxLines(2);
        title.setPadding(0, ResUtil.dp2px(2), 0, ResUtil.dp2px(10));
        title.setTextSize(20);
        panel.addView(title);
        ScrollView list = new ScrollView(activity);
        list.setFocusable(false);
        rows = new LinearLayout(activity);
        rows.setOrientation(LinearLayout.VERTICAL);
        list.addView(rows);
        panel.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        all = button("全部线路", () -> { dismiss(); more.run(); });
        panel.addView(all);
        setContentView(panel);
        Window window = getWindow();
        if (window != null) {
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.setDimAmount(0.22f);
            int inset = ResUtil.dp2px(18);
            int width = Math.min(ResUtil.dp2px(380), Math.max(ResUtil.dp2px(280), ResUtil.getScreenWidth() - inset * 2));
            int height = Math.max(ResUtil.dp2px(280), ResUtil.getScreenHeight() - inset * 2);
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.width = width;
            lp.height = height;
            lp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
            lp.x = inset;
            lp.y = 0;
            window.setAttributes(lp);
            window.setLayout(width, height);
            window.setFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
            PlayerGlassWindow.apply(window);
        }
        setCanceledOnTouchOutside(true);
        setOnKeyListener((dialog, code, event) -> {
            if (code != KeyEvent.KEYCODE_DPAD_LEFT) return false;
            if (event.getAction() == KeyEvent.ACTION_UP) cancel();
            return true;
        });
        all.requestFocus();
    }

    public void update(List<Line> lines) {
        if (!isShowing()) return;
        View focus = getCurrentFocus();
        Object tag = focus == null ? null : focus.getTag();
        boolean first = rows.getChildCount() == 0;
        rows.removeAllViews();
        View target = null;
        for (Line line : lines) {
            TextView row = button(line.label(), () -> select.accept(line));
            row.setTag(line.rowId());
            rows.addView(row);
            if (line.rowId().equals(tag)) target = row;
        }
        if (target == null && (first || focus != all)) target = rows.getChildCount() == 0 ? all : rows.getChildAt(0);
        if (target != null) target.requestFocus();
    }

    private TextView button(String text, Runnable click) {
        TextView row = new TextView(getContext());
        row.setFocusable(true);
        row.setSingleLine();
        row.setText(text);
        boolean light = com.fongmi.android.tv.setting.TvProTheme.isLight(getContext());
        row.setTextColor(ContextCompat.getColorStateList(getContext(), light ? R.color.selector_tvpro_hud_text_light : R.color.selector_control_sheet_text));
        row.setEllipsize(TextUtils.TruncateAt.END);
        row.setTextSize(15);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int inset = ResUtil.dp2px(16);
        row.setPadding(inset, 0, inset, 0);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, ResUtil.dp2px(46));
        size.topMargin = ResUtil.dp2px(8);
        row.setLayoutParams(size);
        row.setBackgroundResource(light ? R.drawable.selector_control_sheet_button_light : R.drawable.selector_control_sheet_button);
        row.setOnClickListener(v -> click.run());
        return row;
    }

}
