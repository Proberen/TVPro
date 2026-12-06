package com.fongmi.android.tv.ui.dialog;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.coordinatorlayout.widget.CoordinatorLayout;
import androidx.core.content.ContextCompat;
import androidx.core.widget.ImageViewCompat;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.CastVideo;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Device;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.databinding.DialogDeviceBinding;
import com.fongmi.android.tv.dlna.DLNACast;
import com.fongmi.android.tv.dlna.DLNACastManager;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.setting.TvProTheme;
import com.fongmi.android.tv.ui.activity.ScanActivity;
import com.fongmi.android.tv.ui.adapter.DeviceAdapter;
import com.fongmi.android.tv.ui.custom.SpaceItemDecoration;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.ScanTask;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Util;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;

import java.io.IOException;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.FormBody;
import okhttp3.OkHttpClient;
import okhttp3.Response;

public class CastDialog extends BaseBottomSheetDialog implements DeviceAdapter.OnClickListener, ScanTask.Listener, DLNACastManager.DeviceListener, Callback {

    private final FormBody.Builder body;
    private final OkHttpClient client;

    private DialogDeviceBinding binding;
    private DeviceAdapter adapter;
    private ScanTask scanTask;
    private CastVideo video;
    private boolean historyReady;
    private boolean fm;

    public CastDialog() {
        scanTask = new ScanTask(this);
        body = new FormBody.Builder();
        body.add("device", Device.get().toString());
        body.add("config", Config.vod().toString());
        client = OkHttp.client(Constant.TIMEOUT_SYNC);
    }

    public static CastDialog create() {
        return new CastDialog();
    }

    public CastDialog history(History history) {
        if (history == null || TextUtils.isEmpty(history.getVodId())) return this;
        String id = history.getVodId();
        String fd = history.getVodId();
        if (fd.startsWith("/")) fd = Server.get().getAddress() + "/file" + fd.replace(Path.rootPath(), "");
        if (fd.startsWith("file")) fd = Server.get().getAddress() + "/" + fd.replace(Path.rootPath(), "").replace("://", "");
        if (fd.contains("127.0.0.1")) fd = fd.replace("127.0.0.1", Util.getIp());
        body.add("history", history.toString().replace(id, fd));
        historyReady = true;
        return this;
    }

    public CastDialog video(CastVideo video) {
        this.video = video;
        return this;
    }

    public CastDialog fm(boolean fm) {
        this.fm = fm;
        return this;
    }

    public void show(FragmentActivity activity) {
        for (Fragment f : activity.getSupportFragmentManager().getFragments()) if (f instanceof CastDialog) return;
        show(activity.getSupportFragmentManager(), null);
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = DialogDeviceBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        applyGlassTheme();
        binding.scan.setVisibility(fm && !com.fongmi.android.tv.utils.Util.isLeanback() ? View.VISIBLE : View.GONE);
        if (binding.scan.getVisibility() != View.VISIBLE) binding.refresh.setNextFocusLeftId(binding.refresh.getId());
        DLNACastManager.get().init(requireActivity());
        DLNACastManager.get().setDeviceListener(this);
        setRecyclerView();
        getDevice();
    }

    private void applyGlassTheme() {
        if (binding == null) return;
        boolean light = TvProTheme.isLight(requireContext());
        binding.getRoot().setBackgroundResource(light ? R.drawable.shape_player_child_sheet_panel_light : R.drawable.shape_player_child_sheet_panel);
        binding.title.setTextColor(light ? 0xFF121826 : 0xFFF4F6FA);
        binding.emptyHint.setTextColor(light ? 0xB8121826 : 0xB8F4F6FA);
        int bgRes = light ? R.drawable.selector_control_sheet_button_light : R.drawable.selector_control_sheet_button;
        ColorStateList tint = ContextCompat.getColorStateList(requireContext(),
                light ? R.color.selector_tvpro_hud_text_light : R.color.selector_control_sheet_text);
        binding.scan.setBackgroundResource(bgRes);
        binding.refresh.setBackgroundResource(bgRes);
        if (tint != null) {
            ImageViewCompat.setImageTintList(binding.scan, tint);
            ImageViewCompat.setImageTintList(binding.refresh, tint);
        }
    }

