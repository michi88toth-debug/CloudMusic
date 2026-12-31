package ch.cloudmusic.app

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.max

internal object ChromaprintBridge {
    init { System.loadLibrary("tothify_fingerprint") }
    external fun nativeFingerprint(pcm: ShortArray, sampleRate: Int, channels: Int): String?
}

internal object AndroidAudioFingerprinter {
    private const val TARGET_RATE = 11025
    private const val MAX_SECONDS = 60

    suspend fun fingerprint(url: String): Pair<String, Int>? = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext null
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(url)
            var format: MediaFormat? = null
            var trackIndex = -1
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                val mime = candidate.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) { trackIndex = i; format = candidate; break }
            }
            if (trackIndex < 0 || format == null) return@withContext null
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return@withContext null
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val sourceRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val sourceChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            if (sourceRate <= 0 || sourceChannels <= 0) return@withContext null
            val output = ShortArray(TARGET_RATE * MAX_SECONDS)
            var written = 0
            var inputDone = false
            var outputDone = false
            var frameCursor = 0L
            var lastTargetFrame = -1L
            while (!outputDone && written < output.size) {
                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val input = codec.getInputBuffer(inputIndex)!!
                        val size = extractor.readSampleData(input, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outputIndex = codec.dequeueOutputBuffer(info, 10_000)
                if (outputIndex >= 0) {
                    if (info.size > 0) {
                        val buffer = codec.getOutputBuffer(outputIndex)!!
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val data = buffer.slice().order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        val samples = data.asShortBuffer()
                        val frames = samples.remaining() / sourceChannels
                        for (frame in 0 until frames) {
                            val targetFrame = (frameCursor * TARGET_RATE) / sourceRate
                            if (targetFrame > lastTargetFrame && written < output.size) {
                                var sum = 0
                                for (channel in 0 until sourceChannels) sum += samples.get(frame * sourceChannels + channel).toInt()
                                output[written++] = (sum / sourceChannels).toShort()
                                lastTargetFrame = targetFrame
                            }
                            frameCursor++
                            if (written >= output.size) break
                        }
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val decoded = codec.outputFormat
                    // Most Android decoders output signed 16-bit PCM. Refuse unexpected PCM layouts.
                    if (decoded.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        decoded.getInteger(MediaFormat.KEY_PCM_ENCODING) != android.media.AudioFormat.ENCODING_PCM_16BIT) {
                        return@withContext null
                    }
                }
            }
            if (written < TARGET_RATE * 8) return@withContext null
            val pcm = output.copyOf(written)
            val fp = ChromaprintBridge.nativeFingerprint(pcm, TARGET_RATE, 1) ?: return@withContext null
            fp to (written / TARGET_RATE)
        } catch (_: Exception) {
            null
        } finally {
            try { codec?.stop() } catch (_: Exception) { }
            try { codec?.release() } catch (_: Exception) { }
            extractor.release()
        }
    }
}

