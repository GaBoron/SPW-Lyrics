import dev.gaboron.spw.api.CurrentLyrics;

/**
 * 在 SPW 插件内读取歌词。需要 JDK 17 或更高版本。
 * 将 api/CurrentLyrics.java 复制进插件项目，保留版权声明并附带 MIT 许可证。
 */
public final class CurrentLyricsExample {
    // 同一个实例要跨多次刷新保留，才能判断与上次相比发生了什么变化。
    private String lastSessionId = "";
    private long lastTrackRevision = -1;
    private long lastRevision = -1;
    private CurrentLyrics.Snapshot latest;

    // 把 poll 接到插件已有的刷新任务里。单次调用只读取一份快照。
    public void poll() {
        CurrentLyrics.Snapshot snapshot = CurrentLyrics.read();
        // 独立运行或 Lyrics 未启用时，当前 JVM 里找不到可用端点。
        if (snapshot == null) {
            clearLyrics("unavailable");
            return;
        }

        CurrentLyrics.Identity id = snapshot.identity();
        boolean sessionChanged = !id.sessionId().equals(lastSessionId);
        // 插件重新启用后，新的序号可能和上次一样，先忘掉旧记录。
        if (sessionChanged) {
            lastSessionId = id.sessionId();
            lastTrackRevision = -1;
            lastRevision = -1;
        }
        // 切歌和同一首歌换歌词都需要刷新，两个序号都没变才跳过。
        boolean sameTrack = id.trackRevision() == lastTrackRevision;
        boolean sameSnapshot = snapshot.revision() == lastRevision;
        if (sameTrack && sameSnapshot) {
            return;
        }

        lastTrackRevision = id.trackRevision();
        lastRevision = snapshot.revision();
        latest = snapshot;

        CurrentLyrics.Lyrics lyrics = snapshot.lyrics();
        // empty 也可能返回 available=true，例如明确标记的纯音乐。
        // 只有 ready 才能展示正文；加载中、无歌词等状态都要清除上一首的内容。
        if (!lyrics.available() || !"ready".equals(lyrics.status())) {
            clearLyrics(lyrics.status());
            return;
        }

        // 优先使用原始 TTML。只想分行显示时，也可以直接遍历 lyrics.lines()。
        String body = lyrics.ttml().isEmpty() ? lyrics.spl() : lyrics.ttml();
        long offsetMs = lyrics.offsetMs(); // 正值表示延后显示，渲染时只应用一次。
        // 示例只打印摘要。接入界面时，在这里把正文和偏移一起交给显示组件。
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

    // 搜索按钮使用界面对应的快照，避免切歌后误操作下一首。返回 true 表示请求已入队。
    public boolean openSearchForCurrent() {
        return CurrentLyrics.openSearch(latest);
    }

    // 仅在用户确认恢复自动匹配时调用。这会清除本曲的手动或本地覆盖。
    public boolean rematchCurrent() {
        return CurrentLyrics.rematch(latest);
    }

    private void clearLyrics(String status) {
        // 同时丢弃按钮使用的旧快照。实际插件还应在这里清空界面。
        latest = null;
        System.out.printf("[clear] status=%s%n", status);
    }

    public static void main(String[] args) {
        // 独立运行通常会看到 [clear] status=unavailable。读取真实歌曲要在 SPW 进程内运行。
        new CurrentLyricsExample().poll();
    }
}
