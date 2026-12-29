package vip.mystery0.spw.navidrome.host;

import java.lang.reflect.*;
import java.util.*;

/** 按 Metadata 身份、参数结构与调用关系解析宿主能力，所有入口在安装前校验。 */
public final class HostBindings {
    final HostReflection reflection;
    final Class<?> item, player, basePlayer, interceptor, source, controller, service;
    final Constructor<?> itemConstructor;
    final Method location,
            itemId,
            currentItem,
            isPlaying,
            position,
            playerState,
            sourceItem,
            createStream;
    final Field playbackSourceHolder;
    final Field playbackSource;
    final Metadata metadata;
    final Method interceptStream, setQueue, prepare, play, stop, removeItems;
    final Object rangeFactory, streamOwner;
    final Method boxResult, createFailure, exceptionOrNull;
    final List<Holder> holders;

    record Metadata(
            Field loadedJob,
            Field refreshedJob,
            Method jobCompleted,
            NativePresentation.Bindings presentation) {}

    record Holder(Field holder, Field nestedHolder, Field list) {
        Object instance(Object player) throws IllegalAccessException {
            Object outer = holder.get(player);
            return nestedHolder == null ? outer : nestedHolder.get(outer);
        }
    }

    public static void verify(ClassLoader loader) throws Exception {
        new HostBindings(loader);
    }

    HostBindings(ClassLoader loader) throws Exception {
        this(loader, true);
    }

    static HostBindings forPlayback(ClassLoader loader) throws Exception {
        return new HostBindings(loader, false);
    }

