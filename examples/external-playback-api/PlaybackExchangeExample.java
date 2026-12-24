import dev.gaboron.spw.api.ExternalPlayback;
import dev.gaboron.spw.api.ExternalPlayback.ExchangeMBean;
import dev.gaboron.spw.api.ExternalPlayback.Identity;
import dev.gaboron.spw.api.ExternalPlayback.Lyrics;
import java.lang.management.ManagementFactory;
import java.util.Map;
import javax.management.JMX;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;

/** 在同一个 JVM 内模拟音源和调用方。所有命令只发给本示例，不控制 SPW。 */
public final class PlaybackExchangeExample {
    // 音源端：提供一条后续歌曲和一帧模拟频谱。实际接入时返回已准备好的数据。
    static class Extras implements ExternalPlayback.Extras {
        public boolean queueAvailable() { return true; }
        public boolean spectrumAvailable() { return true; }

        public String[][] queue(Identity current) {
            return new String[][] { {"101", "下一首", "示例歌手"} };
        }

        public Object[] spectrum(Identity current) {
            float[] bins = new float[16];
            bins[2] = 0.5f;
            return new Object[] { 48000, bins }; // 采样率（Hz）、线性 FFT 幅值
        }
    }

    public static void main(String[] args) throws Exception {
        // 只记录命令，便于核对参数。真实播放器的控制回调见 ExternalPlaybackExample。
        ExternalPlayback.Controls log = (id, command, value) -> {
            System.out.println("收到命令 " + command + " " + value);
            return true;
        };
        try (var source = new ExternalPlayback("example.exchange", log, new Extras())) {
            var track = new ExternalPlayback.Track("urn:demo:1", "示例曲目", "歌手", "", "", 60000);
            source.publish(track, true, true, 0, 80, 1.0, Map.of(), "sequential");
            source.setSourceLyrics(Lyrics.lrc("[00:01.000]音源原文", 0));
            source.touch(); // 短示例只续约一次。长期播放需要定时续约。

            // 调用方按名称发现端点。限定示例音源，避免向其他播放器发命令。
            var name = new ObjectName("dev.gaboron.spw:type=ExternalPlayback,version=1,provider="
                + ObjectName.quote("example.exchange"));
            connect(name);
        }
    }

    static void connect(ObjectName endpoint) {
        var server = ManagementFactory.getPlatformMBeanServer();
        var api = JMX.newMBeanProxy(server, endpoint, ExchangeMBean.class);
        if (api.getProtocolVersion() != 1) return;

        var song = api.getSnapshot();
        if (!Boolean.TRUE.equals(song.get("active"))) return;
        System.out.println("当前曲目 " + song.get("title"));
        // 三个值必须来自同一份快照。切歌后重新读取，不能复用上一首的身份。
        String session = (String) song.get("sessionId");
        long rev = (Long) song.get("trackRevision");
        String uri = (String) song.get("uri");

        show("音源原文", api.getSourceLyrics());
        String ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml"><body><div>
              <p begin="00:00:01.000" end="00:00:03.000">匹配结果</p>
            </div></body></tt>
            """;
        // 提交匹配结果，同时提供 SPL 回退。最后一个参数是毫秒偏移。
        if (!api.submitLyrics(session, rev, uri, "ttml", ttml, "[00:01.000]匹配结果", 0)) return;
        show("匹配后", api.getLyrics());
        if (!api.clearLyrics(session, rev, uri)) return;
        show("撤回后", api.getLyrics()); // 回到音源原文

        if (Boolean.TRUE.equals(song.get("spectrumAvailable"))) {
            Object[] frame = api.spectrum(session, rev, uri);
            if (frame != null) {
                float[] bins = (float[]) frame[1];
                System.out.println(frame[0] + " Hz，频谱点数 " + bins.length);
            }
        }

        // 以下各行是独立的调用示范。真实按钮每次只发一条命令，返回 false 表示未接受。
        api.control(session, rev, uri, "pause", 0);
        api.control(session, rev, uri, "play", 0);
        api.control(session, rev, uri, "seek", 15000); // 15 秒
        api.control(session, rev, uri, "volume", 60);  // 60%
        api.control(session, rev, uri, "mode", 3);     // 随机
        if (Boolean.TRUE.equals(song.get("queueAvailable"))) {
            String[][] rows = api.queue(session, rev, uri);
            if (rows != null && rows.length > 0) {
                long token = Long.parseLong(rows[0][0]); // 用队列令牌，不能用行号
                api.control(session, rev, uri, "queue", token);
            }
        }
        api.control(session, rev, uri, "previous", 0);
        api.control(session, rev, uri, "next", 0);
    }

    static void show(String label, CompositeData lyrics) {
        System.out.println(label + "：" + (lyrics == null ? "暂无歌词" : lyrics.get("content")));
    }
}
