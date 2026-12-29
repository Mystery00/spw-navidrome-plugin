package vip.mystery0.spw.navidrome.ui

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Data
import vip.mystery0.spw.navidrome.host.HostReflection
import vip.mystery0.spw.navidrome.host.NativePlaylistImporterTest
import vip.mystery0.spw.navidrome.host.NavidromePlaybackExtension
import vip.mystery0.spw.navidrome.host.StubCoverHook
import vip.mystery0.spw.navidrome.host.StubMediaResolver
import vip.mystery0.spw.navidrome.library.StubFlacWriter
import vip.mystery0.spw.navidrome.model.Models

/** 离线验证宿主绑定与缩略图解码，所有媒体数据均为合成样本。 */
object HostUiAbiTest {
    @JvmStatic
    fun main(args: Array<String>) {
        CoverArtLoaderTest.verifyDecoder()
        HostUiLinks.verify(Path.of(args[0]), args.drop(1).map { Path.of(it) })
        URLClassLoader(
                arrayOf(Path.of(args[0]).toUri().toURL()),
                HostUiAbiTest::class.java.classLoader,
            )
            .use { loader ->
                val reflection = HostUiResolver.reflection(loader)
                NativePlaylistImporterTest.verify(reflection)
                val config = HostUiResolver.configPage(reflection)
                check(config.target.parameterCount == 5)
                val ownRoute =
                    config.route.getConstructor(String::class.java).newInstance("test.navidrome")
                check(config.pluginId.invoke(ownRoute) == "test.navidrome")
                val sidebar = HostUiResolver.sidebar(reflection, "vip.mystery0.spw.navidrome")
                check(sidebar.target.name == "LazyColumn")
                check(sidebar.navigate.parameterTypes.single().isInstance(sidebar.route))
                SidebarLifecycleTest.run(sidebar)
                val colors = reflection.type("com.moriafly.salt.ui.SaltColors")
                val configs = reflection.type("com.moriafly.salt.ui.SaltConfigs")
                val dynamic = reflection.type("com.moriafly.salt.ui.SaltDynamicColors")
                val names =
                    setOf(
                        "highlight",
                        "text",
                        "subText",
                        "background",
                        "subBackground",
                        "popup",
                        "stroke",
                        "onHighlight",
                        "success",
                        "warning",
                        "error",
                    )
                val getters = HostUiResolver.longProperties(reflection, colors, names)
                check(getters.size == 11)
                val constructor =
                    colors.declaredConstructors
                        .single { it.parameterCount == 11 }
                        .apply { isAccessible = true }
                val light =
                    constructor.newInstance(*Array<Any>(11) { 0xffeeeeee00000000UL.toLong() })
                val dark =
                    constructor.newInstance(*Array<Any>(11) { 0xff11111100000000UL.toLong() })
                val fields =
                    HostUiResolver.referenceProperties(
                        reflection,
                        dynamic,
                        mapOf("light" to light, "dark" to dark),
                    )
                check(fields.size == 2)
                val locals = HostUiResolver.themeLocals(reflection, configs, dynamic)
                check(locals.first !== locals.second)
                val getter =
                    HostReflection.uniqueMethod(
                        configs,
                        {
                            it.parameterCount == 0 &&
                                it.returnType == Boolean::class.javaPrimitiveType
                        },
                        "dark theme getter",
                    )
                val indication = loader.loadClass("androidx.compose.foundation.Indication")
                val effect =
                    java.lang.reflect.Proxy.newProxyInstance(loader, arrayOf(indication)) { _, _, _
                        ->
                        null
                    }
                for (value in listOf(false, true)) {
                    val probe =
                        configs
                            .getConstructor(Boolean::class.javaPrimitiveType, indication)
                            .newInstance(value, effect)
                    check(getter.invoke(probe) == value)
                }

                // 验证封面 Hook 唯一解析及宿主真实 TagParser 对占位 FLAC 的解析结果。
                val coverBinding = StubCoverHook.resolve(reflection)
                check(coverBinding.factory.parameterCount == 3 && !coverBinding.factory.isBridge)
                val stubFile = Files.createTempFile("spw 占位 [abi] ", ".flac")
                try {
                    val song =
                        Models.Song(
                            "abi-1",
                            "ABI 曲目",
                            "ABI 歌手",
                            "ABI 专辑",
                            195_000L,
                            "cov-abi",
                            "ABI 专辑歌手",
                            4,
                            1,
                            2026,
                            "Jazz",
                            48000,
                            24,
                        )
                    Files.write(stubFile, StubFlacWriter.encode(song))
                    val parserClass = reflection.type("com.xuncorp.voxzen.tag.TagParser")
                    val tagParser = parserClass.getField("INSTANCE").get(null)
                    val vriClass = reflection.type("com.xuncorp.spc.v.Vri")
                    val companion = reflection.type("com.xuncorp.spc.v.Vri\$Companion")
                    // create 原样保留输入，只有 parse 会将 Windows 盘符路径转换为文件 Vri。
                    val vriFactory =
                        HostReflection.uniqueMethod(
                            companion,
                            { m ->
                                Modifier.isStatic(m.modifiers) &&
                                    m.parameterCount == 1 &&
                                    m.parameterTypes[0] == String::class.java &&
                                    m.returnType == vriClass &&
                                    m.invoke(null, "C:\\probe\\track.flac").toString() ==
                                        "file:///C:/probe/track.flac"
                            },
                            "Vri path factory",
                        )
                    val vri = vriFactory.invoke(null, stubFile.toAbsolutePath().toString())
                    val audioCoverType = reflection.type("com.xuncorp.voxzen.image.AudioCover")
                    val parts = mutableListOf(vri, 1L, 2L, 0)
                    if (coverBinding.cache != null) {
                        val kind = reflection.type("com.xuncorp.voxzen.image.ArtworkKind")
                        parts += kind.enumConstants.single { (it as Enum<*>).name == "Cover" }
                    }
                    val audioCover =
                        audioCoverType.constructors
                            .single { !it.isSynthetic }
                            .newInstance(*parts.toTypedArray())
                    check(coverBinding.vri.get(audioCover) === vri)
                    verifyCoverFetcher(reflection, coverBinding, audioCover, stubFile.toFile())
                    val readAudioTag = parserClass.getMethod("readAudioTag", vriClass)
                    val tag = readAudioTag.invoke(tagParser, vri)
                    check(tag != null) { "Host TagParser returned null for stub FLAC" }
                    check(tag.javaClass.getMethod("getReadable").invoke(tag) == true)
                    check(tag.javaClass.getMethod("getDuration").invoke(tag) == 195_000L)
                    check(tag.javaClass.getMethod("getTitle").invoke(tag) == "ABI 曲目")
                    check(tag.javaClass.getMethod("getArtist").invoke(tag) == "ABI 歌手")
                    check(tag.javaClass.getMethod("getAlbum").invoke(tag) == "ABI 专辑")
                    check(tag.javaClass.getMethod("getSampleRate").invoke(tag) == 48000)
                    check(tag.javaClass.getMethod("getBitsPerSample").invoke(tag) == 24)
                } finally {
                    Files.deleteIfExists(stubFile)
                }
            }
        println(
            "PASS dynamic host UI theme, configuration call site and sidebar navigation bindings",
        )
    }

