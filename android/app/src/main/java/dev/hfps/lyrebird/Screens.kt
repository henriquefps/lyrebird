package dev.hfps.lyrebird

import android.content.ClipData
import android.content.Context
import android.content.ClipboardManager
import android.content.Intent
import android.os.Debug
import android.provider.Settings
import android.text.format.DateUtils
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.hfps.lyrebird.designsystem.components.DestructiveButton
import dev.hfps.lyrebird.designsystem.components.GhostButton
import dev.hfps.lyrebird.designsystem.components.HfpsBottomSheet
import dev.hfps.lyrebird.designsystem.components.HfpsChip
import dev.hfps.lyrebird.designsystem.components.HfpsChoiceRow
import dev.hfps.lyrebird.designsystem.components.HfpsFootnote
import dev.hfps.lyrebird.designsystem.components.HfpsGroup
import dev.hfps.lyrebird.designsystem.components.HfpsGroupedScaffold
import dev.hfps.lyrebird.designsystem.components.HfpsListRow
import dev.hfps.lyrebird.designsystem.components.HfpsSheetActions
import dev.hfps.lyrebird.designsystem.components.HfpsSwitchRow
import dev.hfps.lyrebird.designsystem.components.HfpsTopBar
import dev.hfps.lyrebird.designsystem.components.PrimaryButton
import dev.hfps.lyrebird.designsystem.components.RowMark
import dev.hfps.lyrebird.designsystem.components.RowTone
import dev.hfps.lyrebird.designsystem.components.SecondaryButton
import dev.hfps.lyrebird.designsystem.components.slider.HfpsSlider
import dev.hfps.lyrebird.designsystem.components.slider.SliderSpec
import dev.hfps.lyrebird.designsystem.icons.PhosphorRegular
import dev.hfps.lyrebird.designsystem.theme.HfpsPalette
import dev.hfps.lyrebird.designsystem.theme.HfpsTheme
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** "Just now" under a minute (DateUtils would say "0 minutes ago"), then "3 minutes ago", "yesterday"... */
private fun relativeTime(context: android.content.Context, t: Long): String =
    if (System.currentTimeMillis() - t < DateUtils.MINUTE_IN_MILLIS) context.getString(R.string.just_now)
    else DateUtils.getRelativeTimeSpanString(t).toString()

@Composable
private fun Page(title: Int, intro: Int, onBack: () -> Unit, content: @Composable () -> Unit) {
    HfpsGroupedScaffold(
        topBar = { HfpsTopBar(stringResource(title), onBack = onBack) },
        intro = stringResource(intro),
    ) { content() }
}

// MARK: - Engine

