package ch.cloudmusic.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

object ArtworkDiagnostics {
    private val events = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val matchCount = java.util.concurrent.atomic.AtomicLong(0)
    private val imageCount = java.util.concurrent.atomic.AtomicLong(0)
    private val slowMatchCount = java.util.concurrent.atomic.AtomicLong(0)
    private val slowImageCount = java.util.concurrent.atomic.AtomicLong(0)

    fun recordMatch(kind: String, elapsedMs: Long, detail: String) {
        matchCount.incrementAndGet()
        if (elapsedMs >= 5L) slowMatchCount.incrementAndGet()
        events.add("MATCH $kind: ${elapsedMs}ms · $detail")
        trim()
    }

    fun recordImage(elapsedMs: Long, cacheHit: Boolean, exists: Boolean, file: String) {
        imageCount.incrementAndGet()
        if (elapsedMs >= 5L) slowImageCount.incrementAndGet()
        events.add("BILD ${elapsedMs}ms · Cache: ${if (cacheHit) "Treffer" else "kein Treffer"} · Datei: ${if (exists) "vorhanden" else "fehlt"} · $file")
        trim()
    }

    @Synchronized private fun trim() {
        while (events.size > 80) events.removeAt(0)
    }

    fun snapshot(): String = buildString {
        appendLine("CloudMusic – Bilddiagnose")
        appendLine("Zusätzliche Metadatenquelle: dreimetadaten.de (CC BY 4.0)")
        appendLine("Suchvorgänge: ${matchCount.get()} (davon ≥5 ms: ${slowMatchCount.get()})")
        appendLine("Bild-Ladevorgänge: ${imageCount.get()} (davon ≥5 ms: ${slowImageCount.get()})")
        appendLine()
        val copy = synchronized(events) { events.toList() }
        if (copy.isEmpty()) append("Noch keine Messwerte. Öffne zuerst die Ordnerübersicht und einige Ordner.")
        else copy.takeLast(50).forEach { appendLine(it) }
    }

    fun reset() {
        synchronized(events) { events.clear() }
        matchCount.set(0); imageCount.set(0); slowMatchCount.set(0); slowImageCount.set(0)
    }
}

