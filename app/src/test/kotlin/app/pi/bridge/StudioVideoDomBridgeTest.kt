package app.pi.bridge

import app.pi.bridge.studio.StudioGpuEffects
import app.pi.bridge.studio.StudioVideoDomBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import app.pi.bridge.studio.StudioWebViewClockShim
import app.pi.bridge.studio.computeSeparableGaussianPlan

class StudioVideoDomBridgeTest {

    @Test
    fun `invert3x3RowMajor inverts perspective homography accurately and rejects singular matrices`() {
        val h = doubleArrayOf(
            0.85, 0.12, 0.08,
            -0.09, 0.92, 0.05,
            0.15, -0.04, 1.0,
        )
        val inv = StudioVideoDomBridge.invert3x3RowMajor(h)
        assertNotNull(inv)
        // Check H * inv is proportional to I
        val prod = DoubleArray(9)
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                prod[r * 3 + c] =
                    h[r * 3 + 0] * inv!![0 * 3 + c] +
                        h[r * 3 + 1] * inv[1 * 3 + c] +
                        h[r * 3 + 2] * inv[2 * 3 + c]
            }
        }
        val scale = prod[0]
        assertTrue(scale != 0.0)
        assertEquals(1.0, prod[4] / scale, 1e-6)
        assertEquals(1.0, prod[8] / scale, 1e-6)
        assertEquals(0.0, prod[1] / scale, 1e-6)
        assertEquals(0.0, prod[2] / scale, 1e-6)
        assertEquals(0.0, prod[3] / scale, 1e-6)
        assertEquals(0.0, prod[5] / scale, 1e-6)
        assertEquals(0.0, prod[6] / scale, 1e-6)
        assertEquals(0.0, prod[7] / scale, 1e-6)

        // Singular matrix returns null
        val singular = doubleArrayOf(1.0, 2.0, 3.0, 2.0, 4.0, 6.0, 0.0, 0.0, 1.0)
        assertNull(StudioVideoDomBridge.invert3x3RowMajor(singular))
    }

    @Test
    fun `parseVideoTransformPayload returns identity fast-path for blank or I`() {
        val s1 = StudioVideoDomBridge.parseVideoTransformPayload("", 1080)
        val s2 = StudioVideoDomBridge.parseVideoTransformPayload("I", 1080)
        assertFalse(s1.hasTransformOrClip)
        assertFalse(s1.hasColorFilter)
        assertEquals(0f, s1.blurPx, 1e-5f)
        assertFalse(s2.hasTransformOrClip)
        assertFalse(s2.hasColorFilter)
    }

    @Test
    fun `backface-visibility hidden zeroes opacity when forward homography flips orientation`() {
        // Simulates rotateY(180deg): x -> 1 - x (negative determinant)
        val backPayload = "-1,0,1,0,1,0,0,0,1~0.9b~I~I~~~0~"
        val backState = StudioVideoDomBridge.parseVideoTransformPayload(backPayload, 1080)
        assertEquals(0f, backState.opacity, 1e-5f)
        assertEquals(0f, backState.invRow0[3], 1e-5f)

        // Front-facing positive determinant preserves opacity
        val frontPayload = "0.8,0,0.1,0,0.8,0.1,0,0,1~0.9b~I~I~~~0~"
        val frontState = StudioVideoDomBridge.parseVideoTransformPayload(frontPayload, 1080)
        assertEquals(0.9f, frontState.opacity, 1e-5f)
    }

    @Test
    fun `4-corner border-radius maps TL TR BR BL to IQ order TR BR TL BL normalized by renderH`() {
        val payload = "I~1~0.1,0.2,0.9,0.8~10,20,30,40~~~0~"
        val st = StudioVideoDomBridge.parseVideoTransformPayload(payload, 1000)
        assertTrue(st.hasTransformOrClip)
        assertEquals(0.1f, st.clipRect[0], 1e-5f)
        assertEquals(0.2f, st.clipRect[1], 1e-5f)
        assertEquals(0.9f, st.clipRect[2], 1e-5f)
        assertEquals(0.8f, st.clipRect[3], 1e-5f)
        // IQ order: rTR=20/1000, rBR=30/1000, rTL=10/1000, rBL=40/1000
        assertEquals(0.02f, st.clipRadii[0], 1e-5f)
        assertEquals(0.03f, st.clipRadii[1], 1e-5f)
        assertEquals(0.01f, st.clipRadii[2], 1e-5f)
        assertEquals(0.04f, st.clipRadii[3], 1e-5f)
    }

    @Test
    fun `local-space shapes parse rounded rect, ellipse, and padded polygon vertices`() {
        // Triangle polygon (3 verts) should pad slots 3..7 with v0 so unrolled 8-edge shader is exact
        val polyPayload = "I~1~I~I~P:1,0,0,1,0,0,1.77778,0.5,0.0,1.0,1.0,0.0,1.0~~0~"
        val pst = StudioVideoDomBridge.parseVideoTransformPayload(polyPayload, 1080)
        assertEquals(StudioVideoDomBridge.SHAPE_POLYGON, pst.shapeType)
        assertEquals(0.5f, pst.polyPts[0], 1e-5f)
        assertEquals(0.0f, pst.polyPts[1], 1e-5f)
        assertEquals(1.0f, pst.polyPts[2], 1e-5f)
        assertEquals(1.0f, pst.polyPts[3], 1e-5f)
        assertEquals(0.0f, pst.polyPts[4], 1e-5f)
        assertEquals(1.0f, pst.polyPts[5], 1e-5f)
        // Padded slots 3..7 equal v0 (0.5, 0.0)
        for (vi in 3 until StudioVideoDomBridge.MAX_POLYGON_VERTICES) {
            assertEquals(0.5f, pst.polyPts[vi * 2], 1e-5f)
            assertEquals(0.0f, pst.polyPts[vi * 2 + 1], 1e-5f)
        }

        // Ellipse
        val ellPayload = "I~1~I~I~C:1,0,0,1,0,0,1.0,0.5,0.5,0.4,0.3~~0~"
        val est = StudioVideoDomBridge.parseVideoTransformPayload(ellPayload, 1080)
        assertEquals(StudioVideoDomBridge.SHAPE_ELLIPSE, est.shapeType)
        assertEquals(0.4f, est.clipShape[2], 1e-5f)
        assertEquals(0.3f, est.clipShape[3], 1e-5f)

        // Local rounded rect
        val rectPayload = "I~1~I~I~R:1,0,0,1,0,0,1.5,0.1,0.1,0.9,0.9,0.02,0.04,0.06,0.08~~0~"
        val rst = StudioVideoDomBridge.parseVideoTransformPayload(rectPayload, 1080)
        assertEquals(StudioVideoDomBridge.SHAPE_ROUNDED_RECT, rst.shapeType)
        assertEquals(0.04f, rst.clipShapeRadii[0], 1e-5f) // rTR
        assertEquals(0.06f, rst.clipShapeRadii[1], 1e-5f) // rBR
        assertEquals(0.02f, rst.clipShapeRadii[2], 1e-5f) // rTL
        assertEquals(0.08f, rst.clipShapeRadii[3], 1e-5f) // rBL
    }

    @Test
    fun `gradient masks and mix-blend-mode parse accurately`() {
        val payload = "I~1~I~I~~L:0,1,0.2,0.9,1,0~2~"
        val st = StudioVideoDomBridge.parseVideoTransformPayload(payload, 1080)
        assertTrue(st.hasTransformOrClip)
        assertEquals(StudioVideoDomBridge.MASK_LINEAR, st.maskType)
        assertEquals(1f, st.mask0[0], 1e-5f)
        assertEquals(0f, st.mask0[1], 1e-5f)
        assertEquals(1f, st.mask0[2], 1e-5f)
        assertEquals(0.2f, st.mask0[3], 1e-5f)
        assertEquals(0.9f, st.mask1[0], 1e-5f)
        assertEquals(1f, st.mask1[1], 1e-5f)
        assertEquals(0f, st.mask1[2], 1e-5f)
        assertEquals(2, st.blendMode)
        assertEquals(2f, st.invRow2[3], 1e-5f)
    }

    @Test
    fun `compileCssFilterChain supports W3C filter chain and caches identical strings`() {
        val f1 = StudioVideoDomBridge.compileCssFilterChain("brightness(1.2) contrast(1.1) grayscale(50%) blur(6px) opacity(0.8)")
        val f2 = StudioVideoDomBridge.compileCssFilterChain("brightness(1.2) contrast(1.1) grayscale(50%) blur(6px) opacity(0.8)")
        assertSame(f1, f2)
        assertFalse(f1.isIdentity)
        assertEquals(6f, f1.blurPx, 1e-4f)
        assertEquals(0.8f, f1.opacityMul, 1e-4f)
    }

    @Test
    fun `hasVideoDomVisualStyling detects styled video or wrapper and ignores plain video`() {
        val plainHtml = "<html><body><video src='a.mp4'></video><div>Hello</div></body></html>"
        assertFalse(StudioVideoDomBridge.hasVideoDomVisualStyling(plainHtml))

        val wrappedStyled = "<html><body><div style='transform:scale(1.1)'><video src='a.mp4'></video></div></body></html>"
        assertTrue(StudioVideoDomBridge.hasVideoDomVisualStyling(wrappedStyled))

        val cssStyled = "<html><head><style>.vw { filter: saturate(1.4); }</style></head><body><div class='vw'><video src='a.mp4'></video></div></body></html>"
        assertTrue(StudioVideoDomBridge.hasVideoDomVisualStyling(cssStyled))

        val customClassStyled = "<html><head><style>.hero-card { transform: scale(1.15); }</style></head><body><div class='hero-card'><video src='a.mp4'></video></div></body></html>"
        assertTrue(StudioVideoDomBridge.hasVideoDomVisualStyling(customClassStyled))

        val keyframeAnimated = "<html><head><style>@keyframes z{from{transform:scale(1)}to{transform:scale(1.2)}} #stage { animation: z 2s; }</style></head><body><div id='stage'><video src='a.mp4'></video></div></body></html>"
        assertTrue(StudioVideoDomBridge.hasVideoDomVisualStyling(keyframeAnimated))

        val unrelatedClassStyled = "<html><head><style>.caption { transform: translateY(10px); }</style></head><body><video src='a.mp4'></video><div class='caption'>Hi</div></body></html>"
        assertFalse(StudioVideoDomBridge.hasVideoDomVisualStyling(unrelatedClassStyled))
    }

    @Test
    fun `singular homography such as scale(0) or rotateY(90deg) hides video instead of flashing full-screen`() {
        val scaleZeroPayload = "0,0,0.5,0,0,0.5,0,0,1~1~I~I~~~0~"
        val st = StudioVideoDomBridge.parseVideoTransformPayload(scaleZeroPayload, 1080)
        assertEquals(0f, st.opacity, 1e-5f)
        assertTrue(st.hasTransformOrClip)
    }

    @Test
    fun `tilde-delimited payloads survive semicolon-joined atlas VB batch directives`() {
        val tile0 = "I~0.8~I~I~~~1~brightness(1.2)"
        val tile1 = "I~1~0,0,1,1~12,12,12,12~~~0~blur(4px)"
        val raw = "\"1|VB:$tile0;$tile1;I;\""
        val dir = StudioWebViewClockShim.parseSeekFrameDirective(raw, 1080)
        assertEquals(1, dir.statusCode)
        val batch = dir.videoBatchPayload!!.split(';')
        assertEquals(4, batch.size)
        val s0 = StudioVideoDomBridge.parseVideoTransformPayload(batch[0], 1080)
        val s1 = StudioVideoDomBridge.parseVideoTransformPayload(batch[1], 1080)
        val s2 = StudioVideoDomBridge.parseVideoTransformPayload(batch[2], 1080)
        assertEquals(0.8f, s0.opacity, 1e-5f)
        assertEquals(1, s0.blendMode)
        assertTrue(s0.hasColorFilter)
        assertEquals(4f, s1.blurPx, 1e-5f)
        assertFalse(s2.hasTransformOrClip)
    }

    @Test
    fun `parseVideoTransformPayloadInto reuses arrays and resets identity without allocations`() {
        val payload = "0.8,0,0.1,0,0.8,0.1,0,0,1~0.9~0.1,0.2,0.9,0.8~10,20,30,40~~~0~"
        val out = StudioVideoDomBridge.VideoGpuTransformState.mutableIdentity()
        val arr0 = out.invRow0
        val arr1 = out.clipRect
        val arr2 = out.clipRadii
        val arr3 = out.colorRow0
        val st = StudioVideoDomBridge.parseVideoTransformPayloadInto(payload, 1000, out)
        assertSame(out, st)
        assertSame(arr0, st.invRow0)
        assertSame(arr1, st.clipRect)
        assertSame(arr2, st.clipRadii)
        assertEquals(0.9f, st.opacity, 1e-5f)
        assertEquals(0.1f, st.clipRect[0], 1e-5f)
        assertEquals(0.02f, st.clipRadii[0], 1e-5f)
        assertTrue(st.hasTransformOrClip)

        // Parsing empty/I into the same reused state must fully reset to identity in place.
        StudioVideoDomBridge.parseVideoTransformPayloadInto("", 1000, out)
        assertSame(arr0, out.invRow0)
        assertSame(arr3, out.colorRow0)
        assertFalse(out.hasTransformOrClip)
        assertFalse(out.hasColorFilter)
        assertEquals(1f, out.opacity, 1e-5f)
        assertEquals(0f, out.clipRect[0], 1e-5f)
        assertEquals(1f, out.clipRect[2], 1e-5f)
        assertEquals(0f, out.clipRadii[0], 1e-5f)
        assertEquals(1f, out.invRow0[0], 1e-5f)
        assertEquals(1f, out.invRow1[1], 1e-5f)
        assertEquals(1f, out.invRow2[2], 1e-5f)
    }

    @Test
    fun `parsePresampledMultiVideoTable supports id and index lookup, interns static payloads, and detects active FX`() {
        val circlePayload = "I~1~I~I~C:1,0,0,1,0,0,1.0,0.5,0.5,0.38,0.38~~0~"
        val hiddenPayload = "I~0~I~I~~~0~"
        val rawJson = """
            {
              "ids": ["bg", "pip"],
              "frames": [
                ["", "$circlePayload"],
                ["", "$circlePayload"],
                ["", "$hiddenPayload"]
              ]
            }
        """.trimIndent()
        val table = StudioVideoDomBridge.parsePresampledMultiVideoTable(
            rawJson = rawJson,
            renderHeight = 1080,
            fps = 30,
            startOffsetMs = 0L,
        )
        assertTrue(table != null)
        assertTrue(table!!.hasAnyFx)
        assertFalse(table.clipHasAnyFx("bg", 0))
        assertTrue(table.clipHasAnyFx("pip", 1))

        // Background clip stays identity across frames
        assertSame(StudioVideoDomBridge.VideoGpuTransformState.IDENTITY, table.lookup("bg", 0, 0L))
        assertSame(StudioVideoDomBridge.VideoGpuTransformState.IDENTITY, table.lookup("bg", 0, 33L))

        // Repeated static payload across frames 0 and 1 must be interned to the same state instance
        val pipF0 = table.lookup("pip", 1, 0L)
        val pipF1 = table.lookup("pip", 1, 33L)
        assertSame(pipF0, pipF1)
        assertEquals(StudioVideoDomBridge.SHAPE_ELLIPSE, pipF0.shapeType)
        assertEquals(0.38f, pipF0.clipShape[2], 1e-5f)

        // Fallback lookup by DOM index when clipId is unknown
        assertSame(pipF0, table.lookup("unknown_id", 1, 0L))

        // Frame 2 hidden payload sets opacity=0
        val pipF2 = table.lookup("pip", 1, 67L)
        assertEquals(0f, pipF2.opacity, 1e-5f)
        assertTrue(pipF2.hasTransformOrClip)

        // Identity-only table must report hasAnyFx=false so pipeline avoids unnecessary per-clip effects
        val plainTable = StudioVideoDomBridge.parsePresampledMultiVideoTable(
            rawJson = """{"ids":["v1","v2"],"frames":[["",""],["",""]]}""",
            renderHeight = 1080,
            fps = 30,
        )
        assertTrue(plainTable != null)
        assertFalse(plainTable!!.hasAnyFx)
        assertFalse(plainTable.clipHasAnyFx("v1", 0))
        assertFalse(plainTable.clipHasAnyFx("v2", 1))
    }

    @Test
    fun `injectDeterministicClockShim exposes multi-video pre-sample helpers`() {
        val html = "<!doctype html><html><head></head><body><video id='v1' src='a.mp4'></video></body></html>"
        val injected = StudioWebViewClockShim.injectDeterministicClockShim(
            html = html,
            authoredW = 1080,
            authoredH = 1920,
            renderW = 1080,
            renderH = 1920,
            transparentBg = true,
        )
        assertTrue(injected.contains("window.__piExtractAllVideoGpuStates"))
        assertTrue(injected.contains("window.__piPresampleAllVideoStates"))
        assertTrue(injected.contains("__piExtractVideoStateFor"))
    }

    @Test
    fun `multi-stop linear and radial gradient masks parse 2, 3, and 4 stops and reset cleanly`() {
        val out = StudioVideoDomBridge.VideoGpuTransformState.mutableIdentity()

        // 3-stop linear gradient: transparent (0) -> black (0.5) -> transparent (1.0)
        StudioVideoDomBridge.parseVideoTransformPayloadInto("I~1~I~I~~L:0,1,0,0.5,0,1,1,0~0~", 1080, out)
        assertTrue(out.hasTransformOrClip)
        assertEquals(StudioVideoDomBridge.MASK_LINEAR, out.maskType)
        assertEquals(0f, out.mask0[3], 1e-5f) // s0
        assertEquals(0.5f, out.mask1[0], 1e-5f) // s1
        assertEquals(0f, out.mask1[1], 1e-5f) // a0
        assertEquals(1f, out.mask1[2], 1e-5f) // a1
        assertEquals(3f, out.mask1[3], 1e-5f) // stopCount
        assertEquals(1f, out.mask2[0], 1e-5f) // s2
        assertEquals(0f, out.mask2[2], 1e-5f) // a2

        // 4-stop linear feathered band: transparent 0%, black 15%, black 85%, transparent 100%
        StudioVideoDomBridge.parseVideoTransformPayloadInto("I~1~I~I~~L:1,0,0,0.15,0,1,0.85,1,1,0~0~", 1080, out)
        assertEquals(StudioVideoDomBridge.MASK_LINEAR, out.maskType)
        assertEquals(4f, out.mask1[3], 1e-5f)
        assertEquals(0.15f, out.mask1[0], 1e-5f)
        assertEquals(0.85f, out.mask2[0], 1e-5f)
        assertEquals(1f, out.mask2[1], 1e-5f)
        assertEquals(1f, out.mask2[2], 1e-5f)
        assertEquals(0f, out.mask2[3], 1e-5f)

        // 3-stop radial gradient
        StudioVideoDomBridge.parseVideoTransformPayloadInto("I~1~I~I~~R:0.5,0.5,0,0.28284,0,1,0.7071,0~0~", 1080, out)
        assertEquals(StudioVideoDomBridge.MASK_RADIAL, out.maskType)
        assertEquals(2f, out.mask0[0], 1e-5f)
        assertEquals(3f, out.mask1[3], 1e-5f)
        assertEquals(0.28284f, out.mask1[0], 1e-4f)
        assertEquals(0.7071f, out.mask2[0], 1e-4f)
        assertEquals(0f, out.mask2[2], 1e-5f)

        // Clearing back to identity must reset mask0, mask1, mask2, and maskInv0..2
        StudioVideoDomBridge.parseVideoTransformPayloadInto("I", 1080, out)
        assertEquals(StudioVideoDomBridge.MASK_NONE, out.maskType)
        assertEquals(0f, out.mask0[0], 1e-5f)
        assertEquals(0f, out.mask1[3], 1e-5f)
        assertEquals(1f, out.mask2[0], 1e-5f)
        assertEquals(1f, out.mask2[3], 1e-5f)
        assertEquals(1f, out.maskInv0[0], 1e-5f)
        assertEquals(1f, out.maskInv1[1], 1e-5f)
        assertEquals(1f, out.maskInv2[2], 1e-5f)
    }

    @Test
    fun `computeSeparableGaussianPlan conserves energy and pyramids large blur radii`() {
        val small = computeSeparableGaussianPlan(2.0f, 1920, 1080)
        assertEquals(0, small.downsampleSteps)
        assertEquals(1920, small.workWidth)
        assertEquals(1080, small.workHeight)
        assertEquals(2.0f, small.effSigma, 1e-4f)
        val smallSum = small.w0 + 2f * (small.weights0.sum() + small.weights1.sum())
        assertEquals(1.0f, smallSum, 1e-4f)
        assertTrue(small.pairCount in 2..6)

        val large = computeSeparableGaussianPlan(64.0f, 1920, 1080)
        assertTrue("Large blur should downsample pyramid", large.downsampleSteps >= 4)
        assertTrue("Effective sigma must stay <= 4.5 for 13-tap 3-sigma coverage", large.effSigma <= 4.5f)
        val largeSum = large.w0 + 2f * (large.weights0.sum() + large.weights1.sum())
        assertEquals(1.0f, largeSum, 1e-4f)

        val extreme = computeSeparableGaussianPlan(256.0f, 1920, 1080)
        assertEquals(6, extreme.downsampleSteps)
        assertTrue(extreme.workWidth >= 16 && extreme.workHeight >= 16)
        assertTrue(extreme.effSigma <= 4.5f)
        val extSum = extreme.w0 + 2f * (extreme.weights0.sum() + extreme.weights1.sum())
        assertEquals(1.0f, extSum, 1e-4f)
    }

    @Test
    fun `3D projective shapes and 10-vertex star polygon preserve full homography and pad to 16 vertices`() {
        val out = StudioVideoDomBridge.VideoGpuTransformState.mutableIdentity()

        // 10-vertex 5-point star with non-affine projective row (0.12, -0.05, 1.0)
        val starVerts = "0.5,0.0,0.61,0.35,0.98,0.35,0.68,0.57,0.79,0.91,0.5,0.7,0.21,0.91,0.32,0.57,0.02,0.35,0.39,0.35"
        val starPayload = "I~1~I~I~P3:1.2,0.1,-0.1,0.05,1.1,-0.05,0.12,-0.05,1.0,1.77778,$starVerts~~0~"
        StudioVideoDomBridge.parseVideoTransformPayloadInto(starPayload, 1080, out)
        assertEquals(StudioVideoDomBridge.SHAPE_POLYGON, out.shapeType)
        assertEquals(10f, out.clipShape[0], 1e-5f)
        assertEquals(1.2f, out.clipInv0[0], 1e-5f)
        assertEquals(0.12f, out.clipInv2[0], 1e-5f)
        assertEquals(-0.05f, out.clipInv2[1], 1e-5f)
        assertEquals(1.0f, out.clipInv2[2], 1e-5f)
        assertEquals(1.77778f, out.clipInv1[3], 1e-4f)
        // Check 10th vertex (index 9: 0.39, 0.35) is preserved without truncation
        assertEquals(0.39f, out.polyPts[18], 1e-5f)
        assertEquals(0.35f, out.polyPts[19], 1e-5f)
        // Padded slots 10..15 equal v0 (0.5, 0.0)
        for (vi in 10 until StudioVideoDomBridge.MAX_POLYGON_VERTICES) {
            assertEquals(0.5f, out.polyPts[vi * 2], 1e-5f)
            assertEquals(0.0f, out.polyPts[vi * 2 + 1], 1e-5f)
        }

        // 3D projective ellipse (e.g. border-radius: 50% on 16:9 under perspective)
        val ellPayload = "I~1~I~I~C3:2,0,-0.5,0,2,-0.5,0.1,0,1,1.77778,0.5,0.5,0.5,0.5~~0~"
        StudioVideoDomBridge.parseVideoTransformPayloadInto(ellPayload, 1080, out)
        assertEquals(StudioVideoDomBridge.SHAPE_ELLIPSE, out.shapeType)
        assertEquals(0.1f, out.clipInv2[0], 1e-5f)
        assertEquals(0.5f, out.clipShape[2], 1e-5f)
        assertEquals(0.5f, out.clipShape[3], 1e-5f)

        // Resetting back to identity clears clipInv0..2
        StudioVideoDomBridge.parseVideoTransformPayloadInto("", 1080, out)
        assertEquals(StudioVideoDomBridge.SHAPE_NONE, out.shapeType)
        assertEquals(1f, out.clipInv0[0], 1e-5f)
        assertEquals(0f, out.clipInv2[0], 1e-5f)
        assertEquals(1f, out.clipInv2[2], 1e-5f)
    }

    @Test
    fun `element-local radial, conic, and PiP linear masks parse @invH homography accurately`() {
        val out = StudioVideoDomBridge.VideoGpuTransformState.mutableIdentity()

        // PiP bottom-right 50% box linear mask with element-local @invH
        StudioVideoDomBridge.parseVideoTransformPayloadInto(
            "I~1~I~I~~L:0,1,0,0.5,0,1,1,0@2,0,-1,0,2,-1,0,0,1~0~",
            1080,
            out,
        )
        assertEquals(StudioVideoDomBridge.MASK_LINEAR, out.maskType)
        assertEquals(2f, out.maskInv0[0], 1e-5f)
        assertEquals(-1f, out.maskInv0[2], 1e-5f)
        assertEquals(2f, out.maskInv1[1], 1e-5f)
        assertEquals(-1f, out.maskInv1[2], 1e-5f)
        assertEquals(3f, out.mask1[3], 1e-5f)

        // W3C circle closest-side radial mask on 16:9 box (E:)
        StudioVideoDomBridge.parseVideoTransformPayloadInto(
            "I~1~I~I~~E:0.5,0.5,3.55556,2,0,1,1,0@I~0~",
            1080,
            out,
        )
        assertEquals(StudioVideoDomBridge.MASK_RADIAL_LOCAL, out.maskType)
        assertEquals(3f, out.mask0[0], 1e-5f)
        assertEquals(3.55556f, out.maskInv0[3], 1e-4f) // invRx
        assertEquals(2f, out.maskInv1[3], 1e-4f) // invRy
        assertEquals(1f, out.maskInv0[0], 1e-5f) // @I resets invH to identity

        // W3C conic-gradient mask (C:) with startRad = pi/2 and aspect = 16/9
        StudioVideoDomBridge.parseVideoTransformPayloadInto(
            "I~1~I~I~~C:0.5,0.5,1.5708,1.77778,0,0.5,0,1,1,0@I~0~",
            1080,
            out,
        )
        assertEquals(StudioVideoDomBridge.MASK_CONIC, out.maskType)
        assertEquals(4f, out.mask0[0], 1e-5f)
        assertEquals(1.5708f, out.maskInv0[3], 1e-4f) // startRad
        assertEquals(1.77778f, out.maskInv1[3], 1e-4f) // aspect
        assertEquals(3f, out.mask1[3], 1e-5f) // 3 stops
        assertEquals(1f, out.mask2[0], 1e-5f) // s2
        assertEquals(0f, out.mask2[2], 1e-5f) // a2
    }

    @Test
    fun `compileCssFilterChain supports high blur up to 256px and high brightness up to 16x`() {
        val heavy = StudioVideoDomBridge.compileCssFilterChain("blur(120px) brightness(12) contrast(8) saturate(10)")
        assertEquals(120f, heavy.blurPx, 1e-4f)
        assertFalse(heavy.isIdentity)

        val clamped = StudioVideoDomBridge.compileCssFilterChain("blur(999px) brightness(99)")
        assertEquals(256f, clamped.blurPx, 1e-4f)
    }

    @Test
    fun `computeSeparableGaussianPlan handles NaN and Infinity sigma safely`() {
        val nanPlan = computeSeparableGaussianPlan(Float.NaN, 1920, 1080)
        assertTrue(nanPlan.effSigma.isFinite())
        assertTrue(nanPlan.w0.isFinite() && nanPlan.w0 > 0f)
        assertEquals(0, nanPlan.downsampleSteps)

        val infPlan = computeSeparableGaussianPlan(Float.POSITIVE_INFINITY, 1920, 1080)
        assertTrue(infPlan.effSigma.isFinite())
        assertTrue(infPlan.w0.isFinite() && infPlan.w0 > 0f)
    }

    @Test
    fun `injectDeterministicClockShim includes W3C at-position and CSS Color 4 gradient mask parsing`() {
        val shimmed = StudioWebViewClockShim.injectDeterministicClockShim(
            html = "<html><body><video src='a.mp4'></video></body></html>",
            authoredW = 1920,
            authoredH = 1080,
            renderW = 1920,
            renderH = 1080,
            transparentBg = true,
        )
        assertTrue(shimmed.contains("function parseAtPosition(atStr, boxW, boxH)"))
        assertTrue(shimmed.contains("function stripColorSpaceClause(s)"))
    }
}
