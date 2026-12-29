package app.pi.bridge.studio

import android.content.Context
import android.graphics.Color
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.WebViewLocalMediaResponder
import org.json.JSONTokener
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import android.os.Message

/**
 * Pure-JS offscreen pre-sampler for multi-`<video>` DOM transform/clip/mask/filter curves.
 */
internal object StudioVideoDomPresampler {

    /**
     * Runs a fast pure-JS pre-sample pass on a lightweight detached software WebView (zero pixel
     * rasterization / zero `draw(Canvas)` / zero VirtualDisplay) to collect every `<video>` tag's
     * CSS transform, clip-path, border-radius, filter, blur, opacity, and gradient mask across
     * the segment timeline. Returns null on failure or when no `<video>` elements are present.
     */
    internal fun presampleMultiVideoDomStates(
        context: Context,
        html: String,
        baseDir: File?,
        authoredWidth: Int,
        authoredHeight: Int,
        renderWidth: Int,
        renderHeight: Int,
        durationMs: Long,
        fps: Int,
        startOffsetMs: Long = 0L,
        videoNaturalJson: String = "",
        requestCwd: String? = MediaPathResolver.currentRequestCwd(),
    ): StudioVideoDomBridge.MultiVideoDomFxTable? {
        val safeDurMs = durationMs.coerceAtLeast(100L)
        val safeFps = fps.coerceIn(1, 120)
        val rawFrames = max(1, ((safeDurMs * safeFps + 500L) / 1000L).toInt())
        val maxSamples = 3600
        val sampleFps = if (rawFrames <= maxSamples) {
            safeFps
        } else {
            ((maxSamples.toLong() * 1000L) / safeDurMs).toInt().coerceIn(1, safeFps)
        }
        val sampleCount = max(1, ((safeDurMs * sampleFps + 500L) / 1000L).toInt().coerceAtMost(maxSamples))
        val timesJson = buildString(sampleCount * 6 + 2) {
            append('[')
            for (i in 0 until sampleCount) {
                if (i > 0) append(',')
                val tMs = startOffsetMs + (i.toLong() * 1000L) / sampleFps
                append(tMs)
            }
            append(']')
        }

        val appContext = context.applicationContext
        val capturedCwd = requestCwd ?: MediaPathResolver.currentRequestCwd()
        val mainHandler = Handler(Looper.getMainLooper())
        val callbackToken = Any()
        val doneLatch = CountDownLatch(1)
        val resultRef = AtomicReference<String?>(null)
        val webViewRef = AtomicReference<WebView?>(null)
        val finished = AtomicBoolean(false)

        fun finishWith(json: String?) {
            if (finished.compareAndSet(false, true)) {
                resultRef.set(json)
                doneLatch.countDown()
            }
        }

        fun postMain(delayMs: Long = 0L, action: () -> Unit) {
            val msg = Message.obtain(mainHandler) {
                if (!finished.get()) action()
            }
            msg.obj = callbackToken
            if (delayMs > 0L) mainHandler.sendMessageDelayed(msg, delayMs) else mainHandler.sendMessage(msg)
        }

        val safeAuthW = authoredWidth.coerceAtLeast(2)
        val safeAuthH = authoredHeight.coerceAtLeast(2)
        val strippedHtml = StudioWebViewClockShim.stripViewportMetaTags(html)
        val preparedHtml = StudioWebViewClockShim.injectDeterministicClockShim(
            html = strippedHtml,
            authoredW = safeAuthW,
            authoredH = safeAuthH,
            renderW = safeAuthW,
            renderH = safeAuthH,
            transparentBg = true,
            disableWillChange = true,
            reportDirtyBand = false,
            videoNaturalJson = videoNaturalJson,
        )
        val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}__pi_presample.html"

