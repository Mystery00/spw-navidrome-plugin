package vip.mystery0.spw.navidrome.host;

/** 验证解析依据结构，遇到歧义时拒绝选择。 */
public final class HostReflectionTest {
    static final class CoverMonitor {
        Object image;
        String source;
        boolean resized = true;
    }

    static final class OldCoverApi {
        static void a(CoverMonitor monitor, Object image) {
            monitor.image = image;
        }
    }

    static final class TaggedCoverApi {
        static void b(CoverMonitor monitor, Object image, String source) {
            monitor.image = image;
            monitor.source = source;
        }
    }

    static final class TieredCoverApi {
        static void c(CoverMonitor monitor, Object image, String source, boolean resized) {
            monitor.image = image;
            monitor.source = source;
            monitor.resized = resized;
        }
    }

    static final class AmbiguousCoverApi {
        static void a(CoverMonitor monitor, Object image) {}

        static void b(CoverMonitor monitor, Object image, String source) {}
    }

    static final class TestMutex {
        Object owner;

        public boolean tryLock(Object token) {
            if (owner != null) return false;
            owner = token;
            return true;
        }

        public void unlock(Object token) {
            if (owner != token) throw new AssertionError("Wrong lock owner");
            owner = null;
        }
    }

    private static void coverLocks() throws Exception {
        var mutex = new TestMutex();
        var lock =
                new NativePresentation.CoverLock(
                        TestMutex.class.getMethod("tryLock", Object.class),
                        TestMutex.class.getMethod("unlock", Object.class));
        Object host = new Object();
        mutex.tryLock(host);
        if (lock.run(
                mutex,
                () -> {
                    throw new AssertionError("Busy host lock entered");
                })) throw new AssertionError("Busy host lock accepted");
        mutex.unlock(host);
        try {
            lock.run(
                    mutex,
                    () -> {
                        throw new java.io.IOException("Simulated cover error");
                    });
            throw new AssertionError("Cover failure ignored");
        } catch (java.io.IOException expected) {
        }
        if (mutex.owner != null || !lock.run(mutex, () -> mutex.owner == lock)) {
            throw new AssertionError("Failed to release or reacquire cover lock");
        }
        var legacy = new NativePresentation.CoverLock(null, null);
        if (!legacy.run(mutex, () -> Thread.holdsLock(mutex))) {
            throw new AssertionError("Legacy cover lock missing");
        }
    }

    private static void coverEvents() throws Exception {
        CoverMonitor monitor = new CoverMonitor();
        var source =
                new NativePresentation.CoverSource(CoverMonitor.class.getDeclaredField("source"));
        monitor.source = "stub";
        if (!source.pause(monitor, "stub", false)
                || monitor.source != null
                || !source.pause(monitor, "stub", true)) {
            throw new AssertionError("Local cover re-decode still active");
        }
        source.restore(monitor);
        if (!"stub".equals(monitor.source)) throw new AssertionError("Lost original cover source");
        source.pause(monitor, "stub", false);
        monitor.source = "other";
        source.restore(monitor);
        if (source.pause(monitor, "stub", false) || !"other".equals(monitor.source)) {
            throw new AssertionError("New cover source overwritten");
        }
        Object image = new Object();
        var old =
                NativePresentation.CoverUpdate.resolve(
                        OldCoverApi.class, CoverMonitor.class, Object.class);
        old.publish(monitor, image, "first");
        if (monitor.image != image) throw new AssertionError("Legacy cover was not published");
        var tagged =
                NativePresentation.CoverUpdate.resolve(
                        TaggedCoverApi.class, CoverMonitor.class, Object.class);
        tagged.publish(monitor, image, "second");
        if (monitor.image != image || !"second".equals(monitor.source)) {
            throw new AssertionError("Cover must carry its native media ID");
        }
        tagged.publish(monitor, null, "second");
        if (monitor.image != null || !"second".equals(monitor.source)) {
            throw new AssertionError("Cover withdrawal must retain its native media ID");
        }
        var tiered =
                NativePresentation.CoverUpdate.resolve(
                        TieredCoverApi.class, CoverMonitor.class, Object.class);
        tiered.publish(monitor, image, "third");
        if (monitor.image != image || !"third".equals(monitor.source) || monitor.resized) {
            throw new AssertionError("New cover must have its own artwork key");
        }
        tiered.publish(monitor, null, "third");
        if (monitor.image != null || !"third".equals(monitor.source) || monitor.resized) {
            throw new AssertionError("Cover withdrawal must not resize the previous artwork");
        }
        try {
            NativePresentation.CoverUpdate.resolve(
                    AmbiguousCoverApi.class, CoverMonitor.class, Object.class);
            throw new AssertionError("Ambiguous cover API accepted");
        } catch (ReflectiveOperationException expected) {
        }
    }

