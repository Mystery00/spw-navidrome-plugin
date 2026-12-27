package vip.mystery0.spw.navidrome.host;

import java.lang.reflect.*;
import java.util.Arrays;
import java.util.List;

/** 动态解析封面所有权与歌词发射器；仅由串行宿主线程调用。 */
final class NativePresentation {
    @FunctionalInterface
    interface Current {
        boolean check() throws Exception;
    }

    private final ClassLoader loader;
    private final Object service, monitor, cache, lock;
    private final Field imageOwner;
    private final Class<?> ownerType, monitorType;
    private final Method sourceChanged;
    private final CoverUpdate updateImage;
    private final LyricsLoad lyricsLoad;
    private final Object lyricsLock, lyricsState;
    private final Method stateValue;
    private Object ours, ourDocument;
    private String ourSourceId;
    private final LyricsBindings lyrics;
    private final Field emitterField;

    /** 1.20 的封面事件携带宿主媒体 ID；旧宿主只接收图片。 */
    static record CoverUpdate(Method method, boolean tagged) {
        static CoverUpdate resolve(Class<?> api, Class<?> monitor, Class<?> owner)
                throws ReflectiveOperationException {
            Method method =
                    HostReflection.uniqueMethod(
                            api,
                            m ->
                                    Modifier.isStatic(m.getModifiers())
                                            && m.getReturnType() == void.class
                                            && (Arrays.equals(
                                                            m.getParameterTypes(),
                                                            new Class<?>[] {monitor, owner})
                                                    || Arrays.equals(
                                                            m.getParameterTypes(),
                                                            new Class<?>[] {
                                                                monitor, owner, String.class
                                                            })),
                            "cover update");
            return new CoverUpdate(method, method.getParameterCount() == 3);
        }

        void publish(Object monitor, Object image, String sourceId) throws Exception {
            if (tagged) {
                method.invoke(null, monitor, image, sourceId);
            } else {
                method.invoke(null, monitor, image);
            }
        }
    }

    /** 1.20 独立歌词加载器；与宿主共用其锁、回调和当前曲目的加载任务。 */
    static final class LyricsLoad {
        private final Field loader, lock, item, job, apply, content;
        private final Method completed, invoke;

        static LyricsLoad resolve(HostReflection reflection, Class<?> service) throws Exception {
            Class<?> content;
            try {
                content = reflection.type("com.xuncorp.voxzen.service.PlaybackLyricsContent");
            } catch (ClassNotFoundException oldHost) {
                return null;
            }
            return new LyricsLoad(reflection, service, content);
        }

        private LyricsLoad(HostReflection reflection, Class<?> service, Class<?> contentType)
                throws Exception {
            if (!reflection
                    .constructorParameterNames(contentType, 2)
                    .equals(List.of("sourceId", "document"))) {
                throw new ReflectiveOperationException("Unsupported lyrics content identity");
            }
            Class<?> type = reflection.type("com.xuncorp.voxzen.service.PlaybackLyricsLoader");
            Class<?> jobType = reflection.type("kotlinx.coroutines.Job");
            Class<?> function = reflection.type("kotlin.jvm.functions.Function2");
            Class<?> state = reflection.type("kotlinx.coroutines.flow.StateFlow");
            loader = instanceField(service, type);
            lock = instanceField(type, Object.class);
            job = instanceField(type, jobType);
            item = instanceField(type, reflection.type("com.xuncorp.pisces.PiscesMediaItem"));
            apply =
                    genericField(
                            type,
                            function,
                            String.class,
                            reflection.type("com.xuncorp.spc.lyrics.LyricsDocument"),
                            reflection.type("kotlin.Unit"));
            content = genericField(service, state, contentType);
            completed = jobType.getMethod("isCompleted");
            invoke = function.getMethod("invoke", Object.class, Object.class);
        }

