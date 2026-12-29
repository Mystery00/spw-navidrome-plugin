package vip.mystery0.spw.navidrome.library;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import vip.mystery0.spw.navidrome.AppSession;
import vip.mystery0.spw.navidrome.host.HostAdapter;
import vip.mystery0.spw.navidrome.host.StubMediaResolver;
import vip.mystery0.spw.navidrome.model.Models.Song;
import vip.mystery0.spw.navidrome.stream.LoopbackServer;

/** 验证占位 FLAC 生成、本地索引存储与 StubMediaResolver 会话契约。 */
public final class StubLibraryTest {
    public static void run() throws Exception {
        flacEncoding();
        storePersistenceAndSanitization();
        orderedPlaylistExport();
        sessionStubResolverLifecycle();
        System.out.println("PASS stub library writer, store and resolver lifecycle");
    }

    private static void orderedPlaylistExport() throws Exception {
        Path root = Files.createTempDirectory("navidrome-playlist-");
        try {
            StubLibraryStore store = new StubLibraryStore(root);
            Song last = new Song("z", "Zulu", "B", "2", 9000, "");
            Song first = new Song("a", "Alpha", "A", "1", 8000, "");
            store.exportSongs(List.of(first), "another-account", null);
            var songs = List.of(last, first, last);
            var summary = store.exportSongs(songs, "current", "顺序");
            var lines = Files.readAllLines(summary.playlistFile()).stream()
                    .filter(line -> !line.startsWith("#"))
                    .map(Path::of)
                    .toList();
            check(lines.size() == 3, "All occurrences must be exported");
            check(lines.equals(summary.trackFiles()), "Native playlist order must match M3U8");
            check(lines.stream().distinct().count() == 3, "SPW needs distinct paths for repeats");
            for (int i = 0; i < lines.size(); i++) {
                var entry = store.lookup(lines.get(i).toFile());
                check(entry.songId().equals(songs.get(i).id()), "Server order lost");
                check(entry.accountIdentity().equals("current"), "Foreign account in playlist");
            }
            var again = store.exportSongs(songs, "current", "顺序");
            check(again.trackFiles().equals(lines), "Occurrence paths must be stable");
            check(again.totalCount() == 4, "Repeated export must reuse the same paths");
            Song encoded = new Song("percent", "99% %20", "A%2f", "%AF", 9000, "");
            var special = store.exportSongs(List.of(encoded), "current", "percent");
            var path = special.trackFiles().getFirst();
            check(!path.toString().matches(".*%[a-fA-F0-9]{2}.*"), "SPW decodes percent escapes");
            check(path.getFileName().toString().startsWith("99% "), "Literal percent was lost");
            check(store.lookup(path.toFile()).title().equals(encoded.title()), "Title was changed");
        } finally {
            deleteTree(root);
        }
    }

    private static void flacEncoding() throws Exception {
        Song song =
                new Song(
                        "song-99",
                        "测试曲目",
                        "艺术家",
                        "专辑名",
                        245_000L,
                        "cov-99",
                        "专辑艺术家",
                        5,
                        2,
                        2026,
                        "Electronic",
                        96000,
                        24);
        byte[] flac = StubFlacWriter.encode(song);
        check(flac.length > 64 && flac.length < 1024, "Stub FLAC must stay compact");
        check(
                new String(flac, 0, 4, StandardCharsets.US_ASCII).equals("fLaC"),
                "FLAC magic header required");
        // 校验 STREAMINFO 中 sampleRate / bitsPerSample / totalSamples
        long packed = 0;
        for (int i = 0; i < 8; i++) {
            packed = (packed << 8) | (flac[8 + 10 + i] & 0xFFL);
        }
        int sampleRate = (int) ((packed >>> 44) & 0xFFFFFL);
        int channels = (int) (((packed >>> 41) & 0x7L) + 1);
        int bps = (int) (((packed >>> 36) & 0x1FL) + 1);
        long totalSamples = packed & 0xFFFFFFFFFL;
        check(sampleRate == 96000, "Sample rate preserved");
        check(channels == 2, "Stereo channels preserved");
        check(bps == 24, "Bit depth preserved");
        check(totalSamples == 96000L * 245L, "Duration totalSamples matches 245s");

        String rawUtf8 = new String(flac, StandardCharsets.UTF_8);
        check(rawUtf8.contains("TITLE=测试曲目"), "UTF-8 title tag present");
        check(rawUtf8.contains("SPW_NAVIDROME_SONG_ID=song-99"), "Song ID tag present");
        check(rawUtf8.contains("TRACKNUMBER=5"), "Track number present");
        check(rawUtf8.contains("DISCNUMBER=2"), "Disc number present");

        // 异常采样率与零时长应安全回退
        Song minimal = new Song("s-min", "Min", "Art", "Alb", 0L, "");
        byte[] minFlac = StubFlacWriter.encode(minimal);
        check(minFlac.length > 50, "Minimal stub FLAC generated");
    }

