# Navidrome 原生页面重构与体验优化设计

## 1. 背景与路线结论

### 1.1 SPW 1.20.0 创意工坊 API 核查结论

针对本机 Steam 安装的 SPW `1.20.0`（`app\ffmpeg-x64.dll`）与 `spw-workshop-api:0.1.0-dev23` 逐类对照核查确认：

- 公开命名空间 `com.xuncorp.spw.workshop.api` 仅新增一个方法：`WorkshopApi.Playback.isPlaying(): Boolean`（`@SinceApi(spwVersion="1.20.0", modVersion="0.1.0-dev24")`）。
- 唯一继承 PF4J `ExtensionPoint` 的扩展点仍只有 `PlaybackExtensionPoint`，没有曲库、音乐源、媒体浏览树或侧栏导航项注册扩展点。
- `WorkshopApi.Library` 仅提供针对宿主已有曲库的只读异步查询（`getTrackById`、`getCoverById`、`getAllTracks`、`getTracks`），没有向原生曲库写入或注册外部音乐源的公开入口。
- `WorkshopApi.Ui` 仅提供 `toast`。

**结论**：SPW `1.20.0` 的公开创意工坊 API 尚无法将 Navidrome 接入原生曲库页面。因此继续沿用插件自有 Compose 页面承载 Navidrome 浏览体验，并通过已验证的 `1.20.0` 原生播放桥接入 SPW 原生播放队列、音频流、封面、歌词与收听记录。

### 1.2 设计目标与边界

本次重构面向日常听歌体验，将现有偏向“双栏纯文字管理面板”的界面升级为贴合 Salt Player for Windows 极简风格的现代桌面音乐库界面：

- **目标**：
  - 视觉上全面融入宿主 `SaltTheme`（深浅色实时跟随、柔和层级、封面视觉主导、无杂乱边框与常驻状态条）。
  - 交互上引入封面墙网格、沉浸式详情页（Hero 封面头 + 面包屑返回）、悬停即播、正在播放曲目高亮与综合搜索。
  - 覆盖日常高频只读浏览场景：专辑（支持多种排序）、歌手、歌单、收藏（星标）及综合搜索（专辑 + 歌曲）。
  - 建设高可靠、隔离安全的列表缩略图异步加载管线，保证滚动流畅且严格隔离账户代次与凭据。
- **非目标与约束**（遵循 `AGENTS.md`）：
  - 不伪造宿主原生音乐源，不写宿主曲库数据库，不持久化回环 URL。
  - 保持只读浏览定位，不引入歌单增删改、标签编辑、点星/取消星标写操作。
  - **零新增外部打包依赖**：不引入 Material 2/3 或外部图标库依赖，全部基于已验证的 `androidx.compose.foundation` + `androidx.compose.ui`（含 `Canvas`/`ImageVector` 矢量绘制）与 `HostTheme`，维持完整依赖隔离与独立构建兼容。
  - 不写死任何新的宿主混淆名；所有网络/解码/磁盘 IO 均不阻塞 UI 线程；切页、取消或切换账户后旧结果不得回填。

---

## 2. 信息架构与导航设计

### 2.1 三种顶层页面状态

彻底区分连接前后视图，避免未连接时表单与空列表堆叠：

1. **凭据恢复态（`restoring == true`）**
   - 居中轻量状态卡：品牌矢量徽标 + “正在恢复 Navidrome 连接…” + 副文案“正在通过 Windows DPAPI 读取已保存凭据”。
2. **未连接引导页（`!connected && !restoring`）**
   - 居中圆角登录卡片（最大宽度 `460dp`，窄屏自适应留白）：
     - 顶部品牌头：音乐徽标 + `Navidrome` + 简短说明（“连接你的音乐服务器，通过 SPW 原生引擎播放”）。
     - 表单项：服务器根地址（提示不要追加 `/rest`）、用户名、密码（支持明文显隐切换与回车直接提交）、显式允许 HTTP 勾选框。
     - 底部状态区：DPAPI 加密保护说明、错误提示条、主操作按钮「连接并保存」，以及在存在异常/旧凭据时可触发的二次确认「退出并忘记」。
