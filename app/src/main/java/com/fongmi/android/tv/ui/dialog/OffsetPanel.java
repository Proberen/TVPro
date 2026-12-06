package com.fongmi.android.tv.ui.dialog;

import android.content.res.ColorStateList;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.core.content.ContextCompat;
import androidx.media3.common.C;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.DialogOffsetBinding;
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.setting.TvProTheme;
import com.fongmi.android.tv.utils.Util;
import com.google.android.material.slider.Slider;

import java.util.Locale;
import java.util.function.LongConsumer;

final class OffsetPanel {

    private static final long OFFSET_STEP_MS = 100;

    private final DialogOffsetBinding binding;
    private final PlayerManager player;
    private final int type;

    OffsetPanel(DialogOffsetBinding binding, PlayerManager player, int type) {
        this.binding = binding;
        this.player = player;
        this.type = type;
    }

    void bind() {
        applyTheme();
        setupOffset(binding.audioSlider, binding.audioValue, player.getAudioOffsetMs(), player::setAudioOffsetMs);
        setupOffset(binding.textSlider, binding.textValue, player.getTextOffsetMs(), player::setTextOffsetMs);
        binding.reset.setOnClickListener(this::onReset);
        getSection().setVisibility(View.VISIBLE);
        getSlider().requestFocus();
    }

    private void applyTheme() {
        if (!Util.isLeanback()) return;
        var ctx = binding.getRoot().getContext();
        boolean light = TvProTheme.isLight(ctx);
        binding.getRoot().setBackgroundResource(light ? R.drawable.shape_player_child_sheet_panel_light : R.drawable.shape_player_child_sheet_panel);
        if (light) {
            tintTexts(binding.getRoot(), 0xFF121826);
            binding.reset.setBackgroundTintList(null);
            binding.reset.setBackgroundResource(R.drawable.selector_control_sheet_button_light);
            binding.reset.setTextColor(ContextCompat.getColorStateList(ctx, R.color.selector_tvpro_hud_text_light));
            ColorStateList active = ColorStateList.valueOf(0xFF121826);
            ColorStateList inactive = ColorStateList.valueOf(0x33121826);
            for (Slider s : new Slider[]{binding.audioSlider, binding.textSlider}) {
                s.setThumbTintList(active);
                s.setTrackActiveTintList(active);
                s.setTrackInactiveTintList(inactive);
            }
        }
    }

    private void tintTexts(View view, int color) {
        if (view instanceof TextView tv && view != binding.reset) tv.setTextColor(color);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) tintTexts(group.getChildAt(i), color);
        }
    }

    private ViewGroup getSection() {
        return type == C.TRACK_TYPE_AUDIO ? binding.audioSection : binding.textSection;
    }

    private Slider getSlider() {
        return type == C.TRACK_TYPE_AUDIO ? binding.audioSlider : binding.textSlider;
    }

    private TextView getLabel() {
        return type == C.TRACK_TYPE_AUDIO ? binding.audioValue : binding.textValue;
    }

    private void onReset(View view) {
        getSlider().setValue(0);
        getLabel().setText(format(0));
        if (type == C.TRACK_TYPE_TEXT) player.setTextOffsetMs(0);
        if (type == C.TRACK_TYPE_AUDIO) player.setAudioOffsetMs(0);
    }

    private void setupOffset(Slider slider, TextView label, long valueMs, LongConsumer setter) {
        float clamped = Math.max(slider.getValueFrom(), Math.min(slider.getValueTo(), valueMs));
        slider.clearOnChangeListeners();
        slider.setLabelFormatter(this::format);
        slider.setValue(clamped);
        label.setText(format(clamped));
        slider.addOnChangeListener((source, value, fromUser) -> {
            if (!fromUser) return;
            setter.accept(Math.round(value / OFFSET_STEP_MS) * OFFSET_STEP_MS);
            label.setText(format(value));
        });
    }

    private String format(float value) {
        return String.format(Locale.getDefault(), "%+.1fs", value / 1000f);
    }
}