    private static void storePersistenceAndSanitization() throws Exception {
        Path root = Files.createTempDirectory("navidrome-stub-store-");
        try {
            StubLibraryStore store = new StubLibraryStore(root);
            Song tricky =
                    new Song(
                            "tricky-1",
                            "../bad:name*?",
                            "CON",
                            "AUX/Album",
                            180_000L,
                            "cov-1",
                            "NUL",
                            1,
                            1,
                            2025,
                            "Rock",
                            44100,
                            16);
            Song second = new Song("normal-2", "Normal", "Artist", "Album", 210_000L, "");
            var summary = store.exportSongs(List.of(tricky, second), "acct-a", "测试/歌单:1");
            check(summary.exportedCount() == 2, "Two songs exported");
            check(summary.totalCount() == 2, "Total stub count is 2");
            check(summary.playlistFile() != null && Files.isRegularFile(summary.playlistFile()), "M3U8 created");

            String m3u = Files.readString(summary.playlistFile(), StandardCharsets.UTF_8);
            check(m3u.startsWith("#EXTM3U"), "M3U8 header present");
            List<String> trackPaths =
                    m3u.lines().filter(l -> !l.startsWith("#") && !l.isBlank()).toList();
            check(trackPaths.size() == 2, "Playlist lists both exported tracks");
            for (String p : trackPaths) {
                Path path = Path.of(p).toAbsolutePath().normalize();
                check(path.startsWith(root.toAbsolutePath().normalize()), "Track stays inside root");
                check(Files.isRegularFile(path), "Track file exists");
                // 大小写不敏感查表
                check(store.ownsPath(p.toUpperCase(Locale.ROOT)), "Case-insensitive path lookup");
                check(store.ownsFile(new File(p)), "File lookup succeeds");
            }

            // 重新实例化应从 index.json 恢复映射
            StubLibraryStore reloaded = new StubLibraryStore(root);
            check(reloaded.count() == 2, "Reloaded store restores entries");
            check(
                    "tricky-1".equals(reloaded.lookup(trackPaths.getFirst()).songId()),
                    "Reloaded entry matches song ID");

            // 删除一个物理文件后，重新加载应自动忽略缺失项
            Files.delete(Path.of(trackPaths.get(1)));
            StubLibraryStore partial = new StubLibraryStore(root);
            check(partial.count() == 1, "Missing physical file pruned on reload");

            // 清空应移除所有生成文件但保留目录边界安全
            partial.clear();
            check(partial.count() == 0, "Cleared store is empty");
            check(!Files.exists(summary.playlistFile()), "Playlist deleted on clear");
        } finally {
            deleteTree(root);
        }
    }