@Composable
fun EngineScreen(onBack: () -> Unit, open: (Screen) -> Unit) {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(EngineSettings.mode(context)) }
    var selectedModel by remember { mutableStateOf(SelectedModel.get(context).id) }
    var geminiModel by remember { mutableStateOf(EngineSettings.model(context)) }
    var hasKey by remember { mutableStateOf(false) }
    OnResume { hasKey = EngineSettings.apiKey(context).isNotBlank() }
    val downloads by ModelDownloadService.progress.collectAsState()

    Page(R.string.screen_engine, R.string.engine_intro, onBack) {
        HfpsGroup(title = stringResource(R.string.engine_group_where), cardModifier = Modifier.selectableGroup()) {
            HfpsChoiceRow(
                stringResource(R.string.engine_offline),
                selected = mode == EngineMode.LOCAL,
                onSelect = { mode = EngineMode.LOCAL; EngineSettings.setMode(context, mode) },
                detail = stringResource(R.string.engine_offline_detail),
            )
            HfpsChoiceRow(
                stringResource(R.string.engine_gemini),
                selected = mode == EngineMode.CLOUD,
                onSelect = { mode = EngineMode.CLOUD; EngineSettings.setMode(context, mode) },
                detail = stringResource(R.string.engine_gemini_detail),
            )
        }
        if (mode == EngineMode.LOCAL) {
            HfpsGroup(
                title = stringResource(R.string.engine_group_model),
                footnote = stringResource(R.string.engine_model_footnote),
                cardModifier = Modifier.selectableGroup(),
            ) {
                ModelCatalog.ALL.forEach { model ->
                    val state = downloads[model.id]
                    val downloaded = state?.downloaded ?: ModelDownloader.isDownloaded(context, model)
                    val status = when {
                        state?.extracting == true -> stringResource(R.string.model_extracting)
                        state?.downloadProgress != null -> stringResource(R.string.model_downloading, (state.downloadProgress * 100).roundToInt())
                        state?.error != null -> stringResource(R.string.model_failed, state.error)
                        downloaded -> stringResource(R.string.model_downloaded)
                        else -> stringResource(R.string.model_not_downloaded, model.approxSizeMb)
                    }
                    HfpsChoiceRow(
                        model.displayName,
                        selected = model.id == selectedModel,
                        onSelect = { SelectedModel.set(context, model); selectedModel = model.id },
                        detail = stringResource(model.description) + "\n" + status,
                    )
                }
            }
            val selected = ModelCatalog.byId(selectedModel) ?: ModelCatalog.DEFAULT
            val state = downloads[selected.id]
            val busy = state?.downloadProgress != null || state?.extracting == true
            if (!(state?.downloaded ?: ModelDownloader.isDownloaded(context, selected)) && !busy) {
                HfpsGroup {
                    HfpsListRow(
                        stringResource(R.string.model_download, selected.displayName, selected.approxSizeMb),
                        icon = PhosphorRegular.DownloadSimple,
                        tone = RowTone.Action,
                        onClick = { ModelDownloadService.start(context, selected) },
                    )
                }
            }
        } else {
            HfpsGroup(
                title = stringResource(R.string.engine_group_gemini_model),
                footnote = stringResource(R.string.engine_gemini_footnote),
                cardModifier = Modifier.selectableGroup(),
            ) {
                HfpsChoiceRow(
                    stringResource(R.string.gemini_live),
                    selected = geminiModel == GeminiModelCatalog.LIVE,
                    onSelect = { geminiModel = GeminiModelCatalog.LIVE; EngineSettings.setModel(context, geminiModel) },
                    detail = stringResource(R.string.gemini_live_detail),
                )
                HfpsChoiceRow(
                    stringResource(R.string.gemini_batch),
                    selected = geminiModel == GeminiModelCatalog.BATCH,
                    onSelect = { geminiModel = GeminiModelCatalog.BATCH; EngineSettings.setModel(context, geminiModel) },
                    detail = stringResource(R.string.gemini_batch_detail),
                )
            }
            HfpsGroup(title = stringResource(R.string.engine_group_gemini_setup)) {
                HfpsListRow(
                    stringResource(R.string.screen_api_key),
                    icon = PhosphorRegular.Key,
                    value = stringResource(if (hasKey) R.string.api_key_set else R.string.api_key_missing),
                    mark = RowMark.Screen,
                    onClick = { open(Screen.API_KEY) },
                )
            }
        }
    }
}

@Composable
fun ApiKeyScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var saved by remember { mutableStateOf(EngineSettings.apiKey(context)) }
    var field by remember { mutableStateOf(saved) }
    Page(R.string.screen_api_key, R.string.api_key_intro, onBack) {
        Spacer(Modifier.padding(top = 16.dp))
        OutlinedTextField(
            value = field,
            onValueChange = { field = it },
            label = { Text(stringResource(R.string.screen_api_key)) },
            visualTransformation = PasswordVisualTransformation(),
            // A password field: the keyboard neither learns nor suggests the key.
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        HfpsFootnote(stringResource(R.string.api_key_footnote))
        Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (saved.isNotEmpty()) {
                GhostButton(stringResource(R.string.action_remove), {
                    EngineSettings.setApiKey(context, "")
                    saved = ""
                    field = ""
                })
            }
            Spacer(Modifier.weight(1f))
            PrimaryButton(stringResource(R.string.action_save), {
                EngineSettings.setApiKey(context, field)
                saved = field.trim()
                onBack()
            }, enabled = field.trim() != saved && field.isNotBlank())
        }
    }
}

// MARK: - Bubble