3. **已连接音乐库主界面（`connected`）**
   - 由 **精简顶栏** + **按需展开的账户与缓存面板** + **按需显示的提示条** + **主内容工作区** 构成，底部保留 `96dp` 安全区以避让 SPW 原生播放栏。

### 2.2 精简顶栏设计

宽屏单行水平排布，窄屏（`< 780dp`）自然折为两行：

```text
[ 专辑 | 歌手 | 歌单 | 收藏 ]      [ 🔍 搜索歌曲或专辑...   × ]   [ ↻ ]  [ ● 用户名 ▾ ]
```

- **左侧主导航胶囊（4 个顶级分区）**：
  - `专辑`（默认进入）：专辑封面网格 + 顶部轻量排序胶囊（`最近添加`、`最近播放`、`常听`、`名称 A-Z`、`随机`）。默认采用 `最近添加`（`newest`），便于打开即看新入库内容；再次点击 `随机` 可换一批随机专辑。
  - `歌手`：完整歌手索引列表（`getArtists`）+ 本地即时关键字过滤框，点击歌手进入歌手详情页查看其专辑网格。
  - `歌单`：歌单封面卡片网格（`getPlaylists`），点击进入歌单详情页。
  - `收藏`：基于 `getStarred2` 的只读收藏页，顶部切换 `收藏歌曲 (N)` 与 `收藏专辑 (M)`；收藏歌曲支持「播放全部」，收藏专辑点击进入专辑详情。
- **中间内联搜索框**：
  - 矢量搜索图标、占位文案、有内容时显示清除按钮；按 `Enter` / 小键盘 `Enter` 或点击右侧微型提交图标触发综合搜索。
  - 进入搜索结果后，顶栏导航不高亮四分区之一，搜索视图顶部提供 `← 返回` 按钮回到搜索前视图。
- **右侧轻量操作**：
  - 矢量「刷新」图标按钮：刷新当前视图数据（在详情页则刷新当前详情，且清除当前视图相关的失败封面标记）。
  - **账户状态胶囊**（绿点 + 用户名 + 展开箭头）：点击切换展开/收起「账户与缓存面板」。面板中集中呈现：服务器地址、已用音频缓存大小（如 `24.6 MB`）+「清理缓存」按钮、展开修改服务器/凭据表单、二次确认「退出并忘记」。

### 2.3 主-详钻取导航栈（Master-Detail Drill-Down）

取代旧版固定左右分栏（左侧纯文字窄栏 + 右侧歌曲表），改用全宽沉浸式视图切换并维护轻量页面栈，**返回上一级时保留原列表数据与分页状态，不重新拉取**：

- `专辑墙` → 点击卡片 → `专辑详情页`（顶部 `← 返回专辑`）
- `歌单墙` → 点击卡片 → `歌单详情页`（顶部 `← 返回歌单`）
- `歌手列表` → 点击歌手 → `歌手详情页`（顶部 `← 返回歌手`，展示该歌手专辑墙）→ 点击专辑 → `专辑详情页`（顶部 `← 返回 <歌手名>`）
- `收藏`（收藏专辑子标签）→ 点击专辑 → `专辑详情页`（顶部 `← 返回收藏`）
- `综合搜索`（上方匹配专辑横排 + 下方匹配歌曲表）→ 点击匹配专辑 → `专辑详情页`（顶部 `← 返回搜索`）

### 2.4 页面细节规范

#### A. 专辑 / 歌单封面卡片网格
- 使用 `LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 156.dp))`，卡片间距 `14dp`。
- 卡片结构：
  - 上半部：`aspectRatio(1f)` 1:1 圆角（`10dp`）封面区域，内含异步缩略图或精致占位图；
  - 悬停态（`hovered`）：卡片背景呈现柔和 `hover` 色，封面右下角浮现圆形强调色「▶」快捷播放按钮；点击该按钮直接拉取该专辑/歌单全部曲目并从第 1 首开始播放，不强制跳转详情（失败时给出轻量提示）；
  - 下半部：专辑/歌单名（13.5sp SemiBold，最多 1 行省略）+ 辅助行（艺术家或创建者 · 曲目数，12sp `subText`，单行省略）。
