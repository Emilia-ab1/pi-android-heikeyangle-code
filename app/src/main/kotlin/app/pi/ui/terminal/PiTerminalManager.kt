package app.pi.ui.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pi.concurrency.rethrowIfCancellation
import app.pi.i18n.tr
import app.pi.runtime.GuestEngine
import app.pi.runtime.ProrootLaunchHandle
import app.pi.runtime.PtyLauncher
import app.pi.runtime.RuntimePreferences
import app.pi.runtime.termux.GuestSystem
import io.github.sagernet.libghostty.GhosttyCursorStyle
import io.github.sagernet.libghostty.GhosttyTerminalSession
import io.github.sagernet.libghostty.GhosttyTerminalView
import java.io.File
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 进程级持久化多标签终端管理器：
 * - 退出终端页回到对话/项目时**绝不杀死**正在运行的 Shell（开发服务器、`npm run dev`、`git`、`vim`、`pi` TUI 全部后台存活）；
 * - 基于 Ghostty `libghostty-vt` + 原生 OpenGL ES 渲染器（MIT）与自研 `libpipty.so` 真内核 PTY，
 *   完整支持 TrueColor、Kitty 键盘协议、OSC 7/8/52/9;4、软键盘防抖重排、CJK 预编辑与滚动搜索；
 * - 磁盘准备与命令拼接在 `Dispatchers.IO` 完成，仅在主线程调用 `PiPtyTransport.spawn()`（同时满足 `tawcroot`
 *   的 `PR_SET_PDEATHSIG` 绑定常驻主线程的约束，杜绝 60 秒后误杀）。
 */
object PiTerminalManager {

    private const val TAG = "PiTerminal"
    const val MAX_TABS = 6
    private const val MAX_SCROLLBACK_BYTES = 16L * 1024L * 1024L

    data class Tab(
        val id: Int,
        val initialGuestCwd: String,
        val engine: GuestEngine,
        val session: GhosttyTerminalSession,
        val transport: PiPtyTransport,
        val prorootTmp: File? = null,
        val launchToken: String? = null,
        val prorootHandle: ProrootLaunchHandle? = null,
        val system: GuestSystem = GuestSystem.Ubuntu,
    ) {
        var title by mutableStateOf(shortDirLabel(initialGuestCwd))
        var running by mutableStateOf(true)
        var exitCode by mutableStateOf<Int?>(null)
        internal var observerJob: Job? = null
    }

    private val nextId = AtomicInteger(1)
    private val scope: CoroutineScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    val tabs = mutableStateListOf<Tab>()
    var activeTabId by mutableStateOf<Int?>(null)
        private set
    var spawning by mutableStateOf(false)
        private set
    var lastError by mutableStateOf<String?>(null)
        private set
    var fontSizeSp by mutableFloatStateOf(TerminalPreferences.DEFAULT_FONT_SP)
        private set
    var keepScreenOn by mutableStateOf(false)
    var toastMessage by mutableStateOf<String?>(null)
    var toastEpoch by mutableIntStateOf(0)
        private set

    /** 当前活跃（运行中）的后台终端数，供对话顶栏显示状态点。 */
    val runningCount: Int
        get() = tabs.count { it.running }

    val activeTab: Tab?
        get() = tabs.firstOrNull { it.id == activeTabId } ?: tabs.lastOrNull()

    private var attachedViewRef: WeakReference<GhosttyTerminalView>? = null
    private var lastPalette: TerminalPalette? = null
    private var appContext: Context? = null
    private var fontLoaded = false

    fun attachView(view: GhosttyTerminalView?, palette: TerminalPalette) {
        if (view == null) {
            attachedViewRef = null
            return
        }
        val sameView = attachedViewRef?.get() === view
        val samePalette = lastPalette == palette
        if (sameView && samePalette) return
        attachedViewRef = WeakReference(view)
        if (!samePalette) {
            applyPalette(palette)
        }
    }

