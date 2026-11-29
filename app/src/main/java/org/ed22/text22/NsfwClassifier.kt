package org.ed22.text22

import android.content.Context
import android.graphics.Bitmap
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import org.ed22.text22.core.ImageFilter
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter

/**
 * On-device NSFW classifier (TensorFlow Lite). Expects GantMan's MobileNetV2
 * model converted to assets/nsfw_mobilenet_v2_224.tflite: input [1,H,W,3]
 * RGB scaled to 0..1, output [1,5] softmax (drawings, hentai, neutral, porn, sexy).
 * Images never leave the device.
 */
class NsfwClassifier private constructor(private val interpreter: Interpreter) {
    private val inTensor = interpreter.getInputTensor(0)
    private val outTensor = interpreter.getOutputTensor(0)
    private val size = inTensor.shape()[1]
    private val floatIn = inTensor.dataType() == DataType.FLOAT32
    private val input: ByteBuffer = ByteBuffer.allocateDirect(size * size * 3 * if (floatIn) 4 else 1).order(ByteOrder.nativeOrder())
    private val pixels = IntArray(size * size)

    @Synchronized
    fun classify(bmp: Bitmap): FloatArray {
        val scaled = Bitmap.createScaledBitmap(bmp, size, size, true)
        scaled.getPixels(pixels, 0, size, 0, 0, size, size)
        if (scaled !== bmp) scaled.recycle()
        input.rewind()
        for (p in pixels) {
            val r = (p shr 16) and 0xff; val g = (p shr 8) and 0xff; val b = p and 0xff
            if (floatIn) { input.putFloat(r / 255f); input.putFloat(g / 255f); input.putFloat(b / 255f) }
            else { input.put(r.toByte()); input.put(g.toByte()); input.put(b.toByte()) }
        }
        input.rewind()
        return if (outTensor.dataType() == DataType.FLOAT32) {
            val out = Array(1) { FloatArray(ImageFilter.CLASSES.size) }
            interpreter.run(input, out)
            out[0]
        } else {
            val out = Array(1) { ByteArray(ImageFilter.CLASSES.size) }
            interpreter.run(input, out)
            val q = outTensor.quantizationParams()
            FloatArray(out[0].size) { ((out[0][it].toInt() and 0xff) - q.zeroPoint) * q.scale }
        }
    }

    companion object {
        const val ASSET = "nsfw_mobilenet_v2_224.tflite"
        const val MODEL_NAME = "gantman-nsfw-mobilenet_v2_140_224"

        fun load(ctx: Context): NsfwClassifier? = try {
            ctx.assets.openFd(ASSET).use { fd ->
                val buf = FileInputStream(fd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                val interp = Interpreter(buf, Interpreter.Options().setNumThreads(2))
                if (interp.getOutputTensor(0).shape().last() != ImageFilter.CLASSES.size) { interp.close(); null }
                else NsfwClassifier(interp)
            }
        } catch (e: Exception) { null }
    }
}