    /** 使用宿主真实工厂，模拟没有磁盘缓存的 Coil 加载器，不接触用户的缓存目录。 */
    private fun verifyCoverFetcher(
        reflection: HostReflection,
        binding: StubCoverHook.Binding,
        cover: Any,
        file: File,
    ) {
        val create = binding.factory
        val factory =
            if (binding.cache == null) {
                create.declaringClass.getConstructor().newInstance()
            } else StubCoverHook.encodedFactory(reflection)
        val (_, optionsClass, loaderClass) = create.parameterTypes
        val optionsConstructor =
            optionsClass.constructors.single { constructor ->
                constructor.parameterTypes.count { it == String::class.java } == 1
            }
        // 显式指定磁盘键，工厂构造阶段无需访问文件系统或计算图片尺寸。
        val hostKey = "host:cover:200x200"
        val arguments =
            optionsConstructor.parameterTypes.map { parameter ->
                when (parameter) {
                    String::class.java -> hostKey
                    reflection.type("coil3.request.CachePolicy") ->
                        parameter.enumConstants.single { (it as Enum<*>).name == "ENABLED" }
                    reflection.type("okio.FileSystem") -> parameter.getField("SYSTEM").get(null)
                    else -> null
                }
            }
        val options = optionsConstructor.newInstance(*arguments.toTypedArray())
        val loader =
            Proxy.newProxyInstance(loaderClass.classLoader, arrayOf(loaderClass)) {
                self,
                method,
                args ->
                when (method.name) {
                    "hashCode" -> System.identityHashCode(self)
                    "equals" -> self === args?.firstOrNull()
                    else -> null
                }
            }
        fun newFetcher(): Any = create.invoke(factory, cover, options, loader)

        val png =
            ByteArrayOutputStream().use { output ->
                check(ImageIO.write(BufferedImage(8, 6, BufferedImage.TYPE_INT_RGB), "png", output))
                output.toByteArray()
            }
        var active = false
        var reads = 0
        val resolver =
            object : StubMediaResolver {
                override fun ownsFile(candidate: File) = candidate == file

                override fun ownsPath(path: String) = ownsFile(File(path))

                override fun hasActiveCover(candidate: File) = active && ownsFile(candidate)

                override fun resolveCover(candidate: File): StubMediaResolver.CoverResult {
                    check(hasActiveCover(candidate))
                    reads++
                    return StubMediaResolver.CoverResult.ofBytes(png)
                }

                override fun resolveStreamUrl(path: String): String? = null

                override fun resolveLyrics(path: String): String {
                    check(ownsPath(path))
                    return "[00:01.00]Synthetic lyrics"
                }
            }
        verifyLyrics(reflection, resolver, file, binding.cache != null)
        StubCoverHook(binding.copy(log = {}), resolver).use { hook ->
            val inactive = newFetcher()
            val original = binding.reader.get(inactive)
            check(!hook.attach(cover, inactive))
            check(binding.reader.get(inactive) === original)
            check(binding.diskKey.get(inactive) == hostKey)

            active = true
            val fetcher = newFetcher()
            val before = binding.reader.get(fetcher)
            check(hook.attach(cover, fetcher))
            check(reads == 0) { "Factory performed artwork IO" }
            check(binding.reader.get(fetcher) !== before)
            val adjusted = binding.diskKey.get(fetcher) as String
            check(adjusted != hostKey) { "Stub reused the host's negative artwork cache" }
            val another = newFetcher()
            check(hook.attach(cover, another))
            check(binding.diskKey.get(another) == adjusted)
            check(binding.reader.get(inactive) === original)

            if (binding.cache != null) {
                runBlocking {
                    check(fetchBytes(reflection, fetcher).contentEquals(png))
                    active = false
                    check(runCatching { fetchBytes(reflection, another) }.isFailure)
                }
            } else {
                @Suppress("UNCHECKED_CAST")
                val read = binding.reader.get(fetcher) as suspend (Any) -> Data
                runBlocking {
                    read(binding.vri.get(cover)).use { data ->
                        check(data.bytes.contentEquals(png))
                    }
                }
            }
            check(reads == 1)
        }
    }

