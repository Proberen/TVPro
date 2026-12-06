package com.fongmi.android.tv.ui.adapter;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Track;
import com.fongmi.android.tv.databinding.AdapterTrackBinding;
import com.fongmi.android.tv.setting.TvProTheme;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Util;

import java.util.ArrayList;
import java.util.List;

public class TrackAdapter extends RecyclerView.Adapter<TrackAdapter.ViewHolder> {

    private final OnClickListener listener;
    private final List<Track> mItems;

    public TrackAdapter(OnClickListener listener) {
        this.listener = listener;
        this.mItems = new ArrayList<>();
    }

    public interface OnClickListener {

        void onItemClick(Track item);
    }

    public TrackAdapter addAll(List<Track> items) {
        mItems.addAll(items);
        notifyDataSetChanged();
        return this;
    }

    public void replaceAll(List<Track> items) {
        mItems.clear();
        mItems.addAll(items);
        notifyDataSetChanged();
    }

    public int getSelected() {
        for (int i = 0; i < mItems.size(); i++) if (mItems.get(i).isSelected()) return i;
        return 0;
    }

    @Override
    public int getItemCount() {
        return mItems.size();
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new ViewHolder(AdapterTrackBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        Track item = mItems.get(position);
        holder.binding.text.setText(item.getName());
        holder.binding.text.setSelected(item.isSelected());
        if (Util.isLeanback()) {
            boolean light = TvProTheme.isLight(holder.itemView.getContext());
            holder.binding.text.setBackgroundResource(light ? R.drawable.selector_control_sheet_button_light : R.drawable.selector_player_child_sheet_button);
            holder.binding.text.setTextColor(ContextCompat.getColorStateList(holder.itemView.getContext(),
                    light ? R.color.selector_tvpro_hud_text_light : R.color.selector_control_sheet_text));
            holder.binding.text.setCompoundDrawablesRelativeWithIntrinsicBounds(new TrackBadgeDrawable(item.isSelected(), light), null, null, null);
            holder.binding.text.setCompoundDrawablePadding(ResUtil.dp2px(12));
        }
    }

    public class ViewHolder extends RecyclerView.ViewHolder implements View.OnClickListener {

        private final AdapterTrackBinding binding;

        public ViewHolder(@NonNull AdapterTrackBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
            itemView.setOnClickListener(this);
        }

        @Override
        public void onClick(View view) {
            listener.onItemClick(mItems.get(getLayoutPosition()).toggle());
        }
    }

    private static final class TrackBadgeDrawable extends Drawable {

        private final boolean selected;
        private final boolean light;
        private final int size;
        private final Paint paint;
        private final Path checkPath;
        private final RectF boxRect;

        TrackBadgeDrawable(boolean selected, boolean light) {
            this.selected = selected;
            this.light = light;
            this.size = ResUtil.dp2px(18);
            this.paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            this.checkPath = new Path();
            this.boxRect = new RectF();
        }

        @Override
        public int getIntrinsicWidth() {
            return size;
        }

        @Override
        public int getIntrinsicHeight() {
            return size;
        }

        @Override
        public boolean isStateful() {
            return true;
        }

        @Override
        protected boolean onStateChange(@NonNull int[] state) {
            invalidateSelf();
            return true;
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect bounds = getBounds();
            float w = bounds.width() > 0 ? bounds.width() : size;
            float h = bounds.height() > 0 ? bounds.height() : size;
            float cx = bounds.left + w * 0.5f;
            float cy = bounds.top + h * 0.5f;
            boolean focused = isFocusedOrPressed();
            if (selected) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(light ? (focused ? 0xFFFFFFFF : 0xFF121826) : (focused ? 0xFF0B0E14 : 0xF5FFFFFF));
                canvas.drawCircle(cx, cy, Math.min(w, h) * 0.46f, paint);

                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(1.5f, w * 0.11f));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setColor(light ? (focused ? 0xFF121826 : 0xFFFFFFFF) : (focused ? 0xFFFFFFFF : 0xFF0B0E14));
                checkPath.reset();
                checkPath.moveTo(cx - w * 0.20f, cy + h * 0.01f);
                checkPath.lineTo(cx - w * 0.05f, cy + h * 0.16f);
                checkPath.lineTo(cx + w * 0.22f, cy - h * 0.14f);
                canvas.drawPath(checkPath, paint);
            } else {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(1.2f, w * 0.08f));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setColor(light ? (focused ? 0xCCFFFFFF : 0x80121826) : (focused ? 0x990B0E14 : 0x8CFFFFFF));
                float padX = w * 0.12f;
                float padY = h * 0.20f;
                boxRect.set(bounds.left + padX, bounds.top + padY, bounds.right - padX, bounds.bottom - padY);
                canvas.drawRoundRect(boxRect, w * 0.16f, w * 0.16f, paint);
                canvas.drawLine(cx - w * 0.20f, cy + h * 0.08f, cx + w * 0.02f, cy + h * 0.08f, paint);
                canvas.drawLine(cx - w * 0.20f, cy - h * 0.07f, cx + w * 0.20f, cy - h * 0.07f, paint);
            }
        }

        private boolean isFocusedOrPressed() {
            for (int attr : getState()) {
                if (attr == android.R.attr.state_focused || attr == android.R.attr.state_pressed) return true;
            }
            return false;
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
