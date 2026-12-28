package com.patbaumgartner.android.myapps.data.github

import com.patbaumgartner.android.myapps.domain.github.ReleaseParser
import com.patbaumgartner.android.myapps.domain.model.Channel
import com.patbaumgartner.android.myapps.domain.model.GhAsset
import com.patbaumgartner.android.myapps.domain.model.GhRelease
import com.patbaumgartner.android.myapps.domain.model.GhRepo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption

sealed interface GitHubResult<out T> {
    data class Ok<T>(val value: T, val etag: String?) : GitHubResult<T>
    data class NotModified<T>(val cachedBody: String) : GitHubResult<T>
    data class HttpError<T>(val code: Int, val rateLimited: Boolean) : GitHubResult<T>
    data class NetworkError<T>(val message: String) : GitHubResult<T>
}

class RateLimitedException : IOException("GitHub API rate limit exceeded")
class NotFoundException(val path: String) : IOException("404 for $path")

/**
 * Unauthenticated GitHub REST API client (60 requests/hour per IP). No tokens are stored
 * or sent. GETs are ETag-cached through [etagStore]; downloads stream to a file.
 */
class GitHubClient(
    private val etagStore: EtagStore,
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 20_000,
    private val validateHost: Boolean = true,
    private val connectionFactory: (String) -> HttpURLConnection = {
        URL(it).openConnection() as HttpURLConnection
    },
) {
    interface EtagStore {
        fun etagFor(path: String): String?
        fun save(path: String, etag: String?, body: String)
        fun cachedBody(path: String): String?
    }

    fun listRepos(owner: String): GitHubResult<List<GhRepo>> =
        getJson("/users/$owner/repos?per_page=100", "repos") { body ->
            JSONArray(body).let { array ->
                List(array.length()) { i ->
                    val o = array.getJSONObject(i)
                    GhRepo(
                        name = o.getString("name"),
                        description = o.optString("description").ifBlank { null },
                        htmlUrl = o.optString("html_url").ifBlank { null },
                    )
                }
            }
        }

    fun latestRelease(owner: String, repo: String): GitHubResult<GhRelease> =
        getJson("/repos/$owner/$repo/releases/latest", cacheKey(owner, repo, null)) { body ->
            parseRelease(body).also { ReleaseParser.parse(it, Channel.STABLE).getOrThrow() }
        }

    fun releaseByTag(owner: String, repo: String, tag: String): GitHubResult<GhRelease> =
        getJson("/repos/$owner/$repo/releases/tags/$tag", cacheKey(owner, repo, tag)) { body ->
            parseRelease(body).also { ReleaseParser.parse(it, Channel.SNAPSHOT).getOrThrow() }
        }

    /**
     * Last successfully fetched release JSON for [owner]/[repo] ([tag] = null means the
     * "latest" endpoint), or null. Fallback for when the API is rate-limited or
     * unreachable, so the last known-good release stays visible instead of an error.
     */
    fun cachedRelease(owner: String, repo: String, tag: String?): String? =
        etagStore.cachedBody(cacheKey(owner, repo, tag))

    fun parseRelease(body: String): GhRelease {
        val o = JSONObject(body)
        val assets = o.optJSONArray("assets")?.let { array ->
            List(array.length()) { i ->
                val a = array.getJSONObject(i)
                GhAsset(
                    id = a.getLong("id"),
                    name = a.getString("name"),
                    size = a.optLong("size", 0),
                    browserDownloadUrl = a.getString("browser_download_url"),
                    contentType = a.optString("content_type").ifBlank { null },
                )
            }
        } ?: emptyList()
        return GhRelease(
            id = o.getLong("id"),
            tagName = o.getString("tag_name"),
            name = o.optString("name").ifBlank { null },
            body = o.optString("body").ifBlank { null },
            prerelease = o.optBoolean("prerelease", false),
            draft = o.optBoolean("draft", false),
            publishedAt = o.optString("published_at").ifBlank { null },
            assets = assets,
        )
    }

    /** Streams [url] into [destination], reporting progress. Never follows non-HTTPS URLs. */
    fun download(url: String, destination: java.io.File, onProgress: (Long, Long) -> Unit): Result<Long> =
        downloadBounded(url, destination, null, DEFAULT_MAX_DOWNLOAD_BYTES, onProgress)

    /** Bounded variant that also validates the release asset's declared byte count. */
    fun downloadBounded(
        url: String,
        destination: File,
        declaredSize: Long?,
        maxSizeBytes: Long,
        onProgress: (Long, Long) -> Unit,
    ): Result<Long> {
        var connection: HttpURLConnection? = null
        var partial: File? = null
        return runCatching {
            require(url.startsWith("https://")) { "refusing non-HTTPS download: $url" }
            require(maxSizeBytes >= 0) { "negative download limit" }
            require(declaredSize == null || declaredSize >= 0) { "negative declared download size" }
            require(declaredSize == null || declaredSize <= maxSizeBytes) { "download exceeds size limit" }

            val activeConnection = open(url)
            connection = activeConnection
            activeConnection.connectTimeout = connectTimeoutMs
            activeConnection.readTimeout = readTimeoutMs
            activeConnection.instanceFollowRedirects = true
            activeConnection.connect()
            val code = activeConnection.responseCode
            if (code !in 200..299) throw IOException("HTTP $code downloading $url")
            // Verify the final URL host is in the allowed list after redirects
            val finalUrl = activeConnection.url
            if (validateHost) {
                require(isAllowedHost(finalUrl.host)) {
                    "download URL host '${finalUrl.host}' not in allowed list: github.com, objects.githubusercontent.com, api.github.com, githubusercontent.com"
                }
            }
            val contentLength = activeConnection.contentLengthLong
            if (contentLength > maxSizeBytes) throw IOException("download exceeds size limit")
            if (declaredSize != null && contentLength >= 0 && contentLength != declaredSize) {
                throw IOException("download size differs from release asset")
            }

            val parent = destination.absoluteFile.parentFile
                ?: throw IOException("download has no parent directory")
            if (!parent.isDirectory && !parent.mkdirs()) throw IOException("could not create download directory")
            val temporary = File.createTempFile(".download-", ".part", parent)
            partial = temporary
            val written = temporary.outputStream().use { out ->
                activeConnection.inputStream.use { input ->
                    val buffer = ByteArray(256 * 1024)
                    var count = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read.toLong() > maxSizeBytes - count ||
                            (declaredSize != null && read.toLong() > declaredSize - count)
                        ) {
                            throw IOException("download exceeds expected size")
                        }
                        out.write(buffer, 0, read)
                        count += read
                        onProgress(count, contentLength.takeIf { it >= 0 } ?: declaredSize ?: -1L)
                    }
                    count
                }
            }
            if (declaredSize != null && written != declaredSize) {
                throw IOException("download size differs from release asset")
            }
            Files.move(
                temporary.toPath(),
                destination.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            partial = null
            written
        }.also {
            partial?.delete()
            connection?.disconnect()
        }
    }

    private fun <T> getJson(path: String, cacheKey: String, decode: (String) -> T): GitHubResult<T> {
        var connection: HttpURLConnection? = null
        return runCatching {
            val activeConnection = open(API_BASE + path)
            connection = activeConnection
            activeConnection.connectTimeout = connectTimeoutMs
            activeConnection.readTimeout = readTimeoutMs
            etagStore.etagFor(cacheKey)?.let { activeConnection.setRequestProperty("If-None-Match", it) }
            activeConnection.connect()
            when (val code = activeConnection.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    etagStore.cachedBody(cacheKey)?.let { GitHubResult.NotModified(it) }
                        ?: GitHubResult.HttpError(code, rateLimited = false)
                }

                403, 429 -> {
                    val remaining = activeConnection.getHeaderField("X-RateLimit-Remaining")
                    GitHubResult.HttpError(code, rateLimited = remaining == "0")
                }

                404 -> GitHubResult.HttpError(code, rateLimited = false)
                in 200..299 -> {
                    val body = activeConnection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                    val decoded = decode(body)
                    val etag = activeConnection.getHeaderField("ETag")
                    etagStore.save(cacheKey, etag, body)
                    GitHubResult.Ok(decoded, etag)
                }

                else -> GitHubResult.HttpError(code, rateLimited = false)
            }
        }.getOrElse { GitHubResult.NetworkError(it.message ?: "network error") }
            .also { connection?.disconnect() }
    }

    private fun cacheKey(owner: String, repo: String, tag: String?): String =
        if (tag == null) "$owner/$repo/latest" else "$owner/$repo/$tag"

    private fun open(url: String): HttpURLConnection =
        connectionFactory(url).apply {
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "myApps-android")
        }

    companion object {
        const val API_BASE = "https://api.github.com"
        const val DEFAULT_MAX_DOWNLOAD_BYTES = 512L * 1024L * 1024L
        const val MAX_CHECKSUM_BYTES = 1024L * 1024L

        /** Allowed hosts for downloaded assets (after redirect following). */
        private val ALLOWED_HOSTS = setOf(
            "github.com",
            "objects.githubusercontent.com",
            "api.github.com",
            "githubusercontent.com",
        )

        /**
         * Returns true if [host] is in the allowed download host allowlist.
         * Accepts subdomains of an allowed host (e.g. GitHub release assets are
         * served from `release-assets.githubusercontent.com`), but never a bare
         * suffix match: `evil-githubusercontent.com` is rejected.
         */
        fun isAllowedHost(host: String): Boolean {
            val normalized = host.lowercase().trimEnd('.')
            return ALLOWED_HOSTS.any { allowed ->
                normalized == allowed || normalized.endsWith(".$allowed")
            }
        }
    }
}
