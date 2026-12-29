## 2026-12-30 · LSPosed API 102 配套测试包

- [SuperLyric-4.2-api102-r9-20261230.apk](https://github.com/MashiroQiu/SuperLyric/raw/refs/heads/apk-20261111-paired/SuperLyric-4.2-api102-r9-20261230.apk) · 源码 [`750a211`](https://github.com/MashiroQiu/SuperLyric/commit/750a2116ab6c66a19f83a8d7b424869bb6bcff83)

SuperLyric 4.2 R9 处理开机后 SystemUI 持续报 `SERVICE_UNAVAILABLE`、播放器有歌词但状态栏不显示的问题。如果进程启动时没有拿到服务，SystemUI 会通过受状态栏权限保护的请求重新获取服务，订阅成功后立刻读取正在播放的歌曲。熄屏或旧连接迟到时忽略过期回调。

R8 合并了[上游 6 个提交](https://github.com/HChenX/SuperLyric/compare/c616b55...281e5cb)。酷狗音乐和概念版优先读取播放器实际加载的歌词。本分支保留了兼容路径，只有播放进程无法安装歌词回调时才通过酷狗接口检索。QQ 音乐修复部分 QRC 歌词遇到双引号时截断的问题。Apple Music 更新歌词视图定位方式。保留 R7 的重连回放和播放状态同步。

词幕主仓与 TTXXXY 均无新提交。两边的通信接口没有变化，可搭配 [12 月 24 日的词幕](https://github.com/MashiroQiu/lyricon/commit/24ec4dee6a5e23ba252569e866c9bb0144cdf20b) 使用。

### 安装

本次 SuperLyric 使用新证书，旧签名版本无法直接覆盖。请先备份需要替换的模块配置，再卸载相应旧包并安装。检查 LSPosed 中的模块开关与作用域，重新安装后建议重启一次。已经使用 12 月 24 日词幕的用户可只替换 SuperLyric。

### 验证

- SuperLyric 通过 631 项单元测试，APK SHA-256 为 `0d9b0a4984deb82840d0b918adc57b1b2ec565c8b13f4b6edfbd2b4905b27173`。

SuperLyric 为保留类名的 Release 构建，已核对签名、版本、API 102 元数据、热重载入口及 SystemUI 作用域。模拟缺失服务后已验证恢复订阅和读取当前歌曲。仍需在设备上验证开机首次播放、亮屏恢复、播放器切换和热重载。本次未修改渲染逻辑或实测耗电。

## 2026-12-06

同日配套测试版，适用于 LSPosed API 102。SuperLyric 同步上游 `c616b55`，词幕同步上游 `01ba91a`。

12 月 6 日的日志显示词幕已创建状态栏视图，SuperLyric 已向应用内界面推送歌词，SystemUI 的转发订阅记录缺失。新版在 SystemUI 的 Application 创建后启动转发，并支持使用 SuperLyric 提供的进度。词幕重建状态栏视图时会补上当前歌曲和进度。

这两个 APK 使用本工作区新生成的同一签名。此前构建所用的私钥在当前工作区不可用，请先导出词幕配置，再卸载旧包、安装两份测试包，在 LSPosed 中重新启用所需作用域，并重启一次。

- [SuperLyric-4.2-api102-r6-20261206.apk](https://github.com/MashiroQiu/SuperLyric/raw/refs/heads/apk-20261111-paired/SuperLyric-4.2-api102-r6-20261206.apk) · 源码 `ab78c4c4` · 620 项测试
- [Lyricon-1.0.50-api102-20261206.apk](https://github.com/MashiroQiu/lyricon/raw/refs/heads/apk-20261111-paired/Lyricon-1.0.50-api102-20261206.apk) · 源码 `b33de6a1` · 135 项测试

两包均检查了签名、版本号和 APK 内的 API 102 热重载入口。手机端仍需复测。

`608d7f485340bc46e48f623b99a5a203d117f6c28fb33f3c81a6a0924d321b01`  SuperLyric-4.2-api102-r6-20261206.apk
`6fdcc71ba0736f8935cc7d867806c7f5b2a7c56d15b2e2e1d6ea52a4b9e7491d`  Lyricon-1.0.50-api102-20261206.apk
