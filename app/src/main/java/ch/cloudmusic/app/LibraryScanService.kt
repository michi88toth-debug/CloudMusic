package ch.cloudmusic.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Imports the selected OneDrive music or audiobook folder and persists the
 * track list. Audio facet fields from Microsoft Graph are stored alongside
 * the stream URL so artwork matching can prefer embedded artist/album tags.
 */
class LibraryScanService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_SCAN) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val folderId = intent.getStringExtra(EXTRA_FOLDER_ID).orEmpty()
        val folderName = intent.getStringExtra(EXTRA_FOLDER_NAME).orEmpty().ifBlank { "OneDrive" }
        val isAudiobook = intent.getBooleanExtra(EXTRA_IS_AUDIOBOOK, false)
        val prefsName = if (isAudiobook) "cm_audiobook_scan" else "cm_scan"
        val prefs = getSharedPreferences(prefsName, MODE_PRIVATE)

        prefs.edit().putBoolean("running", true).putBoolean("finished", false)
            .putInt("count", 0).putString("status", "OneDrive-Bibliothek wird eingelesen …").apply()

        startScanForeground(if (isAudiobook) "Hörbücher werden eingelesen …" else "Musik wird eingelesen …")

        serviceScope.launch {
            try {
                require(folderId.isNotBlank()) { "OneDrive-Ordner-ID fehlt." }
                val tracks = OneDriveClient(applicationContext).loadTracks(folderId, folderName) { count ->
                    prefs.edit().putInt("count", count)
                        .putString("status", "$count Audiodateien gefunden …").apply()
                    updateNotification("$count Audiodateien gefunden …")
                }
                persistTracks(if (isAudiobook) "cloudmusic_audiobooks.json" else "cloudmusic_tracks.json", tracks)
                prefs.edit().putInt("count", tracks.size).putBoolean("running", false)
                    .putBoolean("finished", true)
                    .putString("status", "Import abgeschlossen: ${tracks.size} Titel.").apply()
                updateNotification("Import abgeschlossen: ${tracks.size} Titel.")
            } catch (error: Exception) {
                prefs.edit().putBoolean("running", false).putBoolean("finished", false)
                    .putString("status", error.message ?: error.javaClass.simpleName).apply()
                updateNotification("Import fehlgeschlagen.")
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun persistTracks(fileName: String, tracks: List<CloudTrack>) = withContext(Dispatchers.IO) {
        val array = JSONArray()
        tracks.forEach { track ->
            array.put(JSONObject().put("id", track.id).put("name", track.name)
                .put("url", track.streamUrl).put("artist", track.artist)
                .put("album", track.album).put("title", track.title))
        }
        val target = getFileStreamPath(fileName)
        val temp = File(target.parentFile, target.name + ".tmp")
        temp.writeText(array.toString(), Charsets.UTF_8)
        if (!temp.renameTo(target)) {
            if (target.exists() && !target.delete()) throw IllegalStateException("Alte Bibliotheksdatei konnte nicht ersetzt werden.")
            if (!temp.renameTo(target)) throw IllegalStateException("Bibliothek konnte nicht gespeichert werden.")
        }
    }

    private fun startScanForeground(message: String) {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Bibliotheksimport", NotificationManager.IMPORTANCE_LOW))
        }
        val notification = buildNotification(message)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun buildNotification(message: String): Notification =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("CloudMusic")
                .setContentText(message)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("CloudMusic")
                .setContentText(message)
                .setOngoing(true)
                .build()
        }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_SCAN = "ch.cloudmusic.app.action.SCAN_LIBRARY"
        const val EXTRA_FOLDER_ID = "folder_id"
        const val EXTRA_FOLDER_NAME = "folder_name"
        const val EXTRA_IS_AUDIOBOOK = "is_audiobook"
        private const val CHANNEL_ID = "cloudmusic_library_scan"
        private const val NOTIFICATION_ID = 7402
    }
}
