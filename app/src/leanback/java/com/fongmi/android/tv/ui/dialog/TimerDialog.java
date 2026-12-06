package com.fongmi.android.tv.ui.dialog;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.databinding.DialogTimerBinding;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Timer;
import com.fongmi.android.tv.utils.Util;

import java.util.Formatter;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

public class TimerDialog extends BaseBottomSheetDialog implements Timer.Callback {

    private final StringBuilder builder;
    private final Formatter formatter;
    private DialogTimerBinding binding;

    public TimerDialog() {
        builder = new StringBuilder();
        formatter = new Formatter(builder, Locale.getDefault());
    }

    public static TimerDialog create() {
        return new TimerDialog();
    }

    public void show(FragmentActivity activity) {
        for (Fragment f : activity.getSupportFragmentManager().getFragments()) if (f instanceof TimerDialog) return;
        show(activity.getSupportFragmentManager(), null);
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = DialogTimerBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        onTick(Timer.get().getTick());
        binding.list.setVisibility(Timer.get().isRunning() ? View.GONE : View.VISIBLE);
        binding.timer.setVisibility(Timer.get().isRunning() ? View.VISIBLE : View.GONE);
        applyGlassTheme();
    }

    private void applyGlassTheme() {
        boolean light = com.fongmi.android.tv.setting.TvProTheme.isLight(requireContext());
        binding.getRoot().setBackgroundResource(light ? com.fongmi.android.tv.R.drawable.shape_player_child_sheet_panel_light : com.fongmi.android.tv.R.drawable.shape_player_child_sheet_panel);
        int bg = light ? com.fongmi.android.tv.R.drawable.selector_control_sheet_button_light : com.fongmi.android.tv.R.drawable.selector_control_sheet_button;
        android.content.res.ColorStateList text = androidx.core.content.ContextCompat.getColorStateList(requireContext(), light ? com.fongmi.android.tv.R.color.selector_tvpro_hud_text_light : com.fongmi.android.tv.R.color.selector_control_sheet_text);
        int titleColor = light ? 0xF5101522 : 0xF5FFFFFF;
        applyThemeRecursive(binding.getRoot(), bg, text, titleColor);
    }

    private void applyThemeRecursive(View view, int bg, android.content.res.ColorStateList text, int titleColor) {
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) applyThemeRecursive(group.getChildAt(i), bg, text, titleColor);
        } else if (view instanceof android.widget.TextView tv) {
            if (tv.isFocusable() || tv.isClickable()) {
                tv.setBackgroundResource(bg);
                if (text != null) tv.setTextColor(text);
            } else {
                tv.setTextColor(titleColor);
            }
        }
    }

    @Override
    protected void initEvent() {
        Timer.get().setCallback(this);
        binding.delay.setOnClickListener(this::onDelay);
        binding.reset.setOnClickListener(this::onReset);
        binding.time1.setOnClickListener(this::setTimer);
        binding.time2.setOnClickListener(this::setTimer);
        binding.time3.setOnClickListener(this::setTimer);
        binding.time4.setOnClickListener(this::setTimer);
    }

    private void setTimer(View view) {
        int minutes = Integer.parseInt(view.getTag().toString());
        Timer.get().set(TimeUnit.MINUTES.toMillis(minutes));
        dismiss();
    }

    private void onDelay(View view) {
        Timer.get().delay();
    }

    private void onReset(View view) {
        Timer.get().reset();
        dismiss();
    }

    @Override
    public void onTick(long tick) {
        binding.tick.setText(Util.format(builder, formatter, tick));
    }

    @Override
    public void onFinish() {
        dismiss();
    }

    @Override
    protected boolean transparent() {
        return true;
    }

    @Override
    protected boolean stableOverlay() {
        return true;
    }

    @Override
    protected int getLeanbackSheetWidth() {
        return Math.min(ResUtil.dp2px(420), Math.round(ResUtil.getScreenWidth(requireContext()) * 0.44f));
    }

    @Override
    protected int getLeanbackSheetBottomInset() {
        return ResUtil.dp2px(48);
    }

    @Override
    public void dismiss() {
        Timer.get().setCallback(null);
        super.dismiss();
    }
}