    private HostBindings(ClassLoader loader, boolean requireMetadata) throws Exception {
        service = Class.forName("com.xuncorp.voxzen.service.PlaybackService", false, loader);
        reflection = new HostReflection(loader, service);
        item = reflection.type("com.xuncorp.pisces.PiscesMediaItem");
        basePlayer = reflection.type("com.xuncorp.pisces.PiscesPlayer");
        player = reflection.type("com.xuncorp.pisces.BassPiscesPlayer");
        source = reflection.type("com.xuncorp.pisces.PiscesPlaybackSource");
        interceptor = reflection.type("com.xuncorp.pisces.bass.BassStreamInterceptor");
        controller = reflection.type("com.xuncorp.voxzen.service.PlaybackController");
        itemConstructor =
                item.getConstructor(
                        String.class,
                        String.class,
                        String.class,
                        String.class,
                        String.class,
                        String.class);
        if (!reflection
                .constructorParameterNames(item, 6)
                .equals(List.of("id", "title", "artist", "album", "albumArtist", "path")))
            throw new ReflectiveOperationException("Unsupported media constructor semantics");
        // 用不含用户数据的合成媒体验证路径 getter，而非依赖多个 String getter 的枚举顺序。
        Object sample =
                itemConstructor.newInstance(
                        "probe-id",
                        "probe-title",
                        "probe-artist",
                        "probe-album",
                        "probe-album-artist",
                        "probe-path");
        List<Method> paths = new ArrayList<>(), ids = new ArrayList<>();
        for (Method method : item.getDeclaredMethods())
            if (!Modifier.isStatic(method.getModifiers())
                    && method.getParameterCount() == 0
                    && method.getReturnType() == String.class) {
                method.setAccessible(true);
                Object value = method.invoke(sample);
                if ("probe-path".equals(value)) paths.add(method);
                if ("probe-id".equals(value)) ids.add(method);
            }
        location = only(paths, "media path getter");
        itemId = only(ids, "media identifier getter");
        currentItem =
                HostReflection.uniqueMethod(
                        basePlayer,
                        m -> m.getParameterCount() == 0 && m.getReturnType() == item,
                        "current media getter");
        Class<?> state = reflection.type("com.xuncorp.pisces.PiscesPlayer$State");
        playerState =
                HostReflection.uniqueMethod(
                        basePlayer,
                        m -> m.getParameterCount() == 0 && m.getReturnType() == state,
                        "player state getter");
        Set<String> states = new HashSet<>();
        for (Object value : state.getEnumConstants()) states.add(((Enum<?>) value).name());
        if (!states.containsAll(List.of("Ready", "Ended", "Idle")))
            throw new ReflectiveOperationException("Unsupported player states");
        // 1.21 把进度回调交给独立时钟。两版回调仍在服务中，且都可能读取远程播放。
        if (usesLyricsClock(reflection.classFile(service).metadataStrings())) {
            Class<?> clock = reflection.type("com.xuncorp.voxzen.service.PlaybackLyricsClock");
            instanceField(service, clock);
            if (!reflection.classFile(clock).metadataStrings().contains("onGetCurrentProgress"))
                throw new ReflectiveOperationException("Missing lyrics clock progress callback");
        } else {
            service.getDeclaredField("lyricsEmitter");
        }
        // 歌词可由远程播放驱动，收听计时必须读取当前本机播放器。
        boolean separateSources =
                reflection.classFile(player).metadataStrings().contains("playbackSources");
        isPlaying =
                separateSources
                        ? localPlayingGetter(reflection, basePlayer, state)
                        : playbackCallback(boolean.class);
        position = playbackCallback(long.class);
        sourceItem =
                HostReflection.uniqueMethod(
                        source,
                        m -> m.getParameterCount() == 0 && m.getReturnType() == item,
                        "source media getter");
        Method sourceAccessor;
        if (separateSources) {
            Class<?> sources = reflection.type("com.xuncorp.pisces.BassPlaybackSources");
            playbackSourceHolder = instanceField(player, sources);
            // 两个易变字段分别表示当前和交叠曲目，仅 current 暴露公开 getter。
            if (!reflection
                    .classFile(sources)
                    .metadataStrings()
                    .containsAll(List.of("current", "getCurrent", "overlapping")))
                throw new ReflectiveOperationException("Missing current playback source metadata");
            sourceAccessor =
                    HostReflection.uniqueMethod(
                            sources,
                            m ->
                                    Modifier.isPublic(m.getModifiers())
                                            && !Modifier.isStatic(m.getModifiers())
                                            && m.getParameterCount() == 0
                                            && m.getReturnType() == source,
                            "current playback source getter");
        } else {
            playbackSourceHolder = null;
            sourceAccessor =
                    HostReflection.uniqueMethod(
                            player,
                            m ->
                                    Modifier.isStatic(m.getModifiers())
                                            && Arrays.equals(
                                                    m.getParameterTypes(), new Class<?>[] {player})
                                            && m.getReturnType() == source,
                            "current source accessor");
        }
        List<ClassFile.MemberRef> fields =
                reflection
                        .classFile(sourceAccessor.getDeclaringClass())
                        .method(sourceAccessor)
                        .instructions()
                        .stream()
                        .filter(
                                i ->
                                        i.opcode() == 180
                                                && i.member()
                                                        .descriptor()
                                                        .equals(source.descriptorString()))
                        .map(ClassFile.Instruction::member)
                        .distinct()
                        .toList();
        playbackSource = reflection.referencedField(only(fields, "current source field"));
        if (playbackSource.getDeclaringClass() != sourceAccessor.getDeclaringClass())
            throw new ReflectiveOperationException("Unexpected current source owner");
        if (separateSources && !Modifier.isVolatile(playbackSource.getModifiers()))
            throw new ReflectiveOperationException("Current playback source is not volatile");
        Class<?> context = reflection.type("com.xuncorp.pisces.PlatformContext"),
                continuation = reflection.type("kotlin.coroutines.Continuation");
        interceptStream =
                HostReflection.uniqueMethod(
                        interceptor,
                        m ->
                                Modifier.isAbstract(m.getModifiers())
                                        && Arrays.equals(
                                                m.getParameterTypes(),
                                                new Class<?>[] {
                                                    context,
                                                    item,
                                                    long.class,
                                                    long.class,
                                                    int.class,
                                                    continuation
                                                })
                                        && m.getReturnType() == Object.class,
                        "stream interceptor");
        for (Method method : interceptor.getMethods()) {
            if (Modifier.isAbstract(method.getModifiers()) && !method.equals(interceptStream))
                throw new ReflectiveOperationException(
                        "Unsupported abstract stream interceptor operation");
        }
        Class<?> range = reflection.type("com.xuncorp.voxzen.cast.HttpRangeBassStream"),
                owner = reflection.type("com.xuncorp.voxzen.cast.HttpRangeStreamOwner");
        createStream =
                HostReflection.uniqueMethod(
                        range,
                        m ->
                                Arrays.equals(
                                                m.getParameterTypes(),
                                                new Class<?>[] {String.class, int.class, owner})
                                        && m.getReturnType() == Object.class,
                        "range stream factory");
        // 占位曲目不属于 MV 或远程控制会话，不能随这两类流一起被宿主中止。
        rangeFactory = range.getField("INSTANCE").get(null);
        streamOwner = owner.getField("Unspecified").get(null);
        Class<?> result = reflection.type("kotlin.Result");
        boxResult = result.getMethod("box-impl", Object.class);
        exceptionOrNull = result.getMethod("exceptionOrNull-impl", Object.class);
        createFailure = reflection.type("kotlin.ResultKt").getMethod("createFailure", Throwable.class);
        List<Holder> found = new ArrayList<>();
        for (Class<?> current = player;
                current != null && current != Object.class;
                current = current.getSuperclass()) {
            for (Field outer : current.getDeclaredFields()) {
                if (Modifier.isStatic(outer.getModifiers())
                        || outer.getType().isPrimitive()
                        || outer.getType().getName().startsWith("java.")) continue;
                for (Field nested : outer.getType().getDeclaredFields()) {
                    if (isInterceptorList(nested)) {
                        outer.setAccessible(true);
                        nested.setAccessible(true);
                        found.add(new Holder(outer, null, nested));
                    }
                }
            }
        }
        if (reflection
                .classFile(player)
                .metadataStrings()
                .contains("Lcom/xuncorp/pisces/automix/AutomixController;")) {
            Class<?> automix = reflection.type("com.xuncorp.pisces.automix.AutomixController");
            Class<?> analyzer =
                    reflection.type("com.xuncorp.pisces.morvanium.PiscesMorvaniumAnalyzer");
            Field nested = instanceField(automix, analyzer);
            Field list =
                    HostReflection.uniqueField(
                            analyzer, this::isInterceptorList, "analysis stream interceptors");
            found.add(new Holder(instanceField(player, automix), nested, list));
        }
        if (found.size() != 3)
            throw new ReflectiveOperationException(
                    "Expected three stream interceptor owners, found " + found.size());
        holders = List.copyOf(found);
        setQueue = controller.getMethod("setPlaybackQueue", List.class, int.class);
        prepare = controller.getMethod("prepare");
        play = controller.getMethod("play");
        stop = controller.getMethod("stop");
        removeItems =
                controller.getMethod("removeMediaItems", Array.newInstance(item, 0).getClass());
        metadata = resolveMetadata(requireMetadata);
    }

