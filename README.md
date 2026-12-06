同日配套测试版，适用于 LSPosed API 102。SuperLyric 同步上游 `c616b55`，词幕同步上游 `01ba91a`。

12 月 6 日的日志显示词幕已创建状态栏视图，SuperLyric 已向应用内界面推送歌词，SystemUI 的转发订阅记录缺失。新版在 SystemUI 的 Application 创建后启动转发，并支持使用 SuperLyric 提供的进度。词幕重建状态栏视图时会补上当前歌曲和进度。

这两个 APK 使用本工作区新生成的同一签名。此前构建所用的私钥在当前工作区不可用，请先导出词幕配置，再卸载旧包、安装两份测试包，在 LSPosed 中重新启用所需作用域，并重启一次。

- [SuperLyric-4.2-api102-r6-20261206.apk](https://github.com/MashiroQiu/SuperLyric/raw/refs/heads/apk-20261111-paired/SuperLyric-4.2-api102-r6-20261206.apk) · 源码 `ab78c4c4` · 620 项测试
- [Lyricon-1.0.50-api102-20261206.apk](https://github.com/MashiroQiu/lyricon/raw/refs/heads/apk-20261111-paired/Lyricon-1.0.50-api102-20261206.apk) · 源码 `b33de6a1` · 135 项测试

两包均检查了签名、版本号和 APK 内的 API 102 热重载入口。手机端仍需复测。

`608d7f485340bc46e48f623b99a5a203d117f6c28fb33f3c81a6a0924d321b01`  SuperLyric-4.2-api102-r6-20261206.apk
`6fdcc71ba0736f8935cc7d867806c7f5b2a7c56d15b2e2e1d6ea52a4b9e7491d`  Lyricon-1.0.50-api102-20261206.apk
