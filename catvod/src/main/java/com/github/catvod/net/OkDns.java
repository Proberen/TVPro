package com.github.catvod.net;

import android.os.SystemClock;

import androidx.annotation.NonNull;

import com.github.catvod.bean.Doh;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Util;

import java.io.File;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import okhttp3.Cache;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.dnsoverhttps.DnsOverHttps;

public class OkDns implements Dns {

    private static final long CACHE_TTL_MS = TimeUnit.SECONDS.toMillis(90);
    private static final int MAX_CACHE_SIZE = 512;

    private static final class CachedDns {
        final List<InetAddress> addresses;
        final long expiresAt;

        CachedDns(List<InetAddress> addresses, long expiresAt) {
            this.addresses = addresses;
            this.expiresAt = expiresAt;
        }
    }

    private final ConcurrentHashMap<String, String> map;
    private final ConcurrentHashMap<String, CachedDns> lookupCache;
    private volatile Supplier<Doh> supplier;
    private volatile DnsOverHttps doh;

    public OkDns() {
        this.map = new ConcurrentHashMap<>();
        this.lookupCache = new ConcurrentHashMap<>();
    }

    public synchronized void setDoh(Doh item) {
        HttpUrl url = item == null ? null : HttpUrl.parse(item.getUrl());
        if (url == null) {
            this.doh = null;
        } else {
            OkHttpClient.Builder dohClient = new OkHttpClient.Builder()
                    .connectTimeout(3, TimeUnit.SECONDS)
                    .readTimeout(3, TimeUnit.SECONDS)
                    .callTimeout(4, TimeUnit.SECONDS);
            try {
                File cacheDir = new File(Path.cache(), "doh");
                dohClient.cache(new Cache(cacheDir, 2L * 1024 * 1024));
            } catch (Throwable ignored) {
            }
            this.doh = new DnsOverHttps.Builder()
                    .client(dohClient.build())
                    .url(url)
                    .bootstrapDnsHosts(item.getHosts())
                    .build();
        }
        this.supplier = null;
        this.lookupCache.clear();
    }

    public synchronized void setDoh(Supplier<Doh> supplier) {
        this.supplier = supplier;
    }

    public void clear() {
        map.clear();
        lookupCache.clear();
    }

    public void addAll(List<String> hosts) {
        map.putAll(hosts.stream().filter(Objects::nonNull).map(host -> host.split("=", 2)).filter(splits -> splits.length == 2).collect(Collectors.toMap(s -> s[0].trim(), s -> s[1].trim(), (oldHost, newHost) -> newHost)));
        lookupCache.clear();
    }

    private String get(String hostname) {
        if (map.isEmpty()) return hostname;
        String target = map.get(hostname);
        if (target != null) return target;
        for (Map.Entry<String, String> entry : map.entrySet()) if (Util.containOrMatch(hostname, entry.getKey())) return entry.getValue();
        return hostname;
    }

    @NonNull
    @Override
    public List<InetAddress> lookup(@NonNull String hostname) throws UnknownHostException {
        Supplier<Doh> supplier = this.supplier;
        if (supplier != null) initDoh(supplier);
        String resolvedHost = get(hostname);
        long now = SystemClock.elapsedRealtime();
        CachedDns cached = lookupCache.get(resolvedHost);
        if (cached != null && now < cached.expiresAt) {
            return cached.addresses;
        }
        List<InetAddress> result = (doh != null ? doh : Dns.SYSTEM).lookup(resolvedHost);
        if (result != null && !result.isEmpty()) {
            if (lookupCache.size() >= MAX_CACHE_SIZE) lookupCache.clear();
            lookupCache.put(resolvedHost, new CachedDns(result, now + CACHE_TTL_MS));
        }
        return result;
    }

    private synchronized void initDoh(Supplier<Doh> supplier) {
        if (supplier != this.supplier) return;
        setDoh(supplier.get());
    }
}