@Composable
fun BubbleScreen(onBack: () -> Unit, open: (Screen) -> Unit) {
    val context = LocalContext.current
    val res = LocalResources.current
    var silence by remember { mutableFloatStateOf(BubbleSettings.silenceMs(context) / 1000f) }
    val seconds = SliderSpec(min = 1f, max = 6f, neutral = 2f, step = 0.5f, fineStep = 0.1f, bipolar = false)
    Page(R.string.screen_bubble, R.string.bubble_intro, onBack) {
        HfpsGroup(title = stringResource(R.string.bubble_group_listening), footnote = stringResource(R.string.bubble_silence_footnote)) {
            HfpsSlider(
                label = stringResource(R.string.bubble_silence),
                value = silence,
                spec = seconds,
                format = { res.getString(R.string.seconds_value, it) },
                onValueChange = { silence = it },
                onReset = { silence = BubbleSettings.DEFAULT_SILENCE_MS / 1000f },
                onValueChangeFinished = { BubbleSettings.setSilenceMs(context, (silence * 1000).roundToInt()) },
                modifier = Modifier.padding(horizontal = 15.dp),
            )
        }
        HfpsGroup {
            HfpsListRow(
                stringResource(R.string.screen_appearance),
                subtitle = stringResource(R.string.appearance_row_subtitle),
                icon = PhosphorRegular.Palette,
                mark = RowMark.Screen,
                onClick = { open(Screen.APPEARANCE) },
            )
        }
        HfpsGroup(title = stringResource(R.string.bubble_group_gestures), footnote = stringResource(R.string.gestures_footnote)) {
            HfpsListRow(stringResource(R.string.gesture_tap), value = stringResource(R.string.gesture_tap_value))
            HfpsListRow(stringResource(R.string.gesture_drag), value = stringResource(R.string.gesture_drag_value))
            HfpsListRow(stringResource(R.string.gesture_long_press), value = stringResource(R.string.gesture_long_press_value))
        }
    }
}

/**
 * How the overlays look: palette (only the bubble, caption and cards; the app stays violet), bubble size and side,
 * resting opacity. The preview on top is the real overlay components in the chosen palette, light or dark as the
 * system is.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppearanceScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val res = LocalResources.current
    var palette by remember { mutableStateOf(BubbleSettings.palette(context)) }
    var size by remember { mutableIntStateOf(BubbleSettings.sizeDp(context)) }
    var right by remember { mutableStateOf(BubbleSettings.onRight(context)) }
    var idle by remember { mutableFloatStateOf(BubbleSettings.idleOpacity(context)) }
    var unloaded by remember { mutableFloatStateOf(BubbleSettings.unloadedOpacity(context)) }
    val percent = SliderSpec(min = 0.1f, max = 1f, neutral = 0.9f, step = 0.05f, fineStep = 0.01f, bipolar = false)
    Page(R.string.screen_appearance, R.string.appearance_intro, onBack) {
        HfpsGroup(title = stringResource(R.string.appearance_group_preview)) {
            OverlayPreview(palette, size, right, idle)
        }
        HfpsGroup(title = stringResource(R.string.bubble_group_opacity), footnote = stringResource(R.string.bubble_opacity_footnote)) {
            HfpsSlider(
                label = stringResource(R.string.bubble_opacity_ready),
                value = idle,
                spec = percent,
                format = { res.getString(R.string.percent_value, (it * 100).roundToInt()) },
                onValueChange = { idle = it },
                onReset = { idle = BubbleSettings.DEFAULT_IDLE_OPACITY },
                onValueChangeFinished = { BubbleSettings.setIdleOpacity(context, idle) },
                modifier = Modifier.padding(horizontal = 15.dp),
            )
            HfpsSlider(
                label = stringResource(R.string.bubble_opacity_unloaded),
                value = unloaded,
                spec = percent.copy(neutral = BubbleSettings.DEFAULT_UNLOADED_OPACITY),
                format = { res.getString(R.string.percent_value, (it * 100).roundToInt()) },
                onValueChange = { unloaded = it },
                onReset = { unloaded = BubbleSettings.DEFAULT_UNLOADED_OPACITY },
                onValueChangeFinished = { BubbleSettings.setUnloadedOpacity(context, unloaded) },
                modifier = Modifier.padding(horizontal = 15.dp),
            )
        }
        HfpsGroup(title = stringResource(R.string.appearance_group_palette), footnote = stringResource(R.string.appearance_palette_footnote)) {
            ChipRow {
                HfpsPalette.entries.forEach { p ->
                    HfpsChip(stringResource(paletteName(p)), selected = p == palette, onClick = { palette = p; BubbleSettings.setPalette(context, p) })
                }
            }
        }
        HfpsGroup(title = stringResource(R.string.appearance_group_bubble), footnote = stringResource(R.string.appearance_bubble_footnote)) {
            ChipRow {
                BubbleSettings.SIZES_DP.zip(listOf(R.string.size_small, R.string.size_medium, R.string.size_large)).forEach { (dp, label) ->
                    HfpsChip(stringResource(label), selected = dp == size, onClick = { size = dp; BubbleSettings.setSizeDp(context, dp) })
                }
            }
            ChipRow {
                HfpsChip(stringResource(R.string.side_left), selected = !right, onClick = { right = false; BubbleSettings.setRight(context, false) })
                HfpsChip(stringResource(R.string.side_right), selected = right, onClick = { right = true; BubbleSettings.setRight(context, true) })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChipRow(content: @Composable () -> Unit) {
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        content()
    }
}

private fun paletteName(p: HfpsPalette) = when (p) {
    HfpsPalette.Blue -> R.string.palette_blue
    HfpsPalette.Olive -> R.string.palette_olive
    HfpsPalette.Violet -> R.string.palette_violet
    HfpsPalette.Rose -> R.string.palette_rose
    HfpsPalette.Graphite -> R.string.palette_graphite
}

/**
 * The overlays as they look while dictating: the caption above the bubble, Undo after a phrase went in, the
 * bubble recording and, at the edge, at rest (with its resting opacity).
 */
