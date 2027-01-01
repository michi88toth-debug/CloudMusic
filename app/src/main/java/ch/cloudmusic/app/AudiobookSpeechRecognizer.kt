package ch.cloudmusic.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Small, on-device speech-to-text helper for audiobook intros.
 * The German model is downloaded once and remains local; audio is never uploaded.
 */
internal class AudiobookSpeechRecognizer private constructor(
    private val model: Model
) : AutoCloseable {

    suspend fun transcribe(url: String): String? = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext null
        val recognizer = try { Recognizer(model, TARGET_RATE.toFloat()) } catch (_: Exception) { return@withContext null }
        try {
            decodeAndRecognize(url, recognizer)
        } finally {
            try { recognizer.close() } catch (_: Exception) { }
        }
    }

    private fun decodeAndRecognize(url: String, recognizer: Recognizer): String? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(url)
            var format: MediaFormat? = null
            var trackIndex = -1
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                if (candidate.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")) {
                    trackIndex = i
                    format = candidate
                    break
                }
            }
            if (trackIndex < 0 || format == null) return null
            val sourceRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            if (sourceRate <= 0 || channels <= 0) return null
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var frameCursor = 0L
            var lastTargetFrame = -1L
            var decodedFrames = 0L
            val maxFrames = TARGET_RATE.toLong() * MAX_SECONDS
            while (!outputDone && decodedFrames < maxFrames) {
                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val input = codec.getInputBuffer(inputIndex) ?: return null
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
                        val buffer = codec.getOutputBuffer(outputIndex)
                        if (buffer != null) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val samples = buffer.slice().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val frames = samples.remaining() / channels
                            val mono = ArrayList<Short>()
                            for (frame in 0 until frames) {
                                val targetFrame = (frameCursor * TARGET_RATE) / sourceRate
                                if (targetFrame > lastTargetFrame && decodedFrames < maxFrames) {
                                    var sum = 0
                                    for (channel in 0 until channels) sum += samples.get(frame * channels + channel).toInt()
                                    mono.add((sum / channels).toShort())
                                    lastTargetFrame = targetFrame
                                    decodedFrames++
                                }
                                frameCursor++
                                if (decodedFrames >= maxFrames) break
                            }
                            if (mono.isNotEmpty()) {
                                val chunk = ShortArray(mono.size) { mono[it] }
                                recognizer.acceptWaveForm(chunk, chunk.size)
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                }
            }
            if (decodedFrames < TARGET_RATE * 4L) return null
            val transcript = JSONObject(recognizer.finalResult).optString("text").trim()
            return transcript.takeIf { it.length >= 12 }
        } catch (_: Exception) {
            return null
        } finally {
            try { codec?.stop() } catch (_: Exception) { }
            try { codec?.release() } catch (_: Exception) { }
            extractor.release()
        }
    }

    override fun close() {
        try { model.close() } catch (_: Exception) { }
    }

    companion object {
        private const val TARGET_RATE = 16000
        private const val MAX_SECONDS = 20
        private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-de-0.15.zip"
        private val http = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .callTimeout(240, TimeUnit.SECONDS)
            .build()

        suspend fun open(context: Context): AudiobookSpeechRecognizer? = withContext(Dispatchers.IO) {
            try {
                val modelDir = File(context.filesDir, "speech/vosk-model-small-de-0.15")
                val marker = File(modelDir, ".ready")
                if (!marker.isFile) {
                    modelDir.deleteRecursively()
                    val parent = modelDir.parentFile ?: return@withContext null
                    parent.mkdirs()
                    val archive = File(parent, "vosk-model-small-de-0.15.zip.tmp")
                    val request = Request.Builder().url(MODEL_URL).header("User-Agent", "Tothify/0.4").build()
                    http.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) return@withContext null
                        val body = response.body ?: return@withContext null
                        body.byteStream().use { input -> archive.outputStream().use { output -> input.copyTo(output) } }
                    }
                    if (!archive.isFile || archive.length() < 10_000_000L) {
                        archive.delete()
                        return@withContext null
                    }
                    modelDir.mkdirs()
                    ZipInputStream(archive.inputStream().buffered()).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            val relative = entry.name.substringAfter('/', "")
                            if (relative.isBlank()) {
                                zip.closeEntry()
                                continue
                            }
                            val out = File(modelDir, relative)
                            if (!out.canonicalPath.startsWith(modelDir.canonicalPath + File.separator)) {
                                archive.delete()
                                modelDir.deleteRecursively()
                                return@withContext null
                            }
                            if (entry.isDirectory) out.mkdirs() else {
                                out.parentFile?.mkdirs()
                                out.outputStream().use { stream -> zip.copyTo(stream) }
                            }
                            zip.closeEntry()
                        }
                    }
                    archive.delete()
                    if (!File(modelDir, "am/final.mdl").isFile || !File(modelDir, "conf/model.conf").isFile) {
                        modelDir.deleteRecursively()
                        return@withContext null
                    }
                    marker.writeText("ok")
                }
                AudiobookSpeechRecognizer(Model(modelDir.absolutePath))
            } catch (_: Exception) {
                null
            }
        }
    }
}
