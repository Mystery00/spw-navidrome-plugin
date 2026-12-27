package vip.mystery0.spw.navidrome;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.SwingUtilities;
import vip.mystery0.spw.navidrome.host.HostAdapter;
import vip.mystery0.spw.navidrome.model.Models;
import vip.mystery0.spw.navidrome.net.SubsonicClient;
import vip.mystery0.spw.navidrome.stream.LoopbackServer;
import vip.mystery0.spw.navidrome.stream.AudioCache;

/** 使用本机模拟服务器验证浏览协议、封面账户隔离和播放状态通知。 */
final class LibraryBrowsingTest {
    static void run() throws Exception {
        cacheAccounting();
        disconnectDuringHostCall();
        try (var server = new MockServer();
                var client =
                        new SubsonicClient(
                                server.address(), "listener", "test".toCharArray(), true)) {
            server.mode = "browse";
            check(
                    java.util.Arrays.stream(Models.AlbumOrder.values())
                            .map(Models.AlbumOrder::type)
                            .toList()
                            .equals(
                                    List.of(
                                            "newest",
                                            "recent",
                                            "frequent",
                                            "alphabeticalByName",
                                            "random")),
                    "Album sort protocol values");
            for (var order : Models.AlbumOrder.values()) {
                check(
                        client.albums(order.type(), 50).getFirst().id().equals("album-uuid"),
                        "Album page");
                check(
                        server.query.get("type").equals(order.type())
                                && server.query.get("offset").equals("50"),
                        "Requested album order and offset");
            }
            var artists = client.artists();
            check(
                    artists.equals(
                            List.of(
                                    new Models.Artist("a1", "甲", 3, "art/1"),
                                    new Models.Artist("a2", "乙", 0, ""))),
                    "Artist indexes preserve server order");
            check(
                    client.artistAlbums("id /中文").getFirst().id().equals("album-uuid")
                            && server.query.get("id").equals("id /中文"),
                    "Artist albums and opaque ID");
            var starred = client.starred();
            check(
                    starred.albums().getFirst().id().equals("album-uuid")
                            && starred.songs().getFirst().id().equals("s2"),
                    "Mixed starred results");
            var combined = client.searchAll("专辑 / song", 0, 12);
            check(
                    combined.albums().size() == 1
                            && combined.songs().size() == 1
                            && server.query.get("albumCount").equals("12")
                            && server.query.get("artistCount").equals("0"),
                    "First combined search page");
            check(
                    client.searchAll("专辑 / song", 50, 0).albums().isEmpty()
                            && server.query.get("songOffset").equals("50")
                            && server.query.get("songCount").equals("50"),
                    "Next page loads songs only");
            check(
                    client.playlists().getFirst().artist().equals("owner"),
                    "Playlist owner displayed");
            exerciseSessionAndCovers(server, client);
        }
        System.out.println("PASS library browsing, scoped covers and playback state");
    }

    private static void cacheAccounting() throws Exception {
        var dir = Files.createTempDirectory("navidrome-size");
        try (var cache = new AudioCache(dir, 10)) {
            for (int length : new int[] {3, 4}) {
                try (var writer = cache.begin("track", 200, "audio/mpeg", null, true, length)) {
                    writer.write(new byte[length], 0, length);
                    writer.commit();
                }
                check(cache.size() == length, "Replacement counts committed bytes only");
            }
            try (var pending = cache.begin("other", 200, "audio/mpeg", null, true, 5)) {
                check(cache.size() == 9, "Cache includes disk reservations");
                cache.clear();
                check(cache.size() == 5, "Clear retains only outstanding reservations");
                pending.write(new byte[5], 0, 5);
                pending.commit();
                check(
                        cache.size() == 0 && cache.get("other") == null,
                        "Old write cannot reappear after clear");
            }
        } finally {
            Files.delete(dir);
        }
    }