    /** 真实宿主扩展点须优先采用占位歌词，对普通文件和已解绑会话保留宿主默认行为。 */
    private fun verifyLyrics(
        reflection: HostReflection,
        resolver: StubMediaResolver,
        file: File,
        useLoader: Boolean,
    ) {
        val extension = NavidromePlaybackExtension()
        val item =
            PlaybackExtensionPoint.MediaItem("Title", "Artist", "Album", "Artist", file.path, "abi")
        val hostLoad =
            if (useLoader) {
                HostReflection.uniqueMethod(
                    reflection.type("com.xuncorp.voxzen.service.PlaybackLyricsSourcesKt"),
                    { m ->
                        Modifier.isStatic(m.modifiers) &&
                            m.parameterCount == 6 &&
                            m.parameterTypes.first() == item.javaClass &&
                            m.parameterTypes.last() == Continuation::class.java
                    },
                    "playback extension lyrics loader",
                )
            } else null
        fun load(media: PlaybackExtensionPoint.MediaItem): String? {
            if (hostLoad == null) return extension.onBeforeLoadLyrics(media)
            val extensions = { listOf(extension) }
            val report = { _: String, cause: Throwable -> throw cause }
            val decode = { text: String -> text }
            val fallback = { null }
            return runBlocking {
                suspendCoroutineUninterceptedOrReturn {
                    hostLoad.invoke(null, media, extensions, report, decode, fallback, it)
                }
            }
        }
        NavidromePlaybackExtension.bind(resolver)
        try {
            check(load(item) == "[00:01.00]Synthetic lyrics")
            check(load(item.copy(path = file.path + ".other")) == null)
        } finally {
            NavidromePlaybackExtension.bind(null)
        }
        check(load(item) == null)
    }

    /** 实际调用 Coil 的挂起入口，读回宿主返回的编码图片。 */
    private suspend fun fetchBytes(reflection: HostReflection, fetcher: Any): ByteArray {
        val fetch =
            reflection.type("coil3.fetch.Fetcher").getMethod("fetch", Continuation::class.java)
        val result = suspendCoroutineUninterceptedOrReturn<Any> { fetch.invoke(fetcher, it) }
        fun property(owner: Class<*>, receiver: Any, type: String) =
            HostReflection.uniqueMethod(
                    owner,
                    { m -> m.parameterCount == 0 && m.returnType == reflection.type(type) },
                    "encoded cover source",
                )
                .invoke(receiver)
        val source = property(result.javaClass, result, "coil3.decode.ImageSource")
        return (source as AutoCloseable).use {
            val buffer =
                property(reflection.type("coil3.decode.ImageSource"), source, "okio.BufferedSource")
            reflection.type("okio.BufferedSource").getMethod("readByteArray").invoke(buffer)
                as ByteArray
        }
    }
}
