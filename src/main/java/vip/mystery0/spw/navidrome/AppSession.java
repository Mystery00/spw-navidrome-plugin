package vip.mystery0.spw.navidrome;

import vip.mystery0.spw.navidrome.host.HostAdapter;
import vip.mystery0.spw.navidrome.host.StubMediaResolver;
import vip.mystery0.spw.navidrome.library.StubLibraryStore;
import vip.mystery0.spw.navidrome.model.Models.Song;
import vip.mystery0.spw.navidrome.net.SubsonicClient;
import vip.mystery0.spw.navidrome.playback.PlaybackTracker;
import vip.mystery0.spw.navidrome.stream.*;
import javax.swing.SwingUtilities;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** 账户代次隔离迟到结果；宿主调用只在单独串行线程上执行。 */
public final class AppSession implements AutoCloseable {
    private final HostAdapter host;
    private final AudioCache cache;
    private final StubLibraryStore stubStore;
    private final StubMediaResolver stubResolver;
    private final Object stubCacheLock = new Object();
    private final LinkedHashMap<String, byte[]> stubCoverCache =
            new LinkedHashMap<>(64, 0.75f, true);
    private final LinkedHashMap<String, String> stubLyricsCache =
            new LinkedHashMap<>(32, 0.75f, true);
    // 账户锁只保护令牌、客户端与监听者。可能阻塞的原生调用使用独立的宿主屏障。
    private final Object accountLock = new Object();
    private long queueGeneration = -1;
    private final AtomicLong epoch = new AtomicLong();
    private final ExecutorService network =
            Executors.newFixedThreadPool(3, r -> daemon(r, "navidrome-network"));
    private final ScheduledExecutorService hostWorker =
            Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "navidrome-host"));
    private final Map<String, Song> queueSongs = new HashMap<>();
    private final Map<String, Song> playbackSongs = new HashMap<>();
    private final PlaybackTracker playbackTracker = new PlaybackTracker();
    private final ThreadPoolExecutor reporting =
            new ThreadPoolExecutor(
                    1,
                    1,
                    0,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(32),
                    r -> daemon(r, "navidrome-reporting"));
    private boolean reportingUnavailable, reportingWarning;

    public record PlaybackState(String songId, boolean playing) {}

    private PlaybackState playbackState;
    private volatile PlaybackObserver playbackListener;

    private static final class PlaybackObserver {
        final Consumer<PlaybackState> listener;
        // 只在 EDT 读写；每次订阅时交付一次当前快照。
        boolean initialized;
        PlaybackState delivered;

        PlaybackObserver(Consumer<PlaybackState> listener) {
            this.listener = listener;
        }

        void accept(PlaybackState state) {
            if (!initialized || !Objects.equals(delivered, state)) {
                initialized = true;
                delivered = state;
                listener.accept(state);
            }
        }
    }

    private final LinkedHashMap<MetadataSource, NativeMetadata> metadata =
            new LinkedHashMap<>(32, 0.75f, true);

    private record MetadataSource(String location, StubLibraryStore.Entry stub) {}

    private record NativeMetadata(byte[] cover, String lyrics) {}

    private Future<?> metadataRequest;
    private String metadataPublished;
    private MetadataSource metadataObserved;
    private Object metadataObservedRevision;
    private volatile SubsonicClient client, pending;
    private volatile LoopbackServer streams;
    private volatile boolean closed;
    private volatile String compatibility = "正在检查宿主兼容性";
    private Consumer<String> notices = s -> {};

    public AppSession(HostAdapter host, Path cachePath) throws Exception {
        this(host, cachePath, new StubLibraryStore(cachePath.resolveSibling("native-library-prototype")));
    }

    public AppSession(HostAdapter host, Path cachePath, StubLibraryStore stubStore)
            throws Exception {
        this.host = host;
        this.cache = new AudioCache(cachePath, 512L * 1024 * 1024);
        this.stubStore = Objects.requireNonNull(stubStore, "stubStore");
        this.stubResolver = createStubResolver();
        host.setStubResolver(stubResolver);
        boolean restoringStubs = stubResolver.hasStubs();
        hostWorker.execute(
                () -> {
                    try {
                        host.check();
                        // 宿主可能先于自动登录恢复上次的原生队列，不能让它直接读取占位音频。
                        if (restoringStubs && !closed) {
                            host.ensureInterceptor();
                        }
                        compatibility = "SPW 原生播放能力检查通过";
                    } catch (Exception | LinkageError e) {
                        compatibility = "原生播放不可用：" + safe(e);
                    }
                    notice(compatibility);
                });
        hostWorker.scheduleWithFixedDelay(this::refreshMetadata, 500, 500, TimeUnit.MILLISECONDS);
        hostWorker.scheduleWithFixedDelay(this::refreshPlayback, 500, 500, TimeUnit.MILLISECONDS);
    }

    public StubMediaResolver stubResolver() {
        return stubResolver;
    }

    public Path stubRootDir() {
        return stubStore.rootDir();
    }

    public int stubCount() {
        return stubStore.count();
    }

    private StubMediaResolver createStubResolver() {
        return new StubMediaResolver() {
            @Override
            public boolean hasStubs() {
                return stubStore.count() > 0;
            }

            @Override
            public boolean ownsPath(String path) {
                return stubStore.ownsPath(path);
            }

            @Override
            public boolean ownsFile(File file) {
                return stubStore.ownsFile(file);
            }

            @Override
            public boolean hasActiveCover(File file) {
                StubLibraryStore.Entry entry = stubStore.lookup(file);
                if (entry == null || entry.coverId().isBlank()) {
                    return false;
                }
                synchronized (accountLock) {
                    return !closed
                            && client != null
                            && entry.accountIdentity().equals(client.identity());
                }
            }

            @Override
            public String resolveStreamUrl(String path) {
                StubLibraryStore.Entry entry = stubStore.lookup(path);
                if (entry == null) {
                    return null;
                }
                SubsonicClient current;
                LoopbackServer server;
                synchronized (accountLock) {
                    if (closed || client == null || streams == null || !streams.active()) {
                        return null;
                    }
                    current = client;
                    server = streams;
                }
                if (!entry.accountIdentity().equals(current.identity())) {
                    return null;
                }
                try {
                    return server.url(entry.songId());
                } catch (RuntimeException e) {
                    return null;
                }
            }

            @Override
            public CoverResult resolveCover(File file) throws IOException {
                StubLibraryStore.Entry entry = stubStore.lookup(file);
                if (entry == null) {
                    return CoverResult.UNHANDLED;
                }
                if (entry.coverId().isBlank()) {
                    return CoverResult.NO_COVER;
                }
                SubsonicClient current;
                long generation;
                synchronized (accountLock) {
                    if (closed || client == null) {
                        throw new IOException("Navidrome not connected");
                    }
                    current = client;
                    generation = epoch.get();
                }
                if (!entry.accountIdentity().equals(current.identity())) {
                    throw new IOException("Navidrome account mismatch");
                }
                String cacheKey = generation + ":" + entry.coverId();
                synchronized (stubCacheLock) {
                    if (closed || epoch.get() != generation) {
                        throw new IOException("Navidrome cover request expired");
                    }
                    byte[] cached = stubCoverCache.get(cacheKey);
                    if (cached != null) {
                        return CoverResult.ofBytes(cached);
                    }
                }
                byte[] bytes = current.cover(entry.coverId(), 600);
                synchronized (stubCacheLock) {
                    if (closed || epoch.get() != generation) {
                        throw new IOException("Navidrome cover request expired");
                    }
                    if (bytes == null || bytes.length == 0) {
                        throw new IOException("Empty Navidrome artwork");
                    }
                    stubCoverCache.put(cacheKey, bytes);
                    while (stubCoverCache.size() > 64) {
                        stubCoverCache.remove(stubCoverCache.keySet().iterator().next());
                    }
                }
                return CoverResult.ofBytes(bytes);
            }

            @Override
            public String resolveLyrics(String path) {
                StubLibraryStore.Entry entry = stubStore.lookup(path);
                if (entry == null) {
                    return null;
                }
                SubsonicClient current;
                long generation;
                synchronized (accountLock) {
                    if (closed || client == null) {
                        return null;
                    }
                    current = client;
                    generation = epoch.get();
                }
                if (!entry.accountIdentity().equals(current.identity())) {
                    return null;
                }
                String cacheKey = generation + ":" + entry.songId();
                synchronized (stubCacheLock) {
                    if (closed || epoch.get() != generation) {
                        return null;
                    }
                    if (stubLyricsCache.containsKey(cacheKey)) {
                        String cached = stubLyricsCache.get(cacheKey);
                        return cached.isBlank() ? null : cached;
                    }
                }
                try {
                    String lyrics = current.lyrics(entry.toSong());
                    String normalized = lyrics == null ? "" : lyrics;
                    synchronized (stubCacheLock) {
                        if (closed || epoch.get() != generation) {
                            return null;
                        }
                        stubLyricsCache.put(cacheKey, normalized);
                        while (stubLyricsCache.size() > 32) {
                            stubLyricsCache.remove(stubLyricsCache.keySet().iterator().next());
                        }
                    }
                    return normalized.isBlank() ? null : normalized;
                } catch (Exception e) {
                    System.err.println(
                            "[SPW Navidrome] Stub lyrics fetch failed: "
                                    + e.getClass().getSimpleName());
                    return null;
                }
            }
        };
    }

    /** 仅采样已提交的本会话歌曲；网络上报不会阻塞播放器或元数据线程。 */
    private synchronized void refreshPlayback() {
        long generation = queueGeneration;
        SubsonicClient account = client;
        if (closed || account == null || epoch.get() != generation || reportingUnavailable) return;
        try {
            HostAdapter.PlaybackSnapshot snapshot = host.playbackSnapshot();
            if (snapshot == null) {
                updatePlaybackState(generation, null);
                playbackTracker.suspend();
                return;
            }
            Song song = playbackSongs.get(snapshot.location());
            if (song == null) {
                StubLibraryStore.Entry stub = stubStore.lookup(snapshot.location());
                if (stub != null && stub.accountIdentity().equals(account.identity())) {
                    song = stub.toSong();
                }
            }
            if (song == null) {
                updatePlaybackState(generation, null);
                playbackTracker.reset();
                return;
            }
            updatePlaybackState(generation, new PlaybackState(song.id(), snapshot.playing()));
            var reports =
                    playbackTracker.sample(
                            song.id(),
                            snapshot.incarnation(),
                            snapshot.playing(),
                            snapshot.positionMs(),
                            song.durationMs(),
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime()),
                            System.currentTimeMillis());
            for (var report : reports) {
                try {
                    reporting.execute(
                            () -> {
                                if (closed || epoch.get() != generation || client != account)
                                    return;
                                try {
                                    account.scrobble(
                                            report.songId(),
                                            report.startedAtMs(),
                                            report.submission());
                                } catch (Exception e) {
                                    reportFailure(generation);
                                }
                            });
                } catch (RejectedExecutionException e) {
                    reportFailure(generation);
                }
            }
        } catch (Exception | LinkageError e) {
            updatePlaybackState(generation, null);
            reportingUnavailable = true;
            playbackTracker.reset();
            reportFailure(generation);
        }
    }

    public void onPlaybackState(Consumer<PlaybackState> listener) {
        synchronized (accountLock) {
            playbackListener = listener == null ? null : new PlaybackObserver(listener);
            dispatchPlaybackState();
        }
    }

    private void updatePlaybackState(long generation, PlaybackState next) {
        synchronized (accountLock) {
            if (generation == epoch.get() && !Objects.equals(next, playbackState)) {
                playbackState = next;
                dispatchPlaybackState();
            }
        }
    }

    private void dispatchPlaybackState() {
        var listener = playbackListener;
        if (listener == null) return;
        var state = playbackState;
        long generation = epoch.get();
        SwingUtilities.invokeLater(
                () -> {
                    synchronized (accountLock) {
                        if (!closed && epoch.get() == generation && listener == playbackListener)
                            listener.accept(state);
                    }
                });
    }

    private synchronized void reportFailure(long generation) {
        if (closed || generation != epoch.get() || reportingWarning) return;
        reportingWarning = true;
        System.err.println(
                "[SPW Navidrome] Playback reporting failed; audio playback is unaffected");
        deliver(generation, () -> notices.accept("播放记录上报失败，音频播放不受影响；本轮失败记录不会自动重试"));
    }

    /** 只为当前曲目取元数据；下载不占宿主线程，账户失效后丢弃迟到结果。 */
    private synchronized void refreshMetadata() {
        long generation = queueGeneration;
        SubsonicClient current = client;
        if (closed || current == null || epoch.get() != generation) return;
        try {
            String url = host.currentLocation();
            Object revision = host.metadataRevision();
            Song song = queueSongs.get(url);
            StubLibraryStore.Entry stub = song == null ? stubStore.lookup(url) : null;
            MetadataSource source = new MetadataSource(url, stub);
            if (!source.equals(metadataObserved)
                    || !Objects.equals(revision, metadataObservedRevision)) {
                metadataObserved = source;
                metadataObservedRevision = revision;
                metadataPublished = null;
            }
            if (song == null
                    && (stub == null
                            || stub.coverId().isBlank()
                            || !stub.accountIdentity().equals(current.identity()))) {
                metadataPublished = null;
                return;
            }
            if (url.equals(metadataPublished)) return;
            NativeMetadata ready = metadata.get(source);
            if (ready != null) {
                if (host.publishMetadata(url, revision, ready.cover(), ready.lyrics()))
                    metadataPublished = url;
                return;
            }
            if (metadataRequest != null && !metadataRequest.isDone()) return;
            metadataRequest =
                    network.submit(
                            () -> {
                                byte[] cover = null;
                                String lyrics = null;
                                try {
                                    String coverId = stub == null ? song.coverId() : stub.coverId();
                                    if (!coverId.isBlank()) cover = current.cover(coverId);
                                } catch (Exception e) {
                                    System.err.println("[SPW Navidrome] Native cover fetch failed");
                                }
                                // 原生曲库的歌词保留宿主加载时序，仅独立页面队列需要补歌词。
                                if (stub == null) {
                                    lyrics = "";
                                    try {
                                        lyrics = current.lyrics(song);
                                    } catch (Exception e) {
                                        System.err.println(
                                                "[SPW Navidrome] Native lyrics fetch failed");
                                    }
                                }
                                synchronized (AppSession.this) {
                                    if (closed || epoch.get() != generation) return;
                                    if (stub != null) {
                                        if (stubStore.lookup(url) != stub) return;
                                        if (cover == null || cover.length == 0) {
                                            // 本次加载失败不覆盖宿主原图，切回本曲时再试。
                                            if (source.equals(metadataObserved)
                                                    && Objects.equals(revision, metadataObservedRevision)) {
                                                metadataPublished = url;
                                            }
                                            return;
                                        }
                                    } else if (!queueSongs.containsKey(url)) {
                                        return;
                                    }
                                    metadata.put(source, new NativeMetadata(cover, lyrics));
                                    // 每项封面最多 4 MiB、歌词最多 256 KiB，最多保留 24 首。
                                    while (metadata.size() > 24)
                                        metadata.remove(metadata.keySet().iterator().next());
                                }
                            });
        } catch (Exception | LinkageError e) {
            System.err.println(
                    "[SPW Navidrome] Native metadata update failed: "
                            + e.getClass().getSimpleName());
            if (metadataObserved != null && metadataObserved.stub() != null) {
                // 占位封面解码失败只跳过本轮，不影响独立页面的队列与歌词。
                metadata.remove(metadataObserved);
                metadataPublished = metadataObserved.location();
                return;
            }
            // 避免不兼容时每半秒反复调用宿主接口，重新提交队列可再尝试。
            queueSongs.clear();
            deliver(generation, () -> notices.accept("原生封面或歌词接入失败，音频播放不受影响"));
        }
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    public void onNotice(Consumer<String> listener) {
        notices = listener;
    }

    private void notice(String text) {
        deliver(epoch.get(), () -> notices.accept(text));
    }

    public String compatibility() {
        return compatibility;
    }

    public boolean connected() {
        return client != null;
    }

    public long epoch() {
        return epoch.get();
    }

    public long cacheBytes() {
        return cache.size();
    }

    /** 由缩略图工作线程调用，下载前后均核对账户，旧响应不得交付给新页面。 */
    public byte[] fetchCover(String coverId, int size, long expectedEpoch)
            throws java.io.IOException {
        if (SwingUtilities.isEventDispatchThread()) throw new IllegalStateException("封面请求须在后台线程运行");
        SubsonicClient account = coverAccount(expectedEpoch);
        byte[] bytes;
        try {
            bytes = account.cover(coverId, size);
        } catch (java.io.IOException e) {
            throw SubsonicClient.connectionError(e);
        }
        coverAccount(expectedEpoch);
        return bytes;
    }

    private SubsonicClient coverAccount(long expectedEpoch) throws java.io.IOException {
        synchronized (accountLock) {
            if (closed || client == null || expectedEpoch != epoch.get())
                throw new SubsonicClient.ApiException("封面请求已失效");
            return client;
        }
    }

    public void connect(
            String address,
            String username,
            char[] password,
            boolean http,
            Consumer<String> success,
            Consumer<String> failure) {
        synchronized (accountLock) {
            if (closed) {
                Arrays.fill(password, '\0');
                return;
            }
            disconnectLocked();
            long generation = epoch.get();
            SubsonicClient candidate;
            try {
                candidate = new SubsonicClient(address, username, password, http);
            } catch (Exception e) {
                deliver(generation, () -> failure.accept(safe(e)));
                return;
            } finally {
                Arrays.fill(password, '\0');
            }
            pending = candidate;
            network.execute(
                    () -> {
                        LoopbackServer server = null;
                        try {
                            String version = candidate.ping();
                            server =
                                    new LoopbackServer(
                                            candidate,
                                            cache,
                                            message ->
                                                    deliver(
                                                            generation,
                                                            () -> notices.accept(message)));
                            boolean accepted;
                            synchronized (accountLock) {
                                accepted = !closed && epoch.get() == generation;
                                if (accepted) {
                                    client = candidate;
                                    streams = server;
                                    pending = null;
                                }
                            }
                            if (!accepted) {
                                server.close();
                                candidate.close();
                                return;
                            }
                            // 已入库的占位曲目可直接点播，恢复登录时先等宿主装好拦截器。
                            // 没有占位时，普通浏览仍可与宿主初始化并行。
                            boolean restoringStubs = stubStore.count() > 0;
                            Runnable connected = () -> success.accept("已连接：" + version);
                            hostWorker.execute(
                                    () -> {
                                        if (!preparePlayback(generation, candidate)) {
                                            return;
                                        }
                                        if (restoringStubs) {
                                            deliver(generation, connected);
                                        }
                                    });
                            if (!restoringStubs) {
                                deliver(generation, connected);
                            }
                        } catch (Exception e) {
                            if (server != null) server.close();
                            candidate.close();
                            synchronized (accountLock) {
                                if (pending == candidate) pending = null;
                            }
                            deliver(generation, () -> failure.accept(safe(e)));
                        }
                    });
        }
    }

    private synchronized boolean preparePlayback(long generation, SubsonicClient candidate) {
        if (closed || epoch.get() != generation || client != candidate) {
            return false;
        }
        try {
            host.ensureInterceptor();
            // 仅允许已装好拦截器的会话提交队列或轮询原生播放器。
            queueGeneration = generation;
            compatibility = "SPW 原生播放能力检查通过";
        } catch (Exception | LinkageError e) {
            // 保留只读浏览，明确告知用户原生播放尚不可用。
            compatibility = "原生播放不可用：音频拦截器未就绪。请暂停播放，检查插件与 SPW 版本后重新连接";
            System.err.println(
                    "[SPW Navidrome] Stream interceptor install failed: "
                            + e.getClass().getSimpleName());
            deliver(generation, () -> notices.accept(compatibility));
        }
        return true;
    }

    public void disconnect() {
        synchronized (accountLock) {
            disconnectLocked();
        }
        awaitCurrentHostCallOffEdt();
    }

    private synchronized void clearHostState() {
        queueGeneration = -1;
        queueSongs.clear();
        playbackSongs.clear();
        playbackTracker.reset();
        reportingUnavailable = reportingWarning = false;
        metadata.clear();
        synchronized (stubCacheLock) {
            stubCoverCache.clear();
            stubLyricsCache.clear();
        }
        metadataPublished = null;
        metadataObserved = null;
        metadataObservedRevision = null;
        if (metadataRequest != null) metadataRequest.cancel(true);
        metadataRequest = null;
    }

    private void disconnectLocked() {
        reporting.getQueue().clear();
        long generation = epoch.incrementAndGet();
        playbackState = null;
        dispatchPlaybackState();
        SubsonicClient old = client;
        client = null;
        SubsonicClient waiting = pending;
        pending = null;
        if (old != null) old.invalidate();
        if (waiting != null) waiting.invalidate();
        LoopbackServer server = streams;
        streams = null;
        if (server != null) server.revoke();
        // 代次已同步失效。旧连接、音频文件与宿主清理均在下一次播放之前串行完成。
        if (!hostWorker.isShutdown())
            hostWorker.execute(
                    () -> {
                        clearHostState();
                        host.invalidateMetadata();
                        if (waiting != null) waiting.close();
                        if (old != null) old.close();
                        try {
                            host.detach();
                        } catch (Exception e) {
                            System.err.println(
                                    "[SPW Navidrome] Host detach failed: "
                                            + e.getClass().getSimpleName());
                        } finally {
                            if (server != null) server.close();
                        }
                        try {
                            cache.clear();
                        } catch (Exception e) {
                            deliver(generation, () -> notices.accept("缓存清理失败，请检查磁盘权限"));
                        }
                    });
    }

    @FunctionalInterface
    public interface Request<T> {
        T run(SubsonicClient c) throws Exception;
    }

    public <T> Future<?> request(Request<T> work, Consumer<T> success, Consumer<String> failure) {
        long generation = epoch.get();
        SubsonicClient current = client;
        if (closed || current == null) {
            failure.accept("请先连接服务器");
            return CompletableFuture.completedFuture(null);
        }
        return network.submit(
                () -> {
                    if (closed || epoch.get() != generation || client != current) return;
                    try {
                        T value = work.run(current);
                        deliver(generation, () -> success.accept(value));
                    } catch (Exception e) {
                        deliver(generation, () -> failure.accept(safe(e)));
                    }
                });
    }

    private void deliver(long generation, Runnable callback) {
        SwingUtilities.invokeLater(
                () -> {
                    if (!closed && generation == epoch.get()) callback.run();
                });
    }

    public void play(List<Song> songs, int index, Consumer<String> status) {
        play(songs, index, () -> true, status);
    }

    public void play(List<Song> songs, int index, BooleanSupplier active, Consumer<String> status) {
        if (!active.getAsBoolean()) return;
        long generation = epoch.get();
        SubsonicClient current = client;
        LoopbackServer server = streams;
        if (current == null || server == null) {
            status.accept("请先连接服务器");
            return;
        }
        List<Song> snapshot = List.copyOf(songs);
        status.accept("正在提交原生播放队列…");
        hostWorker.execute(
                () -> {
                    // 提交与失效共享屏障；退出返回后不会再有旧队列的 prepare/play。
                    synchronized (AppSession.this) {
                        if (closed
                                || epoch.get() != generation
                                || current != client
                                || server != streams
                                || !active.getAsBoolean()) return;
                        if (queueGeneration != generation) {
                            String reason = compatibility;
                            deliver(generation, () -> status.accept(reason));
                            return;
                        }
                        try {
                            host.play(snapshot, index, current.identity(), server);
                            if (closed || epoch.get() != generation) return;
                            queueSongs.clear();
                            playbackSongs.clear();
                            playbackTracker.reset();
                            reportingUnavailable = false;
                            metadataPublished = null;
                            for (Song song : snapshot) {
                                queueSongs.put(server.url(song.id()), song);
                                playbackSongs.put(server.url(song.id()), song);
                            }
                            deliver(
                                    generation,
                                    () ->
                                            status.accept(
                                                    "已提交 SPW 原生队列（"
                                                            + snapshot.size()
                                                            + " 首）；请在原生播放栏控制播放"));
                        } catch (Exception | LinkageError e) {
                            deliver(generation, () -> status.accept("播放失败：" + safe(e)));
                        }
                    }
                });
    }

    public void exportStubs(
            List<Song> songs,
            String playlistName,
            Consumer<StubLibraryStore.ExportSummary> success,
            Consumer<String> failure) {
        long generation = epoch.get();
        SubsonicClient current = client;
        if (closed || current == null) {
            failure.accept("请先连接服务器");
            return;
        }
        List<Song> snapshot = List.copyOf(songs);
        network.execute(
                () -> {
                    if (closed || epoch.get() != generation || client != current) {
                        return;
                    }
                    try {
                        StubLibraryStore.ExportSummary summary =
                                stubStore.exportSongs(snapshot, current.identity(), playlistName);
                        deliver(generation, () -> success.accept(summary));
                    } catch (Exception e) {
                        deliver(generation, () -> failure.accept("导出占位失败：" + safe(e)));
                    }
                });
    }

    public void exportSampleStubs(
            Consumer<StubLibraryStore.ExportSummary> success, Consumer<String> failure) {
        long generation = epoch.get();
        SubsonicClient current = client;
        if (closed || current == null) {
            failure.accept("请先连接服务器");
            return;
        }
        network.execute(
                () -> {
                    if (closed || epoch.get() != generation || client != current) {
                        return;
                    }
                    try {
                        var albums = current.albums("newest", 0);
                        if (albums.isEmpty()) {
                            deliver(generation, () -> failure.accept("服务器上没有可导出的专辑"));
                            return;
                        }
                        var first = albums.getFirst();
                        List<Song> songs = current.album(first.id());
                        if (songs.isEmpty()) {
                            deliver(generation, () -> failure.accept("样本专辑中没有歌曲"));
                            return;
                        }
                        List<Song> sample =
                                songs.size() > 10 ? songs.subList(0, 10) : songs;
                        StubLibraryStore.ExportSummary summary =
                                stubStore.exportSongs(sample, current.identity(), null);
                        deliver(generation, () -> success.accept(summary));
                    } catch (Exception e) {
                        deliver(generation, () -> failure.accept("导出测试样本失败：" + safe(e)));
                    }
                });
    }

    public void clearStubs(Consumer<String> success, Consumer<String> failure) {
        long generation = epoch.get();
        network.execute(
                () -> {
                    try {
                        stubStore.clear();
                        synchronized (AppSession.this) {
                            metadata.keySet().removeIf(source -> source.stub() != null);
                            if (metadataObserved != null && metadataObserved.stub() != null) {
                                metadataPublished = null;
                                host.invalidateMetadata();
                            }
                        }
                        synchronized (stubCacheLock) {
                            stubCoverCache.clear();
                            stubLyricsCache.clear();
                        }
                        deliver(generation, () -> success.accept("已清空原生音乐库占位目录"));
                    } catch (Exception e) {
                        deliver(generation, () -> failure.accept("清空占位失败：" + safe(e)));
                    }
                });
    }

    public void clearCache(Consumer<String> result) {
        long generation = epoch.get();
        hostWorker.execute(
                () -> {
                    try {
                        cache.clear();
                        deliver(generation, () -> result.accept("音频缓存已清理"));
                    } catch (Exception e) {
                        deliver(generation, () -> result.accept("缓存清理失败，请检查磁盘权限"));
                    }
                });
    }

    public static String safe(Throwable error) {
        if (error instanceof SubsonicClient.ApiException
                || error instanceof IllegalArgumentException
                || error instanceof IllegalStateException) return error.getMessage();
        if (error instanceof java.io.IOException e)
            return SubsonicClient.connectionError(e).getMessage();
        return "操作失败（" + error.getClass().getSimpleName() + "），请检查宿主版本或重试";
    }

    @Override
    public void close() {
        synchronized (accountLock) {
            if (closed) return;
            closed = true;
            disconnectLocked();
            network.shutdownNow();
            reporting.shutdownNow();
            hostWorker.execute(
                    () -> {
                        try {
                            host.close();
                        } catch (Exception e) {
                            System.err.println("[SPW Navidrome] Host cleanup failed");
                        } finally {
                            try {
                                cache.close();
                            } catch (Exception ignored) {
                            }
                        }
                    });
            hostWorker.shutdown();
        }
        awaitCurrentHostCallOffEdt();
    }

    private void awaitCurrentHostCallOffEdt() {
        if (!SwingUtilities.isEventDispatchThread()) {
            synchronized (this) {
                // 同步关闭者等待已进入宿主的调用退出；EDT 仅撤销授权，清理随后串行完成。
            }
        }
    }
}
