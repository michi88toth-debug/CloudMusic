package ch.cloudmusic.app

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * AcoustID lookup transport. Accepts a completed Chromaprint fingerprint
 * and returns the service response for release matching.
 */
class AcoustIdClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    fun isConfigured(): Boolean = BuildConfig.ACOUSTID_APP_KEY.isNotBlank()

    fun lookup(fingerprint: String, durationSeconds: Int): JSONObject? {
        val key = BuildConfig.ACOUSTID_APP_KEY
        if (key.isBlank() || fingerprint.isBlank() || durationSeconds <= 0) return null
        val url = "https://api.acoustid.org/v2/lookup".toHttpUrl().newBuilder()
            .addQueryParameter("client", key)
            .addQueryParameter("duration", durationSeconds.toString())
            .addQueryParameter("fingerprint", fingerprint)
            .addQueryParameter("meta", "recordings+releasegroups+releases+tracks")
            .build()
        val request = Request.Builder().url(url)
            .header("User-Agent", "Tothify/0.4 (Android artwork identification)")
            .get().build()
        return http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val json = JSONObject(response.body?.string().orEmpty())
            if (json.optString("status") == "ok") json else null
        }
    }
}
