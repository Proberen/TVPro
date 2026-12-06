package com.fongmi.android.tv.ui.dialog;

import android.app.Dialog;
import android.os.Bundle;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.coordinatorlayout.widget.CoordinatorLayout;
import androidx.core.view.WindowCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Parse;
import com.fongmi.android.tv.databinding.ActivityVideoBinding;
import com.fongmi.android.tv.databinding.DialogControlBinding;
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.player.lut.LutPreset;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.setting.TvProTheme;
import com.fongmi.android.tv.ui.activity.VideoActivity;
import com.fongmi.android.tv.ui.adapter.ParseAdapter;
import com.fongmi.android.tv.ui.custom.SpaceItemDecoration;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Timer;
import com.fongmi.android.tv.utils.Util;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.slider.Slider;

import java.util.Arrays;
import java.util.List;

public class ControlDialog extends BaseBottomSheetDialog implements ParseAdapter.OnClickListener {

    private final String[] scale;
    private DialogControlBinding binding;
    private ActivityVideoBinding parent;
    private List<TextView> scales;
    private List<TextView> speeds;
    private PlayerManager player;
    private History history;
    private boolean parse;
    private boolean speedOnly;
    private int scrollBasePaddingBottom;

    public ControlDialog() {
        this.scale = ResUtil.getStringArray(R.array.select_scale);
    }

    public static ControlDialog create() {
        return new ControlDialog();
    }

    public ControlDialog parent(ActivityVideoBinding parent) {
        this.parent = parent;
        return this;
    }

    public ControlDialog history(History history) {
        this.history = history;
        return this;
    }

    public ControlDialog parse(boolean parse) {
        this.parse = parse;
        return this;
    }

    public ControlDialog speedOnly(boolean speedOnly) {
        this.speedOnly = speedOnly;
        return this;
    }

    public ControlDialog player(PlayerManager player) {
        this.player = player;
        return this;
    }

    public ControlDialog show(FragmentActivity activity) {
        for (Fragment f : activity.getSupportFragmentManager().getFragments()) if (f instanceof ControlDialog) return this;
        show(activity.getSupportFragmentManager(), null);
        return this;
    }

    @NonNull
    @Override
    public Dialog onCreateDialog(Bundle savedInstanceState) {
        Dialog dialog = super.onCreateDialog(savedInstanceState);
        configureWindow(dialog);
        return dialog;
    }

    @Override
    public void onStart() {
        super.onStart();
        configureWindow(getDialog());
        focusInitialControl();
    }

    private void configureWindow(Dialog dialog) {
        if (dialog == null || dialog.getWindow() == null) return;
        Window window = dialog.getWindow();
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDimAmount(0f);
        window.setBackgroundDrawableResource(android.R.color.transparent);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        WindowCompat.setDecorFitsSystemWindows(window, false);
        PlayerGlassWindow.apply(window);
        Util.hideSystemUI(window);
        if (getActivity() != null) Util.hideSystemUI(getActivity());
        window.getDecorView().post(() -> Util.hideSystemUI(window));
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        binding = DialogControlBinding.inflate(inflater, container, false);
        scales = Arrays.asList(binding.scale0, binding.scale1, binding.scale2, binding.scale3, binding.scale4);
        speeds = Arrays.asList(binding.speed05, binding.speed075, binding.speed10, binding.speed125, binding.speed15, binding.speed175, binding.speed20, binding.speed25, binding.speed30, binding.speed50);
        return binding;
    }