- 分页加载：专辑与搜索歌曲支持平滑底部「加载更多」按钮（加载中显示进度文案并防重复点击）。

#### B. 沉浸式专辑 / 歌单详情页
- **顶部返回条**：`← 返回<来源名称>`。
- **Hero 头部卡片**：
  - 宽屏左图右文（封面 `132dp × 132dp`，圆角 `12dp`）；窄屏采用紧凑横向布局（封面 `88dp × 88dp`）。
  - 右侧信息：分类徽章（`专辑` / `歌单`）、标题（22sp Bold，最多 2 行）、副信息（艺术家 / 曲数 / 总时长格式化如 `12 首 · 46 分 18 秒`）。
  - 操作行：强调色药丸主按钮 **`▶ 播放全部`**、次按钮 **`↻ 刷新`**（以及在详情曲目已加载时，若有正在播放曲目直接高亮定位）。
- **曲目列表**：
  - 去除沉重网格框线，仅保留轻盈表头与行间极细分隔（或纯靠悬停高亮与适度行高 `48–52dp` 区分层次）。
  - **列布局**：
    - 序号 / 播放触发列（`36dp`）：
      - 鼠标悬停时显示可点击的强调色「▶」图标（**单击即播**）；
      - 若为当前 SPW 正在播放的本会话曲目，非悬停态显示强调色「播放中音波/指示图标」（暂停时显示柔和暂停态图标）；
      - 其余状态显示曲目序号。
    - 混合曲目列表（歌单详情、收藏歌曲、综合搜索歌曲）在标题左侧增加 `36dp × 36dp` 圆角缩略图；单张专辑详情不重复显示封面与专辑列，让歌名与艺术家更舒展。
    - 宽屏展示：标题 / 艺术家 /（混合列表显示专辑）/ 时长（右对齐）；窄屏合并为标题 + `艺术家 · 专辑` 双行 + 右侧时长。
  - **交互**：单击选中行，双击整行播放，点击悬停「▶」图标直接播放，选中行后按 `Enter` 播放。

#### C. 综合搜索页
- 使用 `search3` 同时请求匹配专辑（最多 12 张）与匹配歌曲（每页 50 首，支持继续分页）。
- 页面上方若存在匹配专辑，以 `LazyRow` 横向展示精致专辑卡片（点击直达专辑详情，带快捷播放按钮）；下方展示匹配歌曲列表及「加载更多歌曲」。

#### D. 按需状态与提示反馈
- 移除旧版常驻 `StatusBar` 与固定文案 `"播放与歌词由 SPW 原生播放栏承载"`。
- 仅在以下情况展示轻量横幅提示：
  - 侧栏入口不可用警告；
  - 网络错误 / 凭据错误 / 播放桥异常（带「关闭」或「重试」按钮）；
  - 瞬时操作反馈（如“已清理缓存”、“正在开始播放…”、“已是最新”），展示简洁轻量通知条并自动在数秒后淡出/收起（或可手动关闭）。

---

## 3. 数据与后台能力扩展

### 3.1 `Models.java` 增量扩展
保持现有 `Song`、`Collection` 兼容（不破坏已有调用与测试），补充轻量只读模型：
- `Models.Artist(String id, String name, long albumCount, String coverId)`：解析 `getArtists` / `getArtist` 返回项。
- `Models.SearchResult(List<Collection> albums, List<Song> songs)`：承载 `search3` 综合结果。
- `Models.StarredResult(List<Collection> albums, List<Song> songs)`：承载 `getStarred2` 只读结果。
- `Models.AlbumOrder` 枚举（或协议常量）：`NEWEST("newest")`、`RECENT("recent")`、`FREQUENT("frequent")`、`ALPHABETICAL_BY_NAME("alphabeticalByName")`、`RANDOM("random")`。

