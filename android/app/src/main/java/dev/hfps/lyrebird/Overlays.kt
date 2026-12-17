package dev.hfps.lyrebird

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.hfps.lyrebird.designsystem.components.Eyebrow
import dev.hfps.lyrebird.designsystem.components.HfpsGroup
import dev.hfps.lyrebird.designsystem.components.HfpsIconButton
import dev.hfps.lyrebird.designsystem.components.HfpsListRow
import dev.hfps.lyrebird.designsystem.components.PrimaryButton
import dev.hfps.lyrebird.designsystem.components.SecondaryButton
import dev.hfps.lyrebird.designsystem.icons.PhosphorRegular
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

fun overlayView(context: Context, owner: OverlayOwner, content: @Composable () -> Unit) = ComposeView(context).apply {
    setViewTreeLifecycleOwner(owner)
    setViewTreeSavedStateRegistryOwner(owner)
    setContent { HfpsTheme(darkTheme = isSystemInDarkTheme()) { content() } }
}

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

/** The live caption above the bubble while recording: what has been understood so far. */
@Composable
fun LiveCaption(text: String, finishing: Boolean) {
    val scroll = rememberScrollState()
    LaunchedEffect(text) { scroll.animateScrollTo(scroll.maxValue) }
    OverlayCard {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Eyebrow(
                stringResource(if (finishing) R.string.caption_finishing else R.string.caption_listening),
                color = HfpsTheme.colors.primary,
            )
            Text(
                text.ifEmpty { stringResource(R.string.caption_hint) },
                modifier = Modifier.padding(top = 4.dp).heightIn(max = 96.dp).verticalScroll(scroll),
                style = HfpsTheme.typography.bodyLarge,
                color = if (text.isEmpty()) HfpsTheme.colors.mutedForeground else HfpsTheme.colors.cardForeground,
            )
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

/** The bubble's long-press menu. */
@Composable
fun BubbleMenu(onHistory: () -> Unit, onSettings: () -> Unit, onTurnOff: () -> Unit) {
    Column(Modifier.width(260.dp)) {
        HfpsGroup {
            HfpsListRow(stringResource(R.string.menu_history), icon = PhosphorRegular.ClockCounterClockwise, onClick = onHistory)
            HfpsListRow(stringResource(R.string.menu_settings), icon = PhosphorRegular.Gear, onClick = onSettings)
            HfpsListRow(stringResource(R.string.menu_turn_off), icon = PhosphorRegular.Power, onClick = onTurnOff)
        }
    }
}