    @Override
    protected void initEvent() {
        binding.scan.setOnClickListener(v -> onScan());
        binding.refresh.setOnClickListener(v -> onRefresh());
        binding.refresh.requestFocus();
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
        return Math.min(ResUtil.dp2px(520), Math.round(ResUtil.getScreenWidth(requireContext()) * 0.54f));
    }

    @Override
    protected int getLeanbackSheetBottomInset() {
        return ResUtil.dp2px(44);
    }

    @Override
    protected void setBehavior(BottomSheetDialog dialog) {
        super.setBehavior(dialog);
        configureSheet(dialog, true);
        FrameLayout sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet != null) {
            sheet.post(() -> {
                if (!isViewActive()) return;
                configureSheet(dialog, false);
                ensureFocus();
            });
        }
    }

    private boolean isViewActive() {
        return isAdded() && getView() != null && binding != null;
    }

    private void configureSheet(@Nullable BottomSheetDialog dialog, boolean resetSheetPadding) {
        if (dialog == null || !isViewActive()) return;
        FrameLayout sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet == null) return;
        sheet.setFocusable(false);
        sheet.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        ViewGroup.LayoutParams params = sheet.getLayoutParams();
        if (params != null) {
            boolean changed = false;
            int width = getLeanbackSheetWidth();
            if (width > 0 && params.width != width) {
                params.width = width;
                changed = true;
            }
            if (params.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                changed = true;
            }
            if (params instanceof CoordinatorLayout.LayoutParams lp) {
                int gravity = Gravity.CENTER_HORIZONTAL | Gravity.TOP;
                if (lp.gravity != gravity) {
                    lp.gravity = gravity;
                    changed = true;
                }
            }
            if (changed) sheet.setLayoutParams(params);
        }
        if (resetSheetPadding && (sheet.getPaddingTop() != 0 || sheet.getPaddingBottom() != 0)) {
            sheet.setPadding(sheet.getPaddingLeft(), 0, sheet.getPaddingRight(), 0);
        }
        applyRootMargins();
        BottomSheetBehavior<FrameLayout> behavior = BottomSheetBehavior.from(sheet);
        behavior.setFitToContents(true);
        behavior.setDraggable(false);
        behavior.setSkipCollapsed(true);
        int screenHeight = ResUtil.getScreenHeight(requireContext());
        if (screenHeight > 0) behavior.setPeekHeight(screenHeight);
        if (behavior.getState() != BottomSheetBehavior.STATE_EXPANDED) {
            behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
        } else if (sheet.getHeight() > 0 && sheet.getTop() != behavior.getExpandedOffset()) {
            sheet.requestLayout();
        }
    }

    private void applyRootMargins() {
        if (!isViewActive()) return;
        View root = binding.getRoot();
        if (!(root.getLayoutParams() instanceof ViewGroup.MarginLayoutParams lp)) return;
        int topMargin = ResUtil.dp2px(24);
        int bottomMargin = getLeanbackSheetBottomInset();
        boolean changed = false;
        if (lp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            changed = true;
        }
        if (lp.topMargin != topMargin) {
            lp.topMargin = topMargin;
            changed = true;
        }
        if (lp.bottomMargin != bottomMargin) {
            lp.bottomMargin = bottomMargin;
            changed = true;
        }
        if (changed) root.setLayoutParams(lp);
    }

    private void syncSheetLayout() {
        if (!isViewActive() || !(getDialog() instanceof BottomSheetDialog dialog)) return;
        FrameLayout sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet == null) return;
        sheet.post(() -> {
            if (!isViewActive()) return;
            configureSheet(dialog, false);
            ensureFocus();
        });
    }

    private void ensureFocus() {
        if (!isViewActive()) return;
        View root = binding.getRoot();
        View focused = root.findFocus();
        if (focused != null && focused != root && focused != binding.recycler && focused.isShown()) return;
        if (binding.recycler.getVisibility() == View.VISIBLE && adapter != null && adapter.getItemCount() > 0) {
            RecyclerView.ViewHolder holder = binding.recycler.findViewHolderForAdapterPosition(0);
            if (holder != null && holder.itemView.requestFocus()) return;
        }
        binding.refresh.requestFocus();
    }

    private void setRecyclerView() {
        binding.recycler.setHasFixedSize(false);
        binding.recycler.setAdapter(adapter = new DeviceAdapter(this));
        binding.recycler.addItemDecoration(new SpaceItemDecoration(1, 16));
    }

    private void setRecyclerVisible() {
        if (!isViewActive()) return;
        boolean hasDevices = adapter.getItemCount() > 0;
        binding.recycler.setVisibility(hasDevices ? View.VISIBLE : View.GONE);
        binding.emptyHint.setVisibility(hasDevices ? View.GONE : View.VISIBLE);
        syncSheetLayout();
    }

    private void getDevice() {
        adapter.setItems(Device.getAll(), () -> {
            if (!isViewActive()) return;
            adapter.sort(DLNACastManager.get().getRegistered(), this::setRecyclerVisible);
            if (adapter.getItemCount() == 0) onRefresh();
            else DLNACastManager.get().search();
        });
    }

    private void onScan() {
        launcher.launch(new Intent(requireActivity(), ScanActivity.class));
    }

    private void onRefresh() {
        adapter.clear(() -> {
            if (!isViewActive()) return;
            Device.delete();
            if (fm) scanTask.start();
            DLNACastManager.get().search();
            adapter.sort(DLNACastManager.get().getRegistered(), this::setRecyclerVisible);
        });
    }

    private void onCasted() {
        ((CastDialog.Listener) requireActivity()).onCasted();
        dismiss();
    }

    @Override
    public void onDeviceAdded(Device device) {
        if (!isViewActive()) return;
        binding.recycler.setVisibility(View.VISIBLE);
        binding.emptyHint.setVisibility(View.GONE);
        adapter.sort(device, this::syncSheetLayout);
    }

    @Override
    public void onDeviceRemoved(Device device) {
        if (!isViewActive()) return;
        adapter.remove(device, this::setRecyclerVisible);
    }

    @Override
    public void onFind(Device device) {
        if (!isViewActive()) return;
        binding.recycler.setVisibility(View.VISIBLE);
        binding.emptyHint.setVisibility(View.GONE);
        adapter.sort(device, this::syncSheetLayout);
    }

    @Override
    public void onFailure(@NonNull Call call, @NonNull IOException e) {
        App.post(() -> Notify.show(e.getMessage()));
    }

    @Override
    public void onResponse(@NonNull Call call, @NonNull Response response) throws IOException {
        try (Response res = response) {
            if (res.body().string().equals("OK")) App.post(this::onCasted);
            else App.post(() -> Notify.show(R.string.device_offline));
        }
    }

    @Override
    public void onItemClick(Device item) {
        if (item.isDLNA()) {
            if (video == null || TextUtils.isEmpty(video.url())) {
                Notify.show(R.string.cast_not_ready);
                return;
            }
            new DLNACast(video, this::onCasted).cast(item);
        } else {
            if (!historyReady) {
                Notify.show(R.string.cast_not_ready);
                return;
            }
            OkHttp.newCall(client, item.getIp().concat("/action?do=cast"), body.build()).enqueue(this);
        }
    }

    @Override
    public boolean onLongClick(Device item) {
        return false;
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        DLNACastManager.get().setDeviceListener(null);
        DLNACastManager.get().release(requireActivity());
        scanTask.stop();
    }

    private final ActivityResultLauncher<Intent> launcher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
        if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) scanTask.start(result.getData().getStringExtra("address"));
    });

    public interface Listener {

        void onCasted();
    }
}