        try {
            val w = safeAuthW
            val h = safeAuthH
            val samplingStarted = AtomicBoolean(false)

            fun startPresample(wv: WebView) {
                if (!samplingStarted.compareAndSet(false, true) || finished.get()) return
                val readyDeadline = android.os.SystemClock.uptimeMillis() + 3_000L

                fun pollPresampleDone(sampleDeadline: Long) {
                    if (finished.get()) return
                    if (android.os.SystemClock.uptimeMillis() >= sampleDeadline) {
                        finishWith(null)
                        return
                    }
                    wv.evaluateJavascript("window.__piMultiVideoPresampleDone ? window.__piMultiVideoPresampleResult : ''") { raw ->
                        if (finished.get()) return@evaluateJavascript
                        val unescaped = runCatching {
                            if (raw.isNullOrBlank() || raw == "null") null
                            else JSONTokener(raw).nextValue() as? String
                        }.getOrNull()
                        if (!unescaped.isNullOrEmpty()) {
                            finishWith(unescaped)
                        } else {
                            postMain(20L) { pollPresampleDone(sampleDeadline) }
                        }
                    }
                }

                fun kickPresample() {
                    if (finished.get()) return
                    val sampleDeadline = android.os.SystemClock.uptimeMillis() + 12_000L
                    wv.evaluateJavascript(
                        "(function(){ if (typeof window.__piPresampleAllVideoStates === 'function') { window.__piPresampleAllVideoStates($timesJson); return 1; } return 0; })()",
                    ) { kicked ->
                        if (finished.get()) return@evaluateJavascript
                        if (kicked?.trim() == "1") {
                            postMain(16L) { pollPresampleDone(sampleDeadline) }
                        } else {
                            finishWith(null)
                        }
                    }
                }

                fun waitFontsAndBuildReady() {
                    if (finished.get()) return
                    if (android.os.SystemClock.uptimeMillis() >= readyDeadline) {
                        kickPresample()
                        return
                    }
                    wv.evaluateJavascript(
                        "(function(){ var ok = true; try { if (document.fonts && document.fonts.status === 'loading') ok = false; } catch(e){} try { if (window.__hf && window.__hf.buildReady && typeof window.__hf.buildReady.then === 'function' && !window.__piPresampleBuildReady) { window.__piPresampleBuildReady = -1; window.__hf.buildReady.then(function(){ window.__piPresampleBuildReady = 1; }, function(){ window.__piPresampleBuildReady = 1; }); ok = false; } else if (window.__piPresampleBuildReady === -1) { ok = false; } } catch(e){} return ok ? 1 : 0; })()",
                    ) { rdy ->
                        if (finished.get()) return@evaluateJavascript
                        if (rdy?.trim() == "1") {
                            kickPresample()
                        } else {
                            postMain(25L) { waitFontsAndBuildReady() }
                        }
                    }
                }

                waitFontsAndBuildReady()
            }

            postMain(0L) {
                try {
                    val wv = WebView(StudioWebViewRuntime.create160DpiContext(appContext)).apply {
                        setBackgroundColor(Color.TRANSPARENT)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.useWideViewPort = false
                        settings.loadWithOverviewMode = false
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        settings.textZoom = 100
                        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): WebResourceResponse? {
                                val req = request ?: return null
                                return WebViewLocalMediaResponder.intercept(
                                    appContext,
                                    req,
                                    baseDir,
                                    allowLocalMedia = true,
                                    requestCwd = capturedCwd,
                                )
                            }

                            override fun onPageCommitVisible(view: WebView?, url: String?) {
                                val tv = view ?: return
                                postMain(3_000L) { startPresample(tv) }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                val tv = view ?: return
                                startPresample(tv)
                            }

                            override fun onRenderProcessGone(
                                view: WebView?,
                                detail: RenderProcessGoneDetail?,
                            ): Boolean {
                                if (view != null && webViewRef.compareAndSet(view, null)) {
                                    runCatching { view.destroy() }
                                }
                                finishWith(null)
                                return true
                            }
                        }
                    }
                    StudioWebViewRuntime.layoutSoftwareWebView(wv, w, h)
                    webViewRef.set(wv)
                    wv.loadDataWithBaseURL(baseUrl, preparedHtml, "text/html", "UTF-8", null)
                } catch (_: Throwable) {
                    finishWith(null)
                }
            }

            doneLatch.await(15, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            // Best-effort pre-sample: never crash rendering on pre-sample failure
        } finally {
            finished.set(true)
            mainHandler.removeCallbacksAndMessages(callbackToken)
            val cleanupLatch = CountDownLatch(1)
            mainHandler.post {
                try {
                    webViewRef.getAndSet(null)?.let { wv ->
                        runCatching { wv.stopLoading() }
                        runCatching { wv.onPause() }
                        runCatching { wv.destroy() }
                    }
                } finally {
                    cleanupLatch.countDown()
                }
            }
            runCatching { cleanupLatch.await(1_500L, TimeUnit.MILLISECONDS) }
        }

        return StudioVideoDomBridge.parsePresampledMultiVideoTable(
            rawJson = resultRef.get(),
            renderHeight = safeAuthH,
            fps = sampleFps,
            startOffsetMs = startOffsetMs,
        )
    }
}

