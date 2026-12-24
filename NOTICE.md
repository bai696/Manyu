# 来源与变更记录

此仓库基于漫屿 V8.2 公开快照演进，新增手机直连 OpenAI 兼容视觉 API、端侧漫画检测编号打标（Set-of-Mark）、直连自动/集中作品记忆与搜索体验优化，未导入私人开发记录或凭据。

- Android 阅读器源自 [Mihon v0.21.3](https://github.com/mihonapp/mihon/tree/feadad5e1e2bf638be6e2ca317d11657b09d4596)。原有 Apache-2.0 声明和[许可文本](LICENSES/Apache-2.0.txt)保留。漫屿修改了应用标识、主题、阅读器、来源整合、搜索与翻译界面。
- 翻译引擎源自 [joyeli/yakuyomi-engine](https://github.com/joyeli/yakuyomi-engine/tree/883737078aecb92ed796efac571bf066e217b1ab)。详见[来源说明](third-party/yakuyomi-engine/UPSTREAM.md)及[引擎许可](third-party/yakuyomi-engine/LICENSE)。按原项目记录，包含该引擎的组合 Android 应用使用 [GPL-3.0](LICENSE)。
- 编号打标（Set-of-Mark）内置的端侧漫画文字与气泡检测模型 `app/src/main/assets/direct-vision/detector-v4-s_int8.onnx` 来自 [ogkalu/comic-text-and-bubble-detector](https://huggingface.co/ogkalu/comic-text-and-bubble-detector)，采用 **Apache-2.0** 许可协议。
- 端侧 ONNX 模型推理使用 [Microsoft ONNX Runtime](https://github.com/microsoft/onnxruntime)（`onnxruntime-android`），采用 **MIT** 许可协议。
- 漫屿新增直连视觉 API 客户端与校验器、端侧编号打标渲染、深浅底自适应采样、整章原文/译文切换、跨话作品记忆与直连后台集中记忆、自动预翻译、轮廓排版及可选 Windows 电脑助手。公开副本移除了内置漫画源、扩展预装和自动信任流程、内置追踪服务凭据及私人数据，保留原文件中的权利声明。
- Windows 助手的独立授权范围尚未另行指定。第三方模型服务、字体、模型权重及漫画内容各有各自的使用条件。
