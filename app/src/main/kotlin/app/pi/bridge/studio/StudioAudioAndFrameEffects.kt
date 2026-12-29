package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.effect.TextureOverlay
import com.google.common.collect.ImmutableList
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import android.graphics.Canvas
import android.graphics.Paint
import java.util.concurrent.atomic.AtomicIntegerArray

/**
 * Static bitmap overlay helpers (Tier 1 hardware-accelerated static HTML fades).
 */
@OptIn(UnstableApi::class)
internal object StudioStaticOverlayEffects {

    internal fun computeStaticFadeAlpha(
        ptsMs: Long,
        durationMs: Long,
        fadeInMs: Long,
        fadeOutMs: Long,
    ): Float {
        var alpha = 1f
        if (fadeInMs > 0L && ptsMs < fadeInMs) {
            alpha = min(alpha, (ptsMs.toFloat() / fadeInMs.toFloat()).coerceIn(0f, 1f))
        }
        if (fadeOutMs > 0L && durationMs > 0L && ptsMs > durationMs - fadeOutMs) {
            alpha = min(alpha, ((durationMs - ptsMs).toFloat() / fadeOutMs.toFloat()).coerceIn(0f, 1f))
        }
        return alpha
    }

    /**
     * Native Media3 [OverlayEffect] + [BitmapOverlay] for Tier 1 static HTML overlays
     * (with optional hardware alpha fade-in/out). Uploads the pre-rendered [bitmap] once
     * to GPU with zero custom GLSL and zero live WebView during `Transformer` encoding.
     */
    fun createStaticBitmapOverlayEffect(
        bitmap: Bitmap,
        durationMs: Long,
        fadeInMs: Long = 0L,
        fadeOutMs: Long = 0L,
        timeOffsetMs: Long = 0L,
    ): OverlayEffect {
        val identitySettings = StaticOverlaySettings.Builder().build()
        val hasFade = fadeInMs > 0L || fadeOutMs > 0L
        val overlay = object : BitmapOverlay() {
            override fun getBitmap(presentationTimeUs: Long): Bitmap = bitmap

            override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
                if (!hasFade) return identitySettings
                val ptsMs = timeOffsetMs + (presentationTimeUs / 1000L).coerceAtLeast(0L)
                val alpha = computeStaticFadeAlpha(ptsMs, durationMs, fadeInMs, fadeOutMs)
                return StaticOverlaySettings.Builder()
                    .setAlphaScale(alpha)
                    .build()
            }

            override fun release() {
                super.release()
                runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
            }
        }
        return OverlayEffect(ImmutableList.of<TextureOverlay>(overlay))
    }
}