    @Override
    protected void initView() {
        binding.getRoot().setClipToOutline(true);
        scrollBasePaddingBottom = binding.controlScroll.getPaddingBottom();
        setControlPadding();
        setSheetBackground();
        binding.decode.setText(parent.control.action.decode.getText());
        setLut();
        binding.ending.setText(parent.control.action.ending.getText());
        binding.opening.setText(parent.control.action.opening.getText());
        binding.repeat.setSelected(parent.control.action.repeat.isSelected());
        binding.autoResume.setSelected(PlayerSetting.isAutoResume());
        binding.karaoke.setSelected(PlayerSetting.isKaraokeMode());
        binding.immersiveAudio.setSelected(PlayerSetting.isImmersiveAudioMode());
        setKaraokeVisible();
        setImmersiveAudioVisible();
        binding.timer.setSelected(Timer.get().isRunning());
        setTrackVisible();
        setTitleVisible();
        setScaleText();
        setEpisodeColumn();
        setPlayer();
        setParse();
        boolean compactHud = isCompactPrimaryHud();
        binding.usualControls.setVisibility(speedOnly ? View.GONE : View.VISIBLE);
        binding.advanced.setVisibility(speedOnly ? View.GONE : View.VISIBLE);
        binding.extraSpeeds.setVisibility(speedOnly ? View.VISIBLE : View.GONE);
        binding.speedSection.setVisibility(speedOnly || (!compactHud && parent.control.action.speed.getVisibility() == View.VISIBLE) ? View.VISIBLE : View.GONE);
        binding.cast.setVisibility(parent.control.action.cast.getVisibility());
        binding.fullscreen.setVisibility(parent.control.action.fullscreen.getVisibility());
        binding.panDiagnostic.setVisibility(View.GONE);
        binding.playParams.setVisibility(parent.control.action.playParams.getVisibility());
        binding.capability.setVisibility(View.GONE);
        binding.lut.setVisibility(View.GONE);
        binding.episodeColumnText.setVisibility(View.GONE);
        binding.episodeColumnRow.setVisibility(View.GONE);
        applyGlassTheme();
    }

    private void applyGlassTheme() {
        boolean light = TvProTheme.isLight(requireContext());
        binding.getRoot().setBackgroundResource(light ? R.drawable.shape_dialog_control_glass_panel_light : R.drawable.shape_dialog_control_glass_panel);
        int pillBg = light ? R.drawable.selector_control_sheet_button_light : R.drawable.selector_control_sheet_button;
        android.content.res.ColorStateList pillText = androidx.core.content.ContextCompat.getColorStateList(requireContext(), light ? R.color.selector_tvpro_hud_text_light : R.color.selector_control_sheet_text);
        int titleColor = light ? 0x99121826 : 0xB8FFFFFF;
        applyGroupTheme(binding.controlScroll, pillBg, pillText, titleColor);
    }

