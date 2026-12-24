import dev.gaboron.spw.api.ExternalPlayback;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 在 SPW 音源插件内发布播放状态。示例用内存变量模拟播放器，不会发出声音。
 * 需要 JDK 17 或更高版本。复制 api/ExternalPlayback.java 时保留版权声明并附带 MIT 许可证。
 */
public final class ExternalPlaybackExample implements AutoCloseable {
    // 用一个后台线程按顺序处理控制命令和心跳，不要在这里执行耗时的网络下载。
    private final ScheduledExecutorService commands = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "example-player-commands");
        thread.setDaemon(true);
        return thread;
    });
    private final ExternalPlayback playback;
    // 这些值会被不同线程读取。真实插件应以播放器实际回报的进度与状态为准。
    private volatile ExternalPlayback.Track currentTrack;
    private volatile long positionMs;
    private volatile boolean playing;

    // providerId 标识整个音源，在同一个 SPW 进程中只注册一次。
    public ExternalPlaybackExample(String providerId) {
        // 队列能力可选。只需发布歌曲和进度时，可直接使用 new ExternalPlayback(providerId)。
        ExternalPlayback.Extras extras = new ExternalPlayback.Extras() {
            @Override public boolean queueAvailable() { return true; }
            @Override public String[][] queue(ExternalPlayback.Identity current) {
                // 每行依次是队列条目的令牌、曲名和歌手。这里只演示下一首歌。
                return new String[][] { { "101", "Next Song", "Example Artist" } };
            }
        };
        // 注册后，其他插件可以发现该音源。handleControl 接收它们发来的控制请求。
        this.playback = new ExternalPlayback(providerId, this::handleControl, extras);
    }

    private boolean handleControl(ExternalPlayback.Identity expected, String command, long value) {
        if (!Set.of("play", "pause", "seek").contains(command)) return false;
        // 回调执行时持有发布器的锁。先排队并立即返回，避免在锁内操作播放器。
        commands.execute(() -> applyControl(expected, command, value));
        return true; // 只表示已入队，实际结果由后续 publish 报告。
    }

    private void applyControl(ExternalPlayback.Identity expected, String command, long value) {
        // 用户可能在命令等待期间切歌。旧歌的跳转请求不能套到新歌上。
        if (!playback.isCurrent(expected)) return;
        switch (command) {
            case "play" -> playing = true;
            case "pause" -> playing = false;
            case "seek" -> positionMs = value;
            default -> {}
        }
        ExternalPlayback.Track track = currentTrack;
        if (track != null) {
            // 暂停时 active 仍为 true，歌词继续跟随本音源。seek 的目标位置以毫秒为单位。
            playback.publish(track, true, playing, positionMs, 80, 1.0, recordingIds(), "sequential");
        }
    }

    public void startTrack() {
        // 依次填写稳定的曲目 URI、歌名、歌手、专辑、封面地址和时长。180000 毫秒即 3 分钟。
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
        // 两个 true 分别表示选中本音源、正在播放。后面是进度、音量百分比、倍速、录音 ID 和顺序。
        playback.publish(track, true, true, 0L, 80, 1.0, recordingIds(), "sequential");

        // 这里直接使用示例歌词。异步下载时，在发起请求前保存身份，完成后仍传同一个 expected。
        ExternalPlayback.Identity expected = playback.identity();
        ExternalPlayback.Lyrics lrc = ExternalPlayback.Lyrics.lrc(
            "[00:01.000]第一句\n[00:04.000]第二句",
            0L
        );
        // 如果期间切了歌，发布器会拒绝旧身份，避免把上一首的歌词交给下一首。
        playback.publishLyrics(expected, lrc);

        // 示例只启动一次，每 2 秒续约。暂停期间也要保持心跳，两次更新间隔不要超过 5 秒。
        // 实际插件切歌时请复用定时任务，交还时取消，避免每首歌都启动一个新任务。
        commands.scheduleAtFixedRate(playback::touch, 2, 2, TimeUnit.SECONDS);
    }

    public void handBackPlayback() {
        playing = false;
        ExternalPlayback.Track track = currentTrack;
        if (track != null) {
            // 第一个 false 表示交还播放权，歌词组件可以重新跟随宿主。
            playback.publish(track, false, false, positionMs, 80, 1.0);
        }
    }

    private Map<String, String> recordingIds() {
        // 这里只是占位示例。没有可信的录音 ID 时返回 Map.of()，不要照搬这个值。
        return Map.of("spotifyId", "0123456789ABCDEFGHIJKL");
    }

    @Override
    public void close() {
        // 先停止后台任务，再交还播放权，最后从本进程的 JMX 服务注销音源。
        commands.shutdownNow();
        handBackPlayback();
        playback.close();
    }

    public static void main(String[] args) {
        // 退出 try 代码块会自动调用 close()。独立运行只演示注册和交还，通常来不及触发首次心跳。
        try (ExternalPlaybackExample example = new ExternalPlaybackExample("example.player")) {
            example.startTrack();
            System.out.println("Published identity: " + example.playback.identity());
        }
    }
}
