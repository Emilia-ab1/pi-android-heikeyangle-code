package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.hardware.display.VirtualDisplay
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.view.Surface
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
import androidx.media3.effect.OverlayEffect
import app.pi.PiActivityTracker
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.WebViewLocalMediaResponder
import org.json.JSONTokener
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import android.hardware.display.DisplayManager
import java.util.concurrent.atomic.AtomicLong

/**
 * Pi Media Architecture v4 — Native Hardware GPU Primitives & Facade.
 *
 * Modularized across:
 * - [StudioGlShaders] & [StudioSeparableGaussianBlur]: GLSL ES 1.00 shaders, textures, separable blur.
 * - [StudioWebViewClockShim]: Deterministic JS clock/animation/W3C mask shim & seek directives.
 * - [StudioWebViewRuntime]: Offscreen 160dpi VirtualDisplay, Presentation window & deterministic scale.
 * - [StudioVideoDomPresampler] & [StudioPerVideoDomFxEffect]: Multi-`<video>` DOM pre-sampling & lane FX.
 * - [StudioStaticOverlayEffects], [InPipelineFrameTapEffect], [StudioAudioGainFadeProcessor]: Static fade, frame tap & PCM audio.
 * - [WebViewOesCompositeEffect] (below): Deterministic System WebView GPU OES / software-alpha compositor.
 */
@OptIn(UnstableApi::class)
object StudioGpuEffects {

    private class PrefetchJob(
        val batchStart: Int,
        val seq: Int,
        val startedAtMs: Long = android.os.SystemClock.uptimeMillis(),
        val latch: CountDownLatch = CountDownLatch(1),
        val error: AtomicReference<Throwable?> = AtomicReference(null),
        val unchanged: AtomicBoolean = AtomicBoolean(false),
        val visualStateTimedOut: AtomicBoolean = AtomicBoolean(false),
        val videoFx: AtomicReference<List<String>> = AtomicReference(emptyList()),
    )

    // ---- Facade delegates to cohesive studio GPU submodules ----

    internal fun computeSeparableGaussianPlan(sigmaPx: Float, srcW: Int, srcH: Int): GaussianBlurPlan =
        StudioGlShaders.computeSeparableGaussianPlan(sigmaPx, srcW, srcH)

    internal fun nextRenderCacheSessionPrefix(): String =
        StudioWebViewRuntime.nextRenderCacheSessionPrefix()

    internal fun create160DpiContext(ctx: Context, display: android.view.Display? = null): Context =
        StudioWebViewRuntime.create160DpiContext(ctx, display)

    internal fun presentationWebViewContext(pres: android.app.Presentation): Context =
        StudioWebViewRuntime.presentationWebViewContext(pres)

    internal fun createRenderVirtualDisplay(
        ctx: Context,
        name: String,
        width: Int,
        height: Int,
        surface: Surface,
    ): VirtualDisplay? = StudioWebViewRuntime.createRenderVirtualDisplay(ctx, name, width, height, surface)

    internal fun configurePresentationWindow(
        window: android.view.Window?,
        width: Int,
        height: Int,
        translucent: Boolean,
    ) = StudioWebViewRuntime.configurePresentationWindow(window, width, height, translucent)

    internal fun applyDeterministicScale(wv: WebView) =
        StudioWebViewRuntime.applyDeterministicScale(wv)

    internal fun awaitPresentationLayoutThen(
        wv: WebView,
        expectedW: Int,
        expectedH: Int,
        mainHandler: Handler,
        callbackToken: Any,
        onReady: () -> Unit,
    ) = StudioWebViewRuntime.awaitPresentationLayoutThen(wv, expectedW, expectedH, mainHandler, callbackToken, onReady)

    internal fun layoutSoftwareWebView(wv: WebView, w: Int, h: Int) =
        StudioWebViewRuntime.layoutSoftwareWebView(wv, w, h)

    internal fun stripViewportMetaTags(html: String): String =
        StudioWebViewClockShim.stripViewportMetaTags(html)

    internal fun computeStaticFadeAlpha(
        ptsMs: Long,
        durationMs: Long,
        fadeInMs: Long,
        fadeOutMs: Long,
    ): Float = StudioStaticOverlayEffects.computeStaticFadeAlpha(ptsMs, durationMs, fadeInMs, fadeOutMs)

    fun createStaticBitmapOverlayEffect(
        bitmap: Bitmap,
        durationMs: Long,
        fadeInMs: Long = 0L,
        fadeOutMs: Long = 0L,
        timeOffsetMs: Long = 0L,
    ): OverlayEffect = StudioStaticOverlayEffects.createStaticBitmapOverlayEffect(
        bitmap = bitmap,
        durationMs = durationMs,
        fadeInMs = fadeInMs,
        fadeOutMs = fadeOutMs,
        timeOffsetMs = timeOffsetMs,
    )

    internal fun isAlphaBufferTransparent(rgbaBytes: ByteArray): Boolean =
        StudioWebViewClockShim.isAlphaBufferTransparent(rgbaBytes)

    internal fun parseSeekFrameDirective(rawEvalResult: String?, totalHeight: Int): SeekFrameDirective =
        StudioWebViewClockShim.parseSeekFrameDirective(rawEvalResult, totalHeight)

    internal fun computeDirtyVerticalBand(
        prevTop: Int,
        prevBottom: Int,
        currTop: Int,
        currBottom: Int,
        totalHeight: Int,
    ): IntArray = StudioWebViewClockShim.computeDirtyVerticalBand(prevTop, prevBottom, currTop, currBottom, totalHeight)

    internal fun shouldUseSoftwareAlphaSurface(
        transparentBackground: Boolean,
        virtualDisplaySupportsAlpha: Boolean? = StudioWebViewRuntime.cachedVirtualDisplayPreservesAlpha,
    ): Boolean = StudioWebViewRuntime.shouldUseSoftwareAlphaSurface(transparentBackground, virtualDisplaySupportsAlpha)

