package dev.hfps.lyrebird

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(android.graphics.Color.WHITE, android.graphics.Color.WHITE)
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            MaterialTheme {
                HomeScreen(
                    onRequestMicPermission = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                    onRequestOverlayPermission = {
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    },
                    onRequestAccessibility = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                    onStartOverlay = {
                        ContextCompat.startForegroundService(this, Intent(this, OverlayService::class.java))
                    },
                    onStopOverlay = { stopService(Intent(this, OverlayService::class.java)) },
                )
            }
        }
    }
}

private fun hasMicPermission(context: Context) =
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

private fun hasOverlayPermission(context: Context) = Settings.canDrawOverlays(context)

private fun isAccessibilityServiceEnabled(context: Context): Boolean {
    val expected = ComponentName(context, LyrebirdAccessibilityService::class.java).flattenToString()
    val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        ?: return false
    return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
}

/** Re-checks a permission/state whenever the activity resumes — the only
 * reliable moment to catch a change made in System Settings, since Compose
 * has no push signal for that. */
@Composable
private fun rememberOnResumeState(compute: () -> Boolean): Boolean {
    var value by remember { mutableStateOf(compute()) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) value = compute()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return value
}

@Composable
private fun HomeScreen(
    onRequestMicPermission: () -> Unit,
    onRequestOverlayPermission: () -> Unit,
    onRequestAccessibility: () -> Unit,
    onStartOverlay: () -> Unit,
    onStopOverlay: () -> Unit,
) {
    val context = LocalContext.current

    val micGranted = rememberOnResumeState { hasMicPermission(context) }
    val overlayGranted = rememberOnResumeState { hasOverlayPermission(context) }
    val accessibilityEnabled = rememberOnResumeState { isAccessibilityServiceEnabled(context) }
    var selectedModelId by remember { mutableStateOf(SelectedModel.get(context).id) }
    val modelStates = remember {
        mutableStateMapOf<String, ModelUiState>().apply {
            ModelCatalog.ALL.forEach { put(it.id, ModelUiState(downloaded = ModelDownloader.isDownloaded(context, it))) }
        }
    }
    val serviceStates by ModelDownloadService.progress.collectAsState()
    LaunchedEffect(serviceStates) {
        serviceStates.forEach { (id, state) -> modelStates[id] = state }
    }
    var history by remember { mutableStateOf(HistoryStore.getAll(context)) }
    var engineMode by remember { mutableStateOf(EngineSettings.mode(context)) }
    var savedApiKey by remember { mutableStateOf(EngineSettings.apiKey(context)) }
    var savedModel by remember { mutableStateOf(EngineSettings.model(context)) }
    var idleOpacity by remember { mutableStateOf(BubbleSettings.idleOpacity(context)) }
    var unloadedOpacity by remember { mutableStateOf(BubbleSettings.unloadedOpacity(context)) }

    val selectedModelDownloaded = modelStates[selectedModelId]?.downloaded == true
    val localReady = engineMode == EngineMode.LOCAL && selectedModelDownloaded
    val cloudReady = engineMode == EngineMode.CLOUD && savedApiKey.isNotBlank()
    val allReady = micGranted && overlayGranted && accessibilityEnabled && (localReady || cloudReady)

    Column(
        modifier = Modifier.fillMaxSize().systemBarsPadding().padding(24.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("lyrebird", style = MaterialTheme.typography.headlineMedium)
        Text("Hold the floating mic anywhere to dictate; release to insert the text where your cursor is.")

        PermissionRow("Microphone", micGranted, onRequestMicPermission)
        PermissionRow("Draw over other apps", overlayGranted, onRequestOverlayPermission)
        PermissionRow("Accessibility (to insert text)", accessibilityEnabled, onRequestAccessibility)

        HorizontalDivider()

        Text("Engine", style = MaterialTheme.typography.titleMedium)
        EngineModeRow(
            label = "Local (on-device, no internet)",
            selected = engineMode == EngineMode.LOCAL,
            onSelect = { engineMode = EngineMode.LOCAL; EngineSettings.setMode(context, EngineMode.LOCAL) },
        )
        EngineModeRow(
            label = "Cloud (Gemini API — needs internet + your own API key)",
            selected = engineMode == EngineMode.CLOUD,
            onSelect = { engineMode = EngineMode.CLOUD; EngineSettings.setMode(context, EngineMode.CLOUD) },
        )
        if (engineMode == EngineMode.CLOUD) {
            ApiKeyField(savedApiKey = savedApiKey, onSave = { key ->
                EngineSettings.setApiKey(context, key)
                savedApiKey = key
            })
            ModelField(savedModel = savedModel, onSave = { model ->
                EngineSettings.setModel(context, model)
                savedModel = model
            })
        }

        HorizontalDivider()

        if (engineMode == EngineMode.LOCAL) {
            Text("Models", style = MaterialTheme.typography.titleMedium)
            ModelCatalog.ALL.forEach { model ->
                val state = modelStates[model.id] ?: ModelUiState(downloaded = false)
                ModelRow(
                    model = model,
                    state = state,
                    selected = model.id == selectedModelId,
                    onSelect = {
                        SelectedModel.set(context, model)
                        selectedModelId = model.id
                    },
                    onDownload = { ModelDownloadService.start(context, model) },
                )
            }

            HorizontalDivider()
        }

        Text("Bubble", style = MaterialTheme.typography.titleMedium)
        OpacitySlider(
            label = "Opacity when idle",
            value = idleOpacity,
            onChange = { idleOpacity = it; BubbleSettings.setIdleOpacity(context, it) },
        )
        OpacitySlider(
            label = "Opacity when model unloaded",
            value = unloadedOpacity,
            onChange = { unloadedOpacity = it; BubbleSettings.setUnloadedOpacity(context, it) },
        )
        Text(
            "Always fully opaque while recording or transcribing. Takes effect next time the bubble changes state.",
            style = MaterialTheme.typography.bodySmall,
        )

        HorizontalDivider()

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onStartOverlay, enabled = allReady) { Text("Start floating mic") }
            OutlinedButton(onClick = onStopOverlay) { Text("Stop") }
        }
        if (!allReady) {
            val hint = if (engineMode == EngineMode.CLOUD) {
                "Grant everything above and set a Gemini API key first."
            } else {
                "Grant everything above and download the model first."
            }
            Text(hint, style = MaterialTheme.typography.bodySmall)
        }

        HorizontalDivider()

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("History", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                HistoryStore.clear(context)
                history = emptyList()
            }) { Text("Clear") }
        }
        if (history.isEmpty()) {
            Text("Nothing dictated yet.", style = MaterialTheme.typography.bodySmall)
        }
        history.forEach { entry ->
            OutlinedButton(
                onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard.setPrimaryClip(ClipData.newPlainText("lyrebird", entry.text))
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(entry.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun PermissionRow(label: String, granted: Boolean, onRequest: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (granted) "✓" else "✗", color = if (granted) Color(0xFF2E7D32) else Color(0xFFC62828))
        Text(label, modifier = Modifier.weight(1f))
        if (!granted) {
            TextButton(onClick = onRequest) { Text("Grant") }
        }
    }
}

@Composable
private fun OpacitySlider(label: String, value: Float, onChange: (Float) -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text("$label: ${(value * 100).roundToInt()}%")
        Slider(value = value, onValueChange = onChange, valueRange = BubbleSettings.OPACITY_RANGE)
    }
}