internal object AcoustIdArtworkResolver {
    private val client = AcoustIdClient()
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS).build()
    @Volatile private var lastRequestAt = 0L

    suspend fun resolve(
        context: Context, trackId: String, streamUrl: String, artist: String, album: String,
        albumVariants: List<String>, artistVariants: List<String>
    ): Pair<String, String>? = withContext(Dispatchers.IO) {
        if (!client.isConfigured()) return@withContext null
        val prefs = context.getSharedPreferences("acoustid_artwork_cache", Context.MODE_PRIVATE)
        val cacheKey = trackId.ifBlank { artist + "|||" + album }
        val cached = prefs.getString(cacheKey, null)
        if (cached != null) { try { val saved = JSONObject(cached); val url = saved.optString("url"); val title = saved.optString("title"); if (url.startsWith("https://") && title.isNotBlank()) return@withContext url to title } catch (_: Exception) { } }
        val fingerprint = AndroidAudioFingerprinter.fingerprint(streamUrl) ?: return@withContext null
        try {
            synchronized(this) {
                val wait = 350L - (System.currentTimeMillis() - lastRequestAt)
                if (wait > 0) Thread.sleep(wait)
                lastRequestAt = System.currentTimeMillis()
            }
            val response = client.lookup(fingerprint.first, fingerprint.second) ?: return@withContext null
            val results = response.optJSONArray("results") ?: return@withContext null
            var bestScore = 0.0
            var bestUrl: String? = null
            var bestReleaseTitle: String? = null
            for (i in 0 until results.length()) {
                val result = results.optJSONObject(i) ?: continue
                val score = result.optDouble("score", 0.0)
                if (score < 0.78 || score < bestScore) continue
                val recordings = result.optJSONArray("recordings") ?: continue
                for (j in 0 until recordings.length()) {
                    val recording = recordings.optJSONObject(j) ?: continue
                    val releases = recording.optJSONArray("releases")
                    if (releases != null) for (k in 0 until releases.length()) {
                        val release = releases.optJSONObject(k) ?: continue
                        val title = release.optString("title")
                        val titleScore = albumVariants.maxOfOrNull { simpleScore(title, it) } ?: simpleScore(title, album)
                        if (titleScore < 0.62) continue
                        var releaseId = release.optString("id")
                        val groupId = release.optJSONObject("release-group")?.optString("id").orEmpty()
                        val image = resolveCover(releaseId, groupId, albumVariants) ?: continue
                        if (score * 0.75 + titleScore * 0.25 > bestScore) {
                            bestScore = score * 0.75 + titleScore * 0.25
                            bestUrl = image
                            bestReleaseTitle = title
                        }
                    }
                    // Some AcoustID responses expose release groups separately from releases.
                    val groups = recording.optJSONArray("releasegroups")
                    if (groups != null) for (k in 0 until groups.length()) {
                        val group = groups.optJSONObject(k) ?: continue
                        val title = group.optString("title")
                        val titleScore = albumVariants.maxOfOrNull { simpleScore(title, it) } ?: simpleScore(title, album)
                        if (titleScore < 0.62) continue
                        val groupId = group.optString("id")
                        val image = resolveCover("", groupId, albumVariants) ?: continue
                        if (score * 0.75 + titleScore * 0.25 > bestScore) {
                            bestScore = score * 0.75 + titleScore * 0.25
                            bestUrl = image
                        }
                    }
                }
            }
            if (bestUrl != null && bestReleaseTitle != null) { prefs.edit().putString(cacheKey, JSONObject().put("url", bestUrl).put("title", bestReleaseTitle).toString()).apply(); bestUrl!! to bestReleaseTitle!! } else null
        } catch (_: Exception) { null }
    }

    /**
     * Identifies an album from several independent tracks. A release is accepted
     * only when multiple tracks independently point to the same normalized release
     * title; this prevents a shared single from deciding the album artwork alone.
     */
    suspend fun resolveAlbum(
        context: Context,
        tracks: List<CloudTrack>,
        artist: String,
        album: String,
        albumVariants: List<String>,
        artistVariants: List<String>
    ): Pair<String, String>? = withContext(Dispatchers.IO) {
        val candidates = tracks.asSequence()
            .filter { it.streamUrl.isNotBlank() }
            .distinctBy { it.title.ifBlank { it.name } .lowercase().trim() }
            .take(5)
            .toList()
        if (candidates.isEmpty()) return@withContext null
        val matches = mutableListOf<Pair<String, String>>()
        for (track in candidates) {
            val match = resolve(
                context, track.id, track.streamUrl, artist, album,
                albumVariants, artistVariants
            ) ?: continue
            matches += match
        }
        if (matches.isEmpty()) return@withContext null
        fun normalized(value: String): String =
            value.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
        val grouped = matches.groupBy { normalized(it.second) }
            .filterKeys { it.isNotBlank() }
        val winner = grouped.values.maxByOrNull { it.size } ?: return@withContext null
        // With multiple local tracks, require agreement from at least two.
        // A one-track album remains eligible when it genuinely has only one track.
        if (candidates.size > 1 && winner.size < 2) return@withContext null
        winner.first()
    }

    private fun resolveCover(releaseIdRaw: String, groupId: String, albumVariants: List<String>): String? {
        var releaseId = releaseIdRaw
        if (groupId.isNotBlank()) {
            val mbRelease = musicBrainzRelease(groupId, albumVariants)
            if (mbRelease.isNotBlank()) releaseId = mbRelease
        }
        if (releaseId.isNotBlank()) cover("https://coverartarchive.org/release/$releaseId/front-500")?.let { return it }
        if (groupId.isNotBlank()) cover("https://coverartarchive.org/release-group/$groupId/front-500")?.let { return it }
        return null
    }

    private fun musicBrainzRelease(groupId: String, albumVariants: List<String>): String {
        return try {
            val url = "https://musicbrainz.org/ws/2/release-group/$groupId?inc=releases&fmt=json"
            val request = Request.Builder().url(url)
                .header("User-Agent", "Tothify/0.4 (Android artwork; contact: support@tothify.app)")
                .get().build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use ""
                val json = JSONObject(response.body?.string().orEmpty())
                val title = json.optString("title")
                val titleScore = albumVariants.maxOfOrNull { simpleScore(title, it) } ?: 0.0
                if (titleScore < 0.68) return@use ""
                val releases = json.optJSONArray("releases") ?: return@use ""
                var bestId = ""
                var bestScore = -1
                for (i in 0 until releases.length()) {
                    val item = releases.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    val score = when (item.optString("status").lowercase()) {
                        "official" -> 3
                        "promotion" -> 2
                        else -> 1
                    }
                    if (id.isNotBlank() && score > bestScore) {
                        bestId = id
                        bestScore = score
                    }
                }
                bestId
            }
        } catch (_: Exception) { "" }
    }

    private fun cover(url: String): String? = try {
        val request = Request.Builder().url(url).header("User-Agent", "Tothify/0.4 (Android artwork)").head().build()
        http.newCall(request).execute().use { if (it.isSuccessful) url else null }
    } catch (_: Exception) { null }

    private fun simpleScore(a: String, b: String): Double {
        fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
        val x = norm(a); val y = norm(b)
        if (x.isBlank() || y.isBlank()) return 0.0
        if (x == y) return 1.0
        if (x.contains(y) || y.contains(x)) return minOf(x.length, y.length).toDouble() / maxOf(x.length, y.length)
        return 0.0
    }
}
