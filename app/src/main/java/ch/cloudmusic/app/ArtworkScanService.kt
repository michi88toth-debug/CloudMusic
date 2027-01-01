package ch.cloudmusic.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Keeps artwork lookup independent of the Compose Activity lifecycle.
 * Scan input is stored as newline-delimited JSON so large libraries are never
 * serialized into one enormous String or read back as one enormous String.
 */
class ArtworkScanService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private val notificationId = 4817
    private val channelId = "tothify_artwork_scan"

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Tothify:ArtworkScan").apply {
            setReferenceCounted(false)
            acquire(6L * 60L * 60L * 1000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(notificationId, notification("Bildersuche wird vorbereitet …", 0, 0, true))
        val path = intent?.getStringExtra(EXTRA_FILE)
        val kind = intent?.getStringExtra(EXTRA_KIND)
        if (path.isNullOrBlank() || kind.isNullOrBlank()) {
            finish("Bildersuche konnte nicht gestartet werden: Scan-Daten fehlen.")
            return START_NOT_STICKY
        }
        serviceScope.launch {
            try {
                val input = File(path)
                if (!input.isFile) error("Scan-Daten nicht gefunden")
                var latestDone = 0
                var latestTotal = 0
                val progress: (Int, Int) -> Unit = { done, total ->
                    latestDone = done
                    latestTotal = total
                    updateNotification("Bildersuche: $done von $total", done, total, false)
                }
                val summary = if (kind == KIND_MUSIC) {
                    val tracks = ArrayList<CloudTrack>()
                    input.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            if (line.isNotBlank()) {
                                val item = JSONObject(line)
                                tracks.add(CloudTrack(
                                    id = item.optString("id"),
                                    name = item.optString("name"),
                                    streamUrl = item.optString("streamUrl"),
                                    artist = item.optString("artist"),
                                    album = item.optString("album"),
                                    title = item.optString("title")
                                ))
                            }
                        }
                    }
                    val result = ArtworkManager(this@ArtworkScanService).fillMissing(tracks, forceRefresh = true, onProgress = progress)
                    "Bildersuche abgeschlossen: ${result.artistsAdded} Künstlerbilder und ${result.albumsAdded} Album-Cover neu gespeichert; vorhandene Bilder wurden erneut geprüft."
                } else {
                    val books = ArrayList<AudiobookArtworkManager.Book>()
                    input.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            if (line.isNotBlank()) {
                                val item = JSONObject(line)
                                val volumes = item.optJSONArray("volumes") ?: JSONArray()
                                val volumeTitles = ArrayList<String>(volumes.length())
                                for (j in 0 until volumes.length()) volumeTitles.add(volumes.optString(j))
                                val trackTitlesJson = item.optJSONArray("trackTitles") ?: JSONArray()
                                val trackTitles = ArrayList<String>(trackTitlesJson.length())
                                for (j in 0 until trackTitlesJson.length()) trackTitles.add(trackTitlesJson.optString(j))
                                val sampleJson = item.optJSONArray("audioSamples") ?: JSONArray()
                                val audioSamples = ArrayList<AudiobookArtworkManager.AudioSample>(sampleJson.length())
                                for (j in 0 until sampleJson.length()) {
                                    val sample = sampleJson.optJSONObject(j) ?: continue
                                    audioSamples.add(AudiobookArtworkManager.AudioSample(
                                        sample.optString("id"), sample.optString("url"), sample.optString("title")
                                    ))
                                }
                                books.add(AudiobookArtworkManager.Book(item.optString("title"), item.optString("author"), volumeTitles, trackTitles, audioSamples))
                            }
                        }
                    }
                    val result = AudiobookArtworkManager(this@ArtworkScanService).fillMissing(books, forceRefresh = true, onProgress = progress)
                    "Hörbuchsuche abgeschlossen: ${result.added} Cover gespeichert, ${result.skipped} ohne neuen Treffer oder bereits vorhanden."
                }
                input.delete()
                finish(summary)
            } catch (e: OutOfMemoryError) {
                // Do not let a memory exhaustion silently kill the foreground service.
                // The compact-catalogue changes should prevent this; this is a final guard.
                finish("Bildersuche wegen zu hohem Speicherverbrauch gestoppt. Bitte App neu öffnen und den Scan erneut starten.")
            } catch (e: Exception) {
                finish("Bildersuche unterbrochen: ${e.message ?: "Unbekannter Fehler"}. Erneut starten setzt bei noch fehlenden Bildern fort.")
            }
        }
        return START_REDELIVER_INTENT
    }

    private fun finish(message: String) {
        updateNotification(message, 1, 1, false)
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean("running", false).putString("message", message).apply()
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    private fun updateNotification(message: String, done: Int, total: Int, indeterminate: Boolean) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean("running", true).putInt("done", done).putInt("total", total)
            .putString("message", message).apply()
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(notificationId, notification(message, done, total, indeterminate))
    }

    private fun notification(message: String, done: Int, total: Int, indeterminate: Boolean): Notification {
        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Tothify – Bildersuche")
            .setContentText(message)
            .setOnlyAlertOnce(true)
            .setOngoing(indeterminate || (total > 0 && done < total))
            .setProgress(total.coerceAtLeast(0), done.coerceAtLeast(0), indeterminate)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(channelId, "Tothify Bildersuche", NotificationManager.IMPORTANCE_LOW))
        }
    }

    override fun onDestroy() {
        // If Android or another component destroys the service before finish(),
        // leave a durable explanation instead of a stale "running" state.
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (prefs.getBoolean("running", false)) {
            val done = prefs.getInt("done", 0)
            val total = prefs.getInt("total", 0)
            prefs.edit().putBoolean("running", false)
                .putString("message", "Bildersuche unerwartet beendet ($done von $total). Bitte erneut starten; bereits gespeicherte neue Bilder bleiben erhalten.")
                .apply()
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val EXTRA_FILE = "scan_file"
        private const val EXTRA_KIND = "scan_kind"
        private const val KIND_MUSIC = "music"
        private const val KIND_BOOKS = "books"
        private const val PREFS = "tothify_artwork_scan"

        fun startMusic(context: Context, tracks: List<CloudTrack>) {
            writeAndStart(context, KIND_MUSIC) { writer ->
                tracks.forEach { track ->
                    writer.append(JSONObject().put("id", track.id).put("name", track.name)
                        .put("artist", track.artist).put("album", track.album)
                        .put("title", track.title).put("streamUrl", track.streamUrl).toString())
                    writer.newLine()
                }
            }
        }

        fun startAudiobooks(context: Context, books: List<AudiobookArtworkManager.Book>) {
            writeAndStart(context, KIND_BOOKS) { writer ->
                books.forEach { book ->
                    val volumes = JSONArray()
                    book.volumeTitles.forEach { volumes.put(it) }
                    val trackTitles = JSONArray()
                    book.trackTitles.forEach { trackTitles.put(it) }
                    val audioSamples = JSONArray()
                    book.audioSamples.take(3).forEach { sample ->
                        audioSamples.put(JSONObject().put("id", sample.id).put("url", sample.url).put("title", sample.title))
                    }
                    writer.append(JSONObject().put("title", book.title).put("author", book.author)
                        .put("volumes", volumes).put("trackTitles", trackTitles).put("audioSamples", audioSamples).toString())
                    writer.newLine()
                }
            }
        }

        private fun writeAndStart(context: Context, kind: String, writeRecords: (java.io.BufferedWriter) -> Unit) {
            val appContext = context.applicationContext
            Thread {
                try {
                    val file = File(appContext.filesDir, "artwork_scan_pending.jsonl")
                    file.bufferedWriter().use(writeRecords)
                    val intent = Intent(appContext, ArtworkScanService::class.java)
                        .putExtra(EXTRA_FILE, file.absolutePath)
                        .putExtra(EXTRA_KIND, kind)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) appContext.startForegroundService(intent)
                    else appContext.startService(intent)
                } catch (e: Exception) {
                    appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putBoolean("running", false)
                        .putString("message", "Bildersuche konnte nicht vorbereitet werden: ${e.message ?: "Unbekannter Fehler"}")
                        .apply()
                }
            }.start()
        }
    }
}
