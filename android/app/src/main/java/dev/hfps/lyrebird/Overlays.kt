package dev.hfps.lyrebird

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.hfps.lyrebird.designsystem.components.Eyebrow
import dev.hfps.lyrebird.designsystem.components.GhostButton
import dev.hfps.lyrebird.designsystem.components.HfpsGroup
import dev.hfps.lyrebird.designsystem.components.HfpsIconButton
import dev.hfps.lyrebird.designsystem.components.HfpsListRow
import dev.hfps.lyrebird.designsystem.components.PrimaryButton
import dev.hfps.lyrebird.designsystem.components.SecondaryButton
import dev.hfps.lyrebird.designsystem.icons.PhosphorRegular
import dev.hfps.lyrebird.designsystem.theme.HfpsPalette
import dev.hfps.lyrebird.designsystem.theme.HfpsTheme

/** What a Compose view needs to live outside an Activity, in an overlay window owned by a service. */
class OverlayOwner : SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val controller = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry get() = controller.savedStateRegistry

    init {
        controller.performRestore(null)
        registry.currentState = Lifecycle.State.RESUMED
    }

    fun destroy() {
        registry.currentState = Lifecycle.State.DESTROYED
    }
}

/** An overlay window's content, in the palette the user chose for the overlays (read on every recomposition). */
fun overlayView(context: Context, owner: OverlayOwner, palette: () -> HfpsPalette, content: @Composable () -> Unit) =
    ComposeView(context).apply {
        setViewTreeLifecycleOwner(owner)
        setViewTreeSavedStateRegistryOwner(owner)
        setContent { HfpsTheme(darkTheme = isSystemInDarkTheme(), palette = palette()) { content() } }
    }

enum class BubbleLook { READY, UNLOADED, RECORDING, BUSY }

/**
 * The floating mic. At rest: a card-coloured disc with a hairline, the mic in the accent when the model is ready
 * (muted while it is not loaded). Recording: an accent disc with a stop square. Finishing: an accent disc, busy.
 */
@Composable
fun BubbleDisc(look: BubbleLook, size: Dp, modifier: Modifier = Modifier) {
    val c = HfpsTheme.colors
    val busy = look == BubbleLook.RECORDING || look == BubbleLook.BUSY
    Surface(
        modifier = modifier.size(size),
        shape = CircleShape,
        color = if (busy) c.primary else c.card,
        border = if (busy) null else BorderStroke(1.dp, c.border),
        shadowElevation = 2.dp,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                painterResource(
                    when (look) {
                        BubbleLook.RECORDING -> R.drawable.ic_bubble_stop
                        BubbleLook.BUSY -> R.drawable.ic_bubble_busy
                        else -> R.drawable.ic_bubble_mic
                    },
                ),
                contentDescription = null,
                modifier = Modifier.size(size * ICON_RATIO),
                tint = when (look) {
                    BubbleLook.READY -> c.primary
                    BubbleLook.UNLOADED -> c.mutedForeground
                    else -> c.primaryForeground
                },
            )
        }
    }
}

private const val ICON_RATIO = 24f / 52f

@Composable
private fun OverlayCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val c = HfpsTheme.colors
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = HfpsTheme.shapes.card,
        color = c.card,
        contentColor = c.cardForeground,
        border = BorderStroke(1.dp, c.hairline),
        shadowElevation = 2.dp,
        content = content,
    )
}

/**
 * The live caption above the bubble while recording: what has been understood so far, and the buttons that act on
 * this dictation (New line, Cancel). They go away while the text is being finished.
 */
@Composable
fun LiveCaption(text: String, finishing: Boolean, levels: List<Float>, onNewLine: () -> Unit, onCancel: () -> Unit) {
    val scroll = rememberScrollState()
    LaunchedEffect(text) { scroll.animateScrollTo(scroll.maxValue) }
    OverlayCard {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Eyebrow(
                    stringResource(if (finishing) R.string.caption_finishing else R.string.caption_listening),
                    Modifier.weight(1f),
                    color = HfpsTheme.colors.primary,
                )
                LevelMeter(levels)
            }
            Text(
                text.ifEmpty { stringResource(R.string.caption_hint) },
                modifier = Modifier.padding(top = 4.dp).heightIn(max = 96.dp).verticalScroll(scroll),
                style = HfpsTheme.typography.bodyLarge,
                color = if (text.isEmpty()) HfpsTheme.colors.mutedForeground else HfpsTheme.colors.cardForeground,
            )
            if (!finishing) {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GhostButton(stringResource(R.string.action_cancel), onCancel, icon = PhosphorRegular.X)
                    Spacer(Modifier.weight(1f))
                    SecondaryButton(stringResource(R.string.caption_new_line), onNewLine, icon = PhosphorRegular.KeyReturn)
                }
            }
        }
    }
}

