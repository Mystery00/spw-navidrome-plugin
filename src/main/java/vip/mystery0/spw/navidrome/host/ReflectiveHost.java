package vip.mystery0.spw.navidrome.host;

import vip.mystery0.spw.navidrome.model.Models.Song;
import vip.mystery0.spw.navidrome.net.SubsonicClient;
import vip.mystery0.spw.navidrome.stream.LoopbackServer;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/** 动态适配宿主原生播放能力；仅在串行宿主线程调用，不修改全局音源注册表。 */
public final class ReflectiveHost implements HostAdapter {
    private final String version;
    private final ClassLoader loader;
    private Object controller, player, proxy, service;
    private NativePresentation presentation;
    private final java.util.concurrent.atomic.AtomicLong metadataEpoch =
            new java.util.concurrent.atomic.AtomicLong();
    private final Object metadataCommitLock = new Object();
    private java.util.concurrent.FutureTask<Boolean> metadataTask;
    private Object pendingRevision;
    private String pendingLocation;

    /** 原生对象可能自定义 equals；加载代次必须比较引用身份。 */
    private static final class Revision {
        final Object item, loaded, refreshed, lyricsJob;

        Revision(Object item, Object loaded, Object refreshed, Object lyricsJob) {
            this.item = item;
            this.loaded = loaded;
            this.refreshed = refreshed;
            this.lyricsJob = lyricsJob;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Revision r
                    && item == r.item
                    && loaded == r.loaded
                    && refreshed == r.refreshed
                    && lyricsJob == r.lyricsJob;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(item)
                    ^ System.identityHashCode(loaded)
                    ^ System.identityHashCode(refreshed)
                    ^ System.identityHashCode(lyricsJob);
        }
    }

    private Class<?> itemType, interceptorType;
    private Constructor<?> itemConstructor;
    private Method location, itemId, currentItem;
    private Method isPlaying, positionMs, playerState, sourceItem;
    private Field playbackSource;
    private Object sourceHolder;
    private NativePresentation.LyricsLoad lyricsLoad;
    private HostBindings bindings;
    private java.util.function.Consumer<String> streamLog =
            message -> System.err.println("[SPW Navidrome] " + message);
    private volatile LoopbackServer streams;
    private volatile StubMediaResolver stubResolver;
    private volatile boolean closed;
    private final List<Slot> slots = new ArrayList<>();
    private final List<Object> ownedItems = new ArrayList<>();
    private volatile StubPlayback stubPlayback = new StubPlayback();

    /** 预加载可与当前播放交叠，只按本次拦截的宿主对象身份认领，不持有曲库条目。 */
    static final class StubPlayback {
        private final List<WeakReference<Object>> items = new ArrayList<>();
        private boolean retired;

        synchronized boolean claim(Object item) {
            if (retired) {
                return false;
            }
            items.removeIf(ref -> ref.refersTo(null) || ref.refersTo(item));
            items.add(new WeakReference<>(item));
            return true;
        }

        synchronized void retire() {
            retired = true;
        }

        synchronized boolean owns(Object current) {
            return current != null && items.stream().anyMatch(ref -> ref.refersTo(current));
        }
    }

    private record Slot(Object holder, Field field) {}

    public ReflectiveHost(String version, ClassLoader loader) {
        this.version = version;
        this.loader = loader;
    }