    private static void sessionStubResolverLifecycle() throws Exception {
        AtomicInteger coverHits = new AtomicInteger();
        ByteArrayOutputStream pngOut = new ByteArrayOutputStream();
        var img = new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_RGB);
        ImageIO.write(img, "png", pngOut);
        byte[] pngBytes = pngOut.toByteArray();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/rest/ping",
                ex -> respondJson(ex, "{\"subsonic-response\":{\"status\":\"ok\",\"version\":\"1.16.1\"}}"));
        server.createContext(
                "/rest/getCoverArt",
                ex -> {
                    coverHits.incrementAndGet();
                    ex.getResponseHeaders().set("Content-Type", "image/png");
                    ex.sendResponseHeaders(200, pngBytes.length);
                    try (var out = ex.getResponseBody()) {
                        out.write(pngBytes);
                    }
                });
        server.createContext(
                "/rest/getOpenSubsonicExtensions",
                ex ->
                        respondJson(
                                ex,
                                "{\"subsonic-response\":{\"status\":\"ok\",\"openSubsonicExtensions\":[]}}"));
        server.createContext(
                "/rest/getLyrics",
                ex ->
                        respondJson(
                                ex,
                                "{\"subsonic-response\":{\"status\":\"ok\",\"lyrics\":{\"value\":\"[00:01.00]Hello\"}}}"));
        server.start();

        Path root = Files.createTempDirectory("navidrome-stub-session-");
        StubLibraryStore store = new StubLibraryStore(root.resolve("stubs"));
        CountDownLatch installing = new CountDownLatch(1);
        CountDownLatch allowInstall = new CountDownLatch(1);
        HostAdapter host =
                new HostAdapter() {
                    @Override
                    public void check() {}

                    @Override
                    public void ensureInterceptor() throws Exception {
                        installing.countDown();
                        StubLibraryTest.check(
                                allowInstall.await(5, TimeUnit.SECONDS), "Interceptor gate timed out");
                    }

                    @Override
                    public void play(
                            List<Song> songs, int index, String identity, LoopbackServer s) {}

                    @Override
                    public void detach() {}

                    @Override
                    public void close() {}
                };

        String addr = "http://127.0.0.1:" + server.getAddress().getPort();
        String identity = vip.mystery0.spw.navidrome.net.SubsonicClient.hash(addr + "/\nuser1");
        Song withCover = new Song("id-1", "One", "Art", "Alb", 120_000L, "cov-1");
        Song noCover = new Song("id-2", "Two", "Art", "Alb", 120_000L, "");
        var summary = store.exportSongs(List.of(withCover, noCover), identity, "test");
        try (AppSession session = new AppSession(host, root.resolve("cache"), store)) {
            StubMediaResolver resolver = session.stubResolver();
            check(resolver.hasStubs(), "Existing stub index must be visible before login");
            check(
                    installing.await(5, TimeUnit.SECONDS),
                    "Offline stub protection must start before login");
            List<String> paths =
                    Files.readString(summary.playlistFile(), StandardCharsets.UTF_8)
                            .lines()
                            .filter(l -> !l.startsWith("#") && !l.isBlank())
                            .toList();
            File coverFile = new File(paths.get(0));
            File noCoverFile = new File(paths.get(1));
            check(!resolver.hasActiveCover(coverFile), "Offline cover key must stay local");

            // 1. 未连接时：不返回流 URL，封面抛 IOException 防止写负缓存，歌词返回 null
            check(resolver.resolveStreamUrl(paths.get(0)) == null, "Disconnected stream returns null");
            boolean threwOffline = false;
            try {
                resolver.resolveCover(coverFile);
            } catch (IOException expected) {
                threwOffline = true;
            }
            check(threwOffline, "Disconnected cover throws IOException to avoid negative cache");
            check(
                    resolver.resolveCover(noCoverFile).kind() == StubMediaResolver.CoverKind.NO_COVER,
                    "Track without coverId returns NO_COVER");
            check(
                    resolver.resolveCover(new File(root.toFile(), "unrelated.flac")).kind()
                            == StubMediaResolver.CoverKind.UNHANDLED,
                    "Non-stub file stays UNHANDLED");
            check(resolver.resolveLyrics(paths.get(0)) == null, "Disconnected lyrics returns null");

            // 2. 连接匹配账户后：流 URL、封面缓存与歌词全部工作
            CountDownLatch connected = new CountDownLatch(1);
            AtomicReference<String> connectErr = new AtomicReference<>();
            session.connect(
                    addr,
                    "user1",
                    "pass".toCharArray(),
                    true,
                    ok -> connected.countDown(),
                    err -> {
                        connectErr.set(err);
                        connected.countDown();
                    });
            try {
                check(
                        !connected.await(300, TimeUnit.MILLISECONDS),
                        "Restored stubs were advertised before the interceptor was ready");
            } finally {
                allowInstall.countDown();
            }
            check(connected.await(5, TimeUnit.SECONDS), "Connect completed");
            check(connectErr.get() == null, "Connect succeeded: " + connectErr.get());

            String streamUrl = resolver.resolveStreamUrl(paths.get(0));
            check(
                    streamUrl != null && streamUrl.startsWith("http://127.0.0.1:"),
                    "Connected stub resolves loopback stream URL");

            check(resolver.hasActiveCover(coverFile), "Owned cover must bypass cached empty artwork");
            check(!resolver.hasActiveCover(noCoverFile), "Missing artwork must keep the host key");
            check(!resolver.hasActiveCover(root.resolve("other.flac").toFile()), "Foreign cover");
            check(coverHits.get() == 0, "Cover key lookup must not fetch artwork");
            var cov1 = resolver.resolveCover(coverFile);
            var cov2 = resolver.resolveCover(coverFile);
            check(cov1.kind() == StubMediaResolver.CoverKind.BYTES, "Connected cover returns bytes");
            check(cov1.bytes().length == pngBytes.length, "Cover bytes match");
            check(cov2.kind() == StubMediaResolver.CoverKind.BYTES, "Second cover hit succeeds");
            check(coverHits.get() == 1, "Cover cache prevents duplicate server fetch");

            String lyrics = resolver.resolveLyrics(paths.get(0));
            check("[00:01.00]Hello".equals(lyrics), "Connected lyrics resolved");

            // 3. 断开连接后：流与封面再次拒绝
            session.disconnect();
            check(!resolver.hasActiveCover(coverFile), "Disconnected cover key must stay local");
            check(resolver.resolveStreamUrl(paths.get(0)) == null, "Post-disconnect stream rejected");
            boolean threwAfterDisconnect = false;
            try {
                resolver.resolveCover(coverFile);
            } catch (IOException expected) {
                threwAfterDisconnect = true;
            }
            check(threwAfterDisconnect, "Post-disconnect cover rejected");
        } finally {
            server.stop(0);
            deleteTree(root);
        }
    }

    private static void respondJson(com.sun.net.httpserver.HttpExchange ex, String json)
            throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(200, bytes.length);
        try (var out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
