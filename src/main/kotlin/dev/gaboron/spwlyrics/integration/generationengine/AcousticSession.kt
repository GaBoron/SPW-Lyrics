package dev.gaboron.spwlyrics.integration.generationengine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtHardwareDevice
import ai.onnxruntime.OrtProvider
import ai.onnxruntime.OrtSession
import dev.gaboron.spwlyrics.telemetry.Telemetry
import dev.gaboron.spwlyrics.telemetry.TelemetryAiBackend
import dev.gaboron.spwlyrics.telemetry.TelemetryFallback
import java.nio.FloatBuffer
import java.nio.file.Path
import kotlin.math.exp
import kotlin.math.ln

/** An invocation owns its native session. Only the ONNX environment is process-wide. */
internal class AcousticSession(private val path: Path, private val job: GenerationJob) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment().apply { setTelemetry(false) }
    private var fallback = "未找到 DirectML 显卡"
    private var fallbackCode: TelemetryFallback? = TelemetryFallback.no_dml_gpu
    private val devices = if (!job.preferGpu) {
        fallbackCode = null
        emptyList()
    } else try {
        if (System.getProperty("os.name").startsWith("Windows") &&
            OrtProvider.DIRECT_ML !in OrtEnvironment.getAvailableProviders()
        ) {
            // A hot plugin update cannot unload a CPU-only runtime already bound by Windows.
            fallback = "ONNX ${environment.version} 未加载 DirectML，请完全退出并重启 SPW"
            fallbackCode = TelemetryFallback.dml_unavailable
        }
        environment.epDevices.filter {
            it.epName == "DmlExecutionProvider" && it.device.type == OrtHardwareDevice.OrtHardwareDeviceType.GPU
        }.sortedBy { it.device.metadata["DxgiHighPerformanceIndex"]?.toIntOrNull() ?: Int.MAX_VALUE }
    } catch (error: OrtException) {
        fallback = "GPU 枚举失败 · ${error.code}"
        fallbackCode = TelemetryFallback.gpu_enum_fail
        emptyList()
    }
    private var deviceIndex = 0
    private val provider get() = devices.getOrNull(deviceIndex)
    private var model = openNext()

    private fun openNext(): Model {
        while (true) {
            try {
                return open()
            } catch (error: OrtException) {
                if (provider == null) throw error
                fallback = "GPU 初始化失败 · ${error.code}"
                fallbackCode = TelemetryFallback.gpu_init_fail
                deviceIndex++
            }
        }
    }

    // ONNX Runtime requires SessionOptions (including provider state) to outlive its session.
    private class Model(val session: OrtSession, private val options: OrtSession.SessionOptions) : AutoCloseable {
        override fun close() {
            try {
                session.close()
            } finally {
                options.close()
            }
        }
    }

    private fun open(): Model {
        job.checkActive()
        val options = OrtSession.SessionOptions()
        try {
            options.setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            val gpu = provider
            if (gpu != null) {
                options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                options.setMemoryPatternOptimization(false)
                // The Maven JNI library has no addDirectML binding. The portable EP API
                // attaches the selected DXGI device from the Windows native runtime.
                options.addExecutionProvider(listOf(gpu), emptyMap())
            }
            val device = when {
                gpu != null -> "GPU · DirectML · ${gpu.device.metadata["Description"] ?: gpu.device.vendor}"
                job.preferGpu -> "CPU（$fallback）"
                else -> "CPU"
            }
            val session = if (gpu != null && path.fileName.toString() == GenerationModel.VOCALS.nameOnDisk) {
                environment.createSession(demucsDirectMl(path, job), options)
            } else environment.createSession(path.toAbsolutePath().toString(), options)
            job.reportDevice(device)
            if (gpu != null) {
                job.noteBackend(TelemetryAiBackend.DML)
                Telemetry.aiDevice(TelemetryAiBackend.DML, gpu.device.metadata["Description"] ?: gpu.device.vendor)
            } else {
                job.noteBackend(TelemetryAiBackend.CPU)
                Telemetry.aiDevice(TelemetryAiBackend.CPU, null)
                if (job.preferGpu) fallbackCode?.let(Telemetry::fallback)
            }
            return Model(session, options)
        } catch (failure: Throwable) {
            options.close()
            throw failure
        }
    }

    fun <T> predict(samples: FloatBuffer, shape: LongArray, read: (OnnxTensor) -> T): T {
        return predictOutputs(samples, shape) { read(it[0] as OnnxTensor) }
    }

    fun <T> predictOutputs(samples: FloatBuffer, shape: LongArray, read: (OrtSession.Result) -> T): T {
        job.checkActive()
        return OnnxTensor.createTensor(environment, samples, shape).use { tensor ->
            runWithFallback(mapOf(model.session.inputNames.single() to tensor)).use {
                job.checkActive()
                read(it)
            }
        }
    }

    fun predictPair(
        waveform: FloatBuffer, waveformShape: LongArray,
        spectrum: FloatBuffer, spectrumShape: LongArray,
        read: (OrtSession.Result) -> Unit,
    ) {
        job.checkActive()
        OnnxTensor.createTensor(environment, waveform, waveformShape).use { mix ->
            OnnxTensor.createTensor(environment, spectrum, spectrumShape).use { frequencies ->
                runWithFallback(mapOf("input" to mix, "x" to frequencies)).use {
                    job.checkActive()
                    read(it)
                }
            }
        }
    }

    private fun runWithFallback(tensor: Map<String, OnnxTensor>): OrtSession.Result {
        while (true) {
            try {
                return run(tensor)
            } catch (error: OrtException) {
                job.checkActive()
                if (provider == null) throw error
                fallback = "GPU 推理失败 · ${error.code}"
                fallbackCode = TelemetryFallback.gpu_infer_fail
                deviceIndex++
                val previous = model
                model = openNext()
                previous.close()
            }
        }
    }

    private fun run(input: Map<String, OnnxTensor>): OrtSession.Result {
        val options = OrtSession.RunOptions()
        // cancel() dispatches on another thread. Never touch a released JNI handle.
        var active = true
        try {
            return job.withCancellation({
                synchronized(options) { if (active) options.setTerminate(true) }
            }) {
                val session = model.session
                session.run(input, options)
            }
        } finally {
            synchronized(options) {
                active = false
                options.close()
            }
        }
    }

    override fun close() = model.close()
}

internal fun logSoftmax(frame: FloatArray) {
    val peak = frame.max()
    val logSum = ln(frame.sumOf { exp((it - peak).toDouble()) })
    check(logSum.isFinite()) { "逐字对齐模型返回了无效数值。" }
    for (i in frame.indices) frame[i] = (frame[i] - peak - logSum).toFloat()
}