@Composable
private fun EngineModeRow(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (selected) "●" else "○", color = if (selected) Color(0xFF2E7D32) else Color.Gray)
        Text(label, modifier = Modifier.weight(1f))
        if (!selected) TextButton(onClick = onSelect) { Text("Use") }
    }
}

/** Local edit buffer separate from [savedApiKey] so typing doesn't write to
 * SharedPreferences on every keystroke — only [onSave] does that. */
@Composable
private fun ApiKeyField(savedApiKey: String, onSave: (String) -> Unit) {
    var field by remember { mutableStateOf(savedApiKey) }
    val dirty = field.trim() != savedApiKey
    Column(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = field,
            onValueChange = { field = it },
            label = { Text("Gemini API key") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { onSave(field.trim()) }, enabled = dirty) { Text("Save key") }
            if (!dirty && savedApiKey.isNotBlank()) Text("✓ saved", color = Color(0xFF2E7D32))
        }
        Text(
            "Get a free key at aistudio.google.com/apikey — stored only on this device.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** Editable dropdown: pick a [GeminiModelCatalog] preset, or just type any
 * model id — the field is never read-only, so a model Google ships after
 * this app was built still works without an update. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelField(savedModel: String, onSave: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    var field by remember { mutableStateOf(savedModel) }
    val dirty = field.trim() != savedModel
    Column(modifier = Modifier.fillMaxWidth()) {
        ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
            OutlinedTextField(
                value = field,
                onValueChange = { field = it },
                label = { Text("Gemini model") },
                singleLine = true,
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                modifier = Modifier.fillMaxWidth().menuAnchor(),
            )
            ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                GeminiModelCatalog.PRESETS.forEach { preset ->
                    DropdownMenuItem(
                        text = { Text("${preset.displayName} — ${preset.id}") },
                        onClick = { field = preset.id; expanded = false },
                    )
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { onSave(field.trim()) }, enabled = dirty && field.isNotBlank()) { Text("Save model") }
            if (!dirty) Text("✓ saved", color = Color(0xFF2E7D32))
        }
    }
}

@Composable
private fun ModelRow(model: ModelInfo, state: ModelUiState, selected: Boolean, onSelect: () -> Unit, onDownload: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (selected) "●" else "○", color = if (selected) Color(0xFF2E7D32) else Color.Gray)
            Text("${model.displayName} (~${model.approxSizeMb}MB)", modifier = Modifier.weight(1f))
        }
        when {
            state.downloaded -> {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("✓ downloaded", color = Color(0xFF2E7D32))
                    if (!selected) TextButton(onClick = onSelect) { Text("Use this model") }
                }
            }
            state.extracting -> {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text("Extracting model… this can take a minute or two, please wait")
            }
            state.downloadProgress != null -> {
                LinearProgressIndicator(progress = { state.downloadProgress }, modifier = Modifier.fillMaxWidth())
                Text("${(state.downloadProgress * 100).toInt()}%")
            }
            else -> Button(onClick = onDownload) { Text("Download") }
        }
        state.error?.let { Text("Download failed: $it", color = Color(0xFFC62828)) }
    }
}
