package vip.mystery0.spw.navidrome.host;

import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.InvocationHandler;
import java.net.InetSocketAddress;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** 对实际安装包做不启动播放服务的能力检查，不启动音频引擎。 */
public final class HostBindingsTest {
    public static void main(String[] args) throws Throwable {
        try (var loader =
                new URLClassLoader(
                        new java.net.URL[] {Path.of(args[0]).toUri().toURL()},
                        ClassLoader.getPlatformClassLoader())) {
            var bindings = new HostBindings(loader);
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
            AtomicReference<String> route = new AtomicReference<>();
            hostWithStub.setStubResolver(
                    new StubMediaResolver() {
                        @Override
                        public boolean ownsPath(String path) {
                            return "stub-owned-path".equals(path);
                        }

                        @Override
                        public boolean ownsFile(java.io.File file) {
                            return false;
                        }

                        @Override
                        public String resolveStreamUrl(String path) {
                            return route.get();
                        }

                        @Override
                        public CoverResult resolveCover(java.io.File file) {
                            return CoverResult.UNHANDLED;
                        }

                        @Override
                        public String resolveLyrics(String path) {
                            return null;
                        }
                    });
            Object stubProxy = hostWithStub.streamInterceptor(bindings);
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
            verifyStubOpen(bindings, stubProxy, ownedItem, route);
            verifyStubOwnership();
            System.out.println("PASS dynamic host bindings against supplied host");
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
            HostBindings bindings, Object proxy, Object item, AtomicReference<String> route)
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
            route.set("http://127.0.0.1:" + server.getAddress().getPort() + "/audio/test");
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
        } finally {
            server.stop(0);
        }
    }
}
