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

    /** 旧宿主用 JVM 监视器；新宿主发布时试锁，避免主线程等待后台解码。 */
    record CoverLock(Method tryLock, Method unlock) {
        boolean run(Object lock, Current action) throws Exception {
            if (tryLock == null) {
                synchronized (lock) {
                    return action.check();
                }
            }
            if (!(boolean) tryLock.invoke(lock, this)) return false;
            try {
                return action.check();
            } finally {
                unlock.invoke(lock, this);
            }
        }
    }

    /** 1.21 的本地重解码会把占位文件的空封面重新发布。只在本插件持有图片时暂停它。 */
    static final class CoverSource {
        private final Field id;
        private String paused;

        CoverSource(Field id) {
            this.id = id;
        }

        boolean pause(Object service, String sourceId, boolean replacingOurs) throws Exception {
            if (id == null) return true;
            String local = (String) id.get(service);
            if (local != null && !local.equals(sourceId)) return false;
            if (local != null) id.set(service, null);
            if (!replacingOurs || local != null || !java.util.Objects.equals(paused, sourceId)) {
                paused = local;
            }
            return true;
        }

        void restore(Object service) throws Exception {
            if (paused != null && id.get(service) == null) id.set(service, paused);
            paused = null;
        }
    }

    private final ClassLoader loader;
    private final Object service, monitor, cache, lock;
    private final Field imageOwner;
    private final CoverSource coverSource;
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

    /** 1.20 起封面事件携带媒体 ID，1.21 还区分新封面和同一封面的分辨率调整。 */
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
                                                            })
                                                    || Arrays.equals(
                                                            m.getParameterTypes(),
                                                            new Class<?>[] {
                                                                monitor,
                                                                owner,
                                                                String.class,
                                                                boolean.class
                                                            })),
                            "cover update");
            return new CoverUpdate(method, method.getParameterCount() >= 3);
        }

        boolean hasTierChange() {
            return method.getParameterCount() == 4;
        }

        void publish(Object monitor, Object image, String sourceId) throws Exception {
            if (hasTierChange()) {
                // 新图及撤回均不能复用宿主上一张封面的 artworkKey。
                method.invoke(null, monitor, image, sourceId, false);
            } else if (tagged) {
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
        private final Constructor<?> wrapContent;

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
            Class<?> type = reflection.type("com.xuncorp.voxzen.service.PlaybackLyricsLoader");
            Class<?> jobType = reflection.type("kotlinx.coroutines.Job");
            Class<?> document = reflection.type("com.xuncorp.spc.lyrics.LyricsDocument");
            Class<?> unit = reflection.type("kotlin.Unit");
            Class<?> state = reflection.type("kotlinx.coroutines.flow.StateFlow");
            loader = instanceField(service, type);
            lock = instanceField(type, Object.class);
            job = instanceField(type, jobType);
            item = instanceField(type, reflection.type("com.xuncorp.pisces.PiscesMediaItem"));
            if (reflection.classFile(contentType).metadataStrings().contains("source")) {
                if (!reflection
                        .constructorParameterNames(contentType, 4)
                        .equals(List.of("sourceId", "document", "source", "path"))) {
                    throw new ReflectiveOperationException("Unsupported lyrics content identity");
                }
                wrapContent =
                        contentType.getConstructor(
                                String.class,
                                document,
                                reflection.type("com.xuncorp.voxzen.lyrics.LyricsResult"),
                                String.class,
                                int.class,
                                reflection.type("kotlin.jvm.internal.DefaultConstructorMarker"));
                Class<?> function = reflection.type("kotlin.jvm.functions.Function1");
                apply = genericField(type, function, contentType, unit);
                invoke = function.getMethod("invoke", Object.class);
            } else {
                if (!reflection
                        .constructorParameterNames(contentType, 2)
                        .equals(List.of("sourceId", "document"))) {
                    throw new ReflectiveOperationException("Unsupported lyrics content identity");
                }
                wrapContent = null;
                Class<?> function = reflection.type("kotlin.jvm.functions.Function2");
                apply = genericField(type, function, String.class, document, unit);
                invoke = function.getMethod("invoke", Object.class, Object.class);
            }
            content = genericField(service, state, contentType);
            completed = jobType.getMethod("isCompleted");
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
            Object callback = apply.get(loader.get(service));
            if (wrapContent == null) {
                invoke.invoke(callback, sourceId, document);
            } else {
                // 采用宿主默认来源和空路径，不将带有会话标识的回环地址写进歌词信息。
                Object value =
                        wrapContent.newInstance(sourceId, document, null, null, 0b1100, null);
                invoke.invoke(callback, value);
            }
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
        final Field imageOwner, imageLock, decodeSource;
        final CoverLock coverLock;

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
                List<String> names;
                if (cover.hasTierChange()) {
                    content.getConstructor(String.class, owner, Object.class);
                    names = List.of("sourceId", "bitmap", "artworkKey");
                } else {
                    content.getConstructor(String.class, owner);
                    names = List.of("sourceId", "bitmap");
                }
                if (!reflection.constructorParameterNames(content, names.size()).equals(names)) {
                    throw new ReflectiveOperationException("Unsupported cover content identity");
                }
            }
            imageOwner =
                    HostReflection.uniqueField(
                            service,
                            f -> !Modifier.isStatic(f.getModifiers()) && f.getType() == owner,
                            "cover owner");
            if (cover.hasTierChange()) {
                Class<?> mutex = reflection.type("kotlinx.coroutines.sync.Mutex");
                imageLock = serviceField(reflection, service, "imageDecodeMutex", mutex);
                decodeSource =
                        serviceField(reflection, service, "imageBitmapSourceId", String.class);
                coverLock =
                        new CoverLock(
                                mutex.getMethod("tryLock", Object.class),
                                mutex.getMethod("unlock", Object.class));
            } else {
                imageLock = serviceField(reflection, service, "imageBitmapOwnerLock", Object.class);
                decodeSource = null;
                coverLock = new CoverLock(null, null);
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

        private static Field serviceField(
                HostReflection reflection, Class<?> service, String name, Class<?> type)
                throws Exception {
            if (!reflection.classFile(service).metadataStrings().contains(name)) {
                throw new ReflectiveOperationException("Missing cover metadata: " + name);
            }
            return HostReflection.uniqueField(
                    service,
                    f ->
                            !Modifier.isStatic(f.getModifiers())
                                    && f.getName().equals(name)
                                    && f.getType() == type,
                    "cover field " + name);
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
        imageOwner = bindings.imageOwner;
        coverSource = new CoverSource(bindings.decodeSource);
        lock = bindings.imageLock.get(service);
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
            boolean published =
                    bindings.coverLock.run(
                            lock,
                            () -> {
                                if (!current.check()) return false;
                                Object previous = imageOwner.get(service);
                                boolean replacingOurs = previous != null && previous == ours;
                                if (prepared.owner != null) {
                                    if (!coverSource.pause(service, sourceId, replacingOurs))
                                        return false;
                                } else if (replacingOurs) {
                                    coverSource.restore(service);
                                }
                                imageOwner.set(service, prepared.owner);
                                ours = prepared.owner;
                                prepared.owner = null;
                                sourceChanged.invoke(cache, ours);
                                ourSourceId = sourceId;
                                updateImage.publish(monitor, ours, sourceId);
                                if (previous != null && previous != ours)
                                    ((AutoCloseable) previous).close();
                                return true;
                            });
            if (!published) return false;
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

    private boolean clearCover() throws Exception {
        if (ours != null && imageOwner.get(service) == ours) {
            coverSource.restore(service);
            imageOwner.set(service, null);
            sourceChanged.invoke(cache, new Object[] {null});
            updateImage.publish(monitor, null, ourSourceId);
            ((AutoCloseable) ours).close();
        }
        ours = null;
        return true;
    }

    void clearOwned() throws Exception {
        synchronized (lyricsLock) {
            if (ourDocument != null && stateValue.invoke(lyricsState) == ourDocument) {
                applyLyrics(null, lyrics.empty.invoke(null));
            }
            ourDocument = null;
        }
        if (ours != null && !bindings.coverLock.run(lock, this::clearCover)) {
            // 仅卸载时锁冲突需要挂起等待；纯 Java 接入层不直接依赖 Kotlin 协程。
            Class.forName(NativePresentation.class.getPackageName() + ".NativeCoverCleanup")
                    .getMethod("schedule", bindings.imageLock.getType(), Current.class)
                    .invoke(null, lock, (Current) this::clearCover);
        }
    }
}
