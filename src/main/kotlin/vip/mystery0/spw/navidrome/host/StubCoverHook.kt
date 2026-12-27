@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package vip.mystery0.spw.navidrome.host

import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import java.io.File
import java.io.IOException
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Data

/** SPW 1.20.0 丢弃方法钩子的返回值。保留工厂原返回对象，只调整本插件占位文件的单次取图请求。 */
class StubCoverHook(private val binding: Binding, private val resolver: StubMediaResolver) :
    AutoCloseable {
    data class Binding(
        val factory: Method,
        val reader: Field,
        val diskKey: Field,
        val vri: Field,
        val log: Consumer<String>,
    )

    private var handle: HookHandle? = null
    private val reportedSuccess = AtomicBoolean()
    private val reportedFailure = AtomicBoolean()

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
        if (!file.isAbsolute || !resolver.hasActiveCover(file)) return false
        val key = binding.diskKey.get(fetcher) as? String ?: return false
        val read: suspend (Any) -> Data = { requested ->
            if (requested != location) throw IOException("Unexpected stub artwork request")
            val bytes =
                withContext(Dispatchers.IO) {
                    try {
                        val result = resolver.resolveCover(file)
                        if (result.kind() != StubMediaResolver.CoverKind.BYTES) {
                            throw IOException("No active stub artwork")
                        }
                        if (reportedSuccess.compareAndSet(false, true)) {
                            binding.log.accept("Stub artwork loaded for desktop fetcher")
                        }
                        result.bytes()
                    } catch (e: IOException) {
                        reportFailure(e)
                        // 请求已失效或暂时失败，不能让宿主把它作为无封面持久化。
                        throw IOException("Navidrome stub cover unavailable")
                    }
                }
            // 协程恢复后才创建原生资源，取消时不会丢失待释放的 Skia 对象。
            if (!resolver.hasActiveCover(file)) throw IOException("Stub artwork request expired")
            Data.makeFromBytes(bytes)
        }
        // 先隔离旧的无封面缓存，保留宿主原有的文件版本和尺寸区分。
        binding.diskKey.set(fetcher, "$key:spw-navidrome:v2")
        try {
            binding.reader.set(fetcher, read)
        } catch (e: ReflectiveOperationException) {
            binding.diskKey.set(fetcher, key)
            throw e
        }
        return true
    }

    private fun reportFailure(e: Exception) {
        if (reportedFailure.compareAndSet(false, true)) {
            binding.log.accept("Stub artwork unavailable: " + e.javaClass.simpleName)
        }
    }

    override fun close() {
        val current = handle
        handle = null
        current?.unhook()
    }

    companion object {
        @JvmStatic
        fun resolve(reflection: HostReflection): Binding {
            val cover = reflection.type("com.xuncorp.voxzen.image.AudioCover")
            val factory =
                reflection.type("com.xuncorp.voxzen.image.DesktopAudioCoverFetcher\$Factory")
            val fetcher = reflection.type("com.xuncorp.voxzen.image.DesktopAudioCoverFetcher")
            val api = reflection.type("coil3.fetch.Fetcher")
            val params =
                arrayOf(
                    cover,
                    reflection.type("coil3.request.Options"),
                    reflection.type("coil3.ImageLoader"),
                )
            val create =
                HostReflection.uniqueMethod(
                    factory,
                    { m ->
                        !Modifier.isStatic(m.modifiers) &&
                            !m.isBridge &&
                            m.parameterTypes.contentEquals(params) &&
                            m.returnType == api
                    },
                    "Desktop audio cover fetcher factory",
                )
            check(api.isAssignableFrom(fetcher))
            val vri = reflection.type("com.xuncorp.spc.v.Vri")
            fun field(owner: Class<*>, type: Class<*>, label: String) =
                HostReflection.uniqueField(
                    owner,
                    { f -> !Modifier.isStatic(f.modifiers) && f.type == type },
                    label,
                )
            return Binding(
                create,
                field(fetcher, Function2::class.java, "Desktop cover reader"),
                field(fetcher, String::class.java, "Desktop cover disk key"),
                field(cover, vri, "AudioCover Vri"),
                ReflectiveHost.diagnosticLog(reflection),
            )
        }
    }
}