@Composable
private fun OverlayPreview(palette: HfpsPalette, sizeDp: Int, right: Boolean, idleOpacity: Float) {
    HfpsTheme(darkTheme = isSystemInDarkTheme(), palette = palette) {
        Column(
            Modifier.fillMaxWidth().background(HfpsTheme.colors.background).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LiveCaption(stringResource(R.string.preview_caption), finishing = false, onNewLine = {}, onCancel = {})
            Row(
                Modifier.align(if (right) Alignment.End else Alignment.Start),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val items = listOf<@Composable () -> Unit>(
                    { UndoPill {} },
                    { BubbleDisc(BubbleLook.RECORDING, sizeDp.dp) },
                    { BubbleDisc(BubbleLook.READY, sizeDp.dp, Modifier.alpha(idleOpacity)) },
                )
                (if (right) items else items.reversed()).forEach { it() }
            }
        }
    }
}

// MARK: - Keyboard

fun keyboardEnabled(context: Context) =
    context.getSystemService(InputMethodManager::class.java).enabledInputMethodList.any { it.packageName == context.packageName }

/** The voice keyboard: turn it on, how to switch to it and back, and whether it returns by itself. */
@Composable
fun KeyboardScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(false) }
    var returns by remember { mutableStateOf(BubbleSettings.keyboardReturns(context)) }
    OnResume { enabled = keyboardEnabled(context) }
    Page(R.string.screen_keyboard, R.string.keyboard_intro, onBack) {
        HfpsGroup(title = stringResource(R.string.keyboard_group_setup)) {
            HfpsListRow(
                stringResource(R.string.keyboard_enable),
                subtitle = stringResource(R.string.keyboard_enable_subtitle),
                icon = PhosphorRegular.Keyboard,
                iconTint = if (enabled) HfpsTheme.colors.primary else null,
                value = stringResource(if (enabled) R.string.keyboard_on else R.string.keyboard_off),
                mark = RowMark.External,
                onClick = { context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) },
            )
            if (enabled) {
                HfpsListRow(
                    stringResource(R.string.keyboard_pick),
                    subtitle = stringResource(R.string.keyboard_pick_subtitle),
                    icon = PhosphorRegular.ListBullets,
                    onClick = { context.getSystemService(InputMethodManager::class.java).showInputMethodPicker() },
                )
            }
        }
        HfpsGroup(title = stringResource(R.string.keyboard_group_switch), footnote = stringResource(R.string.keyboard_switch_footnote)) {
            HfpsListRow(stringResource(R.string.keyboard_switch_nav), subtitle = stringResource(R.string.keyboard_switch_nav_subtitle))
            HfpsListRow(stringResource(R.string.keyboard_switch_gboard), subtitle = stringResource(R.string.keyboard_switch_gboard_subtitle))
        }
        HfpsGroup(title = stringResource(R.string.keyboard_group_behaviour), footnote = stringResource(R.string.keyboard_footnote)) {
            HfpsSwitchRow(
                title = stringResource(R.string.keyboard_returns),
                subtitle = stringResource(R.string.keyboard_returns_subtitle),
                checked = returns,
                onCheckedChange = { returns = it; BubbleSettings.setKeyboardReturns(context, it) },
            )
        }
    }
}