/**
 * The microphone's input level, newest on the right: bars that move with the voice and lie flat in silence, so
 * you can see it hears you. Empty when not recording.
 */
@Composable
fun LevelMeter(levels: List<Float>, modifier: Modifier = Modifier) {
    val color = HfpsTheme.colors.primary
    val description = stringResource(R.string.level_description)
    Canvas(modifier.size(width = (DictationCore.LEVEL_BARS * 5).dp, height = 24.dp).semantics { contentDescription = description }) {
        val step = size.width / DictationCore.LEVEL_BARS
        val bar = step * 0.6f
        levels.forEachIndexed { i, level ->
            val h = maxOf(bar, level * size.height)
            val x = i * step + (step - bar) / 2
            drawRoundRect(color, Offset(x, (size.height - h) / 2), Size(bar, h), CornerRadius(bar / 2))
        }
    }
}

/** Next to the bubble for a few seconds after an insertion: removes exactly that text from the field. */
@Composable
fun UndoPill(onUndo: () -> Unit, enabled: Boolean = true) {
    val c = HfpsTheme.colors
    Surface(
        onClick = onUndo,
        enabled = enabled,
        shape = HfpsTheme.shapes.control,
        color = c.card,
        contentColor = c.cardForeground,
        border = BorderStroke(1.dp, c.hairline),
        shadowElevation = 2.dp,
    ) {
        val tint = if (enabled) c.cardForeground else c.mutedForeground
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(PhosphorRegular.ArrowCounterClockwise, contentDescription = null, modifier = Modifier.size(20.dp), tint = tint)
            Text(stringResource(R.string.action_undo), Modifier.padding(start = 8.dp), style = HfpsTheme.typography.uiMedium, color = tint)
        }
    }
}

/** Asks once whether a correction the user just made should become a rule. */
@Composable
fun LearnPrompt(heard: String, write: String, onAlways: () -> Unit, onNotNow: () -> Unit) {
    OverlayCard {
        Column(Modifier.padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp)) {
            Eyebrow(stringResource(R.string.learn_title), color = HfpsTheme.colors.primary)
            Text(
                stringResource(R.string.learn_question, heard, write),
                modifier = Modifier.padding(top = 4.dp),
                style = HfpsTheme.typography.bodyLarge,
            )
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Spacer(Modifier.weight(1f))
                SecondaryButton(stringResource(R.string.learn_not_now), onNotNow)
                PrimaryButton(stringResource(R.string.learn_always), onAlways)
            }
        }
    }
}

/** Shown when the text could not be inserted: it stays here, in history and can be copied or inserted again. */
@Composable
fun FallbackCard(text: String, onCopy: () -> Unit, onInsert: () -> Unit, onDismiss: () -> Unit) {
    OverlayCard {
        Column(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Eyebrow(stringResource(R.string.fallback_title), Modifier.weight(1f), color = HfpsTheme.colors.warning)
                HfpsIconButton(PhosphorRegular.X, stringResource(R.string.action_dismiss), onDismiss)
            }
            Text(
                text,
                modifier = Modifier.padding(end = 12.dp).heightIn(max = 140.dp).verticalScroll(rememberScrollState()),
                style = HfpsTheme.typography.bodyLarge,
            )
            Text(
                stringResource(R.string.fallback_body),
                modifier = Modifier.padding(top = 8.dp, end = 12.dp),
                style = HfpsTheme.typography.small,
                color = HfpsTheme.colors.mutedForeground,
            )
            Row(Modifier.padding(top = 12.dp, end = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Spacer(Modifier.weight(1f))
                SecondaryButton(stringResource(R.string.action_copy), onCopy, icon = PhosphorRegular.Copy)
                PrimaryButton(stringResource(R.string.action_insert_again), onInsert, icon = PhosphorRegular.ArrowSquareIn)
            }
        }
    }
}

/** The bubble's long-press menu. [onUndo] is there while the last dictation can still be undone in this field. */
@Composable
fun BubbleMenu(onUndo: (() -> Unit)?, onHistory: () -> Unit, onSettings: () -> Unit, onTurnOff: () -> Unit) {
    Column(Modifier.width(260.dp)) {
        HfpsGroup {
            if (onUndo != null) {
                HfpsListRow(stringResource(R.string.menu_undo), icon = PhosphorRegular.ArrowCounterClockwise, onClick = onUndo)
            }
            HfpsListRow(stringResource(R.string.menu_history), icon = PhosphorRegular.ClockCounterClockwise, onClick = onHistory)
            HfpsListRow(stringResource(R.string.menu_settings), icon = PhosphorRegular.Gear, onClick = onSettings)
            HfpsListRow(stringResource(R.string.menu_turn_off), icon = PhosphorRegular.Power, onClick = onTurnOff)
        }
    }
}