    fun applyPalette(palette: TerminalPalette) {
        if (lastPalette == palette) return
        lastPalette = palette
        val theme = palette.toGhosttyTheme()
        for (tab in tabs) {
            tab.session.setTheme(theme)
            tab.session.setColorScheme(palette.isDark)
        }
    }

    fun resetFontCache() {
        fontLoaded = false
    }

    fun ensureFontLoaded(context: Context) {
        val app = context.applicationContext ?: context
        appContext = app
        if (fontLoaded) return
        fontLoaded = true
        scope.launch {
            val prefs = withContext(Dispatchers.IO) {
                runCatching { TerminalPreferences.read(terminalSettingsStore(app)) }.getOrNull()
            }
            if (prefs != null) {
                fontSizeSp = prefs.fontSizeSp
            }
        }
    }

    fun setFontSize(context: Context, nextSp: Float, showToast: Boolean = false) {
        val clamped = nextSp.coerceIn(TerminalPreferences.MIN_FONT_SP, TerminalPreferences.MAX_FONT_SP)
        fontSizeSp = clamped
        if (showToast) {
            val label = if (clamped % 1f == 0f) {
                "${clamped.toInt()}sp"
            } else {
                String.format(Locale.US, "%.1fsp", clamped)
            }
            showToast(label)
        }
        val app = context.applicationContext ?: context
        scope.launch(Dispatchers.IO) {
            runCatching { TerminalPreferences.saveFontSize(terminalSettingsStore(app), clamped) }
        }
    }

    fun showToast(message: String) {
        toastMessage = message
        toastEpoch++
    }

    fun clearToast() {
        toastMessage = null
    }

    /**
     * 进入终端页时的入口：
     * - 若指定了 `guestCwd`（如在项目文件页点击「在此打开终端」），自动在该目录新建一个标签（或聚焦已有标签）；
     * - 否则若已有存活标签则直接恢复上次所在的标签，零重启、零丢失现场；
     * - 若尚无标签则自动创建首个工作区终端。
     */
    fun openOrFocus(
        context: Context,
        guestCwd: String? = null,
        forceNewTab: Boolean = false,
        palette: TerminalPalette? = null,
    ) {
        val app = context.applicationContext ?: context
        appContext = app
        palette?.let { applyPalette(it) }
        ensureFontLoaded(app)
        val activeSystem = RuntimePreferences.get(app).selectedSystem
        if (tabs.isNotEmpty() && tabs.any { it.system != activeSystem }) {
            closeAll()
        }
        if (!forceNewTab && guestCwd == null && tabs.isNotEmpty()) {
            if (activeTabId == null || tabs.none { it.id == activeTabId }) {
                activeTabId = tabs.last().id
            }
            return
        }
        if (!forceNewTab && guestCwd != null) {
            val existing = tabs.firstOrNull { it.running && it.initialGuestCwd == guestCwd }
            if (existing != null) {
                activeTabId = existing.id
                return
            }
        }
        createTab(app, guestCwd)
    }

    fun selectTab(tabId: Int) {
        if (tabs.any { it.id == tabId }) {
            activeTabId = tabId
        }
    }

