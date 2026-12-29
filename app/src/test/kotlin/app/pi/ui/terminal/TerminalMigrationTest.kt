package app.pi.ui.terminal

import android.view.KeyEvent
import androidx.compose.ui.graphics.toArgb
import app.pi.ui.theme.PiPalette
import io.github.sagernet.libghostty.GhosttyExtraKeysState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalMigrationTest {

    @Test
    fun toGhosttyThemeBuilds256EntryPaletteWithOpaquePrecompositedSelection() {
        for (piPalette in listOf(PiPalette.Dark, PiPalette.Light)) {
            val term = TerminalPalette.of(piPalette)
            val theme = term.toGhosttyTheme()
            assertEquals(256, theme.palette.size)
            for (i in 0 until 16) {
                assertEquals("ANSI[$i] mismatch", term.ansi16[i], theme.palette[i])
            }
            for (i in 16 until 256) {
                assertNull("palette[$i] should defer to Ghostty xterm-256 default", theme.palette[i])
            }
            assertEquals(term.foreground.toArgb(), theme.foreground)
            assertEquals(term.background.toArgb(), theme.background)
            assertEquals(term.cursor.toArgb(), theme.cursorColor)
            assertEquals(term.foreground.toArgb(), theme.selectionForeground)
            val selBg = theme.selectionBackground
            assertNotNull(selBg)
            assertEquals("selectionBackground must be fully opaque", 0xFF, (selBg!! ushr 24) and 0xFF)
            assertNotEquals("selectionBackground should be distinct from background", theme.background, selBg)
            assertNotEquals("selectionBackground should be blended, not raw accent", term.accent.toArgb(), selBg)
        }
    }

    @Test
    fun keyBarCatalogAndModifiersUseStandardAndroidKeyEvents() {
        assertEquals(KeyEvent.META_CTRL_ON, TerminalBarKey.CTRL_C.metaMod)
        assertEquals('c', TerminalBarKey.CTRL_C.character)
        assertEquals(KeyEvent.META_CTRL_ON, TerminalBarKey.CTRL_D.metaMod)
        assertEquals('d', TerminalBarKey.CTRL_D.character)

        assertEquals('`', TerminalBarKey.ESC.asLongPress()?.character)
        assertEquals('~', TerminalBarKey.TAB.asLongPress()?.character)
        assertEquals('\\', TerminalBarKey.SLASH.asLongPress()?.character)
        assertEquals('|', TerminalBarKey.DASH.asLongPress()?.character)

        assertEquals(TerminalBarKey.ESC, TerminalBarKey.byId("ESC"))
        assertEquals(TerminalBarKey.CTRL_C, TerminalBarKey.byId("ctrl_c"))
        assertEquals(2, TerminalBarKey.defaultRows.size)
        assertTrue(TerminalBarKey.defaultRows.all { it.size == 8 })
    }

    @Test
    fun modifierStateMapsAllGhosttyStickyStates() {
        assertEquals(ModifierState.Off, ModifierState.fromGhostty(GhosttyExtraKeysState.StickyState.INACTIVE))
        assertEquals(ModifierState.Armed, ModifierState.fromGhostty(GhosttyExtraKeysState.StickyState.ARMED))
        assertEquals(ModifierState.Locked, ModifierState.fromGhostty(GhosttyExtraKeysState.StickyState.LOCKED))
    }

    @Test
    fun formatTabTitleStripsUserHostAndCompactsLongPaths() {
        assertEquals("fallback", PiTerminalManager.formatTabTitle("   ", "fallback"))
        assertEquals("demo", PiTerminalManager.formatTabTitle("root@localhost: demo", "fallback"))
        val compact = PiTerminalManager.formatTabTitle(
            "root@localhost: /root/projects/very-long-workspace-name/sub",
            "fallback",
        )
        assertTrue("expected compacted path, got: $compact", compact.length <= 22)
        assertTrue("expected leaf in compacted path, got: $compact", compact.endsWith("sub"))
    }

    @Test
    fun settledTerminalBottomInsetResizesOncePerImeTransition() {
        // Closed idle
        assertEquals(48, resolveSettledTerminalBottomInsetPx(48, 0, 0, 48, true))
        // Opening animation: snaps immediately to final target (900) and stays constant across frames
        assertEquals(900, resolveSettledTerminalBottomInsetPx(48, 120, 900, 48, true))
        assertEquals(900, resolveSettledTerminalBottomInsetPx(48, 640, 900, 900, true))
        // Settled open
        assertEquals(900, resolveSettledTerminalBottomInsetPx(48, 900, 900, 900, true))
        // Closing animation: holds 900 while keyboard glides down, expands once when settled at 0
        assertEquals(900, resolveSettledTerminalBottomInsetPx(48, 640, 0, 900, true))
        assertEquals(900, resolveSettledTerminalBottomInsetPx(48, 120, 0, 900, true))
        assertEquals(48, resolveSettledTerminalBottomInsetPx(48, 0, 0, 900, true))
        // Pre-API 30 fallback tracks live max(nav, ime)
        assertEquals(640, resolveSettledTerminalBottomInsetPx(48, 640, 0, 900, false))
    }
}