// MARK: - Memory

@Composable
fun MemoryScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val res = LocalResources.current
    var stats by remember { mutableStateOf(EngineStats.get(context)) }
    var loaded by remember { mutableStateOf(EngineStats.modelLoaded) }
    var appMb by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            stats = EngineStats.get(context)
            loaded = EngineStats.modelLoaded
            appMb = withContext(Dispatchers.Default) { (Debug.getPss() / 1024).toInt() }
            delay(1000)
        }
    }
    fun ago(t: Long) = if (t == 0L) res.getString(R.string.never) else relativeTime(context, t)
    Page(R.string.screen_memory, R.string.memory_intro, onBack) {
        HfpsGroup(title = stringResource(R.string.memory_group_now), footnote = stringResource(R.string.memory_now_footnote)) {
            HfpsListRow(stringResource(R.string.memory_model), value = stringResource(if (loaded) R.string.memory_loaded else R.string.memory_not_loaded))
            HfpsListRow(stringResource(R.string.memory_app), value = stringResource(R.string.mb_value, appMb))
            if (loaded) {
                HfpsListRow(
                    stringResource(R.string.memory_release_now),
                    icon = PhosphorRegular.Power,
                    tone = RowTone.Action,
                    onClick = { DictationCore.init(context); DictationCore.releaseNow() },
                )
            }
        }
        HfpsGroup(title = stringResource(R.string.memory_group_load)) {
            HfpsListRow(stringResource(R.string.memory_model_ram), value = if (stats.loadedAt == 0L) "–" else stringResource(R.string.mb_value, stats.modelRamMb))
            HfpsListRow(stringResource(R.string.memory_load_time), value = if (stats.loadedAt == 0L) "–" else stringResource(R.string.seconds_value, stats.loadMs / 1000f))
            HfpsListRow(stringResource(R.string.memory_when), value = ago(stats.loadedAt))
        }
        HfpsGroup(title = stringResource(R.string.memory_group_transcription), footnote = stringResource(R.string.memory_transcription_footnote)) {
            HfpsListRow(stringResource(R.string.memory_audio_length), value = if (stats.transcribedAt == 0L) "–" else stringResource(R.string.seconds_value, stats.audioMs / 1000f))
            HfpsListRow(stringResource(R.string.memory_transcription_time), value = if (stats.transcribedAt == 0L) "–" else stringResource(R.string.seconds_value, stats.transcribeMs / 1000f))
            HfpsListRow(stringResource(R.string.memory_when), value = ago(stats.transcribedAt))
        }
    }
}

