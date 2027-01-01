package ch.cloudmusic.app

import android.content.Context
import android.net.Uri
import java.io.*
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object AppBackup {
    private const val PREFS = "tothify_backup"
    private val excluded = setOf("offline_audio", "cache", "code_cache", "no_backup")

    fun export(context: Context, uri: Uri) {
        context.contentResolver.openOutputStream(uri, "wt")!!.use { raw ->
            ZipOutputStream(BufferedOutputStream(raw)).use { zip ->
                val roots = listOf("files" to context.filesDir, "databases" to context.getDatabasePath("placeholder").parentFile!!,
                    "shared_prefs" to File(context.applicationInfo.dataDir, "shared_prefs"))
                roots.forEach { (prefix, root) ->
                    if (root.exists()) addTree(zip, root, prefix, prefix == "files")
                }
                zip.putNextEntry(ZipEntry("backup-info.txt"))
                zip.write("TOTHIFY_BACKUP_V1".toByteArray())
                zip.closeEntry()
            }
        }
    }

    private fun addTree(zip: ZipOutputStream, root: File, prefix: String, filterOffline: Boolean) {
        root.walkTopDown().filter { it.isFile }.forEach { file ->
            val relative = file.relativeTo(root).invariantSeparatorsPath
            if (filterOffline && relative.split("/").any { it in excluded }) return@forEach
            if (prefix == "shared_prefs" && (file.name == "cm_onedrive.xml" || file.name.contains("onedrive", true))) return@forEach
            zip.putNextEntry(ZipEntry("$prefix/$relative"))
            file.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
        }
    }

    fun restore(context: Context, uri: Uri) {
        val staging = File(context.cacheDir, "restore-stage").apply { deleteRecursively(); mkdirs() }
        context.contentResolver.openInputStream(uri)!!.use { input ->
            ZipInputStream(BufferedInputStream(input)).use { zip ->
                var entry = zip.nextEntry
                var found = false
                while (entry != null) {
                    val name = entry.name.replace('\\\\', '/')
                    require(!name.startsWith("/") && name.split("/").none { it == ".." }) { "Ungültiger Backup-Pfad" }
                    if (name == "backup-info.txt") found = true
                    if (!entry.isDirectory && (name.startsWith("files/") || name.startsWith("databases/") || name.startsWith("shared_prefs/")) && name != "files/offline_audio") {
                        val out = File(staging, name).canonicalFile
                        require(out.path.startsWith(staging.canonicalPath + File.separator)) { "Ungültiger Backup-Pfad" }
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { zip.copyTo(it) }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
                require(found) { "Keine gültige Tothify-Sicherungsdatei." }
            }
        }
        // Keep the current OneDrive authorization and downloaded offline cache out of the restore.
        listOf("files", "databases", "shared_prefs").forEach { part ->
            val source = File(staging, part)
            if (source.exists()) source.walkTopDown().filter { it.isFile }.forEach { file ->
                val relative = file.relativeTo(source).invariantSeparatorsPath
                if (part == "files" && relative.startsWith("offline_audio/")) return@forEach
                if (part == "shared_prefs" && file.name == "cm_onedrive.xml") return@forEach
                val targetRoot = when (part) {
                    "files" -> context.filesDir
                    "databases" -> context.getDatabasePath("placeholder").parentFile!!
                    else -> File(context.applicationInfo.dataDir, "shared_prefs")
                }
                val target = File(targetRoot, relative)
                target.parentFile?.mkdirs()
                file.copyTo(target, overwrite = true)
            }
        }
        staging.deleteRecursively()
        context.getSharedPreferences("cm_onedrive", Context.MODE_PRIVATE).edit().clear().apply()
    }
}