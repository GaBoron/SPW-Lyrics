import dev.gaboron.spw.api.ExternalPlayback;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Minimal External Playback API v1 example for in-JVM audio source plugins (JDK 17+).
 * Copy api/ExternalPlayback.java into src/main/java/dev/gaboron/spw/api/ and include the MIT license.
 */
public final class ExternalPlaybackExample implements AutoCloseable {
    private final ScheduledExecutorService commands = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "example-player-commands");
        thread.setDaemon(true);
        return thread;
    });
    private final ExternalPlayback playback;
    private volatile ExternalPlayback.Track currentTrack;
    private volatile long positionMs;
    private volatile boolean playing;

    public ExternalPlaybackExample(String providerId) {
        ExternalPlayback.Extras extras = new ExternalPlayback.Extras() {
            @Override public boolean queueAvailable() { return true; }
            @Override public String[][] queue(ExternalPlayback.Identity current) {
                return new String[][] { { "101", "Next Song", "Example Artist" } };
            }
        };
        this.playback = new ExternalPlayback(providerId, this::handleControl, extras);
    }

    private boolean handleControl(ExternalPlayback.Identity expected, String command, long value) {
        if (!Set.of("play", "pause", "seek").contains(command)) return false;
        // Controls run under the publisher lock; enqueue and recheck identity before mutating the player.
        commands.execute(() -> {
            if (!playback.isCurrent(expected)) return;
            switch (command) {
                case "play" -> playing = true;
                case "pause" -> playing = false;
                case "seek" -> positionMs = value;
                default -> {}
            }
            ExternalPlayback.Track track = currentTrack;
            if (track != null) {
                playback.publish(track, true, playing, positionMs, 80, 1.0, recordingIds(), "sequential");
            }
        });
        return true;
    }

    public void startTrack() {
        ExternalPlayback.Track track = new ExternalPlayback.Track(
            "urn:example:track:123",
            "示例歌曲",
            "示例歌手",
            "示例专辑",
            "",
            180_000L
        );
        currentTrack = track;
        positionMs = 0L;
        playing = true;
        playback.publish(track, true, true, 0L, 80, 1.0, recordingIds(), "sequential");

        // Guard asynchronous lyric fetches with the captured item identity.
        ExternalPlayback.Identity expected = playback.identity();
        ExternalPlayback.Lyrics lrc = ExternalPlayback.Lyrics.lrc(
            "[00:01.000]第一句\n[00:04.000]第二句",
            0L
        );
        playback.publishLyrics(expected, lrc);

        // Call touch() every <= 5s (even while paused) to keep the 15s lease alive.
        commands.scheduleAtFixedRate(playback::touch, 2, 2, TimeUnit.SECONDS);
    }

    public void handBackPlayback() {
        playing = false;
        ExternalPlayback.Track track = currentTrack;
        if (track != null) {
            playback.publish(track, false, false, positionMs, 80, 1.0);
        }
    }

    private Map<String, String> recordingIds() {
        return Map.of("spotifyId", "0123456789ABCDEFGHIJKL");
    }

    @Override
    public void close() {
        commands.shutdownNow();
        handBackPlayback();
        playback.close();
    }

    public static void main(String[] args) {
        try (ExternalPlaybackExample example = new ExternalPlaybackExample("example.player")) {
            example.startTrack();
            System.out.println("Published identity: " + example.playback.identity());
        }
    }
}