        private static Field instanceField(Class<?> owner, Class<?> type)
                throws ReflectiveOperationException {
            return HostReflection.uniqueField(
                    owner,
                    f -> !Modifier.isStatic(f.getModifiers()) && f.getType() == type,
                    "lyrics loader " + type.getSimpleName());
        }

        private static Field genericField(Class<?> owner, Class<?> type, Class<?>... arguments)
                throws ReflectiveOperationException {
            return HostReflection.uniqueField(
                    owner,
                    f ->
                            !Modifier.isStatic(f.getModifiers())
                                    && f.getType() == type
                                    && f.getGenericType() instanceof ParameterizedType generic
                                    && Arrays.equals(generic.getActualTypeArguments(), arguments),
                    "lyrics " + type.getSimpleName());
        }

        Object job(Object service) throws Exception {
            Object instance = loader.get(service);
            synchronized (lock.get(instance)) {
                return job.get(instance);
            }
        }

        boolean ready(Object service, Object expectedItem) throws Exception {
            Object instance = loader.get(service);
            synchronized (lock.get(instance)) {
                Object pending = job.get(instance);
                return expectedItem != null
                        && item.get(instance) == expectedItem
                        && pending != null
                        && (boolean) completed.invoke(pending);
            }
        }

        void publish(Object service, String sourceId, Object document) throws Exception {
            invoke.invoke(apply.get(loader.get(service)), sourceId, document);
        }
    }

    private static final class LyricsBindings {
        final Class<?> document;
        final Method empty, parse, stop, set, refresh, update;

        LyricsBindings(HostReflection reflection, Class<?> service, boolean tagged)
                throws Exception {
            document = reflection.type("com.xuncorp.spc.lyrics.LyricsDocument");
            empty =
                    HostReflection.uniqueMethod(
                            document,
                            m ->
                                    Modifier.isStatic(m.getModifiers())
                                            && m.getParameterCount() == 0
                                            && m.getReturnType() == document,
                            "empty lyrics document");
            Class<?> parser = reflection.type("com.xuncorp.spc.lyrics.spl.SplDecoder");
            parse =
                    HostReflection.uniqueMethod(
                            parser,
                            m ->
                                    Modifier.isStatic(m.getModifiers())
                                            && java.util.Arrays.equals(
                                                    m.getParameterTypes(),
                                                    new Class<?>[] {String.class})
                                            && m.getReturnType() == document,
                            "lyrics parser");
            if (tagged) {
                // 新宿主回调统一更新内容流、播放监视器与歌词发射器。
                stop = set = refresh = update = null;
                return;
            }
            Class<?> emitter = service.getDeclaredField("lyricsEmitter").getType();
            set =
                    HostReflection.uniqueMethod(
                            emitter,
                            m ->
                                    !Modifier.isStatic(m.getModifiers())
                                            && java.util.Arrays.equals(
                                                    m.getParameterTypes(),
                                                    new Class<?>[] {document})
                                            && m.getReturnType() == void.class,
                            "lyrics document setter");
            ClassFile bytecode = reflection.classFile(emitter);
            java.util.List<Method> stops = new java.util.ArrayList<>(),
                    refreshes = new java.util.ArrayList<>();
            var setterCalls =
                    bytecode.method(set).instructions().stream()
                            .filter(
                                    i ->
                                            i.opcode() == 183
                                                    && i.member()
                                                            .owner()
                                                            .equals(
                                                                    emitter.getName()
                                                                            .replace('.', '/')))
                            .map(ClassFile.Instruction::member)
                            .toList();
            var tick = HostBindings.only(setterCalls, "lyrics emitter update target");
            for (Method method : emitter.getDeclaredMethods()) {
                if (method.getReturnType() != void.class) continue;
                var instructions = bytecode.method(method).instructions();
                if (!Modifier.isStatic(method.getModifiers())
                        && Modifier.isPublic(method.getModifiers())
                        && method.getParameterCount() == 0
                        && instructions.stream()
                                .anyMatch(
                                        i ->
                                                i.member() != null
                                                        && i.member()
                                                                .owner()
                                                                .equals(
                                                                        "kotlinx/coroutines/Job$DefaultImpls")
                                                        && i.member()
                                                                .name()
                                                                .equals("cancel$default")))
                    stops.add(method);
                if (Modifier.isStatic(method.getModifiers())
                        && java.util.Arrays.equals(
                                method.getParameterTypes(), new Class<?>[] {emitter})
                        && instructions.stream().anyMatch(i -> tick.equals(i.member())))
                    refreshes.add(method);
            }
            stop = HostBindings.only(stops, "lyrics emitter cancellation");
            refresh = HostBindings.only(refreshes, "lyrics emitter refresh");
            stop.setAccessible(true);
            refresh.setAccessible(true);
            Class<?> monitor = reflection.type("com.xuncorp.voxzen.service.PlaybackMonitor");
            update = monitor.getMethod("updateLyricsDocument$Voxzen_composeApp", document);
        }
    }

