package ch.cloudmusic.app

import kotlinx.coroutines.runBlocking

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import java.util.concurrent.Executors
import org.json.JSONArray

private data class CarTrack(
    val id: String, val name: String, val url: String,
    val taggedArtist: String = "", val taggedAlbum: String = "", val taggedTitle: String = ""
) {
    val path: String get() = name.substringBeforeLast(" · ", name)
    val title: String get() = taggedTitle.takeIf { it.isNotBlank() }
        ?: name.substringAfterLast(" · ", name).substringAfterLast("/")
    val artist: String get() {
        if (taggedArtist.isNotBlank()) return taggedArtist
        val parts = path.split("/")
        return if (parts.size >= 2) parts[parts.size - 2] else parts.firstOrNull().orEmpty().ifBlank { "Unbekannter Interpret" }
    }
    val album: String get() = taggedAlbum.takeIf { it.isNotBlank() } ?: path.substringAfterLast("/")
    // Audiobook hierarchy comes from the scanned folder path, not unreliable
    // OneDrive audio tags (which often swap book and volume).
    private val audiobookFolders: List<String> get() = path.split("/").filter { it.isNotBlank() }
        .let { parts -> if (parts.firstOrNull()?.equals("Hörbücher", ignoreCase = true) == true) parts.drop(1) else parts }
    val bookName: String get() = audiobookFolders.getOrNull(0).orEmpty().ifBlank { album }
    val volumeName: String get() = audiobookFolders.getOrNull(1).orEmpty().ifBlank { artist }
}

private data class CarResume(val bookKey: String, val trackId: String, val volumeKey: String, val positionMs: Long, val updatedAt: Long)

