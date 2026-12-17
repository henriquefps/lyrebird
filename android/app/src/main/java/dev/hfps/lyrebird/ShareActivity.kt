package dev.hfps.lyrebird

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import dev.hfps.lyrebird.designsystem.components.HfpsGroup
import dev.hfps.lyrebird.designsystem.components.HfpsGroupedScaffold
import dev.hfps.lyrebird.designsystem.components.HfpsListRow
import dev.hfps.lyrebird.designsystem.components.HfpsTopBar
import dev.hfps.lyrebird.designsystem.icons.PhosphorRegular
import dev.hfps.lyrebird.designsystem.theme.HfpsTheme

/**
 * "Transcribe" in Android's share sheet for audio (WhatsApp voice notes, recordings, any audio file). Hands the
 * files to [SharedAudio] and shows each one's progress and text, with Copy and Share.
 */
class ShareActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // long audio: do not sleep mid-way
        if (savedInstanceState == null) take(intent)
        setContent {
            HfpsTheme(darkTheme = isSystemInDarkTheme()) { SharedAudioScreen(onBack = ::finish) }
        }
    }

    override fun onResume() {
        super.onResume()
        LyrebirdAccessibilityService.appInFront = true
        LyrebirdAccessibilityService.instance?.refreshKeyboard()
    }

    override fun onPause() {
        LyrebirdAccessibilityService.appInFront = false
        LyrebirdAccessibilityService.instance?.refreshKeyboard()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    override fun onDestroy() {
        if (isFinishing) SharedAudio.clearFinished()
        super.onDestroy()
    }

    private fun take(intent: Intent) {
        val uris = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }
        if (uris.isNotEmpty()) SharedAudio.add(this, uris)
    }
}

@Composable
private fun SharedAudioScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val items by SharedAudio.items.collectAsState()
    val engine = if (EngineSettings.mode(context) == EngineMode.CLOUD) {
        stringResource(R.string.engine_gemini)
    } else {
        SelectedModel.get(context).displayName
    }
    HfpsGroupedScaffold(
        topBar = { HfpsTopBar(stringResource(R.string.screen_shared), onBack = onBack) },
        intro = stringResource(R.string.shared_intro, engine),
    ) {
        if (items.isEmpty()) HfpsGroup { HfpsListRow(stringResource(R.string.shared_empty)) }
        items.forEach { item -> SharedItemGroup(item) }
    }
}

@Composable
private fun SharedItemGroup(item: SharedItem) {
    val context = LocalContext.current
    val status = when (item.status) {
        SharedItem.Status.WAITING -> stringResource(R.string.shared_waiting)
        SharedItem.Status.DECODING -> stringResource(R.string.shared_decoding)
        SharedItem.Status.TRANSCRIBING -> stringResource(R.string.shared_transcribing, item.part, item.parts)
        SharedItem.Status.DONE -> stringResource(R.string.shared_done)
        SharedItem.Status.FAILED -> stringResource(R.string.shared_failed, item.error.orEmpty())
    }
    HfpsGroup {
        HfpsListRow(item.name, subtitle = status, icon = PhosphorRegular.FileAudio)
        if (item.status == SharedItem.Status.DONE) {
            SelectionContainer {
                Text(
                    item.text.ifEmpty { stringResource(R.string.shared_no_speech) },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    style = HfpsTheme.typography.bodyLarge,
                    color = if (item.text.isEmpty()) HfpsTheme.colors.mutedForeground else HfpsTheme.colors.cardForeground,
                )
            }
            if (item.text.isNotEmpty()) {
                HfpsListRow(stringResource(R.string.action_copy), icon = PhosphorRegular.Copy, onClick = {
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("lyrebird", item.text))
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, R.string.toast_copied, Toast.LENGTH_SHORT).show()
                })
                HfpsListRow(stringResource(R.string.action_share), icon = PhosphorRegular.ShareNetwork, onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, item.text)
                    context.startActivity(Intent.createChooser(send, null))
                })
            }
        }
    }
}