    fun createTab(context: Context, guestCwd: String? = null) {
        val app = context.applicationContext ?: context
        appContext = app
        if (tabs.size >= MAX_TABS) {
            showToast(tr("最多同时打开 $MAX_TABS 个终端标签", "Up to $MAX_TABS terminal tabs open"))
            return
        }
        if (spawning) return
        spawning = true
        lastError = null
        scope.launch {
            var session: GhosttyTerminalSession? = null
            var prorootHandle: ProrootLaunchHandle? = null
            var tabRegistered = false
            try {
                val plan = withContext(Dispatchers.IO) {
                    PtyLauncher.prepareDirectPty(context = app, guestCwdOverride = guestCwd)
                }
                val id = nextId.getAndIncrement()
                prorootHandle = if (plan.engine == GuestEngine.Proroot && plan.prorootTmp != null) {
                    runCatching { ProrootLaunchHandle.arm(plan.prorootTmp, plan.launchToken) }.getOrNull()
                } else {
                    null
                }

                val ghosttySession = GhosttyTerminalSession(
                    context = app,
                    options = GhosttyTerminalSession.Options(
                        columns = 80,
                        rows = 24,
                        maxScrollbackBytes = MAX_SCROLLBACK_BYTES,
                        reportedVersion = "Pi Terminal",
                        terminfoName = "xterm-256color",
                        defaultCursorStyle = GhosttyCursorStyle.BLOCK,
                        defaultCursorBlink = true,
                    ),
                )
                session = ghosttySession

                lastPalette?.let { palette ->
                    ghosttySession.setTheme(palette.toGhosttyTheme())
                    ghosttySession.setColorScheme(palette.isDark)
                }
                ghosttySession.eventListener = object : GhosttyTerminalSession.EventListener {
                    override fun onNotification(
                        session: GhosttyTerminalSession,
                        title: String,
                        body: String,
                    ) {
                        val msg = listOf(title.trim(), body.trim())
                            .filter { it.isNotEmpty() }
                            .joinToString(": ")
                        if (msg.isNotEmpty()) {
                            showToast(msg)
                        }
                    }
                }

                // Spawn on Dispatchers.Main.immediate (permanent Android main thread)
                // so tawcroot's PR_SET_PDEATHSIG never fires on worker-thread expiry.
                val transport = PiPtyTransport.spawn(
                    plan = plan,
                    session = ghosttySession,
                    prorootHandle = prorootHandle,
                )
                ghosttySession.transport = transport

                val tab = Tab(
                    id = id,
                    initialGuestCwd = plan.guestCwd,
                    engine = plan.engine,
                    session = ghosttySession,
                    transport = transport,
                    prorootTmp = plan.prorootTmp,
                    launchToken = plan.launchToken,
                    prorootHandle = prorootHandle,
                    system = plan.system,
                )
                tab.observerJob = observeSession(tab)
                tabs.add(tab)
                tabRegistered = true
                activeTabId = id
                syncServiceTerminalCount()
            } catch (t: Throwable) {
                t.rethrowIfCancellation()
                Log.w(TAG, "创建终端标签失败", t)
                lastError = t.message ?: t::class.java.simpleName
            } finally {
                if (!tabRegistered) {
                    runCatching { session?.close() }
                    val orphanHandle = prorootHandle
                    if (orphanHandle != null) {
                        Thread({ runCatching { orphanHandle.deleteConfig() } }, "pi-term-fail-clean").apply {
                            isDaemon = true
                            start()
                        }
                    }
                }
                spawning = false
            }
        }
    }

    private fun observeSession(tab: Tab): Job = scope.launch {
        launch {
            tab.session.title.collect { raw ->
                if (!raw.isNullOrBlank()) {
                    tab.title = formatTabTitle(raw, tab.title)
                }
            }
        }
        launch {
            tab.session.workingDirectory.collect { dir ->
                if (!dir.isNullOrBlank() && tab.session.title.value.isNullOrBlank()) {
                    tab.title = formatTabTitle(dir, tab.title)
                }
            }
        }
        launch {
            tab.session.exitStatus.collect { code ->
                if (code != null) {
                    tab.running = false
                    tab.exitCode = code
                    syncServiceTerminalCount()
                }
            }
        }
    }

    fun restartTab(context: Context, tabId: Int) {
        val app = context.applicationContext ?: context
        val index = tabs.indexOfFirst { it.id == tabId }
        if (index < 0) {
            createTab(app)
            return
        }
        val old = tabs[index]
        terminateSession(old)
        tabs.removeAt(index)
        if (activeTabId == tabId) {
            activeTabId = tabs.getOrNull(index.coerceAtMost(tabs.lastIndex))?.id
        }
        createTab(app, guestCwd = old.initialGuestCwd)
    }

    fun closeTab(tabId: Int) {
        val index = tabs.indexOfFirst { it.id == tabId }
        if (index < 0) return
        val tab = tabs.removeAt(index)
        terminateSession(tab)
        if (activeTabId == tabId) {
            activeTabId = tabs.getOrNull(index.coerceAtMost(tabs.lastIndex))?.id
        }
        syncServiceTerminalCount()
    }

