package vip.mystery0.spw.navidrome;

import vip.mystery0.spw.navidrome.host.HostAdapter;
import vip.mystery0.spw.navidrome.model.Models.Song;
import vip.mystery0.spw.navidrome.stream.LoopbackServer;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** 宿主升级导致安装失败时，浏览可用，播放请求不得进入原生队列。 */
final class PlaybackReadinessTest {
    private static final class Host implements HostAdapter {
        int attempts;
        int submissions;

        @Override
        public void check() {}

        @Override
        public void ensureInterceptor() throws ReflectiveOperationException {
            if (++attempts == 1) {
                throw new ReflectiveOperationException("Synthetic binding failure");
            }
        }

        @Override
        public void play(List<Song> songs, int index, String identity, LoopbackServer streams) {
            submissions++;
        }

        @Override
        public void detach() {}

        @Override
        public void close() {}
    }

    static void run() throws Exception {
        Host host = new Host();
        var root = Files.createTempDirectory("navidrome-playback-readiness-");
        try (MockServer upstream = new MockServer();
                AppSession session = new AppSession(host, root)) {
            connect(session, upstream);
            for (int i = 0; i < 2; i++) {
                String message = play(session);
                if (!message.startsWith("原生播放不可用") || !message.contains("重新连接")) {
                    throw new AssertionError("Missing actionable playback error");
                }
            }
            if (!session.connected() || host.attempts != 1 || host.submissions != 0) {
                throw new AssertionError("Failed binding must leave a browse-only session");
            }
            connect(session, upstream);
            if (!play(session).startsWith("已提交") || host.attempts != 2 || host.submissions != 1) {
                throw new AssertionError("Reconnect must enable a single queue submission");
            }
        } finally {
            Files.delete(root);
        }
        System.out.println("PASS playback blocked on failed interceptor and restored on reconnect");
    }

    private static void connect(AppSession session, MockServer upstream) throws Exception {
        var connected = new CompletableFuture<String>();
        session.connect(
                upstream.address(),
                "user",
                "synthetic".toCharArray(),
                true,
                connected::complete,
                error -> connected.completeExceptionally(new AssertionError(error)));
        connected.get(5, TimeUnit.SECONDS);
    }

    private static String play(AppSession session) throws Exception {
        var result = new CompletableFuture<String>();
        session.play(
                List.of(new Song("test", "Title", "Artist", "Album", 1000, "")),
                0,
                message -> {
                    if (!message.startsWith("正在")) {
                        result.complete(message);
                    }
                });
        return result.get(5, TimeUnit.SECONDS);
    }
}
