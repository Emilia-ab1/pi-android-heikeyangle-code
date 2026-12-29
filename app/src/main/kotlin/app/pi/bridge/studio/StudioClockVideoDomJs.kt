package app.pi.bridge.studio

/**
 * Pure-JS `<video>` DOM GPU state extractor and batch multi-video pre-sampler.
 */
internal object StudioClockVideoDomJs {
    internal const val SCRIPT: String = """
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
"""
}