    private void applyGroupTheme(View view, int pillBg, android.content.res.ColorStateList pillText, int titleColor) {
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) applyGroupTheme(group.getChildAt(i), pillBg, pillText, titleColor);
        } else if (view instanceof TextView tv) {
            if (tv.isFocusable() || tv.isClickable()) {
                tv.setBackgroundResource(pillBg);
                if (pillText != null) tv.setTextColor(pillText);
            } else {
                tv.setTextColor(titleColor);
            }
        }
    }

    private void setControlPadding() {
        int bottom = scrollBasePaddingBottom + getNavigationBottomInset();
        binding.controlScroll.setPaddingRelative(binding.controlScroll.getPaddingStart(), binding.controlScroll.getPaddingTop(), binding.controlScroll.getPaddingEnd(), bottom);
    }

    @Override
    protected void initEvent() {
        binding.timer.setOnClickListener(this::onTimer);
        binding.advanced.setOnClickListener(v -> toggleAdvanced());
        binding.cast.setOnClickListener(v -> dismissAndRun(() -> parent.control.action.cast.performClick()));
        binding.playParams.setOnClickListener(v -> dismiss(parent.control.action.playParams));
        binding.capability.setOnClickListener(v -> dismissAndRun(() -> parent.control.action.codecCapability.performClick()));
        binding.karaoke.setOnClickListener(v -> setKaraoke());
        binding.immersiveAudio.setOnClickListener(v -> setImmersiveAudio());
        binding.speed.addOnChangeListener(this::setSpeed);
        for (TextView view : speeds) view.setOnClickListener(this::setSpeedPreset);
        for (TextView view : scales) view.setOnClickListener(this::setScale);
        binding.reset.setOnClickListener(v -> dismiss(parent.control.action.reset));
        binding.fullscreen.setOnClickListener(v -> dismiss(parent.control.action.fullscreen));
        binding.text.setOnClickListener(v -> onTrack(binding.text));
        binding.audio.setOnClickListener(v -> onTrack(binding.audio));
        binding.video.setOnClickListener(v -> onTrack(binding.video));
        binding.episodeColumn1.setOnClickListener(v -> setEpisodeColumn(1));
        binding.episodeColumn2.setOnClickListener(v -> setEpisodeColumn(2));
        binding.compactEpisodeTitle.setOnClickListener(v -> setCompactEpisodeTitle());
        binding.title.setOnClickListener(v -> dismissAndRun(activity -> {
            if (activity instanceof Listener listener) listener.onTitlePanel();
        }));
        binding.player.setOnClickListener(v -> dismiss(parent.control.action.player));
        binding.danmaku.setOnClickListener(v -> dismissAndRun(activity -> {
            if (activity instanceof Listener listener) listener.onDanmakuPanel();
        }));
        binding.repeat.setOnClickListener(v -> active(binding.repeat, parent.control.action.repeat));
        binding.autoResume.setOnClickListener(v -> {
            boolean next = !PlayerSetting.isAutoResume();
            PlayerSetting.putAutoResume(next);
            binding.autoResume.setSelected(next);
            com.fongmi.android.tv.utils.Notify.show(next ? "已开启自动续播（断点记忆与连播下集）" : "已关闭自动续播");
        });
        binding.decode.setOnClickListener(v -> click(binding.decode, parent.control.action.decode));
        binding.lut.setOnClickListener(v -> dismiss(parent.control.action.lut));
        binding.ending.setOnClickListener(v -> click(binding.ending, parent.control.action.ending));
        binding.opening.setOnClickListener(v -> click(binding.opening, parent.control.action.opening));
        binding.panDiagnostic.setOnClickListener(v -> onPanDiagnostic());
        binding.player.setOnLongClickListener(v -> longClick(binding.player, parent.control.action.player));
        binding.ending.setOnLongClickListener(v -> longClick(binding.ending, parent.control.action.ending));
        binding.opening.setOnLongClickListener(v -> longClick(binding.opening, parent.control.action.opening));
        binding.karaoke.setOnLongClickListener(v -> {
            dismissAndRun(activity -> {
                if (activity instanceof Listener listener) listener.onKaraokeTrackPanel();
            });
            return true;
        });
        bindRemoteFocus();
    }

    private void bindRemoteFocus() {
        List<View> views = Arrays.asList(
                binding.fullscreen, binding.lut, binding.reset, binding.repeat, binding.autoResume, binding.timer, binding.karaoke,
                binding.cast, binding.advanced, binding.playParams, binding.capability,
                binding.player, binding.decode, binding.opening, binding.ending, binding.immersiveAudio,
                binding.panDiagnostic,
                binding.text, binding.audio, binding.video, binding.danmaku, binding.title,
                binding.episodeColumn1, binding.episodeColumn2, binding.compactEpisodeTitle
        );
        for (View view : views) setRemoteFocusable(view);
        for (TextView view : speeds) setRemoteFocusable(view);
        for (TextView view : scales) setRemoteFocusable(view);
    }

    private void setRemoteFocusable(View view) {
        if (view == null) return;
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
    }

    private void focusInitialControl() {
        if (binding == null || !isAdded()) return;
        View target = binding.timer;
        if (speedOnly) {
            target = binding.speed10;
            for (TextView speed : speeds) if (speed.isSelected()) target = speed;
        }
        target.requestFocus();
    }

    private void toggleAdvanced() {
        boolean expand = binding.advancedGroup.getVisibility() != View.VISIBLE;
        binding.advancedGroup.setVisibility(expand ? View.VISIBLE : View.GONE);
        binding.extraSpeeds.setVisibility(expand ? View.VISIBLE : View.GONE);
        binding.advanced.setText(expand ? R.string.tvpro_player_collapse : R.string.tvpro_player_advanced);
        binding.advanced.setSelected(expand);
        if (getDialog() instanceof BottomSheetDialog dialog) setBehavior(dialog);
    }

    private boolean isCompactPrimaryHud() {
        return !speedOnly && parent != null && parent.control.action.moreControls.getVisibility() == View.VISIBLE;
    }

    private void dismissAndRun(Runnable action) {
        dismissAndRun(activity -> action.run());
    }

    private void dismissAndRun(java.util.function.Consumer<FragmentActivity> action) {
        FragmentActivity activity = getActivity();
        if (activity instanceof VideoActivity videoActivity) videoActivity.suppressDialogReturnFocus();
        dismissAllowingStateLoss();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        App.post(() -> {
            if (!activity.isFinishing() && !activity.isDestroyed()) action.accept(activity);
        }, 70);
    }

    private void onTimer(View view) {
        dismissAndRun(activity -> TimerDialog.create().show(activity));
    }

    private void onPanDiagnostic() {
        FragmentActivity activity = getActivity();
        PlayerManager current = player;
        if (activity == null || current == null) return;
        if (activity instanceof VideoActivity videoActivity) videoActivity.suppressDialogReturnFocus();
        dismissAllowingStateLoss();
        App.post(() -> PanNetworkDiagnosticDialog.show(activity, current), 140);
    }

    private void setKaraoke() {
        PlayerSetting.putKaraokeMode(!PlayerSetting.isKaraokeMode());
        binding.karaoke.setSelected(PlayerSetting.isKaraokeMode());
        ((Listener) requireActivity()).onKaraokeModeChanged();
    }

    private void setImmersiveAudio() {
        PlayerSetting.putImmersiveAudioMode(!PlayerSetting.isImmersiveAudioMode());
        binding.immersiveAudio.setSelected(PlayerSetting.isImmersiveAudioMode());
        ((Listener) requireActivity()).onImmersiveAudioModeChanged();
    }

    private void onTrack(View view) {
        int type = Integer.parseInt(view.getTag().toString());
        dismissAndRun(activity -> {
            if (activity instanceof Listener listener) listener.onTrackPanel(type);
        });
    }

    private void setSheetBackground() {
        binding.sheetWall.setVisibility(View.GONE);
    }

    private void setSpeed(@NonNull Slider slider, float value, boolean fromUser) {
        if (!fromUser) return;
        applySpeed(value);
    }

    private void applySpeed(float speed) {
        PlayerSetting.putDefaultSpeed(speed);
        parent.control.action.speed.setText(player.setSpeed(speed));
        setSpeedPresets();
        binding.speed.setValue(Math.max(player.getSpeed(), 0.5f));
        if (history != null) history.setSpeed(player.getSpeed());
    }

    private void setSpeedPreset(View view) {
        applySpeed(Float.parseFloat(view.getTag().toString()));
        if (speedOnly) dismiss();
    }

    private void setSpeedPresets() {
        float speed = player.getSpeed();
        for (TextView view : speeds) view.setSelected(Math.abs(Float.parseFloat(view.getTag().toString()) - speed) < 0.01f);
    }

    private void setScaleText() {
        for (int i = 0; i < scales.size(); i++) {
            scales.get(i).setText(scale[i]);
            scales.get(i).setSelected(scales.get(i).getText().equals(parent.control.action.scale.getText()));
        }
    }

    private void setParse() {
        setParseVisible(parse);
        binding.parse.setHasFixedSize(true);
        binding.parse.setItemAnimator(null);
        binding.parse.addItemDecoration(new SpaceItemDecoration(8));
        ParseAdapter adapter = new ParseAdapter(this);
        binding.parse.setAdapter(adapter);
        adapter.addAll(VodConfig.get().getParses());
    }

    private void setScale(View view) {
        for (TextView textView : scales) textView.setSelected(false);
        ((Listener) requireActivity()).onScale(Integer.parseInt(view.getTag().toString()));
        view.setSelected(true);
    }

    private void setEpisodeColumn(int column) {
        ((Listener) requireActivity()).onEpisodeColumn(column);
        setEpisodeColumn();
    }

    private void setEpisodeColumn() {
        int column = PlayerSetting.getEpisodeColumn();
        binding.episodeColumn1.setSelected(column == 1);
        binding.episodeColumn2.setSelected(column == 2);
        binding.compactEpisodeTitle.setSelected(Setting.isCompactEpisodeTitle());
        binding.episodeColumnText.setVisibility(View.GONE);
        binding.episodeColumnRow.setVisibility(View.GONE);
    }

    private void setCompactEpisodeTitle() {
        Setting.putCompactEpisodeTitle(!Setting.isCompactEpisodeTitle());
        binding.compactEpisodeTitle.setSelected(Setting.isCompactEpisodeTitle());
        ((Listener) requireActivity()).onCompactEpisodeTitleChanged();
    }

    private void active(View view, TextView target) {
        target.performClick();
        view.setSelected(target.isSelected());
    }

    private void click(TextView view, TextView target) {
        target.performClick();
        view.setText(target.getText());
    }

    private boolean longClick(TextView view, TextView target) {
        target.performLongClick();
        view.setText(target.getText());
        return true;
    }

    private void dismiss(View view) {
        FragmentActivity activity = getActivity();
        if (activity instanceof VideoActivity videoActivity) videoActivity.suppressDialogReturnFocus();
        dismissAllowingStateLoss();
        view.post(view::performClick);
    }

    public void setPlayer() {
        if (binding == null || parent == null) return;
        binding.speed.setValue(Math.max(player.getSpeed(), 0.5f));
        setSpeedPresets();
        binding.player.setText(parent.control.action.player.getText());
        binding.reset.setText(parent.control.action.reset.getText());
        setLut();
        setEpisodeColumn();
        binding.decode.setVisibility(parent.control.action.decode.getVisibility());
        binding.danmaku.setVisibility(View.GONE);
        setKaraokeVisible();
        setImmersiveAudioVisible();
        binding.player.setVisibility(parent.control.action.player.getVisibility());
        binding.lut.setVisibility(View.GONE);
        binding.reset.setVisibility(parent.control.action.reset.getVisibility());
        binding.repeat.setVisibility(parent.control.action.repeat.getVisibility());
        binding.opening.setVisibility(parent.control.action.opening.getVisibility());
        binding.ending.setVisibility(parent.control.action.ending.getVisibility());
        setTrackVisible();
    }

    public void setLut() {
        if (binding == null || parent == null) return;
        binding.lut.setText(parent.control.action.lut.getText());
    }

    public void setParseVisible(boolean visible) {
        binding.parse.setVisibility(visible ? View.VISIBLE : View.GONE);
        binding.parseText.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    public void setTrackVisible() {
        binding.text.setVisibility(parent.control.action.text.getVisibility());
        binding.audio.setVisibility(parent.control.action.audio.getVisibility());
        binding.danmaku.setVisibility(View.GONE);
        binding.video.setVisibility(parent.control.action.video.getVisibility());
        boolean visible = binding.text.getVisibility() != View.GONE || binding.audio.getVisibility() != View.GONE || binding.video.getVisibility() != View.GONE || binding.title.getVisibility() != View.GONE;
        binding.trackText.setVisibility(visible ? View.VISIBLE : View.GONE);
        binding.trackRow.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private void setKaraokeVisible() {
        binding.karaoke.setVisibility(parent.control.action.karaoke.getVisibility());
    }

    private void setImmersiveAudioVisible() {
        FragmentActivity activity = getActivity();
        boolean visible = activity instanceof Listener listener && listener.isControlAudioContent();
        binding.immersiveAudio.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    @Override
    protected boolean transparent() {
        return true;
    }

    @Override
    protected void setBehavior(BottomSheetDialog dialog) {
        FrameLayout sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet == null) return;
        sheet.setBackgroundColor(ResUtil.getColor(R.color.transparent));
        if (sheet.getParent() instanceof View) ((View) sheet.getParent()).setBackgroundColor(ResUtil.getColor(R.color.transparent));
        if (Util.isLeanback()) {
            ViewGroup.LayoutParams lp = sheet.getLayoutParams();
            lp.width = getLeanbackControlWidth();
            if (lp instanceof CoordinatorLayout.LayoutParams clp) {
                clp.gravity = Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM;
            }
            sheet.setLayoutParams(lp);
            sheet.setPadding(0, ResUtil.dp2px(18), 0, ResUtil.dp2px(36));
            sheet.setClipChildren(false);
            sheet.setClipToPadding(false);
        }
        BottomSheetBehavior<FrameLayout> behavior = BottomSheetBehavior.from(sheet);
        behavior.setFitToContents(false);
        behavior.setDraggable(false);
        setSheetHeight(sheet, behavior);
        sheet.post(() -> setSheetHeight(sheet, behavior));
    }

    private int getLeanbackControlWidth() {
        int screen = ResUtil.getScreenWidth(requireContext());
        if (ResUtil.isLand(requireContext())) return Math.min(ResUtil.dp2px(680), Math.round(screen * 0.66f));
        return Math.min(ResUtil.dp2px(560), Math.round(screen * 0.90f));
    }

    private void setSheetHeight(FrameLayout sheet, BottomSheetBehavior<FrameLayout> behavior) {
        int height = Math.min(getPanelMaxHeight(), getContentHeight(sheet));
        ViewGroup.LayoutParams params = sheet.getLayoutParams();
        params.height = height;
        sheet.setLayoutParams(params);
        behavior.setPeekHeight(height);
        behavior.setExpandedOffset(Math.max(0, ResUtil.getScreenHeight(requireContext()) - height));
        behavior.setSkipCollapsed(true);
        behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
    }

    private int getContentHeight(FrameLayout sheet) {
        if (binding == null || binding.controlScroll.getChildCount() == 0) return getPanelMaxHeight();
        setControlPadding();
        View content = binding.controlScroll.getChildAt(0);
        int width = sheet.getWidth() > 0 ? sheet.getWidth() : (Util.isLeanback() ? getLeanbackControlWidth() : ResUtil.getScreenWidth(requireContext()));
        int contentWidth = Math.max(0, width - binding.controlScroll.getPaddingStart() - binding.controlScroll.getPaddingEnd());
        content.measure(View.MeasureSpec.makeMeasureSpec(contentWidth, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        return content.getMeasuredHeight() + binding.controlScroll.getPaddingTop() + binding.controlScroll.getPaddingBottom() + sheet.getPaddingTop() + sheet.getPaddingBottom() + ResUtil.dp2px(8);
    }

    private int getPanelMaxHeight() {
        int screen = ResUtil.getScreenHeight(requireContext());
        if (ResUtil.isLand(requireContext())) return Math.max(ResUtil.dp2px(280), Math.min(ResUtil.dp2px(460), Math.round(screen * 0.88f)));
        int available = getPortAvailableHeight(screen);
        int desired = Math.min(ResUtil.dp2px(640), Math.round(screen * 0.68f));
        int min = ResUtil.dp2px(330);
        if (available <= min) return available;
        return Math.min(available, Math.max(min, desired));
    }

    private int getPortAvailableHeight(int fallback) {
        if (parent == null || parent.video.getHeight() <= 0) return Math.round(fallback * 0.58f);
        int[] video = new int[2];
        int[] root = new int[2];
        parent.video.getLocationOnScreen(video);
        parent.getRoot().getLocationOnScreen(root);
        int rootBottom = root[1] + parent.getRoot().getHeight();
        int videoBottom = video[1] + parent.video.getHeight();
        return Math.max(ResUtil.dp2px(260), rootBottom - videoBottom - getNavigationBottomInset());
    }

    private int getNavigationBottomInset() {
        if (ResUtil.isLand(requireContext())) return 0;
        WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(requireActivity().getWindow().getDecorView());
        int bottom = insets == null ? 0 : insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom;
        return Math.max(bottom, ResUtil.dp2px(48));
    }

    public void setTitleVisible() {
        binding.title.setVisibility(parent.control.action.title.getVisibility());
        setTrackVisible();
    }

    @Override
    public void onItemClick(Parse item) {
        ((Listener) requireActivity()).onParse(item);
        binding.parse.getAdapter().notifyItemRangeChanged(0, binding.parse.getAdapter().getItemCount());
    }

    public interface Listener {

        boolean isControlAudioContent();

        void onScale(int tag);

        void onEpisodeColumn(int column);

        void onCompactEpisodeTitleChanged();

        void onParse(Parse item);

        void onLutSelected(LutPreset preset);

        void onLutImport();

        void onLutDir();

        void onTrackPanel(int type);

        void onTitlePanel();

        void onDanmakuPanel();

        void onImmersiveAudioModeChanged();

        void onKaraokeModeChanged();

        boolean onKaraokeTrackPanel();
    }
}
