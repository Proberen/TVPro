package com.fongmi.android.tv.ui.activity;

import android.app.Activity;
import android.app.SearchManager;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;

import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.databinding.ActivityPushBinding;
import com.fongmi.android.tv.guanying.GuanyingActivity;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.utils.QRCode;
import com.fongmi.android.tv.utils.Util;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

public class PushActivity extends BaseActivity {

    private static final long PAIRING_DURATION = TimeUnit.MINUTES.toMillis(5);
    private ActivityPushBinding mBinding;
    private LanPushSession session;
    private int epoch;
    private final Runnable expire = () -> {
        closeSession();
        mBinding.info.setText("二维码已过期，请重新打开此页");
    };

    public static void start(Activity activity) {
        start(activity, 2);
    }

    public static void start(Activity activity, int tab) {
        activity.startActivity(new Intent(activity, PushActivity.class).putExtra("tab", tab));
    }

    @Override
    protected ViewBinding getBinding() {
        return mBinding = ActivityPushBinding.inflate(getLayoutInflater());
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        mBinding.clip.requestFocus();
    }

    @Override
    protected void initEvent() {
        mBinding.clip.setOnClickListener(view -> {
            CharSequence text = Util.getClipText();
            if (!TextUtils.isEmpty(text)) submit(text.toString());
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        try {
            int current = ++epoch;
            session = LanPushSession.open(isSearch(), value -> App.post(() -> {
                if (session != null && current == epoch) submit(value);
            }));
            mBinding.code.setImageBitmap(QRCode.getBitmap(session.address(), 250, 2));
            mBinding.code.setVisibility(View.VISIBLE);
            mBinding.info.setText("用同一局域网的手机扫码发送" + (isSearch() ? "搜索词" : "播放链接") + " · 5 分钟内有效");
            App.post(expire, PAIRING_DURATION);
        } catch (IOException e) {
            mBinding.info.setText("当前没有可接收的局域网地址。可以使用剪贴板输入。");
        }
    }

    @Override
    protected void onPause() {
        closeSession();
        super.onPause();
    }

    private boolean isSearch() {
        return getIntent().getIntExtra("tab", 2) == 1;
    }

    private void submit(String value) {
        if (isSearch()) {
            Intent search = new Intent(this, GuanyingActivity.class).setAction(Intent.ACTION_SEARCH)
                    .putExtra(SearchManager.QUERY, value).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(search);
            finish();
        } else {
            GuanyingActivity.playShared(this, value);
        }
    }

    private void closeSession() {
        App.removeCallbacks(expire);
        if (session != null) session.stop();
        session = null;
        mBinding.code.setImageDrawable(null);
        mBinding.code.setVisibility(View.GONE);
    }
}
