# 源码构建与验证

## Android

使用 64 位 JDK 21，配置 JAVA_HOME 和 ANDROID_HOME。安装 Android SDK Platform 37.2、Build Tools 37.0.0 和 Platform Tools。最低 API 26。使用项目内 Gradle Wrapper，推荐较短的本地目录。

```powershell
.\gradlew.bat :app:assembleDebug :overlay-core:test --no-configuration-cache --no-daemon --max-workers=2 "-Pandroid.overridePathCheck=true" "-Dorg.gradle.isolated-projects=false" "-Dorg.gradle.unsafe.isolated-projects=false" "-Dorg.gradle.jvmargs=-Xmx3000m -XX:+UseParallelGC -Dfile.encoding=UTF-8" "-Pkotlin.compiler.execution.strategy=in-process"
```

如本机已有全部依赖缓存，可加 `--offline`。调试包名为 `local.manyu.reader.visionlab.v8`，版本码为 54。请使用默认本地构建配置。启用遥测需要自行提供对应项目配置。

## Windows

在项目根目录运行以下命令。编译器位于 Windows 的 Microsoft.NET Framework64 v4.0.30319 目录。电脑助手使用 Node.js 内置模块，无需 npm install。

```powershell
.\windows\build.cmd
node windows/session-test.mjs
node windows/resume-test.mjs
```

第一条命令生成 windows/Manyu.exe。保留同一目录的脚本。两个测试使用模拟登录数据及翻译结果，不调用真实翻译服务。GitHub Actions 的 Windows 检查在拉取请求和手动触发时运行，不需要仓库密钥。

## 可选本地资源

若你已有合法取得的 V8.2 资源目录，请按 [清单](../tools/resources.json) 保持其相对路径。Python 3.10 以上可先检查所有文件，再选择导入。工具只读取本地文件，不下载，不覆盖哈希不一致的文件。

```powershell
python tools/resources.py D:\ManyuAssets
python tools/resources.py D:\ManyuAssets --apply
```

清单包含字体、韩文 OCR 字典和权重、NCNN 开发文件及 ARM64 JNI 库。不同版本的资源应自行验证。若自行编译 JNI，先准备匹配的 NCNN，再按 [上游记录](../third-party/yakuyomi-engine/UPSTREAM.md) 构建。导入的文件默认由 Git 忽略。

## 连接排查

- 首次配对时，两端使用同一可信局域网或可互通的 Tailscale 网络。仅输入 IPv4 地址，端口由程序填写。
- 助手提示被占用时，先在系统托盘退出旧实例。登录与自测使用不同入口。
- 更换网卡或地址后在手机更新地址。重置配对后原手机需要重新验证。
- 配对检测成功不代表云端推理可用。可先用有权处理的单页检查；可选的预翻译会增加请求量。