    private static void disconnectDuringHostCall() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cleanup = new CountDownLatch(1);
        var oldServer = new AtomicReference<LoopbackServer>();
        var oldRoute = new AtomicReference<String>();
        var host =
                new HostAdapter() {
                    public void check() {}

                    public void detach() {}

                    public void close() {
                        cleanup.countDown();
                    }

                    public void play(
                            List<Models.Song> songs,
                            int index,
                            String identity,
                            LoopbackServer streams)
                            throws Exception {
                        oldServer.set(streams);
                        oldRoute.set(streams.url(songs.get(index).id()));
                        entered.countDown();
                        release.await(8, TimeUnit.SECONDS);
                    }
                };
        var root = Files.createTempDirectory("navidrome-disconnect");
        try (var server = new MockServer();
                var session = new AppSession(host, root)) {
            var connected = new CountDownLatch(1);
            session.connect(
                    server.address(),
                    "listener",
                    "test".toCharArray(),
                    true,
                    s -> connected.countDown(),
                    s -> {
                        throw new AssertionError(s);
                    });
            check(connected.await(4, TimeUnit.SECONDS), "Connected for disconnect test");
            session.play(List.of(new Models.Song("s", "", "", "", 0, "")), 0, s -> {});
            check(entered.await(4, TimeUnit.SECONDS), "Host call entered");
            try {
                var url = java.net.URI.create(oldRoute.get()).toURL();
                try (var input = url.openStream()) {
                    check(
                            input.readAllBytes().length == server.audio.length,
                            "Origin served audio");
                }
                var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (session.cacheBytes() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
                check(session.cacheBytes() > 0, "Audio cached");
                var returned = new CountDownLatch(1);
                SwingUtilities.invokeLater(
                        () -> {
                            session.disconnect();
                            returned.countDown();
                        });
                check(
                        returned.await(2, TimeUnit.SECONDS),
                        "Disconnect on EDT waited for in-flight native play");
                check(
                        oldServer.get().owns(oldRoute.get()),
                        "Detach can still identify the old stream");
                var connection = (java.net.HttpURLConnection) url.openConnection();
                try {
                    connection.setReadTimeout(2000);
                    check(
                            connection.getResponseCode() == 410,
                            "Cached session route must be revoked before detach");
                } finally {
                    connection.disconnect();
                }
            } finally {
                release.countDown();
            }
        } finally {
            // 宿主关闭任务排在断开及清缓存之后，再验证缓存目录确实为空。
            check(cleanup.await(5, TimeUnit.SECONDS), "Background disconnect did not finish");
            Files.delete(root);
        }
    }

