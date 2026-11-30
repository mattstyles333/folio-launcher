package com.folio.launcher.update

import com.folio.launcher.hermes.HermesLive
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The two requests the updater ever makes (contract 2): GitHub's `releases/latest` for the one
 * repository whose release page Folio already knows, and that release's `folio-<version>.apk`.
 * Nothing else is a URL here: the repository is read off [HermesLive.RELEASES_URL] so the owner
 * and name have one spelling, and the APK URL comes only from the latest release's own assets.
 * https only; the download's redirects are followed by hand and only to https. Every failure is a
 * value; nothing throws out of here but cancellation.
 */
internal class ReleasesClient {

    suspend fun latest(): Latest = withContext(Dispatchers.IO) {
        try {
            currentCoroutineContext().ensureActive()
            val conn = (URL(API_LATEST).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_MS
                readTimeout = READ_MS
                requestMethod = "GET"
                // GitHub's API answers directly; a redirect is not a release.
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            try {
                val status = conn.responseCode
                if (status != 200) return@withContext Latest.Failed(status, "http")
                val body = readCapped(conn) ?: return@withContext Latest.Failed(status, "body_too_large")
                val release = try {
                    json.decodeFromString<ReleaseDto>(body)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    return@withContext Latest.Failed(status, "json")
                }
                val tag = release.tagName.trim()
                if (tag.isEmpty()) return@withContext Latest.Failed(status, "no_tag")
                Latest.Found(
                    tag = tag,
                    assets = release.assets.mapNotNull { asset ->
                        if (asset.name.isBlank() || asset.url.isBlank() || asset.size <= 0) {
                            null
                        } else {
                            ReleaseAsset(asset.name, asset.size, asset.url, asset.digest.orEmpty())
                        }
                    },
                )
            } finally {
                conn.disconnect()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Latest.Failed(0, e.javaClass.simpleName.ifEmpty { "io" })
        }
    }

    /**
     * Stream [url] to [dest], refusing more than the release declared or 60 MB, whichever is
     * smaller. Redirects are followed by hand and only to https hosts; the file is written whole or
     * the outcome is a failure (the caller deletes it). Cancellation checks between chunks.
     */
    suspend fun download(url: String, declaredSize: Long, dest: File): Download = withContext(Dispatchers.IO) {
        if (declaredSize <= 0L || declaredSize > MAX_APK_BYTES) return@withContext Download.Failed("size")
        try {
            val open = when (val opened = openFollowingRedirects(url)) {
                is Open.Failed -> return@withContext Download.Failed(opened.type)
                is Open.Ok -> opened.connection
            }
            var total = 0L
            try {
                open.inputStream.use { input ->
                    dest.outputStream().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > declaredSize || total > MAX_APK_BYTES) {
                                return@withContext Download.Failed("size")
                            }
                            out.write(buffer, 0, read)
                        }
                    }
                }
            } finally {
                open.disconnect()
            }
            if (total != declaredSize) return@withContext Download.Failed("size")
            Download.Ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Download.Failed(e.javaClass.simpleName.ifEmpty { "io" })
        }
    }

    /** The asset URL and every hop it makes must be https; a 200 hands back the open connection. */
    private suspend fun openFollowingRedirects(url: String): Open {
        var current = url
        var hops = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!current.startsWith("https://", ignoreCase = true)) return Open.Failed("scheme")
            if (hops > MAX_REDIRECTS) return Open.Failed("redirect")
            val next = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = DOWNLOAD_CONNECT_MS
                readTimeout = DOWNLOAD_READ_MS
                requestMethod = "GET"
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val status = next.responseCode
            if (status in 300..399) {
                val location = next.getHeaderField("Location")
                next.disconnect()
                if (location.isNullOrBlank()) return Open.Failed("redirect")
                current = URL(URL(current), location).toString()
                hops++
                continue
            }
            if (status != 200) {
                next.disconnect()
                return Open.Failed("http_$status")
            }
            return Open.Ok(next)
        }
    }

    /** A body past [MAX_JSON_BYTES] isn't a release; null. */
    private fun readCapped(conn: HttpURLConnection): String? {
        val out = ByteArrayOutputStream()
        conn.inputStream.use { stream ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > MAX_JSON_BYTES) return null
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    companion object {
        private const val USER_AGENT = "Folio"
        private const val CONNECT_MS = 4_000
        private const val READ_MS = 6_000
        private const val DOWNLOAD_CONNECT_MS = 10_000
        private const val DOWNLOAD_READ_MS = 30_000
        private const val MAX_REDIRECTS = 5
        private const val MAX_JSON_BYTES = 1_048_576
        const val MAX_APK_BYTES = 60L * 1024 * 1024

        /** "https://github.com/mattstyles333/folio-launcher/releases" -> "mattstyles333/folio-launcher". */
        private val REPO: String = HermesLive.RELEASES_URL
            .removePrefix("https://github.com/")
            .removeSuffix("/releases")

        /** The one API URL (contract 2). */
        private val API_LATEST = "https://api.github.com/repos/$REPO/releases/latest"
    }
}

internal sealed interface Latest {
    data class Found(val tag: String, val assets: List<ReleaseAsset>) : Latest
    data class Failed(val httpStatus: Int, val type: String) : Latest
}

internal data class ReleaseAsset(val name: String, val size: Long, val url: String, val digest: String)

internal sealed interface Download {
    data object Ok : Download
    data class Failed(val type: String) : Download
}

private sealed interface Open {
    class Ok(val connection: HttpURLConnection) : Open
    data class Failed(val type: String) : Open
}

@Serializable
private data class ReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    val assets: List<AssetDto> = emptyList(),
)

@Serializable
private data class AssetDto(
    val name: String = "",
    val size: Long = 0,
    @SerialName("browser_download_url") val url: String = "",
    val digest: String? = null,
)

private val json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
}