### 3.2 `SubsonicClient.java` 增量端点
均沿用现有 `v=1.16.1`、随机盐 token 认证、JSON 解析与安全错误包装：
- `albums(String type, int offset)`：支持 `getAlbumList2` 的 `type` 参数（保留 `albums(int offset)` 默认调用 `alphabeticalByName` 以兼容现有测试）。
- `artists()`：调用 `getArtists`，展平各 `index.artist` 为有序列表。
- `artistAlbums(String artistId)`：调用 `getArtist(id)`，解析 `artist.album` 列表。
- `starred()`：调用 `getStarred2`，解析 `starred2.album` 与 `starred2.song`。
- `searchAll(String query, int songOffset, int albumCount)`：调用 `search3`（首次请求 `albumCount=12, songCount=50, songOffset=0`，后续加载更多歌曲 `albumCount=0, songCount=50, songOffset=offset`）；保留 `search(String query, int offset)` 兼容既有测试。
- `cover(String id, int size)`：扩展 `getCoverArt` 支持指定 `size`（如 `96`、`300`、`1024`），保留 `cover(String id)` 默认 `1024`。校验 HTTP 200、`image/*` 及合理大小上限（缩略图可设 `1 MiB` 上限，高清封面维持 `4 MiB`）。

### 3.3 `AppSession.java` 增量能力
- **正在播放曲目通知**：新增轻量值对象 `PlaybackState(String songId, boolean playing)` 与监听接口 `onPlaybackState(Consumer<PlaybackState> listener)`。在既有 `refreshPlayback()` 采样拿到 `Song` 与 `snapshot.playing()` 时，仅当 `(songId, playing)` 变化才通过 EDT 回调 UI；切换回非本会话曲目或 `disconnect()` 时通知 `null`。不新增任何宿主反射或轮询线程。
- **异步封面拉取入口**：提供受账户代次 `epoch` 保护的 `fetchCover(String coverId, int size, long expectedEpoch)` 或受控客户端访问，使 `CoverArtLoader` 不直接持有明文凭据或 URL，且在 `disconnect()` / 切账号后立即失效。
- **非阻塞断开与缓存大小**：`cacheBytes()` 供账户面板展示格式化后的音频缓存大小；确认 `disconnect()` 中音频缓存清理行为不阻塞 Swing EDT（如果需清磁盘缓存，转交后台单线程或按既有语义确保不卡 UI）。

---

## 4. 缩略图加载管线设计（`CoverArtLoader`）

- **并发与线程池**：独立 4 线程守护池 `navidrome-covers`，避免封面请求挤占主列表/播放元数据使用的 `network` 线程池。
- **缓存策略**：
  - 缓存键为 `(epoch, coverId, size)`。
  - LRU 内存缓存保存已解码的 `ImageBitmap`，按近似像素字节预算控制（上限 `24 MiB` 或最多 `140` 项，先到先淘汰）。
  - 单独维护轻量失败集合 `failedKeys`（按 `(epoch, coverId, size)`），避免滚动重绘时对坏封面反复请求；点击「刷新」或切换账户时清空。
- **请求去重与生命周期**：
  - 相同键的并发请求合并（in-flight map），只发一次 HTTP 请求。
  - 页面调用 `rememberCoverBitmap(loader, coverId, size)`：先同步命中内存缓存，未命中则在 `LaunchedEffect(epoch, coverId, size)` 中异步请求；组件离开视口被取消时，若不再有活跃监听者则取消尚未执行的任务。
  - 账户切换、登出、页面关闭时调用 `loader.invalidate(newEpoch)`，立即清空内存缓存、失败记录并取消全部在途任务。
