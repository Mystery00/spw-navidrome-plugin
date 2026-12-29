package vip.mystery0.spw.navidrome.host;

import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.net.InetSocketAddress;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** 对实际安装包做不启动播放服务的能力检查，不启动音频引擎。 */
public final class HostBindingsTest {
    public static void main(String[] args) throws Throwable {
        verifyTimingMetadata();
        try (var loader =
                new URLClassLoader(
                        new java.net.URL[] {Path.of(args[0]).toUri().toURL()},
                        ClassLoader.getPlatformClassLoader())) {
            var bindings = new HostBindings(loader);
            verifyPlaybackAccess(bindings);
            Object sample =
                    bindings.itemConstructor.newInstance(
                            "test-id", "T", "A", "B", "C", "test-path");
            if (!"test-id".equals(bindings.itemId.invoke(sample)))
                throw new AssertionError("Incorrect source identifier");
            Object proxy = new ReflectiveHost("test", loader).streamInterceptor(bindings);
            for (var method : bindings.interceptor.getMethods()) {
                if (!method.isDefault()
                        || !Arrays.equals(
                                method.getParameterTypes(), new Class<?>[] {bindings.item}))
                    continue;
                Object expected = InvocationHandler.invokeDefault(proxy, method, sample);
                if (!Objects.equals(expected, method.invoke(proxy, sample)))
                    throw new AssertionError("Interceptor default was not preserved");
            }
            if (bindings.interceptStream.invoke(proxy, null, sample, 0L, 0L, 0, null) != null)
                throw new AssertionError("Interceptor claimed a stream outside its session");

            // 验证认领占位路径时 canReopenIndependently 返回 true，而非本插件路径保持默认。
            ReflectiveHost hostWithStub = new ReflectiveHost("test", loader);
            IndexedResolver resolver = new IndexedResolver();
            hostWithStub.setStubResolver(resolver);
            Object stubProxy = hostWithStub.installProxy(bindings);
            Object ownedItem =
                    bindings.itemConstructor.newInstance(
                            "owned-id", "T", "A", "B", "C", "stub-owned-path");
            for (var method : bindings.interceptor.getMethods()) {
                if (method.isDefault()
                        && method.getReturnType() == boolean.class
                        && Arrays.equals(
                                method.getParameterTypes(), new Class<?>[] {bindings.item})) {
                    if (!Boolean.TRUE.equals(method.invoke(stubProxy, ownedItem)))
                        throw new AssertionError("Owned stub item should allow independent reopen");
                    if (!Boolean.FALSE.equals(method.invoke(stubProxy, sample)))
                        throw new AssertionError("Unowned item must keep default reopen behavior");
                }
            }
            verifyStubOpen(bindings, hostWithStub, stubProxy, ownedItem, resolver);
            verifyStubOwnership();
            verifyMissingDecoder(loader, bindings);
            System.out.println("PASS dynamic host bindings against supplied host");
        }
    }

    private static final class IndexedResolver implements StubMediaResolver {
        boolean indexed = true;
        String account, route;
        Runnable onResolve;

        @Override
        public boolean hasStubs() {
            return indexed;
        }

        @Override
        public boolean ownsPath(String path) {
            return indexed && "stub-owned-path".equals(path);
        }

        @Override
        public boolean ownsFile(java.io.File file) {
            return false;
        }

        @Override
        public String resolveStreamUrl(String path) {
            String url = "owner".equals(account) ? route : null;
            if (onResolve != null) onResolve.run();
            return url;
        }

        @Override
        public CoverResult resolveCover(java.io.File file) {
            return CoverResult.UNHANDLED;
        }

        @Override
        public String resolveLyrics(String path) {
            return null;
        }
    }

    private static void verifyTimingMetadata() throws Exception {
        if (HostBindings.usesLyricsClock(List.of("lyricsEmitter"))
                || !HostBindings.usesLyricsClock(List.of("lyricsClock"))) {
            throw new AssertionError("Wrong lyrics timing provider");
        }
        for (var invalid :
                List.of(List.of("lyricsLoader"), List.of("lyricsClock", "lyricsEmitter"))) {
            try {
                HostBindings.usesLyricsClock(invalid);
                throw new AssertionError("Missing or ambiguous timing metadata accepted");
            } catch (ReflectiveOperationException expected) {
                // 两套计时入口必须且只能存在一套。
            }
        }
    }

    private static void verifyMissingDecoder(URLClassLoader loader, HostBindings bindings)
            throws Exception {
        // 只在隔离的类加载器中模拟宿主移除封面解码入口。
        String decoder = bindings.metadata.presentation().decoder.getDeclaringClass().getName();
        try (var partial =
                new URLClassLoader(loader.getURLs(), loader.getParent()) {
                    @Override
                    protected Class<?> loadClass(String name, boolean resolve)
                            throws ClassNotFoundException {
                        if (name.equals(decoder)) throw new ClassNotFoundException(name);
                        return super.loadClass(name, resolve);
                    }
                }) {
            try {
                HostBindings.verify(partial);
                throw new AssertionError("ABI check ignored the missing image decoder");
            } catch (ClassNotFoundException expected) {
                if (!decoder.equals(expected.getMessage())) throw expected;
            }
            HostBindings playback = HostBindings.forPlayback(partial);
            if (playback.metadata != null) {
                throw new AssertionError("Incomplete native metadata bindings accepted");
            }
            verifyPlaybackAccess(playback);
            Object proxy = new ReflectiveHost("test", partial).streamInterceptor(playback);
            Object item = playback.itemConstructor.newInstance("id", "T", "A", "B", "C", "path");
            if (playback.interceptStream.invoke(proxy, null, item, 0L, 0L, 0, null) != null) {
                throw new AssertionError("Fallback intercepted a foreign stream");
            }
        }
    }