/** Zero-extra-pass GPU framebuffer tap for `verifyFrames` during Media3 Transformer export. */
@OptIn(UnstableApi::class)
class InPipelineFrameTapEffect(
    targetTimesMs: List<Long>,
    private val outputDir: File,
    private val maxWidth: Int = 480,
    private val preserveResolution: Boolean = false,
    private val compressFormat: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG,
    private val compressQuality: Int = 82,
    private val explicitOutputFile: File? = null,
) : GlEffect {

    data class CapturedFrame(
        val requestedMs: Long,
        val actualMs: Long,
        val file: File,
        val width: Int,
        val height: Int,
    )

    val sortedTargets: List<Long> = targetTimesMs.distinct().sorted()
    private val capturedFlags = AtomicIntegerArray(sortedTargets.size)
    val capturedFrames = CopyOnWriteArrayList<CapturedFrame>()

    private val encodeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        }, "PiStudioFrameTap").apply { isDaemon = true }
    }

    fun awaitPendingEncodes(timeoutMs: Long = 5_000L) {
        encodeExecutor.shutdown()
        runCatching { encodeExecutor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return object : BaseGlShaderProgram(useHdr, 1) {
            private val program = GlProgram(StudioGlShaders.VERTEX_SHADER, StudioGlShaders.PASSTHROUGH_FRAG_SHADER).apply {
                setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
            }
            private var w = 1
            private var h = 1
            private var hdrScratchTexId = 0
            private var hdrScratchFboId = 0
            private var hdrScratchW = 0
            private var hdrScratchH = 0

            override fun configure(inputWidth: Int, inputHeight: Int): Size {
                w = inputWidth.coerceAtLeast(1)
                h = inputHeight.coerceAtLeast(1)
                return Size(w, h)
            }

            private fun ensureHdrScratchFbo(width: Int, height: Int): Boolean {
                if (hdrScratchFboId != 0 && hdrScratchTexId != 0 && hdrScratchW == width && hdrScratchH == height) {
                    return true
                }
                releaseHdrScratch()
                val texIds = IntArray(1)
                val fboIds = IntArray(1)
                GLES20.glGenTextures(1, texIds, 0)
                GLES20.glGenFramebuffers(1, fboIds, 0)
                if (texIds[0] == 0 || fboIds[0] == 0) {
                    if (texIds[0] != 0) GLES20.glDeleteTextures(1, texIds, 0)
                    if (fboIds[0] != 0) GLES20.glDeleteFramebuffers(1, fboIds, 0)
                    return false
                }
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0])
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D,
                    0,
                    GLES20.GL_RGBA,
                    width,
                    height,
                    0,
                    GLES20.GL_RGBA,
                    GLES20.GL_UNSIGNED_BYTE,
                    null,
                )
                val prevFbo = IntArray(1)
                GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0])
                GLES20.glFramebufferTexture2D(
                    GLES20.GL_FRAMEBUFFER,
                    GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D,
                    texIds[0],
                    0,
                )
                val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                    GLES20.glDeleteTextures(1, texIds, 0)
                    GLES20.glDeleteFramebuffers(1, fboIds, 0)
                    return false
                }
                hdrScratchTexId = texIds[0]
                hdrScratchFboId = fboIds[0]
                hdrScratchW = width
                hdrScratchH = height
                return true
            }

            private fun releaseHdrScratch() {
                if (hdrScratchFboId != 0) {
                    runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(hdrScratchFboId), 0) }
                    hdrScratchFboId = 0
                }
                if (hdrScratchTexId != 0) {
                    runCatching { GLES20.glDeleteTextures(1, intArrayOf(hdrScratchTexId), 0) }
                    hdrScratchTexId = 0
                }
                hdrScratchW = 0
                hdrScratchH = 0
            }

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                try {
                    program.use()
                    program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                    program.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()

                    val nowMs = presentationTimeUs / 1000L
                    for (i in sortedTargets.indices) {
                        if (nowMs < sortedTargets[i]) break
                        if (capturedFlags.get(i) == 0 && capturedFlags.compareAndSet(i, 0, 1)) {
                            captureCurrentFramebufferAsync(inputTexId, i, sortedTargets[i], nowMs, w, h)
                        }
                    }
                } catch (err: Exception) {
                    throw VideoFrameProcessingException("InPipelineFrameTapEffect draw failed: ${err.message}", err)
                }
            }

            private fun captureCurrentFramebufferAsync(
                inputTexId: Int,
                targetIdx: Int,
                reqMs: Long,
                actualMs: Long,
                width: Int,
                height: Int,
            ) {
                val buf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
                var readSucceeded = false
                if (useHdr) {
                    val prevFbo = IntArray(1)
                    val prevViewport = IntArray(4)
                    GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                    GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)
                    if (ensureHdrScratchFbo(width, height)) {
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, hdrScratchFboId)
                        GLES20.glViewport(0, 0, width, height)
                        program.use()
                        program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                        program.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                        readSucceeded = GLES20.glGetError() == GLES20.GL_NO_ERROR
                    }
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                    GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
                } else {
                    GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                    readSucceeded = GLES20.glGetError() == GLES20.GL_NO_ERROR
                }
                // Always drain any local readback error so the next frame's GlUtil.checkGlError() never aborts render.
                while (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
                    readSucceeded = false
                }
                if (!readSucceeded) return
                buf.rewind()
                runCatching {
                    encodeExecutor.submit {
                        runCatching {
                            outputDir.mkdirs()
                            val rawBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            var scaled: Bitmap? = null
                            try {
                                rawBmp.copyPixelsFromBuffer(buf)
                                val targetW = if (preserveResolution) width else min(width, maxWidth).coerceAtLeast(64)
                                val targetH = if (preserveResolution) {
                                    height
                                } else {
                                    ((height.toDouble() * targetW) / width.toDouble()).roundToInt().coerceAtLeast(64)
                                }
                                val matrix = android.graphics.Matrix().apply {
                                    postScale(targetW.toFloat() / width.toFloat(), -targetH.toFloat() / height.toFloat())
                                    postTranslate(0f, targetH.toFloat())
                                }
                                val dst = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                                scaled = dst
                                Canvas(dst).drawBitmap(rawBmp, matrix, Paint(Paint.FILTER_BITMAP_FLAG))

                                val outFile = if (explicitOutputFile != null && sortedTargets.size == 1) {
                                    explicitOutputFile.also { it.parentFile?.mkdirs() }
                                } else {
                                    File(outputDir, "verify_${targetIdx}_${actualMs}ms.jpg")
                                }
                                FileOutputStream(outFile).use { fos ->
                                    dst.compress(compressFormat, compressQuality, fos)
                                }
                                capturedFrames.add(CapturedFrame(reqMs, actualMs, outFile, targetW, targetH))
                            } finally {
                                runCatching { if (!rawBmp.isRecycled) rawBmp.recycle() }
                                runCatching { scaled?.let { if (!it.isRecycled) it.recycle() } }
                            }
                        }
                    }
                }
            }

            override fun release() {
                super.release()
                releaseHdrScratch()
                runCatching { program.delete() }
                runCatching { encodeExecutor.shutdown() }
            }
        }
    }
}