    static final class Renamed {
        private final String a;

        Renamed(String value) {
            a = value;
        }

        public String b() {
            return a;
        }

        public int c() {
            return 1;
        }

        public int d() {
            return 2;
        }
    }

    public static final class DescriptorFixture {
        public boolean a;
        public long b;

        public boolean a() {
            return true;
        }

        public long b() {
            return 7L;
        }
    }

    private static void fullDescriptor() throws Exception {
        String name = DescriptorFixture.class.getName();
        byte[] bytes;
        try (var in =
                DescriptorFixture.class.getResourceAsStream(
                        "/" + name.replace('.', '/') + ".class")) {
            bytes = in.readAllBytes();
        }
        // 合成合法 JVM 重载：Java 源码不允许同名字段或仅返回类型不同的方法。
        var input = new java.io.DataInputStream(new java.io.ByteArrayInputStream(bytes));
        var buffer = new java.io.ByteArrayOutputStream();
        var output = new java.io.DataOutputStream(buffer);
        output.write(input.readNBytes(8));
        int count = input.readUnsignedShort();
        output.writeShort(count);
        for (int i = 1; i < count; i++) {
            int tag = input.readUnsignedByte();
            output.writeByte(tag);
            switch (tag) {
                case 1 -> {
                    String value = input.readUTF();
                    output.writeUTF(value.equals("b") ? "a" : value);
                }
                case 3, 4 -> output.write(input.readNBytes(4));
                case 5, 6 -> {
                    output.write(input.readNBytes(8));
                    i++;
                }
                case 7, 8, 16, 19, 20 -> output.write(input.readNBytes(2));
                case 9, 10, 11, 12, 17, 18 -> output.write(input.readNBytes(4));
                case 15 -> output.write(input.readNBytes(3));
                default -> throw new AssertionError("Unknown fixture constant pool tag");
            }
        }
        output.write(input.readAllBytes());
        byte[] renamed = buffer.toByteArray();
        class FixtureLoader extends ClassLoader {
            FixtureLoader() {
                super(HostReflectionTest.class.getClassLoader());
            }

            Class<?> define() {
                return defineClass(name, renamed, 0, renamed.length);
            }
        }
        var loader = new FixtureLoader();
        Class<?> fixture = loader.define();
        var reflection = new HostReflection(loader, java.util.List.of());
        for (var member : ClassFile.read(renamed).methods()) {
            if (!member.name().equals("a")) continue;
            Class<?> expected = member.descriptor().equals("()J") ? long.class : boolean.class;
            if (reflection.method(fixture, member).getReturnType() != expected)
                throw new AssertionError("Method declaration must match return descriptor");
            if (reflection
                            .referencedMethod(
                                    new ClassFile.MemberRef(
                                            name.replace('.', '/'), "a", member.descriptor()))
                            .getReturnType()
                    != expected)
                throw new AssertionError("Method reference must match return descriptor");
        }
        for (String descriptor : java.util.List.of("Z", "J")) {
            var field =
                    reflection.referencedField(
                            new ClassFile.MemberRef(name.replace('.', '/'), "a", descriptor));
            if (!field.getType().descriptorString().equals(descriptor))
                throw new AssertionError("Field reference must match type descriptor");
        }
    }

    public static void run() throws Exception {
        coverEvents();
        coverLocks();
        fullDescriptor();
        var file = ClassFile.read(Renamed.class);
        var getter =
                HostReflection.uniqueMethod(
                        Renamed.class,
                        m -> m.getReturnType() == String.class && m.getParameterCount() == 0,
                        "getter");
        var code = file.method(getter);
        if (code.instructions().stream()
                .noneMatch(i -> i.opcode() == 180 && i.member().name().equals("a")))
            throw new AssertionError("Getter field reference");
        try {
            HostReflection.uniqueMethod(
                    Renamed.class,
                    m -> m.getReturnType() == int.class && m.getParameterCount() == 0,
                    "ambiguous");
            throw new AssertionError("Ambiguity accepted");
        } catch (ReflectiveOperationException expected) {
        }
        try {
            HostReflection.uniqueField(Renamed.class, f -> f.getType() == long.class, "missing");
            throw new AssertionError("Missing field accepted");
        } catch (ReflectiveOperationException expected) {
        }
        System.out.println("PASS structural host reflection and ambiguity rejection");
    }

    public static void main(String[] args) throws Exception {
        run();
    }
}
