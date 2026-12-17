package dev.hfps.lyrebird

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.hfps.lyrebird.designsystem.components.HfpsGroup
import dev.hfps.lyrebird.designsystem.components.HfpsGroupedScaffold
import dev.hfps.lyrebird.designsystem.components.HfpsListRow
import dev.hfps.lyrebird.designsystem.components.HfpsSwitchRow
import dev.hfps.lyrebird.designsystem.components.HfpsTopBar
import dev.hfps.lyrebird.designsystem.components.RowMark
import dev.hfps.lyrebird.designsystem.icons.PhosphorRegular
import dev.hfps.lyrebird.designsystem.theme.HfpsTheme

enum class Screen { HOME, ENGINE, API_KEY, DICTIONARY, BUBBLE, APPEARANCE, MEMORY, HISTORY, KEYBOARD }

class MainActivity : ComponentActivity() {

    private val micPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val notificationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** A screen asked for from outside (the bubble's menu), consumed by the navigation. */
    private var requested by mutableStateOf<Screen?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        requested = screenFrom(intent)
        setContent {
            HfpsTheme(darkTheme = isSystemInDarkTheme()) {
                App(
                    requested = requested,
                    onRequestHandled = { requested = null },
                    onRequestMic = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                )
            }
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
        requested = screenFrom(intent)
    }

    private fun screenFrom(intent: Intent?) =
        intent?.getStringExtra(EXTRA_SCREEN)?.let { name -> Screen.entries.firstOrNull { it.name == name } }

    companion object {
        const val EXTRA_SCREEN = "screen"
        val SCREEN_HISTORY = Screen.HISTORY.name
    }
}

@Composable
private fun App(requested: Screen?, onRequestHandled: () -> Unit, onRequestMic: () -> Unit) {
    var stack by remember { mutableStateOf(listOf(Screen.HOME)) }
    if (requested != null) {
        stack = if (requested == Screen.HOME) listOf(Screen.HOME) else listOf(Screen.HOME, requested)
        onRequestHandled()
    }
    val open: (Screen) -> Unit = { stack = stack + it }
    val back: () -> Unit = { stack = stack.dropLast(1) }
    BackHandler(enabled = stack.size > 1, onBack = back)
    when (stack.last()) {
        Screen.HOME -> HomeScreen(onRequestMic, open)
        Screen.ENGINE -> EngineScreen(back, open)
        Screen.API_KEY -> ApiKeyScreen(back)
        Screen.DICTIONARY -> DictionaryScreen(back)
        Screen.BUBBLE -> BubbleScreen(back, open)
        Screen.APPEARANCE -> AppearanceScreen(back)
        Screen.MEMORY -> MemoryScreen(back)
        Screen.HISTORY -> HistoryScreen(back)
        Screen.KEYBOARD -> KeyboardScreen(back)
    }
}

private fun hasMic(context: Context) =
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

private fun hasAccessibility(context: Context): Boolean {
    val expected = ComponentName(context, LyrebirdAccessibilityService::class.java).flattenToString()
    val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
    return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
}

/** Runs [onResume] now and every time the activity comes back (permissions change in System Settings). */
@Composable
fun OnResume(onResume: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) onResume() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
}

