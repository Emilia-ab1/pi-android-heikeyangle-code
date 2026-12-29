package app.pi.ui.terminal

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.pi.i18n.tr
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiEmptyState
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiIllustrationScene
import app.pi.ui.components.PiSpinner
import app.pi.ui.components.piClickable
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.components.piSurface
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiTheme
import io.github.sagernet.libghostty.GhosttyExtraKeysState
import io.github.sagernet.libghostty.GhosttySearchSession
import io.github.sagernet.libghostty.GhosttyTerminalView
import io.github.sagernet.libghostty.compose.GhosttyDialogs
import io.github.sagernet.libghostty.compose.GhosttyProgressIndicator
import io.github.sagernet.libghostty.compose.GhosttyTerminal
import io.github.sagernet.libghostty.compose.rememberGhosttyTerminalState
import kotlinx.coroutines.delay

/**
 * 原生 GPU 加速终端核心画布 + 底部辅助键条：
 * - 承载 Ghostty `libghostty-vt` + 原生 C++ OpenGL ES 渲染器（MIT），完整支持 TrueColor、
 *   CJK 中文 IME 预编辑、长按选字放大镜、双指缩放、OSC 7/8/52/9;4 与滚动缓冲搜索；
 * - 尺寸变化（弹出软键盘、横竖屏、双指缩放字号）由 Ghostty 内部完成 IME 动画防抖后下发内核
 *   `TIOCSWINSZ` + `SIGWINCH`，Shell / `vim` / `htop` / `pi` TUI 实时重排不闪烁；
 * - 离开界面只解绑视图引用、**绝不杀死后台终端进程**。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TerminalPane(
    palette: TerminalPalette,
    viewHolder: TerminalViewRef,
    modifier: Modifier = Modifier,
    expectingInitialTab: Boolean = false,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val activeTab = PiTerminalManager.activeTab
    val fontSizeSp = PiTerminalManager.fontSizeSp
    val keepScreenOn = PiTerminalManager.keepScreenOn
    val spawning = PiTerminalManager.spawning
    val lastError = PiTerminalManager.lastError

    val ghosttyState = rememberGhosttyTerminalState()

    val codeFontRes = PiTheme.typography.codeFontResRegular()
    val typeface = remember(context, codeFontRes) {
        runCatching { ResourcesCompat.getFont(context, codeFontRes) }.getOrNull()
            ?: Typeface.MONOSPACE
    }

    val settingsStore = remember(context) { terminalSettingsStore(context) }
    val keyBarRows = remember(settingsStore) {
        runCatching { TerminalPreferences.read(settingsStore).keyBar }
            .getOrDefault(TerminalBarKey.defaultRows)
    }

    val ghosttyTheme = remember(palette) { palette.toGhosttyTheme() }
    val latestPalette by rememberUpdatedState(palette)

    LaunchedEffect(palette) {
        PiTerminalManager.applyPalette(palette)
    }

    // Close search when switching tabs or when the last tab closes.
    LaunchedEffect(activeTab?.id) {
        if (viewHolder.searchOpen) {
            viewHolder.searchOpen = false
        }
        ghosttyState.extraKeys.consumeModifiers()
    }

    // 保持终端视图焦点（不弹软键盘），避免 libghostty-android 在 !focused 时强行退化成 1px 细空心框光标。
    LaunchedEffect(activeTab?.id, viewHolder.searchOpen) {
        if (activeTab != null && !viewHolder.searchOpen) {
            val view = viewHolder.view
            if (view != null && !view.hasFocus()) {
                view.requestFocus()
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            PiTerminalManager.attachView(null, latestPalette)
            viewHolder.view = null
            viewHolder.searchOpen = false
        }
    }

    // Unsafe multi-line paste confirmation & OSC 52 clipboard read prompts.
    GhosttyDialogs(state = ghosttyState)

    val navInsets = WindowInsets.navigationBars
    val imeInsets = WindowInsets.ime
    val imeTargetInsets = WindowInsets.imeAnimationTarget
    var settledBottomInsetPx by remember { mutableIntStateOf(navInsets.getBottom(density).coerceAtLeast(0)) }
    LaunchedEffect(density, navInsets, imeInsets, imeTargetInsets) {
        snapshotFlow {
            resolveSettledTerminalBottomInsetPx(
                navBottomPx = navInsets.getBottom(density),
                imeBottomPx = imeInsets.getBottom(density),
                imeTargetBottomPx = imeTargetInsets.getBottom(density),
                previousSettledBottomPx = settledBottomInsetPx,
                supportsImeAnimationTarget = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
            )
        }.collect { next ->
            if (next != settledBottomInsetPx) {
                settledBottomInsetPx = next
            }
        }
    }
    var bottomDockHeightPx by remember { mutableIntStateOf(0) }
    val terminalBottomPadDp = with(density) { (settledBottomInsetPx + bottomDockHeightPx).toDp() }
    val bgArgb = palette.background.toArgb()

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.background),
    ) {
        if (viewHolder.searchOpen && activeTab != null) {
            TerminalSearchBar(
                session = activeTab.session,
                palette = palette,
                onClose = {
                    viewHolder.searchOpen = false
                    viewHolder.view?.requestFocus()
                },
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(palette.background),
        ) {
            // 终端画布层：仅在软键盘起/止时缩放一次 SurfaceView，避免动画期间逐帧销毁重建 EGL Surface 导致卡顿。
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = terminalBottomPadDp)
                    .background(palette.background),
            ) {
                if (activeTab != null) {
                    GhosttyTerminal(
                        session = activeTab.session,
                        state = ghosttyState,
                        modifier = Modifier.fillMaxSize(),
                        theme = ghosttyTheme,
                        darkColorScheme = palette.isDark,
                        typeface = typeface,
                        fontSizeSp = fontSizeSp,
                        focusOnAttach = false,
                        onFontSizeChanged = { nextSp ->
                            PiTerminalManager.setFontSize(context, nextSp, showToast = true)
                        },
                        onOpenUrl = { url ->
                            openTerminalUrl(context, url)
                        },
                        configure = { view ->
                            view.setBackgroundColor(bgArgb)
                            if (view.fontSizeRangeSp != FONT_SIZE_RANGE) {
                                view.fontSizeRangeSp = FONT_SIZE_RANGE
                            }
                            if (view.keepScreenOn != keepScreenOn) {
                                view.keepScreenOn = keepScreenOn
                            }
                            val newlyAttached = viewHolder.view !== view
                            if (newlyAttached) {
                                viewHolder.view = view
                            }
                            PiTerminalManager.attachView(view, latestPalette)
                            if (newlyAttached && !viewHolder.searchOpen && !view.hasFocus()) {
                                view.post {
                                    if (!viewHolder.searchOpen && view.isAttachedToWindow && !view.hasFocus()) {
                                        view.requestFocus()
                                    }
                                }
                            }
                        },
                    )

                    // Subtle OSC 9;4 progress bar at the top edge when a command reports progress (0dp when idle).
                    GhosttyProgressIndicator(
                        session = activeTab.session,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                            .align(Alignment.TopCenter),
                    )
                } else if (spawning || (expectingInitialTab && lastError == null)) {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        PiSpinner(
                            size = 24.dp,
                            strokeWidth = 2.dp,
                            color = palette.accent,
                        )
                        Text(
                            text = tr("正在启动终端…", "Starting terminal…"),
                            color = palette.foreground.copy(alpha = 0.75f),
                            fontSize = 13.sp,
                        )
                    }
                } else {
                    TerminalEmptyOrErrorState(
                        palette = palette,
                        error = lastError,
                        onLaunch = { PiTerminalManager.createTab(context) },
                        modifier = Modifier.align(Alignment.Center),
                    )
                }

                TerminalToastOverlay(
                    palette = palette,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 10.dp),
                )
            }

            // 底部辅助键条与进程退出条：外层跟随实时 IME 平滑升降，内层仅测量键条本身高度。
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .windowInsetsPadding(
                        WindowInsets.navigationBars
                            .union(WindowInsets.ime)
                            .only(WindowInsetsSides.Bottom),
                    ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .onSizeChanged { size ->
                            if (size.height != bottomDockHeightPx) {
                                bottomDockHeightPx = size.height
                            }
                        },
                ) {
                if (activeTab != null && !activeTab.running) {
                    ExitedBanner(
                        palette = palette,
                        exitCode = activeTab.exitCode,
                        onRestart = { PiTerminalManager.restartTab(context, activeTab.id) },
                        onClose = { PiTerminalManager.closeTab(activeTab.id) },
                    )
                }

                    TerminalKeyBarHost(
                        palette = palette,
                        ghosttyState = ghosttyState,
                        keyBarRows = keyBarRows,
                        viewHolder = viewHolder,
                    )
                }
            }
        }
    }
}

@Composable
private fun TerminalToastOverlay(
    palette: TerminalPalette,
    modifier: Modifier = Modifier,
) {
    val toastMessage = PiTerminalManager.toastMessage
    val toastEpoch = PiTerminalManager.toastEpoch
    LaunchedEffect(toastEpoch) {
        if (toastMessage != null) {
            delay(1800)
            PiTerminalManager.clearToast()
        }
    }
    androidx.compose.animation.AnimatedVisibility(
        visible = toastMessage != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        val msg = toastMessage ?: return@AnimatedVisibility
        Box(
            modifier = Modifier
                .piSurface(
                    depth = PiDepth.Floating,
                    shape = RoundedCornerShape(8.dp),
                    containerColor = palette.chromeBg.copy(alpha = 0.95f),
                    borderColor = palette.border,
                    borderWidth = 0.5.dp,
                )
                .padding(horizontal = 12.dp, vertical = 5.dp),
        ) {
            Text(
                text = msg,
                color = palette.foreground,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun TerminalKeyBarHost(
    palette: TerminalPalette,
    ghosttyState: io.github.sagernet.libghostty.compose.GhosttyTerminalState,
    keyBarRows: List<List<TerminalBarKey>>,
    viewHolder: TerminalViewRef,
) {
    val context = LocalContext.current
    val ctrlSticky by ghosttyState.extraKeys.ctrl.collectAsState()
    val altSticky by ghosttyState.extraKeys.alt.collectAsState()
    val ctrlState = ModifierState.fromGhostty(ctrlSticky)
    val altState = ModifierState.fromGhostty(altSticky)
    TerminalKeyBar(
        palette = palette,
        ctrlState = ctrlState,
        altState = altState,
        rows = keyBarRows,
        onModifierTap = { mod ->
            when (mod) {
                StickyModifier.Ctrl -> ghosttyState.extraKeys.toggleCtrl()
                StickyModifier.Alt -> ghosttyState.extraKeys.toggleAlt()
            }
        },
        onKey = { key ->
            val view = viewHolder.view ?: return@TerminalKeyBar
            val session = view.session ?: return@TerminalKeyBar
            if (session.isFinished) return@TerminalKeyBar
            dispatchBarKey(view, ghosttyState.extraKeys, key)
        },
        onPaste = { PiTerminalManager.pasteToActive(context, viewHolder.view) },
    )
}

internal fun resolveSettledTerminalBottomInsetPx(
    navBottomPx: Int,
    imeBottomPx: Int,
    imeTargetBottomPx: Int,
    previousSettledBottomPx: Int,
    supportsImeAnimationTarget: Boolean,
): Int {
    val nav = navBottomPx.coerceAtLeast(0)
    val ime = imeBottomPx.coerceAtLeast(0)
    if (!supportsImeAnimationTarget) {
        return maxOf(nav, ime)
    }
    val target = imeTargetBottomPx.coerceAtLeast(0)
    if (ime == target) {
        return maxOf(nav, ime)
    }
    if (target > nav) {
        return target
    }
    return maxOf(nav, previousSettledBottomPx.coerceAtLeast(ime))
}
private val FONT_SIZE_RANGE = TerminalPreferences.MIN_FONT_SP..TerminalPreferences.MAX_FONT_SP

private fun dispatchBarKey(
    view: GhosttyTerminalView,
    extraKeys: GhosttyExtraKeysState,
    key: TerminalBarKey,
) {
    val ch = key.character
    if (key.metaMod != 0) {
        if ((key.metaMod and KeyEvent.META_CTRL_ON) != 0 &&
            extraKeys.ctrl.value == GhosttyExtraKeysState.StickyState.INACTIVE
        ) {
            extraKeys.toggleCtrl()
        }
        if ((key.metaMod and KeyEvent.META_ALT_ON) != 0 &&
            extraKeys.alt.value == GhosttyExtraKeysState.StickyState.INACTIVE
        ) {
            extraKeys.toggleAlt()
        }
    }
    if (ch != null) {
        view.sendText(ch.toString())
    } else if (key.androidKeyCode != KeyEvent.KEYCODE_UNKNOWN) {
        view.sendKey(key.androidKeyCode)
    }
}

private fun openTerminalUrl(context: Context, url: String) {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return
    val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return
    val scheme = uri.scheme?.lowercase()
    if (scheme != "http" && scheme != "https") return
    val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }.onFailure {
        PiTerminalManager.showToast(tr("未找到可打开链接的应用", "No app available to open link"))
    }
}

class TerminalViewRef {
    var view: GhosttyTerminalView? = null
    var searchOpen by mutableStateOf(false)
}

@Composable
private fun TerminalSearchBar(
    session: io.github.sagernet.libghostty.GhosttyTerminalSession,
    palette: TerminalPalette,
    onClose: () -> Unit,
) {
    val fieldState = remember(session) { TextFieldState() }
    var searchSession by remember(session) { mutableStateOf<GhosttySearchSession?>(null) }
    val focusRequester = remember { FocusRequester() }

    DisposableEffect(session) {
        val opened = session.openSearch()
        searchSession = opened
        onDispose {
            opened.close()
            if (searchSession === opened) {
                searchSession = null
            }
        }
    }

    LaunchedEffect(session) {
        runCatching { focusRequester.requestFocus() }
    }

    LaunchedEffect(fieldState, searchSession) {
        val activeSearch = searchSession ?: return@LaunchedEffect
        snapshotFlow { fieldState.text.toString() }.collect { needle ->
            activeSearch.setNeedle(needle)
        }
    }

    val query = fieldState.text.toString()
    val searchState = searchSession?.state?.collectAsState()?.value
    val countLabel = remember(query, searchState) {
        if (query.isEmpty() || searchState == null) {
            ""
        } else if (searchState.totalMatches <= 0) {
            "0/0"
        } else {
            val selected = (searchState.selectedIndex ?: 0) + 1
            "$selected/${searchState.totalMatches}"
        }
    }

    val hairline = palette.border
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.chromeBg)
            .drawBehind {
                drawLine(
                    color = hairline,
                    start = Offset(0f, size.height),
                    end = Offset(size.width, size.height),
                    strokeWidth = 0.5.dp.toPx(),
                )
            }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        PiIcon(
            icon = PiIcons.Search,
            size = PiIconSize.Inline,
            tint = palette.foreground.copy(alpha = 0.6f),
            contentDescription = null,
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .piSurface(
                    depth = PiDepth.Flat,
                    shape = RoundedCornerShape(7.dp),
                    containerColor = palette.background.copy(alpha = 0.85f),
                    borderColor = palette.border,
                    borderWidth = 0.5.dp,
                )
                .padding(horizontal = 8.dp, vertical = 6.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicTextField(
                state = fieldState,
                lineLimits = TextFieldLineLimits.SingleLine,
                textStyle = TextStyle(
                    color = palette.foreground,
                    fontFamily = PiTheme.typography.codeFontFamily(),
                    fontSize = 12.sp,
                ),
                cursorBrush = SolidColor(palette.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                onKeyboardAction = KeyboardActionHandler {
                    searchSession?.selectNext()
                },
                decorator = TextFieldDecorator { inner ->
                    if (fieldState.text.isEmpty()) {
                        Text(
                            text = tr("搜索终端输出…", "Find in terminal…"),
                            color = palette.foreground.copy(alpha = 0.42f),
                            fontFamily = PiTheme.typography.codeFontFamily(),
                            fontSize = 12.sp,
                            maxLines = 1,
                        )
                    }
                    inner()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester),
            )
        }
        if (countLabel.isNotEmpty()) {
            Text(
                text = countLabel,
                color = palette.foreground.copy(alpha = 0.65f),
                fontFamily = PiTheme.typography.codeFontFamily(),
                fontSize = 11.sp,
                maxLines = 1,
            )
        }
        SearchBarIconButton(
            icon = PiIcons.ChevronUp,
            contentDescription = tr("上一个匹配", "Previous match"),
            tint = palette.foreground.copy(alpha = 0.85f),
            onClick = { searchSession?.selectPrevious() },
        )
        SearchBarIconButton(
            icon = PiIcons.ChevronDown,
            contentDescription = tr("下一个匹配", "Next match"),
            tint = palette.foreground.copy(alpha = 0.85f),
            onClick = { searchSession?.selectNext() },
        )
        SearchBarIconButton(
            icon = PiIcons.Close,
            contentDescription = tr("关闭搜索", "Close search"),
            tint = palette.foreground.copy(alpha = 0.72f),
            onClick = onClose,
        )
    }
}

@Composable
private fun SearchBarIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    tint: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .piClickable(
                role = Role.Button,
                onClickLabel = contentDescription,
                pressedScale = PiMotion.pressScaleStrong,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        PiIcon(
            icon = icon,
            size = PiIconSize.Inline,
            tint = tint,
            contentDescription = contentDescription,
        )
    }
}

@Composable
private fun ExitedBanner(
    palette: TerminalPalette,
    exitCode: Int?,
    onRestart: () -> Unit,
    onClose: () -> Unit,
) {
    val label = if (exitCode != null) {
        tr("进程已退出 (退出码 $exitCode)", "Process exited (code $exitCode)")
    } else {
        tr("进程已结束", "Process ended")
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.chromeBg)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            color = palette.foreground.copy(alpha = 0.78f),
            fontSize = 12.sp,
            modifier = Modifier.weight(1f),
        )
        SmallBannerButton(
            label = tr("重启", "Restart"),
            icon = PiIcons.Refresh,
            accent = true,
            palette = palette,
            onClick = onRestart,
        )
        SmallBannerButton(
            label = tr("关闭", "Close"),
            icon = PiIcons.Close,
            accent = false,
            palette = palette,
            onClick = onClose,
        )
    }
}

@Composable
private fun SmallBannerButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    accent: Boolean,
    palette: TerminalPalette,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(7.dp)
    val bg = if (accent) palette.accent.copy(alpha = 0.18f) else palette.chip
    val fg = if (accent) palette.accent else palette.foreground.copy(alpha = 0.85f)
    Row(
        modifier = Modifier
            .piInteractiveSurface(
                depth = PiDepth.Flat,
                shape = shape,
                containerColor = bg,
                borderColor = if (accent) palette.accent.copy(alpha = 0.4f) else palette.border,
                borderWidth = 0.5.dp,
                pressedScale = PiMotion.pressScale,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
        Text(label, color = fg, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun TerminalEmptyOrErrorState(
    palette: TerminalPalette,
    error: String?,
    onLaunch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    PiEmptyState(
        illustration = PiIllustrationScene.Terminal,
        title = if (error != null) {
            tr("终端启动失败", "Failed to start terminal")
        } else {
            tr("暂无活动终端", "No active terminal")
        },
        body = error.orEmpty(),
        modifier = modifier,
        action = {
            val shape = RoundedCornerShape(10.dp)
            Row(
                modifier = Modifier
                    .piInteractiveSurface(
                        depth = PiDepth.Flat,
                        shape = shape,
                        containerColor = palette.accent.copy(alpha = 0.18f),
                        borderColor = palette.accent.copy(alpha = 0.5f),
                        borderWidth = 0.5.dp,
                        pressedScale = PiMotion.pressScale,
                        haptic = PiHaptic.Confirm,
                        onClick = onLaunch,
                    )
                    .padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(PiIcons.Refresh, contentDescription = null, tint = palette.accent, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    text = tr("新建终端会话", "New Terminal Session"),
                    color = palette.accent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        },
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

internal fun isSoftKeyboardVisible(view: View?): Boolean {
    if (view == null) return false
    return ViewCompat.getRootWindowInsets(view)
        ?.isVisible(WindowInsetsCompat.Type.ime()) == true
}

internal fun showSoftKeyboard(context: Context, view: GhosttyTerminalView) {
    view.showIme()
    val window = context.findActivity()?.window
    if (window != null) {
        WindowInsetsControllerCompat(window, view).show(WindowInsetsCompat.Type.ime())
    }
}

internal fun hideSoftKeyboard(context: Context, view: GhosttyTerminalView?) {
    val activity = context.findActivity()
    val target = view ?: activity?.currentFocus ?: activity?.window?.decorView ?: return
    val window = activity?.window
    if (window != null) {
        WindowInsetsControllerCompat(window, target).hide(WindowInsetsCompat.Type.ime())
    }
    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    imm?.hideSoftInputFromWindow(target.windowToken, 0)
}

internal fun toggleSoftKeyboard(context: Context, view: GhosttyTerminalView?, fromMenu: Boolean = false) {
    val target = view ?: return
    val visibleNow = isSoftKeyboardVisible(target)
    val runToggle = Runnable {
        if (visibleNow) {
            hideSoftKeyboard(context, target)
        } else {
            showSoftKeyboard(context, target)
        }
    }
    if (fromMenu) {
        // 等待弹出菜单窗口完成销毁，避免焦点回流抢占收起软键盘的调用。
        target.postDelayed(runToggle, 80L)
    } else {
        runToggle.run()
    }
}