    internal fun injectDeterministicClockShim(
        html: String,
        authoredW: Int,
        authoredH: Int,
        renderW: Int,
        renderH: Int,
        transparentBg: Boolean,
        disableWillChange: Boolean = transparentBg,
        reportDirtyBand: Boolean = disableWillChange,
        videoNaturalJson: String = "",
        atlasTileStampH: Int = 0,
    ): String = StudioWebViewClockShim.injectDeterministicClockShim(
        html = html,
        authoredW = authoredW,
        authoredH = authoredH,
        renderW = renderW,
        renderH = renderH,
        transparentBg = transparentBg,
        disableWillChange = disableWillChange,
        reportDirtyBand = reportDirtyBand,
        videoNaturalJson = videoNaturalJson,
        atlasTileStampH = atlasTileStampH,
    )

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
    ): StudioVideoDomBridge.MultiVideoDomFxTable? = StudioVideoDomPresampler.presampleMultiVideoDomStates(
        context = context,
        html = html,
        baseDir = baseDir,
        authoredWidth = authoredWidth,
        authoredHeight = authoredHeight,
        renderWidth = renderWidth,
        renderHeight = renderHeight,
        durationMs = durationMs,
        fps = fps,
        startOffsetMs = startOffsetMs,
        videoNaturalJson = videoNaturalJson,
        requestCwd = requestCwd,
    )

    class WebViewOesCompositeEffect(
        private val html: String,
        private val baseDir: File?,
        private val authoredWidth: Int,
        private val authoredHeight: Int,
        private val durationMs: Long,
        private val timeOffsetMs: Long = 0L,
        private val staticSinglePaint: Boolean = false,
        private val staticFadeInMs: Long = 0L,
        private val staticFadeOutMs: Long = 0L,
        private val transparentBackground: Boolean = true,
        private val requestCwd: String? = MediaPathResolver.currentRequestCwd(),
        private val fps: Int = 30,
        private val totalFrames: Int = 0,
        private val bgColorArgb: Int = Color.BLACK,
        private val videoNaturalJson: String = "",
        private val outputWidth: Int = 0,
        private val outputHeight: Int = 0,
        private val applyVideoDomFx: Boolean = true,
    ) : GlEffect {

        private val atlasBatchRetryTimeouts = longArrayOf(2500L, 5000L, 8000L)

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
            val appContext = context.applicationContext
            val capturedCwd = requestCwd ?: MediaPathResolver.currentRequestCwd()
            val safeFps = fps.coerceIn(1, 120)
            return object : BaseGlShaderProgram(useHdr, 2) {
                private val mainHandler = Handler(Looper.getMainLooper())
                private val callbackToken = Any()
                private val released = AtomicBoolean(false)
                // Dedicated callback thread prevents SurfaceTexture.onFrameAvailable from stalling
                // on Looper-less GL threads or competing with UI/WebView work on the main Looper.
                private val oesCallbackThread = HandlerThread("PiStudioOesCallback").apply { start() }
                private val oesCallbackHandler = Handler(oesCallbackThread.looper)
                private fun compileCompositeProgram(fragShader: String): GlProgram =
                    GlProgram(StudioGlShaders.VERTEX_SHADER, fragShader).apply {
                        setBufferAttribute(
                            "aFramePosition",
                            GlUtil.getNormalizedCoordinateBounds(),
                            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                        )
                    }

                private val passthroughProgram = compileCompositeProgram(StudioGlShaders.OES_PASSTHROUGH_FRAG_SHADER)
                private var fastVidFxProgram: GlProgram? = null
                private var fullVidFxProgram: GlProgram? = null
                private var passthroughGlChecked = false
                private var fastVidFxGlChecked = false
                private var fullVidFxGlChecked = false
                private val cacheSessionPrefix =
                    "${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}__pi_r${renderCacheSessionSeq.incrementAndGet()}/"
                private val sessionTilePath = "${cacheSessionPrefix}index.html"
                private val sessionHostPath = "${cacheSessionPrefix}__pi_atlas_host.html"
                private val oesTexId = StudioGlShaders.createOesTextureId()
                private val overlay2dTexId = StudioGlShaders.create2dTextureId()
                private val surfaceTexture = SurfaceTexture(oesTexId)
                private val surface = Surface(surfaceTexture)
                private val stMatrix = FloatArray(16).apply {
                    android.opengl.Matrix.setIdentityM(this, 0)
                }
                private val frameAvailable = AtomicBoolean(false)
                private val pendingFrameCount = AtomicInteger(0)
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                private val frameLock = Object()
                private val bitmapLock = Any()
                private var overlayBitmap: Bitmap? = null
                private var overlayBitmapMaxW = 0
                private var overlayBitmapMaxH = 0
                private var overlayTexUploadedW = 0
                private var overlayTexUploadedH = 0
                private var dirtyUploadTop = 0
                private var dirtyUploadHeight = 0
                private var bitmapDirty = false
                private var hasRenderedOverlayFrame = false
                private var lastVisibleBandTop = -1
                private var lastVisibleBandBottom = -1
                private val visualStateSeq = AtomicLong(0L)
                private val renderProcessDead = AtomicBoolean(false)
                private val webViewRef = AtomicReference<WebView?>(null)
                private val virtualDisplayRef = AtomicReference<VirtualDisplay?>(null)
                private val presentationRef = AtomicReference<android.app.Presentation?>(null)
                private var useBitmapAlphaOverlay = false
                private var initialized = false
                private var staticPainted = false
                private var lastSeekMs = Long.MIN_VALUE
                private var renderW = authoredWidth.coerceIn(64, 4096)
                private var renderH = authoredHeight.coerceIn(64, 4096)
                private var atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, renderW, renderH)
                @Volatile
                private var preparedTileHtmlBytes: ByteArray = ByteArray(0)
                @Volatile
                private var usingScaledIframeHost: Boolean = false
                private var loadedBatchStartFrame: Int = Int.MIN_VALUE
                private var effectiveTotalFrames: Int = 0
                @Volatile
                private var activePrefetch: PrefetchJob? = null
                private var currentVideoFx: String = ""
                private var batchVideoFx: List<String> = emptyList()
                private var atlasBatchSeq: Int = 0
                @Volatile
                private var batchDurationEmaMs: Double = 0.0
                private var stampFboId: Int = 0
                private var stampTexId: Int = 0
                private var stampTexW: Int = 0
                private var stampProgram: GlProgram? = null
                private var stampReadBuf: ByteBuffer? = null
                private var stampReadBytes: ByteArray = ByteArray(0)
                private val stampPrevFbo = IntArray(1)
                private val stampPrevViewport = IntArray(4)
                private val fullTileBounds = floatArrayOf(0f, 0f, 1f, 1f)
                private var currentTileBounds = fullTileBounds
                private var tileUvTable: Array<FloatArray> = arrayOf(fullTileBounds)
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
                private var inputTexW = renderW
                private var inputTexH = renderH
                private val gaussianBlur = StudioSeparableGaussianBlur()
                // (Per-program first-draw GL checks tracked on passthroughGlChecked/fastVidFxGlChecked/fullVidFxGlChecked)
                private val vidFxState = StudioVideoDomBridge.VideoGpuTransformState.mutableIdentity()
                private var cachedFxPayload: String = ""

                init {
                    surfaceTexture.setOnFrameAvailableListener(
                        {
                            synchronized(frameLock) {
                                pendingFrameCount.incrementAndGet()
                                frameAvailable.set(true)
                                frameLock.notifyAll()
                            }
                        },
                        oesCallbackHandler,
                    )
                }

                // CRITICAL: Always schedule via mainHandler (Message.obtain) instead of View.postDelayed!
                // On Android API 24+, View.postDelayed on a detached WebView (mAttachInfo == null) NEVER
                // executes until dispatchAttachedToWindow(), which deadlocks offscreen software WebViews!
                private fun postMainDelayed(delayMs: Long, block: () -> Unit) {
                    if (released.get()) return
                    val msg = Message.obtain(mainHandler) {
                        if (!released.get()) block()
                    }
                    msg.obj = callbackToken
                    mainHandler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
                }

                private fun queryAvailableRamBytes(): Long = runCatching {
                    val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                    val info = android.app.ActivityManager.MemoryInfo()
                    am?.getMemoryInfo(info)
                    info.availMem
                }.getOrDefault(-1L)

                private fun rebuildTileUvTable() {
                    tileUvTable = if (atlasLayout.isTiled) {
                        Array(atlasLayout.batchSize) { idx ->
                            StudioTileAtlas.computeTileUvBounds(atlasLayout, idx)
                        }
                    } else {
                        arrayOf(fullTileBounds)
                    }
                }

                private fun disableAtlasLayout() {
                    if (atlasLayout.isTiled) {
                        atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, renderW, renderH, stampH = 0)
                        surfaceTexture.setDefaultBufferSize(renderW, renderH)
                        loadedBatchStartFrame = Int.MIN_VALUE
                        rebuildTileUvTable()
                        currentTileBounds = fullTileBounds
                        clearPrefetch()
                    }
                }

                override fun configure(inputWidth: Int, inputHeight: Int): Size {
                    inputTexW = inputWidth.coerceAtLeast(1)
                    inputTexH = inputHeight.coerceAtLeast(1)
                    val newW = (if (outputWidth > 0) outputWidth else inputWidth).coerceIn(64, 4096)
                    val newH = (if (outputHeight > 0) outputHeight else inputHeight).coerceIn(64, 4096)
                    val dimsChanged = initialized && (newW != renderW || newH != renderH)
                    renderW = newW
                    renderH = newH
                    if (!initialized) {
                        initialized = true
                        effectiveTotalFrames = if (totalFrames > 0) {
                            totalFrames
                        } else {
                            kotlin.math.max(1, ((durationMs.coerceAtLeast(100L) * safeFps + 500L) / 1000L).toInt())
                        }
                        atlasLayout = StudioTileAtlas.selectAtlasLayout(
                            tileW = renderW,
                            tileH = renderH,
                            html = html,
                            totalFrames = effectiveTotalFrames,
                            staticSinglePaint = staticSinglePaint,
                            transparentBackground = transparentBackground,
                            availableRamBytes = queryAvailableRamBytes(),
                        )
                        rebuildTileUvTable()
                        if (atlasLayout.isTiled) {
                            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
                        }
                        surfaceTexture.setDefaultBufferSize(atlasLayout.atlasW, atlasLayout.atlasH)
                        initOffscreenWebView(appContext, atlasLayout.atlasW, atlasLayout.atlasH)
                    } else {
                        if (dimsChanged) {
                            // Mid-stream resolution switch: rebuild stamp/atlas bounds cleanly so
                            // stale stamp UVs or mismatched tile dimensions never fail verification.
                            releaseStampVerifier()
                            if (atlasLayout.isTiled) {
                                disableAtlasLayout()
                            } else {
                                atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, renderW, renderH, stampH = 0)
                                rebuildTileUvTable()
                            }
                            if (useBitmapAlphaOverlay) {
                                postMainDelayed(0L) {
                                    webViewRef.get()?.let { sw -> layoutSoftwareWebView(sw, renderW, renderH) }
                                }
                            }
                        }
                        surfaceTexture.setDefaultBufferSize(atlasLayout.atlasW, atlasLayout.atlasH)
                    }
                    return Size(renderW, renderH)
                }

                private fun ensureOverlayBitmapLocked(maxW: Int, maxH: Int, targetH: Int): Bitmap {
                    val safeH = targetH.coerceIn(1, maxH)
                    val cur = overlayBitmap
                    if (cur != null && !cur.isRecycled && overlayBitmapMaxW == maxW && overlayBitmapMaxH == maxH) {
                        if (cur.width != maxW || cur.height != safeH) {
                            cur.reconfigure(maxW, safeH, Bitmap.Config.ARGB_8888)
                        }
                        return cur
                    }
                    runCatching { cur?.recycle() }
                    val created = Bitmap.createBitmap(maxW, maxH, Bitmap.Config.ARGB_8888)
                    overlayBitmapMaxW = maxW
                    overlayBitmapMaxH = maxH
                    if (safeH != maxH) {
                        created.reconfigure(maxW, safeH, Bitmap.Config.ARGB_8888)
                    }
                    overlayBitmap = created
                    return created
                }

                /**
                 * 1ms GPU FBO self-probe (runs at most ONCE per process on the Media3 GL thread):
                 * renders a blank transparent VirtualDisplay OES frame into a 4×4 RGBA FBO (cleared
                 * to opaque magenta first so any draw failure safely returns false) and reads back 64 bytes.
                 */
                private fun probeOesAlphaTransparent(): Boolean {
                    val prevFbo = IntArray(1)
                    val prevViewport = IntArray(4)
                    val prevBlend = GLES20.glIsEnabled(GLES20.GL_BLEND)
                    GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                    GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)

                    val fboIds = IntArray(1)
                    val texIds = IntArray(1)
                    var probeProgram: GlProgram? = null
                    return try {
                        GLES20.glGenTextures(1, texIds, 0)
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0])
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 4, 4, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)

                        GLES20.glGenFramebuffers(1, fboIds, 0)
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0])
                        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texIds[0], 0)
                        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                            return false
                        }

                        GLES20.glViewport(0, 0, 4, 4)
                        GLES20.glDisable(GLES20.GL_BLEND)
                        // Clear to opaque magenta (alpha=255) so a missing draw NEVER false-positives!
                        GLES20.glClearColor(1f, 0f, 1f, 1f)
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

                        probeProgram = GlProgram(StudioGlShaders.VERTEX_SHADER, StudioGlShaders.OES_PROBE_FRAG_SHADER).apply {
                            setBufferAttribute(
                                "aFramePosition",
                                GlUtil.getNormalizedCoordinateBounds(),
                                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                            )
                        }
                        probeProgram.use()
                        probeProgram.setSamplerTexIdUniform("uOverlaySampler", oesTexId, 0)
                        probeProgram.setFloatsUniform("uOverlayMatrix", stMatrix)
                        probeProgram.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                        val pixelBuf = ByteBuffer.allocateDirect(4 * 4 * 4).order(ByteOrder.nativeOrder())
                        GLES20.glReadPixels(0, 0, 4, 4, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuf)
                        val bytes = ByteArray(4 * 4 * 4)
                        pixelBuf.rewind()
                        pixelBuf.get(bytes)
                        isAlphaBufferTransparent(bytes)
                    } catch (_: Throwable) {
                        false
                    } finally {
                        runCatching { probeProgram?.delete() }
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                        GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
                        if (prevBlend) GLES20.glEnable(GLES20.GL_BLEND) else GLES20.glDisable(GLES20.GL_BLEND)
                        if (fboIds[0] != 0) runCatching { GLES20.glDeleteFramebuffers(1, fboIds, 0) }
                        if (texIds[0] != 0) runCatching { GLES20.glDeleteTextures(1, texIds, 0) }
                    }
                }

                private fun initOffscreenWebView(ctx: Context, w: Int, h: Int) {
                    // Intentionally do NOT call WebView.enableSlowWholeDocumentDraw(): video overlays
                    // always render a fixed overflow:hidden viewport (atlasW x atlasH). Enabling whole-
                    // document draw disables Chromium viewport tile culling on large world-space DOMs
                    // and triggers cc::TileManager 'tile memory limits exceeded' missing-tile cuts.
                    val readyLatch = CountDownLatch(1)
                    val loadError = AtomicReference<Throwable?>(null)
                    val readySignaled = AtomicBoolean(false)
                    val probePhase = AtomicBoolean(false)
                    val probePageLatch = CountDownLatch(1)
                    val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"
                    // Strip <video>/<audio> src & poster when Media3 owns those streams so Chromium never
                    // fetches video bytes or competes for hardware MediaCodec decoder slots!
                    val strippedHtml = StudioTimelineIr.stripManagedMediaSrcForOverlay(
                        html = html,
                        stripVideo = transparentBackground,
                        stripAudio = true,
                    )

                    fun signalReady() {
                        if (readySignaled.compareAndSet(false, true)) {
                            readyLatch.countDown()
                        }
                    }

                    fun waitAssetsReady(targetView: WebView) {
                        if (readySignaled.get() || released.get()) return
                        postMainDelayed(10_000L) {
                            if (!readySignaled.get() && !released.get()) {
                                loadError.compareAndSet(
                                    null,
                                    IllegalStateException("WebView assets/fonts/buildReady timed out after 10s"),
                                )
                                signalReady()
                            }
                        }
                        targetView.evaluateJavascript(
                            "(function(){try{window.__piStudioWaitReady&&window.__piStudioWaitReady();}catch(e){window.__hfStartupError=String(e&&e.message||e);}})();",
                        ) {
                            var tries = 0
                            fun pollOnce() {
                                if (readySignaled.get() || released.get() || renderProcessDead.get()) {
                                    signalReady()
                                    return
                                }
                                if (tries >= 240) {
                                    loadError.compareAndSet(
                                        null,
                                        IllegalStateException("WebView assets/fonts/buildReady did not settle within 10s"),
                                    )
                                    signalReady()
                                    return
                                }
                                tries++
                                targetView.evaluateJavascript(
                                    "(function(){if(window.__hfStartupError)return 'ERR:'+String(window.__hfStartupError);return window.__piStudioAssetsReady===true?'1':'0';})()",
                                ) { res ->
                                    val cleaned = res?.trim()?.removeSurrounding("\"").orEmpty()
                                    when {
                                        cleaned.startsWith("ERR:") -> {
                                            loadError.compareAndSet(
                                                null,
                                                IllegalStateException("Composition startup error: ${cleaned.removePrefix("ERR:")}"),
                                            )
                                            signalReady()
                                        }
                                        cleaned == "1" -> postMainDelayed(16L) { signalReady() }
                                        else -> postMainDelayed(40L) { pollOnce() }
                                    }
                                }
                            }
                            postMainDelayed(24L) { pollOnce() }
                        }
                    }

                    fun createConfiguredWebView(hostCtx: Context, software: Boolean): WebView =
                        WebView(hostCtx).apply {
                            setBackgroundColor(if (transparentBackground) Color.TRANSPARENT else bgColorArgb)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.mediaPlaybackRequiresUserGesture = false
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            // useWideViewPort=false guarantees Chromium's AdjustForAndroidWebViewQuirks
                            // resolves layout viewport identically to (w, h) with 1 CSS px == 1 output px
                            // (no 980px fallback width, no <meta viewport> clamping to 1920x1080).
                            settings.useWideViewPort = false
                            settings.loadWithOverviewMode = false
                            // Tiled atlas loads 4-9 same-origin iframes under a unique per-render
                            // `/local/__pi_r<seq>/` scope: LOAD_DEFAULT lets all tiles share one
                            // Blink MemoryCache entry for images/fonts/CSS/JS while guaranteeing
                            // zero stale asset reuse across separate renders.
                            settings.cacheMode = if (!software && atlasLayout.isTiled) {
                                WebSettings.LOAD_DEFAULT
                            } else {
                                WebSettings.LOAD_NO_CACHE
                            }
                            settings.textZoom = 100
                            settings.offscreenPreRaster = true
                            // LAYER_TYPE_NONE on Presentation renders straight to the VirtualDisplay surface
                            // without an extra 33MB+ 4K HWUI offscreen FBO (which can clip or clear to black).
                            setLayerType(
                                if (software) View.LAYER_TYPE_SOFTWARE else View.LAYER_TYPE_NONE,
                                null,
                            )
                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): WebResourceResponse? {
                                    val req = request ?: return null
                                    val reqUrl = req.url
                                    val tileBytes = preparedTileHtmlBytes
                                    if (
                                        tileBytes.isNotEmpty() &&
                                        reqUrl?.host == WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN &&
                                        (reqUrl.path == sessionTilePath || reqUrl.path == StudioTileAtlas.ATLAS_TILE_PATH)
                                    ) {
                                        return WebResourceResponse(
                                            "text/html",
                                            "UTF-8",
                                            200,
                                            "OK",
                                            mapOf("Cache-Control" to "no-store"),
                                            java.io.ByteArrayInputStream(tileBytes),
                                        )
                                    }
                                    return WebViewLocalMediaResponder.intercept(ctx, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
                                }

                                override fun onRenderProcessGone(
                                    view: WebView?,
                                    detail: RenderProcessGoneDetail?,
                                ): Boolean {
                                    renderProcessDead.set(true)
                                    if (view != null && webViewRef.compareAndSet(view, null)) {
                                        runCatching { view.destroy() }
                                    }
                                    loadError.compareAndSet(
                                        null,
                                        IllegalStateException("WebView render process exited (didCrash=${detail?.didCrash() == true})"),
                                    )
                                    probePageLatch.countDown()
                                    synchronized(frameLock) { frameLock.notifyAll() }
                                    signalReady()
                                    return true
                                }

                                override fun onPageCommitVisible(view: WebView?, url: String?) {
                                    if (probePhase.get()) return
                                    val tv = view ?: return
                                    // Safety fallback ONLY if an external subresource stalls onPageFinished;
                                    // 5s avoids racing ahead of stylesheet / @font-face parsing.
                                    postMainDelayed(5000L) { waitAssetsReady(tv) }
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    if (probePhase.get()) {
                                        if (view != null) {
                                            postMainDelayed(120L) { probePageLatch.countDown() }
                                            try {
                                                view.invalidate()
                                                view.postVisualStateCallback(
                                                    visualStateSeq.incrementAndGet(),
                                                    object : WebView.VisualStateCallback() {
                                                        override fun onComplete(requestId: Long) {
                                                            probePageLatch.countDown()
                                                        }
                                                    },
                                                )
                                            } catch (_: Throwable) {
                                                probePageLatch.countDown()
                                            }
                                        } else {
                                            probePageLatch.countDown()
                                        }
                                        return
                                    }
                                    val tv = view ?: run {
                                        signalReady()
                                        return
                                    }
                                    waitAssetsReady(tv)
                                }
                            }
                        }

                    // Step 1: Hardware-first VirtualDisplay + Presentation setup on UI thread
                    val setupLatch = CountDownLatch(1)
                    val needsAlphaProbe = AtomicBoolean(false)
                    fun loadRenderedDocument(targetWv: WebView) {
                        val useScaledIframe = StudioTileAtlas.needsViewportScale(authoredWidth, authoredHeight, renderW, renderH) &&
                            !StudioTileAtlas.htmlUsesParentWindow(strippedHtml)
                        usingScaledIframeHost = useScaledIframe
                        val tileUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}$sessionTilePath"
                        val hostUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}$sessionHostPath"
                        if (!useBitmapAlphaOverlay && atlasLayout.isTiled) {
                            preparedTileHtmlBytes = injectDeterministicClockShim(
                                html = strippedHtml,
                                authoredW = authoredWidth,
                                authoredH = authoredHeight,
                                renderW = if (useScaledIframe) authoredWidth else renderW,
                                renderH = if (useScaledIframe) authoredHeight else renderH,
                                transparentBg = transparentBackground,
                                disableWillChange = true,
                                reportDirtyBand = false,
                                videoNaturalJson = videoNaturalJson,
                                atlasTileStampH = if (useScaledIframe) 0 else atlasLayout.effectiveStampH,
                            ).toByteArray(Charsets.UTF_8)
                            val hostHtml = StudioTileAtlas.buildAtlasHostHtml(
                                layout = atlasLayout,
                                tileUrl = tileUrl,
                                bgColorArgb = bgColorArgb,
                                transparentBackground = transparentBackground,
                                authoredW = if (useScaledIframe) authoredWidth else atlasLayout.tileW,
                                authoredH = if (useScaledIframe) authoredHeight else atlasLayout.tileH,
                            )
                            targetWv.loadDataWithBaseURL(hostUrl, hostHtml, "text/html", "UTF-8", null)
                        } else if (useScaledIframe) {
                            preparedTileHtmlBytes = injectDeterministicClockShim(
                                html = strippedHtml,
                                authoredW = authoredWidth,
                                authoredH = authoredHeight,
                                renderW = authoredWidth,
                                renderH = authoredHeight,
                                transparentBg = transparentBackground,
                                disableWillChange = true,
                                reportDirtyBand = useBitmapAlphaOverlay,
                                videoNaturalJson = videoNaturalJson,
                            ).toByteArray(Charsets.UTF_8)
                            val hostHtml = StudioTileAtlas.buildScaledViewportHostHtml(
                                authoredW = authoredWidth,
                                authoredH = authoredHeight,
                                renderW = renderW,
                                renderH = renderH,
                                innerUrl = tileUrl,
                                bgColorArgb = bgColorArgb,
                                transparentBackground = transparentBackground,
                            )
                            targetWv.loadDataWithBaseURL(hostUrl, hostHtml, "text/html", "UTF-8", null)
                        } else {
                            preparedTileHtmlBytes = ByteArray(0)
                            val preparedHtml = injectDeterministicClockShim(
                                html = strippedHtml,
                                authoredW = authoredWidth,
                                authoredH = authoredHeight,
                                renderW = renderW,
                                renderH = renderH,
                                transparentBg = transparentBackground,
                                disableWillChange = true,
                                reportDirtyBand = useBitmapAlphaOverlay,
                                videoNaturalJson = videoNaturalJson,
                            )
                            targetWv.loadDataWithBaseURL(baseUrl, preparedHtml, "text/html", "UTF-8", null)
                        }
                    }

                    fun loadInitialDocument(targetWv: WebView) {
                        try {
                            // If first transparent render in process on Hardware VirtualDisplay, run 1ms GPU alpha probe.
                            // A 2x2 corner dot guarantees a non-empty Chromium damage rect (so SurfaceTexture ALWAYS
                            // delivers a frame) while sitting far outside the 4x4 FBO GL_NEAREST sample points (12.5%+).
                            if (transparentBackground && !useBitmapAlphaOverlay && StudioWebViewRuntime.cachedVirtualDisplayPreservesAlpha == null) {
                                needsAlphaProbe.set(true)
                                probePhase.set(true)
                                synchronized(frameLock) { frameAvailable.set(false) }
                                targetWv.loadDataWithBaseURL(
                                    baseUrl,
                                    "<!doctype html><html><head><style>html,body{margin:0;padding:0;width:100%;height:100%;background:transparent!important;}</style></head><body><div style=\"position:fixed;left:0;top:0;width:2px;height:2px;background:#0f0;\"></div></body></html>",
                                    "text/html",
                                    "UTF-8",
                                    null,
                                )
                            } else {
                                loadRenderedDocument(targetWv)
                            }
                        } catch (t: Throwable) {
                            loadError.set(t)
                            signalReady()
                        } finally {
                            setupLatch.countDown()
                        }
                    }

                    postMainDelayed(0L) {
                        var deferredLoad = false
                        try {
                            val preferAlphaBitmap = shouldUseSoftwareAlphaSurface(transparentBackground)
                            val dm = if (preferAlphaBitmap) null else ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                            val vd = if (dm != null) {
                                createRenderVirtualDisplay(dm, "PiStudioOes_${System.nanoTime()}", w, h, surface)
                            } else {
                                null
                            }
                            val activity = PiActivityTracker.currentActivity()
                            val presContext: Context? = when {
                                vd == null -> null
                                activity != null && !activity.isFinishing && !activity.isDestroyed -> activity
                                else -> null
                            }
                            var wv: WebView
                            var usingPresentation = false
                            if (!preferAlphaBitmap && vd != null && presContext != null) {
                                virtualDisplayRef.set(vd)
                                val hwWvHolder = AtomicReference<WebView?>(null)
                                val pres = object : android.app.Presentation(
                                    presContext,
                                    vd.display,
                                    android.R.style.Theme_Translucent_NoTitleBar_Fullscreen,
                                ) {
                                    override fun onCreate(savedInstanceState: android.os.Bundle?) {
                                        super.onCreate(savedInstanceState)
                                        val contentWv = hwWvHolder.get() ?: return
                                        setContentView(contentWv, android.view.ViewGroup.LayoutParams(w, h))
                                        configurePresentationWindow(window, w, h, translucent = true)
                                    }
                                }
                                val hwWv = createConfiguredWebView(presentationWebViewContext(pres), software = false)
                                hwWvHolder.set(hwWv)
                                presentationRef.set(pres)
                                wv = try {
                                    pres.show()
                                    usingPresentation = true
                                    hwWv
                                } catch (_: Throwable) {
                                    useBitmapAlphaOverlay = true
                                    runCatching { pres.dismiss() }
                                    presentationRef.set(null)
                                    runCatching { hwWv.destroy() }
                                    runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                                    disableAtlasLayout()
                                    createConfiguredWebView(create160DpiContext(ctx), software = true).also { swWv ->
                                        layoutSoftwareWebView(swWv, renderW, renderH)
                                    }
                                }
                            } else {
                                vd?.release()
                                disableAtlasLayout()
                                useBitmapAlphaOverlay = true
                                wv = createConfiguredWebView(create160DpiContext(ctx), software = true).also { swWv ->
                                    layoutSoftwareWebView(swWv, renderW, renderH)
                                }
                            }
                            webViewRef.set(wv)

                            if (usingPresentation) {
                                deferredLoad = true
                                awaitPresentationLayoutThen(
                                    wv = wv,
                                    targetW = w,
                                    targetH = h,
                                    mainHandler = mainHandler,
                                    callbackToken = callbackToken,
                                    isDisposed = { released.get() },
                                ) {
                                    loadInitialDocument(wv)
                                }
                            } else {
                                loadInitialDocument(wv)
                            }
                        } catch (t: Throwable) {
                            loadError.set(t)
                            signalReady()
                            if (!deferredLoad) setupLatch.countDown()
                        }
                    }

                    setupLatch.await(5, TimeUnit.SECONDS)

                    // Step 2 (one-time per process): Execute 1ms GPU alpha self-probe on the GL thread
                    if (needsAlphaProbe.get() && loadError.get() == null && !released.get()) {
                        probePageLatch.await(1000, TimeUnit.MILLISECONDS)
                        postMainDelayed(0L) { runCatching { webViewRef.get()?.invalidate() } }
                        val probeDeadlineMs = android.os.SystemClock.uptimeMillis() + 800L
                        var nudgedProbe = false
                        synchronized(frameLock) {
                            while (!frameAvailable.get() && !released.get() && !renderProcessDead.get()) {
                                val rem = probeDeadlineMs - android.os.SystemClock.uptimeMillis()
                                if (rem <= 0L) break
                                if (!nudgedProbe && rem <= 700L) {
                                    nudgedProbe = true
                                    postMainDelayed(0L) { runCatching { webViewRef.get()?.invalidate() } }
                                }
                                frameLock.wait(minOf(rem, 50L))
                            }
                        }
                        val gotFrame = frameAvailable.getAndSet(false)
                        val supportsAlpha = if (gotFrame) {
                            runCatching {
                                surfaceTexture.updateTexImage()
                                surfaceTexture.getTransformMatrix(stMatrix)
                                probeOesAlphaTransparent()
                            }.getOrDefault(false)
                        } else {
                            false
                        }
                        // Only permanently cache when a real OES frame arrived; never let a one-off
                        // cold-start timeout lock the entire process onto CPU software bitmaps.
                        if (gotFrame) {
                            StudioWebViewRuntime.cachedVirtualDisplayPreservesAlpha = supportsAlpha
                        }
                        probePhase.set(false)

                        val loadActualLatch = CountDownLatch(1)
                        postMainDelayed(0L) {
                            try {
                                val targetWv = if (!supportsAlpha) {
                                    // OEM SurfaceFlinger forces opaque VirtualDisplay -> safe Software Bitmap fallback
                                    useBitmapAlphaOverlay = true
                                    disableAtlasLayout()
                                    runCatching { presentationRef.getAndSet(null)?.dismiss() }
                                    runCatching { webViewRef.getAndSet(null)?.let { it.stopLoading(); it.onPause(); it.destroy() } }
                                    runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                                    createConfiguredWebView(create160DpiContext(ctx), software = true).also { swWv ->
                                        layoutSoftwareWebView(swWv, renderW, renderH)
                                        webViewRef.set(swWv)
                                    }
                                } else {
                                    webViewRef.get()
                                }
                                if (targetWv != null) {
                                    loadRenderedDocument(targetWv)
                                } else {
                                    signalReady()
                                }
                            } catch (t: Throwable) {
                                loadError.set(t)
                                signalReady()
                            } finally {
                                loadActualLatch.countDown()
                            }
                        }
                        loadActualLatch.await(5, TimeUnit.SECONDS)
                    }

                    val loaded = readyLatch.await(15, TimeUnit.SECONDS)
                    if (!loaded) {
                        releaseWebViewOnMain()
                        throw VideoFrameProcessingException("WebViewOesCompositeEffect init timed out (15s)")
                    }
                    loadError.get()?.let { err ->
                        releaseWebViewOnMain()
                        throw VideoFrameProcessingException("WebViewOesCompositeEffect init failed: ${err.message}", err)
                    }
                    if (!atlasLayout.isTiled) {
                        waitJsFrame(timeOffsetMs)
                        lastSeekMs = timeOffsetMs
                        if (staticSinglePaint) {
                            staticPainted = true
                        }
                    }
                }

                private fun releaseWebViewOnMain() {
                    released.set(true)
                    synchronized(frameLock) { frameLock.notifyAll() }
                    mainHandler.removeCallbacksAndMessages(callbackToken)
                    val releaseLatch = CountDownLatch(1)
                    mainHandler.post {
                        runCatching { presentationRef.getAndSet(null)?.dismiss() }
                        runCatching {
                            webViewRef.getAndSet(null)?.let { wv ->
                                wv.stopLoading()
                                wv.onPause()
                                wv.destroy()
                            }
                        }
                        runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                        synchronized(bitmapLock) {
                            runCatching { overlayBitmap?.recycle() }
                            overlayBitmap = null
                            overlayBitmapMaxW = 0
                            overlayBitmapMaxH = 0
                        }
                        releaseLatch.countDown()
                    }
                    releaseLatch.await(1500, TimeUnit.MILLISECONDS)
                }

                private fun paintWebViewToBitmap(wv: WebView, bandTop: Int, bandBottom: Int) {
                    val safeTop = bandTop.coerceIn(0, (renderH - 1).coerceAtLeast(0))
                    val safeBottom = bandBottom.coerceIn(safeTop + 1, renderH)
                    val bandH = safeBottom - safeTop
                    synchronized(bitmapLock) {
                        val bmp = ensureOverlayBitmapLocked(renderW, renderH, bandH)
                        if (transparentBackground) {
                            bmp.eraseColor(Color.TRANSPARENT)
                        } else {
                            bmp.eraseColor(bgColorArgb)
                        }
                        val canvas = Canvas(bmp)
                        if (safeTop > 0) {
                            canvas.translate(0f, -safeTop.toFloat())
                        }
                        wv.draw(canvas)
                        dirtyUploadTop = safeTop
                        dirtyUploadHeight = bandH
                        bitmapDirty = true
                    }
                }

                private fun uploadBitmapTo2dTextureIfDirty() {
                    synchronized(bitmapLock) {
                        if (!bitmapDirty) return
                        val bmp = overlayBitmap ?: return
                        if (bmp.isRecycled) return
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlay2dTexId)
                        if (overlayTexUploadedW == renderW && overlayTexUploadedH == renderH) {
                            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, dirtyUploadTop, bmp)
                        } else {
                            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                            overlayTexUploadedW = bmp.width
                            overlayTexUploadedH = bmp.height
                        }
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                        bitmapDirty = false
                    }
                }

                private fun nextAtlasBatchSeq(): Int {
                    atlasBatchSeq = (atlasBatchSeq + 1) and 0xFFFFFF
                    if (atlasBatchSeq == 0) atlasBatchSeq = 1
                    return atlasBatchSeq
                }

                private fun ensureStampVerifier(batchSize: Int): Boolean {
                    val safeCount = batchSize.coerceIn(1, 9)
                    if (stampFboId != 0 && stampTexId != 0 && stampProgram != null && stampTexW == safeCount) {
                        return true
                    }
                    releaseStampVerifier()
                    val texIds = IntArray(1)
                    val fboIds = IntArray(1)
                    GLES20.glGenTextures(1, texIds, 0)
                    GLES20.glGenFramebuffers(1, fboIds, 0)
                    if (texIds[0] == 0 || fboIds[0] == 0) {
                        if (texIds[0] != 0) GLES20.glDeleteTextures(1, texIds, 0)
                        if (fboIds[0] != 0) GLES20.glDeleteFramebuffers(1, fboIds, 0)
                        return false
                    }
                    val prevFbo = IntArray(1)
                    GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0])
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexImage2D(
                        GLES20.GL_TEXTURE_2D,
                        0,
                        GLES20.GL_RGBA,
                        safeCount,
                        1,
                        0,
                        GLES20.GL_RGBA,
                        GLES20.GL_UNSIGNED_BYTE,
                        null,
                    )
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
                    val prog = runCatching {
                        GlProgram(StudioGlShaders.VERTEX_SHADER, StudioGlShaders.OES_STAMP_READ_FRAG_SHADER).apply {
                            setBufferAttribute(
                                "aFramePosition",
                                GlUtil.getNormalizedCoordinateBounds(),
                                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                            )
                            val fallbackUv = StudioTileAtlas.computeTileStampUv(atlasLayout, 0)
                            for (i in 0 until 9) {
                                val uv = if (i < safeCount) {
                                    StudioTileAtlas.computeTileStampUv(atlasLayout, i)
                                } else {
                                    fallbackUv
                                }
                                setFloatsUniform("uStampUv$i", uv)
                            }
                        }
                    }.getOrNull()
                    if (prog == null) {
                        GLES20.glDeleteTextures(1, texIds, 0)
                        GLES20.glDeleteFramebuffers(1, fboIds, 0)
                        return false
                    }
                    stampFboId = fboIds[0]
                    stampTexId = texIds[0]
                    stampTexW = safeCount
                    stampProgram = prog
                    stampReadBuf = ByteBuffer.allocateDirect(safeCount * 4).order(ByteOrder.nativeOrder())
                    stampReadBytes = ByteArray(safeCount * 4)
                    return true
                }

                private fun releaseStampVerifier() {
                    runCatching { stampProgram?.delete() }
                    stampProgram = null
                    if (stampFboId != 0) {
                        runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(stampFboId), 0) }
                        stampFboId = 0
                    }
                    if (stampTexId != 0) {
                        runCatching { GLES20.glDeleteTextures(1, intArrayOf(stampTexId), 0) }
                        stampTexId = 0
                    }
                    stampTexW = 0
                    stampReadBuf = null
                    stampReadBytes = ByteArray(0)
                }

                /**
                 * Reads each tile's 4px bottom verification stamp into a persistent `batchSize x 1`
                 * FBO (16–36 bytes total) in a single `glReadPixels` call and checks every tile's
                 * RGB sequence color against [expectedSeq].
                 */
                private fun verifyAllTileStamps(expectedSeq: Int): Boolean {
                    if (expectedSeq <= 0 || !atlasLayout.isTiled || atlasLayout.effectiveStampH <= 0) {
                        return true
                    }
                    val count = atlasLayout.batchSize
                    if (!ensureStampVerifier(count)) return false
                    val prog = stampProgram ?: return false
                    val buf = stampReadBuf ?: return false
                    val prevBlend = GLES20.glIsEnabled(GLES20.GL_BLEND)
                    GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, stampPrevFbo, 0)
                    GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, stampPrevViewport, 0)
                    return try {
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, stampFboId)
                        GLES20.glDisable(GLES20.GL_BLEND)
                        GLES20.glViewport(0, 0, count, 1)
                        prog.use()
                        prog.setSamplerTexIdUniform("uOverlaySampler", oesTexId, 0)
                        prog.setFloatsUniform("uOverlayMatrix", stMatrix)
                        prog.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        buf.rewind()
                        GLES20.glReadPixels(0, 0, count, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                        buf.rewind()
                        buf.get(stampReadBytes)
                        var allMatch = true
                        for (i in 0 until count) {
                            if (!StudioTileAtlas.matchesStampRgba(stampReadBytes, i * 4, expectedSeq, i)) {
                                allMatch = false
                                break
                            }
                        }
                        allMatch
                    } catch (_: Throwable) {
                        false
                    } finally {
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, stampPrevFbo[0])
                        GLES20.glViewport(stampPrevViewport[0], stampPrevViewport[1], stampPrevViewport[2], stampPrevViewport[3])
                        if (prevBlend) GLES20.glEnable(GLES20.GL_BLEND) else GLES20.glDisable(GLES20.GL_BLEND)
                    }
                }

                private fun clearPrefetch() {
                    activePrefetch = null
                }

                /**
                 * Waits for Chromium's LayerTreeHost to finish TileManager GPU rasterization and
                 * activate the pending tree across all same-origin tile iframes before latching
                 * SurfaceTexture. Prevents half-rastered tile cuts (checkerboarded photos) and
                 * mixed old/new scene tiles that would otherwise slip past the SolidColorDrawQuad
                 * verification stamp. Intentionally omits wv.invalidate() to avoid premature draws.
                 */
                private fun awaitAtlasVisualStateCommit(wv: WebView, onDone: (timedOut: Boolean) -> Unit) {
                    if (released.get() || renderProcessDead.get()) {
                        onDone(false)
                        return
                    }
                    val completed = AtomicBoolean(false)
                    fun finish(timedOut: Boolean) {
                        if (completed.compareAndSet(false, true)) {
                            onDone(timedOut)
                        }
                    }
                    val timeoutMs = StudioTileAtlas.computeVisualStateTimeoutMs(batchDurationEmaMs)
                    // Wait past typical heavy photo-batch raster (100-250ms) before nudging
                    // Choreographer so we never yank a half-rastered frame mid-commit, while still
                    // waking genuinely stalled idle VirtualDisplay draws well before timeoutMs.
                    val gentleNudgeMs = (timeoutMs / 2L).coerceIn(250L, 600L)
                    postMainDelayed(gentleNudgeMs) {
                        if (!completed.get() && !released.get() && !renderProcessDead.get()) {
                            runCatching { wv.postInvalidateOnAnimation() }
                        }
                    }
                    postMainDelayed(timeoutMs) { finish(true) }
                    try {
                        wv.postVisualStateCallback(
                            visualStateSeq.incrementAndGet(),
                            object : WebView.VisualStateCallback() {
                                override fun onComplete(requestId: Long) {
                                    finish(false)
                                }
                            },
                        )
                    } catch (_: Throwable) {
                        finish(false)
                    }
                }

                /**
                 * Depth-1 batch prefetch: after latching the current batch frame we issue the next
                 * batch's JS seek with a fresh monotonic [atlasBatchSeq] while the GL thread draws
                 * the current batch's tiles from the already-latched OES texture. Each prefetch owns
                 * an isolated [PrefetchJob] so a late callback after timeout/clear can never corrupt
                 * subsequent batches.
                 */
                private fun kickBatchPrefetch(nextStart: Int) {
                    if (!atlasLayout.isTiled || useBitmapAlphaOverlay || staticSinglePaint) return
                    if (released.get() || renderProcessDead.get()) return
                    if (effectiveTotalFrames > 0 && nextStart >= effectiveTotalFrames) return
                    if (activePrefetch != null) return
                    val wv = webViewRef.get() ?: return
                    val seq = nextAtlasBatchSeq()
                    val job = PrefetchJob(batchStart = nextStart, seq = seq)
                    activePrefetch = job
                    val arrLit = (0 until atlasLayout.batchSize).joinToString(",") { i ->
                        String.format(
                            java.util.Locale.US,
                            "%.3f",
                            StudioTileAtlas.frameTimeMs(nextStart + i, safeFps, timeOffsetMs),
                        )
                    }
                    postMainDelayed(0L) {
                        if (released.get() || renderProcessDead.get()) {
                            job.error.set(IllegalStateException("released"))
                            job.latch.countDown()
                            return@postMainDelayed
                        }
                        val js = "(function(){return window.__piStudioSeekBatch?window.__piStudioSeekBatch([$arrLit], false, $seq):'0';})()"
                        wv.evaluateJavascript(js) { rawRes ->
                            if (released.get() || renderProcessDead.get()) {
                                job.error.set(IllegalStateException("released"))
                                job.latch.countDown()
                                return@evaluateJavascript
                            }
                            val directive = parseSeekFrameDirective(rawRes, renderH)
                            val cleaned = rawRes?.trim()?.removeSurrounding("\"").orEmpty()
                            val status = directive.statusCode
                            if (status == 0) {
                                job.error.set(IllegalStateException("Atlas prefetch seek failed: ${cleaned.ifBlank { "0" }}"))
                                job.latch.countDown()
                                return@evaluateJavascript
                            }
                            job.videoFx.set(directive.videoBatchPayload?.split(';') ?: emptyList())
                            if (status == 3) {
                                job.unchanged.set(true)
                                job.latch.countDown()
                                return@evaluateJavascript
                            }
                            if (status != 2) {
                                awaitAtlasVisualStateCommit(wv) { timedOut ->
                                    if (timedOut) job.visualStateTimedOut.set(true)
                                    job.latch.countDown()
                                }
                                return@evaluateJavascript
                            }
                            var tries = 0
                            fun pollAsync() {
                                if (released.get() || renderProcessDead.get()) {
                                    job.error.set(IllegalStateException("released"))
                                    job.latch.countDown()
                                    return
                                }
                                if (tries >= 1250) {
                                    job.error.set(IllegalStateException("Atlas prefetch async seek timed out"))
                                    job.latch.countDown()
                                    return
                                }
                                tries++
                                val pollJs = "(function(){if(window.__piStudioSeekPending!==0)return '0';var b=window.__piStudioReadBatchVideoFx?window.__piStudioReadBatchVideoFx():'';return b?('1|VB:'+b):'1';})()"
                                wv.evaluateJavascript(pollJs) { doneStr ->
                                    val cleanedDone = doneStr?.trim()?.removeSurrounding("\"").orEmpty()
                                    if (cleanedDone == "1" || cleanedDone.startsWith("1|")) {
                                        val doneDir = parseSeekFrameDirective(doneStr, renderH)
                                        if (doneDir.videoBatchPayload != null) {
                                            job.videoFx.set(doneDir.videoBatchPayload.split(';'))
                                        }
                                        awaitAtlasVisualStateCommit(wv) { timedOut ->
                                            if (timedOut) job.visualStateTimedOut.set(true)
                                            job.latch.countDown()
                                        }
                                    } else {
                                        postMainDelayed(4L) { pollAsync() }
                                    }
                                }
                            }
                            postMainDelayed(2L) { pollAsync() }
                        }
                    }
                }

                private fun awaitBatchPrefetchOrFallback(batchStart: Int): Boolean {
                    val job = activePrefetch ?: return false
                    activePrefetch = null
                    if (job.batchStart != batchStart) {
                        runCatching { job.latch.await(3, TimeUnit.SECONDS) }
                        return false
                    }
                    val completed = job.latch.await(6, TimeUnit.SECONDS)
                    if (!completed || job.error.get() != null) return false
                    batchVideoFx = job.videoFx.get()
                    if (!job.unchanged.get()) {
                        if (!awaitAtlasBatchSeq(job.seq, 5000L)) return false
                        if (!job.visualStateTimedOut.get()) {
                            val elapsedMs = (android.os.SystemClock.uptimeMillis() - job.startedAtMs).coerceAtLeast(1L)
                            batchDurationEmaMs = StudioTileAtlas.updateBatchDurationEmaMs(batchDurationEmaMs, elapsedMs)
                        }
                    }
                    return true
                }

                /**
                 * Waits for an OES frame whose per-tile bottom verification stamps ALL match
                 * [expectedSeq]. Stale leftover frames from prior batches or partial commits are
                 * rejected deterministically in GPU readback (~16–36 bytes). Staged recovery
                 * nudges HWUI at 120ms and re-applies the stamp + invalidate at 600ms.
                 */
                private fun awaitAtlasBatchSeq(expectedSeq: Int, timeoutMs: Long): Boolean {
                    val startMs = android.os.SystemClock.uptimeMillis()
                    val deadlineMs = startMs + timeoutMs
                    val (invalidateThresholdMs, forceStampThresholdMs) =
                        StudioTileAtlas.computeAtlasNudgeThresholdsMs(batchDurationEmaMs)
                    var nudgedInvalidate = false
                    var nudgedForceStamp = false
                    while (!released.get() && !renderProcessDead.get()) {
                        var toDrain = 0
                        synchronized(frameLock) {
                            if (frameAvailable.get()) {
                                frameAvailable.set(false)
                                toDrain = pendingFrameCount.getAndSet(0).coerceIn(1, 6)
                            }
                        }
                        if (toDrain > 0) {
                            var latched = false
                            for (step in 0 until toDrain) {
                                val stepOk = runCatching {
                                    surfaceTexture.updateTexImage()
                                    surfaceTexture.getTransformMatrix(stMatrix)
                                }.isSuccess
                                if (stepOk) latched = true
                            }
                            if (latched && verifyAllTileStamps(expectedSeq)) {
                                hasRenderedOverlayFrame = true
                                return true
                            }
                            if (frameAvailable.get()) continue
                        }
                        val nowMs = android.os.SystemClock.uptimeMillis()
                        val remaining = deadlineMs - nowMs
                        if (remaining <= 0L) return false
                        val elapsed = nowMs - startMs
                        if (!nudgedInvalidate && elapsed >= invalidateThresholdMs) {
                            nudgedInvalidate = true
                            postMainDelayed(0L) { runCatching { webViewRef.get()?.invalidate() } }
                        } else if (!nudgedForceStamp && elapsed >= forceStampThresholdMs) {
                            nudgedForceStamp = true
                            postMainDelayed(0L) {
                                runCatching {
                                    webViewRef.get()?.let { wv ->
                                        wv.evaluateJavascript(
                                            "window.__piStudioForceStampRepaint&&window.__piStudioForceStampRepaint($expectedSeq);",
                                            null,
                                        )
                                        wv.invalidate()
                                    }
                                }
                            }
                        }
                        synchronized(frameLock) {
                            if (!frameAvailable.get()) {
                                runCatching { frameLock.wait(minOf(remaining, 8L)) }
                            }
                        }
                    }
                    return false
                }

                private fun waitJsBatch(
                    batchStartFrame: Int,
                    batchCount: Int,
                    forceRepaint: Boolean = false,
                    verifyTimeoutMs: Long = 1500L,
                ) {
                    if (released.get()) return
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited during atlas batch seek")
                    }
                    val wv = webViewRef.get()
                        ?: throw VideoFrameProcessingException("WebView unavailable during atlas batch seek")
                    val jsLatch = CountDownLatch(1)
                    val unchangedRef = AtomicBoolean(false)
                    val visualStateTimedOutRef = AtomicBoolean(false)
                    val frameError = AtomicReference<Throwable?>(null)
                    val batchVideoFxRef = AtomicReference<List<String>>(emptyList())
                    val batchStartMs = android.os.SystemClock.uptimeMillis()
                    val seq = nextAtlasBatchSeq()
                    val arrLit = (0 until batchCount).joinToString(",") { i ->
                        String.format(
                            java.util.Locale.US,
                            "%.3f",
                            StudioTileAtlas.frameTimeMs(batchStartFrame + i, safeFps, timeOffsetMs),
                        )
                    }
                    postMainDelayed(0L) {
                        if (renderProcessDead.get() || released.get()) {
                            if (renderProcessDead.get()) {
                                frameError.compareAndSet(null, IllegalStateException("WebView render process exited during atlas batch seek"))
                            }
                            jsLatch.countDown()
                            return@postMainDelayed
                        }
                        val forceRepaintLit = if (forceRepaint || !hasRenderedOverlayFrame) "true" else "false"
                        val js = "(function(){return window.__piStudioSeekBatch?window.__piStudioSeekBatch([$arrLit], $forceRepaintLit, $seq):'1';})()"
                        wv.evaluateJavascript(js) { rawRes ->
                            val directive = parseSeekFrameDirective(rawRes, renderH)
                            val cleaned = rawRes?.trim()?.removeSurrounding("\"").orEmpty()
                            val status = directive.statusCode
                            batchVideoFxRef.set(directive.videoBatchPayload?.split(';') ?: emptyList())
                            if (status == 0) {
                                frameError.compareAndSet(
                                    null,
                                    IllegalStateException("Atlas batch seek failed: ${cleaned.ifBlank { "0" }}"),
                                )
                                jsLatch.countDown()
                                return@evaluateJavascript
                            }
                            if (status == 3 && hasRenderedOverlayFrame) {
                                unchangedRef.set(true)
                                jsLatch.countDown()
                                return@evaluateJavascript
                            }
                            if (status != 2) {
                                awaitAtlasVisualStateCommit(wv) { timedOut ->
                                    if (timedOut) visualStateTimedOutRef.set(true)
                                    jsLatch.countDown()
                                }
                                return@evaluateJavascript
                            }
                            var tries = 0
                            fun pollAsync() {
                                if (released.get() || renderProcessDead.get()) {
                                    if (renderProcessDead.get()) {
                                        frameError.compareAndSet(null, IllegalStateException("WebView render process exited during atlas async seek"))
                                    }
                                    jsLatch.countDown()
                                    return
                                }
                                if (tries >= 1250) {
                                    frameError.compareAndSet(
                                        null,
                                        IllegalStateException("Atlas async hf-seek waitUntil() timed out after 5s"),
                                    )
                                    jsLatch.countDown()
                                    return
                                }
                                tries++
                                val pollJs = "(function(){if(window.__piStudioSeekPending!==0)return '0';var b=window.__piStudioReadBatchVideoFx?window.__piStudioReadBatchVideoFx():'';return b?('1|VB:'+b):'1';})()"
                                wv.evaluateJavascript(pollJs) { doneStr ->
                                    val cleanedDone = doneStr?.trim()?.removeSurrounding("\"").orEmpty()
                                    if (cleanedDone == "1" || cleanedDone.startsWith("1|")) {
                                        val doneDir = parseSeekFrameDirective(doneStr, renderH)
                                        if (doneDir.videoBatchPayload != null) {
                                            batchVideoFxRef.set(doneDir.videoBatchPayload.split(';'))
                                        }
                                        awaitAtlasVisualStateCommit(wv) { timedOut ->
                                            if (timedOut) visualStateTimedOutRef.set(true)
                                            jsLatch.countDown()
                                        }
                                    } else {
                                        postMainDelayed(4L) { pollAsync() }
                                    }
                                }
                            }
                            postMainDelayed(2L) { pollAsync() }
                        }
                    }
                    val jsCompleted = jsLatch.await(6000, TimeUnit.MILLISECONDS)
                    if (released.get()) return
                    frameError.get()?.let { err ->
                        throw VideoFrameProcessingException("WebView atlas batch seek failed: ${err.message}", err)
                    }
                    if (!jsCompleted) {
                        throw VideoFrameProcessingException("WebView atlas batch seek timed out after 6s")
                    }
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited after atlas batch seek")
                    }
                    batchVideoFx = batchVideoFxRef.get()
                    if (!unchangedRef.get()) {
                        if (!awaitAtlasBatchSeq(seq, verifyTimeoutMs)) {
                            throw VideoFrameProcessingException("WebView atlas batch produced no verified frame for seq=$seq")
                        }
                        if (!visualStateTimedOutRef.get()) {
                            val elapsedMs = (android.os.SystemClock.uptimeMillis() - batchStartMs).coerceAtLeast(1L)
                            batchDurationEmaMs = StudioTileAtlas.updateBatchDurationEmaMs(batchDurationEmaMs, elapsedMs)
                        }
                    }
                }

                private fun waitJsFrame(targetMs: Long) {
                    if (released.get()) return
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited during frame seek at ${targetMs}ms")
                    }
                    val wv = webViewRef.get()
                        ?: throw VideoFrameProcessingException("WebView unavailable during frame seek at ${targetMs}ms")
                    val jsLatch = CountDownLatch(1)
                    val unchangedRef = AtomicBoolean(false)
                    val frameError = AtomicReference<Throwable?>(null)
                    val videoFxRef = AtomicReference<String>("")
                    if (!useBitmapAlphaOverlay) {
                        // Drain all queued stale OES frames on the GL thread BEFORE issuing next seek
                        var staleCount = 0
                        synchronized(frameLock) {
                            if (frameAvailable.getAndSet(false) || pendingFrameCount.get() > 0) {
                                staleCount = pendingFrameCount.getAndSet(0).coerceIn(1, 6)
                            }
                        }
                        repeat(staleCount) {
                            runCatching { surfaceTexture.updateTexImage() }
                        }
                    }
                    postMainDelayed(0L) {
                        if (renderProcessDead.get() || released.get()) {
                            if (renderProcessDead.get()) {
                                frameError.compareAndSet(null, IllegalStateException("WebView render process exited at ${targetMs}ms"))
                            }
                            jsLatch.countDown()
                            return@postMainDelayed
                        }
                        val js = "window.__piStudioSeek ? window.__piStudioSeek($targetMs) : '1';"
                        wv.evaluateJavascript(js) { rawRes ->
                            val directive = parseSeekFrameDirective(rawRes, renderH)
                            videoFxRef.set(directive.videoPayload ?: directive.videoBatchPayload?.substringBefore(';').orEmpty())
                            if (directive.statusCode == 3 && hasRenderedOverlayFrame && (overlayTexUploadedW > 0 || !useBitmapAlphaOverlay)) {
                                // Overlay DOM/animations did not change since previous frame — zero-cost GPU reuse!
                                unchangedRef.set(true)
                                jsLatch.countDown()
                                return@evaluateJavascript
                            }
                            val hasAsyncWork = directive.statusCode == 2
                            fun finishRenderTick(useFullBand: Boolean) {
                                if (released.get() || renderProcessDead.get()) {
                                    if (renderProcessDead.get()) {
                                        frameError.compareAndSet(null, IllegalStateException("WebView render process exited at ${targetMs}ms"))
                                    }
                                    jsLatch.countDown()
                                    return
                                }
                                if (useBitmapAlphaOverlay) {
                                    val firstUpload = overlayTexUploadedW != renderW || overlayTexUploadedH != renderH
                                    if (firstUpload || useFullBand) {
                                        runCatching { paintWebViewToBitmap(wv, 0, renderH) }
                                        lastVisibleBandTop = 0
                                        lastVisibleBandBottom = renderH
                                    } else {
                                        val dirty = computeDirtyVerticalBand(
                                            prevTop = lastVisibleBandTop,
                                            prevBottom = lastVisibleBandBottom,
                                            currTop = directive.bandTop,
                                            currBottom = directive.bandBottom,
                                            totalHeight = renderH,
                                        )
                                        lastVisibleBandTop = directive.bandTop
                                        lastVisibleBandBottom = directive.bandBottom
                                        if (dirty[1] > dirty[0]) {
                                            runCatching { paintWebViewToBitmap(wv, dirty[0], dirty[1]) }
                                        }
                                    }
                                    hasRenderedOverlayFrame = true
                                    jsLatch.countDown()
                                } else {
                                    // Hardware VirtualDisplay: trigger HWUI draw immediately so the
                                    // newly committed frame reaches SurfaceTexture on the next VSync
                                    // (invalidate BEFORE postVisualStateCallback: 1 VSync per frame).
                                    val committed = AtomicBoolean(false)
                                    fun onCommitted() {
                                        if (committed.compareAndSet(false, true)) {
                                            jsLatch.countDown()
                                        }
                                    }
                                    runCatching { wv.invalidate() }
                                    postMainDelayed(150L) { onCommitted() }
                                    try {
                                        wv.postVisualStateCallback(
                                            visualStateSeq.incrementAndGet(),
                                            object : WebView.VisualStateCallback() {
                                                override fun onComplete(requestId: Long) {
                                                    onCommitted()
                                                }
                                            },
                                        )
                                    } catch (_: Throwable) {
                                        onCommitted()
                                    }
                                }
                            }
                            if (!hasAsyncWork) {
                                finishRenderTick(useFullBand = false)
                            } else {
                                var tries = 0
                                fun pollAsync() {
                                    if (released.get() || renderProcessDead.get()) {
                                        if (renderProcessDead.get()) {
                                            frameError.compareAndSet(null, IllegalStateException("WebView render process exited during async seek at ${targetMs}ms"))
                                        }
                                        jsLatch.countDown()
                                        return
                                    }
                                    if (tries >= 500) {
                                        frameError.compareAndSet(
                                            null,
                                            IllegalStateException("Async hf-seek waitUntil() timed out after 5s at ${targetMs}ms"),
                                        )
                                        jsLatch.countDown()
                                        return
                                    }
                                    tries++
                                    val pollJs = "(function(){if(window.__piStudioSeekPending!==0)return '0';var p=window.__piExtractVideoGpuState?window.__piExtractVideoGpuState():'';return p?('1|V:'+p):'1';})()"
                                    wv.evaluateJavascript(pollJs) { doneStr ->
                                        val cleanedDone = doneStr?.trim()?.removeSurrounding("\"").orEmpty()
                                        if (cleanedDone == "1" || cleanedDone.startsWith("1|")) {
                                            val doneDir = parseSeekFrameDirective(doneStr, renderH)
                                            if (doneDir.videoPayload != null) {
                                                videoFxRef.set(doneDir.videoPayload)
                                            }
                                            finishRenderTick(useFullBand = true)
                                        } else {
                                            postMainDelayed(4L) { pollAsync() }
                                        }
                                    }
                                }
                                postMainDelayed(2L) { pollAsync() }
                            }
                        }
                    }
                    val jsCompleted = jsLatch.await(6000, TimeUnit.MILLISECONDS)
                    if (released.get()) return
                    frameError.get()?.let { err ->
                        throw VideoFrameProcessingException("WebView frame seek failed at ${targetMs}ms: ${err.message}", err)
                    }
                    if (!jsCompleted) {
                        throw VideoFrameProcessingException("WebView frame seek timed out after 6s at ${targetMs}ms")
                    }
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited after frame seek at ${targetMs}ms")
                    }
                    currentVideoFx = videoFxRef.get()
                    if (useBitmapAlphaOverlay) {
                        uploadBitmapTo2dTextureIfDirty()
                    } else if (!unchangedRef.get()) {
                        var toDrain = 1
                        synchronized(frameLock) {
                            if (!frameAvailable.get()) {
                                // Wakes immediately (2-15ms) via SurfaceTexture.onFrameAvailable;
                                // 200ms ceiling prevents heavy blur/SVG frames from grabbing stale textures.
                                frameLock.wait(if (!hasRenderedOverlayFrame) 1500 else 200)
                            }
                            frameAvailable.set(false)
                            toDrain = pendingFrameCount.getAndSet(0).coerceIn(1, 6)
                        }
                        repeat(toDrain) {
                            runCatching { surfaceTexture.updateTexImage() }
                        }
                        runCatching { surfaceTexture.getTransformMatrix(stMatrix) }
                        hasRenderedOverlayFrame = true
                    }
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    val localMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
                    val globalMs = localMs + timeOffsetMs
                    val atlasActive = atlasLayout.isTiled && !useBitmapAlphaOverlay && !staticSinglePaint
                    var frameFxPayload = ""
                    if (atlasActive) {
                        val frameIndex = kotlin.math.round(
                            (presentationTimeUs.toDouble() / 1_000_000.0) * safeFps.toDouble(),
                        ).toInt().coerceAtLeast(0)
                        val batchStart = (frameIndex / atlasLayout.batchSize) * atlasLayout.batchSize
                        if (batchStart != loadedBatchStartFrame) {
                            // Never silently degrade the atlas permanently: retry the same batch with
                            // a fresh seq + forced repaint and progressively longer verify timeouts.
                            var loaded = false
                            var lastErr: Throwable? = null
                            for (attempt in atlasBatchRetryTimeouts.indices) {
                                if (released.get() || renderProcessDead.get()) break
                                try {
                                    val usedPrefetch = attempt == 0 && awaitBatchPrefetchOrFallback(batchStart)
                                    if (!usedPrefetch) {
                                        waitJsBatch(
                                            batchStartFrame = batchStart,
                                            batchCount = atlasLayout.batchSize,
                                            forceRepaint = attempt > 0,
                                            verifyTimeoutMs = atlasBatchRetryTimeouts[attempt],
                                        )
                                    }
                                    loaded = true
                                    break
                                } catch (t: Throwable) {
                                    lastErr = t
                                    clearPrefetch()
                                }
                            }
                            if (!loaded) {
                                throw VideoFrameProcessingException(
                                    "WebView atlas batch $batchStart failed after ${atlasBatchRetryTimeouts.size} attempts",
                                    lastErr ?: IllegalStateException("WebView atlas batch failed"),
                                )
                            }
                            loadedBatchStartFrame = batchStart
                            kickBatchPrefetch(batchStart + atlasLayout.batchSize)
                        }
                        frameFxPayload = batchVideoFx.getOrNull(frameIndex - batchStart).orEmpty()
                        val tileIdx = (frameIndex - batchStart).coerceIn(0, tileUvTable.lastIndex)
                        currentTileBounds = tileUvTable[tileIdx]
                    } else {
                        currentTileBounds = if (atlasLayout.isTiled) {
                            tileUvTable[0]
                        } else {
                            fullTileBounds
                        }
                        if (staticSinglePaint) {
                            if (!staticPainted) {
                                waitJsFrame(globalMs)
                                staticPainted = true
                            }
                        } else if (globalMs != lastSeekMs) {
                            waitJsFrame(globalMs)
                            lastSeekMs = globalMs
                        }
                        frameFxPayload = currentVideoFx
                    }

                    var alpha = 1f
                    if (staticSinglePaint) {
                        if (staticFadeInMs > 0L && localMs < staticFadeInMs) {
                            alpha *= (localMs.toFloat() / staticFadeInMs.toFloat()).coerceIn(0f, 1f)
                        }
                        if (staticFadeOutMs > 0L && durationMs > 0L && localMs > (durationMs - staticFadeOutMs)) {
                            alpha *= ((durationMs - localMs).toFloat() / staticFadeOutMs.toFloat()).coerceIn(0f, 1f)
                        }
                    }

                    try {
                        val fxRefH = if (usingScaledIframeHost) authoredHeight.coerceAtLeast(1) else renderH.coerceAtLeast(1)
                        val vidState = if (!applyVideoDomFx || frameFxPayload.isEmpty()) {
                            StudioVideoDomBridge.VideoGpuTransformState.IDENTITY
                        } else {
                            if (frameFxPayload != cachedFxPayload) {
                                StudioVideoDomBridge.parseVideoTransformPayloadInto(frameFxPayload, fxRefH, vidFxState)
                                cachedFxPayload = frameFxPayload
                            }
                            vidFxState
                        }
                        val safeW = renderW.coerceAtLeast(1).toFloat()
                        val safeH = renderH.coerceAtLeast(1).toFloat()
                        val vidActive = vidState.hasTransformOrClip || vidState.hasColorFilter
                        val effectiveTexId = if (vidState.blurPx >= 0.25f && (vidActive || transparentBackground || alpha < 0.999f)) {
                            gaussianBlur.blurIfNeeded(
                                inputTexId = inputTexId,
                                srcW = inputTexW,
                                srcH = inputTexH,
                                sigmaPx = vidState.blurPx * (inputTexH.toFloat() / fxRefH.toFloat()),
                            )
                        } else {
                            inputTexId
                        }
                        val needsFullVidFx = vidActive && (
                            vidState.blendMode != 0 ||
                                vidState.maskType != StudioVideoDomBridge.MASK_NONE ||
                                vidState.shapeType != StudioVideoDomBridge.SHAPE_NONE
                            )
                        val activeProgram = when {
                            !vidActive -> passthroughProgram
                            !needsFullVidFx -> fastVidFxProgram ?: compileCompositeProgram(StudioGlShaders.OES_FAST_VIDFX_FRAG_SHADER).also {
                                fastVidFxProgram = it
                            }
                            else -> fullVidFxProgram ?: compileCompositeProgram(StudioGlShaders.OES_COMPOSITE_FRAG_SHADER).also {
                                fullVidFxProgram = it
                            }
                        }
                        activeProgram.use()
                        activeProgram.setSamplerTexIdUniform("uTexSampler", effectiveTexId, 0)
                        activeProgram.setSamplerTexIdUniform("uOverlaySampler", oesTexId, 1)
                        activeProgram.setSamplerTexIdUniform("uOverlay2dSampler", overlay2dTexId, 2)
                        activeProgram.setFloatsUniform("uOverlayMatrix", stMatrix)
                        activeProgram.setFloatsUniform("uTileBounds", currentTileBounds)
                        activeProgram.setFloatUniform("uOverlayAlpha", alpha)
                        activeProgram.setFloatUniform("uUse2dOverlay", if (useBitmapAlphaOverlay) 1f else 0f)
                        if (!vidActive) {
                            val skipBase = !transparentBackground && alpha >= 0.999f
                            activeProgram.setFloatUniform("uSkipBaseSample", if (skipBase) 1f else 0f)
                        } else {
                            texelFlagsBuf[0] = 1f / safeW
                            texelFlagsBuf[1] = 1f / safeH
                            texelFlagsBuf[2] = if (vidState.hasTransformOrClip) 1f else 0f
                            texelFlagsBuf[3] = if (vidState.hasColorFilter) 1f else 0f
                            bgMetaBuf[0] = Color.red(bgColorArgb) / 255f
                            bgMetaBuf[1] = Color.green(bgColorArgb) / 255f
                            bgMetaBuf[2] = Color.blue(bgColorArgb) / 255f
                            bgMetaBuf[3] = safeW / safeH
                            activeProgram.setFloatsUniform("uVideoTexelAndFlags", texelFlagsBuf)
                            activeProgram.setFloatsUniform("uVideoInvRow0", vidState.invRow0)
                            activeProgram.setFloatsUniform("uVideoInvRow1", vidState.invRow1)
                            activeProgram.setFloatsUniform("uVideoInvRow2", vidState.invRow2)
                            activeProgram.setFloatsUniform("uVideoClipRect", vidState.clipRect)
                            activeProgram.setFloatsUniform("uVideoClipRadii", vidState.clipRadii)
                            activeProgram.setFloatsUniform("uVideoColorRow0", vidState.colorRow0)
                            activeProgram.setFloatsUniform("uVideoColorRow1", vidState.colorRow1)
                            activeProgram.setFloatsUniform("uVideoColorRow2", vidState.colorRow2)
                            activeProgram.setFloatsUniform("uVideoBgAndMeta", bgMetaBuf)
                            if (needsFullVidFx) {
                                activeProgram.setFloatUniform("uSkipBaseSample", 0f)
                                activeProgram.setFloatsUniform("uVideoClipInv0", vidState.clipInv0)
                                activeProgram.setFloatsUniform("uVideoClipInv1", vidState.clipInv1)
                                activeProgram.setFloatsUniform("uVideoClipInv2", vidState.clipInv2)
                                activeProgram.setFloatsUniform("uVideoClipShape", vidState.clipShape)
                                activeProgram.setFloatsUniform("uVideoClipShapeRadii", vidState.clipShapeRadii)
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
                                    activeProgram.setFloatsUniform("uVideoPoly0", poly0Buf)
                                    activeProgram.setFloatsUniform("uVideoPoly1", poly1Buf)
                                    activeProgram.setFloatsUniform("uVideoPoly2", poly2Buf)
                                    activeProgram.setFloatsUniform("uVideoPoly3", poly3Buf)
                                    activeProgram.setFloatsUniform("uVideoPoly4", poly4Buf)
                                    activeProgram.setFloatsUniform("uVideoPoly5", poly5Buf)
                                    activeProgram.setFloatsUniform("uVideoPoly6", poly6Buf)
                                    activeProgram.setFloatsUniform("uVideoPoly7", poly7Buf)
                                }
                                activeProgram.setFloatsUniform("uVideoMask0", vidState.mask0)
                                activeProgram.setFloatsUniform("uVideoMask1", vidState.mask1)
                                activeProgram.setFloatsUniform("uVideoMask2", vidState.mask2)
                                activeProgram.setFloatsUniform("uVideoMaskInv0", vidState.maskInv0)
                                activeProgram.setFloatsUniform("uVideoMaskInv1", vidState.maskInv1)
                                activeProgram.setFloatsUniform("uVideoMaskInv2", vidState.maskInv2)
                            }
                        }
                        activeProgram.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        when {
                            !vidActive && !passthroughGlChecked -> {
                                GlUtil.checkGlError()
                                passthroughGlChecked = true
                            }
                            vidActive && !needsFullVidFx && !fastVidFxGlChecked -> {
                                GlUtil.checkGlError()
                                fastVidFxGlChecked = true
                            }
                            needsFullVidFx && !fullVidFxGlChecked -> {
                                GlUtil.checkGlError()
                                fullVidFxGlChecked = true
                            }
                        }
                    } catch (err: Exception) {
                        throw VideoFrameProcessingException("WebViewOesCompositeEffect draw failed: ${err.message}", err)
                    }
                }

                override fun release() {
                    super.release()
                    gaussianBlur.release()
                    releaseStampVerifier()
                    releaseWebViewOnMain()
                    runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
                    runCatching { oesCallbackThread.quitSafely() }
                    runCatching { surface.release() }
                    runCatching { surfaceTexture.release() }
                    runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }
                    runCatching { GLES20.glDeleteTextures(1, intArrayOf(overlay2dTexId), 0) }
                    runCatching { passthroughProgram.delete() }
                    runCatching { fastVidFxProgram?.delete() }
                    fastVidFxProgram = null
                    runCatching { fullVidFxProgram?.delete() }
                    fullVidFxProgram = null
                }
            }
        }
    }
}
