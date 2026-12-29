@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package vip.mystery0.spw.navidrome.host

import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import java.io.File
import java.io.IOException
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Data

/** SPW 丢弃方法钩子的返回值。保留工厂原返回对象，只调整本插件占位文件的单次取图请求。 */
class StubCoverHook(private val binding: Binding, private val resolver: StubMediaResolver) :
    AutoCloseable {
    data class Binding(
        val factory: Method,
        val reader: Field,
        val diskKey: Field,
        val vri: Field,
        val log: Consumer<String>,
        val cache: RequestCache? = null,
    )

    /** 1.21 将读图任务从工厂移到 CoverReadCache。仅给当前请求准备独立缓存，不改全局缓存。 */
    class RequestCache(
        private val cache: Constructor<*>,
        private val request: Constructor<*>,
        private val read: Constructor<*>,
        private val reads: Field,
        private val result: Field,
        private val options: Field,
        private val policy: Method,
    ) {
        fun create(cover: Any, fetcher: Any, key: String, load: suspend () -> ByteArray): Any {
            val instance = cache.newInstance()
            val token = request.newInstance(cover, key, policy.invoke(options.get(fetcher)))
            val entry = read.newInstance(token)
            // 与宿主的惰性任务一致，首次 await 才开始读图，最后一名订阅者离开时由宿主取消。
            val pending =
                CoroutineScope(Dispatchers.IO).async(start = CoroutineStart.LAZY) {
                    try {
                        Result.success(load())
                    } catch (e: IOException) {
                        Result.failure(e)
                    }
                }
            result.set(entry, pending)
            @Suppress("UNCHECKED_CAST") val map = reads.get(instance) as MutableMap<Any, Any>
            map[token] = entry
            return instance
        }
    }

    private var handle: HookHandle? = null
    private val reportedSuccess = AtomicBoolean()
    private val reportedFailure = AtomicBoolean()
    @Volatile private var closed = false

    fun install() {
        val factory = binding.factory
        handle =
            WorkshopApi.hookRegistrar.hookMethod(
                factory.declaringClass.name,
                factory.name,
                factory.parameterTypes.map { it.name },
                object : MethodHook(100) {
                    override fun after(call: MethodHookParam) {
                        if (call.throwable != null) return
                        val target = call.result ?: return
                        val cover = call.args.firstOrNull() ?: return
                        try {
                            attach(cover, target)
                        } catch (e: ReflectiveOperationException) {
                            reportFailure(e)
                        }
                    }
                },
            )
    }

    /** 工厂尚未把请求交给 Coil 时调用。只检查内存索引，不在这里请求网络。 */
    fun attach(cover: Any, fetcher: Any): Boolean {
        if (
            !binding.reader.declaringClass.isInstance(fetcher) ||
                !binding.vri.declaringClass.isInstance(cover)
        )
            return false
        val location = binding.vri.get(cover) ?: return false
        // Vri 保留空格、百分号和方括号等文件名字符，不进行 URL 解码。
        val file = File(location.toString().removePrefix("file:///"))
        if (closed || !file.isAbsolute || !resolver.hasActiveCover(file)) return false
        val key = binding.diskKey.get(fetcher) as? String ?: return false
        // 先隔离旧的无封面缓存，保留宿主原有的文件版本和尺寸区分。
        val adjusted =
            if (binding.cache == null) "$key:spw-navidrome:v2" else "$key:spw-navidrome:v3"
        val reader =
            binding.cache?.create(cover, fetcher, adjusted) { load(file) }
                ?: legacyReader(file, location)
        binding.diskKey.set(fetcher, adjusted)
        try {
            binding.reader.set(fetcher, reader)
        } catch (e: ReflectiveOperationException) {
            binding.diskKey.set(fetcher, key)
            throw e
        }
        return true
    }

    private fun legacyReader(file: File, location: Any): suspend (Any) -> Data = { requested ->
        if (requested != location) throw IOException("Unexpected stub artwork request")
        val bytes = withContext(Dispatchers.IO) { load(file) }
        // 协程恢复后才创建原生资源，取消时不会丢失待释放的 Skia 对象。
        if (closed || !resolver.hasActiveCover(file))
            throw IOException("Stub artwork request expired")
        Data.makeFromBytes(bytes)
    }

    private fun load(file: File): ByteArray {
        if (closed || !resolver.hasActiveCover(file))
            throw IOException("Stub artwork request expired")
        try {
            val result = resolver.resolveCover(file)
            if (
                closed ||
                    result.kind() != StubMediaResolver.CoverKind.BYTES ||
                    !resolver.hasActiveCover(file)
            ) {
                throw IOException("No active stub artwork")
            }
            if (reportedSuccess.compareAndSet(false, true)) {
                binding.log.accept("Stub artwork loaded for desktop fetcher")
            }
            return result.bytes()
        } catch (e: IOException) {
            reportFailure(e)
            // 请求已失效或暂时失败，不能让宿主把它作为无封面持久化。
            throw IOException("Navidrome stub cover unavailable")
        }
    }

    private fun reportFailure(e: Exception) {
        if (reportedFailure.compareAndSet(false, true)) {
            binding.log.accept("Stub artwork unavailable: " + e.javaClass.simpleName)
        }
    }

    override fun close() {
        closed = true
        val current = handle
        handle = null
        current?.unhook()
    }

    companion object {
        @JvmStatic
        fun resolve(reflection: HostReflection): Binding {
            val cover = reflection.type("com.xuncorp.voxzen.image.AudioCover")
            val fetcher = reflection.type("com.xuncorp.voxzen.image.DesktopAudioCoverFetcher")
            val api = reflection.type("coil3.fetch.Fetcher")
            val options = reflection.type("coil3.request.Options")
            val cached = reflection.classFile(cover).metadataStrings().contains("kind")
            val factory =
                if (cached) {
                    encodedFactory(reflection).javaClass
                } else {
                    reflection.type("com.xuncorp.voxzen.image.DesktopAudioCoverFetcher\$Factory")
                }
            val params =
                arrayOf(
                    cover,
                    options,
                    reflection.type("coil3.ImageLoader"),
                )
            val create =
                HostReflection.uniqueMethod(
                    factory,
                    { m ->
                        !Modifier.isStatic(m.modifiers) &&
                            !m.isBridge &&
                            m.parameterTypes.contentEquals(params) &&
                            m.returnType == (if (cached) fetcher else api)
                    },
                    "Desktop audio cover fetcher factory",
                )
            check(api.isAssignableFrom(fetcher))
            val vri = reflection.type("com.xuncorp.spc.v.Vri")
            val owner =
                if (cached) {
                    reflection.type("com.xuncorp.voxzen.image.CachedAudioCoverFetcher").also {
                        check(fetcher.superclass == it)
                    }
                } else fetcher
            val reader =
                if (cached) {
                    reflection.type("com.xuncorp.voxzen.image.CoverReadCache")
                } else Function2::class.java
            return Binding(
                create,
                field(owner, reader, "Desktop cover reader"),
                field(owner, String::class.java, "Desktop cover disk key"),
                field(cover, vri, "AudioCover Vri"),
                ReflectiveHost.diagnosticLog(reflection),
                if (cached) resolveCache(reflection, owner, reader, cover, options) else null,
            )
        }

        private fun field(owner: Class<*>, type: Class<*>, label: String) =
            HostReflection.uniqueField(
                owner,
                { f -> !Modifier.isStatic(f.modifiers) && f.type == type },
                label,
            )

        /** 桌面加载器优先使用此工厂，AudioCoverFetcher.Factory 仅为回退路径。 */
        internal fun encodedFactory(reflection: HostReflection): Any {
            val holder = reflection.typesWithMetadata("encodedAudioCoverFetcherFactory").single()
            val type = reflection.type("coil3.fetch.Fetcher\$Factory")
            val getter =
                HostReflection.uniqueMethod(
                    holder,
                    { m ->
                        Modifier.isStatic(m.modifiers) &&
                            m.parameterCount == 0 &&
                            m.returnType == type
                    },
                    "encoded cover factory",
                )
            return checkNotNull(getter.invoke(null))
        }

        private fun resolveCache(
            reflection: HostReflection,
            owner: Class<*>,
            cache: Class<*>,
            cover: Class<*>,
            options: Class<*>,
        ): RequestCache {
            val request = reflection.type("com.xuncorp.voxzen.image.CoverReadCache\$Request")
            val read = reflection.type("com.xuncorp.voxzen.image.CoverReadCache\$Read")
            val policy = reflection.type("coil3.request.CachePolicy")
            check(
                reflection.constructorParameterNames(request, 3) == listOf("data", "key", "policy"),
            )
            val reads =
                HostReflection.uniqueField(
                    cache,
                    { f ->
                        !Modifier.isStatic(f.modifiers) &&
                            f.type == Map::class.java &&
                            (f.genericType as? ParameterizedType)
                                ?.actualTypeArguments
                                ?.contentEquals(arrayOf(request, read)) == true
                    },
                    "cover request map",
                )
            val result = field(read, Deferred::class.java, "cover deferred result")
            val deferred = result.genericType as ParameterizedType
            val value = deferred.actualTypeArguments.single() as ParameterizedType
            check(
                value.rawType == Result::class.java &&
                    value.actualTypeArguments.single() == ByteArray::class.java,
            )
            // Options 有多个同类型策略，须使用宿主取图代码实际调用的唯一 getter。
            val getter =
                reflection
                    .classFile(owner)
                    .methods()
                    .flatMap { it.instructions() }
                    .mapNotNull { it.member() }
                    .filter {
                        it.owner() == options.name.replace('.', '/') &&
                            it.descriptor() == "()" + policy.descriptorString()
                    }
                    .distinct()
                    .single()
            return RequestCache(
                cache.getConstructor(),
                request.getDeclaredConstructor(cover, String::class.java, policy).apply {
                    isAccessible = true
                },
                read.getDeclaredConstructor(request).apply { isAccessible = true },
                reads,
                result,
                field(owner, options, "cover options"),
                reflection.referencedMethod(getter),
            )
        }
    }
}
