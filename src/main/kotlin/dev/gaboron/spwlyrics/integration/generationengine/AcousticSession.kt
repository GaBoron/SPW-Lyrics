package dev.gaboron.spwlyrics.integration.generationengine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtHardwareDevice
import ai.onnxruntime.OrtProvider
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import java.nio.file.Path
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/** An invocation owns its native session. Only the ONNX environment is process-wide. */
internal class AcousticSession(private val path: Path, private val job: GenerationJob) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment().apply { setTelemetry(false) }
    private var fallback = "未找到 DirectML 显卡"
    private val devices = if (!job.preferGpu) emptyList() else try {
        if (System.getProperty("os.name").startsWith("Windows") &&
            OrtProvider.DIRECT_ML !in OrtEnvironment.getAvailableProviders()
        ) {
            // A hot plugin update cannot unload a CPU-only runtime already bound by Windows.
            fallback = "ONNX ${environment.version} 未加载 DirectML，请完全退出并重启 SPW"
        }
        environment.epDevices.filter {
            it.epName == "DmlExecutionProvider" && it.device.type == OrtHardwareDevice.OrtHardwareDeviceType.GPU
        }.sortedBy { it.device.metadata["DxgiHighPerformanceIndex"]?.toIntOrNull() ?: Int.MAX_VALUE }
    } catch (error: OrtException) {
        fallback = "GPU 枚举失败 · ${error.code}"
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
            val session = environment.createSession(path.toAbsolutePath().toString(), options)
            job.reportDevice(device)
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
            runWithFallback(tensor).use {
                job.checkActive()
                read(it)
            }
        }
    }

    private fun runWithFallback(tensor: OnnxTensor): OrtSession.Result {
        while (true) {
            try {
                return run(tensor)
            } catch (error: OrtException) {
                job.checkActive()
                if (provider == null) throw error
                fallback = "GPU 推理失败 · ${error.code}"
                deviceIndex++
                val previous = model
                model = openNext()
                previous.close()
            }
        }
    }

    private fun run(input: OnnxTensor): OrtSession.Result {
        val options = OrtSession.RunOptions()
        // cancel() dispatches on another thread. Never touch a released JNI handle.
        var active = true
        try {
            return job.withCancellation({
                synchronized(options) { if (active) options.setTerminate(true) }
            }) {
                val session = model.session
                session.run(mapOf(session.inputNames.single() to input), options)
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

/** MMS-FA takes one 16 kHz waveform and returns a log probability for every frame and symbol. */
internal class MmsSession(models: Path, job: GenerationJob) : AutoCloseable {
    private val session = AcousticSession(models.resolve(GenerationModel.ALIGNMENT.nameOnDisk), job)

    fun predict(pcm: FloatArray): Array<FloatArray> {
        if (pcm.size < 400) return emptyArray() // receptive field of the convolutional frontend
        val normalized = normalizeWaveform(pcm)
        return session.predict(FloatBuffer.wrap(normalized), longArrayOf(1, pcm.size.toLong())) { output ->
            val shape = output.info.shape
            check(shape.size == 3 && shape[0] == 1L && shape[2] == 31L) { "逐字对齐模型输出与词表不匹配。" }
            val data = output.floatBuffer
            Array(shape[1].toInt()) {
                val frame = FloatArray(shape[2].toInt())
                data.get(frame)
                logSoftmax(frame)
                frame
            }
        }
    }

    override fun close() = session.close()
}

internal fun normalizeWaveform(pcm: FloatArray): FloatArray {
    val mean = pcm.average().toFloat()
    val variance = pcm.sumOf { ((it - mean) * (it - mean)).toDouble() } / pcm.size
    val deviation = sqrt(variance + 1e-7).toFloat()
    return FloatArray(pcm.size) { (pcm[it] - mean) / deviation }
}

internal fun logSoftmax(frame: FloatArray) {
    val peak = frame.max()
    val logSum = ln(frame.sumOf { exp((it - peak).toDouble()) })
    check(logSum.isFinite()) { "逐字对齐模型返回了无效数值。" }
    for (i in frame.indices) frame[i] = (frame[i] - peak - logSum).toFloat()
}
