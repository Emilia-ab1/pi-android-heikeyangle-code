package app.pi.bridge.studio

/**
 * Pure-JS 3D/2D transform matrix, inverse homography, W3C CSS gradient mask,
 * and local-space clip-path / border-radius shape compiler for the GPU video bridge.
 */
internal object StudioClockCssGeometryJs {
    internal const val SCRIPT: String = """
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
"""
}