    private static void exerciseSessionAndCovers(MockServer server, SubsonicClient client)
            throws Exception {
        var query = new AtomicReference<String>();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        server.server.createContext(
                "/navidrome/rest/getCoverArt",
                exchange -> {
                    try (exchange) {
                        String raw = exchange.getRequestURI().getRawQuery();
                        query.set(raw);
                        if (raw.contains("id=slow")) {
                            entered.countDown();
                            try {
                                release.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException error) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        byte[] payload = new byte[raw.contains("id=large") ? 1024 * 1024 + 1 : 3];
                        exchange.getResponseHeaders()
                                .set(
                                        "Content-Type",
                                        raw.contains("id=bad") ? "text/html" : "image/png");
                        exchange.sendResponseHeaders(200, payload.length);
                        exchange.getResponseBody().write(payload);
                    }
                });
        check(
                client.cover("small", 96).length == 3 && query.get().contains("size=96"),
                "Thumbnail pixels");
        for (String id : List.of("large", "bad")) {
            try {
                client.cover(id, 300);
                throw new AssertionError("Accepted invalid thumbnail: " + id);
            } catch (SubsonicClient.ApiException expected) {
                // 低分辨率封面须校验 MIME 及独立下载上限。
            }
        }

        var snapshot = new AtomicReference<HostAdapter.PlaybackSnapshot>();
        var queued = new CountDownLatch(1);
        var route = new AtomicReference<String>();
        var unblockHost = new CountDownLatch(1);
        var plays = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var host =
                new HostAdapter() {
                    public void check() {}

                    public void detach() throws Exception {
                        if (!unblockHost.await(5, TimeUnit.SECONDS))
                            throw new AssertionError("Host worker blocked");
                    }

                    public void close() {}

                    public void play(
                            List<Models.Song> songs,
                            int index,
                            String identity,
                            LoopbackServer streams) {
                        plays.add(songs.get(index).id());
                        route.set(streams.url(songs.get(index).id()));
                        snapshot.set(new PlaybackSnapshot(route.get(), this, true, 100));
                        queued.countDown();
                    }

                    public PlaybackSnapshot playbackSnapshot() {
                        return snapshot.get();
                    }
                };
        var dir = Files.createTempDirectory("navidrome-library");
        try (var session = new AppSession(host, dir)) {
            var connected = new CountDownLatch(1);
            var states = new LinkedBlockingQueue<String>();
            session.connect(
                    server.address(),
                    "listener",
                    "test".toCharArray(),
                    true,
                    s -> connected.countDown(),
                    s -> {
                        throw new AssertionError(s);
                    });
            check(connected.await(4, TimeUnit.SECONDS), "Connected");
            session.onPlaybackState(
                    state ->
                            states.add(
                                    !SwingUtilities.isEventDispatchThread()
                                            ? "wrong-thread"
                                            : state == null
                                                    ? "empty"
                                                    : state.songId() + state.playing()));
            SwingUtilities.invokeAndWait(() -> {});
            states.clear();
            var song = new Models.Song("s1", "title", "artist", "album", 100000, "");
            var stale = new Models.Song("stale", "", "", "", 1, "");
            var active = new AtomicBoolean(true);
            session.play(List.of(stale), 0, active::get, s -> {});
            active.set(false);
            session.play(List.of(song), 0, s -> {});
            unblockHost.countDown();
            check(queued.await(4, TimeUnit.SECONDS), "Queue submitted");
            check(plays.equals(List.of("s1")), "Invalidated quick play did not reach the host");
            check("s1true".equals(states.poll(4, TimeUnit.SECONDS)), "Playing on EDT");
            check(states.poll(650, TimeUnit.MILLISECONDS) == null, "Identical sample suppressed");
            snapshot.set(new HostAdapter.PlaybackSnapshot(route.get(), host, false, 101));
            check("s1false".equals(states.poll(4, TimeUnit.SECONDS)), "Pause delivered");
            snapshot.set(new HostAdapter.PlaybackSnapshot("foreign", host, true, 102));
            check("empty".equals(states.poll(4, TimeUnit.SECONDS)), "Foreign song clears state");
            snapshot.set(new HostAdapter.PlaybackSnapshot(route.get(), host, true, 103));
            check("s1true".equals(states.poll(4, TimeUnit.SECONDS)), "Session song resumed");
            long oldEpoch = session.epoch();
            var slow =
                    new java.util.concurrent.FutureTask<>(
                            () -> session.fetchCover("slow", 300, oldEpoch));
            Thread.ofPlatform().daemon().start(slow);
            check(entered.await(4, TimeUnit.SECONDS), "Old cover started");
            try {
                // 模拟缓存工作线程正占有文件操作锁。EDT 必须能读取容量并完成账户失效。
                var field = AppSession.class.getDeclaredField("cache");
                field.setAccessible(true);
                var returned = new CountDownLatch(1);
                synchronized (field.get(session)) {
                    // 将旧连接的物理关闭排在受控的后台清理之后，让 HTTP 确实返回成功内容。
                    session.clearCache(s -> {});
                    SwingUtilities.invokeLater(
                            () -> {
                                session.cacheBytes();
                                session.disconnect();
                                returned.countDown();
                            });
                    check(
                            returned.await(2, TimeUnit.SECONDS),
                            "EDT does not wait for disk cleanup");
                    release.countDown();
                    try {
                        slow.get(4, TimeUnit.SECONDS);
                        throw new AssertionError("Old cover delivered after disconnect");
                    } catch (java.util.concurrent.ExecutionException expected) {
                        check(
                                expected.getCause() instanceof IOException
                                        && expected.getCause().getMessage().equals("封面请求已失效"),
                                "Successful old HTTP response rejected");
                    }
                }
                check(
                        "empty".equals(states.poll(4, TimeUnit.SECONDS)),
                        "Disconnect clears playback on EDT");
            } finally {
                release.countDown();
            }
            var reconnected = new CountDownLatch(1);
            session.connect(
                    server.address(),
                    "new-listener",
                    "test".toCharArray(),
                    true,
                    s -> reconnected.countDown(),
                    s -> {
                        throw new AssertionError(s);
                    });
            check(reconnected.await(4, TimeUnit.SECONDS), "Next account connected");
            try {
                session.fetchCover("forbidden", 96, oldEpoch);
                throw new AssertionError("Old generation used new credentials");
            } catch (SubsonicClient.ApiException expected) {
                check(!query.get().contains("forbidden"), "Stale request never reached server");
            }
            check(
                    session.fetchCover("current", 96, session.epoch()).length == 3,
                    "Current cover delivered");
            var cleared = new LinkedBlockingQueue<Boolean>();
            session.clearCache(
                    s ->
                            cleared.add(
                                    SwingUtilities.isEventDispatchThread()
                                            && session.cacheBytes() == 0));
            check(
                    Boolean.TRUE.equals(cleared.poll(4, TimeUnit.SECONDS)),
                    "Clear reports completion on EDT");
        } finally {
            unblockHost.countDown();
            Files.delete(dir);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
