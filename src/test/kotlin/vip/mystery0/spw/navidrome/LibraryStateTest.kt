package vip.mystery0.spw.navidrome

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import vip.mystery0.spw.navidrome.credentials.CredentialStore
import vip.mystery0.spw.navidrome.host.HostAdapter
import vip.mystery0.spw.navidrome.model.Models
import vip.mystery0.spw.navidrome.stream.LoopbackServer
import vip.mystery0.spw.navidrome.ui.NativeState

/** 用本地模拟曲库驱动真实页面状态，覆盖多个来源、翻页和迟到的快捷播放。 */
object LibraryStateTest {
    private fun <T> edt(block: () -> T): T {
        val task = FutureTask(block)
        SwingUtilities.invokeAndWait(task)
        return task.get()
    }

    private fun await(label: String, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        while (!edt(condition)) {
            check(System.nanoTime() < end) { "Timed out waiting for $label" }
            Thread.sleep(15)
        }
    }

    private class Player : HostAdapter {
        val submissions = CopyOnWriteArrayList<String>()
        @Volatile var url: String? = null
        @Volatile var active = true

        override fun check() {}

        override fun detach() {
            url = null
        }

        override fun close() {}

        override fun play(
            songs: List<Models.Song>,
            index: Int,
            identity: String,
            server: LoopbackServer,
        ) {
            val id = songs[index].id()
            submissions.add(id)
            url = server.url(id)
        }

        override fun playbackSnapshot() = url?.let {
            HostAdapter.PlaybackSnapshot(it, this, active, 10)
        }
    }

