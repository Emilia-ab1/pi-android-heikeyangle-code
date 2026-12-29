package app.pi.bridge.studio

import kotlin.math.max
import kotlin.math.min
import kotlin.math.abs

internal data class SeekFrameDirective(
    val statusCode: Int,
    val bandTop: Int,
    val bandBottom: Int,
    val videoPayload: String? = null,
    val videoBatchPayload: String? = null,
)

/**
 * Deterministic WebView virtual clock, W3C animation/CSS mask/clip-path/video-DOM bridge shim,
 * and dirty-band / seek-directive parsers.
 */
internal object StudioWebViewClockShim {

    private val VIEWPORT_META_REGEX = Regex(
        """<meta\b[^>]*\bname\s*=\s*(?:"viewport"|'viewport'|viewport\b)[^>]*>""",
        setOf(RegexOption.IGNORE_CASE),
    )

    internal fun stripViewportMetaTags(html: String): String =
        VIEWPORT_META_REGEX.replace(html, "")

    internal fun isAlphaBufferTransparent(rgbaBytes: ByteArray): Boolean {
        if (rgbaBytes.size < 4 || rgbaBytes.size % 4 != 0) return false
        var i = 3
        while (i < rgbaBytes.size) {
            if ((rgbaBytes[i].toInt() and 0xFF) > 8) return false
            i += 4
        }
        return true
    }

    internal fun parseSeekFrameDirective(rawEvalResult: String?, totalHeight: Int): SeekFrameDirective {
        val raw = rawEvalResult?.trim()?.removeSurrounding("\"").orEmpty()
        if (raw.isEmpty()) return SeekFrameDirective(1, 0, totalHeight)
        var videoPayload: String? = null
        var videoBatchPayload: String? = null
        var cleaned = raw
        val vbIdx = cleaned.indexOf("|VB:")
        val vIdx = if (vbIdx >= 0) -1 else cleaned.indexOf("|V:")
        if (vbIdx >= 0) {
            videoBatchPayload = cleaned.substring(vbIdx + 4).ifBlank { null }
            cleaned = cleaned.substring(0, vbIdx)
        } else if (vIdx >= 0) {
            videoPayload = cleaned.substring(vIdx + 3).ifBlank { null }
            cleaned = cleaned.substring(0, vIdx)
        }
        if (!cleaned.contains(':')) {
            val code = cleaned.toIntOrNull() ?: 1
            return SeekFrameDirective(code, 0, totalHeight, videoPayload, videoBatchPayload)
        }
        val parts = cleaned.split(':')
        val code = parts[0].toIntOrNull() ?: 1
        val top = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val bottom = parts.getOrNull(2)?.toIntOrNull() ?: totalHeight
        return SeekFrameDirective(code, top, bottom, videoPayload, videoBatchPayload)
    }

