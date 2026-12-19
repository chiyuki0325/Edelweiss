package ink.chyk.edelweiss.media

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.jetbrains.skia.skottie.Animation

/** 动图/视频抽帧结果，每帧已统一缩放、铺白底并编码为 PNG。 */
data class ExtractedFrames(
    val frames: List<PreparedImage>,
    val durationSec: Double?,
    val frameTimestampsSec: List<Double>,
)

/**
 * 按播放时间从动图、视频贴纸与 `.tgs`（Lottie）中抽帧。
 *
 * - `.tgs`（gzip 压缩的 Lottie JSON）：使用 Skiko 内置 Skottie 离屏 CPU 渲染；
 * - MP4 / WebM / GIF 等：调用系统 `ffprobe` 与 `ffmpeg` 抽帧，再由 [ImagePreprocessor] 统一缩放与铺白底。
 */
object FrameExtractor {
    const val DEFAULT_MAX_FRAMES = 5
    const val DEFAULT_MAX_FILE_BYTES = 20 * 1024 * 1024

    private const val ffmpegBin = "ffmpeg"
    private const val ffprobeBin = "ffprobe"
    private const val maxFileBytes = DEFAULT_MAX_FILE_BYTES
    private const val processTimeoutSec = 60L

    suspend fun extract(
        bytes: ByteArray,
        mimeType: String? = null,
        maxFrames: Int = DEFAULT_MAX_FRAMES,
        framePixelBudget: Int? = ImagePreprocessor.DEFAULT_FRAME_PIXEL_BUDGET,
    ): ExtractedFrames {
        require(maxFrames > 0) { "maxFrames must be positive" }
        require(bytes.isNotEmpty()) { "Animation bytes must not be empty" }
        require(bytes.size <= maxFileBytes) {
            "Animation file too large: ${bytes.size} bytes (max $maxFileBytes)"
        }

        return if (isGzip(bytes)) {
            withContext(Dispatchers.Default) {
                extractTgsFrames(bytes, maxFrames, framePixelBudget)
            }
        } else {
            withContext(Dispatchers.IO) {
                extractVideoFrames(bytes, mimeType, maxFrames, framePixelBudget)
            }
        }
    }

    //region 按播放时间采样

    private fun sampleFrames(
        frameCount: Int,
        maxFrames: Int,
        durationSec: Double?,
        timeAt: (Int) -> Double,
        frameAt: (Double) -> Int,
        readFrames: (List<Int>) -> List<PreparedImage>,
    ): ExtractedFrames {
        val last = frameCount - 1
        val indices = when {
            maxFrames == 1 -> listOf(0)
            frameCount <= maxFrames -> (0..last).toList()
            else -> {
                val duration = durationSec ?: timeAt(last)
                List(maxFrames) { i ->
                    when (i) {
                        0 -> 0
                        maxFrames - 1 -> last
                        else -> frameAt(duration * i / (maxFrames - 1))
                    }
                }.distinct()
            }
        }
        val samples = indices.zip(readFrames(indices)).toMutableList()
        val first = samples.first().second.pngBytes
        if (indices.size in 2 until frameCount && samples.all { it.second.pngBytes.contentEquals(first) }) {
            // A B A B A 等间隔采样可能只看到 A。用相邻采样点之间的变化替换隔一个出现的 A。
            val between = indices.zipWithNext { a, b -> frameAt((timeAt(a) + timeAt(b)) / 2) }
                .filter { it !in indices }
            if (between.isNotEmpty()) {
                val extra = readFrames(between)
                for ((index, image) in between.zip(extra)) {
                    if (image.pngBytes.contentEquals(first)) continue
                    val right = indices.indexOfFirst { it > index }
                    val slot = if (right % 2 == 1) right else right - 1
                    samples[slot] = index to image
                }
            }
        }
        return ExtractedFrames(
            frames = samples.map { it.second },
            durationSec = durationSec,
            frameTimestampsSec = samples.map { timeAt(it.first) },
        )
    }

    //endregion

    //region TGS

