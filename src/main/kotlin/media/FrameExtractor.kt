package ink.chyk.edelweiss.media

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.math.floor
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
    val durationSec: Double? = null,
    val frameTimestampsSec: List<Double>? = null,
)

/**
 * 动图、视频贴纸与 `.tgs`（Lottie）的等距抽帧器。
 *
 * - `.tgs`（gzip 压缩的 Lottie JSON）：使用 Skiko 内置 Skottie 离屏 CPU 渲染；
 * - MP4 / WebM / GIF 等：调用系统 `ffprobe` 与 `ffmpeg` 抽帧，再由 [ImagePreprocessor] 统一缩放与铺白底。
 */
class FrameExtractor(
    private val ffmpegBin: String = "ffmpeg",
    private val ffprobeBin: String = "ffprobe",
    private val maxFileBytes: Int = DEFAULT_MAX_FILE_BYTES,
    private val processTimeoutSec: Long = 60,
) {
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

        val extracted = if (isGzip(bytes)) {
            withContext(Dispatchers.Default) {
                extractTgsFrames(bytes, maxFrames, framePixelBudget)
            }
        } else {
            withContext(Dispatchers.IO) {
                extractVideoFrames(bytes, mimeType, maxFrames, framePixelBudget)
            }
        }

        val deduped = deduplicate(extracted)
        check(deduped.frames.isNotEmpty()) { "No frames extracted from animation" }
        return deduped
    }

    private fun extractTgsFrames(
        bytes: ByteArray,
        maxFrames: Int,
        pixelBudget: Int?,
    ): ExtractedFrames {
        val json = GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }.decodeToString()
        return Animation.makeFromString(json).use { animation ->
            val rawFrameCount = floor((animation.outPoint - animation.inPoint).toDouble()).toInt()
            val totalFrames = max(1, rawFrameCount)
            val indices = pickFrameIndices(totalFrames, maxFrames)

            val srcWidth = max(1, animation.width.roundToInt())
            val srcHeight = max(1, animation.height.roundToInt())
            val (targetWidth, targetHeight) = ImagePreprocessor.scaledDimensions(srcWidth, srcHeight, pixelBudget)
            val dstRect = Rect.makeWH(targetWidth.toFloat(), targetHeight.toFloat())

            val frames = ArrayList<PreparedImage>(indices.size)
            Surface.makeRasterN32Premul(targetWidth, targetHeight).use { surface ->
                for (index in indices) {
                    animation.seekFrame(index.toFloat())
                    surface.canvas.clear(0xFFFFFFFF.toInt())
                    animation.render(surface.canvas, dstRect)
                    val encoded = surface.makeImageSnapshot().use { snapshot ->
                        snapshot.encodeToData(EncodedImageFormat.PNG)
                            ?: error("Failed to encode TGS frame $index as PNG")
                    }
                    val pngBytes = encoded.use { it.bytes }
                    frames += PreparedImage(pngBytes = pngBytes, width = targetWidth, height = targetHeight)
                }
            }

            val fps = animation.fPS.takeIf { it > 0f }?.toDouble()
            val duration = animation.duration.takeIf { it > 0f }?.toDouble()
            val timestamps = fps?.let { rate -> indices.map { it / rate } }
            ExtractedFrames(
                frames = frames,
                durationSec = duration,
                frameTimestampsSec = timestamps,
            )
        }
    }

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

            val totalFrames = probeFrameCount(inputPath)
            val indices = pickFrameIndices(totalFrames, maxFrames)
            val selectExpr = indices.joinToString("+") { "eq(n\\,$it)" }
            val outputPattern = tempDir.resolve("frame_%d.png").toString()

            runProcess(
                listOf(
                    ffmpegBin,
                    "-v", "error",
                    "-i", inputPath.toString(),
                    "-vf", "select='$selectExpr'",
                    "-fps_mode", "vfr",
                    outputPattern,
                ),
            )

            val frames = ArrayList<PreparedImage>(indices.size)
            val extractedIndices = ArrayList<Int>(indices.size)
            for (i in 1..indices.size) {
                val framePath = tempDir.resolve("frame_$i.png")
                if (!Files.isRegularFile(framePath)) continue
                val rawFrame = Files.readAllBytes(framePath)
                frames += ImagePreprocessor.prepareForVision(rawFrame, pixelBudget)
                extractedIndices += indices[i - 1]
            }

            val isGif = mimeType.equals("image/gif", ignoreCase = true)
            val fps = if (isGif) null else probeFps(inputPath)
            val duration = probeDuration(inputPath)
            val timestamps = fps?.let { rate -> extractedIndices.map { it / rate } }
            return ExtractedFrames(
                frames = frames,
                durationSec = duration,
                frameTimestampsSec = timestamps,
            )
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun probeFrameCount(inputPath: Path): Int {
        val fromHeader = runCatching {
            runProcess(
                listOf(
                    ffprobeBin,
                    "-v", "error",
                    "-select_streams", "v:0",
                    "-show_entries", "stream=nb_frames",
                    "-of", "default=noprint_wrappers=1:nokey=1",
                    inputPath.toString(),
                ),
            ).trim().toIntOrNull()
        }.getOrNull()
        if (fromHeader != null && fromHeader > 0) return fromHeader

        val decoded = runCatching {
            runProcess(
                listOf(
                    ffprobeBin,
                    "-v", "error",
                    "-count_frames",
                    "-select_streams", "v:0",
                    "-show_entries", "stream=nb_read_frames",
                    "-of", "default=noprint_wrappers=1:nokey=1",
                    inputPath.toString(),
                ),
            ).trim().toIntOrNull()
        }.getOrNull()
        return decoded?.takeIf { it > 0 } ?: 1
    }

    private fun probeFps(inputPath: Path): Double? = runCatching {
        val raw = runProcess(
            listOf(
                ffprobeBin,
                "-v", "error",
                "-select_streams", "v:0",
                "-show_entries", "stream=r_frame_rate",
                "-of", "default=noprint_wrappers=1:nokey=1",
                inputPath.toString(),
            ),
        ).trim()
        val parts = raw.split('/')
        if (parts.size == 2) {
            val num = parts[0].toDoubleOrNull()
            val den = parts[1].toDoubleOrNull()
            if (num != null && den != null && num > 0.0 && den > 0.0) num / den else null
        } else {
            raw.toDoubleOrNull()?.takeIf { it > 0.0 }
        }
    }.getOrNull()

    private fun probeDuration(inputPath: Path): Double? = runCatching {
        runProcess(
            listOf(
                ffprobeBin,
                "-v", "error",
                "-show_entries", "format=duration",
                "-of", "default=noprint_wrappers=1:nokey=1",
                inputPath.toString(),
            ),
        ).trim().toDoubleOrNull()?.takeIf { it > 0.0 }
    }.getOrNull()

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

    private fun deduplicate(extracted: ExtractedFrames): ExtractedFrames {
        val seen = HashSet<String>(extracted.frames.size)
        val uniqueFrames = ArrayList<PreparedImage>(extracted.frames.size)
        val timestamps = extracted.frameTimestampsSec
        val uniqueTimestamps = if (timestamps != null && timestamps.size == extracted.frames.size) {
            ArrayList<Double>(extracted.frames.size)
        } else {
            null
        }

        for ((index, frame) in extracted.frames.withIndex()) {
            val hash = sha256(frame.pngBytes)
            if (seen.add(hash)) {
                uniqueFrames += frame
                if (uniqueTimestamps != null && timestamps != null) {
                    uniqueTimestamps += timestamps[index]
                }
            }
        }
        return ExtractedFrames(
            frames = uniqueFrames,
            durationSec = extracted.durationSec,
            frameTimestampsSec = uniqueTimestamps,
        )
    }

    private fun isGzip(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()

    private fun extensionForMime(mimeType: String?): String = when (mimeType?.lowercase()) {
        "image/gif" -> ".gif"
        "video/webm" -> ".webm"
        "video/mp4" -> ".mp4"
        else -> ""
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    companion object {
        const val DEFAULT_MAX_FRAMES = 5
        const val DEFAULT_MAX_FILE_BYTES = 20 * 1024 * 1024

        /** 在总帧数内等距挑出最多 [maxFrames] 帧（包含首尾帧）。 */
        internal fun pickFrameIndices(totalFrames: Int, maxFrames: Int): List<Int> {
            if (totalFrames <= 0) return listOf(0)
            if (totalFrames <= maxFrames) return (0 until totalFrames).toList()
            if (maxFrames == 1) return listOf(0)
            return List(maxFrames) { i ->
                (i.toDouble() * (totalFrames - 1) / (maxFrames - 1)).roundToInt()
            }
        }
    }
}
