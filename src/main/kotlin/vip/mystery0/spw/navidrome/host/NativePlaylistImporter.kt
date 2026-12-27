package vip.mystery0.spw.navidrome.host

import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.file.Files
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import vip.mystery0.spw.navidrome.library.StubLibraryStore.ExportSummary

/** 借用 SPW 的本地歌单导入流程。宿主负责识别已入库文件、读取新文件和事务提交。 */
internal class NativePlaylistImporter(
    private val version: String,
    reflection: HostReflection,
) {
    private val binding by lazy { Binding(reflection) }

    fun verify() {
        check(version == "1.20.0") { "Unsupported SPW playlist import version" }
        binding
    }

    suspend fun create(title: String, export: ExportSummary): String {
        verify()
        val files = export.trackFiles()
        require(title.isNotBlank() && files.isNotEmpty())
        require(!Regex("%[0-9a-fA-F]{2}").containsMatchIn(export.rootDir().toString()))
        require(files.all { it.startsWith(export.rootDir()) && Files.isRegularFile(it) })
        val b = binding
        val service = b.instance.get(null)
        val tracks = files.map { path ->
            b.track.newInstance(
                path.toString(),
                0L,
                0,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                emptyMap<String, Any>(),
            )
        }
        // 直接提交已解析的路径。源文件仅用于推断默认名称和相对路径基准，不写入 FPL。
        val name = title.trim()
        val stem = name.replace('/', '／').replace('\\', '＼')
        val source = File(export.playlistFile().toFile().parentFile, "$stem.fpl")
        currentCoroutineContext().ensureActive()
        val plan =
            b.buildPlan.callSuspending(
                service,
                source,
                b.playlist.newInstance(tracks),
                emptyMap<Int, File>(),
            )
        check(b.importable.invoke(plan) == files.size) { "Incomplete playlist import plan" }
        val actual = b.suggestedTitle.invoke(plan) as String
        check(actual.isNotBlank()) { "Missing playlist title" }
        currentCoroutineContext().ensureActive()
        val raw = b.commit.callSuspending(service, plan, actual)
        // suspend 函数返回值在直接返回和恢复协程时可能分别是未装箱和装箱的 Result。
        val result = if (raw is Result<*>) raw.getOrThrow() else raw
        check(b.imported.invoke(result) == files.size) { "Unexpected imported track count" }
        return actual
    }

    private suspend fun Method.callSuspending(receiver: Any, vararg args: Any): Any =
        suspendCoroutineUninterceptedOrReturn { continuation ->
            invoke(receiver, *args, continuation)
        }

    private class Binding(reflection: HostReflection) {
        private val namespace = "com.xuncorp.voxzen.playlist.importer."
        private val service = reflection.type(namespace + "Foobar2000PlaylistImportService")
        private val plan = reflection.type(namespace + "Foobar2000PlaylistImportPlan")
        private val result = reflection.type(namespace + "Foobar2000PlaylistImportResult")
        private val trackType = reflection.type(namespace + "fpl.FplTrack")
        private val playlistType = reflection.type(namespace + "fpl.FplPlaylist")
        val track =
            trackType.getConstructor(
                String::class.java,
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Long::class.javaObjectType,
                Long::class.javaObjectType,
                Double::class.javaObjectType,
                Float::class.javaObjectType,
                Float::class.javaObjectType,
                Float::class.javaObjectType,
                Float::class.javaObjectType,
                Map::class.java,
            )
        val playlist = playlistType.getConstructor(List::class.java)
        val instance =
            HostReflection.uniqueField(
                service,
                { Modifier.isStatic(it.modifiers) && it.type == service },
                "playlist import service",
            )
        val buildPlan = operation("buildPlan", File::class.java, playlistType, Map::class.java)
        val commit = operation("import", plan, String::class.java)
        val suggestedTitle: Method
        val importable: Method
        val imported: Method

        init {
            check(
                reflection
                    .classFile(service)
                    .metadataStrings()
                    .containsAll(listOf("buildPlan", "import")),
            )
            check(
                reflection.constructorParameterNames(trackType, 11) ==
                    listOf(
                        "location",
                        "subsongIndex",
                        "flags",
                        "fileSize",
                        "fileModifiedTime",
                        "durationSeconds",
                        "replayGainAlbum",
                        "replayGainTrack",
                        "replayGainAlbumPeak",
                        "replayGainTrackPeak",
                        "metadata",
                    ),
            )
            check(reflection.constructorParameterNames(playlistType, 1) == listOf("tracks"))
            check(
                reflection.constructorParameterNames(plan, 11) ==
                    listOf(
                        "sourceFile",
                        "suggestedTitle",
                        "entries",
                        "importableCount",
                        "inLibraryCount",
                        "newTrackCount",
                        "missingCount",
                        "skippedCount",
                        "problemEntries",
                        "playlist",
                        "pathOverrides",
                    ),
            )
            check(
                reflection.constructorParameterNames(result, 3) ==
                    listOf("playlistId", "importedCount", "skippedCount"),
            )
            // 多个计数器签名相同，用合成样本的不同值唯一确定对应 getter。
            val empty = emptyList<Any>()
            val sample =
                plan.constructors
                    .single { it.parameterCount == 11 }
                    .newInstance(
                        File("sample.fpl"),
                        "probe",
                        empty,
                        17,
                        5,
                        12,
                        2,
                        3,
                        empty,
                        playlist.newInstance(empty),
                        emptyMap<Int, File>(),
                    )
            suggestedTitle =
                HostReflection.uniqueMethod(
                    plan,
                    {
                        !Modifier.isStatic(it.modifiers) &&
                            it.parameterCount == 0 &&
                            it.returnType == String::class.java &&
                            it.invoke(sample) == "probe"
                    },
                    "suggested playlist title",
                )
            importable = counter(sample, 17)
            imported =
                counter(
                    result
                        .getConstructor(
                            String::class.java,
                            Int::class.javaPrimitiveType,
                            Int::class.javaPrimitiveType,
                        )
                        .newInstance("probe", 19, 2),
                    19,
                )
        }

        private fun counter(sample: Any, value: Int) =
            HostReflection.uniqueMethod(
                sample.javaClass,
                {
                    !Modifier.isStatic(it.modifiers) &&
                        it.parameterCount == 0 &&
                        it.returnType == Int::class.javaPrimitiveType &&
                        it.name != "hashCode" &&
                        it.invoke(sample) == value
                },
                "playlist track counter",
            )

        private fun operation(label: String, vararg types: Class<*>) =
            HostReflection.uniqueMethod(
                service,
                {
                    !Modifier.isStatic(it.modifiers) &&
                        it.returnType == Any::class.java &&
                        it.parameterTypes.toList() == types.toList() + Continuation::class.java
                },
                label,
            )
    }
}