    /** Close all open terminal tabs (e.g. when switching between Ubuntu and Termux). */
    fun closeAll() {
        val existing = tabs.toList()
        tabs.clear()
        activeTabId = null
        for (tab in existing) {
            terminateSession(tab)
        }
        syncServiceTerminalCount()
    }

    private fun syncServiceTerminalCount() {
        app.pi.service.PiEngineService.reportTerminalSessions(runningCount)
    }

    fun pasteToActive(context: Context, view: GhosttyTerminalView? = null) {
        val targetView = view ?: attachedViewRef?.get()
        if (targetView != null && targetView.session === activeTab?.session) {
            targetView.pasteFromClipboard()
            return
        }
        val tab = activeTab ?: return
        if (!tab.running) return
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val text = runCatching {
            clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        }.getOrDefault("")
        if (text.isEmpty()) return
        tab.transport.sendInput(text.toByteArray(Charsets.UTF_8))
    }

    fun copyVisibleScreen(context: Context) {
        val text = runCatching { activeTab?.session?.screenText() }
            .getOrNull()
            ?.trimEnd()
            .orEmpty()
        if (text.isEmpty()) {
            showToast(tr("当前屏幕没有可复制的内容", "Nothing on screen to copy"))
            return
        }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("pi terminal", text))
        showToast(tr("已复制当前屏幕内容", "Copied visible screen"))
    }

    fun clearActiveScreen() {
        val tab = activeTab ?: return
        // Clear scrollback (ED 3), clear visible screen (ED 2), and move cursor home (CUP).
        tab.session.feedOutput(CLEAR_SCREEN_SEQ)
        if (tab.running) {
            // Ctrl+L asks interactive shells (bash/zsh) to redraw their prompt cleanly.
            tab.transport.sendInput(CTRL_L_BYTES)
        }
    }

    private fun terminateSession(tab: Tab) {
        tab.running = false
        tab.observerJob?.cancel()
        tab.observerJob = null
        syncServiceTerminalCount()
        // GhosttyTerminalSession.close() closes its Transport (which cancels I/O,
        // signals -pid SIGHUP/SIGKILL, and deletes proroot temp config) and destroys
        // the native Ghostty terminal instance on the main thread.
        runCatching { tab.session.close() }
    }

    private fun shortDirLabel(guestCwd: String): String {
        val cleaned = guestCwd.trimEnd('/')
        if (cleaned.isEmpty() || cleaned == "/") return "bash · /"
        val leaf = cleaned.substringAfterLast('/')
        return if (leaf.isBlank()) "bash" else "bash · $leaf"
    }

    /**
     * Strips noisy `user@host:` OSC title prefixes (e.g. `root@localhost: /root/projects/demo`)
     * and shortens home/long paths so narrow tab pills never clip to `root@localho…`.
     */
    internal fun formatTabTitle(raw: String, fallback: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return fallback
        val stripped = USER_HOST_PREFIX.replaceFirst(trimmed, "").trim()
        val candidate = stripped.ifEmpty { trimmed }
        val shortened = if (candidate.startsWith("/")) {
            app.pi.runtime.GuestWorkspacePath.shortenForDisplay(candidate)
        } else {
            candidate
        }
        val clean = shortened.trimEnd('/').ifEmpty { "/" }
        if (clean.length <= 20) return clean
        val segments = clean.split('/').filter { it.isNotEmpty() }
        if (segments.size >= 2) {
            val leaf = segments.last()
            val parent = segments[segments.lastIndex - 1]
            val compact = if (clean.startsWith("~/") && segments.size == 2) "~/$leaf" else "$parent/$leaf"
            return if (compact.length <= 22) compact else leaf
        }
        return clean
    }

    private val USER_HOST_PREFIX = Regex("""^[A-Za-z0-9._-]+@[A-Za-z0-9._-]+:\s*""")
    private val CLEAR_SCREEN_SEQ = "[3J[2J[H".toByteArray(Charsets.UTF_8)
    private val CTRL_L_BYTES = byteArrayOf(0x0c)
}
