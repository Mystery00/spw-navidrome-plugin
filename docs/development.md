# 开发与发布

## 构建环境

Windows、JDK 25、Python 3.10 或更高。Gradle Wrapper 自动下载构建依赖，版本以构建脚本为准。插件信息位于 `project.json`；宿主、Kotlin、Compose 等运行时由 SPW 提供，不打入安装包。

### 独立构建

无需安装 SPW，使用公开 Workshop API 编译，与 GitHub Actions 的构建路径一致：

```powershell
python tools/build.py --standalone --jdk 'C:\Java\jdk-25'
```

脚本运行元数据校验、协议与流服务、请求隔离、真实 Windows DPAPI 合成凭据、页面状态、主题、缩略图解码与缓存、权限及 Metadata 重命名回归，然后打包。API 由 JitPack 提供。要额外验证独立产物，可在同一命令末尾添加 `--host '<SPW 安装目录>'`。脚本解包刚生成的安装包，使用其中的产品类和宿主的运行库执行播放绑定、UI 链接与图片解码测试。

### 本机宿主构建

修改宿主适配或准备发布时，使用实际安装的受支持 SPW：

```powershell
.\build.ps1 -HostHome 'C:\Program Files (x86)\Steam\steamapps\common\Salt Player for Windows' -JdkHome 'C:\Java\jdk-25'
```

也可通过 `SPW_HOME` 和 `JAVA_HOME` 指定路径。构建器提取宿主 API 作为编译输入，并检查动态播放绑定、主题、配置页面与侧栏挂载点。抽取物保留在被 Git 忽略的目录内，不得随源码分发。UI ABI 测试核对产品字节码对 Compose、Workshop、Skia、协程和 ImageIO 的类型与成员引用，并调用安装目录自带的 Skia 解码合成 PNG。视觉、交互与出声仍需在 SPW 中验收。

产物为 `build/dist/plugin-vip.mystery0.spw.navidrome-<版本号>.spmod` 及内容相同的 `.zip`，构建器打印 SHA-256 并检查包内没有宿主、Compose、Kotlin、PF4J 或测试类。

## 按改动选择验证

### 代码格式

遵循根目录 `.editorconfig`：代码使用四空格缩进，JSON/YAML 使用两空格。展开密集的多语句代码、条件和异常处理；许可证与官方 Gradle Wrapper 保留上游格式。

Java 使用 google-java-format 1.37.0 的 `--aosp` 风格；纯格式整理保留导入、修饰符顺序及字符串，不混入清理。Kotlin 和 Gradle Kotlin DSL 使用 ktfmt 0.65 的 `--kotlinlang-style --do-not-remove-unused-imports`；Python 使用 Black 26.10.0 默认风格。PowerShell 展开参数、管道和控制块，整理后用 PowerShell Parser 检查语法。格式工具仅用于开发，不加入插件运行依赖。

### 验证范围

| 改动 | 验证入口 |
| --- | --- |
| 文档 | 相对链接、命令与现有脚本一致性；无需重新编译产品。 |
| 发布元数据或 tag 解析 | `python tools/test_build.py`。 |
| Java 协议、缓存与请求隔离 | 下方 Java 回归命令。 |
| 播放记录与有效收听 | Java 回归中的 `PlaybackReportingTest`；虚拟时间验证门槛和去重，模拟 HTTP 验证实际请求。宿主侧修改追加 ABI 检查。 |
| 凭据、原生状态、Compose 或完整安装包 | 独立构建；涉及宿主签名时追加本机宿主构建。 |
| 原生 UI、主题、播放桥 | 本机宿主构建及受支持 SPW 中的实际操作。 |
| 动态反射、Metadata 与混淆兼容 | `HostReflectionTest` 验证唯一性和缺失拒绝；`metadataRenamingTest` 改写合成夹具的 JVM 类与成员名并保留 Metadata。追加实际宿主的 `HostBindingsTest`、`hostUiAbiTest`，不能只测重命名夹具。 |
| 自动发布工作流 | 工作流语法检查、独立构建和产物清单核对；不为测试擅自推送发布 tag。 |

