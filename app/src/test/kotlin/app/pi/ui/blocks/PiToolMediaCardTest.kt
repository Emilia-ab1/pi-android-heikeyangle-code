package app.pi.ui.blocks

import app.pi.protocol.ToolCall
import app.pi.protocol.ToolStatus
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PiToolMediaCardTest {

    @Test
    fun detectPimediaVideoCommand_matchesOnlyPimediaVideoSubcommands() {
        assertEquals(PimediaVideoAction.RENDER, detectPimediaVideoCommand("pimedia render spec.json --out out.mp4"))
        assertEquals(PimediaVideoAction.PREVIEW, detectPimediaVideoCommand("pimedia preview spec.json"))
        assertEquals(PimediaVideoAction.RENDER, detectPimediaVideoCommand("pimedia video spec.json"))
        assertEquals(PimediaVideoAction.RENDER, detectPimediaVideoCommand("pimedia studio render spec.json"))
        assertEquals(PimediaVideoAction.PREVIEW, detectPimediaVideoCommand("pimedia studio preview spec.json"))
        assertEquals(
            PimediaVideoAction.RENDER,
            detectPimediaVideoCommand("cd /work/demo && pimedia render spec.json --out /work/demo/out.mp4"),
        )
        assertEquals(
            PimediaVideoAction.RENDER,
            detectPimediaVideoCommand("PIMEDIA_HOST=127.0.0.1 node /opt/pi/pimedia.mjs render spec.json"),
        )
        assertEquals(
            PimediaVideoAction.RENDER,
            detectPimediaVideoCommand("pimedia preview a.json && pimedia render a.json"),
        )
        assertEquals(
            PimediaVideoAction.PREVIEW,
            detectPimediaVideoCommand("\"/opt/pi/pimedia\" preview \"my scene;1.json\""),
        )

        // Strict whitelist: ordinary shell commands and non-video pimedia actions must never match
        assertNull(detectPimediaVideoCommand(""))
        assertNull(detectPimediaVideoCommand("ls -la out.mp4"))
        assertNull(detectPimediaVideoCommand("echo \"pimedia render spec.json\""))
        assertNull(detectPimediaVideoCommand("grep pimedia render.log"))
        assertNull(detectPimediaVideoCommand("ffmpeg -i a.mp4 -c copy b.mp4"))
        assertNull(detectPimediaVideoCommand("pimedia check spec.json"))
        assertNull(detectPimediaVideoCommand("pimedia still spec.json --at 2s"))
        assertNull(detectPimediaVideoCommand("pimedia pdf spec.json"))
        assertNull(detectPimediaVideoCommand("pimedia media info clip.mp4"))
    }

    @Test
    fun extractToolRenderProgress_readsStudioLiveDetailsAndPimediaStdout() {
        val studioRender = ToolCall(
            key = "s1",
            ts = 100L,
            toolCallId = "s1",
            toolName = "studio",
            args = buildJsonObject { put("action", "render") },
            status = ToolStatus.Pending,
            liveDetails = buildJsonObject {
                put("progress", 42)
                put("stage", "tier2_hyperframes_oes")
            },
        )
        assertEquals(
            MediaRenderProgress(isPreview = false, progress = 42, stage = "tier2_hyperframes_oes"),
            extractToolRenderProgress(studioRender),
        )

        val studioPreviewWarmup = ToolCall(
            key = "s2",
            ts = 101L,
            toolCallId = "s2",
            toolName = "studio",
            args = buildJsonObject { put("action", "preview") },
            status = ToolStatus.Pending,
        )
        assertEquals(
            MediaRenderProgress(isPreview = true, progress = 0, stage = ""),
            extractToolRenderProgress(studioPreviewWarmup),
        )

        val studioCheck = studioRender.copy(args = buildJsonObject { put("action", "check") })
        assertNull(extractToolRenderProgress(studioCheck))
        assertNull(extractToolRenderProgress(studioRender.copy(status = ToolStatus.Success)))

        val bashPimedia = ToolCall(
            key = "b1",
            ts = 102L,
            toolCallId = "b1",
            toolName = "bash",
            args = buildJsonObject { put("command", "cd /work && pimedia render spec.json") },
            status = ToolStatus.Pending,
            output = "[pimedia] preparing: 0%\n[pimedia] tier2_hyperframes_oes: 31%\n[pimedia] tier2_hyperframes_oes: 67%\n",
        )
        assertEquals(
            MediaRenderProgress(isPreview = false, progress = 67, stage = "tier2_hyperframes_oes"),
            extractToolRenderProgress(bashPimedia),
        )

        val bashPimediaAt100 = bashPimedia.copy(output = "[pimedia] saving_to_gallery: 100%\n")
        assertEquals(99, extractToolRenderProgress(bashPimediaAt100)?.progress)

        val plainBash = ToolCall(
            key = "b2",
            ts = 103L,
            toolCallId = "b2",
            toolName = "bash",
            args = buildJsonObject { put("command", "echo '[pimedia] render: 50%'") },
            status = ToolStatus.Pending,
            output = "[pimedia] render: 50%\n",
        )
        assertNull(extractToolRenderProgress(plainBash))
    }

    @Test
    fun extractShellMediaOutputPath_parsesTrailingJsonOnlyForPimediaCommands() {
        val stdout = """
            [pimedia] preparing: 0%
            [pimedia] tier2_hyperframes_oes: 96%
            {
              "path": "/work/final.mp4",
              "outputPath": "/work/final.mp4",
              "hostPath": "/data/user/0/app.pi/files/work/final.mp4",
              "bytes": 2048000
            }
        """.trimIndent()

        assertEquals(
            "/data/user/0/app.pi/files/work/final.mp4",
            extractShellMediaOutputPath("pimedia render spec.json --out /work/final.mp4", stdout),
        )
        assertNull(extractShellMediaOutputPath("cat result.json", stdout))
        assertNull(extractShellMediaOutputPath("pimedia still spec.json", stdout))
    }

    @Test
    fun hasInlineMediaCard_matchesPendingAndSettledMediaWithoutDiskIo() {
        val pendingBashRender = ToolCall(
            key = "m1",
            ts = 1L,
            toolCallId = "m1",
            toolName = "bash",
            args = buildJsonObject { put("command", "pimedia preview scene.json") },
            status = ToolStatus.Pending,
        )
        assertTrue(hasInlineMediaCard(pendingBashRender))

        val settledStudio = ToolCall(
            key = "m2",
            ts = 2L,
            toolCallId = "m2",
            toolName = "studio",
            args = buildJsonObject { put("action", "render") },
            status = ToolStatus.Success,
            details = buildJsonObject { put("hostPath", "/data/user/0/app.pi/files/demo.mp4") },
        )
        assertTrue(hasInlineMediaCard(settledStudio))
        assertFalse(hasInlineMediaCard(settledStudio.copy(status = ToolStatus.Error)))

        val settledLs = ToolCall(
            key = "m3",
            ts = 3L,
            toolCallId = "m3",
            toolName = "bash",
            args = buildJsonObject { put("command", "ls -la") },
            status = ToolStatus.Success,
            output = "demo.mp4",
        )
        assertFalse(hasInlineMediaCard(settledLs))
    }
}