    static final class Bindings {
        final LyricsLoad load;
        final CoverUpdate cover;
        final LyricsBindings lyrics;
        final Class<?> owner, monitor;
        final Constructor<?> wrapBitmap;
        final Method decode, asBitmap;
        final Field decoder;

        Bindings(HostReflection reflection, Class<?> service) throws Exception {
            owner = reflection.type("com.xuncorp.voxzen.image.RefCountedImageBitmap");
            monitor = reflection.type("com.xuncorp.voxzen.service.PlaybackMonitor");
            cover =
                    CoverUpdate.resolve(
                            reflection.type("com.xuncorp.voxzen.service.PlaybackMonitorKt"),
                            monitor,
                            owner);
            load = LyricsLoad.resolve(reflection, service);
            if (cover.tagged() != (load != null)) {
                throw new ReflectiveOperationException(
                        "Inconsistent source-tagged metadata capabilities");
            }
            if (cover.tagged()) {
                Class<?> content =
                        reflection.type("com.xuncorp.voxzen.service.PlaybackCoverContent");
                content.getConstructor(String.class, owner);
                if (!reflection
                        .constructorParameterNames(content, 2)
                        .equals(List.of("sourceId", "bitmap"))) {
                    throw new ReflectiveOperationException("Unsupported cover content identity");
                }
            }
            lyrics = new LyricsBindings(reflection, service, load != null);
            wrapBitmap = owner.getConstructor(reflection.type("org.jetbrains.skia.Bitmap"));
            Class<?> util = reflection.type("com.xuncorp.voxzen.util.ImageBitmapUtil");
            decoder = util.getField("INSTANCE");
            decode =
                    util.getMethod(
                            "decodeToExactSize", byte[].class, int.class, int.class, boolean.class);
            asBitmap =
                    reflection
                            .type("androidx.compose.ui.graphics.SkiaImageAsset_skikoKt")
                            .getMethod(
                                    "asSkiaBitmap",
                                    reflection.type("androidx.compose.ui.graphics.ImageBitmap"));
        }
    }

    final class Prepared implements AutoCloseable {
        Object owner;
        final Object document;
        final boolean coverOnly;

        Prepared(Object owner, Object document, boolean coverOnly) {
            this.owner = owner;
            this.document = document;
            this.coverOnly = coverOnly;
        }

        public void close() throws Exception {
            if (owner != null) {
                ((AutoCloseable) owner).close();
                owner = null;
            }
        }
    }

    private final Bindings bindings;

