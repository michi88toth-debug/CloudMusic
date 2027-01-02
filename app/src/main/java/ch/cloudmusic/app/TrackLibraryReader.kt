package ch.cloudmusic.app

import android.content.Context
import android.util.JsonReader
import java.io.File
import java.io.InputStreamReader

/**
 * Reads library metadata as a stream. Expiring OneDrive download URLs are
 * deliberately not retained: they are long, short-lived strings which
 * needlessly inflate the heap. Playback resolves a fresh URL from the stable
 * Drive item ID when needed.
 */
internal fun readTrackLibrary(context: Context, fileName: String): List<CloudTrack> {
    val file: File = context.getFileStreamPath(fileName)
    if (!file.isFile) return emptyList()

    val result = ArrayList<CloudTrack>()
    file.inputStream().buffered().use { input ->
        JsonReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
            reader.isLenient = false
            reader.beginArray()
            while (reader.hasNext()) {
                var id = ""
                var name = ""
                var artist = ""
                var album = ""
                var title = ""
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "id" -> id = reader.nextString()
                        "name" -> name = reader.nextString()
                        // Older library files contain this field. Consume it,
                        // but never keep the expiring URL in the in-memory model.
                        "url" -> reader.skipValue()
                        "artist" -> artist = reader.nextString()
                        "album" -> album = reader.nextString()
                        "title" -> title = reader.nextString()
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                if (id.isNotBlank() && name.isNotBlank()) {
                    result.add(CloudTrack(
                        id = id,
                        name = name,
                        streamUrl = "https://graph.microsoft.com/v1.0/me/drive/items/$id/content",
                        artist = artist,
                        album = album,
                        title = title
                    ))
                }
            }
            reader.endArray()
        }
    }
    return result
}