    /** 核对启动时实际读取的控制器、服务和播放器类型，不初始化宿主单例。 */
    private static void verifyPlaybackAccess(HostBindings bindings) throws Exception {
        var service = bindings.controller.getDeclaredField("service");
        if (!Modifier.isStatic(service.getModifiers())
                || service.getType() != bindings.service
                || bindings.service.getMethod("getPlayer").getReturnType() != bindings.basePlayer) {
            throw new AssertionError("Controller does not expose the expected player");
        }
        if (bindings.position.getDeclaringClass() != bindings.basePlayer
                || Modifier.isStatic(bindings.position.getModifiers())
                || bindings.position.getReturnType() != long.class) {
            throw new AssertionError("Playback position must come from the local player");
        }
        if (!(bindings.setQueue.getGenericParameterTypes()[0] instanceof ParameterizedType items)
                || !Arrays.equals(items.getActualTypeArguments(), new Class<?>[] {bindings.item})) {
            throw new AssertionError("Queue must accept native media items");
        }
    }

    /** 直接从原生曲库点播，没有先提交插件队列。让探测失败以免初始化音频设备。 */
    private static void verifyStubOwnership() {
        var session = new ReflectiveHost.StubPlayback();
        Object current = new String("same-path");
        Object next = new Object();
        if (!session.claim(current) || !session.claim(next) || !session.claim(current)) {
            throw new AssertionError("Active stub playback claim failed");
        }
        session.retire();
        if (!session.owns(current) || !session.owns(next)) {
            throw new AssertionError("Preloading displaced the active stub");
        }
        if (session.owns(new String("same-path")) || session.owns(null) || session.claim(next)) {
            throw new AssertionError("Retired interceptor claimed an unrelated playback");
        }
        if (new ReflectiveHost.StubPlayback().owns(current)) {
            throw new AssertionError("Stub playback leaked across sessions");
        }
    }

    private static void verifyStubOpen(
            HostBindings bindings,
            ReflectiveHost host,
            Object proxy,
            Object item,
            IndexedResolver resolver)
            throws Exception {
        // 宿主会按归属批量取消 MV 和远端控制的流，这两类都不能包括占位曲目。
        if (!"Unspecified".equals(((Enum<?>) bindings.streamOwner).name())) {
            throw new AssertionError("Stub stream shares another playback session's lifetime");
        }
        Class<?> result = bindings.reflection.type("kotlin.Result");
        var unbox = result.getMethod("unbox-impl");
        var error = result.getMethod("exceptionOrNull-impl", Object.class);
        Object offline = bindings.interceptStream.invoke(proxy, null, item, 0L, 0L, 0, null);
        if (offline == null
                || !(error.invoke(null, unbox.invoke(offline)) instanceof IllegalStateException)) {
            throw new AssertionError("Disconnected stub fell through to the silent FLAC");
        }
        var range = new AtomicReference<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/audio/test",
                exchange -> {
                    try (exchange) {
                        range.set(exchange.getRequestHeaders().getFirst("Range"));
                        exchange.sendResponseHeaders(503, -1);
                    }
                });
        server.start();
        try {
            resolver.route = "http://127.0.0.1:" + server.getAddress().getPort() + "/audio/test";
            host.detach();
            if (host.installProxy(bindings) != proxy) {
                throw new AssertionError("Disconnect removed the indexed stub interceptor");
            }
            resolver.account = "other";
            Object foreign = bindings.interceptStream.invoke(proxy, null, item, 0L, 0L, 0, null);
            if (foreign == null
                    || !(error.invoke(null, unbox.invoke(foreign)) instanceof IllegalStateException)
                    || range.get() != null) {
                throw new AssertionError("Account mismatch exposed the stub or its audio");
            }
            resolver.account = "owner";
            // 在映射完成和认领之间切号，不能把旧地址交给新会话。
            resolver.onResolve =
                    () -> {
                        try {
                            host.detach();
                        } catch (Exception e) {
                            throw new AssertionError(e);
                        }
                    };
            Object stale = bindings.interceptStream.invoke(proxy, null, item, 0L, 0L, 0, null);
            resolver.onResolve = null;
            if (stale == null
                    || !(error.invoke(null, unbox.invoke(stale)) instanceof IllegalStateException)
                    || range.get() != null) {
                throw new AssertionError("A retired session opened the indexed stub");
            }
            Object partial = bindings.interceptStream.invoke(proxy, null, item, 1L, 2L, 0, null);
            if (partial == null
                    || error.invoke(null, unbox.invoke(partial)) == null
                    || range.get() != null) {
                throw new AssertionError("Partial stub fell through or opened the complete source");
            }
            Object rejected = bindings.interceptStream.invoke(proxy, null, item, 0L, 0L, 0, null);
            if (!"bytes=0-0".equals(range.get())
                    || rejected == null
                    || error.invoke(null, unbox.invoke(rejected)) == null) {
                throw new AssertionError("Stub range probe did not propagate the host failure");
            }
            resolver.indexed = false;
            host.detach();
            Object replacement = host.installProxy(bindings);
            if (replacement == proxy) {
                throw new AssertionError("Empty index retained a disconnected interceptor");
            }
            resolver.indexed = true;
            host.close();
            if (bindings.interceptStream.invoke(replacement, null, item, 0L, 0L, 0, null) != null) {
                throw new AssertionError("Disabled plugin claimed a stub");
            }
        } finally {
            server.stop(0);
        }
    }
}
