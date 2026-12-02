package com.fongmi.android.tv.ui.activity;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.view.ViewGroup;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.appcompat.app.AppCompatDialog;

import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.utils.Notify;

import java.util.Objects;

final class ToolPage extends AppCompatDialog {

    interface FilePicker {
        boolean open(ValueCallback<Uri[]> callback, WebChromeClient.FileChooserParams params);
    }

    static boolean isLocalTool(Uri uri) {
        return isSameOrigin(Uri.parse(Server.get().getAddress(true)), uri)
                && ("/manage.html".equals(uri.getPath()) || "/m".equals(uri.getPath())
                || "/debug/logs".equals(uri.getPath()));
    }

    private static boolean isSameOrigin(Uri origin, Uri uri) {
        return uri != null && Objects.equals(origin.getScheme(), uri.getScheme())
                && Objects.equals(origin.getHost(), uri.getHost()) && origin.getPort() == uri.getPort();
    }

    ToolPage(Activity activity, Uri page, FilePicker picker) {
        super(activity);
        boolean local = isLocalTool(page);
        WebView web = new WebView(activity);
        web.setBackgroundColor(0xff08090b);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        web.getSettings().setJavaScriptEnabled(local);
        web.getSettings().setDomStorageEnabled(local);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !isSameOrigin(page, request.getUrl());
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri target = request.getUrl();
                if (isSameOrigin(page, target) || !local && "https".equals(target.getScheme())) return null;
                return new WebResourceResponse("text/plain", "UTF-8", null);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (!local || !isLocalTool(Uri.parse(url))) return;
                view.evaluateJavascript("""
                        (() => {
                          const style = document.createElement('style');
                          style.textContent = 'body{color-scheme:dark;background:#08090b!important;color:#f6f2e9}'
                            + 'body.manage-page{--md-primary:#f6f2e9;--md-on-primary:#08090b;--md-surface:#08090b;'
                            + '--md-surface-container:#141519;--md-surface-container-high:#202126;--md-on-surface:#f6f2e9;--md-on-surface-variant:#cac5ba}'
                            + ':focus-visible{outline:2px solid #f6f2e9!important;outline-offset:2px}';
                          document.head.append(style);
                          const logo = document.querySelector('.manage-kicker');
                          if (logo) logo.textContent = 'TVPro';
                        })();
                        """, null);
            }
        });
        if (local) {
            web.setWebChromeClient(new WebChromeClient() {
                @Override
                public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                    return picker.open(callback, params);
                }
            });
            web.setDownloadListener((url, userAgent, contentDisposition, type, length) -> {
                Uri uri = Uri.parse(url);
                if (!isSameOrigin(page, uri)) return;
                try {
                    String name = URLUtil.guessFileName(url, contentDisposition, type);
                    DownloadManager.Request request = new DownloadManager.Request(uri)
                            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    DownloadManager manager = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
                    manager.enqueue(request);
                } catch (RuntimeException error) {
                    Notify.show("无法保存下载");
                }
            });
        }
        setContentView(web);
        setOnShowListener(dialog -> {
            if (getWindow() != null) getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            web.requestFocus();
        });
        setOnDismissListener(dialog -> {
            web.stopLoading();
            if (web.getParent() instanceof ViewGroup parent) parent.removeView(web);
            web.destroy();
        });
        web.loadUrl(page.toString());
    }
}
