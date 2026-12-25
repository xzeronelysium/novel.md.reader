package com.mdreader.data.comics

import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The comic HTTP stack that Cloudflare accepts: OkHttp with HTTP/2 and a browser-like request
 * shape, sharing the system cookie store with the WebView (read and write on every exchange).
 * This is the same shape Mihon uses; the novel source keeps its lighter HttpURLConnection client.
 */
internal object ComicOkHttp {

    /** Generous caps for an image or a chapter page; both are far below this in practice. */
    private const val MAX_BYTES = 12_000_000
    private const val MAX_REQUESTS = 32
    private const val MAX_REQUESTS_PER_HOST = 8
    private const val IDLE_CONNECTIONS = 8

    /** The one cookie jar, shared with the WebView so clearances and logins carry over. */
    internal val webViewCookieJar = object : CookieJar {
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val header = CookieManager.getInstance().getCookie(url.toString()) ?: return emptyList()
            return header.split(';').mapNotNull { part ->
                val name = part.substringBefore('=', "").trim()
                val value = part.substringAfter('=', "").trim()
                if (name.isEmpty()) return@mapNotNull null
                runCatching {
                    Cookie.Builder()
                        .name(name)
                        .value(value)
                        .domain(url.host)
                        .path("/")
                        .build()
                }.getOrNull()
            }
        }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val manager = CookieManager.getInstance()
            cookies.forEach { manager.setCookie(url.toString(), it.toString()) }
            manager.flush()
        }
    }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(webViewCookieJar)
        // Images load as a burst: eight lanes per host, not OkHttp's default five, and a
        // deeper idle pool so a chapter's keep-alive connections survive between pages.
        .dispatcher(
            okhttp3.Dispatcher().apply {
                maxRequests = MAX_REQUESTS
                maxRequestsPerHost = MAX_REQUESTS_PER_HOST
            },
        )
        .connectionPool(okhttp3.ConnectionPool(IDLE_CONNECTIONS, 5, TimeUnit.MINUTES))
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): String =
        execute("GET", url, headers, null, "text/html")

    suspend fun postJson(url: String, body: String, headers: Map<String, String> = emptyMap()): String =
        execute("POST", url, headers, body, "application/json")

    /** A form-encoded POST (BatCave's comment and login forms), through the same pipeline. */
    suspend fun postForm(url: String, body: String, headers: Map<String, String> = emptyMap()): String =
        execute("POST", url, headers, body, "application/x-www-form-urlencoded")

    suspend fun callAllowingErrorStatus(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        contentType: String = "application/json",
    ): Pair<Int, String> = callWithBody(
        method, url, headers,
        body?.toRequestBody(contentType.toMediaType()),
    )

    /** A multipart POST (comment image uploads), through the same pipeline and cookie jar. */
    suspend fun postMultipart(
        url: String,
        body: okhttp3.RequestBody,
        headers: Map<String, String> = emptyMap(),
    ): Pair<Int, String> = callWithBody("POST", url, headers, body)

    private suspend fun callWithBody(
        method: String,
        url: String,
        headers: Map<String, String>,
        requestBody: okhttp3.RequestBody?,
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        val request = buildRequest(method, url, headers, requestBody)
        try {
            client.newCall(request).execute().use { response ->
                if (response.header("cf-mitigated")?.equals("challenge", true) == true) {
                    throw ComicChallengeException("The site wants JavaScript before it shows content.")
                }
                val text = response.body?.byteStream()?.use { stream ->
                    String(
                        readCappedBytes(stream, MAX_BYTES) {
                            ComicException("The response was unexpectedly large.")
                        },
                        Charsets.UTF_8,
                    )
                }.orEmpty()
                response.code to text
            }
        } catch (e: ComicException) {
            throw e
        } catch (e: ComicChallengeException) {
            throw e
        } catch (e: IOException) {
            throw ComicException("Couldn't reach the site. Check your connection.", e)
        }
    }

    /**
     * One image as a stream, for streaming straight to the disk cache instead of holding it in
     * the heap; null on any failure. Closing the stream closes the response.
     */
    suspend fun openImage(url: String, headers: Map<String, String> = emptyMap()): java.io.InputStream? =
        withContext(Dispatchers.IO) {
            runCatching {
                val request = baseRequest(url, headers)
                    .header("Sec-Fetch-Dest", "image")
                    .header("Sec-Fetch-Mode", "no-cors")
                    .header("Sec-Fetch-Site", "same-origin")
                    .get()
                    .build()
                val response = client.newCall(request).execute()
                val body = response.body
                if (!response.isSuccessful || body == null) {
                    response.close()
                    null
                } else {
                    object : java.io.FilterInputStream(body.byteStream()) {
                        override fun close() {
                            runCatching { super.close() }
                            response.close()
                        }
                    }
                }
            }.getOrNull()
        }

    /**
     * One image, inline or remote. BatCave serves some covers as `data:image/...;base64,...`
     * URLs; those decode in place, and anything that is not https answers null instead of
     * throwing — a bad cover URL must never take the reader down with it.
     */
    suspend fun bytes(url: String, headers: Map<String, String> = emptyMap()): ByteArray? =
        withContext(Dispatchers.IO) {
            dataUriBytes(url)?.let { return@withContext it }
            if (!url.startsWith("https://")) return@withContext null
            val request = baseRequest(url, headers)
                .header("Sec-Fetch-Dest", "image")
                .header("Sec-Fetch-Mode", "no-cors")
                .header("Sec-Fetch-Site", "same-origin")
                .get()
                .build()
            runCatching {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val body = response.body ?: return@use null
                    readCappedBytes(body.byteStream(), MAX_BYTES) {
                        ComicException("The image was unexpectedly large.")
                    }
                }
            }.getOrNull()
        }

    /** Expires every cookie stored for [origin] (one source's logout must not sign out the rest). */
    internal fun clearHostCookies(origin: String) {
        val manager = CookieManager.getInstance()
        manager.getCookie(origin).orEmpty()
            .split(';')
            .map { it.substringBefore('=', "").trim() }
            .filter { it.isNotEmpty() }
            .forEach { name -> manager.setCookie(origin, "$name=; Max-Age=0; Path=/") }
        manager.flush()
    }

    /** Decodes an inline base64 image URI, or null when it is anything else. */
    internal fun dataUriBytes(url: String): ByteArray? {
        if (!url.startsWith("data:")) return null
        return runCatching {
            val comma = url.indexOf(',')
            if (comma < 0) return@runCatching null
            val meta = url.substring(5, comma)
            val payload = url.substring(comma + 1)
            val mime = meta.substringBefore(';').lowercase()
            val base64 = meta.substringAfter(';', "").contains("base64", ignoreCase = true)
            if (mime.startsWith("image/") && base64) java.util.Base64.getDecoder().decode(payload) else null
        }.getOrNull()
    }

    private fun buildRequest(
        method: String,
        url: String,
        headers: Map<String, String>,
        requestBody: okhttp3.RequestBody?,
    ): Request {
        val builder = baseRequest(url, headers)
        return if (method == "POST") {
            builder
                .header("Origin", originOf(url))
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Sec-Fetch-Dest", "empty")
                .header("Sec-Fetch-Mode", "cors")
                .header("Sec-Fetch-Site", "same-origin")
                .post(requestBody ?: "".toRequestBody("application/json".toMediaType()))
                .build()
        } else {
            builder
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Site", "none")
                .header("Upgrade-Insecure-Requests", "1")
                .get()
                .build()
        }
    }

    /** The Origin a browser on this site would send: the request URL's own scheme and host. */
    private fun originOf(url: String): String = runCatching {
        val parsed = java.net.URL(url)
        "${parsed.protocol}://${parsed.host}"
    }.getOrDefault("")

    private suspend fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        mediaType: String,
    ): String = withContext(Dispatchers.IO) {
        val request = buildRequest(method, url, headers, body?.toRequestBody(mediaType.toMediaType()))
        try {
            client.newCall(request).execute().use { response ->
                val text = response.body?.byteStream()?.use { stream ->
                    String(
                        readCappedBytes(stream, MAX_BYTES) {
                            ComicException("The response was unexpectedly large.")
                        },
                        Charsets.UTF_8,
                    )
                }.orEmpty()
                if (response.header("cf-mitigated")?.equals("challenge", true) == true) {
                    throw ComicChallengeException("The site wants JavaScript before it shows content.")
                }
                if (!response.isSuccessful) {
                    throw ComicException(comicStatusMessage(response.code), status = response.code)
                }
                text
            }
        } catch (e: ComicException) {
            throw e
        } catch (e: ComicChallengeException) {
            throw e
        } catch (e: IOException) {
            throw ComicException("Couldn't reach the site. Check your connection.", e)
        }
    }

    private fun baseRequest(url: String, headers: Map<String, String>): Request.Builder {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", ComicHttp.userAgent)
            .header(
                "Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            )
            .header("Accept-Language", "en-US,en;q=0.9")
        headers.forEach { (name, value) -> builder.header(name, value) }
        return builder
    }
}
