# 验证改动，定位故障

## 运行离线检查

安装 JDK 25 后，在仓库根目录运行：

```powershell
.\gradlew.bat regressionTest --no-daemon
```

`test` 和 `check` 也会运行这些检查。首次运行需要下载构建依赖；检查本身不联网、不连接 SPW、不写真实配置。使用 Kotlin 标准库断言，无额外测试框架；标准 `test` 任务只委托 `regressionTest`，自身的 JUnit 发现阶段显示 `SKIPPED`。构建输出留在忽略的 `build/`。

从 `test/RegressionChecks.kt` 找到入口。检查覆盖三种自动替换策略的加载时机、配置回读、后台重试边界、强制重试、逐曲清理与并发回调去重。在线歌词可用性、匹配质量和宿主歌词交接需单独验收。

| 改动 | 先看哪些检查 |
| --- | --- |
| 自动选词、手动选择、缓存 | `LyricsRankingChecks`、`ManualLyricsChecks`、`LyricsCacheChecks` |
| 平台搜索与歌词格式 | `ExtendedProvidersChecks`、`QqMusicChecks`、`LrcCodecChecks` |
| 音频分析与打轴 | `AnalysisProcessChecks`、`GenerationInputChecks`、`JointAlignmentChecks` |
| 批量处理和桌面接口 | `BatchMetadataChecks`、`LocalApiChecks` |

## 检查安装包

```powershell
$package = "build/libs/spw-lyrics-5.1.1.spmod"
tar -xOf $package classes/META-INF/MANIFEST.MF
tar -xOf $package classes/preference_config.json
tar -tf $package | Select-String 'lib/|spw-hook-helper'
```

如果版本变化，请替换文件名。核对 `Plugin-Version`、`library-read,class-transform`、来源开关和本地接口默认值。应能找到 Helper 模块。Compose、Skiko 与 Salt UI 由宿主提供，避免打包第二份。

## 在播放器里验证

构建后直接检查 `.spmod` 中的 `classes/META-INF/MANIFEST.MF` 和 `classes/preference_config.json`，确认版本、权限和配置正确，并比对包内声明及依赖清单。确定性回归检查由 `test` 触发的 `regressionTest` 执行。

真实 SPW 验收至少覆盖：

- 首次扫描、命中缓存、缓存接入失败回退、撤权和反复启停；检查顶部入口、播放器菜单、导航及草稿确认。
- 快速切歌、慢网络、本地歌词及三种替换策略；检查自动、手动、预缓存和批量结果不串曲。
- 标签、封面、四种歌词写入格式与有损确认；检查占用、外部修改、失败回退和保存后刷新。
- 分词、打轴、频谱拖动及分析中切页或停用。核对时间精度、撤销及子进程退出。
- TTML 声部、背景、翻译、音译、注音、单曲偏移、外部播放歌词撤回和底栏重连；核对目标系统及多插件环境。

## 分析耗时

在 SPW 日志搜索 `性能统计`，按 `session` 区分启用轮次。启动、停用、入口就绪、后台 Runtime 清理完成及运行期间每 60 秒输出累计汇总，不逐次记录回调，也不包含曲名或路径。

| 指标 | 用途 |
| --- | --- |
| `START` / `STOP` 与初始化阶段 | 定位同步启停成本 |
| `HOST_READY`、`host ready: cache` / `host ready: scan` | 比较入口就绪总耗时及缓存、扫描路径 |
| `HOST_CACHE_READ` / `HOST_PREPARE` / `HOST_CACHE_INSTALL` / `HOST_SCAN` | 区分缓存读取、反射准备、注册与完整扫描成本 |
| `HOST_CACHE_FALLBACK` | 缓存接入失败回退次数 |
| 回调指标、`SEARCH_QUEUE`、`pendingPeak`、`cancelled` | 检查回调耗时、排队等待、未完成歌曲任务峰值和取消 |
| `DECODE` | 解码耗时，不含频谱计算 |

耗时以微秒显示，并汇总调用次数、平均 / 最大耗时和 EDT 调用次数。比较相同操作与环境下的冷启动、缓存命中、慢网络和多插件表现，区分插件计时、真实注入与界面响应；离线 benchmark、构建和包检查不能替代宿主验收。
