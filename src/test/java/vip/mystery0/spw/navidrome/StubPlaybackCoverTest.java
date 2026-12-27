package vip.mystery0.spw.navidrome;

import static vip.mystery0.spw.navidrome.CoreTest.check;

import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import vip.mystery0.spw.navidrome.host.HostAdapter;
import vip.mystery0.spw.navidrome.library.StubLibraryStore;
import vip.mystery0.spw.navidrome.model.Models.Song;
import vip.mystery0.spw.navidrome.net.SubsonicClient;
import vip.mystery0.spw.navidrome.stream.LoopbackServer;

/** 原生曲库直接点播，验证迟到的封面不能覆盖新曲目或重置歌词。 */
final class StubPlaybackCoverTest {
    private record Update(String path, byte[] cover, String lyrics) {}

    static void run() throws Exception {
        var root = Files.createTempDirectory("navidrome-stub-cover-");
        var store = new StubLibraryStore(root.resolve("library"));
        var location = new AtomicReference<String>();
        var updates = new LinkedBlockingQueue<Update>();
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var hits = new AtomicInteger();
        var host =
                new HostAdapter() {
                    public void check() {}

                    public void play(List<Song> songs, int index, String id, LoopbackServer server) {
                        throw new AssertionError("Unexpected queue submission");
                    }

                    public String currentLocation() {
                        return location.get();
                    }

                    public boolean publishMetadata(
                            String path, Object revision, byte[] cover, String lyrics) {
                        updates.add(new Update(path, cover, lyrics));
                        return true;
                    }

                    public void detach() {}

                    public void close() {}
                };
        try (var server = new MockServer();
                var session = new AppSession(host, root.resolve("cache"), store)) {
            server.server.createContext(
                    "/navidrome/rest/getCoverArt",
                    exchange -> {
                        try (exchange) {
                            String query = exchange.getRequestURI().getRawQuery();
                            hits.incrementAndGet();
                            if (query.contains("id=first")) {
                                started.countDown();
                                try {
                                    resume.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    return;
                                }
                            }
                            int code = query.contains("id=second") ? 2 : 1;
                            exchange.getResponseHeaders().set("Content-Type", "image/png");
                            exchange.sendResponseHeaders(200, 1);
                            exchange.getResponseBody().write(query.contains("size=1024") ? code : 0);
                        }
                    });
            String identity = SubsonicClient.hash(server.address() + "\na");
            var songs =
                    List.of(
                            new Song("1", "甲", "", "", 120000, "first"),
                            new Song("2", "乙", "", "", 120000, "second"));
            var playlist = store.exportSongs(songs, identity, "test").playlistFile();
            var paths = Files.readAllLines(playlist).stream().filter(s -> !s.startsWith("#")).toList();
            location.set(paths.getFirst());
            session.connect(server.address(), "a", "b".toCharArray(), true, s -> {}, s -> {});
            check(started.await(5, TimeUnit.SECONDS), "Native stub cover fetch started");
            location.set(paths.getLast());
            resume.countDown();
            Update update = updates.poll(5, TimeUnit.SECONDS);
            check(update != null && paths.getLast().equals(update.path()), "Stale stub cover");
            check(update.cover()[0] == 2, "Expected current 1024px cover");
            check(update.lyrics() == null && server.requests == 1, "Unexpected lyrics override");
            location.set(paths.getFirst());
            Update replay = updates.poll(5, TimeUnit.SECONDS);
            check(replay != null && replay.cover()[0] == 1, "Revisited stub cover missing");
            check(hits.get() == 2, "Revisited stub cover was downloaded twice");
        } finally {
            resume.countDown();
            store.clear();
            Files.deleteIfExists(store.rootDir());
            Files.deleteIfExists(root.resolve("cache"));
            Files.deleteIfExists(root);
        }
        System.out.println("PASS native library playback covers and lyrics isolation");
    }
}
