# 漫屿 Manyu

面向日漫 / 韩漫 / 英漫生肉阅读的 Android AI 视觉翻译漫画阅读器。提供 **手机直连视觉 API（推荐 · 精翻）**、**免费离线模式（无需 API Key）** 与 **Windows 电脑 GPT 助手** 三条翻译路径；内置端侧漫画文字与气泡检测模型，采用 **编号打标（Set-of-Mark）+ 视觉模型直译 + 原图轮廓自适应嵌字** 链路，并支持跨话自动译名记忆、后台剧情汇总与整章一键切原文。

[使用说明](docs/USAGE.md) · [构建指南](docs/BUILD.md) · [电脑助手说明](windows/使用说明.txt) · [数据与隐私](SECURITY.md) · [上游与许可](NOTICE.md)

公开版不预装在线漫画源，也不会自动安装或信任扩展。你可以直接阅读本地漫画，或通过扩展管理自行添加可信来源。

## 效果对比（原图 vs 直连千问编号打标）

![原图与直连千问编号打标效果对比](https://github.com/user-attachments/assets/715f459c-06e4-4607-aa98-f94fc52aa9e4)

## 核心特性

1. **手机直连视觉 API（默认模式 · 汉化组级精翻）**
   - 支持标准 OpenAI 兼容视觉接口（阿里云百炼 `qwen3-vl-plus`、智谱 `glm-4.6v`、OpenAI `gpt-4o` 等），API Key 通过 Android Keystore 本机加密保存并与服务站点 Origin 强绑定（更换服务地址不会误传旧密钥）。
   - **本地找框 + 编号打标（Set-of-Mark）**：内置约 11 MB 的漫画专用 ONNX 检测模型（复用包内已有 ONNX Runtime，支持超长韩漫条漫自动重叠切块、单页最高 180 框并带超限截断保护），在手机端先精准框出气泡与无气泡文字并绘制避让编号，再交给视觉模型按编号直译、剔除纯拟声词（也保留「模型自猜坐标」回退模式）。
   - **防重复扣费保护**：读超时、传输中断与 `HTTP 504` 自动暂停并提示，不盲目重发已提交的付费请求。
2. **免费离线模式（无需 API Key · 零门槛开箱即用）**
   - 复用内置 11 MB 漫画气泡检测模型 + ML Kit 本地三语 OCR（日/韩/英）+ 端侧神经离线翻译（首次按需下载约 30 MB 离线语言包，之后可彻底断网翻译）。
   - 支持自动识别日/韩/英三语、超长条漫自动切块、自动连翻与作品固定译名套用；缓存与直连视觉完全隔离，可随时一键切换升级为直连视觉精翻。
3. **原生级覆盖层排版与深浅底自适应**
   - 在原图上绘制可随时关闭的中文覆盖层，阅读器底栏支持**整章一键切换「显示原文 / 恢复译文」**。
   - `BubbleFillSampler` 抗灰网点自适应识别白底/深底气泡，`Typesetter` 支持小气泡原地平滑缩字、封闭白气泡边缘擦除与开放白底边界保护，告别遮挡黑条与吃分镜黑线。
4. **跨话作品记忆与后台集中汇总（直连 API / 电脑助手通用）**
   - 在漫画详情「本作译名与设定」中可维护固定译名、作品背景与人物备注；即使未开启自动收录，直连翻译也会自动带入固定译名与背景。
   - 开启「作品自动记忆」与「后台集中记忆」后，逐页自动提取人物/地点/组织译名与人物线索（逐字印证防幻觉），并每 10 页 / 章末自动发起纯文本批量总结，持续维护人物档案与剧情摘要。
5. **阅读体验、缓存管理与搜索优化**
   - 支持按作品开启自动翻译与多页并发预译（1–6 并发），当前阅读页享有专属优先通道，不被后台预译阻塞。
   - 翻译弹窗内置本地译文缓存统计，支持按本作或全局一键清理译文缓存，同时完整保留固定译名与人物记忆。
   - 统一搜索支持简繁/片假名归一与动态翻页预算，漫画分类支持按图源边到边流式刷新，减少慢源阻塞。
6. **可选：Windows 电脑 GPT 助手**
   - 如希望复用 ChatGPT 套餐额度而非独立 API 余额，可在阅读器弹窗切换为「电脑 GPT 助手」，通过局域网或 Tailscale 加密配对使用。

## 快速开始

### 1. 直接使用（零配置免费离线 / 手机直连视觉 API）
1. 在 [Releases](https://github.com/bai696/Manyu/releases) 下载安装最新 `Manyu-v8.4-arm64.apk`（或自行编译）。
2. 打开任意本地或扩展漫画，长按阅读页（或点底栏「AI 翻译」）打开翻译弹窗：
   - **不想配 API、直接体验**：切换到 **「免费离线（无需 API · 机翻）」**，首次自动下载约 30 MB 离线语言包后即可断网免费看。
   - **追求汉化组级精翻（推荐）**：保持 **「直连视觉 API（推荐 · 精翻）」**，填入 Base URL（如 `https://dashscope.aliyuncs.com/compatible-mode/v1`）、API Key 与视觉模型名（如 `qwen3-vl-plus`），点「测试连接」即可开始阅读翻译。
3. 如需跨话统一译名，在漫画详情页进入 **「本作译名与设定」** 填写固定译名或开启自动记忆。

### 2. 从源码构建
需要 JDK 21 与 Android SDK 37.2（仅需构建 Windows 助手时才需要 Node.js 26 与 .NET Framework C# 编译器）。在项目根目录运行 PowerShell：

```powershell
.\gradlew.bat :overlay-core:test :app:testDebugUnitTest :app:assembleDebug --no-configuration-cache --max-workers=2 "-Dorg.gradle.isolated-projects=false"
```

生成的安装包位于 `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`。如需同时构建可选的 Windows 助手，请再运行 `.\windows\build.cmd`。

> 隐私与额度提示：未命中本机缓存的页面图像（及已开启的本作品译名/文本记忆）会发送至你自行配置的视觉 API 服务商，并消耗对应接口额度。请先阅读[隐私说明](SECURITY.md)。此项目由社区独立开发，与上游项目及各模型服务商没有官方隶属关系。

## 公开源码与本地版本的差异

- 仓库内置编号打标所需的轻量化漫画检测模型（`app/src/main/assets/direct-vision/detector-v4-s_int8.onnx`），无需额外下载；旧版离线 OCR 所需的 NCNN 预编译库、韩文识别模型与 Noto Sans SC 字体默认不随源码附带，显示字体可正常回退至系统字体。
- 已移除阅读进度同步服务客户端配置与 Google 服务配置，默认构建关闭遥测。
- 不含漫画样张、个人 API 密钥、配对记录与签名密钥。自行编译的调试签名与已有安装不同，请勿直接覆盖卸载原应用。

## 代码导航

| 位置 | 主要内容 |
| --- | --- |
| [app/.../translation](app/src/main/java/eu/kanade/tachiyomi/data/translation) | 视觉 API 直连、编号打标检测与渲染、作品自动记忆、后台集中记忆、并发调度与缓存 |
| [overlay-core](overlay-core) | 纯 Kotlin 排版引擎、气泡轮廓与测试 |
| [app/.../globalsearch](app/src/main/java/eu/kanade/tachiyomi/ui/browse/source/globalsearch) | 统一搜索、排序、章节探活与分类流式浏览 |
| [windows](windows) | 可选 Windows 电脑 GPT 助手（Node.js 服务与托盘） |
| [third-party](third-party/yakuyomi-engine) | Yakuyomi 引擎与 ONNX Runtime 依赖封装 |

## 致谢与第三方组件

- Android 阅读器主体源自 [Mihon](https://github.com/mihonapp/mihon)（`v0.21.3`，Apache-2.0 License）。
- 翻译引擎与相关组件源自 [joyeli/yakuyomi-engine](https://github.com/joyeli/yakuyomi-engine)（组合 Android 应用遵循 GPL-3.0 License）。
- 编号打标（Set-of-Mark）模式的端侧漫画文字与气泡检测模型来自 [ogkalu/comic-text-and-bubble-detector](https://huggingface.co/ogkalu/comic-text-and-bubble-detector)（`detector-v4-s_int8.onnx`，Apache-2.0 License）。
- 端侧推理运行时基于 [ONNX Runtime](https://github.com/microsoft/onnxruntime)（MIT License），免费离线模式的端侧 OCR 与离线神经翻译基于 Google ML Kit。
- 完整上游提交与许可声明详见 [NOTICE.md](NOTICE.md)。

欢迎提交 Issue 和 PR。反馈问题请说明设备型号、系统版本、使用模型、重现步骤与脱敏截图。
