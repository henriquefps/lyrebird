package dev.hfps.lyrebird

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ModelUiState(
    val downloaded: Boolean,
    val downloadProgress: Float? = null,
    val extracting: Boolean = false,
    val error: String? = null,
)

/**
 * Runs [ModelDownloader.download] as a foreground service instead of a
 * coroutine tied to MainActivity's composition — a several-hundred-MB
 * download can take minutes, and a plain Activity-scoped coroutine gets
 * killed the moment Android reclaims the backgrounded process. Same
 * "survive the app closing" motivation as [OverlayService], just for
 * downloads instead of the bubble.
 *
 * Progress is exposed via a [StateFlow] on the companion object — the same
 * lightweight static-handle pattern [LyrebirdAccessibilityService.instance]
 * uses — so MainActivity can observe it without binding to the service.
 * One download at a time; a second request while one is in flight is a
 * no-op (matches the app's "do one thing, simply" style elsewhere).
 */
class ModelDownloadService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastNotifiedPercent = -1

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val model = intent?.getStringExtra(EXTRA_MODEL_ID)?.let { ModelCatalog.byId(it) }
            ?: return START_NOT_STICKY

        val current = _progress.value[model.id]
        if (current?.downloadProgress != null || current?.extracting == true) {
            return START_NOT_STICKY // already downloading this model
        }
        if (_progress.value.values.any { it.downloadProgress != null || it.extracting }) {
            Toast.makeText(this, R.string.download_busy, Toast.LENGTH_SHORT).show()
            return START_NOT_STICKY // one at a time
        }

        lastNotifiedPercent = -1
        startForeground(NOTIFICATION_ID, buildNotification(model, 0f))
        updateState(model.id) { (it ?: ModelUiState(downloaded = false)).copy(error = null, downloadProgress = 0f, extracting = false) }

        serviceScope.launch {
            try {
                ModelDownloader.download(
                    applicationContext,
                    model,
                    onProgress = { p ->
                        updateState(model.id) { it!!.copy(downloadProgress = p) }
                        notifyProgress(model, p)
                    },
                    onExtracting = { updateState(model.id) { it!!.copy(extracting = true) } },
                )
                updateState(model.id) { it!!.copy(downloaded = true, downloadProgress = null, extracting = false) }
            } catch (e: Exception) {
                updateState(model.id) { it!!.copy(error = e.message, downloadProgress = null, extracting = false) }
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun updateState(id: String, transform: (ModelUiState?) -> ModelUiState) {
        _progress.value = _progress.value.toMutableMap().apply { put(id, transform(get(id))) }
    }

    /** Throttled to whole-percent changes — [ModelDownloader.download]'s
     * onProgress fires on every 64KB chunk, far more often than a
     * notification update is worth. */
    private fun notifyProgress(model: ModelInfo, progress: Float) {
        val percent = (progress * 100).toInt()
        if (percent == lastNotifiedPercent) return
        lastNotifiedPercent = percent
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(model, progress))
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.download_channel), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(model: ModelInfo, progress: Float): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.download_title, model.displayName))
            .setContentText("${(progress * 100).toInt()}%")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setProgress(100, (progress * 100).toInt(), false)
            .build()

    companion object {
        private const val CHANNEL_ID = "lyrebird-downloads"
        private const val NOTIFICATION_ID = 2 // OverlayService uses 1
        const val EXTRA_MODEL_ID = "model_id"

        private val _progress = MutableStateFlow<Map<String, ModelUiState>>(emptyMap())
        val progress: StateFlow<Map<String, ModelUiState>> = _progress.asStateFlow()

        fun start(context: Context, model: ModelInfo) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ModelDownloadService::class.java).putExtra(EXTRA_MODEL_ID, model.id),
            )
        }
    }
}
