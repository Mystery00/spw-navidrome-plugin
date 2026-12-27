package vip.mystery0.spw.navidrome.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import java.util.Locale
import kotlinx.coroutines.launch
import vip.mystery0.spw.navidrome.model.Models

@Composable
private fun LoginCard(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 460.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .clip(RoundedCornerShape(18.dp))
                .background(palette.surface)
                .border(1.dp, palette.cardBorder, RoundedCornerShape(18.dp))
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            content = content,
        )
    }
}

@Composable
private fun BrandMark() {
    Box(
        Modifier.size(52.dp).clip(RoundedCornerShape(15.dp)).background(palette.selected),
        contentAlignment = Alignment.Center,
    ) {
        LibraryGlyph(LibraryIcon.Note, palette.highlight, 31.dp)
    }
}

@Composable
internal fun RestoringScreen() {
    LoginCard {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BrandMark()
            LibraryText("正在恢复 Navidrome 连接…", size = 20f, weight = FontWeight.SemiBold)
            LibraryText(
                "正在通过 Windows DPAPI 读取已保存凭据",
                size = 13f,
                color = palette.subText,
                lines = 2,
            )
        }
    }
}

@Composable
internal fun LoginScreen(s: NativeState) {
    LoginCard {
        BrandMark()
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            LibraryText("Navidrome", size = 26f, weight = FontWeight.Bold)
            LibraryText("连接你的音乐服务器，通过 SPW 原生引擎播放", color = palette.subText, lines = 2)
        }
        AccountFields(s)
        if (s.status.isNotBlank()) Notice(s.status, error = s.error, onClose = s::dismissNotice)
    }
}

@Composable
private fun AccountFields(s: NativeState) {
    var reveal by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val submit = {
        confirm = false
        reveal = false
        s.login()
    }
    val editable = !s.restoring && (s.connected || !s.busy)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        LibraryText("服务器根地址", size = 13f, weight = FontWeight.Medium)
        LibraryInput(
            s.address,
            { s.address = it },
            "服务器根地址",
            Modifier.fillMaxWidth(),
            placeholder = "https://music.example.com",
            enabled = editable,
            onSubmit = submit,
        )
        LibraryText("填写服务器根地址，无需追加 /rest", size = 12f, color = palette.subText)
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        LibraryText("用户名", size = 13f, weight = FontWeight.Medium)
        LibraryInput(
            s.username,
            { s.username = it },
            "用户名",
            Modifier.fillMaxWidth(),
            enabled = editable,
            onSubmit = submit,
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        LibraryText("密码", size = 13f, weight = FontWeight.Medium)
        LibraryInput(
            s.password,
            { s.password = it },
            "密码",
            Modifier.fillMaxWidth(),
            placeholder = "输入登录密码",
            enabled = editable,
            secret = !reveal,
            onSubmit = submit,
            trailing = {
                IconButton(
                    if (reveal) "隐藏密码" else "显示密码",
                    if (reveal) LibraryIcon.EyeOff else LibraryIcon.Eye,
                    enabled = editable,
                ) {
                    reveal = !reveal
                }
            },
        )
    }
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .toggleable(s.allowHttp, enabled = editable, role = Role.Checkbox) { s.allowHttp = it }
            .padding(vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(18.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(if (s.allowHttp) palette.highlight else palette.input)
                .border(
                    1.dp,
                    if (s.allowHttp) palette.highlight else palette.subText,
                    RoundedCornerShape(4.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (s.allowHttp) LibraryGlyph(LibraryIcon.Check, palette.onHighlight, 13.dp)
        }
        LibraryText("允许 HTTP（仅用于可信局域网）", size = 13f, lines = 2)
    }
    Row(
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LibraryGlyph(LibraryIcon.Lock, palette.subText, 15.dp)
        LibraryText(
            s.credentialStatus.ifBlank { "登录凭据使用 Windows DPAPI 加密保存" },
            size = 12f,
            color = if (s.credentialError) palette.error else palette.subText,
            lines = 3,
        )
    }
    LibraryButton(
        if (s.busy && !s.connected) "正在连接…" else "连接并保存",
        primary = true,
        enabled = editable,
        modifier = Modifier.fillMaxWidth(),
        onClick = submit,
    )
    if (!s.connected && s.canForget) {
        ForgetAccount(confirm, { confirm = it }, s)
    }
}

@Composable
private fun ForgetAccount(confirm: Boolean, setConfirm: (Boolean) -> Unit, s: NativeState) {
    if (confirm) {
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(palette.warningBackground)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LibraryText("退出此账户并清除本设备保存的加密凭据？", size = 13f, color = palette.text, lines = 2)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LibraryButton("取消") { setConfirm(false) }
                LibraryButton("确认忘记", primary = true) {
                    setConfirm(false)
                    s.logout()
                }
            }
        }
    } else {
        LibraryButton("退出并忘记", enabled = s.connected || !s.busy) { setConfirm(true) }
    }
}