@OptIn(UnstableApi::class)
/**
 * Per-clip hardware OpenGL ES effect driven by a pre-sampled [StudioVideoDomBridge.MultiVideoDomFxTable].
 * Executes inside each video clip's Media3 lane BEFORE `DefaultVideoCompositor` blends lanes
 * together, enabling true multi-`<video>` alpha compositing (PiP, split-screen, circle-clip
 * reveals, 3D cards over background video) with zero shared WebView locking.
 */
internal class StudioPerVideoDomFxEffect(
    private val clipId: String?,
    private val clipIndex: Int,
    private val clipStartMs: Long,
    private val segmentOffsetMs: Long,
    private val fxTable: StudioVideoDomBridge.MultiVideoDomFxTable,
    private val authoredHeight: Int = 0,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return object : BaseGlShaderProgram(useHdr, 1) {
            private fun compileProgram(fragShader: String): GlProgram =
                GlProgram(StudioGlShaders.VERTEX_SHADER, fragShader).apply {
                    setBufferAttribute(
                        "aFramePosition",
                        GlUtil.getNormalizedCoordinateBounds(),
                        GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                    )
                }

            private val passthroughProgram = compileProgram(StudioGlShaders.PASSTHROUGH_FRAG_SHADER)
            private var fxProgram: GlProgram? = null
            private var outW = 1
            private var outH = 1
            private var ptsCalibrated = false
            private var ptsOffsetUs = 0L
            private var passthroughGlChecked = false
            private var fxGlChecked = false

            private val texelFlagsBuf = FloatArray(4)
            private val bgMetaBuf = FloatArray(4)
            private val poly0Buf = FloatArray(4)
            private val poly1Buf = FloatArray(4)
            private val poly2Buf = FloatArray(4)
            private val poly3Buf = FloatArray(4)
            private val poly4Buf = FloatArray(4)
            private val poly5Buf = FloatArray(4)
            private val poly6Buf = FloatArray(4)
            private val poly7Buf = FloatArray(4)
            private val gaussianBlur = StudioSeparableGaussianBlur()

            override fun configure(inputWidth: Int, inputHeight: Int): Size {
                outW = inputWidth.coerceAtLeast(1)
                outH = inputHeight.coerceAtLeast(1)
                return Size(outW, outH)
            }

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                if (!ptsCalibrated) {
                    ptsCalibrated = true
                    if (clipStartMs > 100L && presentationTimeUs < (clipStartMs - 100L) * 1000L) {
                        ptsOffsetUs = clipStartMs * 1000L - presentationTimeUs
                    } else {
                        ptsOffsetUs = 0L
                    }
                }
                val timelineMs = segmentOffsetMs + ((presentationTimeUs + ptsOffsetUs) / 1000L).coerceAtLeast(0L)
                val vidState = fxTable.lookup(clipId, clipIndex, timelineMs)
                val vidActive = vidState.hasTransformOrClip || vidState.hasColorFilter

                try {
                    val effectiveTexId = if (vidState.blurPx >= 0.25f) {
                        val blurRefH = if (authoredHeight > 0) authoredHeight else outH
                        val scaledSigma = vidState.blurPx * (outH.toFloat() / blurRefH.coerceAtLeast(1).toFloat())
                        gaussianBlur.blurIfNeeded(inputTexId, outW, outH, scaledSigma)
                    } else {
                        inputTexId
                    }
                    if (!vidActive) {
                        passthroughProgram.use()
                        passthroughProgram.setSamplerTexIdUniform("uTexSampler", effectiveTexId, 0)
                        passthroughProgram.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        if (!passthroughGlChecked) {
                            GlUtil.checkGlError()
                            passthroughGlChecked = true
                        }
                        return
                    }

                    val prog = fxProgram ?: compileProgram(StudioGlShaders.PER_VIDEO_DOM_FX_FRAG_SHADER).also { fxProgram = it }
                    val safeW = outW.toFloat()
                    val safeH = outH.toFloat()
                    texelFlagsBuf[0] = 1f / safeW
                    texelFlagsBuf[1] = 1f / safeH
                    texelFlagsBuf[2] = if (vidState.hasTransformOrClip) 1f else 0f
                    texelFlagsBuf[3] = if (vidState.hasColorFilter) 1f else 0f
                    bgMetaBuf[0] = 0f
                    bgMetaBuf[1] = 0f
                    bgMetaBuf[2] = 0f
                    bgMetaBuf[3] = safeW / safeH

                    prog.use()
                    prog.setSamplerTexIdUniform("uTexSampler", effectiveTexId, 0)
                    prog.setFloatsUniform("uVideoTexelAndFlags", texelFlagsBuf)
                    prog.setFloatsUniform("uVideoBgAndMeta", bgMetaBuf)
                    prog.setFloatsUniform("uVideoInvRow0", vidState.invRow0)
                    prog.setFloatsUniform("uVideoInvRow1", vidState.invRow1)
                    prog.setFloatsUniform("uVideoInvRow2", vidState.invRow2)
                    prog.setFloatsUniform("uVideoClipRect", vidState.clipRect)
                    prog.setFloatsUniform("uVideoClipRadii", vidState.clipRadii)
                    prog.setFloatsUniform("uVideoClipInv0", vidState.clipInv0)
                    prog.setFloatsUniform("uVideoClipInv1", vidState.clipInv1)
                    prog.setFloatsUniform("uVideoClipInv2", vidState.clipInv2)
                    prog.setFloatsUniform("uVideoClipShape", vidState.clipShape)
                    prog.setFloatsUniform("uVideoClipShapeRadii", vidState.clipShapeRadii)
                    if (vidState.shapeType == StudioVideoDomBridge.SHAPE_POLYGON) {
                        val pp = vidState.polyPts
                        System.arraycopy(pp, 0, poly0Buf, 0, 4)
                        System.arraycopy(pp, 4, poly1Buf, 0, 4)
                        System.arraycopy(pp, 8, poly2Buf, 0, 4)
                        System.arraycopy(pp, 12, poly3Buf, 0, 4)
                        System.arraycopy(pp, 16, poly4Buf, 0, 4)
                        System.arraycopy(pp, 20, poly5Buf, 0, 4)
                        System.arraycopy(pp, 24, poly6Buf, 0, 4)
                        System.arraycopy(pp, 28, poly7Buf, 0, 4)
                        prog.setFloatsUniform("uVideoPoly0", poly0Buf)
                        prog.setFloatsUniform("uVideoPoly1", poly1Buf)
                        prog.setFloatsUniform("uVideoPoly2", poly2Buf)
                        prog.setFloatsUniform("uVideoPoly3", poly3Buf)
                        prog.setFloatsUniform("uVideoPoly4", poly4Buf)
                        prog.setFloatsUniform("uVideoPoly5", poly5Buf)
                        prog.setFloatsUniform("uVideoPoly6", poly6Buf)
                        prog.setFloatsUniform("uVideoPoly7", poly7Buf)
                    }
                    prog.setFloatsUniform("uVideoMask0", vidState.mask0)
                    prog.setFloatsUniform("uVideoMask1", vidState.mask1)
                    prog.setFloatsUniform("uVideoMask2", vidState.mask2)
                    prog.setFloatsUniform("uVideoMaskInv0", vidState.maskInv0)
                    prog.setFloatsUniform("uVideoMaskInv1", vidState.maskInv1)
                    prog.setFloatsUniform("uVideoMaskInv2", vidState.maskInv2)
                    prog.setFloatsUniform("uVideoColorRow0", vidState.colorRow0)
                    prog.setFloatsUniform("uVideoColorRow1", vidState.colorRow1)
                    prog.setFloatsUniform("uVideoColorRow2", vidState.colorRow2)
                    prog.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    if (!fxGlChecked) {
                        GlUtil.checkGlError()
                        fxGlChecked = true
                    }
                } catch (err: Exception) {
                    throw VideoFrameProcessingException("StudioPerVideoDomFxEffect draw failed: ${err.message}", err)
                }
            }

            override fun release() {
                super.release()
                gaussianBlur.release()
                runCatching { passthroughProgram.delete() }
                runCatching { fxProgram?.delete() }
                fxProgram = null
            }
        }
    }
}
