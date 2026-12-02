package com.fongmi.android.tv.guanying;

import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.utils.Task;
import com.google.common.util.concurrent.FluentFuture;
import com.google.common.util.concurrent.MoreExecutors;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Collects completed site searches without occupying the WebView bridge's worker pool. */
final class GuanyingLineSearch {
    private static final int BATCHES_PER_POLL = 4;

    @FunctionalInterface
    interface EncodeBatch {
        JSONObject encode(Site site, Result result) throws IOException, JSONException;
    }

    @FunctionalInterface
    interface SearchSite { Result search(Site site) throws Exception; }

    private static final class Query {
        final String id;
        final int total;
        final BooleanSupplier valid;
        final List<Future<?>> futures = new ArrayList<>();
        final List<JSONObject> batches = new ArrayList<>();
        int completed;
        int successful;

        Query(long order, int total, BooleanSupplier valid) {
            this.id = Long.toString(order);
            this.total = total;
            this.valid = valid;
        }
    }

    private Query active;
    private long latestOrder;
    private boolean closed;

    synchronized JSONObject start(long order, List<Site> sites, SearchSite search,
                                  BooleanSupplier valid, EncodeBatch encoder) throws IOException, JSONException {
        if (closed || order <= latestOrder || !valid.getAsBoolean()) throw new IOException("搜索已被替换，请重试");
        if (sites.isEmpty()) throw new IOException("当前片源没有开启搜索的站点");
        latestOrder = order;
        cancel();
        Query query = new Query(order, sites.size(), valid);
        active = query;
        for (Site site : sites) {
            try {
                FluentFuture<Result> future = FluentFuture.from(Task.largeExecutor().submit(() -> {
                            if (Thread.currentThread().isInterrupted() || !query.valid.getAsBoolean()) return null;
                            return search.search(site);
                        }))
                        .withTimeout(Constant.TIMEOUT_SEARCH, TimeUnit.MILLISECONDS, Task.scheduler());
                query.futures.add(future);
                future.addCallback(Task.callback(result -> complete(query, site, future, result, encoder),
                        error -> complete(query, site, future, null, encoder)), MoreExecutors.directExecutor());
            } catch (RejectedExecutionException ignored) {
                complete(query, site, null, null, encoder);
            }
        }
        return new JSONObject().put("searchId", query.id).put("total", query.total);
    }

    private synchronized void complete(Query query, Site site, Future<?> future, Result result, EncodeBatch encoder) {
        if (active != query || !query.valid.getAsBoolean()) return;
        query.futures.remove(future);
        query.completed++;
        if (result == null) return;
        try {
            JSONObject batch = encoder.encode(site, result);
            if (batch.getJSONArray("items").length() > 0) query.batches.add(batch);
            query.successful++;
        } catch (IOException | JSONException | RuntimeException ignored) {
            // A bad response from one site must not discard the other batches.
        }
    }

    synchronized JSONObject poll(String id, int after) throws IOException, JSONException {
        Query query = active;
        int offset = Math.max(0, after);
        JSONArray batches = new JSONArray();
        if (query == null || !query.id.equals(id)) return reply(offset, batches, 0, 0, true);
        if (!query.valid.getAsBoolean()) {
            cancel();
            return reply(offset, batches, 0, 0, true);
        }
        if (query.completed == query.total && query.successful == 0) throw new IOException("搜索站点均未返回有效响应，请重试");
        int size = query.batches.size();
        offset = Math.min(offset, size);
        int next = Math.min(offset + BATCHES_PER_POLL, size);
        for (int i = offset; i < next; i++) batches.put(query.batches.get(i));
        return reply(next, batches, query.completed, query.total, query.completed == query.total && next == size);
    }

    private static JSONObject reply(int next, JSONArray batches, int completed, int total, boolean done) throws JSONException {
        return new JSONObject().put("next", next).put("batches", batches).put("completed", completed)
                .put("total", total).put("done", done);
    }

    synchronized void stop(String id) {
        if (active != null && active.id.equals(id)) cancel();
    }

    synchronized void invalidate(long order) {
        latestOrder = Math.max(latestOrder, order);
        cancel();
    }

    synchronized void close() {
        closed = true;
        cancel();
    }

    private void cancel() {
        Query previous = active;
        active = null;
        if (previous != null) previous.futures.forEach(future -> future.cancel(true));
    }
}