Java 回归可使用 JDK 21，不编译 Compose；额外传入 `-HostHome` 才会通过宿主 JNA 执行 DPAPI 测试：

```powershell
.\build.ps1 -TestOnly -JdkHome 'C:\Java\jdk-21'
```

本地自动测试使用模拟 HTTP 服务、临时缓存和合成凭据，不需要真实 Navidrome 账号。真实账号只由用户在 SPW 内输入，不读取已保存凭据开展测试。

重命名夹具工具位于 `tools/remap_fixture.py`，只处理测试编译结果，产物保存在 `build/fixtures/`。它不修改真实宿主，也不参与插件打包。工具自身测试可运行 `python tools/test_remap_fixture.py`，需要 `JAVA_HOME` 指向 JDK。

## 发布

先完成独立构建和本机宿主构建，再检查安装、启停、重启后的登录恢复、深浅色切换，以及 MP3/FLAC 播放、切歌、拖动、封面和歌词。UI 显示播放中不能作为实际出声的证据。不能完成的验收项应在发布说明中明确。

### 同步发布 GitHub 与 Steam

SPW 的创作中心默认隐藏。需要通过界面发布时，按[官方发布说明](https://saltplayer.com/workshop/publishing)在 Steam 的 SPW 启动选项中添加 `--workshop-publisher`，下次从 Steam 启动后检查「创意工坊」页面。日常订阅和使用插件无需添加此参数。

1. 将 `project.json` 版本更新为本次版本，完成上述验证。核对本地提交、远端分支和已有标签。仅更改版本号、推送分支或更新工坊都不会触发 GitHub Release。
2. 在 `main` 分支确认 `HEAD` 就是待发布提交，显式推送该提交和对应的版本标签。以下示例从项目元数据读取版本。

```powershell
$tag = 'v' + (Get-Content -Raw -Encoding UTF8 project.json | ConvertFrom-Json).version
git tag $tag HEAD
if ($LASTEXITCODE -ne 0) { throw 'Cannot create release tag' }
git push --atomic origin HEAD:refs/heads/main "refs/tags/$tag"
```

3. 在 GitHub Actions 核对该标签对应的构建和发布任务均成功，确认 Release 已公开，下载唯一的 `.spmod`。校验附件摘要、两份清单中的版本与插件标识，以及包内依赖隔离。
4. 打开 SPW「创意工坊创作中心 → 已上传 Mod」，选择[已有的 SPW Navidrome 条目](https://steamcommunity.com/sharedfiles/filedetails/?id=3826194199)，点「更新 Mod」。使用上一步核对过的同一份安装包，填写本次更新说明，保留教程链接、预览图和视频。等待上传完成，避免新建重复条目。
5. 分别检查 GitHub Release 的公开附件和工坊的改动说明、订阅包版本及教程入口。单侧成功时仅补齐另一侧，不移动已有标签。

工作流仅接受 `v主版本.次版本.修订版本`，不接受前导零、预发布或构建后缀。安装包文件名和清单版本取自 tag，`project.json` 的版本用于未指定 tag 的本机构建。可用 `--tag v1.2.3` 在本地验证版本覆盖。

[发布工作流](../.github/workflows/release.yml) 在 Windows runner 构建并上传产物，再在独立发布任务中创建 Release 草稿、上传 `.spmod`、公开 Release。仅发布任务有仓库写权限，使用内置 `GITHUB_TOKEN`，无需配置个人访问令牌。

失败重跑可恢复草稿，已公开版本不会被覆盖。需要替换已发布的安装包时，请发布新的 tag。GitHub Actions 不负责 Steam 创意工坊上传。更新预览图时可用仓库内的[16:9 横版](assets/workshop-preview-16x9.png)或[1:1 方版](assets/workshop-preview-1x1.png)。
