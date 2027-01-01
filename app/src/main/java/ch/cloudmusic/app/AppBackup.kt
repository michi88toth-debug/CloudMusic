package ch.cloudmusic.app

import android.content.Context
import android.net.Uri
import androidx.work.*
import java.io.*
import java.util.Calendar
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object AppBackup {
    private const val PREFS = "tothify_backup"
    private val excluded = setOf("offline_audio", "cache", "code_cache", "no_backup")

    fun export(context: Context, uri: Uri) {
        context.contentResolver.openOutputStream(uri, "wt")?.use { writeArchive(context, it) }
            ?: error("Zieldatei kann nicht geöffnet werden.")
    }

    fun exportLocal(context: Context) {
        val target = File(context.filesDir, "Tothify-Backup.zip")
        val temp = File(context.cacheDir, "Tothify-Backup.tmp")
        FileOutputStream(temp).use { writeArchive(context, it) }
        if (target.exists()) target.delete()
        check(temp.renameTo(target)) { "Lokales Backup konnte nicht gespeichert werden." }
    }

    private fun writeArchive(context: Context, output: OutputStream) {
        ZipOutputStream(BufferedOutputStream(output)).use { zip ->
            val db = context.getDatabasePath("placeholder").parentFile!!
            val roots = listOf("files" to context.filesDir, "databases" to db,
                "shared_prefs" to File(context.applicationInfo.dataDir, "shared_prefs"))
            roots.forEach { (prefix, root) ->
                if (root.exists()) root.walkTopDown().filter { it.isFile }.forEach { file ->
                    val relative = file.relativeTo(root).invariantSeparatorsPath
                    if (prefix == "files" && (relative.split("/").any { it in excluded } || relative == "Tothify-Backup.zip")) return@forEach
                    if (prefix == "shared_prefs" && file.name.contains("onedrive", true)) return@forEach
                    zip.putNextEntry(ZipEntry("$prefix/$relative"))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            zip.putNextEntry(ZipEntry("backup-info.txt"))
            zip.write("TOTHIFY_BACKUP_V2".toByteArray())
            zip.closeEntry()
        }
    }

    fun restore(context: Context, uri: Uri) {
        val staging = File(context.cacheDir, "restore-stage").apply { deleteRecursively(); mkdirs() }
        var valid = false
        context.contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(BufferedInputStream(input)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name.replace('\\\\', '/')
                    require(!name.startsWith("/") && name.split("/").none { it == ".." }) { "Ungültiger Backup-Pfad" }
                    if (name == "backup-info.txt") {
                        val marker = zip.readBytes().toString(Charsets.UTF_8)
                        valid = marker.startsWith("TOTHIFY_BACKUP_")
                    } else if (!entry.isDirectory && (name.startsWith("files/") || name.startsWith("databases/") || name.startsWith("shared_prefs/"))) {
                        val out = File(staging, name).canonicalFile
                        require(out.path.startsWith(staging.canonicalPath + File.separator)) { "Ungültiger Backup-Pfad" }
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { zip.copyTo(it) }
                    }
                    zip.closeEntry()
                }
            }
        } ?: error("Backup-Datei kann nicht geöffnet werden.")
        require(valid) { "Keine gültige Tothify-Sicherungsdatei." }
        listOf("files", "databases", "shared_prefs").forEach { part ->
            val source = File(staging, part)
            if (source.exists()) source.walkTopDown().filter { it.isFile }.forEach { file ->
                val relative = file.relativeTo(source).invariantSeparatorsPath
                if (part == "files" && relative.split("/").any { it in excluded }) return@forEach
                if (part == "shared_prefs" && file.name.contains("onedrive", true)) return@forEach
                val root = when (part) {
                    "files" -> context.filesDir
                    "databases" -> context.getDatabasePath("placeholder").parentFile!!
                    else -> File(context.applicationInfo.dataDir, "shared_prefs")
                }
                val target = File(root, relative)
                target.parentFile?.mkdirs()
                file.copyTo(target, overwrite = true)
            }
        }
        staging.deleteRecursively()
        context.getSharedPreferences("cm_onedrive", Context.MODE_PRIVATE).edit().clear().apply()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("needs_onedrive_reconnect", true).apply()
    }

    fun saveDriveUri(context: Context, uri: Uri?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("drive_backup_uri", uri?.toString()).apply()
    }

    fun driveUri(context: Context): Uri? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("drive_backup_uri", null)?.let(Uri::parse)

    fun schedule(context: Context) {
        val now = Calendar.getInstance()
        val next = now.clone() as Calendar
        next.set(Calendar.DAY_OF_WEEK, Calendar.SUNDAY)
        next.set(Calendar.HOUR_OF_DAY, 8)
        next.set(Calendar.MINUTE, 0)
        next.set(Calendar.SECOND, 0)
        next.set(Calendar.MILLISECOND, 0)
        if (!next.after(now)) next.add(Calendar.DAY_OF_YEAR, 7)
        val delay = (next.timeInMillis - now.timeInMillis).coerceAtLeast(0)
        val request = PeriodicWorkRequestBuilder<AppBackupWorker>(7, TimeUnit.DAYS)
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork("tothify_weekly_backup", ExistingPeriodicWorkPolicy.UPDATE, request)
    }
}

class AppBackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        AppBackup.exportLocal(applicationContext)
        AppBackup.driveUri(applicationContext)?.let { uri ->
            AppBackup.export(applicationContext, uri)
        }
        Result.success()
    } catch (_: Exception) { Result.retry() }
}
