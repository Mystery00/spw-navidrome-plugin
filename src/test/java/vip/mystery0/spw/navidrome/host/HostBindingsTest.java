package vip.mystery0.spw.navidrome.host;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.lang.reflect.InvocationHandler;
import java.util.Arrays;
import java.util.Objects;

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
            System.out.println("PASS dynamic host bindings against supplied host");
        }
    }
}