    @JvmStatic
    fun run(root: Path, store: CredentialStore) {
        val player = Player()
        val albums = CopyOnWriteArrayList<String>()
        val search = CopyOnWriteArrayList<String>()
        val quickStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val appendStarted = CountDownLatch(1)
        val appendRelease = CountDownLatch(1)
        val failNextAlbum = AtomicBoolean(false)
        fun album(id: String) = """{"id":"$id","name":"Album $id","songCount":1}"""
        fun song(id: String) = """{"id":"$id","title":"Song $id","duration":300}"""
        MockServer().use { server ->
            // 只使用测试所需的分页和 ID 参数，认证参数不进入记录。
            fun respond(endpoint: String, body: (Map<String, String>) -> String) {
                server.server.createContext("/navidrome/rest/$endpoint") { exchange ->
                    try {
                        val query =
                            exchange.requestURI.rawQuery.split("&").associate {
                                it.substringBefore("=") to it.substringAfter("=")
                            }
                        val json = """{"subsonic-response":{"status":"ok",${body(query)}}}"""
                        val bytes = json.toByteArray()
                        exchange.sendResponseHeaders(200, bytes.size.toLong())
                        exchange.responseBody.write(bytes)
                    } finally {
                        exchange.close()
                    }
                }
            }
            respond("getAlbumList2") {
                val offset = it.getValue("offset").toInt()
                albums.add("${it["type"]}:$offset")
                if (offset == 50 && appendStarted.count != 0L) {
                    appendStarted.countDown()
                    appendRelease.await(5, TimeUnit.SECONDS)
                }
                if (failNextAlbum.getAndSet(false)) {
                    """"status":"failed","error":{"code":40}"""
                } else {
                    val entries =
                        (if (offset == 0) 0..49 else 50..50).joinToString(",") { n -> album("a$n") }
                    """"albumList2":{"album":[$entries]}"""
                }
            }
            respond("getAlbum") {
                val id = it.getValue("id")
                if (id == "slow") {
                    quickStarted.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                """"album":{"song":[${song(id)}]}"""
            }
            respond("getArtists") {
                """"artists":{"index":[{"artist":[{"id":"p","name":"Singer","albumCount":1}]}]}"""
            }
            respond("getArtist") { """"artist":{"album":[${album("artist-album")}]}""" }
            respond("getPlaylists") {
                """"playlists":{"playlist":[{"id":"p1","name":"我的顺序","songCount":3}]}"""
            }
            respond("getPlaylist") {
                """"playlist":{"entry":[${song("z")},${song("a")},${song("z")}]}"""
            }
            respond("getStarred2") {
                """"starred2":{"album":[${album("star")}],"song":[${song("fav")}]}"""
            }
            respond("search3") {
                val offset = it.getValue("songOffset").toInt()
                search.add("${it["albumCount"]}:$offset")
                val entries =
                    (if (offset == 0) 0..49 else 50..50).joinToString(",") { n -> song("s$n") }
                val matches = if (offset == 0) album("slow") else ""
                """"searchResult3":{"album":[$matches],"song":[$entries]}"""
            }
            AppSession(player, root.resolve("library-cache")).use { session ->
                val creations = CopyOnWriteArrayList<String>()
                val imported = CompletableDeferred<Unit>()
                val cancelled = CountDownLatch(1)
                val state = edt {
                    NativeState(session, store) { title, export ->
                        check(!SwingUtilities.isEventDispatchThread())
                        val files = export.trackFiles()
                        check(files.size == 3 && files.distinct().size == 3)
                        check(files.all {
                            Files.isRegularFile(it) && it.startsWith(session.stubRootDir())
                        })
                        check(
                            files.map { it.fileName.toString().substringBefore(" [") } ==
                                listOf("Song z", "Song a", "Song z")
                        )
                        creations.add(title)
                        imported.await()
                        if (creations.size == 2) error("synthetic host error")
                        if (creations.size == 3) {
                            try {
                                awaitCancellation()
                            } finally {
                                cancelled.countDown()
                            }
                        }
                        "我的顺序 (2)"
                    }
                }
                try {
                    await("empty credential store") { !state.restoring }
                    edt {
                        state.address = server.address()
                        state.username = "library-test"
                        state.password = "synthetic"
                        state.allowHttp = true
                        state.login()
                    }
                    await("authenticated off screen") { state.connected }
                    check(albums.isEmpty())
                    edt { state.attachPage() }
                    await("first album page") { state.collections.size == 50 }
                    check(albums.toList() == listOf("newest:0"))
                    edt {
                        state.next()
                        state.next()
                    }
                    check(appendStarted.await(3, TimeUnit.SECONDS))
                    edt {
                        state.detachPage()
                        check(!state.busy && state.collections.size == 50)
                        state.attachPage()
                    }
                    appendRelease.countDown()
                    await("second album page") { state.collections.size == 51 }
                    edt {
                        check(!state.more)
                        state.scroll.index = 17
                        state.open(state.collections.last())
                    }
                    await("album detail") { state.songs.firstOrNull()?.id() == "a50" }
                    edt {
                        state.createNativePlaylist()
                        check(!state.stubBusy && creations.isEmpty())
                        check(state.backLabel == "专辑")
                        state.back()
                        check(state.collections.size == 51 && state.scroll.index == 17)
                        check(albums.toList() == listOf("newest:0", "newest:50", "newest:50"))
                        state.setOrder(Models.AlbumOrder.RANDOM)
                    }
                    await("random albums") { !state.busy }
                    edt { state.setOrder(Models.AlbumOrder.RANDOM) }
                    await("reshuffled albums") { !state.busy }
                    check(albums.takeLast(2) == listOf("random:0", "random:0"))
                    failNextAlbum.set(true)
                    edt { state.refresh() }
                    await("refresh error") { state.error }
                    edt {
                        check(state.collections.size == 50)
                        state.refresh()
                    }
                    await("refresh recovered") { !state.busy && !state.error }
                    edt {
                        check(state.status == "已是最新")
                        state.browse("artists")
                    }
                    await("artist index") { state.artists.isNotEmpty() }
                    edt {
                        state.artistFilter = "sing"
                        state.openArtist(state.filteredArtists.single())
                    }
                    await("artist albums") {
                        state.collections.firstOrNull()?.id() == "artist-album"
                    }
                    edt { state.open(state.collections.single()) }
                    await("artist album detail") { !state.busy }
                    edt {
                        check(state.backLabel == "Singer")
                        state.back()
                        check(state.activeTab == "artists" && state.mode == "artist")
                        state.back()
                        check(state.artistFilter == "sing")
                        state.browse("starred")
                    }
                    await("favorites") { state.songs.firstOrNull()?.id() == "fav" }
                    edt {
                        state.starredAlbums = true
                        state.open(state.collections.single())
                    }
                    await("favorite detail") { !state.busy }
                    edt {
                        state.back()
                        check(state.starredAlbums)
                        state.query = "Music"
                        state.search()
                    }
                    await("mixed search") { state.songs.size == 50 }
                    edt {
                        check(state.activeTab == null && state.backLabel == "收藏")
                        state.next()
                    }
                    await("search pagination") { state.songs.size == 51 }
                    check(search.toList() == listOf("12:0", "0:50"))
                    edt {
                        check(state.collections.single().id() == "slow")
                        state.quickPlay(state.collections.single())
                    }
                    check(quickStarted.await(3, TimeUnit.SECONDS))
                    edt {
                        state.attachPage()
                        state.detachPage()
                        check(state.quickId == "slow")
                        state.detachPage()
                        check(state.quickId == null)
                        state.attachPage()
                        check(search.toList() == listOf("12:0", "0:50"))
                        state.play(2)
                        check(
                            state.mode == "search" &&
                                state.songs.size == 51 &&
                                state.quickId == null,
                        )
                    }
                    release.countDown()
                    await("highlighted own playback") {
                        state.playing?.songId() == "s2" && state.playing?.playing() == true
                    }
                    player.active = false
                    await("paused own playback") { state.playing?.playing() == false }
                    player.url = "unowned"
                    await("external playback") { state.playing == null }
                    check(player.submissions.toList() == listOf("s2"))
                    edt { state.quickPlay(state.collections.single()) }
                    await("quick play without navigation") {
                        player.submissions.lastOrNull() == "slow"
                    }
                    edt {
                        check(state.songs.size == 51 && state.selected == 2)
                        state.back()
                        check(state.mode == "starred" && state.starredAlbums)
                        state.browse("playlists")
                    }
                    await("server playlists") { state.collections.singleOrNull()?.id() == "p1" }
                    edt { state.open(state.collections.single()) }
                    await("playlist entries") { state.songs.size == 3 }
                    edt {
                        state.createNativePlaylist()
                        state.createNativePlaylist()
                        check(state.stubBusy && state.creatingPlaylist)
                    }
                    await("one ordered playlist request") { creations.isNotEmpty() }
                    check(creations.toList() == listOf("我的顺序"))
                    imported.complete(Unit)
                    await("native playlist result") { !state.stubBusy }
                    edt {
                        check(!state.error && state.status.contains("我的顺序 (2)"))
                        check(state.stubCount == 3)
                        state.createNativePlaylist()
                    }
                    await("playlist import error") { !state.stubBusy && state.error }
                    edt {
                        check(!state.status.contains("synthetic"))
                        check(creations.size == 2)
                        state.createNativePlaylist()
                    }
                    await("import before leaving") { creations.size == 3 }
                    edt { state.back() }
                    check(cancelled.await(3, TimeUnit.SECONDS))
                    edt {
                        check(state.mode == "playlists" && !state.stubBusy && state.status.isEmpty())
                        state.logout()
                        check(
                            state.playing == null &&
                                state.quickId == null &&
                                state.collections.isEmpty(),
                        )
                        check(
                            state.backLabel == null &&
                                state.selected == -1 &&
                                state.query.isEmpty(),
                        )
                    }
                    await("forgotten login") {
                        !state.canForget && state.credentialStatus.contains("已忘记")
                    }
                } finally {
                    imported.complete(Unit)
                    release.countDown()
                    edt { state.close() }
                }
            }
        }
        println(
            "PASS library navigation, playback highlighting, ordered playlist creation and cancellation",
        )
    }
}
