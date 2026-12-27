# SPW Navidrome

本项目参考了 [FUFUTPR/spw-netease-plugin（SPW 网易云音乐插件）](https://github.com/FUFUTPR/spw-netease-plugin) 的宿主桥接与安装包组织思路，并针对 Navidrome 重新实现。感谢原作者的开源工作，详见 [第三方说明](THIRD_PARTY.md)。

在 Salt Player for Windows 中浏览 Navidrome 音乐库，使用 SPW 原生播放器播放歌曲、显示封面和歌词。

## 下载

- [GitHub Releases](https://github.com/Mystery00/spw-navidrome-plugin/releases)：下载 `.spmod` 安装包。
- [Steam 创意工坊](https://steamcommunity.com/sharedfiles/filedetails/?id=3826194199)：订阅后在 SPW 模组管理中启用。

## 功能与要求

- 从专辑封面墙、歌手、歌单或收藏浏览音乐，也可同时搜索专辑和歌曲。封面快捷播放和曲目列表都使用 SPW 原生队列。
- 原生封面和歌词，内嵌页面跟随 SPW 深浅色主题。
- 保存服务器与账号，密码由 Windows DPAPI 加密，重新启用时自动恢复连接。
- 向 Navidrome 上报正在播放与有效收听记录，同一轮播放只计一次。

原生播放接入与新版音乐库页面均已在 **Windows / Steam SPW 1.20.0** 上通过用户实机验证。使用时需要可访问的 Navidrome 服务器。此前的验证基线为 1.19.2，本次未在该版上全量复测。插件通过 Kotlin Metadata 和字节码结构定位宿主能力，结构缺失或匹配不唯一时会拒绝绑定。其他宿主版本需要单独验证。

插件内的浏览列表独立于 SPW 原生曲库。开发版的[原生曲库占位实验](docs/usage.md#原生曲库占位实验)支持在 Navidrome 歌单详情页按原顺序创建 SPW 本地歌单。歌单创建与排序、原生曲库双击播放、音频输出、进度跳转、封面和歌词已在 SPW 1.20.0 实机验证。两种入口都需要联网，不支持离线同步或服务器歌单编辑。

## 快速开始

1. 通过 Steam 创意工坊订阅，或在 SPW「设置 → 创意工坊 → 模组管理」导入 `.spmod`，启用并授予「允许修改应用行为与界面」权限。
2. 从左侧「Navidrome」进入页面，也可打开模组「配置」。填写服务器根地址（如 `https://music.example.com/navidrome/`，不要追加 `/rest`）、用户名和密码，点击「连接并保存」。使用 HTTP 时需显式允许。
3. 点击封面打开详情，或把鼠标移到封面上，点击右下角播放按钮直接播放。曲目支持双击播放，选中后也可按 Enter。暂停、切歌和拖动在 SPW 原生播放栏操作。

账户管理、缓存、升级和故障处理见 [使用说明](docs/usage.md)。普通使用无需安装 JDK 或 Python。

## 开发与反馈

- [开发与发布](docs/development.md)：构建、测试和 tag 自动发布。
- [架构说明](docs/architecture.md)：模块职责、宿主适配与数据边界。
- [文档规范](docs/documentation.md)：文档分类与维护约定。

请通过 [GitHub Issues](https://github.com/Mystery00/spw-navidrome-plugin/issues) 反馈问题，附插件版本、SPW 版本、安装渠道和脱敏错误信息。不要提交密码、凭据文件或带认证参数的 URL。

本项目采用 [MIT 许可证](LICENSE)，是非官方第三方插件，与 Salt Player、Navidrome 无隶属关系。
