package app.pi.bridge.studio

import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.min

/**
 * Pure-JVM kernel plan for W3C CSS `filter: blur(sigmaPx)` using a Skia/Blink-style
 * 2x downsample pyramid + bilinear-paired 2-pass separable 1D Gaussian convolution (exact
 * up to `blur(256px)` with zero ghosting and zero cost when `blurPx < 0.25f`).
 */
internal data class GaussianBlurPlan(
    val downsampleSteps: Int,
    val workWidth: Int,
    val workHeight: Int,
    val effSigma: Float,
    val w0: Float,
    val offsets0: FloatArray, // (o1, o2, o3, o4)
    val offsets1: FloatArray, // (o5, o6, 0, 0)
    val weights0: FloatArray, // (W1, W2, W3, W4)
    val weights1: FloatArray, // (W5, W6, 0, 0)
    val pairCount: Int,
)

internal fun computeSeparableGaussianPlan(sigmaPx: Float, srcW: Int, srcH: Int): GaussianBlurPlan {
    val safeSigma = if (sigmaPx.isFinite()) sigmaPx.coerceIn(0.25f, 256f) else 0.25f
    var steps = 0
    var w = srcW.coerceAtLeast(1)
    var h = srcH.coerceAtLeast(1)
    var scale = 1f
    while (safeSigma / scale > 4.0f && w >= 24 && h >= 24 && steps < 6) {
        w = (w + 1) / 2
        h = (h + 1) / 2
        scale *= 2f
        steps++
    }
    val effSigma = (safeSigma / scale).coerceIn(0.25f, 4.5f)
    val radius = min(12, ceil(effSigma * 3.0).toInt().coerceAtLeast(1))
    val raw = DoubleArray(13)
    val invTwoVar = 1.0 / (2.0 * effSigma.toDouble() * effSigma.toDouble())
    var sum = 0.0
    for (i in 0..radius) {
        val g = exp(-(i * i) * invTwoVar)
        raw[i] = g
        sum += if (i == 0) g else 2.0 * g
    }
    val invSum = if (sum > 1e-12) 1.0 / sum else 1.0
    for (i in 0..radius) raw[i] *= invSum

    val offsets0 = FloatArray(4)
    val offsets1 = FloatArray(4)
    val weights0 = FloatArray(4)
    val weights1 = FloatArray(4)
    var pairCount = 0
    for (k in 0 until 6) {
        val a = 2 * k + 1
        val b = 2 * k + 2
        val ga = if (a <= radius) raw[a] else 0.0
        val gb = if (b <= radius) raw[b] else 0.0
        val wPair = ga + gb
        if (wPair > 1e-6) {
            val off = ((a * ga + b * gb) / wPair).toFloat()
            val wf = wPair.toFloat()
            if (k < 4) {
                offsets0[k] = off
                weights0[k] = wf
            } else {
                offsets1[k - 4] = off
                weights1[k - 4] = wf
            }
            pairCount = k + 1
        }
    }
    return GaussianBlurPlan(
        downsampleSteps = steps,
        workWidth = w,
        workHeight = h,
        effSigma = effSigma,
        w0 = raw[0].toFloat(),
        offsets0 = offsets0,
        offsets1 = offsets1,
        weights0 = weights0,
        weights1 = weights1,
        pairCount = pairCount,
    )
}

/** Hardware 2x downsample pyramid + bilinear-paired 2-pass separable 1D Gaussian blur. */
@OptIn(UnstableApi::class)
internal class StudioSeparableGaussianBlur {
    private var downsampleProg: GlProgram? = null
    private var blur1dProg: GlProgram? = null
    private val pyrFbos = IntArray(6)
    private val pyrTexs = IntArray(6)
    private val pyrW = IntArray(6)
    private val pyrH = IntArray(6)
    private var hFbo = 0
    private var hTex = 0
    private var vFbo = 0
    private var vTex = 0
    private var workW = 0
    private var workH = 0
    private val prevFbo = IntArray(1)
    private val prevViewport = IntArray(4)
    private val stepBuf = FloatArray(2)
    private var cachedSigma = -1f
    private var cachedSrcW = -1
    private var cachedSrcH = -1
    private var cachedPlan: GaussianBlurPlan? = null

