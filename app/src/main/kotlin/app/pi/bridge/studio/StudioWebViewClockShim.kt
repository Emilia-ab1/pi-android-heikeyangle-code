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
  var __piPaintedOnce = false;
  var __piLastClipSig = null;
  var __piLastVisualSig = null;
  var __piDomRev = 0;
  var __piAnyMutRev = 0;
  var __piAnimStructRev = 0;
  var __piZeroAnimsCache = false;
  var __piZeroAnimsMutRev = -1;
  var __piZeroAnimsStructRev = -1;
  var __piVideoChainDirtyRev = 1;
  var __piVideoInFlow = false;
  var __piLastVideoAnimSig = '';
  var __piLastAnims = null;
  var __piVideoFxCacheValid = false;
  var __piVideoFxCacheKey = '';
  var __piVideoFxCachePayload = '';
  var __piAnimStyleRe = /animation|transition/i;
  var __piDomObserver = null;
  try {
    if (typeof Element !== 'undefined' && Element.prototype && typeof Element.prototype.animate === 'function') {
      var __piOrigAnimate = Element.prototype.animate;
      Element.prototype.animate = function(){
        __piAnimStructRev++;
        if (__piTransparentBg) __piVideoChainDirtyRev++;
        return __piOrigAnimate.apply(this, arguments);
      };
    }
  } catch(_){}
  try {
    if (typeof CSSStyleSheet !== 'undefined' && CSSStyleSheet.prototype) {
      if (typeof CSSStyleSheet.prototype.insertRule === 'function') {
        var __piOrigInsertRule = CSSStyleSheet.prototype.insertRule;
        CSSStyleSheet.prototype.insertRule = function(){
          __piAnimStructRev++;
          if (__piTransparentBg) __piVideoChainDirtyRev++;
          return __piOrigInsertRule.apply(this, arguments);
        };
      }
      if (typeof CSSStyleSheet.prototype.deleteRule === 'function') {
        var __piOrigDeleteRule = CSSStyleSheet.prototype.deleteRule;
        CSSStyleSheet.prototype.deleteRule = function(){
          __piAnimStructRev++;
          if (__piTransparentBg) __piVideoChainDirtyRev++;
          return __piOrigDeleteRule.apply(this, arguments);
        };
      }
    }
  } catch(_){}
  var __piSilencingMedia = false;
  window.__piStudioTimeMs = 0;
  window.__piStudioAssetsReady = false;
  window.__piStudioSeekPending = 0;
  window.__hf = window.__hf || { buildReady: {} };
  if (!window.__hf.buildReady) window.__hf.buildReady = {};
  (function initHyperframesApi(){
    var measureCtx = null;
    function getMeasureCtx(){
      if (!measureCtx) {
        try {
          var c = document.createElement('canvas');
          measureCtx = c.getContext('2d');
        } catch(e){}
      }
      return measureCtx;
    }
    function measureTextWidth(text, font){
      var ctx = getMeasureCtx();
      if (!ctx) return String(text || '').length * 16;
      ctx.font = font;
      return ctx.measureText(String(text || '')).width;
    }
    var hfApi = window.__hyperframes || {};
    var __piFrameSources = [];
    if (typeof hfApi.getVariables !== 'function') {
      hfApi.getVariables = function(){
        var src = window.__hfVariables || window.__hyperframesVars;
        return (src && typeof src === 'object') ? Object.assign({}, src) : {};
      };
    }
    if (typeof hfApi.registerFrameSource !== 'function') {
      hfApi.registerFrameSource = function(source){
        if (!source || typeof source.seek !== 'function') return function(){};
        __piFrameSources.push(source);
        return function(){
          var idx = __piFrameSources.indexOf(source);
          if (idx >= 0) __piFrameSources.splice(idx, 1);
          try { if (typeof source.dispose === 'function') source.dispose(); } catch(e){}
        };
      };
    }
    window.__hfHasFrameSources = function(){ return __piFrameSources.length > 0; };
    window.__piGetFrameSources = function(){ return __piFrameSources; };
    if (typeof hfApi.fitTextFontSize !== 'function') {
      hfApi.fitTextFontSize = function(text, opts){
        opts = opts || {};
        var family = opts.fontFamily || 'sans-serif';
        var weight = opts.fontWeight != null ? opts.fontWeight : 700;
        var maxWidth = Number(opts.maxWidth) || 900;
        var baseSize = Number(opts.baseFontSize || opts.baseSize || opts.maxSize) || 78;
        var minSize = Number(opts.minFontSize || opts.minSize) || 24;
        var step = Math.max(1, Number(opts.step) || 2);
        var chosen = minSize;
        var measured = 0;
        for (var sz = baseSize; sz >= minSize; sz -= step) {
          var w = measureTextWidth(text, weight + ' ' + sz + 'px ' + family);
          chosen = sz;
          measured = w;
          if (w <= maxWidth) break;
        }
        return { fontSize: chosen, width: measured };
      };
    }
    if (!hfApi.pretext) {
      hfApi.pretext = { measureWidth: measureTextWidth };
    }
    window.__hyperframes = hfApi;
  })();
  var __piDecodedImgs = (typeof WeakSet === 'function') ? new WeakSet() : null;
  var __piDecodedSrc = (typeof WeakMap === 'function') ? new WeakMap() : null;
  var __piNudgeTick = 0;
  function __piBounded(p, ms){
    return Promise.race([
      Promise.resolve(p).catch(function(){}),
      new Promise(function(resolve){ setTimeout(resolve, ms); })
    ]);
  }
  function __piDecodeImg(im, ms, force){
    if (!im) return null;
    var srcKey = '';
    try { srcKey = im.currentSrc || im.src || ''; } catch(_){}
    if (!srcKey) return null;
    // Force PaintImage::DecodingMode::kSync so Chromium CheckerImageTracker never skips
    // large images with blank/black checkerboard tiles while decoding asynchronously.
    try { if (im.decoding !== 'sync') im.decoding = 'sync'; } catch(_){}
    var alreadyDecoded = __piDecodedImgs && __piDecodedImgs.has(im);
    if (alreadyDecoded) {
      var prevSrc = __piDecodedSrc ? __piDecodedSrc.get(im) : srcKey;
      if (prevSrc === srcKey && im.complete && im.naturalWidth > 0) return null;
      if (!force && prevSrc === srcKey) return null;
    }
    try { if (im.loading === 'lazy') im.loading = 'eager'; } catch(_){}
    if (typeof im.decode !== 'function') return null;
    var p = __piBounded(im.decode(), ms || 6000);
    if (__piDecodedImgs) p.then(function(){ try { if (im.complete) { __piDecodedImgs.add(im); if (__piDecodedSrc) __piDecodedSrc.set(im, im.currentSrc || im.src || srcKey); } } catch(_){} });
    return p;
  }
  window.__piSetTileStamp = function(cssColor){
    if (__piStampH <= 0 || !cssColor) return;
    try {
      var el = document.getElementById('__pi_tile_stamp');
      if (!el && document.documentElement) {
        el = document.createElement('div');
        el.id = '__pi_tile_stamp';
        el.style.cssText = 'position:fixed;left:0;top:' + __piRenderH + 'px;width:${StudioTileAtlas.STAMP_WIDTH_PX}px;height:' + __piStampH + 'px;pointer-events:none;z-index:2147483647;margin:0;padding:0;border:0;opacity:1;visibility:visible;';
        document.documentElement.appendChild(el);
      }
      if (el) el.style.backgroundColor = cssColor;
    } catch(_){}
  };
  window.__piStudioNudgeCompositor = function(){
    try {
      var el = document.getElementById('__pi_viz_nudge');
      if (!el && document.documentElement) {
        el = document.createElement('div');
        el.id = '__pi_viz_nudge';
        el.style.cssText = 'position:fixed;left:0;top:0;width:1px;height:1px;pointer-events:none;z-index:2147483647;background:rgba(1,1,1,0.004);transform:translateZ(0);';
        document.documentElement.appendChild(el);
      }
      if (el) el.style.opacity = ((++__piNudgeTick & 1) === 0) ? '0.99' : '1';
      if (document.body) void document.body.offsetHeight;
    } catch(_){}
  };
  window.__piStudioWaitReady = function(){
    if (window.__piStudioAssetsReady) return;
    var tasks = [];
    try {
      if (document.fonts) {
        var fontLoads = [];
        if (typeof document.fonts.forEach === 'function') {
          document.fonts.forEach(function(face){
            try {
              if (face && face.status !== 'loaded' && typeof face.load === 'function') {
                fontLoads.push(__piBounded(face.load(), 6000));
              }
            } catch(e){}
          });
        }
        tasks.push(Promise.all(fontLoads).then(function(){
          return document.fonts.ready ? __piBounded(document.fonts.ready, 6000) : undefined;
        }));
      }
    } catch(e){}
    try {
      var imgs = document.querySelectorAll('img');
      for (var i = 0; i < imgs.length; i++) {
        var dp = __piDecodeImg(imgs[i], 6000);
        if (dp) tasks.push(dp);
      }
    } catch(e){}
    try {
      if (window.__hf && window.__hf.buildReady && typeof window.__hf.buildReady === 'object') {
        var bkeys = Object.keys(window.__hf.buildReady);
        for (var j = 0; j < bkeys.length; j++) {
          var bp = window.__hf.buildReady[bkeys[j]];
          if (bp && typeof bp.then === 'function') tasks.push(__piBounded(bp, 8000));
        }
      }
    } catch(e){}
    try {
      var fsrcs = window.__piGetFrameSources ? window.__piGetFrameSources() : [];
      for (var fi = 0; fi < fsrcs.length; fi++) {
        if (fsrcs[fi] && fsrcs[fi].ready && typeof fsrcs[fi].ready.then === 'function') {
          tasks.push(__piBounded(fsrcs[fi].ready, 8000));
        }
      }
    } catch(e){}
    Promise.all(tasks).catch(function(){}).then(function(){
      window.__renderReady = true;
      window.__piStudioAssetsReady = true;
    });
  };
  function parseSec(raw){
    if (raw == null) return null;
    var s = String(raw).trim().toLowerCase();
    if (!s) return null;
    if (s.endsWith('ms')) { var mv = parseFloat(s.slice(0, -2)); return isNaN(mv) ? null : mv / 1000.0; }
    if (s.endsWith('s')) { var sv = parseFloat(s.slice(0, -1)); return isNaN(sv) ? null : sv; }
    var v = parseFloat(s);
    return isNaN(v) ? null : v;
  }
  var __piTimedNodesCache = null;
  var __piCompRootCache = null;
  var __piTimedNodesDirty = true;
  var __piDynamicContentCache = false;
  var __piDynamicContentDirty = true;
  function syncTimedClips(sec){
    var sig = '';
    try {
      if (__piDomObserver) { drainDomMutations(__piDomObserver.takeRecords()); }
      var nodes = __piTimedNodesCache;
      var root = __piCompRootCache;
      if (!nodes || __piTimedNodesDirty || !__piDomObserver) {
        nodes = document.querySelectorAll('.clip[data-start], [data-clip-id][data-start], [data-scene-id][data-start], [data-start][data-duration], [data-start][data-end]');
        root = document.querySelector('[data-composition-id]');
        __piTimedNodesCache = nodes;
        __piCompRootCache = root;
        __piTimedNodesDirty = false;
      }
      if (!nodes || nodes.length === 0) return '';
      var totalDur = root ? parseSec(root.getAttribute('data-duration')) : null;
      var activeCount = 0;
      var entries = [];
      for (var i = 0; i < nodes.length; i++) {
        var el = nodes[i];
        if (el === root || el.hasAttribute('data-composition-id')) continue;
        var startSec = parseSec(el.getAttribute('data-start'));
        if (startSec === null) startSec = 0;
        var durSec = parseSec(el.getAttribute('data-duration'));
        var endSec = parseSec(el.getAttribute('data-end'));
        if (endSec === null && durSec !== null) endSec = startSec + durSec;
        var active = (sec >= startSec - 0.0005) && (endSec === null || sec < endSec - 0.0005);
        if (active) activeCount++;
        entries.push({ el: el, startSec: startSec, endSec: endSec, active: active });
      }
      if (activeCount === 0 && entries.length > 0 && totalDur !== null && sec >= totalDur - 0.05) {
        for (var j = 0; j < entries.length; j++) {
          var e = entries[j];
          if (e.endSec !== null && Math.abs(e.endSec - totalDur) < 0.05) {
            e.active = true;
          }
        }
      }
      for (var k = 0; k < entries.length; k++) {
        var item = entries[k];
        sig += item.active ? '1' : '0';
        var isHidden = item.el.classList.contains('pi-hf-clip-hidden');
        if (item.active && isHidden) {
          item.el.classList.remove('pi-hf-clip-hidden');
        } else if (!item.active && !isHidden) {
          item.el.classList.add('pi-hf-clip-hidden');
        }
      }
    } catch(e){}
    return sig;
  }
  var __piSeekVideoOnlyMap = null;
  function isVideoOnlyNode(el, depth){
    if (!__piTransparentBg || !el || el.nodeType !== 1) return false;
    var tag = el.tagName;
    if (tag === 'VIDEO' || tag === 'AUDIO' || tag === 'SOURCE') return true;
    if (el === document.documentElement || el === document.body) return false;
    if ((depth || 0) > 6) return false;
    if (__piSeekVideoOnlyMap && __piSeekVideoOnlyMap.has(el)) {
      return __piSeekVideoOnlyMap.get(el);
    }
    var result = false;
    try {
      // Cheap child structure check BEFORE expensive getComputedStyle + ::before/::after queries
      var hasMediaChild = false;
      for (var c = el.firstChild; c; c = c.nextSibling) {
        if (c.nodeType === 3) {
          if (c.nodeValue && c.nodeValue.trim().length > 0) {
            if (__piSeekVideoOnlyMap) __piSeekVideoOnlyMap.set(el, false);
            return false;
          }
        } else if (c.nodeType === 1) {
          var ct = c.tagName;
          if (ct === 'SCRIPT' || ct === 'STYLE' || ct === 'META' || ct === 'LINK') continue;
          if (!isVideoOnlyNode(c, (depth || 0) + 1)) {
            if (__piSeekVideoOnlyMap) __piSeekVideoOnlyMap.set(el, false);
            return false;
          }
          hasMediaChild = true;
        }
      }
      if (!hasMediaChild) {
        if (__piSeekVideoOnlyMap) __piSeekVideoOnlyMap.set(el, false);
        return false;
      }
      var cs = window.getComputedStyle(el);
      if (cs) {
        var bg = cs.backgroundColor;
        if (bg && bg !== 'rgba(0, 0, 0, 0)' && bg !== 'transparent') return false;
        if (cs.backgroundImage && cs.backgroundImage !== 'none') return false;
        if (cs.boxShadow && cs.boxShadow !== 'none') return false;
        if (parseFloat(cs.borderTopWidth) > 0 || parseFloat(cs.borderRightWidth) > 0 || parseFloat(cs.borderBottomWidth) > 0 || parseFloat(cs.borderLeftWidth) > 0) return false;
        if (cs.outlineStyle && cs.outlineStyle !== 'none' && parseFloat(cs.outlineWidth) > 0) return false;
        var bef = window.getComputedStyle(el, '::before');
        var aft = window.getComputedStyle(el, '::after');
        if ((bef && bef.content && bef.content !== 'none' && bef.content !== 'normal') || (aft && aft.content && aft.content !== 'none' && aft.content !== 'normal')) return false;
      }
      result = true;
    } catch(_) {
      result = false;
    } finally {
      if (__piSeekVideoOnlyMap) __piSeekVideoOnlyMap.set(el, result);
    }
    return result;
  }
  function drainDomMutations(records){
    if (!records || records.length === 0) return;
    if (__piSilencingMedia) return;
    var effectiveChanges = 0;
    var hasNewMedia = false;
    for (var i = 0; i < records.length; i++) {
      var rec = records[i];
      if (rec.type === 'attributes') {
        if (rec.target && (rec.target.id === '__pi_tile_stamp' || rec.target.id === '__pi_viz_nudge')) continue;
        var curVal = (rec.target && rec.target.getAttribute) ? rec.target.getAttribute(rec.attributeName) : null;
        if (curVal === rec.oldValue) continue;
        __piAnyMutRev++;
        var attrName = rec.attributeName;
        if (attrName === 'data-composition-id' || attrName === 'data-start' || attrName === 'data-duration' || attrName === 'data-end') {
          __piTimedNodesDirty = true;
        }
        if (__piTransparentBg) {
          if (attrName === 'class' || __piVideoInFlow || (rec.target && (rec.target.tagName === 'VIDEO' || rec.target.tagName === 'STYLE' || (rec.target.getElementsByTagName && rec.target.getElementsByTagName('video').length > 0)))) {
            __piVideoChainDirtyRev++;
          }
        }
        if (attrName === 'class' || (attrName === 'style' && ((curVal && __piAnimStyleRe.test(curVal)) || (rec.oldValue && __piAnimStyleRe.test(rec.oldValue))))) {
          __piAnimStructRev++;
        }
        if (rec.target && isVideoOnlyNode(rec.target, 0)) continue;
        effectiveChanges++;
      } else if (rec.type === 'characterData') {
        if (rec.target && rec.target.nodeValue === rec.oldValue) continue;
        __piAnyMutRev++;
        if (rec.target && rec.target.parentNode && rec.target.parentNode.tagName === 'STYLE') {
          __piAnimStructRev++;
          if (__piTransparentBg) __piVideoChainDirtyRev++;
        }
        effectiveChanges++;
      } else {
        var added = rec.addedNodes;
        var removed = rec.removedNodes;
        if ((!added || added.length === 0) && (!removed || removed.length === 0)) continue;
        if (added && added.length === 1 && (!removed || removed.length === 0) && added[0] && (added[0].id === '__pi_tile_stamp' || added[0].id === '__pi_viz_nudge')) continue;
        __piAnyMutRev++;
        effectiveChanges++;
        __piTimedNodesDirty = true;
        __piDynamicContentDirty = true;
        __piAnimStructRev++;
        if (__piTransparentBg) __piVideoChainDirtyRev++;
        if (added && added.length > 0 && !hasNewMedia) {
          for (var j = 0; j < added.length; j++) {
            var nd = added[j];
            if (nd && nd.nodeType === 1) {
              if (nd.tagName === 'VIDEO' || nd.tagName === 'AUDIO' || (nd.querySelector && nd.querySelector('video,audio'))) {
                hasNewMedia = true;
                break;
              }
            }
          }
        }
      }
    }
    if (effectiveChanges > 0) __piDomRev += effectiveChanges;
    if (hasNewMedia) silenceDomMedia();
  }
  function computeVisibleVerticalBand(){
    try {
      if (document.querySelector('svg filter')) return '0:' + __piRenderH;
      var els = document.querySelectorAll('body *');
      var minY = 1e9, maxY = -1e9;
      for (var i = 0; i < els.length; i++) {
        var el = els[i];
        var tag = el.tagName;
        if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'META' || tag === 'LINK' || tag === 'VIDEO' || tag === 'AUDIO' || tag === 'SOURCE') continue;
        var cs = window.getComputedStyle(el);
        if (!cs || cs.display === 'none' || cs.visibility === 'hidden') continue;
        var op = parseFloat(cs.opacity);
        if (!isNaN(op) && op <= 0.002) continue;
        if (cs.backdropFilter && cs.backdropFilter !== 'none') return '0:' + __piRenderH;
        if (cs.filter && cs.filter !== 'none') return '0:' + __piRenderH;
        var hasPaint = (tag === 'IMG' || tag === 'SVG' || tag === 'CANVAS');
        if (!hasPaint) {
          var bg = cs.backgroundColor;
          if ((bg && bg !== 'rgba(0, 0, 0, 0)' && bg !== 'transparent') || (cs.backgroundImage && cs.backgroundImage !== 'none') || (cs.boxShadow && cs.boxShadow !== 'none') || parseFloat(cs.borderTopWidth) > 0 || parseFloat(cs.borderBottomWidth) > 0 || parseFloat(cs.borderLeftWidth) > 0 || parseFloat(cs.borderRightWidth) > 0) {
            hasPaint = true;
          } else {
            var bef = window.getComputedStyle(el, '::before');
            var aft = window.getComputedStyle(el, '::after');
            if ((bef && bef.content && bef.content !== 'none' && bef.content !== 'normal') || (aft && aft.content && aft.content !== 'none' && aft.content !== 'normal')) {
              hasPaint = true;
            }
          }
          if (!hasPaint) {
            for (var c = el.firstChild; c; c = c.nextSibling) {
              if (c.nodeType === 3 && c.nodeValue && c.nodeValue.trim().length > 0) { hasPaint = true; break; }
            }
          }
        }
        if (!hasPaint) continue;
        var r = el.getBoundingClientRect();
        if (r.width <= 0 && r.height <= 0) continue;
        if (r.top < minY) minY = r.top;
        if (r.bottom > maxY) maxY = r.bottom;
      }
      if (maxY <= minY) return '-1:-1';
      var pad = 64;
      var top = Math.max(0, Math.floor(minY - pad));
      var bot = Math.min(__piRenderH, Math.ceil(maxY + pad));
      return top + ':' + bot;
    } catch(e) {
      return '0:' + __piRenderH;
    }
  }
  function computeVisualFrameSig(clipSig){
    try {
      if (__piDomObserver) {
        drainDomMutations(__piDomObserver.takeRecords());
      }
      // Never skip when imperative pixel buffers, SMIL/Lottie/Anime, or registered frame sources are present
      if (__piDynamicContentDirty || !__piDomObserver) {
        __piDynamicContentCache = Boolean(document.querySelector('canvas, animate, animateTransform, animateMotion'));
        __piDynamicContentDirty = false;
      }
      if (__piDynamicContentCache) return null;
      if (Array.isArray(window.__hfLottie) && window.__hfLottie.length > 0) return null;
      if (window.lottie && typeof window.lottie.getRegisteredAnimations === 'function' && window.lottie.getRegisteredAnimations().length > 0) return null;
      if (Array.isArray(window.__hfAnime) && window.__hfAnime.length > 0) return null;
      if (window.anime && Array.isArray(window.anime.running) && window.anime.running.length > 0) return null;
      if (window.__hfHasFrameSources && window.__hfHasFrameSources()) return null;
      var parts = [clipSig, String(__piDomRev)];
      if (document.getAnimations) {
        var anims = Array.isArray(__piLastAnims) ? __piLastAnims : document.getAnimations();
        for (var i = 0; i < anims.length; i++) {
          var a = anims[i];
          var tgt = a.effect && a.effect.target;
          if (tgt && isVideoOnlyNode(tgt, 0)) continue;
          var ct = a.effect && a.effect.getComputedTiming ? a.effect.getComputedTiming() : null;
          var prog = (ct && ct.progress != null && !isNaN(ct.progress)) ? Math.round(ct.progress * 100000) : 'n';
          var iter = (ct && ct.currentIteration != null && !isNaN(ct.currentIteration)) ? ct.currentIteration : 'n';
          parts.push(prog + ':' + iter);
        }
      }
      return parts.join('|');
    } catch(e) {
      return null;
    }
  }
  function __piVidNum(s){ var v = parseFloat(s); return isFinite(v) ? v : 0; }
  function __piFmt5(v){ return isFinite(v) ? String(Math.round(v * 100000) / 100000) : '0'; }
  function __piMat4Id(){ return [1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1]; }
  function __piMat4Mul(a, b){
    var o = new Array(16);
    for (var r = 0; r < 4; r++) {
      var r4 = r * 4;
      for (var c = 0; c < 4; c++) {
        o[r4 + c] = a[r4]*b[c] + a[r4+1]*b[4+c] + a[r4+2]*b[8+c] + a[r4+3]*b[12+c];
      }
    }
    return o;
  }
  function __piMat4Trans(x, y, z){ return [1,0,0,x, 0,1,0,y, 0,0,1,z, 0,0,0,1]; }
  function __piMat4Scale(x, y, z){ return [x,0,0,0, 0,y,0,0, 0,0,z,0, 0,0,0,1]; }
  function __piMat4Persp(d){ return (d > 1e-3) ? [1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,-1/d,1] : __piMat4Id(); }
  function __piMat4RotAxis(ax, ay, az, rad){
    var len = Math.sqrt(ax*ax + ay*ay + az*az);
    if (len < 1e-8) return __piMat4Id();
    var x = ax/len, y = ay/len, z = az/len;
    var c = Math.cos(rad), s = Math.sin(rad), t = 1 - c;
    return [
      t*x*x + c,   t*x*y - s*z, t*x*z + s*y, 0,
      t*x*y + s*z, t*y*y + c,   t*y*z - s*x, 0,
      t*x*z - s*y, t*y*z + s*x, t*z*z + c,   0,
      0,           0,           0,           1
    ];
  }
  function __piParseAngleRad(raw){
    if (!raw) return 0;
    var s = String(raw).trim().toLowerCase();
    var v = parseFloat(s);
    if (!isFinite(v)) return 0;
    if (s.endsWith('rad')) return v;
    if (s.endsWith('turn')) return v * Math.PI * 2;
    if (s.endsWith('grad')) return v * Math.PI / 200;
    return v * Math.PI / 180;
  }
  function __piParseCssMatrix(t){
    if (!t || t === 'none') return __piMat4Id();
    var m3 = /^matrix3d\(([^)]+)\)/i.exec(t);
    if (m3) {
      var p = m3[1].split(',');
      if (p.length === 16) {
        var c = p.map(function(x){ return __piVidNum(x); });
        // CSS matrix3d is column-major -> convert to row-major
        return [
          c[0], c[4], c[8],  c[12],
          c[1], c[5], c[9],  c[13],
          c[2], c[6], c[10], c[14],
          c[3], c[7], c[11], c[15]
        ];
      }
    }
    var m2 = /^matrix\(([^)]+)\)/i.exec(t);
    if (m2) {
      var q = m2[1].split(',');
      if (q.length === 6) {
        var a = __piVidNum(q[0]), b = __piVidNum(q[1]), c2 = __piVidNum(q[2]), d = __piVidNum(q[3]), e = __piVidNum(q[4]), f = __piVidNum(q[5]);
        return [a, c2, 0, e,  b, d, 0, f,  0, 0, 1, 0,  0, 0, 0, 1];
      }
    }
    return __piMat4Id();
  }
  function __piBuildElementTransformMatrix(cs, boxW, boxH){
    if ((!cs.translate || cs.translate === 'none') &&
        (!cs.rotate || cs.rotate === 'none') &&
        (!cs.scale || cs.scale === 'none') &&
        (!cs.transform || cs.transform === 'none')) return null;
    var m = __piMat4Id();
    // W3C CSS Transforms Level 2 composition order: translate * rotate * scale * transform
    var tr = cs.translate;
    if (tr && tr !== 'none') {
      var tp = tr.trim().split(/\s+/);
      var tx = tp[0] ? (tp[0].indexOf('%') >= 0 ? parseFloat(tp[0]) * boxW / 100 : __piVidNum(tp[0])) : 0;
      var ty = tp[1] ? (tp[1].indexOf('%') >= 0 ? parseFloat(tp[1]) * boxH / 100 : __piVidNum(tp[1])) : 0;
      var tz = tp[2] ? __piVidNum(tp[2]) : 0;
      m = __piMat4Mul(m, __piMat4Trans(tx, ty, tz));
    }
    var rt = cs.rotate;
    if (rt && rt !== 'none') {
      var rp = rt.trim().split(/\s+/);
      if (rp.length === 1) {
        m = __piMat4Mul(m, __piMat4RotAxis(0, 0, 1, __piParseAngleRad(rp[0])));
      } else if (rp.length === 2) {
        var ax = rp[0].toLowerCase();
        var rad = __piParseAngleRad(rp[1]);
        if (ax === 'x') m = __piMat4Mul(m, __piMat4RotAxis(1, 0, 0, rad));
        else if (ax === 'y') m = __piMat4Mul(m, __piMat4RotAxis(0, 1, 0, rad));
        else m = __piMat4Mul(m, __piMat4RotAxis(0, 0, 1, rad));
      } else if (rp.length >= 4) {
        m = __piMat4Mul(m, __piMat4RotAxis(__piVidNum(rp[0]), __piVidNum(rp[1]), __piVidNum(rp[2]), __piParseAngleRad(rp[3])));
      }
    }
    var sc = cs.scale;
    if (sc && sc !== 'none') {
      var sp = sc.trim().split(/\s+/);
      function parseSc(tok, defV){
        if (tok == null || tok === '') return defV;
        var v = parseFloat(tok);
        if (!isFinite(v)) return defV;
        return tok.indexOf('%') >= 0 ? (v / 100) : v;
      }
      var sx = parseSc(sp[0], 1);
      var sy = sp.length > 1 ? parseSc(sp[1], sx) : sx;
      var sz = sp.length > 2 ? parseSc(sp[2], 1) : 1;
      m = __piMat4Mul(m, __piMat4Scale(sx, sy, sz));
    }
    var tf = cs.transform;
    if (tf && tf !== 'none') {
      m = __piMat4Mul(m, __piParseCssMatrix(tf));
    }
    return m;
  }
  function __piIsMat4Id(m){
    return Math.abs(m[0]-1)<1e-5 && Math.abs(m[1])<1e-5 && Math.abs(m[2])<1e-5 && Math.abs(m[3])<1e-5 &&
           Math.abs(m[4])<1e-5 && Math.abs(m[5]-1)<1e-5 && Math.abs(m[6])<1e-5 && Math.abs(m[7])<1e-5 &&
           Math.abs(m[8])<1e-5 && Math.abs(m[9])<1e-5 && Math.abs(m[10]-1)<1e-5 && Math.abs(m[11])<1e-5 &&
           Math.abs(m[12])<1e-5 && Math.abs(m[13])<1e-5 && Math.abs(m[14])<1e-5 && Math.abs(m[15]-1)<1e-5;
  }
  function __piIsMat4AxisAligned2D(m){
    return Math.abs(m[1])<1e-4 && Math.abs(m[2])<1e-4 &&
           Math.abs(m[4])<1e-4 && Math.abs(m[6])<1e-4 &&
           Math.abs(m[12])<1e-5 && Math.abs(m[13])<1e-5 && Math.abs(m[15]-1)<1e-4 &&
           m[0] > 0 && m[5] > 0;
  }
  function __piMat3Mul(a, b){
    return [
      a[0]*b[0]+a[1]*b[3]+a[2]*b[6], a[0]*b[1]+a[1]*b[4]+a[2]*b[7], a[0]*b[2]+a[1]*b[5]+a[2]*b[8],
      a[3]*b[0]+a[4]*b[3]+a[5]*b[6], a[3]*b[1]+a[4]*b[4]+a[5]*b[7], a[3]*b[2]+a[4]*b[5]+a[5]*b[8],
      a[6]*b[0]+a[7]*b[3]+a[8]*b[6], a[6]*b[1]+a[7]*b[4]+a[8]*b[7], a[6]*b[2]+a[7]*b[5]+a[8]*b[8]
    ];
  }
  function __piInvHomographyFromMat4(M, canvasW, canvasH, cbW, cbH){
    var sw = Math.max(canvasW, 1), sh = Math.max(canvasH, 1);
    var bw = Math.max(cbW, 1), bh = Math.max(cbH, 1);
    var a = M[0] * bw / sw, b = M[1] * bh / sw, c = M[3] / sw;
    var d = M[4] * bw / sh, e = M[5] * bh / sh, f = M[7] / sh;
    var g = M[12] * bw,     h = M[13] * bh,     i = M[15];
    var c00 = e * i - f * h, c01 = -(d * i - f * g), c02 = d * h - e * g;
    var c10 = -(b * i - c * h), c11 = a * i - c * g, c12 = -(a * h - b * g);
    var c20 = b * f - c * e, c21 = -(a * f - c * d), c22 = a * e - b * d;
    var det = a * c00 + b * c01 + c * c02;
    if (!isFinite(det) || Math.abs(det) < 1e-10) return [sw/bw, 0, 0, 0, sh/bh, 0, 0, 0, 1];
    var invDet = 1 / det;
    var inv = [
      c00 * invDet, c10 * invDet, c20 * invDet,
      c01 * invDet, c11 * invDet, c21 * invDet,
      c02 * invDet, c12 * invDet, c22 * invDet
    ];
    var w = inv[8];
    if (isFinite(w) && Math.abs(w) > 1e-6) {
      var nw = 1 / Math.abs(w);
      for (var k = 0; k < 9; k++) inv[k] *= nw;
    }
    return inv;
  }
  function __piFmtInvH(inv){
    var isId = Math.abs(inv[0]-1)<1e-4 && Math.abs(inv[1])<1e-4 && Math.abs(inv[2])<1e-4 &&
               Math.abs(inv[3])<1e-4 && Math.abs(inv[4]-1)<1e-4 && Math.abs(inv[5])<1e-4 &&
               Math.abs(inv[6])<1e-4 && Math.abs(inv[7])<1e-4 && Math.abs(inv[8]-1)<1e-4;
    return isId ? 'I' : inv.map(__piFmt5).join(',');
  }
  var __piZeroRadii = [0, 0, 0, 0];
  function __piParseCornerRadiiPx(cs, boxW, boxH){
    var br = cs.borderRadius;
    if (!br || br === '0px' || br === '0%') return __piZeroRadii;
    function one(v){
      if (!v) return 0;
      if (v === '0px') return 0;
      var tok = String(v).trim().split(/\s+/)[0];
      if (!tok) return 0;
      if (tok.indexOf('%') >= 0) return Math.min(boxW, boxH) * (parseFloat(tok) / 100);
      var px = parseFloat(tok);
      return isFinite(px) && px > 0 ? px : 0;
    }
    return [
      one(cs.borderTopLeftRadius),
      one(cs.borderTopRightRadius),
      one(cs.borderBottomRightRadius),
      one(cs.borderBottomLeftRadius)
    ];
  }
  function __piIsFullEllipseRadius(cs, boxW, boxH){
    if (Math.abs(boxW - boxH) <= 1) return false;
    var corners = [cs.borderTopLeftRadius, cs.borderTopRightRadius, cs.borderBottomRightRadius, cs.borderBottomLeftRadius];
    for (var i = 0; i < 4; i++) {
      var v = String(corners[i] || '').trim();
      if (!v || v.indexOf('%') < 0) return false;
      var p = v.split(/\s+/);
      var rx = parseFloat(p[0]), ry = parseFloat(p[1] || p[0]);
      if (!isFinite(rx) || !isFinite(ry) || rx < 49.9 || ry < 49.9) return false;
    }
    return true;
  }
  function __piParseBlendMode(raw){
    if (!raw || raw === 'normal') return 0;
    var map = {
      'multiply':1,'screen':2,'overlay':3,'darken':4,'lighten':5,
      'color-dodge':6,'color-burn':7,'hard-light':8,'soft-light':9,
      'difference':10,'exclusion':11
    };
    return map[String(raw).toLowerCase()] || 0;
  }
  function __piParseColorAlpha(tok){
    var s = String(tok || '').trim().toLowerCase();
    if (!s || s === 'transparent') return 0;
    var fn = /(?:rgba?|hsla?)\(([^)]+)\)/.exec(s);
    if (fn) {
      var parts = fn[1].split(/[,\s\/]+/).filter(Boolean);
      if (parts.length >= 4) {
        var a = parts[3];
        var av = a.indexOf('%') >= 0 ? (parseFloat(a) / 100) : parseFloat(a);
        return isFinite(av) ? Math.max(0, Math.min(1, av)) : 1;
      }
      return 1;
    }
    if (s[0] === '#' && (s.length === 5 || s.length === 9)) {
      var hex = s.length === 5 ? (s[4]+s[4]) : s.slice(7, 9);
      var hv = parseInt(hex, 16);
      return isFinite(hv) ? Math.max(0, Math.min(1, hv / 255)) : 1;
    }
    return 1;
  }
  function __piExtractFnInner(str, fnName){
    var lower = String(str || '').toLowerCase();
    var idx = lower.indexOf(fnName + '(');
    if (idx < 0) return null;
    var start = idx + fnName.length + 1;
    var depth = 1, i = start;
    for (; i < str.length; i++) {
      if (str[i] === '(') depth++;
      else if (str[i] === ')') { depth--; if (depth === 0) return str.slice(start, i); }
    }
    return null;
  }
  function __piParseMaskGradient(maskStr, M, canvasW, canvasH, boxW, boxH){
    if (!maskStr || maskStr === 'none') return '';
    var bw = (typeof boxW === 'number' && boxW > 0) ? boxW : 100;
    var bh = (typeof boxH === 'number' && boxH > 0) ? boxH : 100;
    var invSuffix = M ? ('@' + __piFmtInvH(__piInvHomographyFromMat4(M, canvasW || bw, canvasH || bh, bw, bh))) : '';
    function splitTopArgs(str){
      var out = [], depth = 0, cur = '';
      for (var i = 0; i < str.length; i++) {
        var ch = str[i];
        if (ch === '(') depth++;
        else if (ch === ')') depth--;
        if (ch === ',' && depth === 0) { out.push(cur.trim()); cur = ''; }
        else cur += ch;
      }
      if (cur.trim()) out.push(cur.trim());
      return out;
    }
    function splitTopWords(str){
      var out = [], depth = 0, cur = '';
      for (var i = 0; i < str.length; i++) {
        var ch = str[i];
        if (ch === '(') depth++;
        else if (ch === ')') depth--;
        if (depth === 0 && /\s/.test(ch)) {
          if (cur) { out.push(cur); cur = ''; }
        } else {
          cur += ch;
        }
      }
      if (cur) out.push(cur);
      return out;
    }
    function parseLenPx(tok, base){
      var s = String(tok || '').trim().toLowerCase();
      if (s.indexOf('%') >= 0) { var pct = parseFloat(s); return isFinite(pct) ? Math.max(0, base * pct / 100) : 0; }
      var v = parseFloat(s);
      if (!isFinite(v)) return 0;
      if (/(?:^|[^a-z])r?em$/.test(s)) v *= 16;
      return Math.max(0, v);
    }
    function parsePosNorm(tok, base, defV){
      if (!tok) return defV;
      var s = String(tok).trim().toLowerCase();
      if (s === 'left' || s === 'top') return 0;
      if (s === 'right' || s === 'bottom') return 1;
      if (s === 'center') return 0.5;
      if (s.indexOf('%') >= 0) { var pct = parseFloat(s); return isFinite(pct) ? pct / 100 : defV; }
      var px = parseFloat(s);
      if (!isFinite(px)) return defV;
      if (/(?:^|[^a-z])r?em$/.test(s)) px *= 16;
      return px / Math.max(base, 1);
    }
    function parseAtPosition(atStr, boxW, boxH){
      var toks = String(atStr || '').trim().toLowerCase().split(/\s+/).filter(Boolean);
      if (!toks.length) return [0.5, 0.5];
      function isHoriz(t){ return t === 'left' || t === 'right'; }
      function isVert(t){ return t === 'top' || t === 'bottom'; }
      function isEdge(t){ return isHoriz(t) || isVert(t) || t === 'center'; }
      if (toks.length === 1) {
        var t0 = toks[0];
        if (isVert(t0)) return [0.5, parsePosNorm(t0, boxH, 0.5)];
        return [parsePosNorm(t0, boxW, 0.5), 0.5];
      }
      if (toks.length === 2) {
        var a = toks[0], b = toks[1];
        if (isVert(a) || isHoriz(b)) {
          return [parsePosNorm(b, boxW, 0.5), parsePosNorm(a, boxH, 0.5)];
        }
        return [parsePosNorm(a, boxW, 0.5), parsePosNorm(b, boxH, 0.5)];
      }
      // W3C 3/4-value edge-offset syntax: e.g. 'right 10px bottom 20px' or 'bottom 10% left'
      var x = 0.5, y = 0.5;
      for (var i = 0; i < toks.length; i++) {
        var kw = toks[i];
        var next = (i + 1 < toks.length && !isEdge(toks[i + 1])) ? toks[++i] : null;
        if (kw === 'left') { x = next ? parsePosNorm(next, boxW, 0) : 0; }
        else if (kw === 'right') { x = next ? (1 - parsePosNorm(next, boxW, 0)) : 1; }
        else if (kw === 'top') { y = next ? parsePosNorm(next, boxH, 0) : 0; }
        else if (kw === 'bottom') { y = next ? (1 - parsePosNorm(next, boxH, 0)) : 1; }
      }
      return [x, y];
    }
    function stripColorSpaceClause(s){
      return String(s || '').replace(/(?:^|\s)in\s+[a-z0-9-]+(?:\s+(?:shorter|longer|increasing|decreasing)\s+hue)?\s*$/i, '').trim();
    }
    function evalPw(t, sub){
      if (t <= sub[0][0]) return sub[0][1];
      for (var k = 1; k < sub.length; k++) {
        if (t <= sub[k][0] || k === sub.length - 1) {
          var span = sub[k][0] - sub[k - 1][0];
          var u = span > 1e-5 ? Math.max(0, Math.min(1, (t - sub[k - 1][0]) / span)) : 1;
          return sub[k - 1][1] + (sub[k][1] - sub[k - 1][1]) * u;
        }
      }
      return sub[sub.length - 1][1];
    }
    function parseStops(rawArgs, startIdx, isConic, rayLenPx){
      var stops = [];
      for (var i = startIdx; i < rawArgs.length; i++) {
        var toks = splitTopWords(rawArgs[i]);
        if (!toks.length) continue;
        var posList = [], colToks = [];
        for (var ti = 0; ti < toks.length; ti++) {
          var tk = toks[ti];
          if (/^-?(?:\d+\.?\d*|\.\d+)%$/.test(tk)) {
            posList.push(parseFloat(tk) / 100);
          } else if (isConic && /^-?(?:\d+\.?\d*|\.\d+)(?:deg|rad|turn|grad)$/i.test(tk)) {
            posList.push(__piParseAngleRad(tk) / (Math.PI * 2));
          } else if (!isConic && rayLenPx > 0.5 && /^-?(?:\d+\.?\d*|\.\d+)(?:px|r?em)$/i.test(tk)) {
            var lv = parseFloat(tk);
            if (/r?em$/i.test(tk)) lv *= 16;
            posList.push(lv / rayLenPx);
          } else if (/^0(?:px|r?em|deg|rad|turn|grad)?$/i.test(tk)) {
            posList.push(0);
          } else {
            colToks.push(tk);
          }
        }
        if (!colToks.length) continue;
        var alpha = __piParseColorAlpha(colToks.join(' '));
        if (!posList.length) {
          stops.push([null, alpha]);
        } else {
          var lim = Math.min(posList.length, 2);
          for (var pi = 0; pi < lim; pi++) stops.push([posList[pi], alpha]);
        }
      }
      if (stops.length < 2) return null;
      if (stops[0][0] === null) stops[0][0] = 0;
      if (stops[stops.length - 1][0] === null) stops[stops.length - 1][0] = 1;
      var maxPos = stops[0][0];
      for (var ci = 1; ci < stops.length; ci++) {
        if (stops[ci][0] !== null) {
          if (stops[ci][0] < maxPos) stops[ci][0] = maxPos;
          else maxPos = stops[ci][0];
        }
      }
      var prevIdx = 0;
      for (var fi = 1; fi < stops.length; fi++) {
        if (stops[fi][0] !== null) {
          if (fi - prevIdx > 1) {
            var pA = stops[prevIdx][0], pB = stops[fi][0], cnt = fi - prevIdx;
            for (var mi = prevIdx + 1; mi < fi; mi++) {
              stops[mi][0] = pA + (pB - pA) * ((mi - prevIdx) / cnt);
            }
          }
          prevIdx = fi;
        }
      }
      if (stops.length > 16) {
        var sampled = [stops[0]];
        for (var si = 1; si < 15; si++) {
          sampled.push(stops[Math.round(si * (stops.length - 1) / 15)]);
        }
        sampled.push(stops[stops.length - 1]);
        stops = sampled;
      }
      if (stops.length > 4) {
        var n = stops.length;
        var bestErr = 1e9, bestA = 1, bestB = n - 2;
        for (var a = 1; a < n - 2; a++) {
          for (var b = a + 1; b < n - 1; b++) {
            var cand = [stops[0], stops[a], stops[b], stops[n - 1]];
            var maxErr = 0;
            for (var m = 1; m < n - 1; m++) {
              var err = Math.abs(stops[m][1] - evalPw(stops[m][0], cand));
              if (err > maxErr) maxErr = err;
            }
            if (maxErr < bestErr - 1e-6) {
              bestErr = maxErr;
              bestA = a;
              bestB = b;
            }
          }
        }
        stops = [stops[0], stops[bestA], stops[bestB], stops[n - 1]];
      }
      return stops;
    }
    function formatMaskToken(prefix, headerVals, stops){
      var sVals;
      if (stops.length === 2) {
        sVals = [stops[0][0], stops[1][0], stops[0][1], stops[1][1]];
      } else if (stops.length === 3) {
        sVals = [stops[0][0], stops[1][0], stops[0][1], stops[1][1], stops[2][0], stops[2][1]];
      } else {
        sVals = [stops[0][0], stops[1][0], stops[0][1], stops[1][1], stops[2][0], stops[3][0], stops[2][1], stops[3][1]];
      }
      return prefix + headerVals.concat(sVals).map(__piFmt5).join(',') + invSuffix;
    }
    var inner = __piExtractFnInner(maskStr, 'linear-gradient');
    if (inner !== null) {
      var args = splitTopArgs(inner);
      if (args.length < 2) return '';
      var dx = 0, dy = 1, stopStart = 0;
      var firstRaw = args[0].toLowerCase().trim();
      var first = stripColorSpaceClause(firstRaw);
      var firstHadIn = first !== firstRaw;
      if (first.indexOf('to ') === 0) {
        stopStart = 1;
        var sx = first.indexOf('right') >= 0 ? 1 : (first.indexOf('left') >= 0 ? -1 : 0);
        var sy = first.indexOf('bottom') >= 0 ? 1 : (first.indexOf('top') >= 0 ? -1 : 0);
        // W3C CSS Images L3 corner-to-corner: gradient line is perpendicular to opposite diagonal
        dx = (sx !== 0 && sy !== 0) ? (sx * bh) : sx;
        dy = (sx !== 0 && sy !== 0) ? (sy * bw) : sy;
        var dl = Math.sqrt(dx*dx + dy*dy) || 1;
        dx /= dl; dy /= dl;
      } else if (/^-?(?:\d+\.?\d*|\.\d+)(?:deg|rad|turn|grad)$/i.test(first)) {
        stopStart = 1;
        var rad = __piParseAngleRad(first);
        dx = Math.sin(rad); dy = -Math.cos(rad);
      } else if (firstHadIn && !first) {
        stopStart = 1;
      }
      // W3C exact gradient line length L = W*|dx| + H*|dy| -> gx = W*dx/L, gy = H*dy/L
      var gradLen = bw * Math.abs(dx) + bh * Math.abs(dy);
      var lStops = parseStops(args, stopStart, false, gradLen);
      if (!lStops) return '';
      var gx = gradLen > 1e-5 ? (bw * dx / gradLen) : dx;
      var gy = gradLen > 1e-5 ? (bh * dy / gradLen) : dy;
      return formatMaskToken('L:', [gx, gy], lStops);
    }
    var innerR = __piExtractFnInner(maskStr, 'radial-gradient');
    if (innerR !== null) {
      var rargs = splitTopArgs(innerR);
      if (rargs.length < 2) return '';
      var cx = 0.5, cy = 0.5, rStart = 0;
      var isCircle = false, extent = 'farthest-corner', expLens = [];
      var rfRaw = rargs[0].toLowerCase().trim();
      var rf = stripColorSpaceClause(rfRaw);
      var rfHadIn = rf !== rfRaw;
      if (rf.indexOf('circle') >= 0 || rf.indexOf('ellipse') >= 0 || /(?:^|\s)at\s+/.test(rf) ||
          rf.indexOf('closest-') >= 0 || rf.indexOf('farthest-') >= 0 ||
          /^(?:\d+\.?\d*|\.\d+)(?:px|%|r?em)(?:\s|$)/.test(rf) || (rfHadIn && !rf)) {
        rStart = 1;
        var atM = /(?:^|\s)at\s+(.+)$/.exec(rf);
        if (atM) {
          var posXY = parseAtPosition(atM[1], bw, bh);
          cx = posXY[0];
          cy = posXY[1];
        }
        var preStr = rf.replace(/(?:^|\s)at\s+.*$/, '').trim();
        var preToks = preStr ? preStr.split(/\s+/) : [];
        for (var pti = 0; pti < preToks.length; pti++) {
          var pt = preToks[pti];
          if (pt === 'circle') isCircle = true;
          else if (pt === 'ellipse') isCircle = false;
          else if (pt === 'closest-side' || pt === 'farthest-side' || pt === 'closest-corner' || pt === 'farthest-corner') extent = pt;
          else if (/^(?:\d+\.?\d*|\.\d+)(?:px|%|r?em)$/.test(pt)) expLens.push(pt);
        }
      }
      var px = cx * bw, py = cy * bh;
      var dxMin = Math.min(Math.abs(px), Math.abs(bw - px));
      var dxMax = Math.max(Math.abs(px), Math.abs(bw - px));
      var dyMin = Math.min(Math.abs(py), Math.abs(bh - py));
      var dyMax = Math.max(Math.abs(py), Math.abs(bh - py));
      var rx, ry;
      if (expLens.length === 1) {
        rx = ry = parseLenPx(expLens[0], Math.min(bw, bh));
      } else if (expLens.length >= 2) {
        rx = parseLenPx(expLens[0], bw);
        ry = parseLenPx(expLens[1], bh);
      } else if (isCircle) {
        var cr = extent === 'closest-side' ? Math.min(dxMin, dyMin)
               : extent === 'farthest-side' ? Math.max(dxMax, dyMax)
               : extent === 'closest-corner' ? Math.sqrt(dxMin*dxMin + dyMin*dyMin)
               : Math.sqrt(dxMax*dxMax + dyMax*dyMax);
        rx = ry = cr;
      } else {
        if (extent === 'closest-side') { rx = dxMin; ry = dyMin; }
        else if (extent === 'farthest-side') { rx = dxMax; ry = dyMax; }
        else if (extent === 'closest-corner') { rx = dxMin * Math.SQRT2; ry = dyMin * Math.SQRT2; }
        else { rx = dxMax * Math.SQRT2; ry = dyMax * Math.SQRT2; }
      }
      var invRx = bw / Math.max(rx, 0.5);
      var invRy = bh / Math.max(ry, 0.5);
      var rStops = parseStops(rargs, rStart, false, Math.max(rx, 0.5));
      if (!rStops) return '';
      return formatMaskToken('E:', [cx, cy, invRx, invRy], rStops);
    }
    var innerC = __piExtractFnInner(maskStr, 'conic-gradient');
    if (innerC !== null) {
      var cargs = splitTopArgs(innerC);
      if (cargs.length < 2) return '';
      var ccx = 0.5, ccy = 0.5, startRad = 0, cStart = 0;
      var cfRaw = cargs[0].toLowerCase().trim();
      var cf = stripColorSpaceClause(cfRaw);
      var cfHadIn = cf !== cfRaw;
      if (cf.indexOf('from ') === 0 || /(?:^|\s)at\s+/.test(cf) || (cfHadIn && !cf)) {
        cStart = 1;
        var fm = /\bfrom\s+(-?(?:\d+\.?\d*|\.\d+)(?:deg|rad|turn|grad)?)/.exec(cf);
        if (fm) startRad = __piParseAngleRad(fm[1]);
        var catM = /(?:^|\s)at\s+(.+)$/.exec(cf);
        if (catM) {
          var cPosXY = parseAtPosition(catM[1], bw, bh);
          ccx = cPosXY[0];
          ccy = cPosXY[1];
        }
      }
      var cStops = parseStops(cargs, cStart, true, 0);
      if (!cStops) return '';
      return formatMaskToken('C:', [ccx, ccy, startRad, bw / Math.max(bh, 1)], cStops);
    }
    return '';
  }
  function __piBuildLocalShapeToken(cpStr, clipM, canvasW, canvasH, cbW, cbH, fallbackRadiiPx, forceEllipse){
    var invH = __piInvHomographyFromMat4(clipM, canvasW, canvasH, cbW, cbH);
    var sAsp = cbW / Math.max(cbH, 1);
    var head = invH.concat([sAsp]).map(__piFmt5).join(',');
    function cpLen(s, base){
      if (!s) return 0;
      s = String(s).trim();
      if (s.indexOf('%') >= 0) return parseFloat(s) / 100;
      var pv = parseFloat(s);
      return isFinite(pv) ? pv / base : 0;
    }
    function isRound50Pct(rStr){
      if (!rStr) return false;
      var rv = rStr.split('/')[0].trim().split(/\s+/);
      if (!rv.length) return false;
      for (var i = 0; i < rv.length; i++) {
        if (rv[i].indexOf('%') < 0 || parseFloat(rv[i]) < 49.9) return false;
      }
      return true;
    }
    if (cpStr && cpStr !== 'none') {
      var mi = /^inset\(([^)]*)\)/i.exec(cpStr);
      if (mi) {
        var rPart = mi[1].split(/\s+round\s+/i);
        var iv = rPart[0].trim().split(/\s+/);
        var t1 = cpLen(iv[0], cbH), r1 = cpLen(iv[1] || iv[0], cbW), b1 = cpLen(iv[2] || iv[0], cbH), l1 = cpLen(iv[3] || iv[1] || iv[0], cbW);
        if (rPart[1] && isRound50Pct(rPart[1])) {
          var ewIn = Math.max(1 - r1 - l1, 0.0001), ehIn = Math.max(1 - b1 - t1, 0.0001);
          return 'C3:' + head + ',' + [l1 + ewIn * 0.5, t1 + ehIn * 0.5, ewIn * 0.5, ehIn * 0.5].map(__piFmt5).join(',');
        }
        var rTL = 0, rTR = 0, rBR = 0, rBL = 0;
        if (rPart[1]) {
          var rv = rPart[1].split('/')[0].trim().split(/\s+/);
          rTL = cpLen(rv[0], cbH);
          rTR = cpLen(rv[1] || rv[0], cbH);
          rBR = cpLen(rv[2] || rv[0], cbH);
          rBL = cpLen(rv[3] || rv[1] || rv[0], cbH);
        }
        return 'R3:' + head + ',' + [l1, t1, 1-r1, 1-b1, rTL, rTR, rBR, rBL].map(__piFmt5).join(',');
      }
      var mxy = /^xywh\(([^)]*)\)/i.exec(cpStr);
      if (mxy) {
        var xr = mxy[1].split(/\s+round\s+/i);
        var xv = xr[0].trim().split(/\s+/);
        var lx = cpLen(xv[0], cbW), ty = cpLen(xv[1], cbH), ww = cpLen(xv[2], cbW), hh = cpLen(xv[3], cbH);
        if (xr[1] && isRound50Pct(xr[1])) {
          return 'C3:' + head + ',' + [lx + ww * 0.5, ty + hh * 0.5, Math.max(ww * 0.5, 0.0001), Math.max(hh * 0.5, 0.0001)].map(__piFmt5).join(',');
        }
        var xrTL = 0, xrTR = 0, xrBR = 0, xrBL = 0;
        if (xr[1]) {
          var xrv = xr[1].split('/')[0].trim().split(/\s+/);
          xrTL = cpLen(xrv[0], cbH); xrTR = cpLen(xrv[1] || xrv[0], cbH);
          xrBR = cpLen(xrv[2] || xrv[0], cbH); xrBL = cpLen(xrv[3] || xrv[1] || xrv[0], cbH);
        }
        return 'R3:' + head + ',' + [lx, ty, lx+ww, ty+hh, xrTL, xrTR, xrBR, xrBL].map(__piFmt5).join(',');
      }
      var mrect = /^rect\(([^)]*)\)/i.exec(cpStr);
      if (mrect) {
        var rr = mrect[1].split(/\s+round\s+/i);
        var rvv = rr[0].trim().split(/[\s,]+/);
        var rt2 = rvv[0]==='auto' ? 0 : cpLen(rvv[0], cbH);
        var rr2 = rvv[1]==='auto' ? 1 : cpLen(rvv[1], cbW);
        var rb2 = rvv[2]==='auto' ? 1 : cpLen(rvv[2], cbH);
        var rl2 = rvv[3]==='auto' ? 0 : cpLen(rvv[3], cbW);
        var rrTL = 0, rrTR = 0, rrBR = 0, rrBL = 0;
        if (rr[1]) {
          var rrv = rr[1].split('/')[0].trim().split(/\s+/);
          rrTL = cpLen(rrv[0], cbH); rrTR = cpLen(rrv[1] || rrv[0], cbH);
          rrBR = cpLen(rrv[2] || rrv[0], cbH); rrBL = cpLen(rrv[3] || rrv[1] || rrv[0], cbH);
        }
        return 'R3:' + head + ',' + [rl2, rt2, rr2, rb2, rrTL, rrTR, rrBR, rrBL].map(__piFmt5).join(',');
      }
      var mc = /^circle\(([^)]*)\)/i.exec(cpStr);
      if (mc) {
        var atP = mc[1].trim().split(/\s+at\s+/i);
        var refDiag = Math.sqrt((cbW*cbW + cbH*cbH) * 0.5) || Math.min(cbW, cbH);
        var radRaw = (atP[0] || '50%').trim();
        var cxy = (atP[1] || '50% 50%').trim().split(/\s+/);
        var cx = cpLen(cxy[0], cbW), cy = cpLen(cxy[1] || '50%', cbH);
        var rPx = (radRaw === 'closest-side') ? Math.min(cx*cbW, (1-cx)*cbW, cy*cbH, (1-cy)*cbH)
                : (radRaw === 'farthest-side') ? Math.max(cx*cbW, (1-cx)*cbW, cy*cbH, (1-cy)*cbH)
                : cpLen(radRaw, refDiag) * refDiag;
        return 'C3:' + head + ',' + [cx, cy, rPx / cbW, rPx / cbH].map(__piFmt5).join(',');
      }
      var me = /^ellipse\(([^)]*)\)/i.exec(cpStr);
      if (me) {
        var eP = me[1].trim().split(/\s+at\s+/i);
        var er = (eP[0] || '50% 50%').trim().split(/\s+/);
        var ecxy = (eP[1] || '50% 50%').trim().split(/\s+/);
        var ecx = cpLen(ecxy[0], cbW), ecy = cpLen(ecxy[1] || '50%', cbH);
        var erx = cpLen(er[0] || '50%', cbW), ery = cpLen(er[1] || er[0] || '50%', cbH);
        return 'C3:' + head + ',' + [ecx, ecy, erx, ery].map(__piFmt5).join(',');
      }
      var mp = /^polygon\(([^)]*)\)/i.exec(cpStr);
      if (mp) {
        var pBody = mp[1].trim().replace(/^(?:nonzero|evenodd)\s*,\s*/i, '');
        var vPairs = pBody.split(',');
        var coords = [];
        for (var vi = 0; vi < vPairs.length && coords.length < 32; vi++) {
          var xy = vPairs[vi].trim().split(/\s+/);
          if (xy.length >= 2) {
            coords.push(cpLen(xy[0], cbW), cpLen(xy[1], cbH));
          }
        }
        if (coords.length >= 6) {
          return 'P3:' + head + ',' + coords.map(__piFmt5).join(',');
        }
      }
    }
    if (forceEllipse) {
      return 'C3:' + head + ',0.5,0.5,0.5,0.5';
    }
    if (fallbackRadiiPx) {
      var fTL = fallbackRadiiPx[0] / Math.max(cbH, 1);
      var fTR = fallbackRadiiPx[1] / Math.max(cbH, 1);
      var fBR = fallbackRadiiPx[2] / Math.max(cbH, 1);
      var fBL = fallbackRadiiPx[3] / Math.max(cbH, 1);
      return 'R3:' + head + ',' + [0, 0, 1, 1, fTL, fTR, fBR, fBL].map(__piFmt5).join(',');
    }
    return '';
  }
  function __piSelectActiveVideo(){
    var vids = document.getElementsByTagName('video');
    if (!vids || vids.length === 0) return null;
    var sec = (window.__piStudioTimeMs || 0) / 1000.0;
    var best = null, bestScore = -1, fallback = null;
    for (var i = 0; i < vids.length; i++) {
      var vv = vids[i];
      if (vv.classList && vv.classList.contains('pi-hf-clip-hidden')) continue;
      var hidden = false, op = 1, z = 0;
      var cur = vv;
      var chain = [];
      var styles = [];
      while (cur && cur !== document.documentElement) {
        if (cur.classList && cur.classList.contains('pi-hf-clip-hidden')) { hidden = true; break; }
        var cs = window.getComputedStyle(cur);
        if (!cs || cs.display === 'none') { hidden = true; break; }
        if (cur !== vv && cs.visibility === 'hidden') { hidden = true; break; }
        var o = parseFloat(cs.opacity);
        if (isFinite(o)) op *= Math.max(0, Math.min(1, o));
        var zv = parseInt(cs.zIndex, 10);
        if (isFinite(zv) && zv > z) z = zv;
        chain.unshift(cur);
        styles.unshift(cs);
        cur = cur.parentElement;
      }
      if (hidden) continue;
      var inWin = 1;
      var st = parseSec(vv.getAttribute('data-start'));
      var dur = parseSec(vv.getAttribute('data-duration'));
      var en = parseSec(vv.getAttribute('data-end'));
      if (en === null && st !== null && dur !== null) en = st + dur;
      if (st !== null && sec < st - 0.001) inWin = 0;
      if (en !== null && sec > en + 0.001) inWin = 0;
      var score = inWin * 1000 + (op > 0.001 ? 100 : 0) + op * 10 + z * 0.01 + i * 0.0001;
      if (score > bestScore) { bestScore = score; best = { el: vv, chain: chain, styles: styles, domIdx: i }; }
      fallback = { el: vv, chain: chain, styles: styles, domIdx: i };
    }
    return best || fallback;
  }
  function __piComputeVideoWinSig(vids, sec){
    var out = '';
    for (var i = 0; i < vids.length; i++) {
      var vv = vids[i];
      var hidden = (vv.classList && vv.classList.contains('pi-hf-clip-hidden')) ? 1 : 0;
      var st = parseSec(vv.getAttribute('data-start'));
      var dur = parseSec(vv.getAttribute('data-duration'));
      var en = parseSec(vv.getAttribute('data-end'));
      if (en === null && st !== null && dur !== null) en = st + dur;
      var inWin = 1;
      if (st !== null && sec < st - 0.001) inWin = 0;
      if (en !== null && sec > en + 0.001) inWin = 0;
      out += hidden + ':' + inWin + ',';
    }
    return out;
  }
  function __piExtractVideoGpuState(){
    try {
      var vids = document.getElementsByTagName('video');
      if (!vids || vids.length === 0) return '';
      if (__piDomObserver) { try { drainDomMutations(__piDomObserver.takeRecords()); } catch(_){} }
      var secNow = (window.__piStudioTimeMs || 0) / 1000.0;
      var vCacheKey = __piVideoChainDirtyRev + '|' + __piLastVideoAnimSig + '|' + __piComputeVideoWinSig(vids, secNow);
      if (__piVideoFxCacheValid && vCacheKey === __piVideoFxCacheKey) {
        return __piVideoFxCachePayload;
      }
      var sel = __piSelectActiveVideo();
      if (!sel) {
        __piVideoInFlow = false;
        __piVideoFxCacheValid = true;
        __piVideoFxCacheKey = vCacheKey;
        __piVideoFxCachePayload = '';
        return '';
      }
      var outOfFlow = false;
      for (var pki = 0; pki < sel.styles.length; pki++) {
        var posVal = sel.styles[pki] && sel.styles[pki].position;
        if (posVal === 'fixed' || posVal === 'absolute') {
          outOfFlow = true;
          break;
        }
      }
      __piVideoInFlow = !outOfFlow;
      var outPayload = __piExtractVideoStateFor(sel, sel.domIdx);
      __piVideoFxCacheValid = true;
      __piVideoFxCacheKey = vCacheKey;
      __piVideoFxCachePayload = outPayload;
      return outPayload;
    } catch(e) { return ''; }
  }
  function __piExtractVideoStateFor(sel, domIdx){
    try {
      var active = sel.el;
      var canvasW = (typeof __piRenderW === 'number' && __piRenderW > 0) ? __piRenderW : (window.innerWidth || 720);
      var canvasH = (typeof __piRenderH === 'number' && __piRenderH > 0) ? __piRenderH : (window.innerHeight || 1280);
      var chain = sel.chain;
      var selStyles = sel.styles;
      var M = __piMat4Id();
      var opacity = 1.0;
      var backfaceHidden = false;
      var filterParts = [];
      var blendMode = 0;
      var maskToken = '';
      var clipL = 0, clipT = 0, clipR = 1, clipB = 1;
      var clipRadii = [0, 0, 0, 0];
      var hasAncestorClipRect = false;
      var localShapeToken = '';
      var prevEl = null, prevOffsetParent = null, prevOffX = 0, prevOffY = 0;
      var pendingPersp = null;
      for (var k = 0; k < chain.length; k++) {
        var e = chain[k];
        var cs = selStyles[k] || window.getComputedStyle(e);
        var ox = 0, oy = 0;
        var curOp = e.offsetParent || null;
        var curOx = e.offsetLeft || 0, curOy = e.offsetTop || 0;
        if (e !== document.documentElement) {
          if (curOp === prevEl) {
            ox = curOx + (prevEl ? (prevEl.clientLeft || 0) : 0);
            oy = curOy + (prevEl ? (prevEl.clientTop || 0) : 0);
          } else if (curOp === prevOffsetParent) {
            ox = curOx - prevOffX;
            oy = curOy - prevOffY;
          } else {
            ox = curOx;
            oy = curOy;
          }
        }
        prevEl = e; prevOffsetParent = curOp; prevOffX = curOx; prevOffY = curOy;
        if (pendingPersp) {
          M = __piMat4Mul(M, pendingPersp);
          pendingPersp = null;
        }
        var ew = e.offsetWidth || canvasW;
        var eh = e.offsetHeight || canvasH;
        if (e === active && ew === 300 && eh === 150 && (!e.style.width && !e.style.height)) {
          ew = canvasW; eh = canvasH;
        }
        var local = __piMat4Trans(ox, oy, 0);
        var eTf = __piBuildElementTransformMatrix(cs, ew, eh);
        if (eTf && !__piIsMat4Id(eTf)) {
          var to = (cs.transformOrigin || '50% 50%').split(/\s+/);
          var tox = to[0] ? (to[0].indexOf('%') >= 0 ? parseFloat(to[0]) * ew / 100 : __piVidNum(to[0])) : ew * 0.5;
          var toy = to[1] ? (to[1].indexOf('%') >= 0 ? parseFloat(to[1]) * eh / 100 : __piVidNum(to[1])) : eh * 0.5;
          var toz = to[2] ? __piVidNum(to[2]) : 0;
          local = __piMat4Mul(local, __piMat4Trans(tox, toy, toz));
          local = __piMat4Mul(local, eTf);
          local = __piMat4Mul(local, __piMat4Trans(-tox, -toy, -toz));
        }
        M = __piMat4Mul(M, local);
        // Ancestor perspective applies to children in this element's coordinate space
        var persp = cs.perspective;
        if (persp && persp !== 'none') {
          var pd = parseFloat(persp);
          if (isFinite(pd) && pd > 1) {
            var po = (cs.perspectiveOrigin || '50% 50%').split(/\s+/);
            var pox = po[0] ? (po[0].indexOf('%') >= 0 ? parseFloat(po[0]) * ew / 100 : __piVidNum(po[0])) : ew * 0.5;
            var poy = po[1] ? (po[1].indexOf('%') >= 0 ? parseFloat(po[1]) * eh / 100 : __piVidNum(po[1])) : eh * 0.5;
            pendingPersp = __piMat4Mul(__piMat4Trans(pox, poy, 0), __piMat4Mul(__piMat4Persp(pd), __piMat4Trans(-pox, -poy, 0)));
          }
        }
        if (cs.backfaceVisibility === 'hidden') backfaceHidden = true;
        var op = parseFloat(cs.opacity);
        if (isFinite(op)) opacity *= Math.max(0, Math.min(1, op));
        var eflt = cs.filter || 'none';
        if (eflt && eflt !== 'none') filterParts.unshift(eflt);
        if (blendMode === 0) {
          var bm = __piParseBlendMode(cs.mixBlendMode);
          if (bm > 0) blendMode = bm;
        }
        var emask = cs.maskImage || cs.webkitMaskImage || 'none';
        if (emask && emask !== 'none') {
          var mt = __piParseMaskGradient(emask, M, canvasW, canvasH, ew, eh);
          if (mt) maskToken = mt;
        }
        var ovX = cs.overflowX || cs.overflow || 'visible';
        var ovY = cs.overflowY || cs.overflow || 'visible';
        var isClippedOv = (e !== document.documentElement && e !== document.body) &&
          (ovX === 'hidden' || ovX === 'clip' || ovY === 'hidden' || ovY === 'clip');
        var eRad = __piParseCornerRadiiPx(cs, ew, eh);
        var hasRad = eRad[0] > 0.25 || eRad[1] > 0.25 || eRad[2] > 0.25 || eRad[3] > 0.25;
        var isEllRad = hasRad && __piIsFullEllipseRadius(cs, ew, eh);
        if (isClippedOv || (e === active && hasRad)) {
          if (isEllRad) {
            localShapeToken = __piBuildLocalShapeToken('none', M, canvasW, canvasH, ew, eh, null, true);
          } else if (__piIsMat4AxisAligned2D(M)) {
            if (e === active && hasRad && hasAncestorClipRect && !localShapeToken) {
              localShapeToken = __piBuildLocalShapeToken('none', M, canvasW, canvasH, ew, eh, eRad, false);
            } else {
              var lPx = M[3], tPx = M[7], rPx = lPx + ew * M[0], bPx = tPx + eh * M[5];
              clipL = Math.max(clipL, lPx / canvasW);
              clipT = Math.max(clipT, tPx / canvasH);
              clipR = Math.min(clipR, rPx / canvasW);
              clipB = Math.min(clipB, bPx / canvasH);
              if (e !== active) hasAncestorClipRect = true;
              if (hasRad) {
                var sRad = Math.min(M[0], M[5]);
                for (var ri2 = 0; ri2 < 4; ri2++) {
                  clipRadii[ri2] = Math.max(clipRadii[ri2], eRad[ri2] * sRad);
                }
              }
            }
          } else {
            localShapeToken = __piBuildLocalShapeToken('none', M, canvasW, canvasH, ew, eh, eRad, false);
          }
        }
        var ecp = cs.clipPath || cs.webkitClipPath || 'none';
        if (ecp && ecp !== 'none') {
          var st = __piBuildLocalShapeToken(ecp, M, canvasW, canvasH, ew, eh, null, false);
          if (st) localShapeToken = st;
        }
      }
      var boxW = active.offsetWidth || canvasW;
      var boxH = active.offsetHeight || canvasH;
      if (boxW === 300 && boxH === 150 && (!active.style.width && !active.style.height)) {
        boxW = canvasW; boxH = canvasH;
      }
      var nat = null;
      var natKey = active.id || (typeof domIdx === 'number' ? ('video_' + domIdx) : '');
      if (typeof __piVideoNatural === 'object' && __piVideoNatural && natKey && __piVideoNatural[natKey]) {
        nat = __piVideoNatural[natKey];
      }
      var nw = (nat && nat[0] > 0) ? nat[0] : canvasW;
      var nh = (nat && nat[1] > 0) ? nat[1] : canvasH;
      var acs = selStyles.length ? selStyles[selStyles.length - 1] : window.getComputedStyle(active);
      var fit = ((acs.objectFit || 'fill') + '').toLowerCase();
      var pos = ((acs.objectPosition || '50% 50%') + '').trim().split(/\s+/);
      function posOffset(p, slack){
        if (!p) return slack * 0.5;
        var ps = String(p).trim().toLowerCase();
        if (ps === 'left' || ps === 'top') return 0;
        if (ps === 'right' || ps === 'bottom') return slack;
        if (ps === 'center') return slack * 0.5;
        if (ps.indexOf('%') >= 0) { var pct = parseFloat(ps); return isFinite(pct) ? slack * (pct / 100) : slack * 0.5; }
        var pv = parseFloat(ps);
        return isFinite(pv) ? pv : slack * 0.5;
      }
      var fitS = Math.min(canvasW / nw, canvasH / nh);
      var fw = nw * fitS, fh = nh * fitS;
      var fOffX = (canvasW - fw) / 2, fOffY = (canvasH - fh) / 2;
      // Forward B: uTexSampler DOM UV [0..1] -> local <video> pixel coords
      var B;
      var overflowsBox = false;
      if (fit === 'cover' || fit === 'contain' || fit === 'scale-down' || fit === 'none') {
        var s = 1;
        if (fit !== 'none') {
          s = (fit === 'cover') ? Math.max(boxW / nw, boxH / nh) : Math.min(boxW / nw, boxH / nh);
          if (fit === 'scale-down') s = Math.min(1, s);
        }
        var dw = nw * s, dh = nh * s;
        if (dw > boxW + 0.5 || dh > boxH + 0.5) overflowsBox = true;
        var ox2 = posOffset(pos[0], boxW - dw), oy2 = posOffset(pos[1], boxH - dh);
        var kk = s / fitS;
        B = [kk * canvasW, 0, ox2 - kk * fOffX,  0, kk * canvasH, oy2 - kk * fOffY,  0, 0, 1];
      } else {
        var kx = (boxW / fw) * canvasW, ky = (boxH / fh) * canvasH;
        B = [kx, 0, -fOffX * boxW / fw,  0, ky, -fOffY * boxH / fh,  0, 0, 1];
      }
      if (overflowsBox && !localShapeToken) {
        if (__piIsMat4AxisAligned2D(M)) {
          clipL = Math.max(clipL, M[3] / canvasW);
          clipT = Math.max(clipT, M[7] / canvasH);
          clipR = Math.min(clipR, (M[3] + boxW * M[0]) / canvasW);
          clipB = Math.min(clipB, (M[7] + boxH * M[5]) / canvasH);
        } else {
          localShapeToken = __piBuildLocalShapeToken('none', M, canvasW, canvasH, boxW, boxH, __piParseCornerRadiiPx(acs, boxW, boxH), __piIsFullEllipseRadius(acs, boxW, boxH));
        }
      }
      var M3 = [M[0], M[1], M[3],  M[4], M[5], M[7],  M[12], M[13], M[15]];
      var Sinv = [1/canvasW, 0, 0,  0, 1/canvasH, 0,  0, 0, 1];
      var H = __piMat3Mul(Sinv, __piMat3Mul(M3, B));
      var hId = Math.abs(H[0]-1)<1e-4 && Math.abs(H[1])<1e-4 && Math.abs(H[2])<1e-4 &&
                Math.abs(H[3])<1e-4 && Math.abs(H[4]-1)<1e-4 && Math.abs(H[5])<1e-4 &&
                Math.abs(H[6])<1e-4 && Math.abs(H[7])<1e-4 && Math.abs(H[8]-1)<1e-4;
      var cId = clipL <= 1e-4 && clipT <= 1e-4 && clipR >= 0.9999 && clipB >= 0.9999;
      var rId = clipRadii[0] <= 0.25 && clipRadii[1] <= 0.25 && clipRadii[2] <= 0.25 && clipRadii[3] <= 0.25;
      var filterStr = filterParts.join(' ').replace(/[;~]/g, ' ').trim();
      var outPayload = '';
      if (!(hId && cId && rId && !localShapeToken && !maskToken && blendMode === 0 && !filterStr && opacity >= 0.999 && !backfaceHidden)) {
        var hTok = hId ? 'I' : H.map(__piFmt5).join(',');
        var opTok = __piFmt5(opacity) + (backfaceHidden ? 'b' : '');
        var clipTok = cId ? 'I' : [clipL, clipT, clipR, clipB].map(__piFmt5).join(',');
        var radTok = rId ? 'I' : clipRadii.map(__piFmt5).join(',');
        outPayload = [hTok, opTok, clipTok, radTok, localShapeToken, maskToken, String(blendMode), filterStr].join('~');
      }
      return outPayload;
    } catch(e) { return ''; }
  }
  function __piExtractAllVideoGpuStates(){
    try {
      var vids = document.getElementsByTagName('video');
      if (!vids || vids.length === 0) return { ids: [], states: [] };
      if (__piDomObserver) { try { drainDomMutations(__piDomObserver.takeRecords()); } catch(_){} }
      var ids = [];
      var states = [];
      for (var i = 0; i < vids.length; i++) {
        var vv = vids[i];
        ids.push(vv.id || ('video_' + i));
        var cur = vv, hidden = false, chain = [], styles = [];
        while (cur && cur !== document.documentElement) {
          if (cur.classList && cur.classList.contains('pi-hf-clip-hidden')) { hidden = true; break; }
          var cs = window.getComputedStyle(cur);
          if (!cs || cs.display === 'none') { hidden = true; break; }
          if (cur !== vv && cs.visibility === 'hidden') { hidden = true; break; }
          chain.unshift(cur);
          styles.unshift(cs);
          cur = cur.parentElement;
        }
        if (hidden) {
          states.push('I~0~I~I~~~0~');
        } else {
          states.push(__piExtractVideoStateFor({ el: vv, chain: chain, styles: styles }, i));
        }
      }
      return { ids: ids, states: states };
    } catch(e) {
      return { ids: [], states: [] };
    }
  }
  function __piPresampleAllVideoStates(timesMs){
    window.__piMultiVideoPresampleDone = 0;
    window.__piMultiVideoPresampleResult = '';
    if (!Array.isArray(timesMs) || timesMs.length === 0) {
      window.__piMultiVideoPresampleResult = JSON.stringify({ ids: [], frames: [] });
      window.__piMultiVideoPresampleDone = 1;
      return;
    }
    var allIds = null;
    var allFrames = [];
    var idx = 0;
    var chunkSize = 20;
    function finish(){
      try {
        window.__piMultiVideoPresampleResult = JSON.stringify({ ids: allIds || [], frames: allFrames });
      } catch(e) {
        window.__piMultiVideoPresampleResult = '{"ids":[],"frames":[]}';
      }
      window.__piMultiVideoPresampleDone = 1;
    }
    function recordAndAdvance(){
      var snap = __piExtractAllVideoGpuStates();
      if (allIds === null) allIds = snap.ids;
      allFrames.push(snap.states);
      idx++;
    }
    function waitPendingThenContinue(startedAt){
      if ((window.__piStudioSeekPending || 0) <= 0 || (Date.now() - startedAt) >= 400) {
        recordAndAdvance();
        setTimeout(stepChunk, 0);
      } else {
        setTimeout(function(){ waitPendingThenContinue(startedAt); }, 10);
      }
    }
    function stepChunk(){
      var count = 0;
      while (idx < timesMs.length && count < chunkSize) {
        try {
          window.__piStudioSeek(timesMs[idx], false);
        } catch(e) {}
        if ((window.__piStudioSeekPending || 0) > 0) {
          waitPendingThenContinue(Date.now());
          return;
        }
        recordAndAdvance();
        count++;
      }
      if (idx < timesMs.length) {
        setTimeout(stepChunk, 0);
      } else {
        finish();
      }
    }
    stepChunk();
  }
  window.__piExtractVideoGpuState = __piExtractVideoGpuState;
  window.__piExtractAllVideoGpuStates = __piExtractAllVideoGpuStates;
  window.__piPresampleAllVideoStates = __piPresampleAllVideoStates;
  function __piAppendVideoFx(sig){
    try { var p = __piExtractVideoGpuState(); return p ? (sig + '|V:' + p) : sig; } catch(e) { return sig; }
  }
  window.__piStudioSeek = function(ms, forceRepaint){
    __piSeekVideoOnlyMap = (typeof Map === 'function') ? new Map() : null;
    try {
    window.__piStudioTimeMs = ms;
    var sec = ms / 1000.0;
    window.__hfThreeTime = sec;
    window.__hfTypegpuTime = sec;
    var pendingPromises = [];
    var clipSig = syncTimedClips(sec);
    // CRITICAL: If a timed clip/badge/stamp just became visible (display:none -> visible),
    // flush layout BEFORE document.getAnimations() so Blink instantiates its CSS animations
    // immediately instead of leaving them un-seeked at keyframe 0% (opacity: 0) on cold stills!
    if (clipSig !== __piLastClipSig) {
      try { if (document.body) void document.body.offsetHeight; } catch(e){}
    }
    if (clipSig !== __piLastClipSig || !__piPaintedOnce || forceRepaint) {
      try {
        var vImgs = document.images;
        if (vImgs && vImgs.length > 0) {
          var forceDec = Boolean(forceRepaint);
          for (var vi = 0; vi < vImgs.length; vi++) {
            var vim = vImgs[vi];
            var vSrc = vim.currentSrc || vim.src || '';
            if (!vSrc) continue;
            if (!forceDec && __piDecodedImgs && __piDecodedImgs.has(vim) && (!__piDecodedSrc || __piDecodedSrc.get(vim) === vSrc)) continue;
            if (vim.closest && vim.closest('.pi-hf-clip-hidden')) continue;
            var vdp = __piDecodeImg(vim, 4000, forceDec);
            if (vdp) pendingPromises.push(vdp);
          }
        }
      } catch(e){}
    }
    try {
      if (window.gsap && window.gsap.globalTimeline) {
        window.gsap.globalTimeline.pause();
        window.gsap.globalTimeline.time(sec, false);
      }
    } catch(e){}
    function syncDocAnimations(){
      var vAnimParts = [];
      __piLastAnims = null;
      try {
        if (__piDomObserver) { drainDomMutations(__piDomObserver.takeRecords()); }
        if (__piDomObserver && __piZeroAnimsCache && __piAnyMutRev === __piZeroAnimsMutRev && __piAnimStructRev === __piZeroAnimsStructRev) {
          __piLastAnims = [];
          __piLastVideoAnimSig = '';
          return;
        }
        if (document.getAnimations) {
          var anims = document.getAnimations();
          __piLastAnims = anims;
          if (anims.length === 0 && __piDomObserver) {
            __piZeroAnimsCache = true;
            __piZeroAnimsMutRev = __piAnyMutRev;
            __piZeroAnimsStructRev = __piAnimStructRev;
          } else {
            __piZeroAnimsCache = false;
          }
          for (var i = 0; i < anims.length; i++) {
            try {
              var a = anims[i];
              var localMs = ms;
              var tgt = a.effect && a.effect.target;
              if (tgt && tgt.closest) {
                var clipEl = tgt.closest('.clip[data-start], [data-clip-id][data-start], [data-scene-id][data-start], [data-start][data-duration], [data-start][data-end]');
                if (clipEl && !clipEl.hasAttribute('data-composition-id')) {
                  var cs = parseSec(clipEl.getAttribute('data-start'));
                  if (cs !== null && cs > 0) localMs = Math.max(0, ms - cs * 1000.0);
                }
              }
              a.pause();
              a.currentTime = localMs;
              if (__piTransparentBg && tgt && (tgt.tagName === 'VIDEO' || (tgt.getElementsByTagName && tgt.getElementsByTagName('video').length > 0))) {
                var vct = a.effect && a.effect.getComputedTiming ? a.effect.getComputedTiming() : null;
                var vprog = (vct && vct.progress != null && !isNaN(vct.progress)) ? Math.round(vct.progress * 100000) : 'n';
                var viter = (vct && vct.currentIteration != null && !isNaN(vct.currentIteration)) ? vct.currentIteration : 'n';
                vAnimParts.push(vprog + ':' + viter);
              }
            } catch(e){}
          }
        }
      } catch(e){}
      __piLastVideoAnimSig = vAnimParts.join(',');
    }
    syncDocAnimations();
    try {
      var lotties = [];
      if (Array.isArray(window.__hfLottie)) lotties = lotties.concat(window.__hfLottie);
      if (window.lottie && typeof window.lottie.getRegisteredAnimations === 'function') {
        var reg = window.lottie.getRegisteredAnimations();
        if (Array.isArray(reg)) {
          for (var rli = 0; rli < reg.length; rli++) {
            if (lotties.indexOf(reg[rli]) < 0) lotties.push(reg[rli]);
          }
        }
      }
      for (var li = 0; li < lotties.length; li++) {
        var lp = lotties[li];
        if (!lp) continue;
        if (typeof lp.goToAndStop === 'function') {
          lp.goToAndStop(ms, false);
        } else if (typeof lp.setFrame === 'function') {
          var total = Number(lp.totalFrames || 0);
          var dur = Number(lp.duration || 0);
          if (total > 0 && dur > 0) {
            var frac = lp.loop ? ((sec % dur) / dur) : Math.min(1, Math.max(0, sec / dur));
            lp.setFrame(frac * (total - 1));
          }
        }
      }
    } catch(e){}
    try {
      var animes = [];
      if (Array.isArray(window.__hfAnime)) animes = animes.concat(window.__hfAnime);
      if (window.anime && Array.isArray(window.anime.running)) {
        for (var rai = 0; rai < window.anime.running.length; rai++) {
          if (animes.indexOf(window.anime.running[rai]) < 0) animes.push(window.anime.running[rai]);
        }
      }
      for (var ai = 0; ai < animes.length; ai++) {
        var an = animes[ai];
        if (an && typeof an.seek === 'function') an.seek(ms);
      }
    } catch(e){}
    try {
      var fsrcs = window.__piGetFrameSources ? window.__piGetFrameSources() : [];
      for (var fsi = 0; fsi < fsrcs.length; fsi++) {
        var pfs = fsrcs[fsi].seek(sec);
        if (pfs && typeof pfs.then === 'function') pendingPromises.push(pfs);
      }
    } catch(e){}
    try {
      if (window.__timelines && typeof window.__timelines === 'object') {
        var keys = Object.keys(window.__timelines);
        for (var k = 0; k < keys.length; k++) {
          var tl = window.__timelines[keys[k]];
          if (tl && typeof tl.pause === 'function' && typeof tl.time === 'function') {
            tl.pause(); tl.time(sec, false);
          }
        }
      }
    } catch(e){}
    if (__piDomObserver) { try { drainDomMutations(__piDomObserver.takeRecords()); } catch(_){} }
    var __piPreUserAnimRev = __piAnimStructRev;
    try {
      window.dispatchEvent(new CustomEvent('hf-seek', {
        detail: {
          time: sec,
          ms: ms,
          waitUntil: function(p) {
            if (p && typeof p.then === 'function') pendingPromises.push(p);
          }
        }
      }));
    } catch(e){}
    try { if (typeof window.__piSeek === 'function') window.__piSeek(ms); } catch(e){}
    try { if (typeof window.__hfSeek === 'function') window.__hfSeek(ms); } catch(e){}
    try { if (window.__hf && typeof window.__hf.seek === 'function') window.__hf.seek(ms); } catch(e){}
    try { if (window.__hyperframes && typeof window.__hyperframes.seek === 'function') window.__hyperframes.seek(ms); } catch(e){}
    try { if (typeof window.__hyperframesSeek === 'function') window.__hyperframesSeek(ms); } catch(e){}
    try { if (typeof window.seekTo === 'function') window.seekTo(sec); } catch(e){}
    // Drain mutations caused by user seek hooks (hf-seek / __hf.seek / __piSeek / seekTo) so
    // dynamically inserted/swapped <img> elements decode before stamp commit and newly triggered
    // CSS animations are paused and seeked deterministically — without forcing a duplicate
    // document.getAnimations() or querySelectorAll('img') on plain style/text frames.
    try {
      if (__piDomObserver) { drainDomMutations(__piDomObserver.takeRecords()); }
      var postImgs = document.images;
      if (postImgs && postImgs.length > 0) {
        for (var pvi = 0; pvi < postImgs.length; pvi++) {
          var pim = postImgs[pvi];
          var pSrc = pim.currentSrc || pim.src || '';
          if (!pSrc) continue;
          if (__piDecodedImgs && __piDecodedImgs.has(pim) && (!__piDecodedSrc || __piDecodedSrc.get(pim) === pSrc)) continue;
          if (pim.closest && pim.closest('.pi-hf-clip-hidden')) continue;
          var pvdp = __piDecodeImg(pim, 4000, false);
          if (pvdp) pendingPromises.push(pvdp);
        }
      }
      if (__piAnimStructRev !== __piPreUserAnimRev) {
        syncDocAnimations();
      }
    } catch(e){}
    try {
      if (document.fonts && document.fonts.status === 'loading' && document.fonts.ready) {
        pendingPromises.push(__piBounded(document.fonts.ready, 4000));
      }
    } catch(e){}
    if (pendingPromises.length > 0) {
      __piPaintedOnce = true;
      __piLastClipSig = clipSig;
      __piLastVisualSig = null;
      window.__piStudioSeekPending = pendingPromises.length;
      Promise.all(pendingPromises.map(function(p){ return Promise.resolve(p).catch(function(){}); })).then(function(){
        if (__piTransparentBg) __piVideoChainDirtyRev++;
        window.__piStudioSeekPending = 0;
      });
      return __piAppendVideoFx('2');
    }
    window.__piStudioSeekPending = 0;
    var visualSig = computeVisualFrameSig(clipSig);
    if (!forceRepaint && __piPaintedOnce && visualSig !== null && visualSig === __piLastVisualSig) {
      return __piAppendVideoFx('3');
    }
    __piPaintedOnce = true;
    __piLastClipSig = clipSig;
    __piLastVisualSig = visualSig;
    if (__piReportDirtyBand) {
      return __piAppendVideoFx('1:' + computeVisibleVerticalBand());
    }
    return __piAppendVideoFx('1');
    } finally {
      __piSeekVideoOnlyMap = null;
      __piLastAnims = null;
    }
  };
  function transparentizeVideoAncestors(){
    if (!__piTransparentBg) return;
    try {
      var videos = document.querySelectorAll('video');
      for (var i = 0; i < videos.length; i++) {
        var cur = videos[i].parentElement;
        while (cur && cur !== document.documentElement) {
          if (cur.getAttribute && cur.getAttribute('data-keep-bg') !== 'true') {
            if (cur.style.getPropertyValue('background-color') !== 'transparent') {
              cur.style.setProperty('background', 'transparent', 'important');
              cur.style.setProperty('background-color', 'transparent', 'important');
              cur.style.setProperty('background-image', 'none', 'important');
            }
          }
          cur = cur.parentElement;
        }
      }
    } catch(e){}
  }
  function silenceDomMedia(){
    if (__piSilencingMedia) return;
    __piSilencingMedia = true;
    try {
      var mediaEls = document.querySelectorAll('video,audio');
      for (var i = 0; i < mediaEls.length; i++) {
        var me = mediaEls[i];
        me.muted = true;
        try { me.volume = 0; } catch(e){}
        try { me.pause(); } catch(e){}
        if (me.tagName === 'VIDEO') {
          me.style.setProperty('visibility', 'hidden', 'important');
          me.style.setProperty('background', 'transparent', 'important');
        }
      }
      transparentizeVideoAncestors();
    } catch(e){} finally {
      __piSilencingMedia = false;
    }
  }
  document.addEventListener('DOMContentLoaded', function(){
    silenceDomMedia();
    syncTimedClips(window.__piStudioTimeMs / 1000.0);
    try {
      if (typeof MutationObserver === 'function' && document.documentElement) {
        __piDomObserver = new MutationObserver(drainDomMutations);
        __piDomObserver.observe(document.documentElement, {
          childList: true,
          subtree: true,
          attributes: true,
          attributeOldValue: true,
          characterData: true,
          characterDataOldValue: true
        });
      }
    } catch(e){}
  });
})();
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
