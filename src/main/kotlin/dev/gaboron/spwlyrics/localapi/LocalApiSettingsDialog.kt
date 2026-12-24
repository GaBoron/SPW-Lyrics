package dev.gaboron.spwlyrics.localapi

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.Button
import com.moriafly.salt.ui.ButtonAppearance
import com.moriafly.salt.ui.ControlSize
import com.moriafly.salt.ui.SaltConfigs
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import dev.gaboron.spwlyrics.integration.composeui.DesktopCheck
import dev.gaboron.spwlyrics.integration.composeui.DesktopField
import java.awt.Dimension
import java.awt.EventQueue
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.KeyStroke

/** Standalone settings dialog so users can configure loopback port and token even when the plugin is stopped. */
internal class LocalApiSettingsDialog(
    private val initialState: LocalApiUiState,
    private val onToggleEnabled: (Boolean) -> Unit,
    private val onApplyPort: (Int) -> Result<LocalApiConfig>,
    private val onRegenerateToken: () -> Result<LocalApiConfig>,
    private val subscribe: ((LocalApiUiState) -> Unit) -> () -> Unit,
) {
    private var window: JDialog? = null

    fun close() {
        window?.dispose()
        window = null
    }

    fun show() {
        window?.takeIf { it.isShowing }?.let {
            it.toFront()
            return
        }
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
        val dialog = JDialog(owner, "SPW Lyrics · 本地歌词 API 设置")
        window = dialog
        dialog.defaultCloseOperation = JDialog.DISPOSE_ON_CLOSE
        dialog.minimumSize = Dimension(500, 440)
        dialog.preferredSize = Dimension(580, 510)
        dialog.rootPane.registerKeyboardAction(
            { dialog.dispose() },
            KeyStroke.getKeyStroke("ESCAPE"),
            JComponent.WHEN_IN_FOCUSED_WINDOW,
        )
        dialog.contentPane = ComposePanel().apply {
            setContent {
                SaltTheme(configs = SaltConfigs.default(isDarkTheme = false)) {
                    val colors = SaltTheme.colors
                    var state by remember { mutableStateOf(initialState) }
                    var portText by remember { mutableStateOf(initialState.port.toString()) }
                    var feedback by remember { mutableStateOf<String?>(null) }
                    var feedbackError by remember { mutableStateOf(false) }

                    DisposableEffect(Unit) {
                        val unsubscribe = subscribe { updated ->
                            EventQueue.invokeLater {
                                if (state.port != updated.port && portText == state.port.toString()) {
                                    portText = updated.port.toString()
                                }
                                state = updated
                            }
                        }
                        onDispose(unsubscribe)
                    }

                    val address = "http://$LOCAL_API_HOST:${state.port}"
                    val statusText = when {
                        state.configError != null -> "配置不可用 · ${state.configError}"
                        !state.pluginRunning -> "插件当前未启用，启用后将按以下配置启动。"
                        state.status is LocalApiStatus.Running -> "运行中 · ${(state.status as LocalApiStatus.Running).baseUrl}"
                        state.status is LocalApiStatus.Failed -> "启动失败 · ${(state.status as LocalApiStatus.Failed).message}"
                        !state.configLoaded && state.enabled -> "正在读取配置…"
                        else -> "已停止"
                    }
                    val statusColor = when {
                        state.configError != null -> colors.error
                        !state.pluginRunning -> colors.subText
                        state.status is LocalApiStatus.Running -> colors.highlight
                        state.status is LocalApiStatus.Failed -> colors.error
                        else -> colors.subText
                    }

                    Column(
                        Modifier.fillMaxSize().background(colors.background).padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Text(
                            text = "本地歌词 API (v1)",
                            style = SaltTheme.textStyles.largeTitle,
                            color = colors.text,
                        )
                        Column(
                            Modifier.weight(1f).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Text(
                                text = "供独立桌面歌词、壁纸等本机客户端通过只读 HTTP/SSE 读取当前歌词与播放状态。仅绑定 127.0.0.1，不开放局域网或通配 CORS；请求必须携带 Authorization: Bearer <令牌> 请求头。",
                                color = colors.subText,
                                style = SaltTheme.textStyles.sub,
                            )

                            DesktopCheck(
                                checked = state.enabled,
                                onChange = {
                                    feedback = null
                                    feedbackError = false
                                    onToggleEnabled(!state.enabled)
                                },
                                enabled = true,
                                text = "允许外部应用读取歌词",
                            )

                            Box(
                                Modifier.fillMaxWidth()
                                    .clip(SaltTheme.shapes.medium)
                                    .background(colors.subBackground)
                                    .border(1.dp, colors.stroke, SaltTheme.shapes.medium)
                                    .padding(12.dp),
                            ) {
                                Text(
                                    text = "状态：$statusText",
                                    color = statusColor,
                                    style = SaltTheme.textStyles.main.copy(fontWeight = FontWeight.Medium),
                                )
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("本地地址", color = colors.text, style = SaltTheme.textStyles.sub)
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    ReadOnlyValueBox(address, Modifier.weight(1f))
                                    Button(
                                        onClick = {
                                            copyToClipboard(address)
                                            feedback = "已复制本地地址。"
                                            feedbackError = false
                                        },
                                        text = "复制地址",
                                        appearance = ButtonAppearance.Subtle,
                                        size = ControlSize.Regular,
                                    )
                                }
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    "监听端口（$LOCAL_API_MIN_PORT–$LOCAL_API_MAX_PORT）",
                                    color = colors.text,
                                    style = SaltTheme.textStyles.sub,
                                )
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    val parsed = portText.trim().toIntOrNull()
                                    val invalid = parsed == null || !LocalApiAuth.isValidPort(parsed)
                                    DesktopField(
                                        value = portText,
                                        onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                                        modifier = Modifier.weight(1f),
                                        placeholder = LOCAL_API_DEFAULT_PORT.toString(),
                                        invalid = invalid,
                                        onEnter = {
                                            if (parsed != null && LocalApiAuth.isValidPort(parsed)) {
                                                onApplyPort(parsed).onSuccess {
                                                    feedback = "端口已保存为 ${it.port}。"
                                                    feedbackError = false
                                                }.onFailure { error ->
                                                    feedback = error.message ?: "保存端口失败。"
                                                    feedbackError = true
                                                }
                                            } else {
                                                feedback = "端口必须是 $LOCAL_API_MIN_PORT 到 $LOCAL_API_MAX_PORT 之间的整数。"
                                                feedbackError = true
                                            }
                                        },
                                    )
                                    Button(
                                        onClick = {
                                            if (parsed == null || !LocalApiAuth.isValidPort(parsed)) {
                                                feedback = "端口必须是 $LOCAL_API_MIN_PORT 到 $LOCAL_API_MAX_PORT 之间的整数。"
                                                feedbackError = true
                                                return@Button
                                            }
                                            onApplyPort(parsed).onSuccess {
                                                feedback = "端口已保存为 ${it.port}。"
                                                feedbackError = false
                                            }.onFailure { error ->
                                                feedback = error.message ?: "保存端口失败。"
                                                feedbackError = true
                                            }
                                        },
                                        text = "应用端口",
                                        appearance = ButtonAppearance.Subtle,
                                        size = ControlSize.Regular,
                                    )
                                }
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("访问令牌（勿放入 URL 或日志）", color = colors.text, style = SaltTheme.textStyles.sub)
                                ReadOnlyValueBox(
                                    if (state.token.isNotEmpty()) state.token else if (state.configError != null) "配置不可用" else "正在读取…",
                                    Modifier.fillMaxWidth(),
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            if (state.token.isEmpty()) return@Button
                                            copyToClipboard(state.token)
                                            feedback = "已复制访问令牌。"
                                            feedbackError = false
                                        },
                                        enabled = state.token.isNotEmpty(),
                                        text = "复制令牌",
                                        appearance = ButtonAppearance.Subtle,
                                        size = ControlSize.Regular,
                                    )
                                    Button(
                                        onClick = {
                                            onRegenerateToken().onSuccess { updated ->
                                                state = state.copy(token = updated.token, configLoaded = true, configError = null)
                                                feedback = "已重新生成令牌，原有 SSE 连接已断开。"
                                                feedbackError = false
                                            }.onFailure { error ->
                                                feedback = error.message ?: "重新生成令牌失败。"
                                                feedbackError = true
                                            }
                                        },
                                        text = "重新生成",
                                        appearance = ButtonAppearance.Subtle,
                                        size = ControlSize.Regular,
                                    )
                                }
                            }

                            feedback?.let { message ->
                                Text(
                                    text = message,
                                    color = if (feedbackError) colors.error else colors.highlight,
                                    style = SaltTheme.textStyles.sub,
                                )
                            }
                        }

                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            Button(
                                onClick = { close() },
                                text = "关闭",
                                appearance = ButtonAppearance.Filled,
                                size = ControlSize.Regular,
                            )
                        }
                    }
                }
            }
        }
        dialog.pack()
        dialog.setLocationRelativeTo(owner)
        dialog.isVisible = true
    }

    @androidx.compose.runtime.Composable
    private fun ReadOnlyValueBox(value: String, modifier: Modifier = Modifier) {
        val colors = SaltTheme.colors
        Box(
            modifier.heightIn(min = 40.dp)
                .clip(SaltTheme.shapes.medium)
                .background(colors.subBackground)
                .border(1.dp, colors.stroke, SaltTheme.shapes.medium)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            SelectionContainer {
                BasicTextField(
                    value = value,
                    onValueChange = {},
                    readOnly = true,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = SaltTheme.textStyles.main.copy(
                        color = colors.text,
                        fontFamily = FontFamily.Monospace,
                    ),
                    cursorBrush = SolidColor(colors.highlight),
                )
            }
        }
    }

    private fun copyToClipboard(text: String) {
        runCatching {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        }
    }
}