    private fun extractTgsFrames(
        bytes: ByteArray,
        maxFrames: Int,
        pixelBudget: Int?,
    ): ExtractedFrames {
        val json = GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }.decodeToString()
        return Animation.makeFromString(json).use { animation ->
            val fps = animation.fPS.toDouble()
            check(fps > 0 && fps.isFinite()) { "Invalid TGS frame rate: $fps" }
            val frameCount = (animation.outPoint - animation.inPoint).toDouble()
            val totalFrames = max(1, ceil(frameCount).toInt())
            val srcWidth = max(1, animation.width.roundToInt())
            val srcHeight = max(1, animation.height.roundToInt())
            val (width, height) = ImagePreprocessor.scaledDimensions(srcWidth, srcHeight, pixelBudget)
            val dstRect = Rect.makeWH(width.toFloat(), height.toFloat())

            Surface.makeRasterN32Premul(width, height).use { surface ->
                sampleFrames(
                    frameCount = totalFrames,
                    maxFrames = maxFrames,
                    durationSec = frameCount.takeIf { it > 0 }?.div(fps),
                    timeAt = { it / fps },
                    frameAt = { (it * fps).toInt().coerceIn(0, totalFrames - 1) },
                ) { indices ->
                    indices.map { index ->
                        animation.seekFrame(index.toFloat())
                        surface.canvas.clear(0xFFFFFFFF.toInt())
                        animation.render(surface.canvas, dstRect)
                        val encoded = surface.makeImageSnapshot().use { snapshot ->
                            snapshot.encodeToData(EncodedImageFormat.PNG)
                                ?: error("Failed to encode TGS frame $index as PNG")
                        }
                        PreparedImage(encoded.use { it.bytes }, width, height)
                    }
                }
            }
        }
    }

    private fun isGzip(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()

    //endregion

    //region GIF 与视频

    private fun extractVideoFrames(
        bytes: ByteArray,
        mimeType: String?,
        maxFrames: Int,
        pixelBudget: Int?,
    ): ExtractedFrames {
        ensureVideoCommandsAvailable()
        val tempDir = Files.createTempDirectory("edelweiss-frames-")
        try {
            val ext = extensionForMime(mimeType)
            val inputPath = tempDir.resolve("input$ext")
            Files.write(inputPath, bytes)

            val (timestamps, duration) = probeTimeline(inputPath)
            return sampleFrames(
                frameCount = timestamps.size,
                maxFrames = maxFrames,
                durationSec = duration,
                timeAt = timestamps::get,
                frameAt = { time ->
                    // 两个时间戳之间仍在显示前一帧。
                    val index = timestamps.binarySearch(time)
                    if (index >= 0) index else -index - 2
                },
            ) { indices ->
                val selectExpr = indices.joinToString("+") { "eq(n\\,$it)" }
                val outputPattern = tempDir.resolve("frame_%d.png").toString()
                runProcess(
                    listOf(
                        ffmpegBin, "-v", "error",
                        "-i", inputPath.toString(),
                        "-map", "0:v:0",
                        "-vf", "select='$selectExpr'",
                        "-fps_mode", "passthrough",
                        outputPattern,
                    ),
                )
                indices.indices.map { i ->
                    val framePath = tempDir.resolve("frame_${i + 1}.png")
                    val rawFrame = Files.readAllBytes(framePath)
                    Files.delete(framePath)
                    ImagePreprocessor.prepareForVision(rawFrame, pixelBudget)
                }
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun probeTimeline(inputPath: Path): Pair<List<Double>, Double?> {
        val output = runProcess(
            listOf(
                ffprobeBin, "-v", "error",
                "-select_streams", "v:0",
                "-show_entries", "frame=best_effort_timestamp_time,duration_time,pkt_duration_time:format=duration",
                "-of", "compact",
                inputPath.toString(),
            ),
        )
        val timestamps = ArrayList<Double>()
        var start = 0.0
        var lastDuration: Double? = null
        var formatDuration: Double? = null
        for (line in output.lineSequence()) {
            if (line.startsWith("frame|")) {
                val fields = line.split('|').associate { it.substringBefore('=') to it.substringAfter('=') }
                val pts = fields["best_effort_timestamp_time"]?.toDoubleOrNull()
                    ?: error("Missing playback timestamp for frame ${timestamps.size}: $line")
                if (timestamps.isEmpty()) start = pts
                timestamps += pts - start
                lastDuration = (fields["duration_time"] ?: fields["pkt_duration_time"])
                    ?.toDoubleOrNull()?.takeIf { it > 0 }
            } else if (line.startsWith("format|duration=")) {
                formatDuration = line.substringAfter('=').toDoubleOrNull()
            }
        }
        check(timestamps.isNotEmpty()) { "No video frames found: ${output.trim()}" }
        val duration = lastDuration?.let { timestamps.last() + it }
            ?: formatDuration?.takeIf { it > timestamps.last() }
        return timestamps to duration
    }

    private fun extensionForMime(mimeType: String?): String = when (mimeType?.lowercase()) {
        "image/gif" -> ".gif"
        "video/webm" -> ".webm"
        "video/mp4" -> ".mp4"
        else -> ""
    }

    //endregion

    //region 外部命令

    @Volatile
    private var videoCommandsChecked = false

    @Synchronized
    private fun ensureVideoCommandsAvailable() {
        if (videoCommandsChecked) return
        ensureCommandAvailable(ffmpegBin)
        ensureCommandAvailable(ffprobeBin)
        videoCommandsChecked = true
    }

    private fun ensureCommandAvailable(bin: String) {
        try {
            val process = ProcessBuilder(bin, "-version")
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val finished = process.waitFor(10, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                error("Required command '$bin' timed out during startup check")
            }
            check(process.exitValue() == 0) {
                "Required command '$bin' exited with ${process.exitValue()}: ${output.trim()}"
            }
        } catch (error: IOException) {
            throw IllegalStateException("Required command '$bin' is not available on PATH", error)
        }
    }

    private fun runProcess(command: List<String>): String {
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val finished = process.waitFor(processTimeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            error("Command timed out after ${processTimeoutSec}s: ${command.first()}")
        }
        val exitCode = process.exitValue()
        if (exitCode != 0) {
            error("Command failed (exit=$exitCode): ${command.first()} -> ${output.trim()}")
        }
        return output
    }

    //endregion
}