@Composable
internal fun LibraryScreen(s: NativeState, wide: Boolean) {
    var sidebarDismissed by remember(NativeUiHost.sidebarUnavailable) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize()
            .padding(
                start = if (wide) 24.dp else 12.dp,
                end = if (wide) 24.dp else 12.dp,
                top = 12.dp,
                bottom = 96.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (wide) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionTabs(s)
                SearchField(s, Modifier.weight(1f))
                AccountControl(s)
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionTabs(s)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SearchField(s, Modifier.weight(1f))
                    AccountControl(s)
                }
            }
        }
        Back(s)
        Box(Modifier.fillMaxWidth().weight(1f)) {
            key(s.scroll) {
                when (s.mode) {
                    "albums",
                    "playlists",
                    "artist" -> CollectionWall(s)
                    "artists" -> ArtistsScreen(s)
                    "starred" -> if (s.starredAlbums) CollectionWall(s) else TracksScreen(s, wide)
                    "search",
                    "album",
                    "playlist" -> TracksScreen(s, wide)
                }
            }
            Column(
                Modifier.align(Alignment.BottomCenter).widthIn(max = 520.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (NativeUiHost.sidebarUnavailable && !sidebarDismissed) {
                    Notice("主菜单入口不可用，可通过模组配置打开 Navidrome。", warning = true) {
                        sidebarDismissed = true
                    }
                }
                if (!s.accountExpanded && s.status.isNotBlank()) {
                    Notice(s.status, error = s.error, onClose = s::dismissNotice)
                }
                if (s.credentialError && !s.accountExpanded && s.credentialStatus.isNotBlank()) {
                    var dismissed by remember(s.credentialStatus) { mutableStateOf(false) }
                    if (!dismissed) Notice(s.credentialStatus, error = true) { dismissed = true }
                }
            }
        }
    }
}

private val sections =
    listOf("albums" to "专辑", "artists" to "歌手", "playlists" to "歌单", "starred" to "收藏")

@Composable
private fun SectionTabs(s: NativeState) {
    Row(
        Modifier.clip(CircleShape)
            .background(palette.input)
            .horizontalScroll(rememberScrollState())
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        for ((key, title) in sections) {
            LibraryButton(title, selected = s.activeTab == key, grouped = true) { s.browse(key) }
        }
    }
}

@Composable
private fun SearchField(s: NativeState, modifier: Modifier) {
    LibraryInput(
        s.query,
        { s.query = it },
        "搜索歌曲或专辑",
        modifier,
        placeholder = "搜索歌曲或专辑…",
        leading = LibraryIcon.Search,
        onSubmit = { s.search() },
        trailing = {
            if (s.query.isNotEmpty()) {
                IconButton("清除搜索词", LibraryIcon.Close, size = 26.dp) { s.query = "" }
            }
            IconButton("提交搜索", LibraryIcon.Submit, enabled = s.query.isNotBlank(), size = 28.dp) {
                s.search()
            }
        },
    )
}

@Composable
private fun AccountControl(s: NativeState) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton("刷新当前页面", LibraryIcon.Refresh, enabled = !s.busy) { s.refresh() }
        Box {
            var capsuleHeight by remember { mutableIntStateOf(0) }
            Row(
                Modifier.onSizeChanged { capsuleHeight = it.height }
                    .clip(CircleShape)
                    .background(if (s.accountExpanded) palette.selected else palette.input)
                    .clickable(
                        onClickLabel = if (s.accountExpanded) "收起账户与缓存" else "展开账户与缓存",
                        role = Role.Button,
                        onClick = s::toggleAccount,
                    )
                    .padding(horizontal = 9.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(palette.success))
                LibraryText(s.accountUsername, Modifier.widthIn(max = 95.dp), size = 13f)
                LibraryGlyph(LibraryIcon.Chevron, palette.subText, 13.dp)
            }
            if (s.accountExpanded) {
                Popup(
                    alignment = Alignment.TopEnd,
                    offset =
                        IntOffset(
                            0,
                            capsuleHeight + with(LocalDensity.current) { 8.dp.roundToPx() },
                        ),
                    onDismissRequest = s::toggleAccount,
                    properties = PopupProperties(focusable = true),
                ) {
                    AccountPanel(s)
                }
            }
        }
    }
}