    internal fun computeDirtyVerticalBand(
        prevTop: Int,
        prevBottom: Int,
        currTop: Int,
        currBottom: Int,
        totalHeight: Int,
    ): IntArray {
        val h = totalHeight.coerceAtLeast(1)
        val hasPrev = prevTop >= 0 && prevBottom > prevTop
        val hasCurr = currTop >= 0 && currBottom > currTop
        if (!hasPrev && !hasCurr) return intArrayOf(0, 0)
        val rawTop = when {
            hasPrev && hasCurr -> min(prevTop, currTop)
            hasPrev -> prevTop
            else -> currTop
        }.coerceIn(0, h - 1)
        val rawBottom = when {
            hasPrev && hasCurr -> max(prevBottom, currBottom)
            hasPrev -> prevBottom
            else -> currBottom
        }.coerceIn(rawTop + 1, h)
        val alignedTop = (rawTop and 1.inv()).coerceIn(0, h - 1)
        val alignedBottom = ((rawBottom + 1) and 1.inv()).coerceIn(alignedTop + 1, h)
        return if ((alignedBottom - alignedTop) * 100 >= h * 85) {
            intArrayOf(0, h)
        } else {
            intArrayOf(alignedTop, alignedBottom)
        }
    }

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
    ): String {
        val sx = renderW.toDouble() / authoredW.coerceAtLeast(1).toDouble()
        val sy = renderH.toDouble() / authoredH.coerceAtLeast(1).toDouble()
        val safeStampH = atlasTileStampH.coerceAtLeast(0)
        val htmlH = renderH + safeStampH
        val bgCss = if (transparentBg) "background:transparent!important;background-color:transparent!important;background-image:none!important;" else ""
        val transparentOverlayRules = if (transparentBg) {
            "[data-composition-id]{background:transparent!important;background-color:transparent!important;background-image:none!important;}\nvideo{visibility:hidden!important;background:transparent!important;}\n"
        } else {
            ""
        }
        // In Android WebView LAYER_TYPE_SOFTWARE, Chromium's cc::SoftwareRenderer mis-scales layers
        // promoted by `will-change: transform/opacity` (squishing animated subtitles horizontally to ~64%).
        // On the hardware VirtualDisplay path, a transformed `will-change: transform` container becomes
        // a huge world-space composited layer whose tiles rasterize asynchronously; Chromium can swap a
        // frame before those tiles are ready, leaving half-painted photo tiles in the atlas. Neutralizing
        // `will-change` (a pure GPU compositor hint) restores exact geometry and keeps raster synchronous
        // with the commit, including official registry templates that ship with `will-change: transform`.
        val willChangeRule = if (disableWillChange) {
            "*,*::before,*::after{will-change:auto!important;}\n"
        } else {
            ""
        }
        val hasScale = abs(sx - 1.0) > 0.002 || abs(sy - 1.0) > 0.002
        // When tiled with a bottom stamp strip, make body the containing block for `position:fixed`
        // descendants via `contain:layout` so `bottom:0` anchors at renderH (not renderH+stampH)
        // WITHOUT overriding user `body { transform }` animations or allocating 4-9 extra full-screen
        // GPU compositor layers via `translateZ(0)`.
        val bodyTransformCss = when {
            hasScale && safeStampH > 0 -> "contain:layout!important;transform-origin:0 0!important;transform:scale($sx,$sy)!important;"
            hasScale -> "transform-origin:0 0!important;transform:scale($sx,$sy)!important;"
            safeStampH > 0 -> "contain:layout!important;"
            else -> ""
        }
        val transparentBgFlag = if (transparentBg) "true" else "false"
        val reportDirtyBandFlag = if (reportDirtyBand) "true" else "false"
        val shim = """
<style data-pi-studio-shim="1">
html{margin:0!important;padding:0!important;width:${renderW}px!important;height:${htmlH}px!important;overflow:hidden!important;$bgCss}
body{margin:0!important;padding:0!important;width:${authoredW}px!important;height:${authoredH}px!important;overflow:hidden!important;$bgCss$bodyTransformCss}
${willChangeRule}${transparentOverlayRules}.pi-hf-clip-hidden{display:none!important;visibility:hidden!important;opacity:0!important;pointer-events:none!important;}
</style>
<script data-pi-studio-shim="1">
(function(){
  var __piTransparentBg = $transparentBgFlag;
  var __piReportDirtyBand = $reportDirtyBandFlag;
  var __piRenderW = $renderW;
  var __piRenderH = $renderH;
  var __piVideoNatural = ${if (videoNaturalJson.isBlank()) "{}" else videoNaturalJson};
  var __piStampH = $safeStampH;
${StudioClockCoreJs.SCRIPT}
${StudioClockCssGeometryJs.SCRIPT}
${StudioClockVideoDomJs.SCRIPT}
${StudioClockSeekJs.SCRIPT}
</script>
""".trimIndent()
        val sanitizedHtml = stripViewportMetaTags(html)
        val headClose = sanitizedHtml.indexOf("</head>", ignoreCase = true)
        return if (headClose >= 0) {
            sanitizedHtml.substring(0, headClose) + shim + sanitizedHtml.substring(headClose)
        } else {
            "<!doctype html><html><head>$shim</head><body>$sanitizedHtml</body></html>"
        }
    }
}