// MARK: - History

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val res = LocalResources.current
    var history by remember { mutableStateOf(HistoryStore.getAll(context)) }
    var selected by remember { mutableStateOf<HistoryEntry?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var redoing by remember { mutableStateOf<Long?>(null) }
    var redoRequest by remember { mutableStateOf<HistoryEntry?>(null) }
    val hasKey = remember { EngineSettings.apiKey(context).isNotBlank() }

    LaunchedEffect(redoRequest) {
        val entry = redoRequest ?: return@LaunchedEffect
        redoing = entry.timestampMs
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val wav = HistoryStore.audioFile(context, entry)?.readBytes() ?: error(res.getString(R.string.history_no_audio))
                GeminiCloudEngine(context).transcribeWav(wav).also { HistoryStore.updateText(context, entry.timestampMs, it) }
            }
        }
        result.exceptionOrNull()?.let { Toast.makeText(context, it.message, Toast.LENGTH_LONG).show() }
        history = HistoryStore.getAll(context)
        redoing = null
        redoRequest = null
    }

    Page(R.string.screen_history, R.string.history_intro, onBack) {
        HfpsGroup {
            if (history.isEmpty()) HfpsListRow(stringResource(R.string.history_empty))
            history.forEach { entry ->
                val time = relativeTime(context, entry.timestampMs)
                HfpsListRow(
                    entry.text.ifEmpty { stringResource(R.string.history_not_transcribed) }.let { if (it.length > 280) it.take(280) + "…" else it },
                    subtitle = when {
                        redoing == entry.timestampMs -> stringResource(R.string.history_redoing)
                        entry.shared -> stringResource(R.string.history_shared, time)
                        HistoryStore.audioFile(context, entry) != null -> stringResource(R.string.history_with_audio, time)
                        else -> time
                    },
                    onClick = { selected = entry },
                )
            }
        }
        if (history.isNotEmpty()) {
            HfpsGroup(title = stringResource(R.string.history_group_danger), footnote = stringResource(R.string.history_clear_footnote)) {
                HfpsListRow(stringResource(R.string.history_clear), icon = PhosphorRegular.Trash, tone = RowTone.Danger, onClick = { confirmClear = true })
            }
        }
    }

    selected?.let { entry ->
        val canRedo = hasKey && HistoryStore.audioFile(context, entry) != null
        HfpsBottomSheet(
            onDismissRequest = { selected = null },
            title = stringResource(R.string.history_entry_title),
            subtitle = relativeTime(context, entry.timestampMs),
        ) {
            HfpsGroup {
                if (entry.text.isNotEmpty()) {
                    HfpsListRow(stringResource(R.string.action_copy), icon = PhosphorRegular.Copy, onClick = {
                        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("lyrebird", entry.text))
                        selected = null
                    })
                }
                if (canRedo) {
                    HfpsListRow(
                        stringResource(R.string.history_redo),
                        subtitle = stringResource(R.string.history_redo_subtitle),
                        icon = PhosphorRegular.Sparkle,
                        onClick = { redoRequest = entry; selected = null },
                    )
                }
            }
            if (!canRedo) HfpsFootnote(stringResource(if (hasKey) R.string.history_redo_no_audio else R.string.history_redo_no_key))
        }
    }

    if (confirmClear) {
        HfpsBottomSheet(
            onDismissRequest = { confirmClear = false },
            title = stringResource(R.string.history_clear_confirm_title),
            subtitle = stringResource(R.string.history_clear_footnote),
        ) {
            HfpsSheetActions {
                SecondaryButton(stringResource(R.string.action_cancel), { confirmClear = false })
                DestructiveButton(stringResource(R.string.history_clear), {
                    HistoryStore.clear(context)
                    history = emptyList()
                    confirmClear = false
                })
            }
        }
    }
}

// MARK: - Dictionary

private sealed interface DictionaryEdit {
    data class Rule(val original: Replacement?) : DictionaryEdit
    data class Word(val original: String?) : DictionaryEdit
}

/**
 * Replacements ("heard → write", for every engine, learned or added) and the user's words (Gemini vocabulary,
 * Parakeet hotwords). Tap a row to edit or delete it; the last row of each group adds one.
 */