- **图像解码兼容性**：
  - 在编码和验证阶段核对 Compose Desktop 实际可用且在 SPW `1.20.0` 宿主类路径与独立构建下均 ABI 通过的字节转 `ImageBitmap` 方法（如 `org.jetbrains.skia.Image.makeFromEncoded` + `toComposeImageBitmap()`，或标准 `ImageIO` 转换路径），并纳入自动化测试与宿主 ABI 测试。

---

## 5. 视觉与代码模块划分

### 5.1 `HostTheme.kt` 扩展
- 将已解析的 `popup` 色纳入 `NativePalette`（供账户浮层面板使用）。
- 新增柔和派生色：`hover`、`cardBorder`、`coverPlaceholder`、`scrim`，深浅色模式分别校准对比度。

### 5.2 UI 文件拆分（均在 `vip.mystery0.spw.navidrome.ui`）
- `NativeUiHost.kt`：保留 `install` / `uninstall` / `Panel` 入口与顶层页面骨架。
- `NativeState.kt`：分层状态管理——按浏览视图（主列表、详情页、搜索、快捷播放加载）隔离 `ViewRequest`，保留上级浏览缓存以便无刷新返回，接入 `AppSession.PlaybackState` 与瞬时提示状态。
- `CoverArtLoader.kt`：缩略图缓存、并发去重、代次隔离与解码封装。
- `NavidromeIcons.kt`：基于 Compose `Canvas` / `ImageVector` 绘制的统一风格矢量图标（搜索、清除、返回、刷新、播放、暂停/音波、专辑、歌手、歌单、收藏、账户、警告、占位唱片）。
- `NavidromeComponents.kt`：基础设计系统组件（胶囊标签、筛选胶囊、带悬停与快捷播放的封面卡片、现代化曲目行、Hero 头部、空态/加载态、轻量提示条、按钮与输入框）。
- `NavidromeScreens.kt`：恢复页、居中登录引导页、专辑墙、歌手列表与详情、歌单墙、收藏页、综合搜索页、专辑/歌单详情页、账户与缓存浮层面板。

---

## 6. 验收标准

1. **构建与依赖隔离**：
   - `.\build.ps1 -HostHome 'H:\SteamLibrary\steamapps\common\Salt Player for Windows'` 全量编译、单测、真实宿主 `HostBindingsTest` 与 `hostUiAbiTest` 全部通过。
   - `python tools/build.py --standalone --jdk <jdk>` 独立构建与测试通过，且独立编译产物放入 SPW `1.20.0` 宿主类路径后的播放与 UI ABI 校验通过。
   - 包内清单、权限（保持仅 `class-transform`）、依赖隔离（无宿主/Compose/Kotlin/PF4J/JNA 泄漏）与 AndroidX / Workshop API 成员引用校验 0 缺失。
2. **自动化回归覆盖**：
   - 新增/扩展单元测试覆盖：`SubsonicClient` 新端点（`getAlbumList2` 多排序、`getArtists`、`getArtist`、`getStarred2`、`search3` 综合结果、`getCoverArt` 指定尺寸）、`CoverArtLoader`（缓存命中、并发去重、代次失效清理、失败缓存与刷新重置）、`NativeState`（主-详钻取与返回保留状态、旧请求淘汰、账户切换清空、快捷播放与正在播放高亮同步）、`AppSession` 播放状态通知。
3. **代码质量与文档同步**：
   - `git diff --check` 无空白错误；代码遵循 `.editorconfig`（不压行、中文注释、英文日志）。
   - 同步更新 `README.md`、`docs/usage.md`、`docs/architecture.md`（若适用）以准确反映新界面功能与只读范围；不擅自提交、推送、安装或修改 `project.json` 发布行为（版本号按需说明）。
4. **实机验收清单（留待用户确认）**：
   - 深浅色主题切换下登录引导页、主浏览页、封面卡片与账户浮层视觉协调；
   - 专辑多排序封面墙、歌手钻取、歌单、收藏与综合搜索浏览及封面懒加载流畅无卡顿；
   - 封面快捷播放、曲目悬停播放与双击播放正常触发 SPW 原生出声，且当前播放曲目高亮准确。