    private fun compileQuadProgram(fragShader: String): GlProgram =
        GlProgram(StudioGlShaders.VERTEX_SHADER, fragShader).apply {
            setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
            )
        }

    private fun ensureFboTex(existingFbo: Int, existingTex: Int, curW: Int, curH: Int, w: Int, h: Int): Triple<Int, Int, Boolean> {
        var fbo = existingFbo
        var tex = existingTex
        if (fbo != 0 && tex != 0 && curW == w && curH == h) return Triple(fbo, tex, true)
        if (tex == 0) {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            tex = ids[0]
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        if (fbo == 0) {
            val fids = IntArray(1)
            GLES20.glGenFramebuffers(1, fids, 0)
            fbo = fids[0]
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0)
        val ok = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE
        return Triple(fbo, tex, ok)
    }

    fun blurIfNeeded(inputTexId: Int, srcW: Int, srcH: Int, sigmaPx: Float): Int {
        if (sigmaPx < 0.25f || srcW <= 1 || srcH <= 1) return inputTexId
        val plan = if (cachedPlan != null && abs(sigmaPx - cachedSigma) < 0.02f && srcW == cachedSrcW && srcH == cachedSrcH) {
            cachedPlan!!
        } else {
            computeSeparableGaussianPlan(sigmaPx, srcW, srcH).also {
                cachedPlan = it
                cachedSigma = sigmaPx
                cachedSrcW = srcW
                cachedSrcH = srcH
            }
        }
        val prevBlend = GLES20.glIsEnabled(GLES20.GL_BLEND)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
        GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)
        return try {
            GLES20.glDisable(GLES20.GL_BLEND)
            var curTex = inputTexId
            var curW = srcW
            var curH = srcH
            if (plan.downsampleSteps > 0) {
                val dsProg = downsampleProg ?: compileQuadProgram(StudioGlShaders.GAUSS_DOWNSAMPLE_FRAG_SHADER).also { downsampleProg = it }
                for (lvl in 0 until plan.downsampleSteps) {
                    val nextW = (curW + 1) / 2
                    val nextH = (curH + 1) / 2
                    val (fbo, tex, ok) = ensureFboTex(pyrFbos[lvl], pyrTexs[lvl], pyrW[lvl], pyrH[lvl], nextW, nextH)
                    pyrFbos[lvl] = fbo
                    pyrTexs[lvl] = tex
                    if (!ok) {
                        pyrW[lvl] = 0; pyrH[lvl] = 0
                        return inputTexId
                    }
                    pyrW[lvl] = nextW
                    pyrH[lvl] = nextH
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
                    GLES20.glViewport(0, 0, nextW, nextH)
                    stepBuf[0] = 0.5f / curW.toFloat()
                    stepBuf[1] = 0.5f / curH.toFloat()
                    dsProg.use()
                    dsProg.setSamplerTexIdUniform("uTexSampler", curTex, 0)
                    dsProg.setFloatsUniform("uHalfTexel", stepBuf)
                    dsProg.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    curTex = tex
                    curW = nextW
                    curH = nextH
                }
            }
            val (hf, ht, hOk) = ensureFboTex(hFbo, hTex, workW, workH, curW, curH)
            hFbo = hf; hTex = ht
            val (vf, vt, vOk) = ensureFboTex(vFbo, vTex, workW, workH, curW, curH)
            vFbo = vf; vTex = vt
            if (!hOk || !vOk) {
                workW = 0; workH = 0
                return inputTexId
            }
            workW = curW; workH = curH

            val bProg = blur1dProg ?: compileQuadProgram(StudioGlShaders.GAUSS_SEPARABLE_1D_FRAG_SHADER).also { blur1dProg = it }
            // Pass 1: Horizontal 1D Gaussian
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, hFbo)
            GLES20.glViewport(0, 0, curW, curH)
            stepBuf[0] = 1f / curW.toFloat()
            stepBuf[1] = 0f
            bProg.use()
            bProg.setSamplerTexIdUniform("uTexSampler", curTex, 0)
            bProg.setFloatsUniform("uTexelStep", stepBuf)
            bProg.setFloatUniform("uGaussW0", plan.w0)
            bProg.setFloatsUniform("uGaussOffsets0", plan.offsets0)
            bProg.setFloatsUniform("uGaussOffsets1", plan.offsets1)
            bProg.setFloatsUniform("uGaussWeights0", plan.weights0)
            bProg.setFloatsUniform("uGaussWeights1", plan.weights1)
            bProg.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 2: Vertical 1D Gaussian
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, vFbo)
            GLES20.glViewport(0, 0, curW, curH)
            stepBuf[0] = 0f
            stepBuf[1] = 1f / curH.toFloat()
            bProg.setSamplerTexIdUniform("uTexSampler", hTex, 0)
            bProg.setFloatsUniform("uTexelStep", stepBuf)
            bProg.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            vTex
        } catch (_: Throwable) {
            inputTexId
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
            GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
            if (prevBlend) GLES20.glEnable(GLES20.GL_BLEND)
        }
    }

    fun release() {
        runCatching { downsampleProg?.delete() }
        runCatching { blur1dProg?.delete() }
        downsampleProg = null
        blur1dProg = null
        for (i in pyrFbos.indices) {
            if (pyrFbos[i] != 0) runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(pyrFbos[i]), 0) }
            if (pyrTexs[i] != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(pyrTexs[i]), 0) }
            pyrFbos[i] = 0; pyrTexs[i] = 0; pyrW[i] = 0; pyrH[i] = 0
        }
        if (hFbo != 0) runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(hFbo), 0) }
        if (hTex != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(hTex), 0) }
        if (vFbo != 0) runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(vFbo), 0) }
        if (vTex != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(vTex), 0) }
        hFbo = 0; hTex = 0; vFbo = 0; vTex = 0; workW = 0; workH = 0
    }
}
