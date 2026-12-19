package ink.chyk.edelweiss.media

import java.util.Base64
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sqrt
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface

/** 预处理后的图片字节及最终尺寸，统一编码为白底 PNG 交给视觉模型。 */
class PreparedImage(
    val pngBytes: ByteArray,
    val width: Int,
    val height: Int,
) {
    fun toDataUrl(): String =
        "data:image/png;base64,${Base64.getEncoder().encodeToString(pngBytes)}"
}

/**
 * 基于 Skia（Skiko）的图片预处理。
 *
 * 按像素预算等比缩小（不放大），铺白底消除透明通道对识图的干扰，再编码为 PNG。
 * 原图字节完整保存在 [MediaCache] 中；缩放只在送往视觉模型前按需执行。
 */
object ImagePreprocessor {
    const val DEFAULT_IMAGE_PIXEL_BUDGET = 1024 * 768
    const val DEFAULT_FRAME_PIXEL_BUDGET = 512 * 512

    fun prepareForVision(
        rawBytes: ByteArray,
        pixelBudget: Int? = DEFAULT_IMAGE_PIXEL_BUDGET,
    ): PreparedImage {
        require(pixelBudget == null || pixelBudget > 0) { "pixelBudget must be positive" }
        return Image.makeFromEncoded(rawBytes).use { image ->
            val srcWidth = image.width
            val srcHeight = image.height
            require(srcWidth > 0 && srcHeight > 0) {
                "Invalid image dimensions: ${srcWidth}x$srcHeight"
            }

            val (targetWidth, targetHeight) = scaledDimensions(srcWidth, srcHeight, pixelBudget)
            Surface.makeRasterN32Premul(targetWidth, targetHeight).use { surface ->
                surface.canvas.clear(0xFFFFFFFF.toInt())
                surface.canvas.drawImageRect(
                    image = image,
                    src = Rect.makeWH(srcWidth.toFloat(), srcHeight.toFloat()),
                    dst = Rect.makeWH(targetWidth.toFloat(), targetHeight.toFloat()),
                    samplingMode = SamplingMode.MITCHELL,
                    paint = null,
                    strict = true,
                )
                surface.toPreparedImage()
            }
        }
    }

    internal fun stitchFrames(frames: List<PreparedImage>): PreparedImage {
        if (frames.size == 1) return frames.single()

        val cellWidth = frames.maxOf { it.width }
        val cellHeight = frames.maxOf { it.height }
        val gap = 4
        fun rows(columns: Int) = (frames.size - 1) / columns + 1
        val columns = (frames.size downTo 1).minBy { cols ->
            cols.toLong() * (cellWidth + gap) + rows(cols).toLong() * (cellHeight + gap)
        }
        val width = Math.multiplyExact(columns, cellWidth + gap) - gap
        val height = Math.multiplyExact(rows(columns), cellHeight + gap) - gap
        return Surface.makeRasterN32Premul(width, height).use { surface ->
            surface.canvas.clear(0xFFE0E0E0.toInt())
            frames.forEachIndexed { index, frame ->
                val x = index % columns * (cellWidth + gap) + (cellWidth - frame.width) / 2
                val y = index / columns * (cellHeight + gap) + (cellHeight - frame.height) / 2
                Image.makeFromEncoded(frame.pngBytes).use { image ->
                    surface.canvas.drawImage(image, x.toFloat(), y.toFloat())
                }
            }
            surface.toPreparedImage()
        }
    }

    private fun Surface.toPreparedImage(): PreparedImage {
        val encoded = makeImageSnapshot().use { snapshot ->
            snapshot.encodeToData(EncodedImageFormat.PNG) ?: error("Failed to encode image as PNG")
        }
        return PreparedImage(encoded.use { it.bytes }, width, height)
    }

    internal fun scaledDimensions(
        width: Int,
        height: Int,
        pixelBudget: Int?,
    ): Pair<Int, Int> {
        if (pixelBudget == null) return width to height
        val pixels = width.toLong() * height.toLong()
        if (pixels <= pixelBudget.toLong()) return width to height
        val scale = sqrt(pixelBudget.toDouble() / pixels.toDouble())
        val targetWidth = max(1, floor(width * scale).toInt())
        val targetHeight = max(1, floor(height * scale).toInt())
        return targetWidth to targetHeight
    }
}