@Composable
private fun AccountPanel(s: NativeState) {
    var confirm by remember { mutableStateOf(false) }
    Column(
        Modifier.widthIn(max = 370.dp)
            .fillMaxWidth()
            .heightIn(max = 510.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(palette.popup)
            .border(1.dp, palette.cardBorder, RoundedCornerShape(14.dp))
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LibraryText("账户与缓存", Modifier.weight(1f), size = 18f, weight = FontWeight.Bold)
            IconButton("关闭账户面板", LibraryIcon.Close, onClick = s::toggleAccount)
        }
        LibraryText(s.accountUsername, size = 15f, weight = FontWeight.SemiBold)
        LibraryText(s.accountAddress, size = 13f, color = palette.subText, lines = 3)
        if (s.status.isNotBlank()) Notice(s.status, error = s.error, onClose = s::dismissNotice)
        if (s.credentialError && !s.editingAccount) {
            LibraryText(s.credentialStatus, size = 13f, color = palette.error, lines = 3)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            LibraryText(
                "音频缓存 · ${String.format(Locale.ROOT,"%.1f",s.cacheBytes / 1048576.0)} MB",
                Modifier.weight(1f),
                size = 13f,
            )
            LibraryButton("清理缓存", onClick = s::clearCache)
        }
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(palette.cardBorder))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            LibraryText(
                "原生音乐库实验 · ${s.stubCount} 首占位",
                size = 13f,
                weight = FontWeight.Medium,
            )
            LibraryText(
                s.stubDirPath,
                size = 12f,
                color = palette.subText,
                lines = 2,
            )
            if (NativeUiHost.stubCoverHookUnavailable) {
                LibraryText(
                    "封面 Hook 未就绪，原生曲库暂不加载在线封面",
                    size = 12f,
                    color = palette.error,
                    lines = 2,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LibraryButton(
                    if (s.stubBusy) "正在处理…"
                    else if (s.songs.isNotEmpty()) "导出当前列表" else "导出样本曲目",
                    enabled = !s.stubBusy && s.connected,
                    onClick = s::exportNativeStubs,
                )
                LibraryButton("复制路径", onClick = s::copyStubDirPath)
                LibraryButton(
                    "清空占位",
                    enabled = !s.stubBusy && s.stubCount > 0,
                    onClick = s::clearNativeStubs,
                )
            }
        }
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(palette.cardBorder))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LibraryButton(if (s.editingAccount) "收起登录表单" else "修改服务器或凭据") {
                s.editingAccount = !s.editingAccount
            }
            ForgetAccount(confirm, { confirm = it }, s)
        }
        if (s.editingAccount) AccountFields(s)
    }
}

@Composable
private fun ViewHeading(title: String, action: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LibraryText(
            title,
            Modifier.weight(1f).semantics { heading() },
            size = 23f,
            weight = FontWeight.Bold,
            lines = 2,
        )
        action?.invoke()
    }
}

@Composable
private fun Back(s: NativeState) {
    s.backLabel?.let { LibraryButton("返回$it", LibraryIcon.Back, onClick = s::back) }
}

private val orders =
    listOf(
        Models.AlbumOrder.NEWEST to "最近添加",
        Models.AlbumOrder.RECENT to "最近播放",
        Models.AlbumOrder.FREQUENT to "常听",
        Models.AlbumOrder.ALPHABETICAL_BY_NAME to "名称 A-Z",
        Models.AlbumOrder.RANDOM to "随机",
    )

@Composable
private fun OrderStrip(s: NativeState) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for ((order, label) in orders) LibraryButton(label, selected = order == s.order) {
            s.setOrder(order)
        }
    }
}

@Composable
private fun StarredStrip(s: NativeState) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        LibraryButton("收藏歌曲 (${s.songs.size})", selected = !s.starredAlbums) {
            s.starredAlbums = false
        }
        LibraryButton("收藏专辑 (${s.collections.size})", selected = s.starredAlbums) {
            s.starredAlbums = true
        }
    }
}

