# 接入播放器与保存文件

## 先确认改动属于哪一层

SPW 是运行插件的程序，也称宿主。优先使用公开的 Workshop API。需要定位宿主内部方法时，由 [SPW Hook Helper](https://github.com/GaBoron/SPW-Hook-Helper) 解析、校验和测试，插件负责权限、界面与回调。宿主内部名称变化时，先查 Helper 的兼容性。

Gradle 按 `gradle.properties` 中的 `spwHookHelperVersion` 获取对应发布包。`verifyEmbeddedHooks` 检查版本，编译时把 Helper 类嵌入插件。用户无需单独安装它。

::: details 如何联调相邻的 Helper 源码？
在本机 Gradle 用户目录的 `gradle.properties` 中设置 `spwHookHelperLocalDir`，也可以用环境变量 `SPW_HOOK_HELPER_LOCAL_DIR`。临时联调可执行以下命令。

```powershell
.\gradlew.bat test plugin --no-daemon "-PspwHookHelperLocalDir=../SPW Hook Helper"
```

目录应包含 `settings.gradle.kts`。`CI=true` 或 `-Prelease=true` 时自动禁用覆盖。也可传 `-PspwHookHelperDisableLocalOverride=true` 对照发布包验证。
:::

## 宿主、Hook 与工作区

插件声明 `library-read` 和 `class-transform` 权限。曲库通过公开 `WorkshopApi.library` 接口读取，曲库 ID 仅用于本次启用的元数据补齐和歌曲身份校验，不写入持久缓存键。歌词回调使用已有曲库信息，缺失时长由后台任务查询。

`PluginRuntimeSession` 持有一次启用的配置、任务、曲库信息和工作区，旧回调不访问下一次启用的对象。`LyricsWorkspaceSession` 持有各页 Controller，首次进入时初始化，切换标签保留状态；后台结果回到 EDT 前检查代次和关闭状态。

### Hook 目标缓存与回退

`HostUiIntegration` 在后台读取 Helper 提供的 `HookPointCache`，命中后创建新的反射桥接；缓存未命中时通过 `HostBytecodeIndex` 和 `HostUiDiscovery` 定位主界面，`HostPlayerMenuDiscovery` 单独定位播放器菜单。Hook 注册、注销及界面状态交付在 EDT 执行，重新检查启停和权限。

完整发现并成功注册后，将目标成员描述写入 `cache/宿主Hook.properties`。缓存按格式、宿主来源路径、实现类、文件大小和修改时间校验，可跨播放器重启复用；不保存索引、ClassLoader、宿主实例或 Hook 句柄。开发目录无法通过目录时间可靠判断类文件变化，因此不复用该缓存。

缓存反射准备失败时使缓存失效并扫描；缓存注册失败时先完成回滚，再使缓存失效并扫描。每次启用最多回退重扫一次。播放器菜单接入失败时仍可通过顶部入口打开管理页，部分结果不缓存。

`HostUiBridge` 负责反射与宿主状态边界，`HostUiHooks` 接入页面、顶部入口与离开确认，`HostPlayerMenu` 向宿主的 `PopupMenuScope` 追加工具。管理页沿用宿主的 Salt UI 主题，弹出菜单使用 `PopupActionMenu`。插件使用宿主提供的 Salt UI 运行库，保证菜单和主题共享同一套类型及状态。

### 歌词刷新与 TTML 互通

宿主播放回调会主动识别当前网络与虚拟媒体，恢复轮询补偿漏掉的换曲通知。独立音源通过[外部播放 API](external-playback-api.md)发布状态，单文件 Java helper、来源歌词和控制契约集中在该文档。

`ReflectiveLyricsRefreshBridge` 通过宿主歌词加载器按歌曲身份请求刷新。宿主升级时需重点验证，失败恢复见[常见问题](faq.md#文字正确-但时间不准)。

宿主通过歌词加载回调取得选定的 TTML，单曲延迟仅调整播放副本。没有原始 XML 的结构化歌词继续使用 SPL。AMLL into SPW 等插件通过[当前歌词 API](current-lyrics-api.md)读取同一份选择，TTML 原文与单曲偏移分别提供。

`LyricsOutputRouter` 在同一线程同步外部播放提供方的歌词和底栏署名。同步时检查歌曲身份和选择版本，底栏重新注册后补发当前署名。输出同步不触发宿主重载。

独立的跨进程只读接口见[本地歌词 API](local-lyrics-api.md)。由于 SPW 随附的 jlink 运行时未包含 `jdk.httpserver`，`localapi` 采用轻量的 Jetty 12 Core（仅 `jetty-server`、`jetty-http`、`jetty-io`、`jetty-util` 与 `slf4j-nop`）。

## 文件写入与分析资源

`FileAudioMetadataStore` 按路径协调写入，只修改选中的标签、歌词和图片。事务在系统临时目录暂存、校验，再提交并读回；`AudioTagFileCommit` 处理占用和失败回退。回退失败时保留恢复副本并报告路径；其余事务文件交给系统回收站，不可回收时保留并提示位置。

歌词编辑使用 TTML 保留未修改的扩展信息，写入由 `MetadataLyricsExport` 按所选格式生成；有损格式在确认前列出损失，缺失时间轴时不生成虚构时间。批量写入复用同一文件事务，来源空值不覆盖已有内容。

`SpwTimingPlayback` 适配宿主时钟和播放操作。`SpwTimingAudioDecoder` 按需从资源中提取当前平台的 FFmpeg，在子进程解码指定的时间窗。解码器按内容指纹缓存，分析启动前校验缓存。取消、超时和停用通过 `AnalysisProcess` 终止本次子进程，覆盖进程启动期间的取消。

Gradle 直接打包仓库中的 Windows、Linux x64 解码器。更新二进制时使用[固定源码、构建配方与许可证](./notices.md#内置音频解码器)，并用插件实际的 PCM 输出参数检查各平台和常用音频格式。
