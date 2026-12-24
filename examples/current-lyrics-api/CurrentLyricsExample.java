import dev.gaboron.spw.api.CurrentLyrics;

/**
 * Minimal Current Lyrics API v1 example for in-JVM SPW plugins (JDK 17+).
 * Copy api/CurrentLyrics.java into src/main/java/dev/gaboron/spw/api/ and include the MIT license.
 */
public final class CurrentLyricsExample {
    private String lastSessionId = "";
    private long lastTrackRevision = -1;
    private long lastRevision = -1;
    private CurrentLyrics.Snapshot latest;

    public void poll() {
        CurrentLyrics.Snapshot snapshot = CurrentLyrics.read();
        if (snapshot == null) {
            clearLyrics("unavailable");
            return;
        }

        CurrentLyrics.Identity id = snapshot.identity();
        boolean sessionChanged = !id.sessionId().equals(lastSessionId);
        if (sessionChanged) {
            lastSessionId = id.sessionId();
            lastTrackRevision = -1;
            lastRevision = -1;
        }
        if (snapshot.revision() == lastRevision && id.trackRevision() == lastTrackRevision) {
            return;
        }

        lastTrackRevision = id.trackRevision();
        lastRevision = snapshot.revision();
        latest = snapshot;

        CurrentLyrics.Lyrics lyrics = snapshot.lyrics();
        // CurrentLyrics.Lyrics.available() is true for both "ready" and "empty".
        // Check status explicitly so empty/instrumental entries clear the previous song's lyrics.
        if (!lyrics.available() || !"ready".equals(lyrics.status())) {
            clearLyrics(lyrics.status());
            return;
        }

        String body = lyrics.ttml().isEmpty() ? lyrics.spl() : lyrics.ttml();
        long offsetMs = lyrics.offsetMs(); // Apply exactly once during rendering; positive delays lyrics.
        System.out.printf(
            "[ready] track=%s - %s format=%s len=%d offsetMs=%d updating=%s%n",
            snapshot.track().title(),
            snapshot.track().artist(),
            lyrics.format(),
            body.length(),
            offsetMs,
            lyrics.updating()
        );
    }

    public boolean openSearchForCurrent() {
        return CurrentLyrics.openSearch(latest);
    }

    public boolean rematchCurrent() {
        return CurrentLyrics.rematch(latest);
    }

    private void clearLyrics(String status) {
        latest = null;
        System.out.printf("[clear] status=%s%n", status);
    }

    public static void main(String[] args) {
        new CurrentLyricsExample().poll();
    }
}
