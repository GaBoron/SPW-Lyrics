/* SPDX-License-Identifier: MIT
 * Copyright (c) 2026 GaBoron
 */
package dev.gaboron.spw.api;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;

/** Optional SPW Lyrics client. Requires Java 17; it neither caches lyrics nor loads plugin classes. */
public final class CurrentLyrics {
    private static final MBeanServer SERVER = ManagementFactory.getPlatformMBeanServer();
    private static final ObjectName NAME = name();

    private CurrentLyrics() {}

    public record Identity(String sessionId, long trackRevision, String trackKey) {}

    public record Track(String id, String path, String title, String artist, String album, long durationMs,
        String playbackProvider, String playbackUri, String playbackSessionId, long playbackTrackRevision,
        String playbackObjectName) {}

    /** Structured lyric line with separated translation and romanization (timestamps unshifted, -1 when unknown). */
    public record Line(long startMs, long endMs, String text, String translation, String romanization,
        boolean background, String agent) {}

    /** TTML, SPL and structured lines have no per-track API offset applied. Apply offsetMs once while rendering. */
    public record Lyrics(String origin, String source, String sourceName, String format, String ttml, String spl,
        long offsetMs, long trackOffsetMs, long sourceOffsetMs, String status, boolean updating, List<Line> lines) {
        public Lyrics(String origin, String source, String sourceName, String format, String ttml, String spl,
            long offsetMs, long trackOffsetMs, long sourceOffsetMs, String status, boolean updating) {
            this(origin, source, sourceName, format, ttml, spl, offsetMs, trackOffsetMs, sourceOffsetMs,
                status, updating, List.of());
        }
        public boolean available() { return status.equals("ready") || status.equals("empty"); }
    }

    /** Optional chorus (highlight) time range in milliseconds (-1 when unavailable). */
    public record Chorus(long startMs, long endMs, String source) {
        public boolean available() { return startMs >= 0 && endMs > startMs; }
    }

    public record Snapshot(Identity identity, long revision, Track track, Lyrics lyrics, long updatedAtNanos, Chorus chorus) {
        public Snapshot(Identity identity, long revision, Track track, Lyrics lyrics, long updatedAtNanos) {
            this(identity, revision, track, lyrics, updatedAtNanos, new Chorus(-1, -1, ""));
        }
    }

    /** Null means no active endpoint/current song or an inconsistent read. Discard any older result. */
    public static Snapshot read() {
        try {
            if (!Integer.valueOf(1).equals(SERVER.getAttribute(NAME, "ProtocolVersion")) ||
                !Boolean.TRUE.equals(SERVER.getAttribute(NAME, "Active"))) return null;
            Object raw = SERVER.getAttribute(NAME, "Snapshot");
            if (!(raw instanceof CompositeData data)) return null;
            Identity identity = new Identity(text(data, "sessionId"), number(data, "trackRevision"), text(data, "trackKey"));
            if (identity.sessionId().isEmpty() || identity.trackRevision() <= 0 || identity.trackKey().isEmpty() ||
                !identity.sessionId().equals(SERVER.getAttribute(NAME, "SessionId")) ||
                !Boolean.TRUE.equals(SERVER.getAttribute(NAME, "Active"))) return null;
            Track track = new Track(text(data, "trackId"), text(data, "path"), text(data, "title"), text(data, "artist"),
                text(data, "album"), number(data, "durationMs"), text(data, "playbackProvider"), text(data, "playbackUri"),
                text(data, "playbackSessionId"), number(data, "playbackTrackRevision"), text(data, "playbackObjectName"));
            Lyrics lyrics = new Lyrics(text(data, "origin"), text(data, "source"), text(data, "sourceName"),
                text(data, "format"), text(data, "ttml"), text(data, "spl"), number(data, "offsetMs"),
                number(data, "trackOffsetMs"), number(data, "sourceOffsetMs"), text(data, "status"),
                Boolean.TRUE.equals(data.get("updating")), lines(data));
            Chorus chorus = new Chorus(number(data, "chorusStartMs", -1), number(data, "chorusEndMs", -1), text(data, "chorusSource"));
            return new Snapshot(identity, number(data, "revision"), track, lyrics, number(data, "updatedAtNanos"), chorus);
        } catch (Exception | LinkageError unavailable) {
            return null;
        }
    }

    /** True means queued. The endpoint rechecks song identity before performing the action. */
    public static boolean openSearch(Snapshot expected) { return invoke("openSearch", expected); }

    /** Clears this song's manual/local override and restarts automatic matching. */
    public static boolean rematch(Snapshot expected) { return invoke("rematch", expected); }

    private static boolean invoke(String operation, Snapshot expected) {
        if (expected == null || expected.identity() == null) return false;
        Identity id = expected.identity();
        try {
            return Boolean.TRUE.equals(SERVER.invoke(NAME, operation,
                new Object[] { id.sessionId(), id.trackRevision(), id.trackKey() },
                new String[] { "java.lang.String", "long", "java.lang.String" }));
        } catch (Exception | LinkageError unavailable) {
            return false;
        }
    }

    private static List<Line> lines(CompositeData data) {
        if (!data.containsKey("lines") || !(data.get("lines") instanceof Object[] rawLines)) return List.of();
        List<Line> result = new ArrayList<>(rawLines.length);
        for (Object item : rawLines) {
            if (!(item instanceof CompositeData row)) continue;
            result.add(new Line(number(row, "startMs"), number(row, "endMs"), text(row, "text"),
                text(row, "translation"), text(row, "romanization"), Boolean.TRUE.equals(row.get("background")),
                text(row, "agent")));
        }
        return List.copyOf(result);
    }

    private static String text(CompositeData data, String key) {
        return data.containsKey(key) && data.get(key) instanceof String value ? value : "";
    }

    private static long number(CompositeData data, String key) {
        return number(data, key, 0);
    }

    private static long number(CompositeData data, String key, long fallback) {
        return data.containsKey(key) && data.get(key) instanceof Number value ? value.longValue() : fallback;
    }

    private static ObjectName name() {
        try { return new ObjectName("dev.gaboron.spw:type=Lyrics,version=1"); }
        catch (javax.management.MalformedObjectNameException impossible) { throw new ExceptionInInitializerError(impossible); }
    }
}
