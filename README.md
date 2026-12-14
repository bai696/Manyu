# 漫屿 Manyu

Android 漫画阅读器与 Windows 翻译助手。手机负责阅读、缓存和嵌字，电脑负责连接翻译服务。当前源码对应 **V8.2 测试版**。

[构建指南](docs/BUILD.md) · [连接与使用](windows/使用说明.txt) · [数据与隐私](SECURITY.md) · [上游与许可](NOTICE.md)

公开版不预装在线漫画源，也不会自动安装或信任扩展。可以阅读本地漫画，或通过扩展管理功能自行添加可信来源。

## 阅读流程

1. 手机在原图上绘制可关闭的中文覆盖层。对白会按可用空间调整字号、断行和横竖排，浅色气泡可按轮廓限制覆盖范围。
2. 自动翻译按作品开启，可以只翻当前页，也可以提前翻后续页面或章节。手动切回原文后会记住选择。
3. 启用记忆后，可维护作品译名、人物备注和冲突处理。翻译任务可能携带作品上下文。
4. 电脑助手支持可信局域网和 Tailscale、固定配对码、系统托盘及可选登录自启。阅读器在前台断线时会尝试恢复。任务已提交但结果不明时暂停，避免盲目重发。

## 快速开始

从源码构建需要 JDK 21、Android SDK 37.2、Windows x64、Node.js 26 以及 .NET Framework C# 编译器。首次构建需能访问依赖仓库。在项目根目录运行 PowerShell。

```powershell
.\gradlew.bat :app:assembleDebug :overlay-core:test --no-configuration-cache --max-workers=2 "-Dorg.gradle.isolated-projects=false"
.\windows\build.cmd
```

手机安装 `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`。电脑首次使用时运行 `windows/2-Login.cmd`，再双击 `windows/Manyu.exe`。选择可信网卡并启动，手机长按漫画页，打开「电脑 GPT」并测试配对。

翻译依赖可用的账号授权、模型和网络，可能消耗套餐额度。未缓存的页面会离开手机。请先阅读[隐私说明](SECURITY.md)。此项目由社区独立开发，与上游项目和服务提供方没有官方隶属关系。

## 公开源码与本地版本的差异

- 此仓库聚焦 GPT 图片翻译，保留 OCR 源码。默认不带 NCNN 预编译库、韩文识别模型和 Noto Sans SC 字体。部分本地识别功能需要额外资源，显示可回退至系统字体。
- 已移除八个阅读进度同步服务的客户端配置和 Google 服务配置。请勿依赖这些服务登录，默认构建关闭遥测。
- 不含漫画样张、个人配对、账号、签名密钥、安装包和历史开发记录。自行编译的调试签名通常与已有安装不同。请先备份数据，勿直接卸载原应用。

## 代码导航

| 位置 | 主要内容 |
| --- | --- |
| [app](app/src/main/java/eu/kanade/tachiyomi/data/translation) | 连接、翻译调度、作品记忆及缓存 |
| [overlay-core](overlay-core) | Kotlin 排版器、气泡轮廓和测试 |
| [windows](windows) | Node.js 服务、Windows 托盘和模拟测试 |
| [third-party](third-party/yakuyomi-engine) | Yakuyomi 引擎与 JNI 源码 |
| [tools](tools) | 本地可选资源的校验和导入 |

欢迎提交问题和改进。请说明设备、系统版本、重现步骤及预期表现，截图请先脱敏。