@Composable
private fun More(s: NativeState, label: String) {
    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
        LibraryButton(if (s.busy) "正在加载…" else label, enabled = !s.busy, onClick = s::next)
    }
}

@Composable
private fun CollectionWall(s: NativeState) {
    val collections = s.collections
    val scroll = s.scroll
    val grid = rememberLazyGridState(scroll.index, scroll.offset)
    DisposableEffect(grid) {
        onDispose {
            scroll.index = grid.firstVisibleItemIndex
            scroll.offset = grid.firstVisibleItemScrollOffset
        }
    }
    LazyVerticalGrid(
        GridCells.Adaptive(156.dp),
        Modifier.fillMaxSize(),
        state = grid,
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        contentPadding = PaddingValues(bottom = 8.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                ViewHeading(
                    when (s.mode) {
                        "artist" -> s.artist?.name().orEmpty()
                        "playlists" -> "歌单"
                        "starred" -> "收藏"
                        else -> "专辑"
                    },
                )
                if (s.mode == "albums") OrderStrip(s)
                if (s.mode == "starred") StarredStrip(s)
            }
        }
        if (collections.isEmpty())
            item(span = { GridItemSpan(maxLineSpan) }) {
                EmptyLibrary(
                    if (s.busy) "正在加载…"
                    else
                        when (s.mode) {
                            "starred" -> "暂无收藏专辑"
                            "playlists" -> "暂无歌单"
                            else -> "暂无专辑"
                        },
                )
            }
        items(collections.size) { i -> CollectionCard(s, collections[i]) }
        if (s.more) item(span = { GridItemSpan(maxLineSpan) }) { More(s, "加载更多") }
    }
}

@Composable
private fun SavedListState(s: NativeState): LazyListState {
    val scroll = s.scroll
    val list = rememberLazyListState(scroll.index, scroll.offset)
    DisposableEffect(list) {
        onDispose {
            scroll.index = list.firstVisibleItemIndex
            scroll.offset = list.firstVisibleItemScrollOffset
        }
    }
    return list
}

@Composable
private fun ArtistsScreen(s: NativeState) {
    val list = SavedListState(s)
    val artists = s.filteredArtists
    val scope = rememberCoroutineScope()
    val filter: (String) -> Unit = {
        s.artistFilter = it
        scope.launch { list.scrollToItem(0) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ViewHeading("歌手")
        LibraryInput(
            s.artistFilter,
            filter,
            "筛选歌手",
            Modifier.fillMaxWidth(),
            placeholder = "按歌手名筛选",
            leading = LibraryIcon.Search,
            trailing = {
                if (s.artistFilter.isNotEmpty())
                    IconButton("清除筛选", LibraryIcon.Close) { filter("") }
            },
        )
        LazyColumn(Modifier.fillMaxSize(), state = list) {
            if (artists.isEmpty())
                item {
                    EmptyLibrary(
                        if (s.busy) "正在加载歌手…"
                        else if (s.artistFilter.isBlank()) "暂无歌手" else "没有匹配的歌手",
                        LibraryIcon.Artist,
                    )
                }
            items(artists.size) { i ->
                val artist = artists[i]
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClickLabel = "查看歌手专辑", role = Role.Button) {
                            s.openArtist(artist)
                        }
                        .padding(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Cover(
                        s.coverLoader,
                        artist.coverId(),
                        96,
                        Modifier.size(42.dp),
                        21.dp,
                        LibraryIcon.Artist,
                    )
                    Column(Modifier.weight(1f)) {
                        LibraryText(artist.name(), weight = FontWeight.SemiBold)
                        LibraryText(
                            "${artist.albumCount()} 张专辑",
                            size = 12f,
                            color = palette.subText,
                        )
                    }
                    LibraryGlyph(LibraryIcon.Submit, palette.subText, 15.dp)
                }
            }
        }
    }
}

@Composable
private fun AlbumMatches(s: NativeState) {
    val albums = s.collections
    val scroll = s.scroll
    val state = rememberLazyListState(scroll.albumIndex, scroll.albumOffset)
    DisposableEffect(state) {
        onDispose {
            scroll.albumIndex = state.firstVisibleItemIndex
            scroll.albumOffset = state.firstVisibleItemScrollOffset
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        LibraryText("匹配专辑", size = 16f, weight = FontWeight.SemiBold)
        LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            items(albums.size) { index ->
                CollectionCard(s, albums[index], Modifier.width(156.dp))
            }
        }
    }
}

