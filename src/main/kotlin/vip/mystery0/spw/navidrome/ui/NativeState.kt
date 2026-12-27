package vip.mystery0.spw.navidrome.ui

import androidx.compose.runtime.*
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.util.concurrent.Executors
import java.util.concurrent.Future
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import vip.mystery0.spw.navidrome.AppSession
import vip.mystery0.spw.navidrome.credentials.CredentialStore
import vip.mystery0.spw.navidrome.library.StubLibraryStore
import vip.mystery0.spw.navidrome.model.Models

/** 跟随页面实例保存列表位置；搜索专辑横排独立于纵向歌曲列表。 */
internal class BrowserScroll {
    var index = 0
    var offset = 0
    var albumIndex = 0
    var albumOffset = 0
}

private class BrowserPage(
    val mode: String,
    val tab: String?,
    val title: String,
    val collection: Models.Collection? = null,
    val artist: Models.Artist? = null,
    val term: String = "",
) {
    var collections by mutableStateOf<List<Models.Collection>>(emptyList())
    var songs by mutableStateOf<List<Models.Song>>(emptyList())
    var artists by mutableStateOf<List<Models.Artist>>(emptyList())
    var filter by mutableStateOf("")
    var albumTab by mutableStateOf(false)
    var selected by mutableIntStateOf(-1)
    var more by mutableStateOf(false)
    var nextOffset = 0
    var loaded = false
    val listScroll = BrowserScroll()
    val albumScroll = BrowserScroll()
}

private fun rootPage(mode: String): BrowserPage {
    val title =
        when (mode) {
            "albums" -> "专辑"
            "artists" -> "歌手"
            "playlists" -> "歌单"
            "starred" -> "收藏"
            else -> error("未知浏览分区")
        }
    return BrowserPage(mode, mode, title)
}

