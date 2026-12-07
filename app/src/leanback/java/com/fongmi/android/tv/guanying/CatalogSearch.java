package com.fongmi.android.tv.guanying;

import android.os.SystemClock;

import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.setting.SiteHealthStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class CatalogSearch {
    record Hits(Site site, Result result) {}
    @FunctionalInterface
    interface Search { Result read(Site site) throws Exception; }
    private static final int WORKERS = 8;
    private static final ThreadPoolExecutor POOL = new ThreadPoolExecutor(WORKERS, WORKERS, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(WORKERS * 2));
    static {
        POOL.allowCoreThreadTimeOut(true);
    }

    static List<Hits> run(Site home, List<Site> sites, Search search) throws Exception {
        List<Site> candidates = ordered(home, sites);
        if (candidates.isEmpty()) throw new IOException("当前配置没有开启搜索的站点");
        ExecutorCompletionService<Hits> completed = new ExecutorCompletionService<>(POOL);
        Set<Future<Hits>> pending = new HashSet<>();
        List<Hits> results = new ArrayList<>();
        long deadline = SystemClock.elapsedRealtime() + 10000;
        int next = 0;
        Exception lastError = null;
        try {
            while (next < candidates.size() || !pending.isEmpty()) {
                while (pending.size() < WORKERS && next < candidates.size()) {
                    Site site = candidates.get(next++);
                    pending.add(completed.submit(() -> {
                        long startAt = SystemClock.elapsedRealtime();
                        try {
                            Result res = GuanyingCatalog.checked(search.read(site));
                            SiteHealthStore.recordSearch(site, true, res.getList().size(), SystemClock.elapsedRealtime() - startAt, "");
                            return new Hits(site, res);
                        } catch (Exception err) {
                            SiteHealthStore.recordSearch(site, false, 0, SystemClock.elapsedRealtime() - startAt, err.getMessage());
                            throw err;
                        }
                    }));
                }
                long time = deadline - SystemClock.elapsedRealtime();
                if (time <= 0) break;
                Future<Hits> future = completed.poll(time, TimeUnit.MILLISECONDS);
                if (future == null) break;
                pending.remove(future);
                try {
                    Hits hit = future.get();
                    results.add(hit);
                    // Short grace window so fast peers join the first page without multi-second stalls.
                    if (!hit.result().getList().isEmpty()) deadline = Math.min(deadline, SystemClock.elapsedRealtime() + 800);
                } catch (ExecutionException e) {
                    lastError = new IOException("搜索站点失败", e.getCause());
                }
            }
        } catch (RejectedExecutionException e) {
            lastError = new IOException("搜索站点正忙，请稍后重试", e);
        } finally {
            for (Future<Hits> future : pending) future.cancel(true);
        }
        if (results.isEmpty()) throw lastError == null ? new IOException("搜索站点响应超时，请重试") : lastError;
        if (!pending.isEmpty() && results.stream().allMatch(hit -> hit.result().getList().isEmpty())) {
            throw new IOException("已响应的站点没有匹配结果，其他站点超时，请重试");
        }
        results.sort(Comparator.comparingInt(hit -> candidates.indexOf(hit.site())));
        return results;
    }

    private static List<Site> ordered(Site home, List<Site> sites) {
        List<Site> direct = new ArrayList<>();
        List<Site> others = new ArrayList<>();
        List<Site> ordered = new ArrayList<>();
        for (Site site : sites) {
            if (site.equals(home) || site.isEmpty() || !site.isSearchable() || !WorkMatcher.eligible(site.getKey(), site.getName(), "")) continue;
            // Both built-ins mix index, cloud-drive and directly playable sites in the same configuration.
            boolean advertisedDirect = site.getName().contains("秒播") || site.getName().contains("直连");
            if (site.getType() <= 2 || advertisedDirect) direct.add(site);
            else others.add(site);
        }
        SiteHealthStore.sortSites(direct);
        SiteHealthStore.sortSites(others);
        int d = 0, o = 0;
        while (d < direct.size() || o < others.size()) {
            for (int i = 0; i < 2 && d < direct.size(); i++) ordered.add(direct.get(d++));
            if (o < others.size()) ordered.add(others.get(o++));
        }
        return ordered;
    }
}