    // 实际播放允许单独停用元数据发布，安装包兼容性检查仍须验证全部入口。
    private Metadata resolveMetadata(boolean required) throws Exception {
        try {
            Class<?> job = reflection.type("kotlinx.coroutines.Job");
            return new Metadata(
                    jobField("onLoadedJob", job),
                    jobField("onCurrentMediaItemDataRefreshedJob", job),
                    job.getMethod("isCompleted"),
                    new NativePresentation.Bindings(reflection, service));
        } catch (Exception | LinkageError failure) {
            if (required) throw failure;
            System.err.println(
                    "[SPW Navidrome] Native metadata disabled: "
                            + failure.getClass().getSimpleName());
            return null;
        }
    }

    static boolean usesLyricsClock(List<String> metadata) throws ReflectiveOperationException {
        boolean clock = metadata.contains("lyricsClock");
        if (clock == metadata.contains("lyricsEmitter"))
            throw new ReflectiveOperationException("Expected unique lyrics timing metadata");
        return clock;
    }

    private static Field instanceField(Class<?> owner, Class<?> type)
            throws ReflectiveOperationException {
        return HostReflection.uniqueField(
                owner,
                f ->
                        !Modifier.isStatic(f.getModifiers())
                                && Modifier.isFinal(f.getModifiers())
                                && f.getType() == type,
                "holder for " + type.getName());
    }