@Composable
private fun HomeScreen(onRequestMic: () -> Unit, open: (Screen) -> Unit) {
    val context = LocalContext.current
    val res = LocalResources.current
    var mic by remember { mutableStateOf(hasMic(context)) }
    var overlay by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var accessibility by remember { mutableStateOf(hasAccessibility(context)) }
    var running by remember { mutableStateOf(OverlayService.running) }
    var engineReady by remember { mutableStateOf(false) }
    var engineValue by remember { mutableStateOf("") }
    var historyCount by remember { mutableIntStateOf(0) }
    var dictionaryCount by remember { mutableIntStateOf(0) }
    var keyboard by remember { mutableStateOf(false) }
    val refresh = {
        mic = hasMic(context)
        overlay = Settings.canDrawOverlays(context)
        accessibility = hasAccessibility(context)
        running = OverlayService.running
        val cloud = EngineSettings.mode(context) == EngineMode.CLOUD
        engineReady = if (cloud) EngineSettings.apiKey(context).isNotBlank() else ModelDownloader.isDownloaded(context, SelectedModel.get(context))
        engineValue = if (cloud) {
            res.getString(if (EngineSettings.model(context) == GeminiModelCatalog.LIVE) R.string.engine_value_gemini_live else R.string.engine_value_gemini_batch)
        } else {
            res.getString(R.string.engine_value_offline, SelectedModel.get(context).displayName)
        }
        historyCount = HistoryStore.getAll(context).size
        Dictionary.get(context).let { dictionaryCount = it.replacements.size + it.words.size }
        keyboard = keyboardEnabled(context)
    }
    OnResume(refresh)
    val allReady = mic && overlay && accessibility && engineReady

    HfpsGroupedScaffold(
        topBar = { HfpsTopBar(stringResource(R.string.app_name)) },
        intro = stringResource(R.string.home_intro),
    ) {
        HfpsGroup(
            title = stringResource(R.string.home_group_mic),
            footnote = stringResource(if (allReady) R.string.home_mic_footnote else R.string.home_mic_footnote_not_ready),
        ) {
            HfpsSwitchRow(
                title = stringResource(R.string.home_mic_switch),
                subtitle = stringResource(R.string.home_mic_switch_subtitle),
                checked = running,
                enabled = allReady || running,
                onCheckedChange = { on ->
                    val intent = Intent(context, OverlayService::class.java)
                    if (on) ContextCompat.startForegroundService(context, intent) else context.stopService(intent)
                    running = on
                },
            )
        }
        HfpsGroup(title = stringResource(R.string.home_group_keyboard)) {
            HfpsListRow(
                stringResource(R.string.screen_keyboard),
                subtitle = stringResource(R.string.keyboard_row_subtitle),
                icon = PhosphorRegular.Keyboard,
                value = stringResource(if (keyboard) R.string.keyboard_on else R.string.keyboard_off),
                mark = RowMark.Screen,
                onClick = { open(Screen.KEYBOARD) },
            )
        }
        HfpsGroup(title = stringResource(R.string.home_group_permissions)) {
            PermissionRow(R.string.perm_mic, R.string.perm_mic_subtitle, PhosphorRegular.Microphone, mic) { onRequestMic() }
            PermissionRow(R.string.perm_overlay, R.string.perm_overlay_subtitle, PhosphorRegular.DeviceMobile, overlay) {
                context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
            }
            PermissionRow(R.string.perm_accessibility, R.string.perm_accessibility_subtitle, PhosphorRegular.Keyboard, accessibility) {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        HfpsGroup(title = stringResource(R.string.home_group_settings)) {
            HfpsListRow(
                stringResource(R.string.screen_engine),
                icon = PhosphorRegular.Waveform,
                value = engineValue,
                subtitle = if (engineReady) null else stringResource(R.string.engine_not_ready),
                mark = RowMark.Screen,
                onClick = { open(Screen.ENGINE) },
            )
            HfpsListRow(stringResource(R.string.screen_bubble), icon = PhosphorRegular.SlidersHorizontal, mark = RowMark.Screen, onClick = { open(Screen.BUBBLE) })
            HfpsListRow(
                stringResource(R.string.screen_dictionary),
                icon = PhosphorRegular.BookOpenText,
                value = dictionaryCount.toString(),
                mark = RowMark.Screen,
                onClick = { open(Screen.DICTIONARY) },
            )
            HfpsListRow(
                stringResource(R.string.screen_memory),
                icon = PhosphorRegular.Memory,
                value = stringResource(if (EngineStats.modelLoaded) R.string.memory_loaded else R.string.memory_not_loaded),
                mark = RowMark.Screen,
                onClick = { open(Screen.MEMORY) },
            )
            HfpsListRow(
                stringResource(R.string.screen_history),
                icon = PhosphorRegular.ClockCounterClockwise,
                value = historyCount.toString(),
                mark = RowMark.Screen,
                onClick = { open(Screen.HISTORY) },
            )
        }
    }
}

@Composable
private fun PermissionRow(title: Int, subtitle: Int, icon: androidx.compose.ui.graphics.vector.ImageVector, granted: Boolean, onRequest: () -> Unit) {
    HfpsListRow(
        stringResource(title),
        subtitle = stringResource(subtitle),
        icon = icon,
        iconTint = if (granted) HfpsTheme.colors.primary else null,
        value = stringResource(if (granted) R.string.perm_granted else R.string.perm_grant),
        mark = if (granted) null else RowMark.External,
        onClick = if (granted) null else onRequest,
    )
}
