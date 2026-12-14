package com.spw.lyrics.timing

import dev.gaboron.spwlyrics.integration.BundledFfmpeg
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/**
 * 本地对齐引擎自动部署与生命周期管理器（零终端、零手动命令）。
 * 1. 从插件包内置资源提取 worker 源码与 uv.lock 至 ~/.spw-lyrics-timing/worker/（升级时保留 .venv/）；
 * 2. 首次自动通过 uv（或系统 Python venv）同步依赖；
 * 3. 使用 pythonw.exe 无控制台窗口后台拉起回环服务；
 * 4. 插件停止时清理本实例启动的子进程。
 */
internal class AlignmentWorkerManager(
    private val workerClient: AlignmentWorkerClient,
    private val dataDir: Path = TimingLog.dataDir(),
    private val resourceLoader: (String) -> InputStream? = { resPath ->
        AlignmentWorkerManager::class.java.classLoader?.getResourceAsStream(resPath)
    },
    private val pluginVersion: String = BuildInfo.VERSION
) {
    private val lifecycleLock = Any()

    @Volatile
    private var ownedProcess: Process? = null

    val workerDir: Path get() = dataDir.resolve("worker")

    fun ensureRunning(onStatus: (String) -> Unit = {}): Result<WorkerHealth> = synchronized(lifecycleLock) {
        runCatching {
            val existing = workerClient.checkHealth()
            if (existing.online) {
                return@runCatching existing
            }

            onStatus("正在准备本地对齐引擎...")
            extractBundledWorkerIfNeeded()

            val pythonExe = ensureVenvPython(onStatus)

            val prev = ownedProcess
            if (prev != null && prev.isAlive) {
                prev.destroy()
                prev.waitFor(1, TimeUnit.SECONDS)
            }

            onStatus("正在启动本地对齐引擎...")
            val logsDir = dataDir.resolve("logs")
            Files.createDirectories(logsDir)
            val workerLog = logsDir.resolve("worker.log")

            val pb = ProcessBuilder(
                pythonExe.toAbsolutePath().toString(),
                "-m",
                "spw_lyrics_worker.server",
                "--port",
                "0"
            ).apply {
                directory(workerDir.toFile())
                redirectErrorStream(true)
                redirectOutput(ProcessBuilder.Redirect.to(workerLog.toFile()))
                configureDecoder(environment())
                environment()["PYTHONUTF8"] = "1"
                environment()["HF_HUB_DISABLE_PROGRESS_BARS"] = "1"
                environment()["SPW_LT_DATA_DIR"] = dataDir.toAbsolutePath().toString()
            }

            val proc = pb.start()
            ownedProcess = proc

            val deadline = System.currentTimeMillis() + STARTUP_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                if (Thread.currentThread().isInterrupted) {
                    stopOwnedProcessLocked()
                    error("启动对齐引擎已取消")
                }
                val health = workerClient.checkHealth()
                if (health.online) {
                    TimingLog.info("本地对齐引擎已自动就绪（${health.device}）")
                    return@runCatching health
                }
                if (!proc.isAlive) {
                    val tail = readLogTail(workerLog)
                    error("本地对齐引擎启动失败（退出码 ${proc.exitValue()}）${if (tail.isNotBlank()) "：$tail" else ""}")
                }
                Thread.sleep(250L)
            }

            stopOwnedProcessLocked()
            val tail = readLogTail(workerLog)
            error("本地对齐引擎启动超时${if (tail.isNotBlank()) "：$tail" else ""}")
        }
    }

    fun stopOwnedProcess() = synchronized(lifecycleLock) {
        stopOwnedProcessLocked()
    }

    fun stopAnyRunningWorker() = synchronized(lifecycleLock) {
        runCatching { workerClient.requestShutdown() }
        stopOwnedProcessLocked()
        val deadline = System.currentTimeMillis() + 2_500L
        while (System.currentTimeMillis() < deadline) {
            if (!workerClient.checkHealth().online) break
            runCatching { Thread.sleep(100L) }
        }
    }

    private fun stopOwnedProcessLocked() {
        val proc = ownedProcess ?: return
        ownedProcess = null
        runCatching {
            if (proc.isAlive) {
                proc.destroy()
                if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                }
            }
        }
    }

    internal fun extractBundledWorkerIfNeeded(): Int {
        val manifestStream = resourceLoader("worker/manifest.txt")
            ?: error("插件未内置对齐引擎资源（缺少 worker/manifest.txt）")
        val lines = manifestStream.bufferedReader(StandardCharsets.UTF_8).use {
            it.readLines().map { l -> l.trim() }.filter { l -> l.isNotEmpty() }
        }
        val manifestVersion = lines.firstOrNull { it.startsWith("version=") }?.removePrefix("version=") ?: pluginVersion
        val fileEntries = lines.filterNot { it.startsWith("version=") }
        require(fileEntries.isNotEmpty()) { "内置对齐引擎清单为空" }

        Files.createDirectories(workerDir)
        val versionStamp = workerDir.resolve(".extracted_version")
        val alreadyExtracted = Files.isRegularFile(versionStamp) &&
            runCatching { Files.readString(versionStamp, StandardCharsets.UTF_8).trim() }.getOrNull() == manifestVersion &&
            fileEntries.all { Files.isRegularFile(workerDir.resolve(it)) }
        if (alreadyExtracted) {
            return fileEntries.size
        }

        for (relPath in fileEntries) {
            val safeRel = relPath.replace('\\', '/').trimStart('/')
            require(!safeRel.contains("..")) { "非法资源路径：$safeRel" }
            val input = resourceLoader("worker/$safeRel")
                ?: error("缺少内置对齐引擎文件：worker/$safeRel")
            val dest = workerDir.resolve(safeRel).normalize()
            require(dest.startsWith(workerDir.normalize())) { "非法目标路径：$dest" }
            Files.createDirectories(dest.parent)
            input.use { stream ->
                Files.copy(stream, dest, StandardCopyOption.REPLACE_EXISTING)
            }
        }
        Files.writeString(versionStamp, manifestVersion, StandardCharsets.UTF_8)
        return fileEntries.size
    }

    internal fun configureDecoder(env: MutableMap<String, String>) {
        // Keep an explicit full FFmpeg override. The bundled build supports only s16le.
        env.remove("SPW_LT_BUNDLED_FFMPEG")
        val explicit = env.remove("FFMPEG_PATH")?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { runCatching { Path.of(it).toAbsolutePath() }.getOrNull() }
        if (explicit != null && Files.isRegularFile(explicit) && Files.isExecutable(explicit)) {
            env["FFMPEG_PATH"] = explicit.toString()
            return
        }
        val os = System.getProperty("os.name").lowercase()
        if (System.getProperty("os.arch").lowercase() in setOf("amd64", "x86_64") &&
            (os.startsWith("windows") || os == "linux")
        ) {
            env["SPW_LT_BUNDLED_FFMPEG"] = BundledFfmpeg(dataDir.resolve("ffmpeg")).executable().toString()
        } else {
            val system = findInPath(if (isWindows()) "ffmpeg.exe" else "ffmpeg")
            check(system != null && Files.isExecutable(system)) { "当前平台需安装 FFmpeg 或设置 FFMPEG_PATH" }
            env["FFMPEG_PATH"] = system.toAbsolutePath().toString()
        }
    }

    private fun ensureVenvPython(onStatus: (String) -> Unit): Path {
        val workerVersion = Files.readString(workerDir.resolve(".extracted_version"), StandardCharsets.UTF_8).trim()
        val existingPython = findVenvPython(workerDir)
        val syncStamp = workerDir.resolve(".synced_version")
        if (existingPython != null) {
            val syncedOk = Files.isRegularFile(syncStamp) &&
                runCatching { Files.readString(syncStamp, StandardCharsets.UTF_8).trim() }.getOrNull() == workerVersion
            if (syncedOk) {
                return existingPython
            }
        }

        val logsDir = dataDir.resolve("logs")
        Files.createDirectories(logsDir)
        val setupLog = logsDir.resolve("worker-setup.log")

        val uvExe = findUvExecutable()
        if (uvExe != null) {
            onStatus("首次初始化本地引擎环境（约 1 分钟，仅需一次）...")
            TimingLog.info("使用 uv 自动初始化本地对齐引擎环境")
            var code = runLoggedCommand(
                listOf(uvExe.toString(), "sync", "--project", workerDir.toString(), "--frozen", "--no-dev"),
                workerDir,
                setupLog
            )
            if (code != 0) {
                code = runLoggedCommand(
                    listOf(uvExe.toString(), "sync", "--project", workerDir.toString(), "--no-dev"),
                    workerDir,
                    setupLog
                )
            }
            if (code != 0) {
                val tail = readLogTail(setupLog)
                error("uv 环境初始化失败（退出码 $code）${if (tail.isNotBlank()) "：$tail" else ""}")
            }
        } else {
            val sysPython = findSystemPython()
                ?: error("未检测到 uv 或 Python 3.11~3.13，请先安装 uv（https://docs.astral.sh/uv/）后重试")
            onStatus("首次初始化 Python 对齐环境（仅需一次）...")
            TimingLog.info("未找到 uv，回退使用系统 Python 初始化 venv")
            val venvDir = workerDir.resolve(".venv")
            if (findVenvPython(workerDir) == null) {
                val venvCode = runLoggedCommand(
                    listOf(sysPython.toString(), "-m", "venv", venvDir.toString()),
                    workerDir,
                    setupLog
                )
                if (venvCode != 0) {
                    error("创建 Python 虚拟环境失败（退出码 $venvCode）")
                }
            }
            val venvCliPython = findVenvCliPython(workerDir)
                ?: error("虚拟环境缺少 python 可执行文件")
            val pipCode = runLoggedCommand(
                listOf(venvCliPython.toString(), "-m", "pip", "install", "--no-warn-script-location", "-e", workerDir.toString()),
                workerDir,
                setupLog
            )
            if (pipCode != 0) {
                val tail = readLogTail(setupLog)
                error("pip 安装对齐引擎依赖失败（退出码 $pipCode）${if (tail.isNotBlank()) "：$tail" else ""}")
            }
        }

        val readyPython = findVenvPython(workerDir) ?: error("环境初始化完成，但未找到虚拟环境 Python")
        Files.writeString(syncStamp, workerVersion, StandardCharsets.UTF_8)
        return readyPython
    }

    private fun runLoggedCommand(cmd: List<String>, workDir: Path, logFile: Path): Int {
        val pb = ProcessBuilder(cmd)
            .directory(workDir.toFile())
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()))
        pb.environment()["PYTHONUTF8"] = "1"
        val proc = pb.start()
        if (!proc.waitFor(SETUP_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
            proc.destroyForcibly()
            error("初始化对齐环境超时（超过 $SETUP_TIMEOUT_MINUTES 分钟）")
        }
        return proc.exitValue()
    }

    internal fun findVenvPython(dir: Path): Path? {
        val candidates = if (isWindows()) {
            listOf(
                dir.resolve(".venv/Scripts/pythonw.exe"),
                dir.resolve(".venv/Scripts/python.exe")
            )
        } else {
            listOf(dir.resolve(".venv/bin/python"))
        }
        return candidates.firstOrNull { Files.isRegularFile(it) }
    }

    private fun findVenvCliPython(dir: Path): Path? {
        val candidates = if (isWindows()) {
            listOf(dir.resolve(".venv/Scripts/python.exe"))
        } else {
            listOf(dir.resolve(".venv/bin/python"))
        }
        return candidates.firstOrNull { Files.isRegularFile(it) }
    }

    private fun findUvExecutable(): Path? {
        val exeName = if (isWindows()) "uv.exe" else "uv"
        findInPath(exeName)?.let { return it }

        val home = System.getProperty("user.home").orEmpty()
        val localAppData = System.getenv("LOCALAPPDATA").orEmpty()
        val extras = buildList {
            if (home.isNotBlank()) {
                add(Path.of(home, ".local", "bin", exeName))
                add(Path.of(home, ".cargo", "bin", exeName))
            }
            if (localAppData.isNotBlank()) {
                add(Path.of(localAppData, "uv", exeName))
                add(Path.of(localAppData, "Programs", "uv", exeName))
            }
        }
        return extras.firstOrNull { Files.isRegularFile(it) }
    }

    private fun findSystemPython(): Path? {
        val exeName = if (isWindows()) "python.exe" else "python3"
        val candidates = mutableListOf<Path>()
        findInPath(exeName)?.let { candidates.add(it) }
        if (isWindows()) {
            val localAppData = System.getenv("LOCALAPPDATA").orEmpty()
            if (localAppData.isNotBlank()) {
                for (ver in listOf("Python312", "Python313", "Python311")) {
                    candidates.add(Path.of(localAppData, "Programs", "Python", ver, "python.exe"))
                }
            }
        }
        return candidates.distinct().firstOrNull { cand ->
            Files.isRegularFile(cand) && isCompatiblePython(cand)
        }
    }

    private fun isCompatiblePython(pythonExe: Path): Boolean = runCatching {
        val proc = ProcessBuilder(
            pythonExe.toString(),
            "-c",
            "import sys; print(f'{sys.version_info[0]}.{sys.version_info[1]}')"
        ).redirectErrorStream(true).start()
        if (!proc.waitFor(5, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            return false
        }
        val out = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText().trim()
        val parts = out.split('.')
        val major = parts.getOrNull(0)?.toIntOrNull() ?: return false
        val minor = parts.getOrNull(1)?.toIntOrNull() ?: return false
        major == 3 && minor in 11..13
    }.getOrDefault(false)

    private fun findInPath(exeName: String): Path? {
        val pathEnv = System.getenv("PATH").orEmpty()
        for (dir in pathEnv.split(File.pathSeparatorChar)) {
            if (dir.isBlank()) continue
            val cand = runCatching { Path.of(dir.trim(), exeName) }.getOrNull() ?: continue
            if (Files.isRegularFile(cand)) return cand
        }
        if (isWindows()) {
            val whereOut = runCatching {
                val p = ProcessBuilder("where.exe", exeName).redirectErrorStream(true).start()
                if (p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0) {
                    p.inputStream.bufferedReader(StandardCharsets.UTF_8).readLines().firstOrNull()?.trim()
                } else null
            }.getOrNull()
            if (!whereOut.isNullOrBlank()) {
                val p = runCatching { Path.of(whereOut) }.getOrNull()
                if (p != null && Files.isRegularFile(p)) return p
            }
        }
        return null
    }

    private fun readLogTail(logPath: Path): String = runCatching {
        if (!Files.isRegularFile(logPath)) return ""
        Files.readAllLines(logPath, StandardCharsets.UTF_8)
            .filter { it.isNotBlank() }
            .takeLast(2)
            .joinToString(" | ")
            .take(180)
    }.getOrDefault("")

    private fun isWindows(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("win")

    companion object {
        private const val STARTUP_TIMEOUT_MS = 25_000L
        private const val SETUP_TIMEOUT_MINUTES = 5L
    }
}
