package com.fongmi.android.tv.player;

import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

import androidx.media3.common.MediaMetadata;

import com.github.catvod.crawler.SpiderDebug;

import java.util.EnumMap;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

public final class PlaybackTrace {

    public static final String NONE = "none";

    private static final AtomicLong SEQUENCE = new AtomicLong();
    private final PlaybackDiagnosticSession diagnostics = new PlaybackDiagnosticSession();
    private final EnumMap<Stage, Long> stageTimes = new EnumMap<>(Stage.class);
    private String traceId = "";
    private long startedAtMs = -1;
    private long lastStageAtMs = -1;

    public enum Stage {
        REQUEST("request"),
        PARSE_COMPLETE("parse-complete"),
        PREPARE("prepare"),
        TRACKS("tracks"),
        READY("ready"),
        FIRST_FRAME("first-frame"),
        AUDIO_PLAYABLE("audio-playable");

        private final String label;

        Stage(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public synchronized String begin() {
        return begin(SystemClock.elapsedRealtime());
    }

    synchronized String begin(long elapsedRealtimeMs) {
        traceId = createId(elapsedRealtimeMs, SEQUENCE.incrementAndGet());
        startedAtMs = Math.max(0, elapsedRealtimeMs);
        lastStageAtMs = startedAtMs;
        stageTimes.clear();
        diagnostics.begin(traceId, startedAtMs);
        return traceId;
    }

    public synchronized String ensure() {
        return traceId.isEmpty() ? begin() : traceId;
    }

    synchronized String ensure(long elapsedRealtimeMs) {
        return traceId.isEmpty() ? begin(elapsedRealtimeMs) : traceId;
    }

    public synchronized String current() {
        return normalize(traceId);
    }

    public synchronized void clear() {
        diagnostics.end("controller-cleared");
        traceId = "";
        startedAtMs = -1;
        lastStageAtMs = -1;
        stageTimes.clear();
    }

    public boolean mark(Stage stage, String detail) {
        return mark(stage, SystemClock.elapsedRealtime(), detail);
    }

    synchronized boolean mark(Stage stage, long elapsedRealtimeMs, String detail) {
        if (traceId.isEmpty() || stage == null) return false;
        // Repeated PREPARE is a new diagnostic attempt; preserve the original startup timer semantics.
        if (!stageTimes.containsKey(stage) || stage == Stage.PREPARE) diagnostics.stage(stage.label(), detail, elapsedRealtimeMs);
        if (stageTimes.containsKey(stage)) return false;
        long now = Math.max(startedAtMs, elapsedRealtimeMs);
        long elapsedMs = Math.max(0, now - startedAtMs);
        long deltaMs = Math.max(0, now - lastStageAtMs);
        stageTimes.put(stage, now);
        lastStageAtMs = Math.max(lastStageAtMs, now);
        String suffix = detail == null || detail.isBlank() ? "" : " " + detail;
        log("playback-stage", traceId, "stage=%s elapsed=%dms delta=%dms%s", stage.label(), elapsedMs, deltaMs, suffix);
        return true;
    }

    synchronized long stageElapsedMs(Stage stage) {
        Long time = stageTimes.get(stage);
        return time == null || startedAtMs < 0 ? -1 : Math.max(0, time - startedAtMs);
    }

    synchronized boolean hasStage(Stage stage) {
        return stageTimes.containsKey(stage);
    }

    private static final String REQUEST_ID = "tvpro.request";

    public static String newRequestId() {
        return createId(SystemClock.elapsedRealtime(), SEQUENCE.incrementAndGet());
    }

    public static MediaMetadata forRequest(MediaMetadata metadata, String rid) {
        Bundle extras = metadata.extras == null ? new Bundle() : new Bundle(metadata.extras);
        extras.putString(REQUEST_ID, rid);
        return metadata.buildUpon().setExtras(extras).build();
    }

    static String requestId(MediaMetadata metadata) {
        return metadata == null || metadata.extras == null ? null : metadata.extras.getString(REQUEST_ID);
    }

    /** Only opaque, app-generated request IDs and fixed stage labels are logged. */
    public static void perf(String rid, String stage) {
        if (rid == null || rid.isEmpty() || rid.length() > 96) return;
        Log.i("tvpro-perf", "rid=" + rid + " stage=" + stage + " elapsedRealtimeMs=" + SystemClock.elapsedRealtime());
    }

    public static String normalize(String traceId) {
        return isValid(traceId) ? traceId : NONE;
    }

    public static void log(String tag, String traceId, String format, Object... args) {
        if (!SpiderDebug.isEnabled()) return;
        Object[] values = new Object[(args == null ? 0 : args.length) + 1];
        values[0] = normalize(traceId);
        if (args != null && args.length > 0) System.arraycopy(args, 0, values, 1, args.length);
        SpiderDebug.log(tag, "trace=%s " + format, values);
    }

    static String createId(long elapsedRealtimeMs, long sequence) {
        long time = Math.max(0, elapsedRealtimeMs);
        long count = Math.max(1, sequence);
        return "p-" + Long.toString(time, 36).toLowerCase(Locale.US) + "-" + Long.toString(count, 36).toLowerCase(Locale.US);
    }

    private static boolean isValid(String value) {
        if (value == null || !value.startsWith("p-") || value.length() < 5) return false;
        int separator = value.indexOf('-', 2);
        if (separator <= 2 || separator >= value.length() - 1) return false;
        return isBase36(value, 2, separator) && isBase36(value, separator + 1, value.length());
    }

    private static boolean isBase36(String value, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = value.charAt(i);
            if (c >= '0' && c <= '9') continue;
            if (c >= 'a' && c <= 'z') continue;
            return false;
        }
        return true;
    }
}