/** 主列表、详情和搜索各自保留数据；快捷播放和页面加载分别取消。 */
class NativeState @JvmOverloads constructor(
    val session: AppSession,
    private val store: CredentialStore,
    private val playlistImporter: (suspend (String, StubLibraryStore.ExportSummary) -> String)? = null,
) : AutoCloseable {
    var address by mutableStateOf("")
    var username by mutableStateOf("")
    var password by mutableStateOf("")
    var allowHttp by mutableStateOf(false)
    var query by mutableStateOf("")
    var credentialError by mutableStateOf(false)
        private set

    var canForget by mutableStateOf(false)
        private set

    var accountExpanded by mutableStateOf(false)
    var editingAccount by mutableStateOf(false)
    var restoring by mutableStateOf(true)
        private set

    var credentialStatus by mutableStateOf("登录凭据由 Windows 当前用户加密保存。")
        private set

    var accountUsername by mutableStateOf("")
        private set

    var accountAddress by mutableStateOf("")
        private set

    var cacheBytes by mutableLongStateOf(0L)
        private set

    var stubCount by mutableIntStateOf(session.stubCount())
        private set

    var stubBusy by mutableStateOf(false)
        private set

    private var playlistJob by mutableStateOf<Job?>(null)
    val creatingPlaylist
        get() = playlistJob != null

    val stubDirPath: String
        get() = session.stubRootDir().toString()

    var connected by mutableStateOf(false)
        private set

    val showAccount
        get() = !restoring && (!connected || accountExpanded)

    var status by mutableStateOf("")
        private set

    var error by mutableStateOf(false)
        private set

    var busy by mutableStateOf(false)
        private set

    var playing by mutableStateOf<AppSession.PlaybackState?>(null)
        private set

    var quickId by mutableStateOf<String?>(null)
        private set

    private var albumOrder by mutableStateOf(Models.AlbumOrder.NEWEST)
    val order
        get() = albumOrder

    internal val coverLoader = CoverArtLoader(session)
    private var page by mutableStateOf(rootPage("albums"))
    private val parents = mutableStateListOf<BrowserPage>()
    val mode
        get() = page.mode

    val activeTab
        get() = page.tab

    val backLabel
        get() = parents.lastOrNull()?.title

    val searchTerm
        get() = page.term

    val collection
        get() = page.collection

    val artist
        get() = page.artist

    val collections
        get() = page.collections

    val songs
        get() = page.songs

    val artists
        get() = page.artists

    var selected: Int
        get() = page.selected
        set(value) {
            page.selected = value
        }

    var artistFilter: String
        get() = page.filter
        set(value) {
            page.filter = value
        }

    val filteredArtists
        get() = artists.filter { it.name().contains(artistFilter.trim(), ignoreCase = true) }

    var starredAlbums: Boolean
        get() = page.albumTab
        set(value) {
            page.albumTab = value
        }

    val more
        get() = page.more

    internal val scroll
        get() = if (mode == "starred" && starredAlbums) page.albumScroll else page.listScroll

    private val requests = ViewRequest()
    private val quickRequests = ViewRequest()
    private val cacheRequests = ViewRequest()
    private var request: Future<*>? = null

    private data class PageRead(val append: Boolean, val refreshed: Boolean)

    private var pageRead: PageRead? = null
    private var attached = 0
    private var quickRequest: Future<*>? = null
    private var cacheRequest: Future<*>? = null
    private var noticeTimer: Timer? = null
    private val account = Any()
    private var generation = 0L
    private var pendingSecret: CharArray? = null
    private var closed = false
    private val secrets = Executors.newSingleThreadExecutor { r ->
        Thread(r, "navidrome-credentials").apply { isDaemon = true }
    }

    init {
        session.onPlaybackState { state ->
            if (connected && !closed) playing = state
        }
        session.onNotice { message ->
            if (!closed && message != "SPW 原生播放能力检查通过") showNotice(message, true)
        }
        secrets.execute {
            try {
                val saved = store.load().orElse(null)
                SwingUtilities.invokeLater {
                    synchronized(account) {
                        saved.use {
                            if (closed || generation != 0L) return@invokeLater
                            if (it == null) {
                                restoring = false
                            } else {
                                canForget = true
                                address = it.address()
                                username = it.username()
                                allowHttp = it.allowHttp()
                                login(it.password(), false)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                updateAccount(0L) {
                    restoring = false
                    canForget = true
                    credentialError = true
                    credentialStatus = "加密凭据恢复失败，请重新登录或忘记此设备的凭据。"
                }
            }
        }
    }

    private fun updateAccount(token: Long, action: () -> Unit) {
        SwingUtilities.invokeLater {
            synchronized(account) {
                if (!closed && generation == token) action()
            }
        }
    }

    private fun showNotice(message: String, failure: Boolean = false) {
        dismissNotice()
        status = message
        error = failure
        if (!failure) {
            noticeTimer =
                Timer(4000) { event ->
                        if (event.source === noticeTimer) dismissNotice()
                    }
                    .apply {
                        isRepeats = false
                        start()
                    }
        }
    }

    fun dismissNotice() {
        noticeTimer?.stop()
        noticeTimer = null
        status = ""
        error = false
    }

    private fun cancelQuick() {
        quickRequests.begin()
        quickRequest?.cancel(true)
        quickRequest = null
        quickId = null
    }

    private fun leavePage() {
        playlistJob?.let {
            it.cancel()
            playlistJob = null
            stubBusy = false
        }
        pageRead = null
        requests.begin()
        request?.cancel(true)
        request = null
        busy = false
        cancelQuick()
        dismissNotice()
    }

    fun attachPage() {
        if (closed) return
        attached++
        if (attached == 1 && connected && !busy) {
            val interrupted = pageRead
            if (interrupted != null) readPage(interrupted.append, interrupted.refreshed)
            else if (!page.loaded) readPage()
        }
    }

    fun detachPage() {
        if (closed || attached == 0) return
        attached--
        if (attached != 0) return
        if (connected) {
            val interrupted = pageRead
            leavePage()
            pageRead = interrupted
        }
        coverLoader.invalidate(session.epoch())
    }

    private fun resetLibrary() {
        leavePage()
        stubBusy = false
        cacheRequests.begin()
        cacheRequest?.cancel(true)
        cacheRequest = null
        parents.clear()
        page = rootPage("albums")
        albumOrder = Models.AlbumOrder.NEWEST
        query = ""
        playing = null
        accountExpanded = false
        editingAccount = false
        cacheBytes = 0L
        accountUsername = ""
        accountAddress = ""
        connected = false
    }

    fun login() {
        val secret = password.toCharArray()
        password = ""
        login(secret, true)
    }

    private fun login(secret: CharArray, save: Boolean) {
        synchronized(account) {
            if (closed) {
                secret.fill('\u0000')
                return
            }
            val token = ++generation
            pendingSecret?.fill('\u0000')
            val retained = if (save) secret.clone() else null
            pendingSecret = retained
            credentialError = false
            resetLibrary()
            busy = true
            val a = address
            val u = username
            val h = allowHttp
            session.connect(
                a,
                u,
                secret,
                h,
                {
                    synchronized(account) {
                        if (closed || generation != token) return@connect
                        coverLoader.invalidate(session.epoch())
                        connected = true
                        restoring = false
                        busy = false
                        accountUsername = u
                        accountAddress = a
                        canForget = true
                        if (retained != null) {
                            credentialStatus = "正在加密保存登录凭据…"
                            saveCredentials(token, a, u, retained, h)
                        } else {
                            credentialStatus = "已恢复此设备保存的账号。"
                        }
                        readPage()
                        val compatibility = session.compatibility()
                        if (compatibility.startsWith("原生播放不可用")) showNotice(compatibility, true)
                    }
                },
                { message ->
                    synchronized(account) {
                        if (closed || generation != token) return@connect
                        retained?.fill('\u0000')
                        pendingSecret = null
                        coverLoader.invalidate(session.epoch())
                        busy = false
                        restoring = false
                        showNotice(message, true)
                    }
                },
            )
            // connect 同步切换了账户代次；认证尚在进行时也要立即淘汰旧封面。
            coverLoader.invalidate(session.epoch())
        }
    }

    private fun saveCredentials(
        token: Long,
        a: String,
        u: String,
        secret: CharArray,
        http: Boolean,
    ) {
        secrets.execute {
            val input =
                synchronized(account) {
                    if (closed || generation != token) return@execute
                    secret.clone().also {
                        secret.fill('\u0000')
                        pendingSecret = null
                    }
                }
            try {
                store.save(a, u, input, http)
                updateAccount(token) { credentialStatus = "登录凭据已使用 Windows 加密保存。" }
            } catch (e: Exception) {
                updateAccount(token) {
                    credentialError = true
                    credentialStatus = "加密凭据保存失败，旧凭据仍保留。"
                }
            } finally {
                input.fill('\u0000')
            }
        }
    }

    fun logout() {
        synchronized(account) {
            if (closed) return
            val token = ++generation
            pendingSecret?.fill('\u0000')
            pendingSecret = null
            session.disconnect()
            coverLoader.invalidate(session.epoch())
            resetLibrary()
            restoring = false
            credentialError = false
            canForget = false
            credentialStatus = "正在忘记此设备的登录凭据…"
            address = ""
            username = ""
            password = ""
            allowHttp = false
            secrets.execute {
                try {
                    store.clear()
                    updateAccount(token) { credentialStatus = "已忘记此设备的登录凭据。" }
                } catch (e: Exception) {
                    updateAccount(token) {
                        credentialError = true
                        canForget = true
                        credentialStatus = "凭据删除失败，请检查磁盘权限。"
                    }
                }
            }
        }
    }

    fun toggleAccount() {
        accountExpanded = !accountExpanded
        if (accountExpanded) {
            readCacheBytes()
            stubCount = session.stubCount()
        } else {
            editingAccount = false
        }
    }

    fun exportNativeStubs() {
        if (!connected || closed || stubBusy) return
        stubBusy = true
        val currentSongs = songs
        val playlistName = if (mode == "playlist") collection?.name() else null
        val onSuccess: (StubLibraryStore.ExportSummary) -> Unit = { summary ->
            if (!closed) {
                stubBusy = false
                stubCount = summary.totalCount()
                val extra =
                    if (summary.playlistFile() != null) "（含 M3U8 歌单）" else ""
                showNotice(
                    "已导出 ${summary.exportedCount()} 首占位曲目${extra}，共 ${summary.totalCount()} 首；请将目录加入 SPW 扫描后刷新音乐库",
                    false,
                )
            }
        }
        val onFailure: (String) -> Unit = { message ->
            if (!closed) {
                stubBusy = false
                showNotice(message, true)
            }
        }
        if (currentSongs.isNotEmpty()) {
            session.exportStubs(currentSongs, playlistName, onSuccess, onFailure)
        } else {
            session.exportSampleStubs(onSuccess, onFailure)
        }
    }

    /** 只把本次导出的有序快照交给宿主，避免共享目录中的其他歌单或账户混进来。 */
    fun createNativePlaylist() {
        if (closed || !connected || busy || stubBusy || mode != "playlist" || songs.isEmpty()) return
        val name = collection?.name()?.trim().orEmpty()
        val importer = playlistImporter
        if (name.isBlank() || importer == null) {
            showNotice("缺少歌单名称或当前 SPW 不支持创建歌单", true)
            return
        }
        val job = Job()
        val token = generation
        playlistJob = job
        stubBusy = true
        fun finish(message: String, failed: Boolean) {
            if (playlistJob !== job || closed) return
            playlistJob = null
            stubBusy = false
            job.complete()
            showNotice(message, failed)
        }
        session.exportStubs(
            songs,
            name,
            { export ->
                if (playlistJob !== job || closed) return@exportStubs
                stubCount = export.totalCount()
                CoroutineScope(Dispatchers.IO + job).launch {
                    val created =
                        try {
                            importer(name, export)
                        } catch (e: CancellationException) {
                            if (!job.isActive) throw e
                            null
                        } catch (e: Exception) {
                            System.err.println("[SPW Navidrome] Playlist import failed: " + e.javaClass.simpleName)
                            null
                        } catch (e: LinkageError) {
                            System.err.println("[SPW Navidrome] Playlist import unavailable: " + e.javaClass.simpleName)
                            null
                        }
                    updateAccount(token) {
                        if (created == null) {
                            finish("占位已导出，创建歌单失败。请检查 SPW 版本及占位文件是否可读", true)
                        } else {
                            finish("已创建 SPW 歌单「$created」，共 ${export.exportedCount()} 首", false)
                        }
                    }
                }
            },
            { message -> finish(message, true) },
        )
    }

    fun clearNativeStubs() {
        if (closed || stubBusy) return
        stubBusy = true
        session.clearStubs(
            { message ->
                if (!closed) {
                    stubBusy = false
                    stubCount = session.stubCount()
                    showNotice(message, false)
                }
            },
            { message ->
                if (!closed) {
                    stubBusy = false
                    showNotice(message, true)
                }
            },
        )
    }

    fun copyStubDirPath() {
        try {
            Toolkit.getDefaultToolkit()
                .systemClipboard
                .setContents(StringSelection(stubDirPath), null)
            showNotice("已复制占位目录路径")
        } catch (e: Exception) {
            showNotice("复制路径失败：${stubDirPath}", true)
        }
    }

    private fun readCacheBytes() {
        val token = cacheRequests.begin()
        cacheRequest?.cancel(true)
        cacheRequest =
            session.request(
                AppSession.Request { session.cacheBytes() },
                { if (cacheRequests.accept(token)) cacheBytes = it },
                { if (cacheRequests.accept(token)) showNotice(it, true) },
            )
    }

    fun clearCache() {
        if (!connected) return
        val token = generation
        session.clearCache { message ->
            if (!closed && generation == token) {
                readCacheBytes()
                showNotice(message, message.contains("失败"))
            }
        }
    }

    fun browse(target: String) {
        if (!connected || closed) return
        if (mode == target && parents.isEmpty()) return
        leavePage()
        parents.clear()
        page = rootPage(target)
        readPage()
    }

    fun setOrder(value: Models.AlbumOrder) {
        if (mode != "albums" || !connected) return
        if (value == order && value != Models.AlbumOrder.RANDOM) return
        leavePage()
        albumOrder = value
        page = rootPage("albums")
        readPage()
    }

    fun open(item: Models.Collection) {
        val detail = if (mode == "playlists") "playlist" else "album"
        push(BrowserPage(detail, activeTab, item.name(), collection = item))
    }

    fun openArtist(item: Models.Artist) {
        push(BrowserPage("artist", "artists", item.name(), artist = item))
    }

    fun search(append: Boolean = false) {
        if (append) {
            next()
            return
        }
        if (!connected || closed) return
        val term = query.trim()
        if (term.isEmpty()) {
            showNotice("请输入搜索词", true)
            return
        }
        val results = BrowserPage("search", null, "搜索", term = term)
        if (mode == "search") {
            leavePage()
            page = results
            readPage()
        } else {
            push(results)
        }
    }

    private fun push(destination: BrowserPage) {
        if (!connected || closed) return
        leavePage()
        parents += page
        page = destination
        readPage()
    }

    fun back() {
        if (parents.isEmpty() || closed) return
        leavePage()
        page = parents.removeAt(parents.lastIndex)
        if (mode == "search") query = searchTerm
        // 已经得到的列表与分页游标保留；只有首屏尚未返回就离开时需要补发。
        if (!page.loaded) readPage()
    }

    fun refresh() {
        if (!connected || closed) return
        leavePage()
        coverLoader.clearFailures()
        readPage(refreshed = true)
    }

    fun next() {
        if (!connected || closed || busy || !more) return
        readPage(append = true)
    }

    private fun readPage(append: Boolean = false, refreshed: Boolean = false) {
        pageRead = PageRead(append, refreshed)
        if (attached == 0) return
        val current = page
        val offset = if (append) current.nextOffset else 0
        fun <T> load(work: AppSession.Request<T>, apply: (T) -> Unit) {
            val token = requests.begin()
            busy = true
            request =
                session.request(
                    work,
                    { data ->
                        if (requests.accept(token) && page === current) {
                            pageRead = null
                            apply(data)
                            current.loaded = true
                            busy = false
                            if (refreshed) showNotice("已是最新")
                        }
                    },
                    { message ->
                        if (requests.accept(token) && page === current) {
                            pageRead = null
                            busy = false
                            showNotice(message, true)
                        }
                    },
                )
        }
        when (current.mode) {
            "albums" -> {
                val sort = order
                load(AppSession.Request { it.albums(sort.type(), offset) }) { rows ->
                    val previous = if (append) current.collections else emptyList()
                    // 随机或正在变化的排序可能返回重复项，协议偏移按实际收到的行数推进。
                    current.collections = (previous + rows).distinctBy { it.id() }
                    current.nextOffset = offset + rows.size
                    current.more = rows.size == 50 && current.collections.size > previous.size
                }
            }
            "playlists" -> load(AppSession.Request { it.playlists() }) { current.collections = it }
            "artists" -> load(AppSession.Request { it.artists() }) { current.artists = it }
            "artist" ->
                load(AppSession.Request { it.artistAlbums(current.artist!!.id()) }) {
                    current.collections = it
                }
            "starred" ->
                load(AppSession.Request { it.starred() }) {
                    current.collections = it.albums()
                    current.songs = it.songs()
                    current.selected = -1
                }
            "album",
            "playlist" ->
                load(
                    AppSession.Request {
                        val id = current.collection!!.id()
                        if (current.mode == "playlist") it.playlist(id) else it.album(id)
                    },
                ) {
                    current.songs = it
                    current.selected = -1
                }
            "search" ->
                load(
                    AppSession.Request {
                        it.searchAll(current.term, offset, if (append) 0 else 12)
                    },
                ) {
                    if (!append) {
                        current.collections = it.albums()
                        current.selected = -1
                    }
                    current.songs = if (append) current.songs + it.songs() else it.songs()
                    current.nextOffset = offset + it.songs().size
                    current.more = it.songs().size == 50
                }
        }
    }

    fun quickPlay(item: Models.Collection) {
        if (!connected || closed || quickId == item.id()) return
        cancelQuick()
        val token = quickRequests.begin()
        quickId = item.id()
        val playlist = mode == "playlists"
        quickRequest =
            session.request(
                AppSession.Request {
                    if (playlist) it.playlist(item.id()) else it.album(item.id())
                },
                {
                    if (quickRequests.accept(token)) {
                        quickId = null
                        if (it.isEmpty()) showNotice("没有可播放的歌曲", true)
                        else
                            session.play(it, 0, { quickRequests.accept(token) }) { message ->
                                playbackNotice(message, token)
                            }
                    }
                },
                {
                    if (quickRequests.accept(token)) {
                        quickId = null
                        showNotice(it, true)
                    }
                },
            )
    }

    fun play(index: Int) {
        if (!connected || closed || index !in songs.indices) return
        cancelQuick()
        selected = index
        val token = quickRequests.begin()
        session.play(songs, index, { quickRequests.accept(token) }) { playbackNotice(it, token) }
    }

    fun play() = play(selected)

    private fun playbackNotice(message: String, token: Long) {
        if (quickRequests.accept(token)) showNotice(message, message.startsWith("播放失败"))
    }

    override fun close() {
        synchronized(account) {
            if (closed) return
            closed = true
            ++generation
            pendingSecret?.fill('\u0000')
            pendingSecret = null
            resetLibrary()
            requests.close()
            quickRequests.close()
            cacheRequests.close()
            password = ""
            address = ""
            username = ""
            session.onNotice {}
            session.onPlaybackState(null)
            coverLoader.close()
        }
        // 已排队的忘记操作仍须完成。
        secrets.shutdown()
    }
}
