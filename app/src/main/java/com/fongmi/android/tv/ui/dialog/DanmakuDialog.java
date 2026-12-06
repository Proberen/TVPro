package com.fongmi.android.tv.ui.dialog;

import android.app.Activity;
import android.content.Intent;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.api.DanmakuApi;
import com.fongmi.android.tv.bean.Danmaku;
import com.fongmi.android.tv.databinding.DialogDanmakuBinding;
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.setting.DanmakuSetting;
import com.fongmi.android.tv.ui.adapter.DanmakuAdapter;
import com.fongmi.android.tv.ui.custom.SpaceItemDecoration;
import com.fongmi.android.tv.utils.FileChooser;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Util;

import java.util.List;

public final class DanmakuDialog extends BaseBottomSheetDialog implements DanmakuAdapter.OnClickListener {

    private final DanmakuAdapter adapter;
    private DialogDanmakuBinding binding;
    private PlayerManager player;
    private boolean searching;

    public interface Host {

        boolean isDanmakuFullscreen();
    }

    public static DanmakuDialog create() {
        return new DanmakuDialog();
    }

    public DanmakuDialog() {
        this.adapter = new DanmakuAdapter(this);
    }

    public DanmakuDialog player(PlayerManager player) {
        this.player = player;
        return this;
    }

    public void show(FragmentActivity activity) {
        for (Fragment f : activity.getSupportFragmentManager().getFragments()) if (f instanceof DanmakuDialog) return;
        show(activity.getSupportFragmentManager(), null);
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = DialogDanmakuBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        binding.recycler.setItemAnimator(null);
        binding.recycler.setHasFixedSize(true);
        binding.recycler.setAdapter(adapter.addAll(player.getDanmakus()));
        binding.recycler.addItemDecoration(new SpaceItemDecoration(1, 16));
        binding.recycler.post(() -> binding.recycler.scrollToPosition(adapter.getSelected()));
        binding.recycler.setVisibility(adapter.getItemCount() == 0 ? View.GONE : View.VISIBLE);
        binding.search.setVisibility(player.getMetadata() == null || !DanmakuSetting.hasValidApiUrl() ? View.GONE : View.VISIBLE);
        boolean enabled = DanmakuSetting.isLoad();
        binding.load.setChecked(enabled);
        updateLoadUi(enabled);
        if (enabled && adapter.getItemCount() == 0) {
            triggerAutoMatch();
        }
    }

    @Override
    protected void initEvent() {
        binding.search.setOnClickListener(this::onSearch);
        binding.load.setOnCheckedChangeListener((button, checked) -> onLoadChanged(checked));
        binding.choose.setOnClickListener(this::onChoose);
        binding.setting.setOnClickListener(this::onSetting);
    }

    private void onLoadChanged(boolean enabled) {
        DanmakuSetting.putLoad(enabled);
        DanmakuSetting.putShow(enabled);
        if (enabled) DanmakuSetting.putAuto(true);
        player.setDanmakuEnabled(enabled);
        updateLoadUi(enabled);
        if (enabled && !player.haveDanmaku()) {
            triggerAutoMatch();
        }
    }

    private void updateLoadUi(boolean enabled) {
        binding.recycler.setAlpha(enabled ? 1f : 0.45f);
        if (searching) {
            setStatus("正在匹配多平台弹幕…");
        } else if (!enabled) {
            setStatus("弹幕已关闭，开启开关后将自动匹配当前剧集弹幕");
        } else if (adapter.getItemCount() > 0) {
            setStatus("已找到 " + adapter.getItemCount() + " 条弹幕源，可选择切换或点右上角搜索");
        } else {
            setStatus("暂未匹配到弹幕，可点右上角搜索手动查找");
        }
    }

    private void setStatus(String message) {
        if (binding == null) return;
        binding.status.setText(message);
        binding.status.setVisibility(TextUtils.isEmpty(message) ? View.GONE : View.VISIBLE);
    }

    private void triggerAutoMatch() {
        if (searching || player == null || player.getMetadata() == null || !DanmakuSetting.hasValidApiUrl()) return;
        String title = player.getMetadata().title == null ? "" : player.getMetadata().title.toString().trim();
        String episode = player.getMetadata().artist == null ? "" : player.getMetadata().artist.toString().trim();
        if (title.isEmpty()) return;
        searching = true;
        setStatus("正在匹配多平台弹幕…");
        DanmakuApi.searchAll(title, episode, items -> {
            searching = false;
            if (!isAdded() || binding == null) return;
            if (items != null && !items.isEmpty()) {
                player.setDanmakuCandidates(items);
                player.setDanmakuEnabled(DanmakuSetting.isShow());
                adapter.clear();
                adapter.addAll(player.getDanmakus());
                binding.recycler.setVisibility(View.VISIBLE);
                binding.recycler.post(() -> binding.recycler.scrollToPosition(adapter.getSelected()));
                setStatus("已自动加载：" + items.get(0).getName());
            } else {
                setStatus("暂未自动匹配到弹幕，可点右上角搜索手动查找");
            }
        });
    }

    private void onSearch(View view) {
        FragmentActivity activity = getActivity();
        if (activity == null) return;
        dismissAllowingStateLoss();
        if (shouldUseInputDialog(activity)) DanmakuSearchInputDialog.create().player(player).restoreParent(true).show(activity);
        else DanmakuSearchDialog.create().player(player).restoreParent(true).show(activity);
    }

    private boolean shouldUseInputDialog(FragmentActivity activity) {
        return Util.isMobile() && (!(activity instanceof Host) || !((Host) activity).isDanmakuFullscreen());
    }

    private void onChoose(View view) {
        FileChooser.from(launcher).show(new String[]{"text/*"});
        player.pause();
    }

    private void onSetting(View view) {
        FragmentActivity activity = getActivity();
        if (activity == null) return;
        dismissAllowingStateLoss();
        DanmakuSettingDialog.create().player(player).restoreParent(true).show(activity);
    }

    @Override
    public void onItemClick(Danmaku item) {
        boolean turningOff = item.isSelected();
        if (!turningOff) {
            DanmakuSetting.putLoad(true);
            DanmakuSetting.putShow(true);
            player.setDanmakuEnabled(true);
        }
        player.setDanmaku(turningOff ? Danmaku.empty() : item);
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
        return Math.min(ResUtil.dp2px(500), Math.round(ResUtil.getScreenWidth(requireContext()) * 0.52f));
    }

    @Override
    protected int getLeanbackSheetBottomInset() {
        return ResUtil.dp2px(48);
    }

    private final ActivityResultLauncher<Intent> launcher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) return;
        player.setDanmaku(Danmaku.from(FileChooser.getPathFromUri(result.getData().getData())));
        dismiss();
    });
}
