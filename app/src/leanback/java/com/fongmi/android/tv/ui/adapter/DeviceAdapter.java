package com.fongmi.android.tv.ui.adapter;

import android.content.res.ColorStateList;
import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.core.widget.ImageViewCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Device;
import com.fongmi.android.tv.databinding.AdapterDeviceBinding;
import com.fongmi.android.tv.setting.TvProTheme;

import java.util.ArrayList;
import java.util.List;

public class DeviceAdapter extends BaseDiffAdapter<Device, DeviceAdapter.ViewHolder> {

    private final OnClickListener listener;

    public DeviceAdapter(OnClickListener listener) {
        this.listener = listener;
    }

    public interface OnClickListener {

        void onItemClick(Device item);

        boolean onLongClick(Device item);
    }

    public List<String> getIps() {
        List<String> ips = new ArrayList<>();
        for (Device item : getItems()) if (item.isApp()) ips.add(item.getIp());
        return ips;
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new ViewHolder(AdapterDeviceBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        Device item = getItem(position);
        boolean light = TvProTheme.isLight(holder.itemView.getContext());
        holder.binding.getRoot().setBackgroundResource(light ? R.drawable.selector_control_sheet_button_light : R.drawable.selector_player_child_sheet_button);
        ColorStateList textColors = ContextCompat.getColorStateList(holder.itemView.getContext(),
                light ? R.color.selector_tvpro_hud_text_light : R.color.selector_control_sheet_text);
        if (textColors != null) {
            holder.binding.name.setTextColor(textColors);
            holder.binding.host.setTextColor(textColors);
            ImageViewCompat.setImageTintList(holder.binding.type, textColors);
        }
        holder.binding.name.setText(item.getName());
        holder.binding.host.setText(item.getHost());
        holder.binding.type.setImageResource(getIcon(item));
        holder.binding.getRoot().setOnClickListener(v -> listener.onItemClick(item));
        holder.binding.getRoot().setOnLongClickListener(v -> listener.onLongClick(item));
    }

    private int getIcon(Device item) {
        return item.isMobile() ? R.drawable.ic_cast_mobile : R.drawable.ic_cast_tv;
    }

    public class ViewHolder extends RecyclerView.ViewHolder {

        private final AdapterDeviceBinding binding;

        ViewHolder(@NonNull AdapterDeviceBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