@Composable
fun DictionaryScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var data by remember { mutableStateOf(Dictionary.get(context)) }
    var editing by remember { mutableStateOf<DictionaryEdit?>(null) }
    val update: (DictionaryData) -> Unit = { Dictionary.save(context, it); data = Dictionary.get(context) }

    Page(R.string.screen_dictionary, R.string.dictionary_intro, onBack) {
        HfpsGroup(title = stringResource(R.string.dictionary_group_replacements), footnote = stringResource(R.string.dictionary_replacements_footnote)) {
            data.replacements.forEach { r ->
                HfpsListRow(
                    stringResource(R.string.replacement_value, r.heard, r.write),
                    subtitle = stringResource(
                        when {
                            !r.learned -> R.string.replacement_manual
                            r.active -> R.string.replacement_learned
                            else -> R.string.replacement_pending
                        },
                    ),
                    onClick = { editing = DictionaryEdit.Rule(r) },
                )
            }
            HfpsListRow(stringResource(R.string.dictionary_add_replacement), icon = PhosphorRegular.Plus, tone = RowTone.Action, onClick = { editing = DictionaryEdit.Rule(null) })
        }
        HfpsGroup(title = stringResource(R.string.dictionary_group_words), footnote = stringResource(R.string.dictionary_words_footnote, Dictionary.MAX_WORDS)) {
            data.words.forEach { w -> HfpsListRow(w, onClick = { editing = DictionaryEdit.Word(w) }) }
            HfpsListRow(stringResource(R.string.dictionary_add_word), icon = PhosphorRegular.Plus, tone = RowTone.Action, onClick = { editing = DictionaryEdit.Word(null) })
        }
    }

    when (val e = editing) {
        is DictionaryEdit.Rule -> RuleSheet(
            e.original,
            onDismiss = { editing = null },
            onSave = { heard, write ->
                val others = data.replacements.filter { it !== e.original && !sameKey(it.heard, heard) }
                update(data.copy(replacements = others + Replacement(heard.trim(), write.trim())))
                editing = null
            },
            onDelete = { update(data.copy(replacements = data.replacements.filter { it !== e.original })); editing = null },
        )
        is DictionaryEdit.Word -> WordSheet(
            e.original,
            onDismiss = { editing = null },
            onSave = { text ->
                val words = if (e.original == null) data.words + text.lines() else data.words.map { if (it == e.original) text.trim() else it }
                update(data.copy(words = words))
                editing = null
            },
            onDelete = { update(data.copy(words = data.words.filter { it != e.original })); editing = null },
        )
        null -> {}
    }
}

/** Add or edit a replacement. Saving makes it the user's own (it applies at once, learned or not). */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun RuleSheet(original: Replacement?, onDismiss: () -> Unit, onSave: (String, String) -> Unit, onDelete: () -> Unit) {
    var heard by remember { mutableStateOf(original?.heard.orEmpty()) }
    var write by remember { mutableStateOf(original?.write.orEmpty()) }
    HfpsBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(if (original == null) R.string.dictionary_add_replacement else R.string.replacement_edit_title),
        subtitle = stringResource(R.string.replacement_sheet_subtitle),
    ) {
        OutlinedTextField(heard, { heard = it }, label = { Text(stringResource(R.string.replacement_heard)) }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        OutlinedTextField(write, { write = it }, label = { Text(stringResource(R.string.replacement_write)) }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        if (original != null) {
            HfpsGroup {
                HfpsListRow(stringResource(R.string.action_delete), icon = PhosphorRegular.Trash, tone = RowTone.Danger, onClick = onDelete)
            }
        }
        HfpsSheetActions {
            SecondaryButton(stringResource(R.string.action_cancel), onDismiss)
            PrimaryButton(stringResource(R.string.action_save), { onSave(heard, write) }, enabled = heard.isNotBlank() && write.isNotBlank())
        }
    }
}

/** Add words (one per line) or edit one. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun WordSheet(original: String?, onDismiss: () -> Unit, onSave: (String) -> Unit, onDelete: () -> Unit) {
    var text by remember { mutableStateOf(original.orEmpty()) }
    HfpsBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(if (original == null) R.string.dictionary_add_word else R.string.word_edit_title),
        subtitle = stringResource(if (original == null) R.string.word_add_subtitle else R.string.word_edit_subtitle),
    ) {
        OutlinedTextField(
            text,
            { text = it },
            label = { Text(stringResource(R.string.word_field)) },
            singleLine = original != null,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = if (original == null) 120.dp else 0.dp),
        )
        if (original != null) {
            HfpsGroup {
                HfpsListRow(stringResource(R.string.action_delete), icon = PhosphorRegular.Trash, tone = RowTone.Danger, onClick = onDelete)
            }
        }
        HfpsSheetActions {
            SecondaryButton(stringResource(R.string.action_cancel), onDismiss)
            PrimaryButton(stringResource(R.string.action_save), { onSave(text) }, enabled = text.isNotBlank())
        }
    }
}
