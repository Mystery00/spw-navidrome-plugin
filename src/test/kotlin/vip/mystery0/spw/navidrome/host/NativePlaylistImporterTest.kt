package vip.mystery0.spw.navidrome.host

import java.io.File

/** 用当前宿主的真实导入类型构造合成计划，不运行服务或访问曲库。 */
internal object NativePlaylistImporterTest {
    private const val IMPORTER = "com.xuncorp.voxzen.playlist.importer."

    fun verify(reflection: HostReflection) {
        val importer = NativePlaylistImporter("1.21.0", reflection)
        importer.verify()
        val legacy = NativePlaylistImporter("1.20.0", reflection)
        legacy.verify()
        for (version in listOf("unknown", "1.19.2", "1.21.1", "1.22.0")) {
            val error = runCatching { NativePlaylistImporter(version, reflection).verify() }
            check(error.exceptionOrNull() is IllegalStateException)
        }

        val track =
            reflection.type(IMPORTER + "fpl.FplTrack").constructors.single {
                it.parameterCount == 11
            }
        val playlist =
            reflection.type(IMPORTER + "fpl.FplPlaylist").getConstructor(List::class.java)
        val entry =
            reflection.type(IMPORTER + "Foobar2000PlaylistImportEntry").constructors.single {
                it.parameterCount == 6
            }
        val plan =
            reflection.type(IMPORTER + "Foobar2000PlaylistImportPlan").constructors.single {
                it.parameterCount == 11
            }
        val vri =
            reflection
                .type("com.xuncorp.spc.v.Vri\$VriImpl")
                .getDeclaredConstructor(String::class.java)
                .apply { isAccessible = true }
        val local =
            reflection
                .type(IMPORTER + "Foobar2000PlaylistImportStatus\$LocalFile")
                .getConstructor(reflection.type("com.xuncorp.spc.v.Vri"))
        // 同一首歌第二次出现时，插件会使用另一个独立占位文件。
        val paths = listOf("乙.flac", "甲.flac", "乙-2.flac")
        val tracks = paths.map {
            track.newInstance(
                it,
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
        val entries = paths.mapIndexed { i, path ->
            val status = local.newInstance(vri.newInstance("file:///C:/probe/$path"))
            entry.newInstance(i, path.take(1), "歌手", path, tracks[i], status)
        }

        fun sample(items: List<*>, count: Int = tracks.size) =
            plan.newInstance(
                File("sample.fpl"),
                "歌单",
                items,
                count,
                0,
                count,
                0,
                0,
                emptyList<Any>(),
                playlist.newInstance(tracks),
                emptyMap<Int, File>(),
            )

        val valid = sample(entries)
        importer.verifyPlan(valid, tracks)
        legacy.verifyPlan(valid, tracks)
        val incomplete = sample(entries, tracks.size - 1)
        val legacyError = runCatching { legacy.verifyPlan(incomplete, tracks) }
        check(legacyError.exceptionOrNull() is IllegalStateException)
        val invalid =
            listOf(
                sample(entries.reversed()),
                sample(listOf(entries[0], entries[1], entries[0])),
                sample(entries.dropLast(1)),
                incomplete,
            )
        for (candidate in invalid) {
            val error = runCatching { importer.verifyPlan(candidate, tracks) }
            check(error.exceptionOrNull() is IllegalStateException)
        }
    }
}