/** Sample-accurate Media3 PCM audio gain, fade-in/out, and automatic ducking processor. */
@OptIn(UnstableApi::class)
class StudioAudioGainFadeProcessor(
    private val volume: Float = 1f,
    private val fadeInMs: Long = 0L,
    private val fadeOutMs: Long = 0L,
    private val durationMs: Long = 0L,
    duckWindowsMs: List<LongRange> = emptyList(),
    private val duckGainLinear: Float = 0.2f,
    private val timelineStartMs: Long = 0L,
    private val localStartOffsetMs: Long = 0L,
) : BaseAudioProcessor() {

    private val mergedDuckWindows: List<LongRange> = mergeDuckWindows(duckWindowsMs)

    private var pendingSampleRate = 48_000
    private var pendingChannels = 2
    private var pendingIsFloat = false

    private var sampleRate = 48_000
    private var channels = 2
    private var isFloat = false
    private var localFrames = 0L
    private var duckCursor = 0
    private var currentDuckGain = 1f

    fun isNoOp(): Boolean =
        abs(volume - 1f) < 0.001f &&
            fadeInMs <= 0L &&
            fadeOutMs <= 0L &&
            mergedDuckWindows.isEmpty()

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        pendingSampleRate = inputAudioFormat.sampleRate.coerceAtLeast(8_000)
        pendingChannels = inputAudioFormat.channelCount.coerceAtLeast(1)
        pendingIsFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        return inputAudioFormat
    }

    override fun onFlush(streamMetadata: StreamMetadata) {
        sampleRate = pendingSampleRate
        channels = pendingChannels
        isFloat = pendingIsFloat
        val offsetUs = streamMetadata.positionOffsetUs
        val streamOffsetFrames = if (offsetUs != C.TIME_UNSET && offsetUs > 0L) {
            (offsetUs * sampleRate) / 1_000_000L
        } else {
            0L
        }
        localFrames = (localStartOffsetMs.coerceAtLeast(0L) * sampleRate) / 1000L + streamOffsetFrames
        duckCursor = 0
        currentDuckGain = 1f
    }

    override fun onReset() {
        localFrames = 0L
        duckCursor = 0
        currentDuckGain = 1f
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val bytesPerSample = if (isFloat) 4 else 2
        val frameCount = remaining / (bytesPerSample * channels)
        if (frameCount <= 0) return

        val out = replaceOutputBuffer(frameCount * bytesPerSample * channels)
        val fadeInFrames = (fadeInMs * sampleRate) / 1000L
        val fadeOutFrames = (fadeOutMs * sampleRate) / 1000L
        val totalFrames = (durationMs * sampleRate) / 1000L
        val hasDuck = mergedDuckWindows.isNotEmpty()
        val rampFrames = (sampleRate * 0.04f).coerceAtLeast(1f)
        val maxDuckStep = abs(1f - duckGainLinear) / rampFrames

        for (f in 0 until frameCount) {
            val curLocalFrame = localFrames + f
            var gain = volume
            if (fadeInFrames > 0L && curLocalFrame < fadeInFrames) {
                gain *= (curLocalFrame.toFloat() / fadeInFrames.toFloat()).coerceIn(0f, 1f)
            }
            if (fadeOutFrames > 0L && totalFrames > 0L && curLocalFrame > (totalFrames - fadeOutFrames)) {
                gain *= ((totalFrames - curLocalFrame).toFloat() / fadeOutFrames.toFloat()).coerceIn(0f, 1f)
            }
            if (hasDuck) {
                val timelineMs = timelineStartMs + (curLocalFrame * 1000L) / sampleRate
                while (duckCursor < mergedDuckWindows.size && timelineMs > mergedDuckWindows[duckCursor].last) {
                    duckCursor++
                }
                val targetDuck = if (duckCursor < mergedDuckWindows.size && timelineMs >= mergedDuckWindows[duckCursor].first) {
                    duckGainLinear
                } else {
                    1f
                }
                if (currentDuckGain > targetDuck) {
                    currentDuckGain = (currentDuckGain - maxDuckStep).coerceAtLeast(targetDuck)
                } else if (currentDuckGain < targetDuck) {
                    currentDuckGain = (currentDuckGain + maxDuckStep).coerceAtMost(targetDuck)
                }
                gain *= currentDuckGain
            }
            for (ch in 0 until channels) {
                if (isFloat) {
                    val s = inputBuffer.float * gain
                    out.putFloat(s.coerceIn(-4f, 4f))
                } else {
                    val s = (inputBuffer.short.toFloat() * gain).roundToInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    out.putShort(s.toShort())
                }
            }
        }
        localFrames += frameCount
        out.flip()
    }

    companion object {
        private fun mergeDuckWindows(windows: List<LongRange>): List<LongRange> {
            if (windows.isEmpty()) return emptyList()
            val sorted = windows.filter { it.last >= it.first }.sortedBy { it.first }
            if (sorted.isEmpty()) return emptyList()
            val merged = ArrayList<LongRange>(sorted.size)
            var cur = sorted[0]
            for (i in 1 until sorted.size) {
                val next = sorted[i]
                if (next.first <= cur.last) {
                    cur = LongRange(cur.first, maxOf(cur.last, next.last))
                } else {
                    merged.add(cur)
                    cur = next
                }
            }
            merged.add(cur)
            return merged
        }
    }
}