    private Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, loader);
    }

    @Override
    public void check() throws Exception {
        if (controller != null) return;
        HostBindings bindings = HostBindings.forPlayback(loader);
        itemType = bindings.item;
        itemConstructor = bindings.itemConstructor;
        location = bindings.location;
        itemId = bindings.itemId;
        lyricsLoad = bindings.metadata == null ? null : bindings.metadata.presentation().load;
        interceptorType = bindings.interceptor;
        Class<?> ctrl = bindings.controller;
        Object activeController = ctrl.getField("INSTANCE").get(null);
        Field serviceField = ctrl.getDeclaredField("service");
        serviceField.setAccessible(true);
        service = serviceField.get(null);
        player = service.getClass().getMethod("getPlayer").invoke(service);
        if (!bindings.player.isInstance(player))
            throw new IllegalStateException("Unsupported player implementation");
        currentItem = bindings.currentItem;
        isPlaying = bindings.isPlaying;
        positionMs = bindings.position;
        playerState = bindings.playerState;
        playbackSource = bindings.playbackSource;
        sourceHolder =
                bindings.playbackSourceHolder == null
                        ? player
                        : bindings.playbackSourceHolder.get(player);
        if (sourceHolder == null) throw new IllegalStateException("Missing current source holder");
        sourceItem = bindings.sourceItem;
        slots.clear();
        for (var holder : bindings.holders) {
            Object instance = holder.instance(player);
            if (instance == null
                    || !(holder.list().get(instance) instanceof List<?> list)
                    || list.stream().anyMatch(x -> !interceptorType.isInstance(x)))
                throw new IllegalStateException("Unsupported stream interceptor list");
            slots.add(new Slot(instance, holder.list()));
        }
        this.bindings = bindings;
        streamLog = diagnosticLog(bindings.reflection);
        controller = activeController;
        System.out.println("[SPW Navidrome] Native playback bindings verified: " + version);
    }

    /** 桌面端没有控制台。只写处理阶段和异常类型，不传递路径、URL 或异常对象。 */
    static java.util.function.Consumer<String> diagnosticLog(HostReflection reflection) {
        try {
            Class<?> logger = reflection.type("com.xuncorp.voxzen.util.FileLogger");
            Object instance = logger.getField("INSTANCE").get(null);
            Method debug = logger.getMethod("debug", String.class, String.class);
            return message -> {
                try {
                    debug.invoke(instance, "SPW Navidrome", message);
                } catch (ReflectiveOperationException | LinkageError e) {
                    System.err.println("[SPW Navidrome] " + message);
                }
            };
        } catch (ReflectiveOperationException | LinkageError e) {
            return message -> System.err.println("[SPW Navidrome] " + message);
        }
    }

    @Override
    public void setStubResolver(StubMediaResolver resolver) {
        this.stubResolver = resolver;
    }

    @Override
    public void ensureInterceptor() throws Exception {
        if (closed) {
            return;
        }
        if (controller == null) {
            check();
        }
        installProxy(bindings);
    }

    Object installProxy(HostBindings bindings) throws Exception {
        if (proxy != null) {
            return proxy;
        }
        proxy = streamInterceptor(bindings);
        try {
            for (Slot s : slots) {
                List<Object> copy = new CopyOnWriteArrayList<>((List<?>) s.field.get(s.holder));
                copy.add(proxy);
                s.field.set(s.holder, copy);
            }
            streamLog.accept("Stream interceptor installed");
            return proxy;
        } catch (Exception e) {
            streamLog.accept("Stream interceptor install failed: " + e.getClass().getSimpleName());
            removeProxy();
            throw e;
        }
    }

    @Override
    public void play(List<Song> songs, int index, String identity, LoopbackServer server)
            throws Exception {
        if (closed) throw new IllegalStateException("插件已停用");
        if (songs.isEmpty() || index < 0 || index >= songs.size())
            throw new IllegalArgumentException("请选择歌曲");
        if (controller == null) check();
        server.requireActive();
        streams = server;
        installProxy(bindings);
        List<Object> items = new ArrayList<>();
        for (Song song : songs)
            items.add(
                    itemConstructor.newInstance(
                            "spw-navidrome-" + SubsonicClient.hash(identity + "\n" + song.id()),
                            song.title(),
                            song.artist(),
                            song.album(),
                            song.artist(),
                            server.url(song.id())));
        server.requireActive();
        bindings.setQueue.invoke(controller, items, index);
        ownedItems.clear();
        ownedItems.addAll(items);
        server.requireActive();
        bindings.prepare.invoke(controller);
        server.requireActive();
        bindings.play.invoke(controller);
        System.out.println(
                "[SPW Navidrome] Native queue submitted: count="
                        + items.size()
                        + ", index="
                        + index);
    }

    Object streamInterceptor(HostBindings bindings) {
        return Proxy.newProxyInstance(
                bindings.interceptor.getClassLoader(),
                new Class<?>[] {bindings.interceptor},
                (p, m, args) -> {
                    if (m.getDeclaringClass() == Object.class)
                        return switch (m.getName()) {
                            case "equals" -> p == args[0];
                            case "hashCode" -> System.identityHashCode(p);
                            default -> "spw-navidrome-interceptor";
                        };
                    if (m.isDefault()) {
                        if (m.getReturnType() == boolean.class
                                && m.getParameterCount() == 1
                                && args != null
                                && args.length == 1
                                && bindings.item.isInstance(args[0])
                                && isOwnedMedia(bindings, args[0])) {
                            return true;
                        }
                        return InvocationHandler.invokeDefault(p, m, args);
                    }
                    if (!m.equals(bindings.interceptStream))
                        throw new UnsupportedOperationException(m.toString());
                    if (closed) return null;
                    // 代理可跨账户保留。解析前固定本次开流代次，切号时旧结果不能重新认领。
                    StubPlayback session = stubPlayback;
                    String url = (String) bindings.location.invoke(args[1]);
                    boolean complete = (long) args[2] == 0L && (long) args[3] == 0L;
                    LoopbackServer active = streams;
                    if (complete && active != null && active.active() && active.owns(url)) {
                        return openStream(bindings, url, (int) args[4]);
                    }
                    StubMediaResolver resolver = stubResolver;
                    if (resolver != null && resolver.ownsPath(url)) {
                        String mappedUrl = complete ? resolver.resolveStreamUrl(url) : null;
                        // 先认领再交给 BASS，断开时也能停止正在开流的当前项。
                        if (mappedUrl != null && session.claim(args[1])) {
                            streamLog.accept("Opening indexed stub stream");
                            return openStream(bindings, mappedUrl, (int) args[4]);
                        }
                        String reason =
                                complete
                                        ? "No matching active session for stub track"
                                        : "Stub stream requires the complete source";
                        streamLog.accept(reason);
                        Object failure =
                                bindings.createFailure.invoke(null, new IllegalStateException(reason));
                        return bindings.boxResult.invoke(null, failure);
                    }
                    return null;
                });
    }

    private Object openStream(HostBindings bindings, String url, int flags)
            throws ReflectiveOperationException {
        Object result =
                bindings.createStream.invoke(
                        bindings.rangeFactory, url, flags, bindings.streamOwner);
        // 工厂将开流失败放入 Result；异常消息可能含地址，只记录异常类型。
        Throwable error = (Throwable) bindings.exceptionOrNull.invoke(null, result);
        if (error != null && !(error instanceof java.util.concurrent.CancellationException)) {
            streamLog.accept("Range stream open failed: " + error.getClass().getSimpleName());
        }
        return bindings.boxResult.invoke(null, result);
    }

    private boolean isOwnedMedia(HostBindings bindings, Object item) {
        if (closed || item == null) {
            return false;
        }
        try {
            String url = (String) bindings.location.invoke(item);
            LoopbackServer active = streams;
            if (active != null && active.active() && active.owns(url)) {
                return true;
            }
            StubMediaResolver resolver = stubResolver;
            return resolver != null && resolver.ownsPath(url);
        } catch (Exception e) {
            return false;
        }
    }

    private void removeProxy() throws Exception {
        Exception failure = null;
        for (Slot s : slots)
            try {
                List<Object> remaining =
                        new CopyOnWriteArrayList<>((List<?>) s.field.get(s.holder));
                remaining.removeIf(o -> o == proxy);
                s.field.set(s.holder, remaining);
            } catch (Exception e) {
                failure = e;
            }
        proxy = null;
        if (failure != null) throw failure;
    }

    @Override
    public String currentLocation() throws Exception {
        if (closed || controller == null || bindings.metadata == null) return null;
        Object item = currentItem.invoke(player);
        if (item == null) return null;
        String url = (String) location.invoke(item);
        LoopbackServer active = streams;
        boolean direct = active != null && active.active() && active.owns(url);
        if (!direct) {
            // 仅凭文件名不能认领宿主曲目，提交到 Main 时也要复核对象身份和账户。
            StubMediaResolver resolver = stubResolver;
            if (!stubPlayback.owns(item)
                    || resolver == null
                    || !resolver.hasActiveCover(new java.io.File(url))) {
                return null;
            }
        }
        // 等宿主本轮封面/歌词加载结束，避免随后被默认空值覆盖。
        if (!completed(bindings.metadata.loadedJob())
                || !completed(bindings.metadata.refreshedJob())) return null;
        return !direct || lyricsLoad == null || lyricsLoad.ready(service, item) ? url : null;
    }

    private boolean completed(Field field) throws Exception {
        Object job = field.get(service);
        return job == null || (boolean) bindings.metadata.jobCompleted().invoke(job);
    }

    @Override
    public PlaybackSnapshot playbackSnapshot() throws Exception {
        if (closed || controller == null) return null;
        Object item = currentItem.invoke(player);
        Object source = playbackSource.get(sourceHolder);
        if (item == null || source == null || sourceItem.invoke(source) != item) return null;
        String url = (String) location.invoke(item);
        boolean playing = (boolean) isPlaying.invoke(player);
        long position = (long) positionMs.invoke(player);
        String state = ((Enum<?>) playerState.invoke(player)).name();
        if (item != currentItem.invoke(player) || source != playbackSource.get(sourceHolder))
            return null;
        if (state.equals("Ended") || state.equals("Idle")) return null;
        return new PlaybackSnapshot(url, source, playing && state.equals("Ready"), position);
    }

    @Override
    public Object metadataRevision() throws Exception {
        if (controller == null || bindings.metadata == null) return null;
        Object item = currentItem.invoke(player);
        return new Revision(
                item,
                bindings.metadata.loadedJob().get(service),
                bindings.metadata.refreshedJob().get(service),
                lyricsLoad == null || stubPlayback.owns(item) ? null : lyricsLoad.job(service));
    }

    @Override
    public void invalidateMetadata() {
        synchronized (metadataCommitLock) {
            metadataEpoch.incrementAndGet();
        }
    }

    @Override
    public boolean publishMetadata(String url, Object revision, byte[] cover, String lyrics)
            throws Exception {
        if (!url.equals(currentLocation())) return false;
        if (metadataTask != null) {
            if (!metadataTask.isDone()) return false;
            var finished = metadataTask;
            metadataTask = null;
            if (url.equals(pendingLocation)
                    && Objects.equals(revision, pendingRevision)
                    && finished.get()) {
                return true;
            }
        }
        if (presentation == null)
            presentation =
                    new NativePresentation(loader, service, bindings.metadata.presentation());
        long generation = metadataEpoch.get();
        NativePresentation target = presentation;
        boolean coverOnly = stubPlayback.owns(((Revision) revision).item);
        NativePresentation.Prepared prepared = target.prepare(cover, lyrics, coverOnly);
        pendingLocation = url;
        pendingRevision = revision;
        metadataTask =
                new java.util.concurrent.FutureTask<>(
                        () -> {
                            NativePresentation.Current valid =
                                    () ->
                                            !closed
                                                    && metadataEpoch.get() == generation
                                                    && url.equals(currentLocation())
                                                    && Objects.equals(revision, metadataRevision());
                            try {
                                synchronized (metadataCommitLock) {
                                    if (!valid.check()) return false;
                                    return target.publish(
                                            prepared,
                                            (String) itemId.invoke(((Revision) revision).item),
                                            valid);
                                }
                            } finally {
                                prepared.close();
                            }
                        });
        // 宿主切歌在 Main 上提交；校验与最终应用作为一个不挂起的 Main 任务。
        try {
            dispatchMain(metadataTask);
        } catch (Exception e) {
            prepared.close();
            metadataTask = null;
            throw e;
        }
        return false;
    }

    private void dispatchMain(Runnable task) throws Exception {
        Object dispatcher =
                type("kotlinx.coroutines.Dispatchers").getMethod("getMain").invoke(null);
        Object context =
                type("kotlin.coroutines.EmptyCoroutineContext").getField("INSTANCE").get(null);
        type("kotlinx.coroutines.CoroutineDispatcher")
                .getMethod("dispatch", type("kotlin.coroutines.CoroutineContext"), Runnable.class)
                .invoke(dispatcher, context, task);
    }

    @Override
    public void detach() throws Exception {
        stubPlayback.retire();
        invalidateMetadata();
        metadataTask = null;
        try {
            NativePresentation oldPresentation = presentation;
            presentation = null;
            if (oldPresentation != null)
                dispatchMain(
                        () -> {
                            synchronized (metadataCommitLock) {
                                try {
                                    oldPresentation.clearOwned();
                                } catch (Exception e) {
                                    System.err.println(
                                            "[SPW Navidrome] Native metadata cleanup failed");
                                }
                            }
                        });
            if (controller != null && (streams != null || proxy != null)) {
                Object current = currentItem.invoke(player);
                boolean direct =
                        current != null
                                && streams != null
                                && streams.owns((String) location.invoke(current));
                if (direct || stubPlayback.owns(current)) {
                    bindings.stop.invoke(controller);
                }
                // 仅删除本插件提交的条目，不清空宿主或其它模组队列。
                if (!ownedItems.isEmpty()) {
                    Object array = Array.newInstance(itemType, ownedItems.size());
                    for (int i = 0; i < ownedItems.size(); i++)
                        Array.set(array, i, ownedItems.get(i));
                    bindings.removeItems.invoke(controller, array);
                }
            }
        } finally {
            stubPlayback = new StubPlayback();
            streams = null;
            ownedItems.clear();
            // 离线时也要拦住已入库的占位文件，避免宿主读到短静音后自动播放下一首。
            StubMediaResolver resolver = stubResolver;
            if (proxy != null && (closed || resolver == null || !resolver.hasStubs())) {
                removeProxy();
            }
        }
    }

    @Override
    public void close() throws Exception {
        closed = true;
        detach();
    }
}