@OptIn(UnstableApi::class)
internal class TothifyCarLibrary(
    private val context: Context,
    private val audiobooks: Boolean,
    private val onAndroidAutoConnected: () -> Unit = {}
) :
    MediaLibraryService.MediaLibrarySession.Callback {

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val tracks: List<CarTrack> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { loadTracks() }

    private fun loadTracks(): List<CarTrack> {
        val fileName = if (audiobooks) "cloudmusic_audiobooks.json" else "cloudmusic_tracks.json"
        return try {
            val file = context.getFileStreamPath(fileName)
            if (!file.exists()) return emptyList()
            readTrackLibrary(context, fileName).map { CarTrack(it.id, it.name, it.streamUrl, it.artist, it.album, it.title) }
        } catch (_: Exception) { emptyList() }
    }

    private fun resumes(): List<CarResume> {
        if (!audiobooks) return emptyList()
        return try {
            val raw = context.getSharedPreferences("cm_audiobooks", Context.MODE_PRIVATE)
                .getString("recent_books", "[]") ?: "[]"
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val item = array.optJSONObject(i) ?: return@mapNotNull null
                val trackId = item.optString("trackId")
                if (trackId.isBlank()) return@mapNotNull null
                CarResume(item.optString("bookKey"), trackId, item.optString("volumeKey"),
                    item.optLong("positionMs").coerceAtLeast(0L), item.optLong("updatedAt"))
            }.distinctBy { it.bookKey }
                .sortedByDescending { it.updatedAt }
        } catch (_: Exception) { emptyList() }
    }

    private fun key(value: String): String = Uri.encode(value)
    private fun folder(id: String, title: String, artwork: java.io.File? = null): MediaItem =
        MediaItem.Builder().setMediaId(id).setMediaMetadata(
            MediaMetadata.Builder().setTitle(title)
                .setArtworkUri(artwork?.takeIf { it.isFile }?.let { Uri.fromFile(it) })
                .setIsBrowsable(true).setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()
        ).build()

    private fun playable(track: CarTrack, resumePosition: Long = 0L): MediaItem {
        val metadata = MediaMetadata.Builder().setTitle(track.title)
            .setArtist(if (audiobooks) track.volumeName else track.artist)
            .setAlbumTitle(if (audiobooks) track.bookName else track.album)
            .setArtworkUri(if (audiobooks) null else ArtworkManager(context).albumFile(track.artist, track.album)
                .takeIf { it.isFile }?.let { Uri.fromFile(it) })
            .setIsBrowsable(false).setIsPlayable(true).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()
        val builder = MediaItem.Builder().setMediaId(track.id).setUri(Uri.parse(track.url)).setMediaMetadata(metadata)
        if (resumePosition > 0L) {
            builder.setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder().setStartPositionMs(resumePosition).build()
            )
        }
        return builder.build()
    }

    private fun root(): MediaItem = folder(ROOT, "CloudMusic")

    private fun children(parentId: String): List<MediaItem> {
        val all = tracks
        if (audiobooks) {
            if (parentId == ROOT) return listOf(folder("books", "Hörbücher"), folder("resume", "Fortsetzen"))
            if (parentId == "resume") {
                val byId = all.associateBy { it.id }
                return resumes().mapNotNull { resume ->
                    val track = byId[resume.trackId] ?: return@mapNotNull null
                    val label = resume.bookKey.ifBlank { track.album }
                    val subtitle = resume.volumeKey.ifBlank { track.artist }
                    val item = playable(track, resume.positionMs)
                    item.buildUpon().setMediaId("resume:" + key(resume.trackId))
                        .setMediaMetadata(item.mediaMetadata.buildUpon()
                            .setTitle(label + " · " + subtitle + " – " + track.title)
                            .setIsBrowsable(false).setIsPlayable(true).build()).build()
                }
            }
            if (parentId == "books") {
                return all.map { it.bookName }.filter { it.isNotBlank() }.distinct().sortedBy { it.lowercase() }
                    .map { folder("book:" + key(it), it) }
            }
            if (parentId.startsWith("book:")) {
                val book = Uri.decode(parentId.removePrefix("book:"))
                return all.filter { it.bookName == book }.map { it.volumeName }.filter { it.isNotBlank() }
                    .distinct().sortedBy { it.lowercase() }
                    .map { folder("volume:" + key(book) + ":" + key(it), it) }
            }
            if (parentId.startsWith("volume:")) {
                val parts = parentId.removePrefix("volume:").split(":", limit = 2)
                if (parts.size != 2) return emptyList()
                val book = Uri.decode(parts[0]); val volume = Uri.decode(parts[1])
                return all.filter { it.bookName == book && it.volumeName == volume }
                    .sortedBy { it.name.lowercase() }.map(::playable)
            }
            if (parentId == "folders") return directoryChildren("", all)
            if (parentId.startsWith("dir:")) return directoryChildren(Uri.decode(parentId.removePrefix("dir:")), all)
            return emptyList()
        }

        if (parentId == ROOT) return listOf(
            folder("artists", "Künstler"),
            folder("folders", "Ordner"),
            folder("playlists", "Playlists"),
            folder("favorites", "Favoriten")
        )
        if (parentId == "favorites") return listOf(
            folder("favorite_artists", "Künstler"),
            folder("favorite_albums", "Alben")
        )
        if (parentId == "favorite_artists") {
            val favorites = context.getSharedPreferences("cm_settings", Context.MODE_PRIVATE)
                .getStringSet("favorite_artists", emptySet()).orEmpty()
            return all.map { it.artist }.filter { it.isNotBlank() && favorites.any { favorite -> favorite.equals(it, true) } }
                .distinct().sortedBy { it.lowercase() }
                .map { folder("artist:" + key(it), it, ArtworkManager(context).artistFile(it)) }
        }
        if (parentId == "favorite_albums") {
            val favorites = context.getSharedPreferences("cm_settings", Context.MODE_PRIVATE)
                .getStringSet("favorite_albums", emptySet()).orEmpty()
            return favorites.mapNotNull { entry ->
                val parts = entry.split("|||", limit = 2)
                if (parts.size != 2) null else parts[0] to parts[1]
            }.filter { (artist, album) -> all.any { it.artist.equals(artist, true) && it.album.equals(album, true) } }
                .sortedBy { it.second.lowercase() }
                .map { (artist, album) -> folder("favorite_album:" + key(artist) + ":" + key(album), album,
                    ArtworkManager(context).albumFile(artist, album)) }
        }
        if (parentId == "artists") return all.map { it.artist }.filter { it.isNotBlank() }.distinct().sortedBy { it.lowercase() }
            .map { folder("artist:" + key(it), it, ArtworkManager(context).artistFile(it)) }
        if (parentId == "folders") return directoryChildren("", all)
        if (parentId.startsWith("dir:")) return directoryChildren(Uri.decode(parentId.removePrefix("dir:")), all)
        if (parentId == "playlists") {
            val raw = context.getSharedPreferences("cm_playlists", Context.MODE_PRIVATE).getString("items", "[]") ?: "[]"
            return try {
                val array = JSONArray(raw)
                (0 until array.length()).mapNotNull { i ->
                    val name = array.optJSONObject(i)?.optString("name").orEmpty()
                    if (name.isBlank()) null else folder("playlist:" + key(name), name)
                }
            } catch (_: Exception) { emptyList() }
        }
        if (parentId.startsWith("artist:")) {
            val artist = Uri.decode(parentId.removePrefix("artist:"))
            return all.filter { it.artist == artist }.map { it.album }.filter { it.isNotBlank() }.distinct().sortedBy { it.lowercase() }
                .map { folder("album:" + key(artist) + ":" + key(it), it, ArtworkManager(context).albumFile(artist, it)) }
        }
        if (parentId.startsWith("album:") || parentId.startsWith("favorite_album:")) {
            val prefix = if (parentId.startsWith("favorite_album:")) "favorite_album:" else "album:"
            val parts = parentId.removePrefix(prefix).split(":", limit = 2)
            if (parts.size != 2) return emptyList()
            val artist = Uri.decode(parts[0]); val album = Uri.decode(parts[1])
            return all.filter { it.artist.equals(artist, true) && it.album.equals(album, true) }
                .sortedBy { it.name.lowercase() }.map(::playable)
        }
        if (parentId.startsWith("playlist:")) {
            val name = Uri.decode(parentId.removePrefix("playlist:"))
            val raw = context.getSharedPreferences("cm_playlists", Context.MODE_PRIVATE).getString("items", "[]") ?: "[]"
            val ids = try {
                val array = JSONArray(raw)
                (0 until array.length()).mapNotNull { i ->
                    val item = array.optJSONObject(i) ?: return@mapNotNull null
                    if (item.optString("name") != name) return@mapNotNull null
                    val list = item.optJSONArray("ids") ?: return@mapNotNull null
                    (0 until list.length()).map { list.optString(it) }
                }.flatten()
            } catch (_: Exception) { emptyList() }
            val byId = all.associateBy { it.id }
            return ids.mapNotNull { byId[it] }.map(::playable)
        }
        return emptyList()
    }

    private fun directoryChildren(parentPath: String, all: List<CarTrack>): List<MediaItem> {
        val prefix = if (parentPath.isBlank()) "" else parentPath + "/"
        val directories = all.mapNotNull { track ->
            if (parentPath.isNotBlank() && !track.path.startsWith(prefix)) null else {
                val relative = track.path.removePrefix(prefix)
                relative.substringBefore("/").takeIf { it.isNotBlank() && track.path != parentPath }
            }
        }.distinct().sortedBy { it.lowercase() }
        val items = directories.map { name ->
            val fullPath = if (parentPath.isBlank()) name else parentPath + "/" + name
            folder("dir:" + key(fullPath), name)
        }.toMutableList()
        all.filter { it.path == parentPath }.sortedBy { it.name.lowercase() }.mapTo(items, ::playable)
        return items
    }

    private fun findItem(mediaId: String): MediaItem? {
        if (mediaId == ROOT) return root()
        val all = tracks
        if (mediaId == "artists" || mediaId == "folders" || mediaId == "playlists" ||
            mediaId == "favorites" || mediaId == "favorite_artists" || mediaId == "favorite_albums" ||
            mediaId == "books" || mediaId == "resume") {
            val label = mapOf("artists" to "Künstler", "folders" to "Ordner", "playlists" to "Playlists",
                "favorites" to "Favoriten", "favorite_artists" to "Künstler", "favorite_albums" to "Alben",
                "books" to "Hörbücher", "resume" to "Fortsetzen")[mediaId] ?: mediaId
            return folder(mediaId, label)
        }
        if (mediaId.startsWith("resume:")) {
            val id = Uri.decode(mediaId.removePrefix("resume:"))
            val resume = resumes().firstOrNull { it.trackId == id } ?: return null
            val track = all.firstOrNull { it.id == id } ?: return null
            return playable(track, resume.positionMs)
        }
        if (mediaId.startsWith("dir:")) return folder(mediaId, Uri.decode(mediaId.removePrefix("dir:")).substringAfterLast("/"))
        if (mediaId.startsWith("artist:")) {
            val name = Uri.decode(mediaId.removePrefix("artist:"))
            return if (all.any { it.artist == name }) folder(mediaId, name, ArtworkManager(context).artistFile(name)) else null
        }
        if (mediaId.startsWith("album:") || mediaId.startsWith("favorite_album:")) {
            val prefix = if (mediaId.startsWith("favorite_album:")) "favorite_album:" else "album:"
            val parts = mediaId.removePrefix(prefix).split(":", limit = 2)
            if (parts.size != 2) return null
            val artist = Uri.decode(parts[0]); val album = Uri.decode(parts[1])
            return if (all.any { it.artist.equals(artist, true) && it.album.equals(album, true) })
                folder(mediaId, album, ArtworkManager(context).albumFile(artist, album)) else null
        }
        if (mediaId.startsWith("book:")) {
            val name = Uri.decode(mediaId.removePrefix("book:"))
            return if (all.any { it.bookName == name }) folder(mediaId, name) else null
        }
        if (mediaId.startsWith("volume:")) {
            val parts = mediaId.removePrefix("volume:").split(":", limit = 2)
            if (parts.size != 2) return null
            val book = Uri.decode(parts[0]); val volume = Uri.decode(parts[1])
            return if (all.any { it.bookName == book && it.volumeName == volume }) folder(mediaId, volume) else null
        }
        if (mediaId.startsWith("playlist:")) return folder(mediaId, Uri.decode(mediaId.removePrefix("playlist:")))
        return all.firstOrNull { it.id == mediaId }?.let(::playable)
    }

    /**
     * Android Auto audiobook playback is limited to the selected volume.
     * Selecting a book only opens its volume list; the next volume is never
     * appended automatically. A resume entry starts at its saved position
     * and continues only to the end of that same volume.
     */
    private fun expandedAudiobookQueue(mediaId: String): List<MediaItem>? {
        if (!audiobooks) return null

        val all = tracks
        var selectedTrack: CarTrack? = null
        var selectedBook: String? = null
        var selectedVolume: String? = null
        var resumePosition = 0L

        when {
            mediaId.startsWith("resume:") -> {
                val id = Uri.decode(mediaId.removePrefix("resume:"))
                val resume = resumes().firstOrNull { it.trackId == id } ?: return null
                selectedTrack = all.firstOrNull { it.id == id } ?: return null
                selectedBook = selectedTrack.bookName
                selectedVolume = selectedTrack.volumeName
                resumePosition = resume.positionMs
            }
            mediaId.startsWith("book:") -> return null
            mediaId.startsWith("volume:") -> {
                val parts = mediaId.removePrefix("volume:").split(":", limit = 2)
                if (parts.size != 2) return null
                selectedBook = Uri.decode(parts[0])
                selectedVolume = Uri.decode(parts[1])
            }
            else -> {
                selectedTrack = all.firstOrNull { it.id == mediaId } ?: return null
                selectedBook = selectedTrack.bookName
                selectedVolume = selectedTrack.volumeName
            }
        }

        val book = selectedBook ?: return null
        val volume = selectedVolume ?: return null
        val volumeTracks = all.filter { it.bookName == book && it.volumeName == volume }
            .sortedBy { it.name.lowercase() }
        if (volumeTracks.isEmpty()) return null

        val start = if (selectedTrack != null) {
            volumeTracks.indexOfFirst { it.id == selectedTrack.id }
        } else 0
        if (start < 0) return null

        return volumeTracks.drop(start).mapIndexed { index, track ->
            playable(track, if (index == 0) resumePosition else 0L)
        }
    }

    /**
     * Android Auto sends a single browsed artist, album or track as a playlist
     * selection. Expand that selection to a bounded artist queue so playback
     * advances across that artist's albums, but never into another artist.
     * This is intentionally Android-Auto-only; the phone player's queue is
     * left untouched.
     */
    private fun expandedMusicQueue(mediaId: String): Pair<List<MediaItem>, Int>? {
        if (audiobooks) return null

        val all = tracks
        // The setting is shared with the phone player. When disabled, Android
        // Auto must stop at the end of the selected album. When enabled, it may
        // continue through this artist's remaining albums only.
        val continueArtist = context.getSharedPreferences("cm_settings", Context.MODE_PRIVATE)
            .getBoolean("continue_artist", false)
        val artist: String
        val requestedAlbum: String?
        val requestedTrackId: String?

        when {
            mediaId.startsWith("artist:") -> {
                artist = Uri.decode(mediaId.removePrefix("artist:"))
                requestedAlbum = null
                requestedTrackId = null
            }
            mediaId.startsWith("album:") -> {
                val parts = mediaId.removePrefix("album:").split(":", limit = 2)
                if (parts.size != 2) return null
                artist = Uri.decode(parts[0])
                requestedAlbum = Uri.decode(parts[1])
                requestedTrackId = null
            }
            else -> {
                val selected = all.firstOrNull { it.id == mediaId } ?: return null
                artist = selected.artist
                requestedAlbum = selected.album
                requestedTrackId = selected.id
            }
        }

        val albums = all.filter { it.artist == artist }
            .groupBy { it.album }
            .toSortedMap(String.CASE_INSENSITIVE_ORDER)
            .mapValues { (_, albumTracks) -> albumTracks.sortedBy { it.name.lowercase() } }
        if (albums.isEmpty()) return null

        val firstAlbum = requestedAlbum ?: albums.keys.first()
        val orderedAlbums = albums.entries.toList()
        val albumIndex = orderedAlbums.indexOfFirst { it.key == firstAlbum }
        if (albumIndex < 0) return null

        val selectedAlbumTracks = orderedAlbums[albumIndex].value
        val trackStart = if (requestedTrackId != null) {
            selectedAlbumTracks.indexOfFirst { it.id == requestedTrackId }
        } else 0
        if (trackStart < 0) return null

        val currentAlbumIds = selectedAlbumTracks.map { it.id }.toSet()
        val queueTracks = selectedAlbumTracks.drop(trackStart).toMutableList()
        if (continueArtist) {
            queueTracks.addAll(
                all.filter { it.artist.equals(artist, true) && it.id !in currentAlbumIds }.shuffled()
            )
        }
        if (queueTracks.isEmpty()) return null
        return queueTracks.map(::playable) to 0
    }

    @OptIn(UnstableApi::class)
    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        if (controller.packageName == "com.google.android.projection.gearhead" &&
            mediaItems.size == 1) {
            val selectedId = mediaItems[0].mediaId
            val audiobookQueue = if (audiobooks) expandedAudiobookQueue(selectedId) else null
            val musicQueue = if (!audiobooks) expandedMusicQueue(selectedId)?.first else null
            val expanded = audiobookQueue ?: musicQueue
            if (expanded != null) {
                // This is a finite album/artist queue: never loop it after the
                // final randomly selected track in Android Auto.
                mediaSession.player.repeatMode = Player.REPEAT_MODE_OFF
                return Futures.transform(
                    onAddMediaItems(mediaSession, controller, expanded),
                    { resolved ->
                        MediaSession.MediaItemsWithStartPosition(
                            ImmutableList.copyOf(resolved), 0, startPositionMs
                        )
                    },
                    MoreExecutors.directExecutor()
                )
            }
        }

        return Futures.transform(
            onAddMediaItems(mediaSession, controller, mediaItems),
            { resolved ->
                val safeIndex = if (startIndex == C.INDEX_UNSET) C.INDEX_UNSET
                    else startIndex.coerceIn(0, (resolved.size - 1).coerceAtLeast(0))
                MediaSession.MediaItemsWithStartPosition(
                    ImmutableList.copyOf(resolved), safeIndex, startPositionMs
                )
            },
            MoreExecutors.directExecutor()
        )
    }

    override fun onAddMediaItems(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>
    ): ListenableFuture<List<MediaItem>> {
        val future = SettableFuture.create<List<MediaItem>>()
        ioExecutor.execute {
            try {
                future.set(mediaItems.map { requested ->
                    // Android Auto may keep a MediaItem (and its OneDrive
                    // @microsoft.graph.downloadUrl) cached long after that URL
                    // has expired. Resolve by stable Drive item ID every time
                    // playback is requested and obtain a fresh signed URL.
                    val resolved = findItem(requested.mediaId) ?: requested
                    val stableId = when {
                        requested.mediaId.startsWith("resume:") -> Uri.decode(requested.mediaId.removePrefix("resume:"))
                        resolved.mediaId.isNotBlank() -> resolved.mediaId
                        else -> requested.mediaId
                    }
                    if (resolved.localConfiguration == null || stableId.isBlank()) resolved
                    else {
                        // Do not hand Android Auto a possibly expired cached
                        // download URL after a failed first Graph request.
                        // Resolve it before playback, with bounded retries and
                        // backoff, for both music and audiobook services.
                        var freshUrl: String? = null
                        var lastError: Exception? = null
                        for (attempt in 0 until 4) {
                            if (attempt > 0) Thread.sleep(600L * attempt)
                            try {
                                // This callback already runs on ioExecutor.
                                freshUrl = runBlocking { OneDriveClient(context).refreshStreamUrl(stableId) }
                                if (!freshUrl.isNullOrBlank()) break
                            } catch (e: Exception) {
                                lastError = e
                            }
                        }
                        if (!freshUrl.isNullOrBlank()) {
                            resolved.buildUpon().setUri(Uri.parse(freshUrl)).build()
                        } else {
                            android.util.Log.w(
                                "TothifyCarLibrary",
                                "Android-Auto-URL konnte vor Wiedergabestart nicht erneuert werden (ID=$stableId)",
                                lastError
                            )
                            // Keep the item and stable ID intact; the player's
                            // error listener can make a further refresh attempt.
                            resolved
                        }
                    }
                })
            } catch (_: Exception) { future.set(mediaItems) }
        }
        return future
    }

    override fun onGetLibraryRoot(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<MediaItem>> {
        // Android Auto asks for the library root when it connects. Resume only
        // the player selected most recently in Tothify, never both services.
        if (browser.packageName == "com.google.android.projection.gearhead") {
            val lastAudiobookMode = context.getSharedPreferences("cm_settings", Context.MODE_PRIVATE)
                .getBoolean("last_audiobook_mode", false)
            if (lastAudiobookMode == audiobooks) onAndroidAutoConnected()
        }
        return Futures.immediateFuture(LibraryResult.ofItem(root(), params))
    }

    override fun onGetChildren(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
        ioExecutor.execute {
            try {
                val list = children(parentId)
                val size = pageSize.coerceAtLeast(1)
                val start = (page.coerceAtLeast(0) * size).coerceAtMost(list.size)
                val end = (start + size).coerceAtMost(list.size)
                future.set(LibraryResult.ofItemList(ImmutableList.copyOf(list.subList(start, end)), params))
            } catch (_: Exception) {
                future.set(LibraryResult.ofItemList(ImmutableList.of(), params))
            }
        }
        return future
    }

    override fun onGetItem(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String
    ): ListenableFuture<LibraryResult<MediaItem>> {
        val future = SettableFuture.create<LibraryResult<MediaItem>>()
        ioExecutor.execute {
            try {
                val item = findItem(mediaId)
                future.set(if (item != null) LibraryResult.ofItem(item, null)
                    else LibraryResult.ofError(androidx.media3.session.SessionError.ERROR_BAD_VALUE))
            } catch (_: Exception) {
                future.set(LibraryResult.ofError(androidx.media3.session.SessionError.ERROR_UNKNOWN))
            }
        }
        return future
    }

    companion object { private const val ROOT = "tothify_root" }
}