    NativePresentation(ClassLoader loader, Object service, Bindings bindings) throws Exception {
        this.loader = loader;
        this.service = service;
        this.bindings = bindings;
        lyrics = bindings.lyrics;
        lyricsLoad = bindings.load;
        emitterField = lyricsLoad == null ? field("lyricsEmitter") : null;
        ownerType = bindings.owner;
        monitorType = bindings.monitor;
        monitor = monitorType.getField("INSTANCE").get(null);
        cache =
                type("com.xuncorp.voxzen.image.ScaledImageBitmapCacheKt")
                        .getMethod("getSharedScaledImageBitmapCache")
                        .invoke(null);
        sourceChanged = cache.getClass().getMethod("onSourceChanged", ownerType);
        updateImage = bindings.cover;
        lyricsLock =
                lyricsLoad == null ? this : lyricsLoad.lock.get(lyricsLoad.loader.get(service));
        lyricsState =
                lyricsLoad == null
                        ? monitorType.getMethod("getLyricsDocument").invoke(monitor)
                        : lyricsLoad.content.get(service);
        stateValue = type("kotlinx.coroutines.flow.StateFlow").getMethod("getValue");
        imageOwner = field("imageBitmapOwner");
        lock = field("imageBitmapOwnerLock").get(service);
    }

    private Class<?> type(String name) throws Exception {
        return Class.forName(name, false, loader);
    }

    private Field field(String name) throws Exception {
        Field f = service.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    Prepared prepare(byte[] cover, String lyrics, boolean coverOnly) throws Exception {
        Object owner = null;
        if (cover != null) {
            Object image =
                    bindings.decode.invoke(bindings.decoder.get(null), cover, 1024, 1024, false);
            if (image != null) {
                owner = bindings.wrapBitmap.newInstance(bindings.asBitmap.invoke(null, image));
            }
        }
        // 原生曲库歌词由播放扩展点或宿主提供，不构造空歌词覆盖它。
        if (coverOnly) return new Prepared(owner, null, true);
        try {
            Object parsed =
                    lyrics == null || lyrics.isBlank()
                            ? this.lyrics.empty.invoke(null)
                            : this.lyrics.parse.invoke(null, lyrics);
            return new Prepared(owner, parsed, false);
        } catch (Exception | LinkageError e) {
            if (owner != null) ((AutoCloseable) owner).close();
            throw e;
        }
    }

    boolean publish(Prepared prepared, String sourceId, Current current) throws Exception {
        try {
            if (prepared.coverOnly && prepared.owner == null) return true;
            synchronized (lock) {
                if (!current.check()) return false;
                Object previous = imageOwner.get(service);
                imageOwner.set(service, prepared.owner);
                ours = prepared.owner;
                prepared.owner = null;
                sourceChanged.invoke(cache, ours);
                ourSourceId = sourceId;
                updateImage.publish(monitor, ours, sourceId);
                if (previous != null && previous != ours) ((AutoCloseable) previous).close();
            }
            if (prepared.coverOnly) return true;
            synchronized (lyricsLock) {
                if (!current.check()) return false;
                Object previous = stateValue.invoke(lyricsState);
                applyLyrics(sourceId, prepared.document);
                Object applied = stateValue.invoke(lyricsState);
                if (applied != previous) {
                    ourDocument = applied;
                } else if (applied != ourDocument) {
                    ourDocument = null;
                }
            }
            System.out.println("[SPW Navidrome] Native metadata applied: cover=" + (ours != null));
            return true;
        } finally {
            prepared.close();
        }
    }

    private void applyLyrics(String sourceId, Object parsed) throws Exception {
        if (lyricsLoad != null) {
            lyricsLoad.publish(service, sourceId, parsed);
            return;
        }
        Object emitter = emitterField.get(service);
        lyrics.stop.invoke(emitter);
        lyrics.update.invoke(monitor, parsed);
        lyrics.set.invoke(emitter, parsed);
        lyrics.refresh.invoke(null, emitter);
    }

    void clearOwned() throws Exception {
        synchronized (lock) {
            if (ours != null && imageOwner.get(service) == ours) {
                imageOwner.set(service, null);
                sourceChanged.invoke(cache, new Object[] {null});
                updateImage.publish(monitor, null, ourSourceId);
                ((AutoCloseable) ours).close();
            }
            ours = null;
        }
        synchronized (lyricsLock) {
            if (ourDocument != null && stateValue.invoke(lyricsState) == ourDocument) {
                applyLyrics(null, lyrics.empty.invoke(null));
            }
            ourDocument = null;
        }
    }
}
