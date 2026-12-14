package dev.gaboron.spwlyrics.integration.generationengine

import dev.gaboron.spwlyrics.integration.BundledFfmpeg
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

/** Keep immutable worker sources separate from the dependency environment and large model files. */
internal class GenerationRuntime(private val root: Path, private val ffmpeg: BundledFfmpeg) {
    private val windows = File.separatorChar == '\\'
    private val requirements by lazy { asset("requirements.txt") }
    private val environment by lazy {
        val digest = MessageDigest.getInstance("SHA-256").digest(requirements)
        root.resolve("runtime-${HexFormat.of().formatHex(digest).take(16)}")
    }
    private val python get() = environment.resolve(if (windows) "Scripts/python.exe" else "bin/python")
    private val ready get() = environment.resolve(".ready")
    private val models = root.resolve("models")

    fun isReady(vocalSeparation: Boolean): Boolean =
        Files.isRegularFile(ready) && Files.isExecutable(python) &&
            requiredModels(vocalSeparation).all { it.installedAt(models) }

    fun prepare(vocalSeparation: Boolean, job: GenerationJob, progress: (String) -> Unit) {
        ffmpeg.executable()
        Files.createDirectories(root)
        if (!Files.isRegularFile(ready) || !Files.isExecutable(python)) {
            Files.deleteIfExists(ready)
            progress("正在准备本地推理环境…")
            val lock = root.resolve("requirements.txt")
            publish(lock, requirements)
            val uv = executable("uv")
            val install = if (uv != null) {
                runInstaller(
                    listOf(uv, "--no-config", "venv", "--no-project", "--allow-existing",
                        "--python", ">=3.11,<3.14", environment.toString()), job,
                )
                listOf(uv, "--no-config", "pip", "install", "--python", python.toString())
            } else {
                val system = compatiblePython(job)
                runInstaller(listOf(system, "-I", "-m", "venv", environment.toString()), job)
                listOf(python.toString(), "-I", "-m", "pip", "--isolated", "install", "--disable-pip-version-check")
            }
            progress("正在下载并安装推理依赖…")
            runInstaller(install + listOf("--only-binary", ":all:", "--require-hashes", "-r", lock.toString()), job)
            runInstaller(listOf(python.toString(), "-I", "-c", "import numpy, scipy.signal, onnxruntime, pykakasi, pypinyin"), job)
            job.checkActive()
            Files.writeString(ready, "ok")
        }
        requiredModels(vocalSeparation).forEach { it.install(models, job, progress) }
    }

    fun worker(vocalSeparation: Boolean, job: GenerationJob): ProcessBuilder {
        check(isReady(vocalSeparation)) { "请先准备本地引擎。" }
        for (model in requiredModels(vocalSeparation)) {
            check(model.verify(models, job)) { "${model.label}校验失败，请重新准备本地引擎。" }
        }
        val source = Files.createTempDirectory(root, "session-")
        try {
            val module = Files.createDirectory(source.resolve("spw_lyrics_worker"))
            for (name in WORKER_FILES) {
                Files.write(module.resolve("$name.py"), asset("src/spw_lyrics_worker/$name.py"))
            }
            val command = "import runpy,sys;sys.path.insert(0,sys.argv[1]);" +
                "runpy.run_module('spw_lyrics_worker',run_name='__main__')"
            return ProcessBuilder(python.toString(), "-I", "-B", "-X", "utf8", "-c", command, source.toString()).apply {
                directory(source.toFile())
                redirectError(ProcessBuilder.Redirect.DISCARD)
                environment()["SPW_LYRICS_FFMPEG"] = ffmpeg.executable().toString()
                environment()["SPW_LYRICS_MODELS"] = models.toString()
            }
        } catch (error: Throwable) {
            source.toFile().deleteRecursively()
            throw error
        }
    }

    private fun requiredModels(vocalSeparation: Boolean) =
        GenerationModel.entries.filter { it != GenerationModel.VOCALS || vocalSeparation }

    private fun asset(relative: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/native/alignment/$relative")) {
            "本地推理组件缺失，请重新安装插件。"
        }.use { it.readAllBytes() }

    private fun publish(destination: Path, bytes: ByteArray) {
        val pending = Files.createTempFile(root, "deps-", ".pending")
        try {
            Files.write(pending, bytes)
            Files.move(pending, destination, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(pending)
        }
    }

    private fun runInstaller(command: List<String>, job: GenerationJob) {
        val builder = ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true)
        job.runProcess(builder) { child ->
            child.outputStream.close()
            val detail = child.inputStream.bufferedReader().useLines { lines -> lines.lastOrNull()?.takeLast(240) }
            check(child.waitFor(30, TimeUnit.SECONDS) && child.exitValue() == 0) {
                "初始化失败，请检查网络及 Python 环境。${detail.orEmpty()}"
            }
        }
    }

    private fun compatiblePython(job: GenerationJob): String {
        val names = if (windows) listOf("python") else listOf("python3", "python3.13", "python3.12", "python3.11")
        val candidates = names.mapNotNull(::executable).toMutableList()
        if (windows) System.getenv("LOCALAPPDATA")?.let { appData ->
            for (version in listOf("313", "312", "311")) {
                val path = Path.of(appData, "Programs", "Python", "Python$version", "python.exe")
                if (Files.isExecutable(path)) candidates += path.toString()
            }
        }
        for (candidate in candidates.distinct()) {
            val probe = "import sys;sys.exit(not ((3,11)<=sys.version_info[:2]<(3,14) and sys.maxsize>2**32))"
            if (runCatching { runInstaller(listOf(candidate, "-I", "-c", probe), job) }.isSuccess) return candidate
            job.checkActive()
        }
        error("请先安装 uv 或 64 位 Python 3.11–3.13，重启播放器后重试。")
    }

    private fun executable(name: String): String? {
        val paths = System.getenv("PATH").orEmpty().split(File.pathSeparatorChar).toMutableList()
        if (windows && name == "uv") {
            System.getenv("USERPROFILE")?.let { paths += Path.of(it, ".local", "bin").toString() }
            System.getenv("LOCALAPPDATA")?.let { paths += Path.of(it, "Programs", "uv").toString() }
        }
        return paths.asSequence().mapNotNull { runCatching { Path.of(it.trim('"')) }.getOrNull() }
            .filter { it.isAbsolute && !it.endsWith("WindowsApps") }
            .map { it.resolve(if (windows) "$name.exe" else name) }
            .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }?.toString()
    }

    private companion object {
        val WORKER_FILES = listOf(
            "__init__", "__main__", "audio", "ctc_aligner", "hubertfa_aligner", "models",
            "pipeline", "postprocess", "tokenizer", "vocal_separator",
        )
    }
}