    private Field jobField(String name, Class<?> job) throws ReflectiveOperationException {
        return HostReflection.uniqueField(
                service,
                f ->
                        f.getName().equals(name)
                                && !Modifier.isStatic(f.getModifiers())
                                && f.getType() == job,
                name);
    }

    static Method localPlayingGetter(HostReflection reflection, Class<?> player, Class<?> state)
            throws Exception {
        ClassFile code = reflection.classFile(player);
        if (!code.metadataStrings().containsAll(List.of("getIsPlaying", "lastReportedIsPlaying")))
            throw new ReflectiveOperationException("Missing player activity metadata");
        Method getter =
                HostReflection.uniqueMethod(
                        player,
                        m ->
                                Modifier.isPublic(m.getModifiers())
                                        && Modifier.isAbstract(m.getModifiers())
                                        && m.getParameterCount() == 0
                                        && m.getReturnType() == boolean.class,
                        "local player activity getter");
        // 优化器可能裁掉其他抽象布尔方法。核实留下的 getter 确由原生状态回调采样和记录。
        var playerRead = new ClassFile.MemberRef(code.name(), getter.getName(), "()Z");
        var store =
                new ClassFile.MemberRef("java/util/concurrent/atomic/AtomicBoolean", "set", "(Z)V");
        HostReflection.uniqueMethod(
                player,
                m -> {
                    if (Modifier.isStatic(m.getModifiers())
                            || m.getReturnType() != void.class
                            || !Arrays.equals(m.getParameterTypes(), new Class<?>[] {state}))
                        return false;
                    var calls = code.method(m).instructions();
                    return calls.stream()
                                    .anyMatch(
                                            i -> i.opcode() == 182 && playerRead.equals(i.member()))
                            && calls.stream()
                                    .anyMatch(i -> i.opcode() == 182 && store.equals(i.member()));
                },
                "local activity state callback");
        return getter;
    }

    private boolean isInterceptorList(Field field) {
        return !Modifier.isStatic(field.getModifiers())
                && field.getType() == List.class
                && field.getGenericType() instanceof ParameterizedType generic
                && Arrays.equals(generic.getActualTypeArguments(), new Type[] {interceptor});
    }

    private Method playbackCallback(Class<?> returns) throws Exception {
        String semantic = returns == long.class ? "getPosition" : "getIsPlaying";
        if (!reflection.classFile(basePlayer).metadataStrings().contains(semantic))
            throw new ReflectiveOperationException("Missing playback callback metadata");
        Method lambda =
                HostReflection.uniqueMethod(
                        service,
                        m ->
                                Modifier.isStatic(m.getModifiers())
                                        && m.getReturnType() == returns
                                        && Arrays.equals(
                                                m.getParameterTypes(), new Class<?>[] {service}),
                        "lyrics playback callback");
        List<ClassFile.MemberRef> calls =
                reflection.classFile(service).method(lambda).instructions().stream()
                        .filter(
                                i ->
                                        i.member() != null
                                                && i.opcode() >= 182
                                                && i.opcode() <= 185
                                                && i.member()
                                                        .owner()
                                                        .equals(
                                                                basePlayer
                                                                        .getName()
                                                                        .replace('.', '/'))
                                                && i.member()
                                                        .descriptor()
                                                        .equals("()" + returns.descriptorString()))
                        .map(ClassFile.Instruction::member)
                        .distinct()
                        .toList();
        return reflection.referencedMethod(only(calls, "local playback callback target"));
    }

    static <T> T only(List<T> matches, String label) throws ReflectiveOperationException {
        if (matches.size() != 1)
            throw new ReflectiveOperationException(
                    "Expected unique " + label + ", found " + matches.size());
        return matches.getFirst();
    }
}
