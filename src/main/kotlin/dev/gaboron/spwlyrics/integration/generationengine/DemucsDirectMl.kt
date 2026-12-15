package dev.gaboron.spwlyrics.integration.generationengine

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path

/**
 * Adapter for the digest-pinned timcsy HTDemucs export. DirectML fails shape inference
 * for its 1D transposed convolutions and final allowzero reshapes. Only rewrite the
 * serialized node list in memory. The original file and all tensor data stay intact.
 */
internal fun demucsDirectMl(path: Path, job: GenerationJob): ByteBuffer = FileChannel.open(path).use { file ->
    check(file.size() == GenerationModel.VOCALS.size)
    val source = file.map(FileChannel.MapMode.READ_ONLY, 0, file.size())
    // ModelProto.graph (field 7) follows the IR version and producer strings in this export.
    check(source.varint() == 8)
    source.varint()
    for (field in listOf(18, 26)) {
        check(source.varint() == field)
        val length = source.varint()
        source.position(source.position() + length)
    }
    check(source.varint() == 58)
    val prefix = source.position()
    val graphSize = source.varint()
    val graphStart = source.position()
    val nodes = ByteArrayOutputStream()
    var convolutions = 0
    var reshapes = 0
    while (source.get(source.position()).toInt() == 10) {
        job.checkActive()
        source.get()
        val node = ByteArray(source.varint())
        source.get(node)
        val header = String(node, 0, minOf(150, node.size), Charsets.ISO_8859_1)
        when {
            "ConvTranspose" in header && "tdecoder." in header -> {
                nodes.expandConvolution(convolutions++)
            }
            "node_view_112" in header || "node_view_113" in header -> {
                // Both target shapes contain -1 but no zero, so allowzero has no effect.
                val index = header.indexOf("allowzero") + "allowzero".length
                check(index > 9 && node[index].toInt() == 24 && node[index + 1].toInt() == 1)
                node[index + 1] = 0
                nodes.field(1, node)
                reshapes++
            }
            else -> nodes.field(1, node)
        }
    }
    check(convolutions == 4 && reshapes == 2) { "HTDemucs 模型结构不匹配。" }
    val delta = nodes.size() - (source.position() - graphStart)
    val size = ByteArrayOutputStream().apply { varint(graphSize + delta) }
    val result = ByteBuffer.allocateDirect(prefix + size.size() + nodes.size() + source.remaining())
    result.put(source.slice(0, prefix)).put(size.toByteArray()).put(nodes.toByteArray()).put(source)
    result.flip()
}

// [N,C,T] -> [N,C,1,T]. The singleton axis uses unit stride and no padding.
// val_2437 is the model's int64 axes tensor [2]. Weight layout is [Cin,Cout,K].
private fun ByteArrayOutputStream.expandConvolution(index: Int) {
    val input = "add_${47 + 6 * index}"
    val weight = "tdecoder.$index.conv_tr.weight"
    val output = "convolution_${1 + 2 * index}"
    fun op(type: String, inputs: List<String>, out: String, stride: Boolean = false) {
        val node = ByteArrayOutputStream()
        for (name in inputs) node.field(1, name.toByteArray())
        node.field(2, out.toByteArray())
        node.field(4, type.toByteArray())
        if (stride) {
            val attr = ByteArrayOutputStream()
            attr.field(1, "strides".toByteArray())
            // AttributeProto.ints = [1, 4], type = INTS. Other attributes use ONNX defaults.
            attr.write(byteArrayOf(64, 1, 64, 4))
            attr.varint(20 shl 3)
            attr.varint(7)
            node.field(5, attr.toByteArray())
        }
        field(1, node.toByteArray())
    }
    for (name in listOf(input, weight)) op("Unsqueeze", listOf(name, "val_2437"), "${name}_4d")
    op("ConvTranspose", listOf("${input}_4d", "${weight}_4d", "tdecoder.$index.conv_tr.bias"), "${output}_4d", true)
    op("Squeeze", listOf("${output}_4d", "val_2437"), output)
}

private fun ByteBuffer.varint(): Int {
    var result = 0
    for (shift in 0..28 step 7) {
        val byte = get().toInt() and 255
        result = result or ((byte and 127) shl shift)
        if (byte < 128) return result
    }
    error("无效的 ONNX 长度。")
}

private fun ByteArrayOutputStream.varint(value: Int) {
    var remaining = value
    while (remaining >= 128) {
        write((remaining and 127) or 128)
        remaining = remaining ushr 7
    }
    write(remaining)
}

private fun ByteArrayOutputStream.field(number: Int, bytes: ByteArray) {
    varint((number shl 3) or 2)
    varint(bytes.size)
    write(bytes)
}
