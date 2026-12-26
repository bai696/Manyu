<div align="center">

# 漫屿 Manyu

**面向日漫 / 韩漫 / 英漫生肉阅读的 Android AI 视觉精翻漫画阅读器**

端侧 ONNX 气泡检测 · 编号打标（Set-of-Mark）· 多模态视觉大模型直译 · 原图轮廓自适应嵌字 · 跨话自动译名与剧情记忆

[![Latest Release](https://img.shields.io/github/v/release/bai696/Manyu?label=%E6%9C%80%E6%96%B0%E7%89%88%E6%9C%AC&color=2ea44f)](https://github.com/bai696/Manyu/releases)
[![Platform](https://img.shields.io/badge/Android-arm64--v8a-3DDC84?logo=android&logoColor=white)](https://github.com/bai696/Manyu/releases)
[![Models](https://img.shields.io/badge/Vision_API-Qwen--VL_%7C_GLM--4.6V_%7C_GPT--4o-6366f1)](#1-%E7%9B%B4%E6%8E%A5%E4%BD%BF%E7%94%A8%E6%89%8B%E6%9C%BA%E7%9B%B4%E8%BF%9E%E8%A7%86%E8%A7%89-api)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

[**⬇️ 下载最新安装包**](https://github.com/bai696/Manyu/releases) · [📖 使用说明](docs/USAGE.md) · [🛠️ 构建指南](docs/BUILD.md) · [💻 电脑助手说明](windows/使用说明.txt) · [🔒 数据与隐私](SECURITY.md) · [📜 上游与许可](NOTICE.md)

</div>

---

> **合规声明**：公开版不预装任何在线漫画源，也不会自动安装或信任第三方扩展。你可以直接导入阅读本地漫画（文件夹 / CBZ / ZIP），或通过扩展管理自行添加可信来源。

<details>
<summary>🌐 <b>English Overview</b> (Click to expand)</summary>

**Manyu (漫屿)** is an Android AI manga/webtoon translation reader built on top of Mihon, designed for reading raw Japanese, Korean, and English comics with scanlation-grade typesetting directly on your phone.

- **On-Device Set-of-Mark (SoM) + Vision LLM**: Runs a bundled 11 MB comic bubble/text ONNX detector locally on-device (with overlapping strip slicing for ultra-tall Korean webtoons), stamps non-overlapping region IDs, and sends the marked image to any OpenAI-compatible Vision API (`qwen3-vl-plus`, `glm-4.6v`, `gpt-4o`, etc.) for context-aware translation while filtering pure sound effects (SFX).
- **Adaptive Non-Destructive Overlay Typesetting**: `BubbleFillSampler` distinguishes paper-white boxes on gray screentone from dark/inverted bubbles; `Typesetter` erases enclosed bubble interiors cleanly without eating panel borders and supports chapter-wide one-tap toggle between original and translated layers.
- **Cross-Chapter Glossary & Plot Memory**: Automatically extracts verified character/place/organization names per page (with real-time diagnostics) and summarizes plot & character profiles every 10 pages via lightweight text-only requests.
- **Billing & Key Safety**: Android Keystore encryption strictly bound to endpoint origin (`scheme://host:port`), atomic cache gating (`VisionCacheGate`), and zero blind retries on post-send timeouts or `HTTP 502/503/504`.
- **Optional Windows Companion**: Pair over LAN/Tailscale to reuse desktop ChatGPT subscription sessions.

</details>

## ✨ 实拍效果对比（生肉原图 vs 手机直连视觉编号打标）

![原图与直连千问编号打标效果对比](https://github.com/user-attachments/assets/715f459c-06e4-4607-aa98-f94fc52aa9e4)

## 💡 为什么做漫屿？

传统「OCR + 纯文本机翻」看不懂画面谁在说话、容易把拟声词和网点乱译一通，还常涂出一块突兀的大黑条/大白块；而单纯让视觉大模型「自猜坐标」又经常偏框、漏框。漫屿把两者长处结合到了手机端：

| 痛点维度 | 传统 OCR + 文本机翻 | 纯视觉模型自猜坐标 | 漫屿（端侧找框打标 + 视觉精翻） |
| --- | --- | --- | --- |
| **找框精准度** | 竖排/斜排易碎框，常把背景花纹当字 | 多气泡页或超长条漫极易漂移、漏框 | **内置 11MB 漫画专用 ONNX 检测模型**，支持条漫重叠切片与接缝合并 |
| **台词与语境理解** | 脱离画面，人称/语气生硬，拟声词乱翻 | 看得懂画面，但框和字容易错位 | **看图按编号直译**，结合人物表情与分镜还原语气，自动剔除纯拟声词 |
| **嵌字排版观感** | 粗暴矩形遮盖，常吃掉分镜线或灰网点 | 缺乏气泡像素轮廓，只能叠粗糙色块 | **抗网点取色 + 深浅底反白自适应 + 小气泡平滑缩字**，底栏一键整章切原文 |
| **跨话人名统一** | 每一话人名译法随机漂移 | 单页独立请求，前后章节人名不一致 | **固定词表 + 逐页自动译名印证收录 + 每 10 页纯文本剧情汇总** |
| **额度与密钥安全** | — | 超时盲目重试易扣双份钱；改中转站易泄密 | **API Key 与站点 Origin 强绑定**；已发请求超时 / `50x` 自动暂停绝不盲发 |

## 🔄 工作原理链路

```mermaid
flowchart LR
    A["📖 漫画页 / 超长条漫<br/>自动重叠切片"] --> B["🎯 端侧 11MB ONNX<br/>气泡与文字精准检测"]
    B --> C["🏷️ Set-of-Mark<br/>智能避让编号打标"]
    C --> D["🧠 视觉大模型 API<br/>携带本作译名与前情直译"]
    D --> E["📚 逐字校验收录新译名<br/>每10页纯文本剧情汇总"]
    D --> F["🎨 抗网点底色采样<br/>轮廓擦除与自适应嵌字"]
    F --> G["✨ 原生非破坏覆盖层<br/>整章一键切原文/译文"]
```

## 🚀 核心特性

1. **手机直连视觉 API（默认模式 · 汉化组级精翻）**
   - **广泛兼容**：支持标准 OpenAI 兼容视觉接口（阿里云百炼 `qwen3-vl-plus`、智谱 `glm-4.6v`、OpenAI `gpt-4o` 及局域网/Tailscale 自建服务）。
   - **本地找框 + 编号打标（Set-of-Mark）**：内置轻量化漫画检测模型（单页最高合并 180 框并带超限/切片残缺 `partial` 保护，绝不把残缺结果写入持久化缓存），先在本地精准框出气泡与旁白并绘制避让编号，再交由视觉模型按号直译（同时保留「模型自猜坐标」兼容回退模式）。
   - **密钥隔离与防重复扣费**：API Key 通过 Android Keystore 本机加密保存并与 `scheme://host:port` Origin 强绑定（更换服务商地址不会误传旧密钥）；读超时、流中断与 `HTTP 502 / 503 / 504` 自动暂停提示，绝不盲目重发扣双份额度。
2. **原生级覆盖层排版与深浅底自适应**
   - 在原图上绘制可随时隐藏的非破坏式中文覆盖层，阅读器底栏支持**整章一键切换「显示原文 / 恢复译文」**。
   - `BubbleFillSampler` 采用内部加权网格取色，准确区分灰网点背景上的白底旁白框与深色反白气泡；`Typesetter` 支持小气泡原地平滑缩字、封闭白气泡边缘擦净与开放白底边界保护，告别黑框遮挡与吞分镜黑线。
3. **跨话作品记忆、实时译名诊断与后台汇总**
   - 在漫画详情「本作译名与设定」中可维护 `原文=中文` 固定译名、作品背景与人物备注；即使未开启自动收录，直连翻译也会自动带入固定译名与背景。
   - 开启「作品自动记忆」与「后台集中记忆」后，逐页自动提取人物/地点/组织译名（逐字印证防幻觉，附带纯内存态实时译名诊断提示，收词/过滤原因一目了然），并每 10 页 / 章末自动发起低消耗纯文本汇总，持续维护人物档案与剧情摘要。
4. **流畅阅读预译、原子级缓存管理与中文搜索优化**
   - **当前页优先队列**：支持按作品开启自动连翻与 `1–6` 页并发预译；手机直连与 Windows 助手双端均保证当前正在看的页面插队优先，不被后台预译阻塞。
   - **安全缓存管理**：翻译弹窗实时统计本地译文缓存页数与体积，内置 `VisionCacheGate` 双纪元原子门控，一键清本作/全局译文缓存时自动拦截在途旧任务回写，并完整保留固定译名与人物记忆。
   - **图源搜索与分类提纯**：中文搜索严格限定简/繁体中文图源，引入源健康度动态降权、标签清洗与无关结果折叠；分类浏览支持边到边流式刷新，告别慢源卡顿。
5. **可选：Windows 电脑 GPT 助手**
   - 如希望复用桌面端 ChatGPT 套餐额度而非独立 API 余额，可在阅读器弹窗一键切换为「电脑 GPT 助手」，通过局域网或 Tailscale 加密配对使用。

## ⚡ 1 分钟快速上手

### 1. 直接使用（手机直连视觉 API）

1. 前往 [**Releases**](https://github.com/bai696/Manyu/releases) 下载安装最新 `Manyu-v8.5-arm64.apk`（约 93 MiB，支持主流 64 位 Android 设备）。
2. 导入本地漫画或配置扩展后进入阅读页，**长按画面**（或点底栏「AI 翻译」）打开翻译设置：

| 常见服务商 | Base URL | 推荐视觉模型 |
| --- | --- | --- |
| **阿里云百炼（千问 VL）** | `https://dashscope.aliyuncs.com/compatible-mode/v1` | `qwen3-vl-plus` |
| **智谱 BigModel（GLM）** | `https://open.bigmodel.cn/api/paas/v4` | `glm-4.6v` |
| **OpenAI** | `https://api.openai.com/v1` | `gpt-4o` |
| **局域网 / Tailscale 自建** | `http://192.168.x.x:8000/v1` | 服务端实际视觉模型名 |

3. 填入 Base URL、API Key 与模型名，定位模式保持默认 **「编号打标（推荐，本地先找框）」**，点击 **「测试连接」** 即可开看！
4. 追更长篇漫画时，建议在漫画详情页打开 **「本作译名与设定」** 填写核心角色固定译名或开启自动记忆。完整技巧见 [使用说明](docs/USAGE.md)。

### 2. 从源码构建

需要 JDK 21 与 Android SDK 37.2（仅构建可选 Windows 助手时才需 Node.js 26 与 .NET Framework C# 编译器）。在项目根目录运行 PowerShell：

```powershell
.\gradlew.bat :overlay-core:test :app:testDebugUnitTest :app:assembleDebug --no-configuration-cache --max-workers=2 "-Dorg.gradle.isolated-projects=false"
```

生成的安装包位于 `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`。如需同时构建可选的 Windows 助手，请再运行 `.\windows\build.cmd`。

> **隐私与额度提示**：未命中本机缓存的页面图像（及已开启的本作品译名/文本记忆）仅会发送至你自行配置的视觉 API 服务商，并消耗对应接口额度。请先阅读 [隐私说明](SECURITY.md)。本项目由社区独立开发，与上游项目及各模型服务商无官方隶属关系。

## 📦 公开源码与预编译差异说明

- 仓库已内置编号打标所需的轻量化漫画检测模型（`app/src/main/assets/direct-vision/detector-v4-s_int8.onnx`），开箱即用无需额外下载；历史离线 OCR 预编译库与字体包默认不随源码附带，排版显示会自动平滑回退至系统字体。
- 已移除阅读进度同步服务客户端配置与 Google 服务配置，默认构建彻底关闭遥测。
- 仓库不含任何漫画样张、个人 API 密钥、配对记录与发布签名密钥。自行编译的调试签名与 Release 安装包可能不同，覆盖前请注意备份。

## 🗂️ 代码导航

| 模块路径 | 核心职责 |
| --- | --- |
| [`app/.../translation`](app/src/main/java/eu/kanade/tachiyomi/data/translation) | 视觉 API 直连、ONNX 编号打标检测与条漫切块、自动译名与实时诊断、10 页集中剧情记忆、原子缓存门控与并发队列 |
| [`overlay-core`](overlay-core) | 纯 Kotlin JVM 排版引擎、气泡底色采样（`BubbleFillSampler`）、轮廓掩码与自适应缩字（`Typesetter`） |
| [`app/.../globalsearch`](app/src/main/java/eu/kanade/tachiyomi/ui/browse/source/globalsearch) | 中文图源限定搜索、源健康度评分排序、章节探活与分类边到边流式浏览 |
| [`windows`](windows) | 可选 Windows 电脑 GPT 助手（Node.js 优先队列服务与系统托盘） |
| [`third-party`](third-party/yakuyomi-engine) | Yakuyomi 引擎接口与 ONNX Runtime 依赖封装 |

## 🙏 致谢与开源许可

- Android 阅读器基础架构源自 [Mihon](https://github.com/mihonapp/mihon)（`v0.21.3`，Apache-2.0 License）。
- 底层气泡掩码与引擎封装源自 [joyeli/yakuyomi-engine](https://github.com/joyeli/yakuyomi-engine)（组合 Android 应用整体遵循 **GPL-3.0 License**）。
- 端侧漫画文字与气泡检测模型来自 [ogkalu/comic-text-and-bubble-detector](https://huggingface.co/ogkalu/comic-text-and-bubble-detector)（`detector-v4-s_int8.onnx`，Apache-2.0 License）。
- 端侧推理运行时基于 [ONNX Runtime](https://github.com/microsoft/onnxruntime)（MIT License）。
- 完整上游提交与许可声明详见 [NOTICE.md](NOTICE.md)。

---

如果漫屿帮你啃爽了生肉漫画，欢迎点一颗 **Star ⭐** 支持！遇到问题或有新点子欢迎提 [Issue](https://github.com/bai696/Manyu/issues) 与 PR（反馈排版/翻译问题建议附上模型名称、重现步骤与脱敏截图）。
