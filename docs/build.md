# 从源码构建并安装插件

如果你只想让其他程序读取歌词，直接[选择接口并运行示例](./examples.md)。修改插件本身才需要下面的构建环境。

## 获取源码

安装 Git 和完整的 JDK 25。打开终端，执行以下命令。最后两行都应显示版本 25。如果两者不同，检查 `JAVA_HOME` 和 `PATH` 指向的 JDK。

```sh
git clone https://github.com/GaBoron/SPW-Lyrics.git
cd SPW-Lyrics
java -version
javac -version
```

仓库自带 Gradle Wrapper，首次构建需要联网下载 Gradle 和依赖。以下命令都在仓库根目录执行。

## 构建与依赖

需要 **JDK 25**，依赖和插件版本以 [build.gradle.kts](https://github.com/GaBoron/SPW-Lyrics/blob/main/build.gradle.kts) 为准。当前编译目标为 SPW 1.21.0 的 Workshop API `0.1.0-dev25`。

::: code-group

```powershell [Windows]
.\gradlew.bat test plugin --no-daemon
```

```bash [Linux]
bash ./gradlew test plugin --no-daemon
```

:::

## 安装并验证

产物为 `build/libs/spw-lyrics-<version>.spmod`，版本来自 Gradle。安装包依赖、宿主提供的运行库及来源声明见[第三方声明](./notices.md)。调整依赖时保持宿主编译接口一致，避免重复打包及原生库文件锁。

1. 确认 `regressionTest` 运行通过、末尾显示 `BUILD SUCCESSFUL`。[检查安装包](./checks.md)后，打开 SPW「设置 → 创意工坊」，导入生成的 `.spmod`。
2. [启用并授权](./getting-started.md)，播放一首本地歌曲。打开「更多 → 手动搜索歌词」，确认曲名正确。
3. 切换歌曲后按 `F5`，确认旧搜索结果不会应用到新歌。若菜单缺失，先[检查权限](./faq.md)。

## 构建时打包了什么

逐字对齐在插件进程内运行。Gradle 的 `desktopOnnx` 任务仅保留 ONNX Runtime 的 JVM 接口与两个 x64 桌面平台的 JNI 桥接库；原生推理库（Windows x64 从 NuGet 获取 DirectML 1.24.4，Linux x64 从 GitHub Releases 获取 1.24.3，共享 1.24 C API）与模型均在用户确认下载或修复时按需获取并校验，加载时通过作用域化的 `onnxruntime.native.path` 指向版本化缓存目录。内置 FFmpeg 解码后，由 `integration/generationengine` 管理运行库、模型、可选人声分离与推理会话，`application/generation` 负责发音、对齐与时间修正。时间轴由候选联合求解生成，不把单个模型输出当成最终结果；详见[自动打轴算法](alignment.md)。

通常构建直接读取仓库中的英文音节词表。如需按固定版本的上游词典重新生成，执行 `./gradlew -I gradle/english-syllables.gradle.kts generateEnglishSyllables`。

未配置私有文件的源码构建不携带 LrcShare 共享凭据，其余来源可正常使用。正式包从仓库外的私有文件注入凭据，默认路径为 Gradle 用户目录下的 `spw-lyrics/lrcshare-access.properties`，可用 `-PlrcShareCredentialFile=<路径>` 指定；凭据文件、生成代码和混淆映射不可提交或发布。


## 从哪里开始修改

- 自动选错歌时，先看[录音匹配与歌词排序](./pipeline.md)。
- 平台改了返回格式时，从[词源和解析器](./provider.md)入手。
- 只有播放器升级后菜单消失，检查[宿主接口](./host.md)。
- 改动后按[回归检查](./checks.md)验证，再在真实播放器中重现原来的操作。
