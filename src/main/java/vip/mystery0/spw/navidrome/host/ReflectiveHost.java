package vip.mystery0.spw.navidrome.host;

import vip.mystery0.spw.navidrome.model.Models.Song;
import vip.mystery0.spw.navidrome.net.SubsonicClient;
import vip.mystery0.spw.navidrome.stream.LoopbackServer;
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
    private Method location, itemId, currentItem, create, box;
    private Method isPlaying, positionMs, playerState, sourceItem;
    private Field playbackSource;
    private Object sourceHolder;
    private NativePresentation.LyricsLoad lyricsLoad;
    private HostBindings bindings;
    private Object rangeFactory, owner;
    private volatile LoopbackServer streams;
    private volatile boolean closed;
    private final List<Slot> slots = new ArrayList<>();
    private final List<Object> ownedItems = new ArrayList<>();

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
        HostBindings bindings = new HostBindings(loader);
        itemType = bindings.item;
        itemConstructor = bindings.itemConstructor;
        location = bindings.location;
        itemId = bindings.itemId;
        lyricsLoad = bindings.presentation.load;
        interceptorType = bindings.interceptor;
        Class<?> ctrl = bindings.controller;
        Class<?> range = bindings.createStream.getDeclaringClass();
        Class<?> ownerType =
                bindings.reflection.type("com.xuncorp.voxzen.cast.HttpRangeStreamOwner");
        create = bindings.createStream;
        rangeFactory = range.getField("INSTANCE").get(null);
        owner = ownerType.getField("MusicVideo").get(null);
        box = type("kotlin.Result").getMethod("box-impl", Object.class);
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
        controller = activeController;
        System.out.println("[SPW Navidrome] Dynamic host capabilities verified: " + version);
    }

    @Override
    public void play(List<Song> songs, int index, String identity, LoopbackServer server)
            throws Exception {
        if (closed) throw new IllegalStateException("插件已停用");
        if (songs.isEmpty() || index < 0 || index >= songs.size())
            throw new IllegalArgumentException("请选择歌曲");
        if (controller == null) check();
        streams = server;
        if (proxy == null) {
            proxy = streamInterceptor(bindings);
            try {
                for (Slot s : slots) {
                    List<Object> copy = new CopyOnWriteArrayList<>((List<?>) s.field.get(s.holder));
                    copy.add(proxy);
                    s.field.set(s.holder, copy);
                }
            } catch (Exception e) {
                removeProxy();
                throw e;
            }
        }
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
        bindings.setQueue.invoke(controller, items, index);
        ownedItems.clear();
        ownedItems.addAll(items);
        bindings.prepare.invoke(controller);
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
                    if (m.isDefault()) return InvocationHandler.invokeDefault(p, m, args);
                    if (!m.equals(bindings.interceptStream))
                        throw new UnsupportedOperationException(m.toString());
                    LoopbackServer active = streams;
                    if (closed || active == null) return null;
                    String url = (String) bindings.location.invoke(args[1]);
                    if (!active.owns(url)) return null;
                    if (((Long) args[2]) != 0L || ((Long) args[3]) != 0L) return null;
                    Object result = create.invoke(rangeFactory, url, args[4], owner);
                    return box.invoke(null, result);
                });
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
        if (closed || streams == null) return null;
        Object item = currentItem.invoke(player);
        if (item == null) return null;
        String url = (String) location.invoke(item);
        if (!streams.owns(url)) return null;
        // 等宿主本轮封面/歌词加载结束，避免随后被默认空值覆盖。
        if (!completed(bindings.loadedJob) || !completed(bindings.refreshedJob)) return null;
        return lyricsLoad == null || lyricsLoad.ready(service, item) ? url : null;
    }

    private boolean completed(Field field) throws Exception {
        Object job = field.get(service);
        return job == null || (boolean) bindings.jobCompleted.invoke(job);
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
        return controller == null
                ? null
                : new Revision(
                        currentItem.invoke(player),
                        bindings.loadedJob.get(service),
                        bindings.refreshedJob.get(service),
                        lyricsLoad == null ? null : lyricsLoad.job(service));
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
            boolean applied = metadataTask.get();
            metadataTask = null;
            if (applied && url.equals(pendingLocation) && Objects.equals(revision, pendingRevision))
                return true;
        }
        if (presentation == null)
            presentation = new NativePresentation(loader, service, bindings.presentation);
        long generation = metadataEpoch.get();
        NativePresentation target = presentation;
        NativePresentation.Prepared prepared = target.prepare(cover, lyrics);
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
            if (controller != null && streams != null) {
                Object current = currentItem.invoke(player);
                if (current != null && streams.owns((String) location.invoke(current)))
                    bindings.stop.invoke(controller);
                // 仅删除本插件提交的条目，不清空宿主或其它模组队列。
                if (!ownedItems.isEmpty()) {
                    Object array = Array.newInstance(itemType, ownedItems.size());
                    for (int i = 0; i < ownedItems.size(); i++)
                        Array.set(array, i, ownedItems.get(i));
                    bindings.removeItems.invoke(controller, array);
                }
            }
        } finally {
            streams = null;
            ownedItems.clear();
            if (proxy != null) removeProxy();
        }
    }

    @Override
    public void close() throws Exception {
        closed = true;
        detach();
    }
}