class ArtworkManager(context: Context) {
    private val appContext = context.applicationContext
    private companion object {
        val RELEASE_DATE_REGEX = Regex("""\d{4}-\d{2}-\d{2}""")
    }
    private val root = File(context.filesDir, "artwork").apply { mkdirs() }
    private val releaseDateFile = File(context.filesDir, "album_release_dates.json")
    private val releaseDates = mutableMapOf<String, String>().apply {
        try {
            val saved = JSONObject(releaseDateFile.readText())
            val keys = saved.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = saved.optString(key)
                if (value.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) put(key, value)
            }
        } catch (_: Exception) { }
    }

    fun releaseDate(artist: String, album: String): String? =
        releaseDates[key(artist + "|||" + album)]

    // The background artwork service owns a separate manager instance. Reload its
    // persisted dates when the scan finishes so the open UI can immediately resort.
    fun reloadReleaseDates() {
        try {
            val saved = JSONObject(releaseDateFile.readText())
            val refreshed = mutableMapOf<String, String>()
            val keys = saved.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = saved.optString(key)
                if (value.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) refreshed[key] = value
            }
            releaseDates.clear()
            releaseDates.putAll(refreshed)
        } catch (_: Exception) { }
    }

    private fun saveReleaseDates() {
        try {
            val json = JSONObject()
            releaseDates.forEach { (k, v) -> json.put(k, v) }
            val temp = File(releaseDateFile.parentFile, releaseDateFile.name + ".tmp")
            temp.writeText(json.toString())
            if (temp.length() > 0L) {
                if (releaseDateFile.exists()) releaseDateFile.delete()
                temp.renameTo(releaseDateFile)
            }
        } catch (_: Exception) { }
    }
    // Cache compact catalogue fields, never full JSONObject trees. Keep this bounded.
    private data class DeezerAlbumEntry(val title: String, val cover: String, val releaseDate: String?)
    private val deezerArtistCatalogCache = LinkedHashMap<String, List<DeezerAlbumEntry>>()
    // DreiMetadaten is a specialist catalogue for Die drei ??? and related series.
    // Load its compact catalogue once per ArtworkManager session, not once per album.
    private var dreiMetadatenCatalogLoaded = false
    private var dreiMetadatenCatalog: List<JSONObject> = emptyList()

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    data class Result(val artistsAdded: Int, val albumsAdded: Int, val skipped: Int)

    fun artistFile(artist: String): File = File(File(root, "artists"), "${key(artist)}.webp")
    fun albumFile(artist: String, album: String): File = File(File(root, "albums"), "${key(artist + "|||" + album)}.webp")
    fun artistName(track: CloudTrack): String = artistOf(track)
    fun albumName(track: CloudTrack): String = albumOf(track)

    suspend fun fillMissing(
        tracks: List<CloudTrack>,
        forceRefresh: Boolean = false,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): Result = withContext(Dispatchers.IO) {
        // Build compact unique sets instead of allocating a second map of every track.
        val artists = LinkedHashSet<String>()
        val albums = LinkedHashSet<Pair<String, String>>()
        val trackTitlesByAlbum = LinkedHashMap<Pair<String, String>, LinkedHashSet<String>>()
        val albumFolderNamesByAlbum = LinkedHashMap<Pair<String, String>, LinkedHashSet<String>>()
        val tracksByAlbum = LinkedHashMap<Pair<String, String>, MutableList<CloudTrack>>()
        tracks.forEach { track ->
            val artist = artistOf(track)
            val album = albumOf(track)
            if (artist.isNotBlank()) artists.add(artist)
            if (artist.isNotBlank() && album.isNotBlank()) {
                val albumKey = artist to album
                albums.add(albumKey)
                // AcoustID needs only a few independent samples per album. Avoid retaining
                // every CloudTrack a second time in another map for large libraries.
                val samples = tracksByAlbum.getOrPut(albumKey) { mutableListOf() }
                if (samples.size < 5) samples.add(track)
                val rawTitle = track.title.ifBlank { track.name.substringAfterLast('/').substringBeforeLast('.') }.trim()
                if (rawTitle.isNotBlank() && rawTitle.any(Char::isLetter)) {
                    val titles = trackTitlesByAlbum.getOrPut(albumKey) { LinkedHashSet() }
                    if (titles.size < 20) titles.add(rawTitle)
                }
                val folderAlbum = musicFolders(track).lastOrNull().orEmpty().trim()
                if (folderAlbum.isNotBlank() && normal(folderAlbum) != normal(album)) {
                    albumFolderNamesByAlbum.getOrPut(albumKey) { LinkedHashSet() }.add(folderAlbum)
                }
            }
        }
        // The scan service passes a mutable input list. Release its references as soon
        // as compact artist/album indexes and the five AcoustID samples per album exist.
        // This avoids retaining the entire library alongside the lookup maps.
        if (tracks is MutableList<*>) {
            @Suppress("UNCHECKED_CAST")
            (tracks as MutableList<CloudTrack>).clear()
        }
        val total = artists.size + albums.size
        var completed = 0
        var artistsAdded = 0
        var albumsAdded = 0
        var skipped = 0
        withContext(Dispatchers.Main) { onProgress(0, total) }
        suspend fun reportProgress() {
            completed++
            // Publish every completed lookup so the progress indicator never sits at zero
            // while a small library or the first batch of covers is being processed.
            withContext(Dispatchers.Main) { onProgress(completed, total) }
        }
        for (artist in artists) {
            try {
                val target = artistFile(artist)
                if (!forceRefresh && target.exists() && target.length() > 0L) skipped++
                else {
                    // Keep the previous image until a replacement has downloaded successfully.
                    val imageUrl = searchArtistImage(artist)
                    if (imageUrl != null && saveSmallWebp(imageUrl, target, forceRefresh)) artistsAdded++
                }
            } finally {
                reportProgress()
            }
        }
        var releaseDatesChanged = false
        for ((artist, album) in albums) {
            try {
                val target = albumFile(artist, album)
                val cached = target.exists() && target.length() > 0L
                val dateMissing = releaseDate(artist, album) == null
                // A forced full-library refresh rechecks existing artwork and replaces it only after a valid new image is downloaded.
                if (cached && !forceRefresh) {
                    skipped++
                } else {
                    val metadata = searchAlbumMetadata(
                        artist, album,
                        trackTitlesByAlbum[artist to album].orEmpty().toList(),
                        albumFolderNamesByAlbum[artist to album].orEmpty().toList(),
                        tracksByAlbum[artist to album].orEmpty()
                    )
                    metadata.second?.let { date ->
                        releaseDates[key(artist + "|||" + album)] = date
                        releaseDatesChanged = true
                    }
                    if (cached && !forceRefresh) {
                        skipped++
                    } else {
                        val imageUrl = metadata.first
                        if (imageUrl != null && saveSmallWebp(imageUrl, target, forceRefresh)) albumsAdded++
                        else skipped++
                    }
                }
            } finally {
                reportProgress()
            }
        }
        if (releaseDatesChanged) saveReleaseDates()
        // 100% is published only after all post-processing and file writes are finished.
        if (total > 0) withContext(Dispatchers.Main) { onProgress(completed, total) }
        Result(artistsAdded, albumsAdded, skipped)
    }

    private fun searchArtistImage(name: String): String? {
        // Strip episode information accidentally included in an artist folder name.
        val baseArtist = artistSearchName(name)
        // Known catalogue aliases plus the original folder name.
        val candidates = (artistSearchVariants(baseArtist) + listOf(name)).distinctBy { normal(it) }

        // Deezer: try each known spelling and accept only an exact normalized
        // match against one of the requested names.
        for (candidate in candidates) {
            val deezer = getJson("https://api.deezer.com/search/artist?q=" + enc(candidate))
            val data = deezer?.optJSONArray("data") ?: continue
            for (i in 0 until data.length()) {
                val item = data.optJSONObject(i) ?: continue
                val foundName = normal(item.optString("name"))
                if (candidates.any { normal(it) == foundName }) {
                    val image = item.optString("picture_xl").takeIf { it.startsWith("https://") }
                        ?: item.optString("picture_big").takeIf { it.startsWith("https://") }
                        ?: item.optString("picture_medium").takeIf { it.startsWith("https://") }
                        ?: item.optString("picture_small").takeIf { it.startsWith("https://") }
                    if (image != null) return image
                }
            }
        }

        // iTunes Search API as an additional artist-image source. Use album artwork
        // only when the returned album belongs to the requested artist.
        for (candidate in candidates) {
            val json = getJson("https://itunes.apple.com/search?term=" + enc(candidate) + "&entity=album&limit=25&country=CH")
                ?: continue
            val results = json.optJSONArray("results") ?: continue
            var bestImage: String? = null
            var bestScore = 0.0
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                val artistScore = matchScore(item.optString("artistName"), candidate)
                if (artistScore < 0.78) continue
                val image = item.optString("artworkUrl100")
                    .replace("100x100bb", "1200x1200bb")
                    .takeIf { it.startsWith("https://") } ?: continue
                if (artistScore > bestScore) { bestScore = artistScore; bestImage = image }
            }
            if (bestImage != null) return bestImage
        }

        // TheAudioDB adds a separate community catalogue for artist artwork.
        // Its free public key is suitable for direct APK testing; keep exact artist matching.
        val audioDbArtist = candidates.firstOrNull()
        if (!audioDbArtist.isNullOrBlank()) {
            val json = getJson("https://www.theaudiodb.com/api/v1/json/123/search.php?s=" + enc(audioDbArtist))
            val results = json?.optJSONArray("artists")
            if (results != null) {
                for (i in 0 until results.length()) {
                    val item = results.optJSONObject(i) ?: continue
                    if ((candidates.maxOfOrNull { matchScore(item.optString("strArtist"), it) } ?: 0.0) < 0.82) continue
                    val image = item.optString("strArtistThumb").takeIf { it.startsWith("https://") }
                        ?: item.optString("strArtistFanart").takeIf { it.startsWith("https://") }
                    if (image != null) return image
                }
            }
        }

        // Search German Wikipedia first, then English. Only exact title/alias
        // matches are accepted, preventing a vaguely similar result being used.
        for (wiki in listOf("https://de.wikipedia.org", "https://en.wikipedia.org")) {
            for (candidate in candidates) {
                val search = getJson(
                    "$wiki/w/api.php?action=query&list=search&srnamespace=0&srsearch=" +
                        enc(candidate) + "&srlimit=8&format=json"
                ) ?: continue
                val results = search.optJSONObject("query")?.optJSONArray("search") ?: continue
                val exactTitle = (0 until results.length()).asSequence()
                    .mapNotNull { results.optJSONObject(it)?.optString("title") }
                    .firstOrNull { title -> candidates.any { normal(it) == normal(title) } } ?: continue
                val page = getJson(
                    "$wiki/w/api.php?action=query&prop=pageimages&piprop=thumbnail&pithumbsize=256&titles=" +
                        enc(exactTitle) + "&format=json"
                ) ?: continue
                val pages = page.optJSONObject("query")?.optJSONObject("pages") ?: continue
                val iterator = pages.keys()
                while (iterator.hasNext()) {
                    val item = pages.optJSONObject(iterator.next()) ?: continue
                    val image = item.optJSONObject("thumbnail")?.optString("source").orEmpty()
                    if (image.startsWith("https://")) return image
                }
            }
        }
        return null
    }

    private suspend fun searchAlbumMetadata(
        artist: String, album: String, trackTitles: List<String>, folderAlbumNames: List<String>,
        albumTracks: List<CloudTrack> = emptyList()
    ): Pair<String?, String?> {
        // Keep the user's original names for storage/display, but search with
        // several normalized variants so years and edition labels don't block matches.
        val artists = artistSearchVariants(artistSearchName(artist))
        val albums = albumSearchVariants(artist, album, folderAlbumNames)
        val queries = buildList {
            // Search a balanced set of artist/album combinations first.
            artists.take(4).forEach { a ->
                albums.take(4).forEach { b ->
                    add("artist:\"$a\" album:\"$b\"")
                    add("$a $b")
                }
            }
            // Keep album-only queries in the request set; these recover releases
            // whose catalogue artist credit differs from the OneDrive folder.
            albums.take(8).forEach { b ->
                add("album:\"$b\"")
                add(b)
            }
        }.filter { it.isNotBlank() }.distinct().take(32)

        var bestImage: String? = null
        var bestDate: String? = null
        var bestScore = 0.0

        // Deezer's free artist catalogue is more reliable than a broad text search:
        // resolve the artist first, then inspect that artist's own album catalogue.
        // This avoids losing well-known albums because search ranking returned unrelated releases.
        val deezerAlbum = searchDeezerArtistAlbums(artists, albums)
        if (deezerAlbum != null) {
            bestImage = deezerAlbum.first
            bestDate = deezerAlbum.second
            // Preserve the real title-match score. A merely plausible Deezer
            // result must not be promoted to 1.0 and suppress independent catalogues.
            bestScore = deezerAlbum.third
        }

        for (query in queries) {
            val json = getJson("https://api.deezer.com/search/album?q=" + enc(query) + "&limit=100") ?: continue
            val data = json.optJSONArray("data") ?: continue
            for (i in 0 until data.length()) {
                val item = data.optJSONObject(i) ?: continue
                val foundTitle = item.optString("title")
                val foundArtist = item.optJSONObject("artist")?.optString("name").orEmpty()
                // Compare against cleaned title/artist variants as well as the raw folder names.
                // Folder names often contain years, episode numbers or edition suffixes.
                val titleScore = albums.maxOfOrNull { matchScore(foundTitle, it) } ?: matchScore(foundTitle, album)
                val artistScore = artists.maxOfOrNull { matchScore(foundArtist, it) } ?: matchScore(foundArtist, artist)
                // Relaxed thresholds recover catalogue spelling/edition variations while still
                // requiring a credible match for BOTH album and artist.
                if (titleScore < 0.62 || artistScore < 0.60) continue

                val score = titleScore * 0.68 + artistScore * 0.32
                val image = item.optString("cover_xl").takeIf { it.startsWith("https://") }
                    ?: item.optString("cover_big").takeIf { it.startsWith("https://") }
                    ?: item.optString("cover_medium").takeIf { it.startsWith("https://") }
                    ?: item.optString("cover_small").takeIf { it.startsWith("https://") }
                val date = item.optString("release_date")
                    .takeIf { it.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) }

                if (date != null && bestDate == null) bestDate = date
                if (image != null && score > bestScore) {
                    bestScore = score
                    bestImage = image
                    if (date != null) bestDate = date
                }
            }
        }
        // iTunes fallback: search both combined artist+album terms and album-only
        // terms. Album-only queries recover results when folder artist spelling differs
        // from catalogue credits (e.g. featured artists, compilations, aliases).
        val itunesTerms = buildList {
            artists.forEach { a -> albums.forEach { b -> add("$a $b") } }
            albums.forEach { add(it) }
        }.distinct().take(24)
        for (term in itunesTerms) {
            val json = getJson("https://itunes.apple.com/search?term=" + enc(term) + "&entity=album&limit=200&country=CH")
                ?: continue
            val results = json.optJSONArray("results") ?: continue
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                val foundTitle = item.optString("collectionName")
                val foundArtist = item.optString("artistName")
                val titleScore = albums.maxOfOrNull { matchScore(foundTitle, it) }
                    ?: matchScore(foundTitle, album)
                val artistScore = artists.maxOfOrNull { matchScore(foundArtist, it) }
                    ?: matchScore(foundArtist, artist)
                // Album-only search can find valid titles with catalogue artist credits
                // that differ slightly from the folder name; require a strong title match.
                if (titleScore < 0.70 || artistScore < 0.48) continue
                val score = titleScore * 0.72 + artistScore * 0.28
                val image = item.optString("artworkUrl100")
                    .replace("100x100bb", "1200x1200bb")
                    .takeIf { it.startsWith("https://") } ?: continue
                if (score > bestScore) {
                    bestScore = score
                    bestImage = image
                    val date = item.optString("releaseDate").take(10)
                    if (date.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) bestDate = date
                }
            }
        }
        // Discogs is an additional independent release catalogue. It can recover
        // niche releases and albums whose punctuation or catalogue spelling differs.
        // Keep the request count bounded to respect the public API rate limit.
        if (bestScore < 0.99) {
            val discogs = searchDiscogsRelease(artists, albums)
            if (discogs != null && discogs.third > bestScore) {
                bestImage = discogs.first
                bestScore = discogs.third
            }
        }
        // TheAudioDB is an independent fallback catalogue. Only accept a result
        // when both album and artist match strongly; this avoids unrelated covers.
        if (bestScore < 0.99) {
            val audioDb = searchTheAudioDbAlbum(artists, albums)
            if (audioDb != null && audioDb.third > bestScore) {
                bestImage = audioDb.first
                bestDate = audioDb.second ?: bestDate
                bestScore = audioDb.third
            }
        }
        // Specialist Hörspiel fallback. The catalogue matches by episode title rather
        // than narrator/artist, because local Hörspiel tags often contain changing casts.
        // Only Apple-hosted cover links are consumed here; the reconstructed artwork
        // files are explicitly outside the dataset's CC BY 4.0 licence.
        // Always consult the specialist Hörspiel catalogue. A generic catalogue
        // result must not suppress a better episode-specific match.
        run {
            val drei = searchDreiMetadatenAlbum(albums + trackTitles)
            if (drei != null && drei.third > bestScore) {
                bestImage = drei.first
                bestDate = drei.second ?: bestDate
                bestScore = drei.third
            }
        }
        // MusicBrainz + Cover Art Archive are an additional catalogue path for
        // albums missing from Deezer and iTunes, especially older and niche releases.
        // MusicBrainz/Cover Art Archive is consulted when the scored catalogue
        // matches are not near-exact. This gives older and niche releases a chance
        // without allowing a weak text hit to block the archive lookup.
        if (bestScore < 0.99) {
            val archiveImage = searchMusicBrainzCover(artists, albums)
            if (archiveImage != null && bestImage == null) bestImage = archiveImage
        }
        if (bestImage == null && trackTitles.isNotEmpty()) {
            bestImage = searchMusicBrainzTrackCover(artists, albums, trackTitles)
        }
        // Acoustic fingerprint fallback: sample several distinct tracks from this album.
        // A single shared song cannot decide the artwork: at least two independent
        // track lookups must agree on the same normalized release title.
        if (bestImage == null && albumTracks.isNotEmpty()) {
            val acoustic = AcoustIdArtworkResolver.resolveAlbum(
                appContext, albumTracks, artist, album, albums, artists
            )
            if (acoustic != null) {
                val identifiedTitle = acoustic.second
                val deezerRetry = searchDeezerArtistAlbums(artists, listOf(identifiedTitle))
                val itunesRetry = searchIdentifiedItunesCover(artists, identifiedTitle)
                bestImage = deezerRetry?.first ?: itunesRetry ?: acoustic.first
            }
        }
        return bestImage to bestDate
    }

    private fun searchIdentifiedItunesCover(artists: List<String>, identifiedTitle: String): String? {
        val terms = artists.take(4).map { "$it $identifiedTitle" } + identifiedTitle
        for (term in terms.distinct()) {
            val json = getJson("https://itunes.apple.com/search?term=" + enc(term) + "&entity=album&limit=100&country=CH") ?: continue
            val results = json.optJSONArray("results") ?: continue
            var bestUrl: String? = null
            var bestScore = 0.0
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                val titleScore = matchScore(item.optString("collectionName"), identifiedTitle)
                val artistScore = artists.maxOfOrNull { matchScore(item.optString("artistName"), it) } ?: 0.0
                if (titleScore < 0.72 || artistScore < 0.48) continue
                val score = titleScore * 0.72 + artistScore * 0.28
                val image = item.optString("artworkUrl100").replace("100x100bb", "1200x1200bb")
                    .takeIf { it.startsWith("https://") } ?: continue
                if (score > bestScore) { bestScore = score; bestUrl = image }
            }
            if (bestUrl != null) return bestUrl
        }
        return null
    }

    private fun searchDeezerArtistAlbums(
        artists: List<String>,
        albums: List<String>
    ): Triple<String, String?, Double>? {
        var best: Triple<String, String?, Double>? = null
        var bestScore = 0.0

        for (artistName in artists) {
            val cacheKey = normal(artistName)
            val catalogItems = deezerArtistCatalogCache[cacheKey] ?: run {
                val search = getJson("https://api.deezer.com/search/artist?q=" + enc(artistName))
                val data = search?.optJSONArray("data")
                var artistId: String? = null
                var artistScore = 0.0
                if (data != null) {
                    for (i in 0 until data.length()) {
                        val item = data.optJSONObject(i) ?: continue
                        val score = artists.maxOfOrNull { matchScore(item.optString("name"), it) } ?: 0.0
                        if (score >= 0.82 && score > artistScore) {
                            artistScore = score
                            artistId = item.optString("id").takeIf { it.isNotBlank() }
                        }
                    }
                }
                val id = artistId
                val loaded = mutableListOf<DeezerAlbumEntry>()
                if (id != null) {
                    // Read every catalogue page, but immediately discard each JSON page
                    // after extracting only the fields needed for album matching.
                    var index = 0
                    val pageSize = 100
                    while (index < 2000) {
                        val page = getJson("https://api.deezer.com/artist/$id/albums?limit=$pageSize&index=$index")
                            ?: break
                        val pageItems = page.optJSONArray("data") ?: break
                        if (pageItems.length() == 0) break
                        for (i in 0 until pageItems.length()) {
                            val item = pageItems.optJSONObject(i) ?: continue
                            val title = item.optString("title")
                            val cover = item.optString("cover_xl").takeIf { it.startsWith("https://") }
                                ?: item.optString("cover_big").takeIf { it.startsWith("https://") }
                                ?: item.optString("cover_medium").takeIf { it.startsWith("https://") }
                                ?: ""
                            val date = item.optString("release_date").takeIf { it.matches(RELEASE_DATE_REGEX) }
                            loaded.add(DeezerAlbumEntry(title, cover, date))
                        }
                        if (pageItems.length() < pageSize) break
                        index += pageSize
                    }
                }
                deezerArtistCatalogCache[cacheKey] = loaded
                // Keep at most two compact artist catalogues in memory.
                while (deezerArtistCatalogCache.size > 2) {
                    val firstKey = deezerArtistCatalogCache.keys.firstOrNull() ?: break
                    deezerArtistCatalogCache.remove(firstKey)
                }
                loaded
            }

            for (item in catalogItems) {
                val titleScore = albums.maxOfOrNull { matchScore(item.title, it) } ?: 0.0
                if (titleScore < 0.68 || titleScore <= bestScore || item.cover.isBlank()) continue
                best = Triple(item.cover, item.releaseDate, titleScore)
                bestScore = titleScore
            }
        }
        return best
    }

    private fun searchTheAudioDbAlbum(
        artists: List<String>, albums: List<String>
    ): Triple<String, String?, Double>? {
        val artist = artists.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
        var best: Triple<String, String?, Double>? = null
        for (album in albums.take(3)) {
            val json = getJson(
                "https://www.theaudiodb.com/api/v1/json/123/searchalbum.php?s=" +
                    enc(artist) + "&a=" + enc(album)
            ) ?: continue
            val results = json.optJSONArray("album") ?: continue
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                val foundAlbum = item.optString("strAlbum")
                val foundArtist = item.optString("strArtist")
                val titleScore = albums.maxOfOrNull { matchScore(foundAlbum, it) } ?: 0.0
                val artistScore = artists.maxOfOrNull { matchScore(foundArtist, it) } ?: 0.0
                if (titleScore < 0.72 || artistScore < 0.65) continue
                val image = item.optString("strAlbumThumbHQ").takeIf { it.startsWith("https://") }
                    ?: item.optString("strAlbumThumb").takeIf { it.startsWith("https://") }
                    ?: continue
                val year = item.optString("intYearReleased")
                val date = year.takeIf { it.matches(Regex("(?:19|20)\\d{2}")) }?.let { "$it-01-01" }
                val score = titleScore * 0.68 + artistScore * 0.32
                if (best == null || score > best!!.third) best = Triple(image, date, score)
            }
        }
        return best
    }

    private fun searchDiscogsRelease(
        artists: List<String>, albums: List<String>
    ): Triple<String, String?, Double>? {
        var best: Triple<String, String?, Double>? = null
        // At most four targeted queries per missing album.
        for (artist in artists.take(2)) {
            for (album in albums.take(2)) {
                val url = "https://api.discogs.com/database/search?type=release&artist=" +
                    enc(artist) + "&release_title=" + enc(album) + "&per_page=50&page=1"
                val json = getJson(url) ?: continue
                val results = json.optJSONArray("results") ?: continue
                for (i in 0 until results.length()) {
                    val item = results.optJSONObject(i) ?: continue
                    val title = item.optString("title")
                    val releaseTitle = title.substringAfter(" - ", title)
                    val foundArtist = title.substringBefore(" - ", "")
                    val titleScore = maxOf(
                        albums.maxOfOrNull { matchScore(releaseTitle, it) } ?: 0.0,
                        albums.maxOfOrNull { matchScore(title, it) } ?: 0.0
                    )
                    val artistScore = maxOf(
                        artists.maxOfOrNull { matchScore(foundArtist, it) } ?: 0.0,
                        artists.maxOfOrNull { matchScore(item.optString("artist"), it) } ?: 0.0
                    )
                    if (titleScore < 0.68 || artistScore < 0.62) continue
                    val image = item.optString("cover_image")
                        .takeIf { it.startsWith("https://") && !it.contains("spacer.gif") }
                        ?: item.optString("thumb").takeIf { it.startsWith("https://") }
                        ?: continue
                    val score = titleScore * 0.66 + artistScore * 0.34
                    if (best == null || score > best!!.third) best = Triple(image, null, score)
                }
            }
        }
        return best
    }

    private fun searchDreiMetadatenAlbum(albums: List<String>): Triple<String, String?, Double>? {
        if (!dreiMetadatenCatalogLoaded) {
            dreiMetadatenCatalogLoaded = true
            val json = getJson(
                "https://api.dreimetadaten.de/db/h~C3~B6rspiel.json?_size=max"
            )
            val rows = json?.optJSONArray("rows")
            if (rows != null) {
                val loaded = ArrayList<JSONObject>(rows.length())
                for (i in 0 until rows.length()) {
                    rows.optJSONObject(i)?.let { loaded.add(it) }
                }
                dreiMetadatenCatalog = loaded
            }
        }
        if (dreiMetadatenCatalog.isEmpty()) return null

        var best: Triple<String, String?, Double>? = null
        val episodeTitles = albums.flatMap { candidate ->
            val withoutSeries = candidate.replace(
                Regex("""(?i)^\s*(?:die\s+drei\s+(?:fragezeichen|\?{3})|drei\s+fragezeichen|the\s+three\s+investigators)\s*[-–—|:]?\s*"""),
                ""
            ).trim()
            listOf(candidate, withoutSeries)
        }.flatMap { candidate ->
            listOf(
                candidate,
                candidate.replace(Regex("""(?i)\b(?:folge|episode|nr\.?|nummer)\s*#?\s*\d+\b"""), " "),
                candidate.replace(Regex("""^\s*\d{1,4}\s*[-–—|.:)]\s*"""), "")
            )
        }.map { it.replace(Regex("""\s+"""), " ").trim() }
            .filter { it.isNotBlank() && it.any(Char::isLetter) }.distinct()
        for (item in dreiMetadatenCatalog) {
            val title = item.optString("titel").trim()
            if (title.isBlank()) continue
            val titleScore = episodeTitles.maxOfOrNull { matchScore(title, it) } ?: 0.0
            // High threshold is intentional: episode names can be similar across series.
            if (titleScore < 0.74) continue

            // Use only the Apple-hosted artwork URL. Cover files hosted/reconstructed
            // by DreiMetadaten are not included in the dataset's CC BY 4.0 grant.
            val image = item.optString("urlCoverApple")
                .replaceFirst("http://", "https://")
                .takeIf { it.startsWith("https://") } ?: continue
            val date = item.optString("veröffentlichungsdatum")
                .takeIf { it.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) }
            val score = minOf(0.99, titleScore * 0.99)
            if (best == null || score > best!!.third) {
                best = Triple(image, date, score)
            }
        }
        return best
    }

    private fun searchMusicBrainzCover(artists: List<String>, albums: List<String>): String? {
        val artistTerms = artists.filter { it.isNotBlank() }.take(3)
        val albumTerms = albums.filter { it.isNotBlank() }.take(4)
        val queries = buildList {
            artistTerms.forEach { artist ->
                albumTerms.forEach { album ->
                    val safeArtist = artist.replace(Regex("""[\\"]"""), " ")
                    val safeAlbum = album.replace(Regex("""[\\"]"""), " ")
                    add("releasegroup:\"$safeAlbum\" AND artist:\"$safeArtist\"")
                }
            }
            albumTerms.take(2).forEach { album ->
                val safeAlbum = album.replace(Regex("""[\\"]"""), " ")
                add("releasegroup:\"$safeAlbum\"")
            }
        }.distinct().take(5)

        for (query in queries) {
            val json = getJson(
                "https://musicbrainz.org/ws/2/release-group/?query=" + enc(query) +
                    "&fmt=json&limit=25"
            ) ?: continue
            val groups = json.optJSONArray("release-groups") ?: continue
            var bestId: String? = null
            var bestScore = 0.0
            for (i in 0 until groups.length()) {
                val item = groups.optJSONObject(i) ?: continue
                val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                val title = item.optString("title")
                val titleScore = albumTerms.maxOfOrNull { matchScore(title, it) } ?: 0.0
                val credits = item.optJSONArray("artist-credit")
                val creditedArtists = buildList {
                    if (credits != null) for (j in 0 until credits.length()) {
                        val credit = credits.optJSONObject(j) ?: continue
                        credit.optString("name").takeIf { it.isNotBlank() }?.let { add(it) }
                        credit.optJSONObject("artist")?.optString("name")
                            ?.takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
                val artistScore = if (artistTerms.isEmpty()) 0.0 else
                    creditedArtists.maxOfOrNull { found ->
                        artistTerms.maxOfOrNull { wanted -> matchScore(found, wanted) } ?: 0.0
                    } ?: 0.0
                if (titleScore < 0.72 || (artistTerms.isNotEmpty() && artistScore < 0.62)) continue
                val score = titleScore * 0.68 + artistScore * 0.32
                if (score > bestScore) {
                    bestScore = score
                    bestId = id
                }
            }
            val id = bestId ?: continue
            return "https://coverartarchive.org/release-group/$id/front-1200"
        }
        return null
    }

    private fun searchMusicBrainzTrackCover(artists: List<String>, albums: List<String>, trackTitles: List<String>): String? {
        data class Hit(val id: String, val title: String, val artistScore: Double, var count: Int = 0)
        val artistTerms = artists.filter { it.isNotBlank() }.take(2)
        val albumTerms = albums.filter { it.isNotBlank() }.take(6)
        val titles = trackTitles.distinctBy { normal(it) }.filter { normal(it).length >= 4 }.take(5)
        val hits = LinkedHashMap<String, Hit>()
        for (track in titles) {
            val safeTrack = track.replace("\"", " ")
            val artist = artistTerms.firstOrNull()
            val query = if (artist.isNullOrBlank()) "recording:\"$safeTrack\"" else
                "recording:\"$safeTrack\" AND artist:\"${artist.replace("\"", " ")}\""
            val json = getJson("https://musicbrainz.org/ws/2/recording/?query=" + enc(query) + "&fmt=json&limit=15&inc=releases") ?: continue
            val recordings = json.optJSONArray("recordings") ?: continue
            for (i in 0 until recordings.length()) {
                val recording = recordings.optJSONObject(i) ?: continue
                if (matchScore(recording.optString("title"), track) < 0.78) continue
                val releases = recording.optJSONArray("releases") ?: continue
                for (j in 0 until releases.length()) {
                    val release = releases.optJSONObject(j) ?: continue
                    val group = release.optJSONObject("release-group") ?: continue
                    val id = group.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val title = group.optString("title").ifBlank { release.optString("title") }
                    val credits = group.optJSONArray("artist-credit") ?: release.optJSONArray("artist-credit") ?: recording.optJSONArray("artist-credit")
                    val names = buildList {
                        if (credits != null) for (k in 0 until credits.length()) {
                            val credit = credits.optJSONObject(k) ?: continue
                            credit.optString("name").takeIf { it.isNotBlank() }?.let { add(it) }
                            credit.optJSONObject("artist")?.optString("name")?.takeIf { it.isNotBlank() }?.let { add(it) }
                        }
                    }
                    val artistScore = names.maxOfOrNull { found ->
                        artistTerms.maxOfOrNull { wanted -> matchScore(found, wanted) } ?: 0.0
                    } ?: 0.0
                    if (artistTerms.isNotEmpty() && artistScore < 0.58) continue
                    hits.getOrPut(id) { Hit(id, title, artistScore) }.count++
                }
            }
        }
        val ranked = hits.values.filter { candidate ->
            candidate.count >= 2 || (candidate.count == 1 &&
                (albumTerms.maxOfOrNull { wanted -> matchScore(candidate.title, wanted) } ?: 0.0) >= 0.94)
        }.sortedByDescending { candidate ->
            candidate.count * 0.20 +
                (albumTerms.maxOfOrNull { wanted -> matchScore(candidate.title, wanted) } ?: 0.0) * 0.45 +
                candidate.artistScore * 0.15
        }.take(5)
        for (candidate in ranked) {
            val url = "https://coverartarchive.org/release-group/" + candidate.id + "/front-1200"
            try {
                val request = Request.Builder().url(url).head().header("User-Agent", "CloudMusic/0.4").build()
                http.newCall(request).execute().use { if (it.isSuccessful) return url }
            } catch (_: Exception) { }
        }
        return null
    }

    // Build normalized lookup tables once per library snapshot. Folder cards then
    // resolve artwork in O(1), instead of rescanning every artist and album.
    @Volatile private var artistIndexSource: List<String>? = null
    @Volatile private var artistIndex: Map<String, String> = emptyMap()
    @Volatile private var albumIndexSource: List<Pair<String, String>>? = null
    @Volatile private var albumTitleIndex: Map<String, Pair<String, String>> = emptyMap()
    @Volatile private var albumArtistTitleIndex: Map<String, Pair<String, String>> = emptyMap()
    @Volatile private var albumsByArtist: Map<String, List<Pair<String, String>>> = emptyMap()
    @Volatile private var albumsByInitial: Map<Char, List<Pair<String, String>>> = emptyMap()

    private data class CachedArtistMatch(val value: String?)
    private data class CachedAlbumMatch(val value: Pair<String, String>?)
    private val artistMatchCache = java.util.concurrent.ConcurrentHashMap<String, CachedArtistMatch>()
    private val albumMatchCache = java.util.concurrent.ConcurrentHashMap<String, CachedAlbumMatch>()

    @Synchronized
    private fun ensureArtistIndex(artists: List<String>) {
        if (artistIndexSource === artists) return
        val index = HashMap<String, String>(artists.size * 2)
        artists.forEach { value ->
            val key = normal(value)
            if (key.isNotBlank() && !index.containsKey(key)) index[key] = value
        }
        artistIndex = index
        artistMatchCache.clear()
        artistIndexSource = artists
    }

    @Synchronized
    private fun ensureAlbumIndex(albums: List<Pair<String, String>>) {
        if (albumIndexSource === albums) return
        val byTitle = HashMap<String, Pair<String, String>>(albums.size * 2)
        val byArtistTitle = HashMap<String, Pair<String, String>>(albums.size * 2)
        val byArtist = HashMap<String, MutableList<Pair<String, String>>>()
        val byInitial = HashMap<Char, MutableList<Pair<String, String>>>()
        albums.forEach { item ->
            val title = normal(item.second)
            val artist = normal(item.first)
            if (title.isNotBlank()) {
                if (!byTitle.containsKey(title)) byTitle[title] = item
                byInitial.getOrPut(title.first()) { mutableListOf() }.add(item)
                if (artist.isNotBlank()) {
                    val key = "$artist|$title"
                    if (!byArtistTitle.containsKey(key)) byArtistTitle[key] = item
                    byArtist.getOrPut(artist) { mutableListOf() }.add(item)
                }
            }
        }
        albumTitleIndex = byTitle
        albumArtistTitleIndex = byArtistTitle
        albumsByArtist = byArtist
        albumsByInitial = byInitial
        albumMatchCache.clear()
        albumIndexSource = albums
    }

    fun matchingArtist(name: String, artists: List<String>): String? {
        val started = System.nanoTime()
        val wanted = normal(name)
        if (wanted.isBlank()) return null
        ensureArtistIndex(artists)
        val cached = artistMatchCache[wanted]
        val result = if (cached != null) cached.value else {
            val exact = artistIndex[wanted]
            val found = exact ?: artists.asSequence()
                .filter { candidate ->
                    val candidateKey = normal(candidate)
                    candidateKey.isNotBlank() &&
                        (candidateKey.first() == wanted.first() ||
                            candidateKey.startsWith(wanted.take(2)) ||
                            wanted.startsWith(candidateKey.take(2))) &&
                        kotlin.math.abs(candidateKey.length - wanted.length) <= maxOf(2, wanted.length / 5)
                }
                .firstOrNull { matchScore(it, name) >= 0.82 }
            artistMatchCache[wanted] = CachedArtistMatch(found)
            found
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        ArtworkDiagnostics.recordMatch("Interpret", elapsedMs, "Einträge: ${artists.size} · Treffer: ${result != null} · $name")
        return result
    }

    fun matchingAlbum(name: String, albums: List<Pair<String, String>>, artist: String? = null): Pair<String, String>? {
        val started = System.nanoTime()
        val wanted = normal(name)
        if (wanted.isBlank()) return null
        ensureAlbumIndex(albums)
        val artistKey = artist?.let { normal(it) }.orEmpty()
        val cacheKey = "$artistKey|$wanted"
        val cached = albumMatchCache[cacheKey]
        val result = if (cached != null) cached.value else {
            val exact = if (artist == null) albumTitleIndex[wanted]
                else albumArtistTitleIndex["$artistKey|$wanted"]
            val found = exact ?: run {
                // Search only within the selected artist when possible. Without an
                // artist, compare titles sharing the same initial and similar length.
                val candidates = if (artist != null) {
                    albumsByArtist[artistKey].orEmpty()
                } else {
                    albumsByInitial[wanted.first()].orEmpty()
                }
                candidates.asSequence()
                    .filter { item ->
                        val title = normal(item.second)
                        kotlin.math.abs(title.length - wanted.length) <= maxOf(2, wanted.length / 5)
                    }
                    .map { item -> item to matchScore(item.second, name) }
                    .filter { it.second >= 0.82 }
                    .maxByOrNull { it.second }?.first
            }
            albumMatchCache[cacheKey] = CachedAlbumMatch(found)
            found
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        ArtworkDiagnostics.recordMatch("Album", elapsedMs, "Einträge: ${albums.size} · Treffer: ${result != null} · $name")
        return result
    }

    private fun getJson(url: String): JSONObject? = try {
        val request = Request.Builder().url(url).header("User-Agent", "CloudMusic/0.4").build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null else JSONObject(response.body?.string().orEmpty())
        }
    } catch (_: Exception) { null }

    private fun saveSmallWebp(url: String, target: File, forceReplace: Boolean = false): Boolean {
        var decoded: Bitmap? = null
        var scaled: Bitmap? = null
        val temp = File(target.parentFile, target.name + ".tmp")
        return try {
            val request = Request.Builder().url(url).header("User-Agent", "CloudMusic/0.4").build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return false
                val body = response.body ?: return false
                if (body.contentLength() > 20L * 1024L * 1024L) return false
                val bytes = body.bytes()
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
                val options = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return false
                val source = decoded!!
                // Never replace an existing cover with a lower-resolution download.
                if (!forceReplace && target.isFile && target.length() > 0L) {
                    val existingBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(target.absolutePath, existingBounds)
                    val existingMax = maxOf(existingBounds.outWidth, existingBounds.outHeight)
                    val incomingMax = maxOf(bounds.outWidth, bounds.outHeight)
                    if (existingMax > 0 && incomingMax <= existingMax) return false
                }
                val maxSide = maxOf(source.width, source.height)
                val scale = minOf(1f, 1600f / maxSide.toFloat())
                val targetWidth = (source.width * scale).toInt().coerceAtLeast(1)
                val targetHeight = (source.height * scale).toInt().coerceAtLeast(1)
                scaled = if (targetWidth == source.width && targetHeight == source.height) source
                    else Bitmap.createScaledBitmap(source, targetWidth, targetHeight, true)
                target.parentFile?.mkdirs()
                temp.outputStream().use { out ->
                    @Suppress("DEPRECATION")
                    scaled!!.compress(Bitmap.CompressFormat.WEBP, 94, out)
                }
                if (temp.length() <= 0L) return false
                // Replace only after a complete, valid new image is on disk.
                val backup = File(target.parentFile, target.name + ".bak")
                if (backup.exists()) backup.delete()
                val hadTarget = target.exists()
                if (hadTarget && !target.renameTo(backup)) return false
                if (temp.renameTo(target)) {
                    if (backup.exists()) backup.delete()
                    true
                } else {
                    if (hadTarget && backup.exists()) backup.renameTo(target)
                    false
                }
            }
        } catch (_: Exception) {
            false
        } catch (_: OutOfMemoryError) {
            false
        } finally {
            if (scaled != null && scaled !== decoded) scaled?.recycle()
            decoded?.recycle()
            if (temp.exists()) temp.delete()
        }
    }

    private fun musicFolders(track: CloudTrack): List<String> =
        track.name.substringBeforeLast(" · ", "").split("/").filter { it.isNotBlank() }
            .dropWhile { it.equals("Sound", true) }

    private fun artistOf(track: CloudTrack): String =
        track.artist.trim().takeIf { it.isNotBlank() } ?: run {
            val folders = musicFolders(track)
            if (folders.size >= 2) folders[folders.size - 2] else folders.firstOrNull().orEmpty()
        }
    private fun albumOf(track: CloudTrack): String =
        track.album.trim().takeIf { it.isNotBlank() } ?: musicFolders(track).lastOrNull().orEmpty()
    private fun artistSearchName(value: String): String {
        val compact = value.trim()
        // Preserve the canonical series name when episode metadata is appended to it.
        val threeQuestionMarks = Regex("""(?i)^\s*die\s+drei\s+(?:fragezeichen|\?{3})(?=$|\s*[-–—|:]?\s*[\(\[]?\s*(?:folge|episode|nr\.?|nummer)\b)""")
        if (threeQuestionMarks.containsMatchIn(compact)) return "Die drei ???"
        return compact
            .replace(Regex("""^\s*\d{1,4}\s*[-–—|.:)]\s*"""), "")
            .replace(Regex("""(?i)\s*[-–—|:]?\s*(?:folge|episode|nr\.?|nummer)\s*#?\s*\d+.*$"""), "")
            .trim().trimEnd('-', '–', '—', '|', ':').trim()
            .ifBlank { compact }
    }

    private fun artistSearchVariants(value: String): List<String> {
        val base = searchVariants(value)
        val aliases = when (normal(value)) {
            "dreifragezeichen", "diedreifragezeichen", "diedreifragezeichenfolge",
            "thethreeinvestigators" ->
                listOf("Die drei ???", "Die drei Fragezeichen", "Drei Fragezeichen", "The Three Investigators")
            "freiwild" -> listOf("Frei.Wild", "Frei Wild", "Freiwild")
            else -> emptyList()
        }
        return (base + aliases.flatMap { searchVariants(it) })
            .distinctBy { normal(it) }
            .take(12)
    }

    private fun albumSearchVariants(artist: String, album: String, folderAlbumNames: List<String> = emptyList()): List<String> {
        val candidates = LinkedHashSet<String>()
        candidates.addAll(searchVariants(album))
        // Folder labels are independent evidence: embedded tags and folder names often differ
        // by prefixes, numbering, punctuation, or edition text. Search both, keep display names untouched.
        folderAlbumNames.forEach { candidates.addAll(searchVariants(it)) }
        val artistNames = (listOf(artist, artistSearchName(artist)) + artistSearchVariants(artist))
            .distinctBy { normal(it) }
        for (name in artistNames) {
            val escaped = Regex.escape(name)
            val withoutArtist = album.replace(Regex("""(?i)^\s*$escaped\s*[-–—|:]?\s*"""), "").trim()
            if (withoutArtist.isNotBlank() && normal(withoutArtist) != normal(album)) {
                candidates.addAll(searchVariants(withoutArtist))
            }
        }
        // Remove episode number markers while keeping the actual episode title.
        val episodeClean = candidates.toList().map { candidate ->
            candidate
                .replace(Regex("""(?i)^\s*(?:folge|episode|nr\.?|nummer)\s*#?\s*\d+\s*[-–—|:]?\s*"""), "")
                .replace(Regex("""(?i)\s*[-–—|:]?\s*\((?:folge|episode|nr\.?|nummer)\s*#?\s*\d+\)\s*$"""), "")
                .trim()
        }
        episodeClean.filter { it.isNotBlank() && it.any(Char::isLetter) }.forEach { candidates.add(it) }
        return candidates.filter { it.isNotBlank() && it.any(Char::isLetter) }.distinct().take(12)
    }

    private fun key(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.trim().lowercase().toByteArray()).take(12).joinToString("") { "%02x".format(it) }
    private fun searchVariants(value: String): List<String> {
        val cleaned = value
            // Remove leading series/episode numbers, e.g. "006 - Title".
            .replace(Regex("""^\s*\d{1,4}\s*[-–—|.:)]\s*"""), "")
            // Remove bracketed release years, e.g. (1998), [2024].
            .replace(Regex("""\s*[\(\[\{（【]\s*(?:19|20)\d{2}\s*[\)\]\}）】]"""), " ")
            .replace(Regex("""\s+(?:19|20)\d{2}\s*$"""), " ")
            .replace(Regex("""(?i)\s*[-–—_ ]*\b(?:cd|disc|disk)\s*0*[1-9]\b\s*$"""), " ")
            // Remove edition/remaster qualifiers when they are written in brackets.
            .replace(
                Regex("""\s*[\(\[\{（【][^)\]\}）】]*(?:remaster(?:ed)?|deluxe|expanded|anniversary|special edition|bonus tracks?|collector'?s edition|限定版)[^)\]\}）】]*[\)\]\}）】]""", RegexOption.IGNORE_CASE),
                " "
            )
            // Remove common trailing edition labels without deleting meaningful title words.
            .replace(Regex("""\s*[-–—]\s*(?:\d{4}\s+)?(?:remaster(?:ed)?|deluxe edition|expanded edition|anniversary edition|special edition)\s*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        // Keep the untouched folder/catalogue spelling first. Then try cleaned,
        // punctuation and German transliteration variants (Frei.Wild/Frei Wild/Freiwild,
        // Müller/Mueller), without ever changing the visible library names.
        val base = listOf(value.trim(), cleaned).filter { it.isNotBlank() }.distinct()
        val variants = LinkedHashSet<String>()
        variants.addAll(base)
        base.forEach { candidate ->
            val spacedPunctuation = candidate.replace(Regex("""[._]+"""), " ")
                .replace(Regex("""\s+"""), " ").trim()
            val compactPunctuation = candidate.replace(Regex("""[._\s]+"""), "")
            val transliterated = candidate
                .replace("ä", "ae", ignoreCase = true)
                .replace("ö", "oe", ignoreCase = true)
                .replace("ü", "ue", ignoreCase = true)
                .replace("ß", "ss", ignoreCase = true)
            val asciiPunctuation = candidate
                .replace("&", "and", ignoreCase = true)
                .replace(Regex("[’‘`´]"), "'")
                .replace(Regex("[‐‑‒–—―]"), "-")
            listOf(spacedPunctuation, compactPunctuation, transliterated, asciiPunctuation).forEach {
                if (it.isNotBlank()) variants.add(it)
            }
        }
        return variants.toList().take(12)
    }

    private fun normal(value: String): String {
        val withoutEditions = value
            .replace(Regex("""\s*[\(\[\{（【]\s*(?:19|20)\d{2}\s*[\)\]\}）】]"""), " ")
            .replace(Regex("""\s+(?:19|20)\d{2}\s*$"""), " ")
            .replace(Regex("""(?i)\s*[-–—_ ]*\b(?:cd|disc|disk)\s*0*[1-9]\b\s*$"""), " ")
            .replace(Regex("""(?i)\s*[-–—|:]?\s*(?:deluxe(?: edition)?|remaster(?:ed)?|expanded(?: edition)?|anniversary(?: edition)?|special edition|bonus tracks?|collector'?s edition)\s*$"""), " ")
        val compatibility = java.text.Normalizer.normalize(withoutEditions, java.text.Normalizer.Form.NFKC)
        val decomposed = java.text.Normalizer.normalize(compatibility, java.text.Normalizer.Form.NFD)
        val normalized = decomposed
            .replace(Regex("\\p{M}+"), "")
            .lowercase()
            .replace("ß", "ss")
            .replace("&", "and")
            .replace(Regex("[^\\p{L}\\p{N}]"), "")
        return when (normalized) {
            "dreifragezeichen", "diedreifragezeichen", "diedreifragezeichenfolge",
            "thethreeinvestigators" -> "diedreifragezeichen"
            "freiwild" -> "freiwild"
            else -> normalized
        }
    }
    private fun matchScore(left: String, right: String): Double {
        val x = normal(left)
        val y = normal(right)
        if (x.isBlank() || y.isBlank()) return 0.0
        if (x == y) return 1.0
        val containmentScore = if (x.startsWith(y) || y.startsWith(x) || x.contains(y) || y.contains(x)) {
            minOf(x.length, y.length).toDouble() / maxOf(x.length, y.length)
        } else 0.0
        val previous = IntArray(y.length + 1) { it }
        for (i in x.indices) {
            var diagonal = previous[0]
            previous[0] = i + 1
            for (j in y.indices) {
                val above = previous[j + 1]
                previous[j + 1] = minOf(previous[j + 1] + 1, previous[j] + 1, diagonal + if (x[i] == y[j]) 0 else 1)
                diagonal = above
            }
        }
        val editScore = 1.0 - previous[y.length].toDouble() / maxOf(x.length, y.length)
        // Also compare whole words without depending on their order. This recovers
        // catalogue credits such as "Artist feat. Guest" and title word reordering.
        val leftWords = left.lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 1 }.toSet()
        val rightWords = right.lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 1 }.toSet()
        val tokenScore = if (leftWords.isEmpty() || rightWords.isEmpty()) 0.0 else {
            val common = leftWords.intersect(rightWords).size.toDouble()
            2.0 * common / (leftWords.size + rightWords.size)
        }
        return maxOf(containmentScore, editScore, tokenScore * 0.94)
    }
    private fun enc(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")
}

private object ArtworkBitmapCache {
    // Small process-wide cache: avoid repeated disk decoding and bound bitmap memory.
    private val cache = object : android.util.LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    fun get(key: String): Bitmap? = cache.get(key)
    fun put(key: String, bitmap: Bitmap) { cache.put(key, bitmap) }
}

@Composable
fun ArtworkImage(file: File, modifier: Modifier, shape: Shape, fallback: String) {
    val path = file.absolutePath
    val modified = file.lastModified()
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(
        initialValue = null, path, modified
    ) {
        val started = System.nanoTime()
        var cacheHit = false
        value = withContext(Dispatchers.IO) {
            if (!file.isFile || file.length() <= 0L) null
            else try {
                val cacheKey = "$path|$modified|${file.length()}"
                val cached = ArtworkBitmapCache.get(cacheKey)
                if (cached != null && !cached.isRecycled) {
                    cacheHit = true
                    cached.asImageBitmap()
                } else {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(path, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null
                    else {
                        var sample = 1
                        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1024) sample *= 2
                        val options = BitmapFactory.Options().apply {
                            inSampleSize = sample.coerceAtLeast(1)
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                        BitmapFactory.decodeFile(path, options)?.also { ArtworkBitmapCache.put(cacheKey, it) }?.asImageBitmap()
                    }
                }
            } catch (_: Exception) { null }
            catch (_: OutOfMemoryError) { null }
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        ArtworkDiagnostics.recordImage(elapsedMs, cacheHit, file.isFile, file.name)
    }
    val currentBitmap = bitmap
    Surface(modifier = modifier, shape = shape, color = Color(0xFF294B36)) {
        if (currentBitmap != null) Image(bitmap = currentBitmap, contentDescription = null, contentScale = ContentScale.Crop)
        else Box(contentAlignment = Alignment.Center) {
            Text(fallback, color = Color(0xFF1ED760), style = MaterialTheme.typography.headlineMedium)
        }
    }
}


@Composable
fun PlaylistArtwork(
    trackIds: List<String>,
    tracksById: Map<String, CloudTrack>,
    artworkManager: ArtworkManager,
    modifier: Modifier = Modifier
) {
    val files = remember(trackIds, tracksById, artworkManager) {
        trackIds.mapNotNull { id -> tracksById[id] }
            .distinctBy { artworkManager.albumFile(artworkManager.artistName(it), artworkManager.albumName(it)).absolutePath }
            .map { artworkManager.albumFile(artworkManager.artistName(it), artworkManager.albumName(it)) }
            .filter { it.exists() && it.length() > 0L }
            .take(4)
    }

    Surface(modifier = modifier, shape = RoundedCornerShape(12.dp), color = Color(0xFF1B3028)) {
        when (files.size) {
            0 -> Box(contentAlignment = Alignment.Center) {
                androidx.compose.material3.Icon(
                    imageVector = androidx.compose.material.icons.Icons.Default.QueueMusic,
                    contentDescription = null,
                    tint = Color(0xFF1ED760),
                    modifier = Modifier.size(30.dp)
                )
            }
            1 -> ArtworkImage(files[0], Modifier.fillMaxSize(), RoundedCornerShape(0.dp), "♫")
            2 -> Row(Modifier.fillMaxSize()) {
                ArtworkImage(files[0], Modifier.weight(1f).fillMaxHeight(), RoundedCornerShape(0.dp), "♫")
                ArtworkImage(files[1], Modifier.weight(1f).fillMaxHeight(), RoundedCornerShape(0.dp), "♫")
            }
            else -> Column(Modifier.fillMaxSize()) {
                Row(Modifier.weight(1f)) {
                    ArtworkImage(files[0], Modifier.weight(1f).fillMaxHeight(), RoundedCornerShape(0.dp), "♫")
                    ArtworkImage(files[1], Modifier.weight(1f).fillMaxHeight(), RoundedCornerShape(0.dp), "♫")
                }
                Row(Modifier.weight(1f)) {
                    ArtworkImage(files[2], Modifier.weight(1f).fillMaxHeight(), RoundedCornerShape(0.dp), "♫")
                    if (files.size > 3) ArtworkImage(files[3], Modifier.weight(1f).fillMaxHeight(), RoundedCornerShape(0.dp), "♫")
                    else Box(Modifier.weight(1f).fillMaxHeight().background(Color(0xFF1B3028)))
                }
            }
        }
    }
}


/** Separate, compact artwork cache and public catalogue lookup for audiobooks. */
class AudiobookArtworkManager(context: Context) {
    private val appContext = context.applicationContext
    private val root = File(context.filesDir, "audiobook_artwork").apply { mkdirs() }
    private val releaseDateFile = File(context.filesDir, "audiobook_volume_release_dates.json")
    private val releaseDates = mutableMapOf<String, String>().apply {
        try {
            val saved = JSONObject(releaseDateFile.readText())
            val keys = saved.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = saved.optString(key)
                if (value.matches(Regex("\\d{4}(-\\d{2}(-\\d{2})?)?"))) put(key, value)
            }
        } catch (_: Exception) { }
    }
    fun volumeReleaseDate(bookTitle: String, author: String, volumeTitle: String): String? {
        // The foreground UI and scan service use separate manager instances.
        // Reload the tiny date cache so sorting sees dates written by the service.
        try {
            val saved = JSONObject(releaseDateFile.readText())
            val refreshed = mutableMapOf<String, String>()
            val keys = saved.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val value = saved.optString(k)
                if (value.matches(Regex("\\d{4}(-\\d{2}(-\\d{2})?)?"))) refreshed[k] = value
            }
            releaseDates.clear()
            releaseDates.putAll(refreshed)
        } catch (_: Exception) { }
        return releaseDates[key(bookTitle + "|||" + author + "|||" + volumeTitle)]
    }

    private fun saveVolumeReleaseDates() {
        try {
            val json = JSONObject()
            releaseDates.forEach { (k, v) -> json.put(k, v) }
            val temp = File(releaseDateFile.parentFile, releaseDateFile.name + ".tmp")
            temp.writeText(json.toString())
            if (temp.length() > 0L) {
                if (releaseDateFile.exists()) releaseDateFile.delete()
                temp.renameTo(releaseDateFile)
            }
        } catch (_: Exception) { }
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    data class AudioSample(val id: String, val url: String, val title: String = "")
    data class Book(val title: String, val author: String, val volumeTitles: List<String> = emptyList(), val trackTitles: List<String> = emptyList(), val audioSamples: List<AudioSample> = emptyList(), val speechHints: List<String> = emptyList())
    data class Result(val added: Int, val skipped: Int)
    private data class CatalogHit(val title: String, val author: String, val series: String, val cover: String)

    fun bookFile(title: String, author: String): File =
        File(root, "${key(author + "|||" + title)}.webp")

    suspend fun fillMissing(
        books: List<Book>,
        forceRefresh: Boolean = false,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): Result = withContext(Dispatchers.IO) {
        val uniqueBooks = books.distinctBy { key(it.author + "|||" + it.title) }.filter { it.title.isNotBlank() }
        val total = uniqueBooks.size
        var completed = 0
        var added = 0
        var skipped = 0
        withContext(Dispatchers.Main) { onProgress(0, total) }
        val speechRecognizer = if (uniqueBooks.any { it.audioSamples.isNotEmpty() }) AudiobookSpeechRecognizer.open(appContext) else null
        try {
        for (book in uniqueBooks) {
            try {
                val target = bookFile(book.title, book.author)
                val cached = target.exists() && target.length() > 0L
                // Refresh existing covers as well: only a valid, equal-or-higher
                // resolution replacement is allowed to overwrite the current file.
                // Audiobooks are speech, not music. Do not send spoken recordings to
                // AcoustID (a music fingerprint catalogue). Instead, transcribe a short
                // local audio excerpt with the optional offline German Vosk model and use
                // recognized phrases only as additional catalogue-search evidence.
                var spokenText: String? = null
                if (speechRecognizer != null) {
                    for (sample in book.audioSamples) {
                        val recognized = speechRecognizer.transcribe(sample.url)
                        if (!recognized.isNullOrBlank() && recognized.length >= 12) {
                            spokenText = recognized
                            break
                        }
                    }
                }
                val enrichedBook = if (!spokenText.isNullOrBlank())
                    book.copy(speechHints = (book.speechHints + spokenText).distinct())
                else book
                val image = searchStorytel(enrichedBook) ?: searchBookBeat(enrichedBook)
                    ?: searchGoogleBooks(enrichedBook) ?: searchOpenLibrary(enrichedBook)
                if (image != null && saveSmallWebp(image, target, forceRefresh)) added++ else skipped++

                // Resolve a publication date for each volume, not just the parent
                // book. Keep compact date strings in a small persistent cache.
                for (volume in book.volumeTitles.distinctBy { normal(it) }.take(20)) {
                    val dateKey = key(book.title + "|||" + book.author + "|||" + volume)
                    if (!releaseDates.containsKey(dateKey)) {
                        val date = searchPublicationDate(volume, book.author)
                        if (!date.isNullOrBlank()) releaseDates[dateKey] = date
                    }
                }
            } finally {
                completed++
                // Update the audiobook cover-search progress after each book.
                withContext(Dispatchers.Main) { onProgress(completed, total) }
            }
        }
        } finally {
            speechRecognizer?.close()
        }
        saveVolumeReleaseDates()
        // Publish 100% only once every book lookup and cover write has returned.
        if (total > 0) withContext(Dispatchers.Main) { onProgress(completed, total) }
        Result(added, skipped)
    }



    // Google Books is a public catalogue search, not an Audible/BookBeat account scraper.

    // Folder names are often series names, while the actual book title is one
    // level below. Use volume-folder names and meaningful track names as evidence.
    private fun searchTitles(book: Book): List<String> =
        (book.volumeTitles + listOf(book.title) + book.trackTitles + book.speechHints)
            .map { cleanCandidateTitle(it) }
            .filter { it.isNotBlank() && it.any(Char::isLetter) && !isGenericTrackTitle(it) }
            .distinctBy { normal(it) }.take(14)

    private fun cleanCandidateTitle(raw: String): String = raw
        .replace(Regex("""(?i)\s*[\(\[\{（【]\s*(?:19|20)\d{2}\s*[\)\]\}）】]"""), "")
        .replace(Regex("""(?i)\.(mp3|m4a|m4b|aac|flac|ogg|opus|wav)$"""), "")
        .replace(Regex("""^\s*\d{1,3}[\s._-]+"""), "")
        .replace('_', ' ').trim()

    private fun isGenericTrackTitle(value: String): Boolean {
        val v = normal(value)
        return v.matches(Regex("""(track|titel|kapitel|chapter|folge|teil|cd|disc)\d{0,3}""")) ||
            v.matches(Regex("""(\d{1,3})""")) || v.length < 3
    }

    private fun candidateTitleScore(found: String, book: Book): Double {
        val folderScore = book.volumeTitles.maxOfOrNull { matchScore(found, it) } ?: 0.0
        val parentScore = matchScore(found, book.title)
        val trackScores = book.trackTitles.asSequence()
            .filterNot { isGenericTrackTitle(cleanCandidateTitle(it)) }
            .map { matchScore(found, cleanCandidateTitle(it)) }
            .filter { it >= 0.72 }
            .sortedDescending().take(3).toList()
        val speechEvidence = book.speechHints.maxOfOrNull { hint ->
            val normalizedHint = normal(hint)
            val normalizedTitle = normal(found)
            if (normalizedTitle.length >= 8 && normalizedHint.contains(normalizedTitle)) 0.84
            else matchScore(found, hint)
        } ?: 0.0
        // Folder and track evidence remains strongest; spoken title phrases are
        // corroborating evidence and cannot override an explicit conflicting author.
        val trackEvidence = if (trackScores.isEmpty()) 0.0 else
            trackScores.first() * 0.75 + (trackScores.drop(1).firstOrNull() ?: 0.0) * 0.25
        return maxOf(folderScore, parentScore * 0.82, trackEvidence * 0.90, speechEvidence)
    }

    private fun searchStorytel(book: Book): String? {
        for (title in searchTitles(book)) {
            val urls = listOf(
                "https://www.storytel.com/ch/search?query=" + enc(title),
                "https://www.storytel.com/de/search?query=" + enc(title),
                "https://www.storytel.de/search?query=" + enc(title),
                "https://www.storytel.com/search?query=" + enc(title),
                "https://www.storytel.com/api/search.action?q=" + enc(title)
            )
            for (url in urls) {
                val body = getBody(url) ?: continue
                val hit = bestCatalogHit(parseCatalogHits(body, "https://www.storytel.com"), book)
                if (hit != null) return hit
            }
        }
        return null
    }

    private fun searchBookBeat(book: Book): String? {
        for (title in searchTitles(book)) {
            val urls = listOf(
                "https://www.bookbeat.ch/search?q=" + enc(title),
                "https://www.bookbeat.com/ch/search?q=" + enc(title),
                "https://www.bookbeat.com/search?q=" + enc(title),
                "https://www.bookbeat.de/search?q=" + enc(title)
            )
            for (url in urls) {
                val body = getBody(url) ?: continue
                val hit = bestCatalogHit(parseCatalogHits(body, "https://www.bookbeat.ch"), book)
                if (hit != null) return hit
            }
        }
        return null
    }

    private fun bestCatalogHit(hits: List<CatalogHit>, book: Book): String? {
        var best: String? = null
        var bestScore = 0.0
        for (hit in hits) {
            if (!hit.cover.startsWith("https://")) continue
            val titleScore = candidateTitleScore(hit.title, book)
            val seriesScore = matchScore(hit.series, book.title)
            val volumeScore = book.volumeTitles.maxOfOrNull { matchScore(hit.title, it) } ?: 0.0
            val authorScore = if (book.author.isNotBlank() && hit.author.isNotBlank())
                matchScore(hit.author, book.author) else 0.0
            if (book.author.isNotBlank() && hit.author.isNotBlank() && authorScore < 0.62) continue
            val seriesEvidence = if (seriesScore >= 0.62 && volumeScore >= 0.68)
                seriesScore * 0.25 + volumeScore * 0.75 else 0.0
            val score = maxOf(titleScore, seriesEvidence)
            val adjusted = score + if (authorScore >= 0.75) 0.06 else 0.0
            if (adjusted >= 0.76 && adjusted > bestScore) {
                bestScore = adjusted
                best = hit.cover
            }
        }
        return best
    }

    private fun parseCatalogHits(body: String, baseUrl: String): List<CatalogHit> {
        val hits = ArrayList<CatalogHit>()
        fun parse(json: String) {
            try { collectCatalogHits(JSONObject(json), hits, 0, baseUrl) } catch (_: Exception) { }
        }
        parse(body)
        if (hits.isNotEmpty()) return hits.distinctBy { normal(it.title) + "|" + it.cover }
        val scripts = Regex("""(?is)<script[^>]*(?:id=["']__NEXT_DATA__["']|type=["']application/ld\+json["'])[^>]*>(.*?)</script>""")
        scripts.findAll(body).forEach { parse(it.groupValues[1].trim()) }
        return hits.distinctBy { normal(it.title) + "|" + it.cover }
    }

    private fun collectCatalogHits(value: Any?, hits: MutableList<CatalogHit>, depth: Int, baseUrl: String) {
        if (depth > 18) return
        when (value) {
            is JSONObject -> {
                val title = value.optString("title").ifBlank { value.optString("name") }
                val cover = catalogCover(value, baseUrl)
                if (title.isNotBlank() && cover.isNotBlank()) {
                    val author = value.optString("authorsAsString")
                        .ifBlank { value.optString("authorName") }
                        .ifBlank { value.optString("author") }
                        .ifBlank { catalogNames(value.opt("authors")) }
                    val series = value.optString("seriesName")
                        .ifBlank { value.optJSONObject("series")?.optString("name").orEmpty() }
                    hits.add(CatalogHit(title, author, series, cover))
                }
                val keys = value.keys()
                while (keys.hasNext()) {
                    val child = value.opt(keys.next())
                    if (child is JSONObject || child is org.json.JSONArray)
                        collectCatalogHits(child, hits, depth + 1, baseUrl)
                }
            }
            is org.json.JSONArray -> for (i in 0 until value.length())
                collectCatalogHits(value.opt(i), hits, depth + 1, baseUrl)
        }
    }

    private fun catalogNames(value: Any?): String = when (value) {
        is String -> value
        is JSONObject -> value.optString("name")
        is org.json.JSONArray -> (0 until value.length()).mapNotNull { i ->
            val item = value.opt(i)
            when (item) {
                is String -> item
                is JSONObject -> item.optString("name").takeIf { it.isNotBlank() }
                else -> null
            }
        }.joinToString(" ")
        else -> ""
    }

    private fun catalogCover(item: JSONObject, baseUrl: String): String {
        for (name in listOf("largeCover", "coverUrl", "coverURL", "imageUrl", "imageURL", "coverImageUrl", "thumbnail", "image")) {
            val raw = when (val value = item.opt(name)) {
                is String -> value
                is JSONObject -> value.optString("url").ifBlank { value.optString("src") }
                else -> ""
            }
            normalizeCatalogUrl(raw, baseUrl).takeIf { it.isNotBlank() }?.let { return it }
        }
        val cover = item.opt("cover")
        if (cover is String) return normalizeCatalogUrl(cover, baseUrl)
        if (cover is JSONObject) {
            val sizes = cover.optJSONArray("sizes")
            if (sizes != null) {
                var bestUrl = ""
                var bestWidth = -1
                for (i in 0 until sizes.length()) {
                    val size = sizes.optJSONObject(i) ?: continue
                    val url = normalizeCatalogUrl(size.optString("url"), baseUrl)
                    val width = size.optInt("width")
                    if (url.isNotBlank() && width >= bestWidth) { bestWidth = width; bestUrl = url }
                }
                if (bestUrl.isNotBlank()) return bestUrl
            }
            return normalizeCatalogUrl(cover.optString("url").ifBlank { cover.optString("src") }, baseUrl)
        }
        return ""
    }

    private fun normalizeCatalogUrl(raw: String, baseUrl: String): String = when {
        raw.startsWith("https://") -> raw
        raw.startsWith("//") -> "https:" + raw
        raw.startsWith("/") -> baseUrl.trimEnd('/') + raw
        else -> ""
    }

    private fun getBody(url: String): String? = try {
        val request = Request.Builder().url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36")
            .header("Accept", "text/html,application/json,application/xhtml+xml")
            .header("Accept-Language", "de-CH,de;q=0.9,en;q=0.7").build()
        http.newCall(request).execute().use { response ->
            if (response.isSuccessful) response.body?.string() else null
        }
    } catch (_: Exception) { null }

    private fun searchPublicationDate(volumeTitle: String, author: String): String? {
        val queries = listOf(
            "intitle:$volumeTitle" + if (author.isNotBlank()) " inauthor:$author" else "",
            volumeTitle
        ).distinct()
        for (query in queries) {
            val json = getJson("https://www.googleapis.com/books/v1/volumes?q=" + enc(query) + "&maxResults=20") ?: continue
            val items = json.optJSONArray("items") ?: continue
            var bestDate: String? = null
            var bestScore = 0.0
            for (i in 0 until items.length()) {
                val info = items.optJSONObject(i)?.optJSONObject("volumeInfo") ?: continue
                val titleScore = matchScore(info.optString("title"), volumeTitle)
                if (titleScore < 0.76) continue
                val authors = info.optJSONArray("authors")
                val authorScore = if (author.isBlank()) 0.0 else
                    (0 until (authors?.length() ?: 0)).maxOfOrNull { matchScore(authors!!.optString(it), author) } ?: 0.0
                if (author.isNotBlank() && authorScore < 0.72) continue
                val raw = info.optString("publishedDate")
                val date = Regex("\\d{4}(?:-\\d{2}(?:-\\d{2})?)?").find(raw)?.value ?: continue
                val score = titleScore + if (author.isBlank()) 0.0 else authorScore * 0.25
                if (score > bestScore) { bestScore = score; bestDate = date }
            }
            if (bestDate != null) return bestDate
        }
        return null
    }

    private fun searchGoogleBooks(book: Book): String? {
        val titleCandidates = searchTitles(book).take(10)
        val queries = (titleCandidates.map { title ->
            "intitle:$title" + if (book.author.isNotBlank()) " inauthor:${book.author}" else ""
        } + titleCandidates).distinct().take(20)
        for (query in queries) {
            val json = getJson("https://www.googleapis.com/books/v1/volumes?q=" + enc(query) + "&maxResults=20")
                ?: continue
            val items = json.optJSONArray("items") ?: continue
            var bestUrl: String? = null
            var bestScore = 0.0
            for (i in 0 until items.length()) {
                val info = items.optJSONObject(i)?.optJSONObject("volumeInfo") ?: continue
                val titleScore = candidateTitleScore(info.optString("title"), book)
                if (titleScore < 0.76) continue
                val authors = info.optJSONArray("authors")
                val authorScore = if (book.author.isBlank()) 0.0 else
                    (0 until (authors?.length() ?: 0)).maxOfOrNull { matchScore(authors!!.optString(it), book.author) } ?: 0.0
                if (book.author.isNotBlank() && authorScore < 0.72) continue
                val links = info.optJSONObject("imageLinks") ?: continue
                val url = links.optString("thumbnail").ifBlank { links.optString("smallThumbnail") }
                    .replace("http://", "https://")
                val adjusted = titleScore + if (authorScore >= 0.78) 0.06 else 0.0
                if (url.startsWith("https://") && adjusted > bestScore) {
                    bestScore = adjusted
                    bestUrl = url
                }
            }
            if (bestUrl != null) return bestUrl
        }
        return null
    }

    private fun searchOpenLibrary(book: Book): String? {
        val candidates = searchTitles(book).take(10)
        var bestCover: String? = null
        var bestScore = 0.0
        for (candidate in candidates) {
        val query = "https://openlibrary.org/search.json?title=" + enc(candidate) + "&limit=30"
        val json = getJson(query) ?: continue
        val docs = json.optJSONArray("docs") ?: continue
        for (i in 0 until docs.length()) {
            val doc = docs.optJSONObject(i) ?: continue
            val titleScore = candidateTitleScore(doc.optString("title"), book)
            if (titleScore < 0.76) continue
            val authors = doc.optJSONArray("author_name")
            val authorScore = if (book.author.isBlank()) 0.0 else
                (0 until (authors?.length() ?: 0)).maxOfOrNull { matchScore(authors!!.optString(it), book.author) } ?: 0.0
            if (book.author.isNotBlank() && authorScore < 0.72) continue
            val coverId = doc.optInt("cover_i", 0)
            val adjusted = titleScore + if (authorScore >= 0.78) 0.06 else 0.0
            if (coverId > 0 && adjusted > bestScore) {
                bestScore = adjusted
                bestCover = "https://covers.openlibrary.org/b/id/$coverId-M.jpg"
            }
        }
        }
        return bestCover
    }

    private fun getJson(url: String): JSONObject? = try {
        val request = Request.Builder().url(url).header("User-Agent", "CloudMusic/0.4 (audiobook artwork)").build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null else JSONObject(response.body?.string().orEmpty())
        }
    } catch (_: Exception) { null }

    private fun saveSmallWebp(url: String, target: File, forceReplace: Boolean = false): Boolean {
        var decoded: Bitmap? = null
        var scaled: Bitmap? = null
        val temp = File(target.parentFile, target.name + ".tmp")
        return try {
            val request = Request.Builder().url(url).header("User-Agent", "CloudMusic/0.4").build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return false
                val body = response.body ?: return false
                if (body.contentLength() > 20L * 1024L * 1024L) return false
                val bytes = body.bytes()
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
                val options = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return false
                val source = decoded!!
                // Never replace an existing cover with a lower-resolution download.
                if (!forceReplace && target.isFile && target.length() > 0L) {
                    val existingBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(target.absolutePath, existingBounds)
                    val existingMax = maxOf(existingBounds.outWidth, existingBounds.outHeight)
                    val incomingMax = maxOf(bounds.outWidth, bounds.outHeight)
                    if (existingMax > 0 && incomingMax <= existingMax) return false
                }
                val scale = minOf(1f, 1600f / maxOf(source.width, source.height).toFloat())
                val width = (source.width * scale).toInt().coerceAtLeast(1)
                val height = (source.height * scale).toInt().coerceAtLeast(1)
                scaled = if (width == source.width && height == source.height) source
                    else Bitmap.createScaledBitmap(source, width, height, true)
                target.parentFile?.mkdirs()
                temp.outputStream().use { out ->
                    @Suppress("DEPRECATION")
                    scaled!!.compress(Bitmap.CompressFormat.WEBP, 94, out)
                }
                if (temp.length() <= 0L) return false
                // Replace only after a complete, valid new image is on disk.
                val backup = File(target.parentFile, target.name + ".bak")
                if (backup.exists()) backup.delete()
                val hadTarget = target.exists()
                if (hadTarget && !target.renameTo(backup)) return false
                if (temp.renameTo(target)) {
                    if (backup.exists()) backup.delete()
                    true
                } else {
                    if (hadTarget && backup.exists()) backup.renameTo(target)
                    false
                }
            }
        } catch (_: Exception) {
            false
        } catch (_: OutOfMemoryError) {
            false
        } finally {
            if (scaled != null && scaled !== decoded) scaled?.recycle()
            decoded?.recycle()
            if (temp.exists()) temp.delete()
        }
    }

    private fun key(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.trim().lowercase().toByteArray()).take(12).joinToString("") { "%02x".format(it) }
    private fun normal(value: String): String = value.trim().lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
    private fun matchScore(left: String, right: String): Double {
        // Ignore a release year appended in brackets to a folder/album title,
        // e.g. "Greatest Hits (2014)" versus "Greatest Hits".
        fun withoutBracketedYear(value: String): String = value.replace(
            Regex("""\s*[\(\[\{（【]\s*(?:19|20)\d{2}\s*[\)\]\}）】]"""),
            ""
        )
        val x = normal(withoutBracketedYear(left))
        val y = normal(withoutBracketedYear(right))
        if (x.isBlank() || y.isBlank()) return 0.0
        if (x == y) return 1.0
        if (x.startsWith(y) || y.startsWith(x) || x.contains(y) || y.contains(x)) {
            return minOf(x.length, y.length).toDouble() / maxOf(x.length, y.length)
        }
        val previous = IntArray(y.length + 1) { it }
        for (i in x.indices) {
            var diagonal = previous[0]
            previous[0] = i + 1
            for (j in y.indices) {
                val above = previous[j + 1]
                previous[j + 1] = minOf(previous[j + 1] + 1, previous[j] + 1, diagonal + if (x[i] == y[j]) 0 else 1)
                diagonal = above
            }
        }
        return 1.0 - previous[y.length].toDouble() / maxOf(x.length, y.length)
    }
    private fun enc(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")
}
