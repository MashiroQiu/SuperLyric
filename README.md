## SuperLyricX 1.0.0 R4 · 多播放器歌词恢复

[下载 R4 签名 APK](https://github.com/MashiroQiu/SuperLyric/raw/refs/heads/apk-20261111-paired/SuperLyricX-1.0.0-api102-r4-R8-20270102.apk) · 5.50 MB · [源码](https://github.com/MashiroQiu/SuperLyric/commit/bb82b26767d9ed4a9b2688bf6a2a264a0979029e)

R3 可以直接覆盖安装，保留 API 102、热重载和 R8 裁剪。词幕 XY23 仍兼容。播放器的同时播放设置可以保留。

- 最后开始播放的会话优先。当前播放器暂停、停止或结束会话时，把歌词交还给仍在播放的上一款播放器。后台进度、短暂缓冲和重复同步不再抢占歌词。
- 为当前选中的 APP_HOOK 插件保留最多六份近期成功返回的歌词。核对包名、插件、歌名、歌手、时长及可用的专辑和媒体 ID，命中后直接恢复。新提交可替换缓存。未命中仍执行原有插件策略，未增加联网重试或录音。
- 按系统会话标识保留已有监听，减少重复读取和完整歌词传输。进度线程按下一行时间调度，暂停及最后一行后取消定时任务。

### 验证

121 项 JVM 测试通过，已核验签名、API 102、热重载及插件入口。模拟 90 秒间奏只安排一次换行回调，连续 100 次会话列表更新未重复注册同一会话。尚未在实体手机测量耗电和温度。插件从未返回有效歌词或会话已清理时，无法从这份内存缓存恢复。

SHA-256 `b4245ef7939946ef11642bd99ac076de4ec84a91c0eb072949f727ac01372e4d`

---

## SuperLyricX 1.0.0 R3 · 播放恢复修复

[下载 R3 签名 APK](https://github.com/MashiroQiu/SuperLyric/raw/refs/heads/apk-20261111-paired/SuperLyricX-1.0.0-api102-r3-R8-20270102.apk) · 5.50 MB · [源码](https://github.com/MashiroQiu/SuperLyric/commit/a8210f9a82260de4d979d758b17cafbe054d83b2)

使用 SuperLyricX R2 的用户可以直接覆盖安装，词幕 XY23 无需更新。首次从旧版迁移请先禁用旧 SuperLyric，并按[配套安装说明](https://github.com/MashiroQiu/SuperLyric/releases/tag/slx-api102-r8-20270101)设置作用域后重启。

### 这次改了什么

- 参考[旧版 R10](https://github.com/MashiroQiu/SuperLyric/commit/67ebae2ebabbd92926dd9c1a0624d7fdf79b84be)，区分读取到的停止状态和实时停止事件。首次同步或重复读取停止状态不会触发延迟清除。正常停止和会话结束仍会清理。
- 停止后重新播放时补发缓存的完整歌词，兼容中途缓冲。普通暂停后继续播放只需更新进度。
- 其他播放器仍在播放时，后台播放器迟到的曲目信息不会抢占当前歌词查询。切回时若识别出歌曲已变更，会请求最新信息。
- 保留 API 102 热重载、R8 及资源裁剪。验证了 Binder 死亡监听已被解除时的重载交接。

### 验证

R2 在两项新测试中复现了错误清空和只发送进度的问题。R3 共 109 项 JVM 测试通过，已核验签名、热重载入口与插件入口。尚未在实体手机验证。建议测试开机直接播放、A 暂停后播放 B、B 直接打断 A、切回 A，以及暂停后恢复。

SHA-256 `b4bd1b8d4be51dc79f3fbf100d17cf9ed9614adc34c60f3ce343f6a168694052`

---

## SuperLyricX R2 与词幕 XY23 · R8 精简版

- [SuperLyricX-1.0.0-api102-r2-R8-20270101.apk](https://github.com/MashiroQiu/SuperLyric/raw/refs/heads/apk-20261111-paired/SuperLyricX-1.0.0-api102-r2-R8-20270101.apk) · 34.00 MB → 5.50 MB，减少 83.8% · 源码 [`71f8c5d`](https://github.com/MashiroQiu/SuperLyric/commit/71f8c5d85c0dc15b01d15ef2e69c2b9afa970e46)
- [Lyricon-1.0.50-xy23-api102-R8-20270101.apk](https://github.com/MashiroQiu/lyricon/raw/refs/heads/apk-20261111-paired/Lyricon-1.0.50-xy23-api102-R8-20270101.apk) · 29.37 MB → 5.83 MB，减少 80.1% · 源码 [`39dd1bd`](https://github.com/MashiroQiu/lyricon/commit/39dd1bda86cdac44900de0e0681cf1f7981e00c8)

两个签名 Release 包均启用 R8 和资源裁剪。SuperLyricX 额外压缩 DEX，并保留外部插件需要的接口。词幕缩小 OpenAI SDK 的保留范围，保留歌词翻译和流式解读使用的 Chat Completions 模型。

### 安装与验证

- 上一组 R1 和 XY22 用户可以直接覆盖安装。签名与上一版一致，版本号已递增。首次从旧 SuperLyric 迁移请先禁用旧模块，启用 X 的系统框架和词幕的系统界面作用域，再重启一次。
- 建议测试切换音乐应用、熄屏再亮屏、控制图标、AI 翻译和流式解读。若更新后热重载未生效，可重启一次。
- 已检查 R8 输出、APK 签名、API 102 入口、热重载方法、插件入口和词幕控制图标。单元测试在 JVM 上运行，尚未在手机实测裁剪版。
- [上一版 R1 与 XY22](https://github.com/MashiroQiu/lyricon/releases/tag/slx-api102-20270101) 仍可下载。回退至低版本前请先备份配置。

- SuperLyricX 共 104 项测试通过，SHA-256 `97e53746357137dfebd3c34e276e23eab6bcef23811854684cab01414b82bcf7`

- lyricon 共 145 项测试通过，SHA-256 `d7242c64324d99ff10f159c08bbd574f0551d8cc8b3edc729b6d7854d7321891`

---

## SuperLyricX 与词幕配套测试版 · 2027-01-01

- [SuperLyricX-1.0.0-api102-r1-20270101.apk](https://github.com/MashiroQiu/SuperLyric/raw/refs/heads/apk-20261111-paired/SuperLyricX-1.0.0-api102-r1-20270101.apk) · 源码 [`8005f62`](https://github.com/MashiroQiu/SuperLyric/commit/8005f624e3c4abd091caab23a74e560f9c123441)
- [Lyricon-1.0.50-xy22-api102-slx-20270101.apk](https://github.com/MashiroQiu/lyricon/raw/refs/heads/apk-20261111-paired/Lyricon-1.0.50-xy22-api102-slx-20270101.apk) · 源码 [`cf84be2`](https://github.com/MashiroQiu/lyricon/commit/cf84be2bdf1a347282a1da888b6a1c3bf947e246)

SuperLyricX 基于 [HChenX/SuperLyricX 3da3155](https://github.com/HChenX/SuperLyricX/commit/3da315512adf46937e19e28f5f817aaffaa42a42)，在 MashiroQiu/SuperLyric 的独立分支维护。保留 R9 作为回退版本。热重载会重新接管系统服务并恢复仍存活的订阅，重新读取媒体会话。

词幕通过 SuperLyricApi 5.0 在系统界面接收歌词，沿用现有的超级岛避让、图标、逐字高亮和译文显示。熄屏时暂停接收，亮屏时恢复。播放期间若长时间没有回调，会检查订阅状态并尝试重连。

### 首次迁移

1. 备份配置。先在 LSPosed 禁用旧 SuperLyric。旧版与 X 不能同时启用。
2. 安装两包。词幕可覆盖本仓库 12 月 30 日配套包。X 是独立应用，官方版 X 与本版签名不同。
3. 在支持 API 102 的 LSPosed 中启用 SuperLyricX，勾选系统框架。保留词幕原作用域并确认勾选系统界面。首次迁移重启一次。
4. 打开 X 确认服务正常。默认使用网络词源，如需 QQ 音乐、网易云或酷狗概念版的本地歌词，在 X 的「插件 → 商店」按需装对应插件，按提示设置作用域。
5. 可先试开机直接播放、切换播放器、息屏再亮屏。若需回退，禁用 X，重新启用 R9，恢复旧配套词幕后重启。

### 验证

两包均为签名 Release 构建，关闭了代码混淆和资源缩减。已核对签名、模块入口和 API 102 声明。热重载交接使用模拟 Binder 测试，尚未在实体手机上验证 LSPosed、实际歌词显示和功耗。

- SuperLyricX 共 104 项测试通过，SHA-256 `969041002daeeacad5a6ae75dd175ac36c2031424db64e5f6dffe1dc2d0e8df7`

- lyricon 共 145 项测试通过，SHA-256 `60cca4728319d0459eef6e76887ce88330fac72c1f30f0ba0a30468b3ab1c461`

---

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
