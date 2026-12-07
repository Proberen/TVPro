package com.fongmi.android.tv.guanying;

import android.annotation.SuppressLint;
import android.app.Dialog;
import android.app.SearchManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.database.Cursor;
import android.provider.OpenableColumns;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.FragmentActivity;
import androidx.fragment.app.DialogFragment;
import androidx.webkit.WebViewAssetLoader;

import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.api.config.TvProLiveSources;
import com.fongmi.android.tv.BuildConfig;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.api.config.WallConfig;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.Live;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.event.CastEvent;
import com.fongmi.android.tv.event.ConfigEvent;
import com.fongmi.android.tv.event.RefreshEvent;
import com.fongmi.android.tv.event.ServerEvent;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.impl.SiteListener;
import com.fongmi.android.tv.nas.NasCacheManager;
import com.fongmi.android.tv.nas.NasCacheStore;
import com.fongmi.android.tv.nas.UgreenNasClient;
import com.fongmi.android.tv.nas.UgreenNasStore;
import com.fongmi.android.tv.nas.UgreenNasWriter;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.service.DLNARendererService;
import com.fongmi.android.tv.service.PlaybackService;
import com.fongmi.android.tv.ui.activity.FileActivity;
import com.fongmi.android.tv.ui.activity.KeepActivity;
import com.fongmi.android.tv.ui.activity.LiveActivity;
import com.fongmi.android.tv.ui.activity.PushActivity;
import com.fongmi.android.tv.ui.activity.SettingActivity;
import com.fongmi.android.tv.ui.activity.VideoActivity;
import com.fongmi.android.tv.ui.activity.VodActivity;
import com.fongmi.android.tv.ui.dialog.SiteDialog;
import com.fongmi.android.tv.utils.FileChooser;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.PermissionUtil;
import com.fongmi.android.tv.utils.Task;
import com.fongmi.android.tv.utils.Util;
import com.fongmi.android.tv.utils.Sniffer;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeoutException;
import com.fongmi.android.tv.player.PlaybackTrace;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Local TV interface. FongMi owns the source plug-ins and native video surface. */
public final class GuanyingActivity extends FragmentActivity implements SiteListener {
    private static final String HOME = "https://appassets.androidplatform.net/assets/guanying/index.html";
    private static final String UPDATE_PAGE = "https://appassets.androidplatform.net/assets/guanying/updates.html";
    private static final Set<String> UPDATE_OPS = Set.of("updateCheck", "updateStatus", "updateDownload", "updateCancel", "updateInstall", "updatePermission");
    private static final ExecutorService RELEASE_WORK = Executors.newFixedThreadPool(2);
    private static final String RETURN_ITEM = "guanying.returnItem";
    private static final String RETURN_SOURCE = "guanying.returnSource";
    private static final String CHANGE_LINE = "guanying.changeLine";
    private static final Set<String> MEDIA_SCHEMES = Set.of("content", "file", "smb", "rtmp", "rtsp", "http", "https",
            "ed2k", "magnet", "thunder", "jianpian");
    private final ExecutorService workers = Executors.newFixedThreadPool(8);
    private final ExecutorService fastOps = Executors.newFixedThreadPool(2);
    private final ExecutorService nasWorkers = Executors.newFixedThreadPool(3);
    private static final Set<String> FAST_OPS = Set.of(
            "detailPoll", "detailStop", "detailExpand", "linePoll", "lineStop",
            "themeGet", "themeSet", "sources", "cacheInfo",
            "nasList", "nasCacheList", "nasCacheLookup"
    );
    private static final Set<String> INDEPENDENT = Set.of(
            "heroResume", "suggest", "themeGet", "themeSet", "cacheInfo", "cacheClear",
            "liveSourcesGet", "liveSourceSelect", "liveSourceAdd", "liveSourceRemove",
            "nasList", "nasDelete", "nasCacheList", "nasCacheAction", "nasCacheLookup"
    );
    private static final Set<String> NAS_ASYNC_OPS = Set.of(
            "nasScan", "nasTest", "nasTestWrite", "nasSave", "nasBrowse", "nasPlay",
            "nasCacheEnqueue", "nasCachePlay"
    );
    private final ExecutorService localReads = new ThreadPoolExecutor(2, 3, 30, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>());
    private final ExecutorService remoteSuggestions = new ThreadPoolExecutor(0, 3, 15, TimeUnit.SECONDS, new SynchronousQueue<>());
    private final ReentrantReadWriteLock sourceLock = new ReentrantReadWriteLock();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean cachedMotionEnabled = true;
    private final Runnable deferredBootConfig = () -> {
        if (isFinishing() || isDestroyed()) return;
        Task.execute(() -> {
            LiveConfig.get().init().load();
            WallConfig.get().init();
            GuanyingCatalog c = this.catalog;
            if (c != null) c.prefetchEnabledManifests();
        });
    };
    private final Runnable deferredRendererStart = () -> {
        if (!this.visible || isFinishing() || isDestroyed()) return;
        try {
            startRenderer();
        } catch (RuntimeException ignored) {
            // The cast screen can retry when the renderer becomes available.
        }
    };
    private final AtomicReference<String> wantedPresentation = new AtomicReference<>();
    record Presentation(String id, JSONObject item, String seekKey, long seekPosition) {}
    private final ThreadLocal<Presentation> presentation = new ThreadLocal<>();
    private final ThreadLocal<Boolean> fastPlayback = new ThreadLocal<>();
    private final ExecutorService playback = Executors.newSingleThreadExecutor();
    // A non-cooperative external plugin may keep this one worker busy. It never owns the fast lane.
    private final ExecutorService slowPlayback = new ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS, new SynchronousQueue<>());
    private final ReentrantReadWriteLock settingsLock = new ReentrantReadWriteLock();
    private Future<?> playingTask;
    private String playingId;
    private volatile String launchedId;
    private String resumeCancelledPlay;

    static final class NeedsCatalogLock extends Exception {}
    Presentation requestPresentation() { return presentation.get(); }
    boolean fastPlayback() { return Boolean.TRUE.equals(fastPlayback.get()); }
    void requireCatalogLock() throws NeedsCatalogLock { if (fastPlayback()) throw new NeedsCatalogLock(); }

    private synchronized void cancelPlayback(String id) {
        if (playingTask == null || id != null && !id.equals(playingId)) return;
        if (!playingId.equals(launchedId)) playingTask.cancel(true);
        playingTask = null;
    }

    private synchronized void queuePlayback(String id, String op, JSONObject args) {
        cancelPlayback(null);
        playingId = id;
        launchedId = null;
        playingTask = playback.submit(() -> dispatch(id, op, args));
    }

    private String physicalSource; // Scoped to synchronous main-thread player launch.
    private String pendingPlayerReturn;
    private final ActivityResultLauncher<Intent> player = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
        Intent data = result.getData();
        String change = result.getResultCode() == RESULT_OK && data != null ? data.getStringExtra(CHANGE_LINE) : null;
        pendingPlayerReturn = change == null ? "" : change;
        deliverPlayerReturn();
    });
    private final ActivityResultLauncher<Intent> files = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
        Intent data = result.getData();
        if (result.getResultCode() == RESULT_OK && data != null) openMedia(data.getData(), data.getType());
    });
    private GuanyingCatalog catalog;
    private GuanyingLibrary library;
    private GuanyingTheme theme;
    private WebView web;
    private Intent pendingIntent;
    private String pendingSearch;
    private boolean nativeSourceChanged;
    private boolean bootLive;
    private boolean rendererStarted;
    private boolean pageReady;
    private volatile boolean visible;
    private volatile boolean openingNativePlayback;

    boolean foreground() { return visible && !isFinishing() && !isDestroyed(); }

    boolean canChangeRuntime() {
        Presentation request = presentation.get();
        return foreground() && !openingNativePlayback && (request == null || request.id().equals(wantedPresentation.get()));
    }

    void refreshCatalog(Callable<Void> read) throws Exception {
        Lock lock = sourceLock.readLock();
        if (!lock.tryLock()) return;
        try {
            if (canChangeRuntime()) read.call();
        } finally {
            lock.unlock();
        }
    }

    void openPlaybackScreen(Runnable launch) {
        Presentation pending = presentation.get();
        requirePresentation(pending);
        if (pending != null) launchedId = pending.id();
        openingNativePlayback = true;
        try { launch.run(); }
        catch (RuntimeException error) { openingNativePlayback = false; throw error; }
    }

    private void requirePresentation(Presentation pending) {
        if (pending != null && !pending.id().equals(wantedPresentation.get()))
            throw new IllegalStateException("已离开原页面");
    }

    public void startCatalogPlayer(Intent intent, int cid) {
        Presentation current = presentation.get();
        if (current == null || current.item() == null) { startActivity(intent); return; }
        requirePresentation(current);
        intent.putExtra(RETURN_ITEM, current.item().toString());
        intent.putExtra(RETURN_SOURCE, physicalSource);
        GuanyingSwitchLines.bind(this, intent, cid, physicalSource, current.item());

        PlaybackService.catalogLaunchingPlayer(this);
        player.launch(intent);
    }

    public static Intent sourceChangeResult(Intent playback, String site, String id, String flag,
                                            String episode, String urlHash, boolean single) {
        return sourceChangeResult(playback, site, id, flag, episode, urlHash, single, -1);
    }

    public static Intent sourceChangeResult(Intent playback, String site, String id, String flag,
                                            String episode, String urlHash, boolean single, long positionMs) {
        String origin = playback.getStringExtra(RETURN_ITEM);
        if (origin == null) return null;
        try {
            JSONObject item = new JSONObject(origin);
            WorkMatcher.Work work = WorkMatcher.work(item.optString("title"), item.optString("group"), item.optString("meta"));
            String key = episode.isEmpty() ? "" : EpisodeAligner.key(episode, work.season(), single && work.kind().equals("movie"));
            JSONObject result = new JSONObject().put("item", item).put("source", playback.getStringExtra(RETURN_SOURCE))
                    .put("site", site).put("vodId", id).put("flag", flag).put("episodeName", episode)
                    .put("episodeKey", key).put("episodeHash", urlHash).put("positionMs", positionMs);
            return new Intent().putExtra(CHANGE_LINE, result.toString());
        } catch (JSONException ignored) { return null; }
    }

    public static Intent sourceChangeResult(Intent playback, String site, String id, String flag,
                                            String episode, String hash, List<Episode> episodes, long positionMs) {
        Intent result = sourceChangeResult(playback, site, id, flag, episode, hash, episodes.size() == 1, positionMs);
        if (result == null || episodes.isEmpty()) return result;
        try {
            JSONObject change = new JSONObject(result.getStringExtra(CHANGE_LINE));
            String key = GuanyingSwitchLines.exactEpisode(change.getJSONObject("item"), episode, hash, episodes);
            return result.putExtra(CHANGE_LINE, change.put("episodeKey", key).put("exactEpisode", true).toString());
        } catch (JSONException invalid) { return null; }
    }

    private void deliverPlayerReturn() {
        if (!canPresent() || !pageReady || web == null || pendingPlayerReturn == null) return;
        String payload = pendingPlayerReturn.isEmpty() ? "null" : scriptJson(pendingPlayerReturn);
        pendingPlayerReturn = null;
        web.evaluateJavascript("window.GuanyingPlayerReturned && window.GuanyingPlayerReturned(" + payload + ")", null);
    }

    public static Intent searchIntent(Context context, String query) {
        return new Intent(context, GuanyingActivity.class).setAction(Intent.ACTION_SEARCH)
                .putExtra(SearchManager.QUERY, query).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    @Override
    @SuppressLint("SetJavaScriptEnabled")
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent intent = getIntent();
        if (state == null && !isTaskRoot() && Intent.ACTION_MAIN.equals(intent.getAction())
                && (intent.hasCategory(Intent.CATEGORY_LEANBACK_LAUNCHER) || intent.hasCategory(Intent.CATEGORY_LAUNCHER))) {
            // Keep the existing task visible, including a player paused by the Home key.
            finish();
            return;
        }
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        theme = new GuanyingTheme(this);
        cachedMotionEnabled = systemMotionEnabled(this);
        getWindow().setBackgroundDrawable(new ColorDrawable(theme.background()));
        catalog = new GuanyingCatalog(this);
        library = new GuanyingLibrary(this, catalog);
        GuanyingSwitchLines.attach(this, catalog, library);
        // Overlap cold-start catalog warm-up & NAS resolver setup with WebView initialization!
        Task.execute(this::attachNasCacheResolver);
        workers.execute(() -> {
            try { catalog.home(); } catch (Throwable ignored) { }
        });
        localReads.execute(() -> {
            try { catalog.sources(); } catch (Throwable ignored) { }
            try { library.heroResume(); } catch (Throwable ignored) { }
        });
        library.setOnShelfChanged(() -> refreshIfVisible(false));
        pendingIntent = state == null ? getIntent() : null;
        pendingSearch = state == null ? null : state.getString("externalSearch");
        pendingPlayerReturn = state == null ? null : state.getString("playerReturn");
        EventBus.getDefault().register(this);
        web = new WebView(this);
        web.setBackgroundColor(theme.background());
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true);
        }
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setSupportMultipleWindows(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            settings.setOffscreenPreRaster(true);
        }
        // Some source posters use HTTP. All executable content comes from the APK.
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        WebViewAssetLoader assets = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this)).build();
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (WebViewAssetLoader.DEFAULT_DOMAIN.equals(uri.getHost())) {
                    String path = uri.getPath();
                    if ("https".equals(uri.getScheme()) && !request.isForMainFrame() && path != null
                            && path.startsWith(GuanyingArtwork.PREFIX)) return catalog.artwork.load(GuanyingActivity.this, path);
                    WebResourceResponse asset = assets.shouldInterceptRequest(uri);
                    if (asset != null) return asset;
                    return new WebResourceResponse("text/plain", "UTF-8", null);
                }
                if (request.isForMainFrame()) return new WebResourceResponse("text/plain", "UTF-8", null);
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = HOME.equals(url);
                deliverSearch();
                deliverNativeSourceChange();
                deliverPlayerReturn();
            }
        });
        web.addJavascriptInterface(new Bridge(), "TV");
        web.setFocusableInTouchMode(true);
        setContentView(web);
        web.requestFocus();
        web.loadUrl(HOME);
        main.postDelayed(deferredBootConfig, 1500);
    }

    private final class Bridge {
        @JavascriptInterface
        public boolean motionEnabled() { return cachedMotionEnabled; }

        @JavascriptInterface
        public void cancelPresentation(String id) {
            wantedPresentation.updateAndGet(current -> id.equals(current) ? null : current);
            cancelPlayback(id);
        }

        @JavascriptInterface
        public String themeSync() {
            try { return theme.get().toString(); }
            catch (JSONException ignored) { return "{\"mode\":\"dark\",\"accent\":\"warm-ivory\",\"overrides\":{}}"; }
        }

        @JavascriptInterface
        public void request(String message) {
            if (workers.isShutdown() || message == null || message.length() > 65536) return;
            try {
                JSONObject call = new JSONObject(message);
                String id = call.getString("id");
                String op = call.getString("op");
                JSONObject args = call.has("args") && !call.isNull("args") ? call.getJSONObject("args") : new JSONObject();
                if (UPDATE_OPS.contains(op)) {
                    requestRelease(GuanyingActivity.this, web, id, op, args, () -> canChangeRuntime() && hasWindowFocus());
                    return;
                }
                if (presents(op, args)) {
                    wantedPresentation.set(id);
                    if (plays(op, args)) {
                        PlaybackTrace.perf(id, "play-feedback");
                        queuePlayback(id, op, args);
                        return;
                    }
                    cancelPlayback(null);
                }
                Runnable task = () -> dispatch(id, op, args);
                if (opensRelease(op, args)) {
                    runOnUiThread(task);
                    return;
                }
                if ("suggest".equals(op) && !args.optBoolean("localOnly")) {
                    try {
                        remoteSuggestions.execute(task);
                        return;
                    } catch (RejectedExecutionException busy) {
                        args.put("localOnly", true);
                    }
                }
                if (FAST_OPS.contains(op)) {
                    fastOps.execute(task);
                } else if (NAS_ASYNC_OPS.contains(op)) {
                    nasWorkers.execute(task);
                } else if (INDEPENDENT.contains(op)) {
                    localReads.execute(task);
                } else {
                    workers.execute(task);
                }
            } catch (JSONException | RejectedExecutionException ignored) {
                // A malformed message has no reliable callback id.
            }
        }
    }

    private static boolean plays(String op, JSONObject args) {
        return op.equals("play") || op.equals("resumeHero") || op.equals("detailPlay") && args.has("episodeKey");
    }

    private static boolean presents(String op, JSONObject args) {
        return plays(op, args) || op.equals("openFeature") || op.equals("wexSetup");
    }

    private static boolean opensRelease(String op, JSONObject args) {
        return "openFeature".equals(op) && "updates".equals(args.optString("feature"));
    }

    private void dispatch(String id, String op, JSONObject args) {
        JSONObject reply = new JSONObject();
        try {
            reply.put("id", id);
            if (opensRelease(op, args)) {
                if (!canChangeRuntime() || !id.equals(wantedPresentation.get())) throw new IllegalStateException("已离开原页面");
                showReleasePanel(this, args.optBoolean("force"));
            } else if (plays(op, args)) {
                Presentation request = new Presentation(id, args.optJSONObject("returnItem"), args.optString("seekKey"), args.optLong("seekPositionMs", -1));
                try {
                    reply.put("data", preparePlay(request, op, args, true));
                } catch (NeedsCatalogLock slow) {
                    Future<JSONObject> pending;
                    try { pending = slowPlayback.submit(() -> preparePlay(request, op, args, false)); }
                    catch (RejectedExecutionException busy) { throw new IllegalStateException("原站仍在处理上次请求，可选择直连线路"); }
                    try { reply.put("data", pending.get(30, TimeUnit.SECONDS)); }
                    catch (ExecutionException failure) {
                        if (failure.getCause() instanceof Exception e) throw e;
                        throw failure;
                    } catch (TimeoutException timeout) {
                        wantedPresentation.compareAndSet(id, null);
                        throw new IllegalStateException("原站准备超时，请选择其他线路");
                    } finally { pending.cancel(true); }
                }
            } else if (INDEPENDENT.contains(op) || NAS_ASYNC_OPS.contains(op) || "detailPoll".equals(op) || "detailStop".equals(op) || "detailExpand".equals(op)) {
                reply.put("data", perform(id, op, args));
            } else {
                boolean write = Set.of("select", "add", "playbackSources", "detailPlay", "wexSetup", "openFeature").contains(op);
                Lock lock = write ? sourceLock.writeLock() : sourceLock.readLock();
                lock.lockInterruptibly();
                try {
                    if (write) settingsLock.writeLock().lockInterruptibly();
                    try {
                        if (presents(op, args)) {
                            presentation.set(new Presentation(id, args.optJSONObject("returnItem"), "", -1));
                            requirePresentation(presentation.get());
                        }
                        reply.put("data", perform(id, op, args));
                    } finally {
                        presentation.remove();
                        if (write) settingsLock.writeLock().unlock();
                    }
                } finally { lock.unlock(); }
            }
            reply.put("ok", true);
        } catch (Exception | LinkageError error) {
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                reply.put("ok", false);
                String reason = error.getMessage();
                reply.put("error", reason == null || reason.trim().isEmpty() ? "片源暂时没有响应，请重试" : reason);
            } catch (JSONException ignored) { return; }
        }
        sendReply(this, web, reply);
    }

    private JSONObject preparePlay(Presentation request, String op, JSONObject args, boolean fast) throws Exception {
        Lock directory = sourceLock.writeLock();
        if (!fast) directory.lockInterruptibly();
        try {
            Lock settings = settingsLock.readLock();
            if (!settings.tryLock(2, TimeUnit.SECONDS)) throw new IllegalStateException("片源设置正在更新，请稍后重试");
            try {
                requirePresentation(request);
                presentation.set(request);
                fastPlayback.set(fast);
                return perform(request.id(), op, args);
            } finally {
                fastPlayback.remove();
                presentation.remove();
                settings.unlock();
            }
        } finally {
            if (!fast) directory.unlock();
        }
    }

    // The exact worker identity crosses the main-thread hop even when a cancelled plugin returns late.
    void withPresentation(Presentation request, Runnable action) {
        requirePresentation(request);
        presentation.set(request);
        try { action.run(); }
        finally { presentation.remove(); }
    }

    void withPlaybackPresentation(Presentation request, String physical, Runnable action) {
        physicalSource = physical;
        try { withPresentation(request, action); }
        finally { physicalSource = null; }
    }

    void linesChanged(String id) {
        if (visible && pageReady && web != null)
            web.evaluateJavascript("window.GuanyingLinesChanged && window.GuanyingLinesChanged(" + JSONObject.quote(id) + ")", null);
    }

    private static String scriptJson(String value) { return value.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029"); }

    private static void sendReply(FragmentActivity owner, WebView page, JSONObject reply) {
        String quoted = scriptJson(JSONObject.quote(reply.toString()));
        owner.runOnUiThread(() -> {
            if (!owner.isDestroyed() && !owner.isFinishing() && page != null && page.isAttachedToWindow())
                page.evaluateJavascript("window.GuanyingReply && window.GuanyingReply(JSON.parse(" + quoted + "))", null);
        });
    }

    private JSONObject perform(String requestId, String op, JSONObject args) throws Exception {
        String expected = args.optString("source");
        if (!expected.isEmpty() && !expected.equals(catalog.active())) {
            throw new IllegalStateException("片源已切换，请重新选择影片");
        }
        return switch (op) {
            case "sources" -> catalog.sources();
            case "playbackSources" -> catalog.playbackSources(args.getJSONArray("enabled"));
            case "openFeature" -> openFeature(args.getString("feature"));
            case "select" -> catalog.select(args.getString("id"), Long.parseLong(requestId));
            case "add" -> catalog.add(args.optString("name"), args.getString("url"), Long.parseLong(requestId));
            case "home" -> catalog.home();
            case "heroResume" -> library.heroResume();
            case "resumeHero" -> library.resumeHero(args.getString("resumeKey"));
            case "suggest" -> GuanyingSuggestions.read(catalog, args, args.optBoolean("localOnly"));
            case "themeGet" -> theme.get();
            case "themeSet" -> {
                JSONObject saved = theme.set(args);
                runOnUiThread(() -> {
                    if (web == null) return;
                    int color = theme.background();
                    getWindow().setBackgroundDrawable(new ColorDrawable(color));
                    web.setBackgroundColor(color);
                });
                yield saved;
            }
            case "cacheInfo" -> new JSONObject().put("bytes", catalog.cache.bytes());
            case "cacheClear" -> new JSONObject().put("bytes", catalog.cache.clear());
            case "liveSourcesGet" -> liveSourcesState();
            case "liveSourceSelect" -> {
                String name = args.optString("name").trim();
                ensureLiveSourcesLoaded();
                Live target = LiveConfig.get().getLive(name);
                if (target.isEmpty()) throw new IllegalArgumentException("未找到该直播源");
                target.getGroups().clear();
                LiveConfig.get().setHome(target);
                yield liveSourcesState();
            }
            case "liveSourceAdd" -> {
                String name = args.optString("name").trim();
                String url = args.optString("url").trim();
                if (!url.matches("(?i)^https?://\\S+$")) throw new IllegalArgumentException("请输入完整的 HTTP 或 HTTPS 直播源地址");
                TvProLiveSources.addCustomSource(name, url);
                LiveConfig.get().reloadBuiltInSources();
                yield liveSourcesState();
            }
            case "liveSourceRemove" -> {
                String name = args.optString("name").trim();
                TvProLiveSources.removeCustomSource(name);
                LiveConfig.get().reloadBuiltInSources();
                yield liveSourcesState();
            }
            case "nasList" -> {
                UgreenNasStore.NasConfig def = UgreenNasStore.defaultCacheNas();
                yield new JSONObject()
                        .put("list", UgreenNasStore.listClientJson())
                        .put("defaultCacheNasId", def == null ? "" : def.id);
            }
            case "nasScan" -> UgreenNasClient.scanLan();
            case "nasTest" -> {
                UgreenNasStore.NasConfig cfg = args.has("id") && TextUtils.isEmpty(args.optString("host"))
                        ? UgreenNasStore.get(args.optString("id"))
                        : UgreenNasStore.fromArgs(args);
                if (cfg == null) throw new IllegalArgumentException("未找到该绿联 NAS 配置");
                yield UgreenNasClient.testConnection(cfg);
            }
            case "nasTestWrite" -> {
                UgreenNasStore.NasConfig cfg = args.has("id") && TextUtils.isEmpty(args.optString("host"))
                        ? UgreenNasStore.get(args.optString("id"))
                        : UgreenNasStore.fromArgs(args);
                if (cfg == null) throw new IllegalArgumentException("未找到该绿联 NAS 配置");
                yield UgreenNasWriter.testWritePermission(cfg, args.optString("cacheDir", cfg.cacheDir));
            }
            case "nasSave" -> {
                UgreenNasStore.NasConfig cfg = UgreenNasStore.fromArgs(args);
                if (args.optBoolean("verify", true)) UgreenNasClient.testConnection(cfg);
                UgreenNasStore.NasConfig saved = UgreenNasStore.save(cfg);
                UgreenNasClient.invalidateBrowseCache(saved.id);
                UgreenNasStore.NasConfig def = UgreenNasStore.defaultCacheNas();
                yield new JSONObject()
                        .put("saved", saved.toClientJson())
                        .put("defaultCacheNasId", def == null ? "" : def.id)
                        .put("list", UgreenNasStore.listClientJson());
            }
            case "nasDelete" -> {
                String delId = args.optString("id");
                UgreenNasStore.delete(delId);
                UgreenNasClient.invalidateBrowseCache(delId);
                NasCacheManager.get().onNasDeleted(delId);
                UgreenNasStore.NasConfig def = UgreenNasStore.defaultCacheNas();
                yield new JSONObject()
                        .put("list", UgreenNasStore.listClientJson())
                        .put("defaultCacheNasId", def == null ? "" : def.id);
            }
            case "nasBrowse" -> {
                UgreenNasStore.NasConfig cfg = UgreenNasStore.get(args.optString("id"));
                if (cfg == null) throw new IllegalArgumentException("未找到该绿联 NAS 配置，请重新添加");
                yield UgreenNasClient.browse(cfg, args.optString("path", ""), args.optBoolean("refresh", false)).toJson();
            }
            case "nasPlay" -> playNasVideo(args);
            case "nasCacheEnqueue" -> enqueueNasCache(args);
            case "nasCacheList" -> NasCacheManager.get().snapshotJson();
            case "nasCacheAction" -> NasCacheManager.get().action(args.optString("action"), args.optString("taskId"));
            case "nasCacheLookup" -> lookupNasCache(args);
            case "nasCachePlay" -> playNasCachedVideo(args);
            case "category" -> catalog.category(args.getString("group"), args.optString("sub"), Math.max(1, args.optInt("page", 1)), args.optBoolean("refresh"));
            case "search" -> catalog.search(args.getString("query"), Math.max(1, args.optInt("page", 1)));
            case "detailStart" -> {
                PlaybackService.warmForCatalog(this);
                yield catalog.discovery.start(Long.parseLong(requestId), args);
            }
            case "detailPoll" -> catalog.discovery.poll(args.getString("searchId"), args.optInt("after", 0));
            case "detailExpand" -> catalog.discovery.expand(args.getString("searchId"));
            case "detailStop" -> {
                catalog.discovery.stop(args.getString("searchId"));
                yield new JSONObject();
            }
            case "detailPlay" -> {
                if (!foreground()) throw new IllegalStateException("请返回影片详情后继续");
                yield catalog.discovery.play(args, library);
            }
            case "detailFolder" -> catalog.discovery.folder(args);
            case "featureHistory" -> library.feature(true);
            case "featureKeep" -> library.feature(false);
            case "featureCast" -> {
                JSONObject data = launchNative(null, this::startRenderer);
                yield data.put("device", DLNARendererService.awaitRegisteredName());
            }
            case "lineStart" -> catalog.lineStart(Long.parseLong(requestId), args.getString("query"));
            case "linePoll" -> catalog.linePoll(args.getString("searchId"), args.optInt("after", 0));
            case "lineStop" -> {
                catalog.lineStop(args.getString("searchId"));
                yield new JSONObject();
            }
            case "linePage" -> catalog.linePage(args.getString("site"), args.getString("query"), Math.max(1, args.optInt("page", 1)));
            case "folder" -> catalog.folder(args.getString("site"), args.getString("id"), Math.max(1, args.optInt("page", 1)));
            case "wexSetup" -> {
                int cid = catalog.prepareWex();
                Result setup = catalog.wexSetup();
                yield launchNative(cid, () -> openPlaybackScreen(() -> VodActivity.start(this, GuanyingCatalog.WEX_CONFIG_SITE, setup)));
            }
            case "detail" -> library.enrich(catalog.detailFor(args.optString("origin", catalog.active()), args.getString("site"), args.getString("id")));
            case "shelf" -> library.shelf();
            case "keep" -> library.setKeep(args.getString("origin"), args.getString("site"), args.getString("id"), args.getBoolean("kept"));
            case "follow" -> library.follow(args.optString("origin", catalog.active()), args.getString("site"), args.getString("id"));
            case "unfollow" -> library.unfollow(args.getString("origin"), args.getString("site"), args.getString("id"));
            case "play" -> library.play(args.getString("site"), args.getString("id"),
                    args.optInt("route", 0), args.optInt("episode", 0), args.optBoolean("resume"));
            case "keyboard" -> {
                runOnUiThread(() -> {
                    if (web == null || !visible) return;
                    web.requestFocus();
                    getSystemService(InputMethodManager.class).showSoftInput(web, InputMethodManager.SHOW_IMPLICIT);
                });
                yield new JSONObject();
            }
            case "background" -> { runOnUiThread(() -> Util.moveToBackground(this)); yield new JSONObject(); }
            default -> throw new IllegalArgumentException("未知操作");
        };
    }

    private JSONObject openFeature(String feature) throws Exception {
        return switch (feature) {
            case "live" -> launchNative(null, () -> LiveActivity.start(this));
            case "keep" -> launchNative(null, () -> KeepActivity.start(this));
            case "sites" -> {
                if (!VodConfig.get().getSites().isEmpty()) {
                    yield launchNative(null, () -> SiteDialog.create().action().show(this));
                }
                yield launchNative(catalog.prepareNativeFeatures(), () -> SiteDialog.create().action().show(this));
            }
            case "history" -> {
                int cid = catalog.prepareNativeFeatures();
                List<History> items = History.get(cid);
                yield launchNative(cid, () -> showHistory(cid, items));
            }
            case "files" -> launchNative(null, () -> files.launch(new Intent(this, FileActivity.class)));
            case "push" -> launchNative(null, () -> PushActivity.start(this));
            case "cast" -> launchNative(null, this::showCast);
            case "settings" -> launchNative(null, () -> SettingActivity.start(this));
            default -> throw new IllegalArgumentException("功能不存在");
        };
    }

    private void ensureLiveSourcesLoaded() {
        if (LiveConfig.get().getLives().isEmpty()) {
            LiveConfig.get().reloadBuiltInSources();
        }
    }

    private JSONObject playNasVideo(JSONObject args) throws Exception {
        String nasId = args.optString("id", "").trim();
        String folderPath = args.optString("folderPath", "");
        String videoPath = UgreenNasClient.normalizeRelativePath(args.optString("path", ""));
        if (TextUtils.isEmpty(nasId) || TextUtils.isEmpty(videoPath)) {
            throw new IllegalArgumentException("缺少绿联 NAS 视频路径");
        }
        UgreenNasStore.NasConfig cfg = UgreenNasStore.get(nasId);
        if (cfg == null) throw new IllegalArgumentException("未找到该绿联 NAS 配置");
        Server.get().start();
        UgreenNasClient.BrowseResult dir = UgreenNasClient.browse(cfg, folderPath);
        UgreenNasClient.VideoItem target = null;
        for (UgreenNasClient.VideoItem item : dir.videos) {
            if (videoPath.equals(item.path)) {
                target = item;
                break;
            }
        }
        if (target == null) throw new IllegalStateException("未在当前目录找到该视频文件，请刷新后重试");
        String folderTitle = TextUtils.isEmpty(dir.path) ? cfg.name : dir.path.substring(dir.path.lastIndexOf('/') + 1);
        String vodTitle = dir.videos.size() == 1 ? target.displayName : folderTitle;
        String vodId = "ugreen:" + cfg.id + ":" + (TextUtils.isEmpty(dir.path) ? "/" : dir.path);
        String poster = !TextUtils.isEmpty(target.poster) ? target.poster : dir.folderPoster;
        String flagName = "绿联 NAS · " + cfg.protocolLabel();
        DirectPlayback direct = DirectPlayback.captureNas("ugreen_nas", cfg.name, vodId, flagName, vodTitle, poster, dir.videos);
        if (direct == null) throw new IllegalStateException("无法创建绿联 NAS 播放列表");
        String token = direct.save();
        UgreenNasClient.VideoItem selected = target;
        Result handoffDetail = direct.detail();
        Result handoffMedia = direct.player(flagName, selected.streamUrl);
        String handoffToken = GuanyingPlaybackHandoff.put(0, "ugreen_nas", vodId, flagName,
                LibraryEpisodes.fingerprint(selected.streamUrl),
                new GuanyingPlaybackHandoff.Snapshot("nas-" + System.nanoTime(), direct, handoffDetail, handoffMedia, null));
        long startPos = com.fongmi.android.tv.setting.PlayerSetting.isAutoResume() && selected.positionMs >= 3000L
                ? selected.positionMs : -1L;
        return launchNative(null, () -> {
            PlaybackService.catalogLaunchingPlayer(this);
            VideoActivity.startEpisode(
                    this, "ugreen_nas", vodId, vodTitle, poster, 0, flagName, selected.displayName, selected.streamUrl, startPos, token, handoffToken
            );
        });
    }

    private NasCacheManager.StreamResolver nasCacheResolver;

    private void attachNasCacheResolver() {
        nasCacheResolver = task -> {
            if (!TextUtils.isEmpty(task.mediaUrl)) {
                return new NasCacheManager.ResolvedStream(task.mediaUrl, task.headers, task.subs);
            }
            if (!TextUtils.isEmpty(task.sourceId) && !TextUtils.isEmpty(task.siteKey) && !TextUtils.isEmpty(task.rawEpisodeUrl)) {
                Lock lock = sourceLock.writeLock();
                lock.lockInterruptibly();
                try {
                    GuanyingCatalog.Session owner = catalog.openSiteForPlay(task.sourceId, task.siteKey);
                    Result res = catalog.readResident(owner, () -> SiteApi.playerContent(task.siteKey, task.flag, task.rawEpisodeUrl));
                    return NasCacheManager.fromPlayerResult(res);
                } finally {
                    lock.unlock();
                }
            }
            if (task.rawEpisodeUrl.startsWith("http://") || task.rawEpisodeUrl.startsWith("https://")) {
                return new NasCacheManager.ResolvedStream(task.rawEpisodeUrl, task.headers, task.subs);
            }
            throw new IllegalStateException("未能解析到可缓存的视频地址，请切换直连或网盘线路");
        };
        NasCacheManager.get().setStreamResolver(nasCacheResolver);
    }

    private JSONObject enqueueNasCache(JSONObject args) throws Exception {
        String nasId = args.optString("nasId", "").trim();
        UgreenNasStore.NasConfig cfg = TextUtils.isEmpty(nasId) ? UgreenNasStore.defaultCacheNas() : UgreenNasStore.get(nasId);
        if (cfg == null) {
            throw new IllegalArgumentException("尚未配置绿联 NAS，请先前往左侧「绿联 NAS」添加设备");
        }
        UgreenNasStore.setDefaultCacheNasId(cfg.id);

        List<NasCacheStore.CacheTask> tasks = args.optBoolean("isLocal", false)
                ? library.buildLocalCacheTasks(args, cfg)
                : catalog.discovery.buildCacheTasks(args, cfg);
        return NasCacheManager.get().enqueue(tasks);
    }

    private JSONObject lookupNasCache(JSONObject args) throws JSONException {
        String title = args.optString("title", "");
        String group = args.optString("group", "");
        String meta = args.optString("meta", "");
        String workKey = args.optString("workKey", "");
        if (TextUtils.isEmpty(workKey) && !TextUtils.isEmpty(title)) {
            workKey = WorkMatcher.work(title, group, meta).key();
        }
        List<NasCacheStore.CachedEntry> entries = NasCacheStore.findMatches(workKey, title);
        JSONArray arr = new JSONArray();
        for (NasCacheStore.CachedEntry e : entries) arr.put(e.toJson());
        UgreenNasStore.NasConfig def = UgreenNasStore.defaultCacheNas();
        return new JSONObject()
                .put("nasConfigured", def != null)
                .put("defaultNasId", def == null ? "" : def.id)
                .put("defaultNasName", def == null ? "" : def.name)
                .put("workKey", workKey)
                .put("count", entries.size())
                .put("entries", arr);
    }

    private JSONObject playNasCachedVideo(JSONObject args) throws Exception {
        String nasId = args.optString("nasId", "").trim();
        String relPath = UgreenNasClient.normalizeRelativePath(args.optString("relPath", ""));
        String targetDir = UgreenNasClient.normalizeRelativePath(args.optString("targetDir", ""));
        String title = args.optString("title", "").trim();
        String episodeName = args.optString("episodeName", "").trim();
        if (TextUtils.isEmpty(nasId) || TextUtils.isEmpty(relPath)) {
            throw new IllegalArgumentException("缺少 NAS 缓存文件路径");
        }
        UgreenNasStore.NasConfig cfg = UgreenNasStore.get(nasId);
        if (cfg == null) throw new IllegalArgumentException("该绿联 NAS 配置已移除");
        Server.get().start();
        if (TextUtils.isEmpty(targetDir)) targetDir = UgreenNasClient.parentOf(relPath);

        // Try browsing the work folder so adjacent cached episodes + posters + subtitles all join the playlist!
        List<UgreenNasClient.VideoItem> playlist = new java.util.ArrayList<>();
        String folderPoster = "";
        UgreenNasClient.VideoItem target = null;
        try {
            UgreenNasClient.BrowseResult dir = UgreenNasClient.browse(cfg, targetDir);
            folderPoster = dir.folderPoster;
            playlist.addAll(dir.videos);
            for (UgreenNasClient.VideoItem v : dir.videos) {
                if (relPath.equals(v.path)) {
                    target = v;
                    break;
                }
            }
        } catch (Exception ignored) {
            // Folder browse may fail if path is inside an .hls subfolder; construct item directly below.
        }

        if (target == null) {
            if (!UgreenNasWriter.exists(cfg, relPath)) {
                NasCacheStore.removeIndexEntry(nasId, relPath);
                throw new IllegalStateException("该缓存文件在绿联 NAS 上已不存在，已自动清理失效记录");
            }
            String baseAddr = Server.get().getAddress(true);
            String streamUrl = UgreenNasClient.buildProxyUrl(baseAddr, "/nas/stream", cfg.id, relPath);
            String posterUrl = folderPoster;
            if (TextUtils.isEmpty(posterUrl) && !TextUtils.isEmpty(targetDir) && UgreenNasWriter.exists(cfg, targetDir + "/poster.jpg")) {
                posterUrl = UgreenNasClient.buildProxyUrl(baseAddr, "/nas/art", cfg.id, targetDir + "/poster.jpg");
            }
            long[] prog = UgreenNasStore.getProgress(cfg.id, relPath);
            String display = !TextUtils.isEmpty(episodeName) ? episodeName : (!TextUtils.isEmpty(title) ? title : relPath);
            String ext = UgreenNasClient.extensionOf(relPath).toUpperCase(Locale.ROOT);
            target = new UgreenNasClient.VideoItem(
                    relPath, display, relPath, 0L, ext, posterUrl, streamUrl,
                    prog[0], prog[1], List.of("NAS 缓存"), List.of()
            );
            playlist.add(target);
        }

        String vodTitle = !TextUtils.isEmpty(title) ? title : target.displayName;
        String vodId = "ugreen:" + cfg.id + ":" + (TextUtils.isEmpty(targetDir) ? relPath : targetDir);
        String poster = !TextUtils.isEmpty(target.poster) ? target.poster : folderPoster;
        String flagName = "绿联 NAS · 本地缓存";
        DirectPlayback direct = DirectPlayback.captureNas("ugreen_nas", cfg.name, vodId, flagName, vodTitle, poster, playlist);
        if (direct == null) throw new IllegalStateException("无法创建绿联 NAS 缓存播放列表");
        String token = direct.save();
        UgreenNasClient.VideoItem selected = target;
        Result handoffDetail = direct.detail();
        Result handoffMedia = direct.player(flagName, selected.streamUrl);
        String handoffToken = GuanyingPlaybackHandoff.put(0, "ugreen_nas", vodId, flagName,
                LibraryEpisodes.fingerprint(selected.streamUrl),
                new GuanyingPlaybackHandoff.Snapshot("nas-" + System.nanoTime(), direct, handoffDetail, handoffMedia, null));
        long startPos = com.fongmi.android.tv.setting.PlayerSetting.isAutoResume() && selected.positionMs >= 3000L
                ? selected.positionMs : -1L;
        return launchNative(null, () -> {
            PlaybackService.catalogLaunchingPlayer(this);
            VideoActivity.startEpisode(
                    this, "ugreen_nas", vodId, vodTitle, poster, 0, flagName, selected.displayName, selected.streamUrl, startPos, token, handoffToken
            );
        });
    }

    private JSONObject liveSourcesState() throws JSONException {
        ensureLiveSourcesLoaded();
        JSONArray list = new JSONArray();
        Live active = LiveConfig.get().getHome();
        for (Live live : LiveConfig.get().getLives()) {
            if (live == null || live.isEmpty()) continue;
            list.put(new JSONObject()
                    .put("name", live.getName())
                    .put("url", live.getUrl())
                    .put("builtIn", TvProLiveSources.isBuiltIn(live.getName()))
                    .put("custom", TvProLiveSources.isCustom(live.getName())));
        }
        return new JSONObject()
                .put("active", active == null ? "" : active.getName())
                .put("list", list);
    }

    private JSONObject launchNative(Integer cid, Runnable open) throws Exception {
        Presentation pending = presentation.get();
        return launchChecked(this, () -> {
            requirePresentation(pending);
            return canPresent() && (cid == null || cid >= 0 && VodConfig.getCid() == cid);
        }, () -> withPresentation(pending, open));
    }

    private static JSONObject launchChecked(FragmentActivity owner, BooleanSupplier allowed, Runnable open) throws Exception {
        FutureTask<Void> launch = new FutureTask<>(() -> {
            if (!allowed.getAsBoolean()) {
                throw new IllegalStateException("片源或页面已切换，请重试");
            }
            open.run();
            return null;
        });
        owner.runOnUiThread(launch);
        try {
            launch.get();
        } catch (java.util.concurrent.ExecutionException error) {
            if (error.getCause() instanceof Exception cause) throw cause;
            throw error;
        }
        return new JSONObject();
    }

    private boolean canPresent() {
        return visible && !isFinishing() && !isDestroyed();
    }

    private static boolean systemMotionEnabled(Context context) {
        return Settings.Global.getFloat(context.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f;
    }

    public static boolean hasAvailableUpdate(Context context) {
        return new GuanyingReleaseUpdates(context).status().optBoolean("available");
    }

    public record ReleaseAvailability(boolean available) {}

    private static void requestRelease(FragmentActivity owner, WebView page, String id, String op,
                                       JSONObject args, BooleanSupplier canLaunch) {
        RELEASE_WORK.execute(() -> {
            GuanyingReleaseUpdates updates = new GuanyingReleaseUpdates(owner);
            JSONObject reply = new JSONObject();
            try {
                reply.put("id", id);
                JSONObject data;
                try {
                    data = switch (op) {
                        case "updateCheck" -> updates.check(args.optBoolean("force"));
                        case "updateStatus" -> updates.status();
                        case "updateDownload" -> updates.download();
                        case "updateCancel" -> updates.cancel();
                        case "updateInstall", "updatePermission" -> {
                            if (!"ready".equals(updates.status().optString("state"))) throw new IllegalStateException("请先下载并验证更新");
                            Intent intent = op.equals("updateInstall") ? updates.installIntent() : updates.permissionIntent();
                            launchChecked(owner, canLaunch, () -> owner.startActivity(intent));
                            yield updates.status();
                        }
                        default -> throw new IllegalArgumentException("未知更新操作");
                    };
                } catch (GuanyingReleaseUpdates.InstallPermissionRequiredException needed) {
                    data = updates.status().put("needsPermission", true).put("message", needed.getMessage());
                }
                if ("ready".equals(data.optString("state")) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        && !owner.getPackageManager().canRequestPackageInstalls()) data.put("needsPermission", true);
                if (op.equals("updateCheck")) EventBus.getDefault().post(new ReleaseAvailability(data.optBoolean("available")));
                reply.put("ok", true).put("data", data.put("installedVersion", BuildConfig.VERSION_NAME));
            } catch (Exception | LinkageError failure) {
                try {
                    String message = failure.getMessage();
                    reply.put("ok", false).put("error", TextUtils.isEmpty(message) ? "更新服务暂时不可用，请重试" : message);
                } catch (JSONException ignored) { return; }
            }
            sendReply(owner, page, reply);
        });
    }

    public static void showReleasePanel(FragmentActivity owner, boolean force) {
        var manager = owner.getSupportFragmentManager();
        if (manager.isStateSaved() || manager.findFragmentByTag("tvpro-update") != null) return;
        ReleasePanel panel = new ReleasePanel();
        Bundle args = new Bundle();
        args.putBoolean("force", force);
        panel.setArguments(args);
        panel.showNow(manager, "tvpro-update");
    }

    /** Both the catalog and the player HUD use this local document. The video surface stays attached. */
    public static final class ReleasePanel extends DialogFragment {
        private WebView page;
        private boolean loaded;

        @Override
        @SuppressLint("SetJavaScriptEnabled")
        public Dialog onCreateDialog(Bundle state) {
            FragmentActivity owner = requireActivity();
            GuanyingTheme theme = new GuanyingTheme(owner);
            page = new WebView(owner);
            page.setFocusable(true);
            page.setFocusableInTouchMode(true);
            page.setBackgroundColor(theme.background());
            page.getSettings().setJavaScriptEnabled(true);
            page.getSettings().setAllowFileAccess(false);
            page.getSettings().setAllowContentAccess(false);
            WebViewAssetLoader assets = new WebViewAssetLoader.Builder()
                    .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(owner)).build();
            page.setWebViewClient(new WebViewClient() {
                @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                    WebResourceResponse asset = assets.shouldInterceptRequest(request.getUrl());
                    return asset != null ? asset : new WebResourceResponse("text/plain", "UTF-8", null);
                }
                @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) { return true; }
                @Override public boolean shouldOverrideUrlLoading(WebView view, String url) { return true; }
            });
            page.addJavascriptInterface(new Object() {
                @JavascriptInterface public String themeSync() {
                    try { return theme.get().toString(); } catch (JSONException ignored) { return "{}"; }
                }
                @JavascriptInterface public boolean motionEnabled() { return systemMotionEnabled(owner); }
                @JavascriptInterface public void closePanel() { owner.runOnUiThread(() -> { if (isAdded()) dismissAllowingStateLoss(); }); }
                @JavascriptInterface public void request(String message) {
                    if (message == null || message.length() > 1024) return;
                    try {
                        JSONObject call = new JSONObject(message);
                        String op = call.getString("op");
                        if (UPDATE_OPS.contains(op)) requestRelease(owner, page, call.getString("id"), op, call.getJSONObject("args"),
                                () -> isResumed() && page != null && page.hasWindowFocus() && !owner.isFinishing() && !owner.isDestroyed());
                    } catch (JSONException ignored) {}
                }
            }, "TV");
            Dialog dialog = new Dialog(owner);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setContentView(page, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(theme.background()));
            return dialog;
        }

        @Override public void onStart() {
            super.onStart();
            var metrics = getResources().getDisplayMetrics();
            requireDialog().getWindow().setLayout((int) (metrics.widthPixels * .70f), (int) (metrics.heightPixels * .76f));
            page.requestFocus();
            if (!loaded) {
                loaded = true;
                page.loadUrl(UPDATE_PAGE + (requireArguments().getBoolean("force") ? "#check" : ""));
            }
        }

        @Override public void onResume() {
            super.onResume();
            if (page != null) page.evaluateJavascript("window.GuanyingUpdateChanged && window.GuanyingUpdateChanged()", null);
        }

        @Override public void onDismiss(DialogInterface dialog) {
            super.onDismiss(dialog);
            if (getActivity() instanceof GuanyingActivity catalog && catalog.web != null && catalog.pageReady)
                catalog.web.evaluateJavascript("window.GuanyingReleaseClosed && window.GuanyingReleaseClosed()", null);
        }

        @Override public void onDestroyView() {
            super.onDestroyView();
            if (page != null) {
                page.removeJavascriptInterface("TV");
                if (page.getParent() instanceof android.view.ViewGroup parent) parent.removeView(page);
                page.destroy();
                page = null;
            }
            loaded = false;
        }
    }

    private void showHistory(int cid, List<History> items) {
        if (items.isEmpty()) {
            new MaterialAlertDialogBuilder(this).setTitle("播放历史").setMessage("暂无播放记录")
                    .setPositiveButton("返回", null).show();
            return;
        }
        CharSequence[] labels = items.stream().map(item -> item.getVodName()
                + (TextUtils.isEmpty(item.getVodRemarks()) ? "" : " · " + item.getVodRemarks())).toArray(CharSequence[]::new);
        new MaterialAlertDialogBuilder(this).setTitle("播放历史").setItems(labels, (dialog, index) -> {
            History item = items.get(index);
            if (VodConfig.getCid() != cid) return;
            new MaterialAlertDialogBuilder(this).setTitle(item.getVodName())
                    .setPositiveButton("继续播放", (action, value) -> {
                        if (VodConfig.getCid() != cid) return;
                        VideoActivity.start(this, item.getSiteKey(), item.getVodId(), item.getVodName(),
                                item.getVodPic(), null, item.getWallPic());
                    }).setNeutralButton("删除记录", (action, value) -> {
                        if (VodConfig.getCid() != cid) return;
                        item.deleteAndSync();
                        showHistory(cid, History.get(cid));
                    }).setNegativeButton("返回", (action, value) -> showHistory(cid, History.get(cid))).show();
        }).setPositiveButton("返回", null).setNeutralButton("清空历史", (dialog, index) -> {
            new MaterialAlertDialogBuilder(this).setTitle("清空当前片源的播放历史？")
                    .setPositiveButton("清空", (action, value) -> {
                        if (VodConfig.getCid() == cid) History.deleteAndSync(cid);
                    }).setNegativeButton("取消", (action, value) -> showHistory(cid, History.get(cid))).show();
        }).show();
    }

    private void startRenderer() {
        if (rendererStarted) return;
        DLNARendererService.start(this);
        rendererStarted = true;
    }

    private void showCast() {
        startRenderer();
        new MaterialAlertDialogBuilder(this).setTitle("接收投屏")
                .setMessage("在同一局域网的设备上选择 DLNA 投屏，然后选择「" + Util.getDeviceName() + "」。")
                .setPositiveButton("返回", null).show();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        pendingIntent = intent;
        deliverIntent();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("externalSearch", pendingSearch);
        state.putString("playerReturn", pendingPlayerReturn);
    }

    private void deliverIntent() {
        if (!canPresent() || pendingIntent == null) return;
        Intent intent = pendingIntent;
        pendingIntent = null;
        if (Intent.ACTION_SEARCH.equals(intent.getAction())) {
            queueSearch(intent.getStringExtra(SearchManager.QUERY));
        } else if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Uri stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (stream == null && intent.getClipData() != null && intent.getClipData().getItemCount() > 0)
                stream = intent.getClipData().getItemAt(0).getUri();
            if (stream != null) openMedia(stream, intent.getType());
            else {
                CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
                if (text != null) push(text.toString());
            }
        } else if (Intent.ACTION_VIEW.equals(intent.getAction())) {
            Uri uri = intent.getData();
            if (uri == null) return;
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                PermissionUtil.requestFile(this, granted -> { if (granted) openMedia(uri, intent.getType()); });
            } else {
                openMedia(uri, intent.getType());
            }
        }
    }

    private void openMedia(Uri uri, String mime) {
        if (isFinishing() || isDestroyed() || uri == null || uri.getScheme() == null) return;
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (!MEDIA_SCHEMES.contains(scheme)) return;
        String path = uri.getPath();
        if ((scheme.equals("content") || scheme.equals("file")) && ("text/plain".equals(mime)
                || (path != null && path.toLowerCase(Locale.ROOT).endsWith(".m3u")))) {
            String file = FileChooser.getPathFromUri(uri);
            if (TextUtils.isEmpty(file)) { Notify.show("无法读取播放列表"); return; }
            LiveConfig.load(Config.find("file:/" + file, 1), new Callback() {
                @Override
                public void success() { if (canPresent()) LiveActivity.start(GuanyingActivity.this); }

                @Override
                public void error(String message) { Notify.show(message); }
            });
        } else {
            push(uri.toString());
        }
    }

    public static void playShared(FragmentActivity activity, String text) {
        if (TextUtils.isEmpty(text)) return;
        if (activity instanceof GuanyingActivity home) home.push(text);
        else activity.startActivity(new Intent(activity, GuanyingActivity.class).setAction(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, text).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    private void push(String text) {
        if (TextUtils.isEmpty(text)) return;
        String id = Sniffer.getUrl(text.trim());
        Uri uri = Uri.parse(id);
        // Compound plugin commands keep their original resolver and choice UI.
        if (uri.getScheme() == null || !MEDIA_SCHEMES.contains(uri.getScheme().toLowerCase(Locale.ROOT))) {
            VideoActivity.push(this, text);
            return;
        }
        try {
            workers.execute(() -> {
                Lock lock = sourceLock.writeLock();
                try {
                    lock.lockInterruptibly();
                    try {
                        if (!foreground()) return;
                        GuanyingCatalog.Session current = GuanyingCatalog.currentResident();
                        if (current == null) current = catalog.openPlayback("qist");
                        int cid = catalog.cid(current.provider.id());
                        if (directMedia(uri)) SiteApi.prepareSharedMedia(id, mediaTitle(uri, ""));
                        Result result = GuanyingCatalog.checked(catalog.readResident(current, () -> SiteApi.detailContent(SiteApi.PUSH, id)));
                        for (Flag flag : result.getVod().getFlags()) {
                            if (flag.getEpisodes() == null || flag.getEpisodes().isEmpty()) continue;
                            Episode ep = flag.getEpisodes().get(0);
                            String title = mediaTitle(uri, result.getVod().getName());
                            launchNative(cid, () -> openPlaybackScreen(() -> VideoActivity.startEpisode(this, SiteApi.PUSH, id, title, result.getVod().getPic(),
                                    cid, flag.getFlag(), ep.getName(), ep.getUrl())));
                            return;
                        }
                        throw new IllegalStateException("需要用原站点解析分享链接");
                    } finally {
                        lock.unlock();
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (Exception failure) {
                    runOnUiThread(() -> { if (canPresent()) VideoActivity.push(this, text); });
                }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    private String mediaTitle(Uri uri, String original) {
        if ("content".equalsIgnoreCase(uri.getScheme())) {
            try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
            } catch (RuntimeException ignored) { }
        }
        return GuanyingLibrary.displayTitle(original, uri.toString());
    }

    private static boolean directMedia(Uri uri) {
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (Set.of("content", "file", "smb", "rtsp", "rtmp").contains(scheme)) return true;
        String path = uri.getPath();
        return ("http".equals(scheme) || "https".equals(scheme)) && path != null
                && path.toLowerCase(Locale.ROOT).matches(".*\\.(?:mp4|mkv|m4v|webm|mov|ts|m3u8|mpd|mp3|m4a|flac|aac|ogg|wav)$");
    }

    private void queueSearch(String query) {
        if (query == null || query.trim().isEmpty()) return;
        pendingSearch = query.trim();
        deliverSearch();
    }

    private void deliverSearch() {
        if (!canPresent() || !pageReady || pendingSearch == null || web == null) return;
        String query = JSONObject.quote(pendingSearch).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        pendingSearch = null;
        web.evaluateJavascript("window.GuanyingExternalSearch && window.GuanyingExternalSearch(" + query + ")", null);
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onServerEvent(ServerEvent event) {
        if (!canPresent() || !hasWindowFocus()) return;
        switch (event.type()) {
            case SEARCH -> queueSearch(event.text());
            case PUSH -> push(event.text());
            case SETTING -> { /* Settings dialogs consume their own input. */ }
        }
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onCastEvent(CastEvent event) {
        if (!canPresent() || !hasWindowFocus() || event.config() == null || event.history() == null) return;
        updateNativeSource(() -> {
            boolean changed = catalog.prepareCast(event.config());
            int cid = VodConfig.getCid();
            History history = event.history().save(cid);
            launchNative(cid, () -> openPlaybackScreen(() -> VideoActivity.cast(this, history)));
            return changed;
        });
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onNativeConfig(ConfigEvent event) {
        if (event.isVod()) updateNativeSource(catalog::reconcileNativeConfig);
        if (event.type() == ConfigEvent.Type.BOOT) {
            bootLive = true;
            deliverLiveBoot();
        }
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onNativeRefresh(RefreshEvent event) {
        if (event.getType() == RefreshEvent.Type.HOME) updateNativeSource(catalog::adoptNativeConfig);
    }

    @Override
    public void setSite(Site item) {
        updateNativeSource(() -> {
            if (VodConfig.get().getSite(item.getKey()) != item) return false;
            VodConfig.get().setHome(item);
            return catalog.adoptNativeConfig();
        });
    }

    private void updateNativeSource(Callable<Boolean> change) {
        try {
            workers.execute(() -> {
                Lock lock = sourceLock.writeLock();
                try {
                    lock.lockInterruptibly();
                    try {
                        settingsLock.writeLock().lockInterruptibly();
                        try {
                            if (change.call()) {
                                library.clearDetails();
                                runOnUiThread(() -> {
                                    nativeSourceChanged = true;
                                    deliverNativeSourceChange();
                                });
                            }
                        } finally { settingsLock.writeLock().unlock(); }
                    } finally {
                        lock.unlock();
                    }
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                } catch (Exception error) {
                    runOnUiThread(() -> { if (canPresent()) Notify.show(error.getMessage()); });
                }
            });
        } catch (RejectedExecutionException ignored) {
            // No further updates are applied after the activity is destroyed.
        }
    }

    private void deliverNativeSourceChange() {
        if (!canPresent() || !pageReady || web == null || !nativeSourceChanged) return;
        nativeSourceChanged = false;
        web.evaluateJavascript("window.GuanyingNativeSourceChanged && window.GuanyingNativeSourceChanged()", null);
    }

    private void deliverLiveBoot() {
        if (!canPresent() || !bootLive) return;
        bootLive = false;
        LiveActivity.start(this);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            // Keep the same physical key out of both WebView's BrowserBack and Activity back dispatch.
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) onBackPressed();
            return true;
        }
        if (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_CENTER && web != null && web.hasFocus()) {
            return super.dispatchKeyEvent(new KeyEvent(event.getDownTime(), event.getEventTime(), event.getAction(),
                    KeyEvent.KEYCODE_ENTER, event.getRepeatCount(), event.getMetaState(), event.getDeviceId(),
                    event.getScanCode(), event.getFlags(), event.getSource()));
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onBackPressed() {
        if (web == null || !pageReady) { Util.moveToBackground(this); return; }
        WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(web);
        if (insets != null && insets.isVisible(WindowInsetsCompat.Type.ime())) {
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(web.getWindowToken(), 0);
            return;
        }
        wantedPresentation.set(null);
        web.evaluateJavascript("!!(window.GuanyingBack && window.GuanyingBack())", handled -> {
            if (!"true".equals(handled) && !isDestroyed() && !isFinishing()) Util.moveToBackground(this);
        });
    }

    private void refreshIfVisible(boolean resumed) {
        if (visible && pageReady && web != null)
            web.evaluateJavascript("window.GuanyingResume && window.GuanyingResume(" + resumed + ")", null);
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        openingNativePlayback = false;
        cachedMotionEnabled = systemMotionEnabled(this);
        PlaybackService.catalogResumed(this);
        if (catalog != null) catalog.discovery.nativeScreen(false);
        if (web != null) {
            web.onResume();
            if (resumeCancelledPlay != null) web.evaluateJavascript("window.GuanyingPlayCancelled && window.GuanyingPlayCancelled("
                    + JSONObject.quote(resumeCancelledPlay) + ")", null);
        }
        resumeCancelledPlay = null;
        if (!rendererStarted) {
            main.removeCallbacks(deferredRendererStart);
            main.postDelayed(deferredRendererStart, 2500);
        }
        refreshIfVisible(true);
        deliverPlayerReturn();
        deliverNativeSourceChange();
        deliverSearch();
        boolean hasExternalIntent = pendingIntent != null && !Intent.ACTION_MAIN.equals(pendingIntent.getAction());
        deliverIntent();
        if (!hasExternalIntent) deliverLiveBoot();
    }

    @Override
    protected void onPause() {
        String previous = wantedPresentation.getAndSet(null);
        if (previous != null && !previous.equals(launchedId)) resumeCancelledPlay = previous;
        cancelPlayback(null);
        visible = false;
        PlaybackService.catalogPaused(this, openingNativePlayback);
        if (catalog != null) catalog.discovery.nativeScreen(true);
        if (web != null) web.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        visible = false;
        main.removeCallbacks(deferredBootConfig);
        main.removeCallbacks(deferredRendererStart);
        PlaybackService.catalogPaused(this, false);
        if (catalog != null) EventBus.getDefault().unregister(this);
        if (rendererStarted) DLNARendererService.stop(this);
        playback.shutdownNow();
        slowPlayback.shutdownNow();
        workers.shutdownNow();
        fastOps.shutdownNow();
        nasWorkers.shutdownNow();
        localReads.shutdownNow();
        remoteSuggestions.shutdownNow();
        GuanyingSwitchLines.detach(this);
        if (nasCacheResolver != null) NasCacheManager.get().clearStreamResolver(nasCacheResolver);
        if (catalog != null) catalog.close();
        if (library != null) library.close();
        if (web != null) {
            web.removeJavascriptInterface("TV");
            if (web.getParent() instanceof android.view.ViewGroup parent) parent.removeView(web);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