@Composable
private fun Hero(s: NativeState, item: Models.Collection, wide: Boolean, locate: (() -> Unit)?) {
    val isAlbum = s.mode == "album"
    val duration = s.songs.sumOf { it.durationMs() / 1000 }
    val count = if (s.busy && s.songs.isEmpty()) item.count() else s.songs.size.toLong()
    val info =
        listOf(
                item.artist(),
                "${count} 首",
                if (duration > 0) "${duration/60} 分 ${duration%60} 秒" else "",
            )
            .filter { it.isNotBlank() }
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.surface)
            .padding(if (wide) 16.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (wide) 20.dp else 12.dp),
    ) {
        Cover(s.coverLoader, item.coverId(), 300, Modifier.size(if (wide) 132.dp else 88.dp), 12.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            LibraryText(
                if (isAlbum) "专辑" else "歌单",
                Modifier.clip(CircleShape)
                    .background(palette.selected)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                size = 12f,
                color = palette.highlight,
                weight = FontWeight.Medium,
            )
            LibraryText(item.name(), size = 22f, weight = FontWeight.Bold, lines = 2)
            LibraryText(info.joinToString(" · "), size = 13f, color = palette.subText, lines = 2)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LibraryButton(
                    "播放全部",
                    LibraryIcon.Play,
                    primary = true,
                    enabled = s.songs.isNotEmpty(),
                ) {
                    s.play(0)
                }
                LibraryButton("刷新", LibraryIcon.Refresh, enabled = !s.busy, onClick = s::refresh)
                LibraryButton(
                    if (s.stubBusy && !s.creatingPlaylist) "导出中…" else "导出占位",
                    enabled = !s.busy && !s.stubBusy && s.songs.isNotEmpty(),
                    onClick = s::exportNativeStubs,
                )
                if (s.mode == "playlist") {
                    LibraryButton("复制路径", onClick = s::copyStubDirPath)
                    LibraryButton(
                        if (s.creatingPlaylist) "创建中…" else "创建歌单",
                        enabled = !s.busy && !s.stubBusy && s.songs.isNotEmpty(),
                        onClick = s::createNativePlaylist,
                    )
                }
                if (locate != null) IconButton("定位当前曲目", LibraryIcon.Wave, onClick = locate)
            }
        }
    }
}

@Composable
private fun TracksScreen(s: NativeState, wide: Boolean) {
    val songs = s.songs
    val list = SavedListState(s)
    val scope = rememberCoroutineScope()
    val mixed = s.mode != "album"
    val search = s.mode == "search"
    val starred = s.mode == "starred"
    LazyColumn(
        Modifier.fillMaxSize(),
        state = list,
        contentPadding = PaddingValues(bottom = 8.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    search -> {
                        ViewHeading("搜索「${s.searchTerm}」")
                        if (s.collections.isNotEmpty()) AlbumMatches(s)
                        LibraryText("匹配歌曲", size = 16f, weight = FontWeight.SemiBold)
                    }
                    starred -> {
                        ViewHeading("收藏") {
                            LibraryButton(
                                "播放全部",
                                LibraryIcon.Play,
                                primary = true,
                                enabled = s.songs.isNotEmpty(),
                            ) {
                                s.play(0)
                            }
                        }
                        StarredStrip(s)
                    }
                    else ->
                        s.collection?.let { item ->
                            val active = songs.indexOfFirst { it.id() == s.playing?.songId() }
                            val locate: (() -> Unit)? =
                                if (active < 0) null
                                else {
                                    { scope.launch { list.scrollToItem(active + 1) } }
                                }
                            Hero(s, item, wide, locate)
                        }
                }
                if (s.songs.isNotEmpty()) SongHeader(wide, mixed)
            }
        }
        if (s.songs.isEmpty())
            item {
                EmptyLibrary(
                    if (s.busy) "正在加载歌曲…"
                    else
                        when {
                            search -> "没有匹配的歌曲"
                            starred -> "暂无收藏歌曲"
                            else -> "暂无歌曲"
                        },
                    LibraryIcon.Note,
                )
            }
        items(songs.size) { i -> SongRow(s, songs[i], i, wide, mixed) }
        if (search && s.more) item { More(s, "加载更多歌曲") }
    }
}
