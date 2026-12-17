package dev.hfps.lyrebird

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.hfps.lyrebird.designsystem.components.Eyebrow
import dev.hfps.lyrebird.designsystem.icons.PhosphorRegular
import dev.hfps.lyrebird.designsystem.theme.HfpsTheme
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class KeyboardStatus { READY, LISTENING, FINISHING, PASSWORD }

/**
 * The lyrebird keyboard: a status line and the key back to the previous keyboard; Undo, the mic and New line;
 * space and backspace. The mic is the bubble's disc ([BubbleDisc]), larger. In a password field the mic gives way
 * to a notice. The learn prompt, when there is one, sits on top.
 */
@Composable
fun KeyboardPanel(
    look: BubbleLook,
    levels: List<Float>,
    status: KeyboardStatus,
    micSize: Int,
    password: Boolean,
    canUndo: Boolean,
    learn: Pair<String, String>?,
    onMic: () -> Unit,
    onUndo: () -> Unit,
    onNewLine: () -> Unit,
    onBackspace: () -> Unit,
    onSpace: () -> Unit,
    onSwitch: () -> Unit,
    onAlways: () -> Unit,
    onNotNow: () -> Unit,
) {
    val c = HfpsTheme.colors
    Column(
        Modifier.fillMaxWidth().background(c.background)
            // systemBars, not navigationBars: under the keyboard Android draws its own back and switcher buttons.
            .windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Bottom))
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (learn != null) LearnPrompt(learn.first, learn.second, onAlways, onNotNow)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Eyebrow(
                stringResource(
                    when (status) {
                        KeyboardStatus.READY -> R.string.keyboard_status_ready
                        KeyboardStatus.LISTENING -> R.string.caption_listening
                        KeyboardStatus.FINISHING -> R.string.caption_finishing
                        KeyboardStatus.PASSWORD -> R.string.keyboard_status_password
                    },
                ),
                Modifier.weight(1f).padding(start = 8.dp),
                color = if (status == KeyboardStatus.LISTENING) c.primary else c.mutedForeground,
            )
            if (status == KeyboardStatus.LISTENING) LevelMeter(levels, Modifier.padding(end = 12.dp))
            Key(PhosphorRegular.Keyboard, stringResource(R.string.keyboard_switch_back), onSwitch, Modifier.size(48.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Key(PhosphorRegular.ArrowCounterClockwise, stringResource(R.string.action_undo), onUndo, Modifier.weight(1f), enabled = canUndo, label = true)
            Box(Modifier.size((micSize + 16).dp), contentAlignment = Alignment.Center) {
                if (password) {
                    Icon(PhosphorRegular.Lock, contentDescription = null, tint = c.mutedForeground, modifier = Modifier.size(32.dp))
                } else {
                    val description = stringResource(if (look == BubbleLook.RECORDING) R.string.keyboard_stop else R.string.keyboard_dictate)
                    BubbleDisc(
                        look,
                        micSize.dp,
                        Modifier.clip(CircleShape).clickable(onClick = onMic).semantics { contentDescription = description },
                    )
                }
            }
            Key(PhosphorRegular.KeyReturn, stringResource(R.string.caption_new_line), onNewLine, Modifier.weight(1f), label = true)
        }
        if (password) {
            Text(
                stringResource(R.string.keyboard_password_notice),
                Modifier.fillMaxWidth(),
                style = HfpsTheme.typography.small,
                color = c.mutedForeground,
                textAlign = TextAlign.Center,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Key(null, stringResource(R.string.keyboard_space), onSpace, Modifier.weight(3f), label = true)
            RepeatKey(PhosphorRegular.Backspace, stringResource(R.string.keyboard_backspace), onBackspace, Modifier.weight(1f))
        }
    }
}

@Composable
private fun KeySurface(modifier: Modifier, enabled: Boolean = true, onClick: (() -> Unit)?, content: @Composable RowScope.() -> Unit) {
    val c = HfpsTheme.colors
    val body: @Composable () -> Unit = {
        Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically, content = content)
    }
    val shape = HfpsTheme.shapes.control
    val color = c.card
    val border = BorderStroke(1.dp, c.hairline)
    if (onClick != null) {
        Surface(onClick, modifier.height(KEY_HEIGHT), enabled = enabled, shape = shape, color = color, contentColor = c.cardForeground, border = border) {
            Box(contentAlignment = Alignment.Center) { body() }
        }
    } else {
        Surface(modifier.height(KEY_HEIGHT), shape = shape, color = color, contentColor = c.cardForeground, border = border) {
            Box(contentAlignment = Alignment.Center) { body() }
        }
    }
}

@Composable
private fun Key(icon: ImageVector?, text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, label: Boolean = false) {
    val tint = if (enabled) HfpsTheme.colors.cardForeground else HfpsTheme.colors.mutedForeground
    KeySurface(modifier.semantics { if (!label) contentDescription = text }, enabled, onClick) {
        if (icon != null) Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = tint)
        if (label) Text(text, Modifier.padding(start = if (icon != null) 8.dp else 0.dp), style = HfpsTheme.typography.uiMedium, color = tint, maxLines = 1)
    }
}

/** Acts on press and repeats while held (backspace). */
@Composable
private fun RepeatKey(icon: ImageVector, description: String, onPress: () -> Unit, modifier: Modifier) {
    val action by rememberUpdatedState(onPress)
    KeySurface(
        modifier
            .semantics {
                role = Role.Button
                contentDescription = description
                onClick { action(); true }
            }
            .pointerInput(Unit) {
                coroutineScope {
                    awaitEachGesture {
                        awaitFirstDown()
                        action()
                        val repeat = launch {
                            delay(REPEAT_AFTER_MS)
                            while (isActive) {
                                action()
                                delay(REPEAT_EVERY_MS)
                            }
                        }
                        waitForUpOrCancellation()
                        repeat.cancel()
                    }
                }
            },
        onClick = null,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
    }
}

private val KEY_HEIGHT = 52.dp
private const val REPEAT_AFTER_MS = 400L
private const val REPEAT_EVERY_MS = 60L
