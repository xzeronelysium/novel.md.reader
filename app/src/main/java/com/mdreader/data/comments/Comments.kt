package com.mdreader.data.comments

import android.content.Context
import com.mdreader.data.AccountStore
import com.mdreader.data.SourceAccount
import com.mdreader.data.comics.AsuraSource
import com.mdreader.data.comics.BatCaveParser
import com.mdreader.data.comics.BatCaveSource
import com.mdreader.data.comics.ComicChallengeException
import com.mdreader.data.comics.ComicException
import com.mdreader.data.comics.ComicMemo
import com.mdreader.data.comics.ComicOkHttp
import com.mdreader.data.online.FreeWebNovelClient
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.TimeUnit

/** One comment, with its replies nested below it. */
data class CommentEntry(
    val id: String,
    val author: String,
    val avatarUrl: String? = null,
    val text: String,
    val createdLabel: String = "",
    val upvotes: Int = 0,
    val downvotes: Int = 0,
    val spoiler: Boolean = false,
    val mediaUrls: List<String> = emptyList(),
    val replies: List<CommentEntry> = emptyList(),
)

data class CommentPage(val entries: List<CommentEntry>, val hasNext: Boolean)

/**
 * An image or GIF picked for a comment (photo picker or clipboard). Carries its bytes because
 * it has no URL until the source's upload endpoint gives it one; [isGif] follows the bytes'
 * own type, which is how the keyboard GIF panels hand them over.
 */
class CommentImage(val bytes: ByteArray, val mimeType: String, val fileName: String) {
    val isGif: Boolean get() = mimeType == "image/gif" || fileName.endsWith(".gif", ignoreCase = true)
}

/** What a comment thread hangs off: a series (or novel), or one chapter of it. */
enum class CommentKind(val segment: String) {
    SERIES("series"),
    CHAPTER("chapters"),
}

data class CommentTarget(
    val sourceId: String,
    val kind: CommentKind,
    val seriesPath: String = "",
    val chapterPath: String = "",
    /** The site's numeric series id when the opening screen already knows it. */
    val remoteId: String = "",
    val label: String = "",
)

class CommentsException(message: String, val status: Int = 0, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * Asura's comments API: public reads, bearer-token writes. The same endpoints the site's own
 * comment section calls, over the shared challenge-cleared HTTP stack.
 */
object AsuraComments {

    private const val API = "https://asurascans.com/api"
    private const val PAGE_SIZE = 20

    suspend fun load(kind: CommentKind, id: String, offset: Int, token: String?): CommentPage {
        val segment = kind.segment
        val (code, body) = ComicOkHttp.callAllowingErrorStatus(
            "GET",
            "$API/$segment/$id/comments?sort=top&limit=$PAGE_SIZE&offset=$offset",
            headers = authHeaders(token),
        )
        if (code !in 200..299) {
            throw CommentsException(serverError(body) ?: "Couldn't load comments ($code).", code)
        }
        return parseList(body)
    }

    suspend fun post(
        kind: CommentKind,
        id: String,
        token: String,
        text: String,
        replyToId: String? = null,
        imageUrl: String? = null,
    ): CommentEntry? {
        val segment = kind.segment
        val url = if (replyToId != null) "$API/comments/$replyToId/replies"
        else "$API/$segment/$id/comments"
        val (code, body) = ComicOkHttp.callAllowingErrorStatus(
            "POST",
            url,
            headers = authHeaders(token),
            body = postBody(text, replyToId, imageUrl),
        )
        if (code !in 200..299) {
            throw CommentsException(serverError(body) ?: "Couldn't post that comment ($code).", code)
        }
        val data = JSONObject(body).opt("data") ?: return null
        return (data as? JSONObject)?.let { entryOf(it) }
    }

    /** The comment payload, mirroring the site's own composer: an uploaded image rides as both. */
    internal fun postBody(text: String, replyToId: String?, imageUrl: String?): String =
        JSONObject()
            .put("content", text)
            .apply { replyToId?.let { put("parent_id", it) } }
            .apply {
                if (!imageUrl.isNullOrEmpty()) {
                    put("media_urls", JSONArray().put(imageUrl))
                    put("image_url", imageUrl)
                }
            }
            .toString()

    /** The multipart body for the comment image upload: one `image` part, as the site sends it. */
    internal fun uploadBody(image: CommentImage): okhttp3.RequestBody {
        val safeName = image.fileName.substringAfterLast('/').ifBlank { "comment-image" }
        return okhttp3.MultipartBody.Builder()
            .setType(okhttp3.MultipartBody.FORM)
            .addFormDataPart(
                "image", safeName,
                image.bytes.toRequestBody(image.mimeType.toMediaType()),
            )
            .build()
    }

    /**
     * Uploads one comment image (JPEG/PNG/GIF/WebP, 2 MB as the site caps it) and returns the
     * URL it was stored at. Uploading needs Asura+ Basic or higher on the site; the server's
     * own refusal is what the caller sees.
     */
    suspend fun uploadImage(token: String, image: CommentImage): String {
        val (code, body) = ComicOkHttp.postMultipart(
            "$API/comments/upload-image",
            uploadBody(image),
            headers = authHeaders(token),
        )
        if (code !in 200..299) {
            throw CommentsException(serverError(body) ?: "Couldn't upload that image ($code).", code)
        }
        val root = runCatching { JSONObject(body) }.getOrNull()
        val data = (root?.opt("data") as? JSONObject) ?: root
        val url = data?.optString("url").orEmpty()
        if (url.isEmpty()) throw CommentsException("The upload came back without an image address.")
        return url
    }

    suspend fun login(email: String, password: String): SourceAccount {
        val (code, body) = ComicOkHttp.callAllowingErrorStatus(
            "POST",
            "$API/auth/login",
            body = JSONObject().put("email", email).put("password", password).toString(),
        )
        val root = runCatching { JSONObject(body) }.getOrNull()
        val userData = (root?.opt("data") as? JSONObject) ?: root
        val access = userData?.optString("access_token").orEmpty()
        if (code !in 200..299 || access.isEmpty()) {
            throw CommentsException(
                root?.let { serverError(it.toString()) } ?: "Login failed ($code).",
                code,
            )
        }
        val user = userData?.optJSONObject("user")
        val username = listOf(
            user?.optString("username").orEmpty(),
            user?.optString("name").orEmpty(),
            user?.optString("email").orEmpty(),
            email,
        ).first { it.isNotEmpty() }
        return SourceAccount(
            sourceId = AccountStore.SOURCE_ASURA,
            username = username,
            secret = access,
            refresh = userData?.optString("refresh_token").orEmpty(),
        )
    }

    /** Exchanges a refresh token for a fresh pair; null when the session is over. */
    suspend fun refresh(refreshToken: String): Pair<String, String>? {
        if (refreshToken.isEmpty()) return null
        val (code, body) = runCatching {
            ComicOkHttp.callAllowingErrorStatus(
                "POST",
                "$API/auth/refresh",
                body = JSONObject().put("refresh_token", refreshToken).toString(),
            )
        }.getOrNull() ?: return null
        if (code !in 200..299) return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val data = (root.opt("data") as? JSONObject) ?: root
        val access = data.optString("access_token")
        if (access.isEmpty()) return null
        return access to data.optString("refresh_token").ifEmpty { refreshToken }
    }

    suspend fun logout(account: SourceAccount) {
        if (account.refresh.isEmpty()) return
        runCatching {
            ComicOkHttp.callAllowingErrorStatus(
                "POST",
                "$API/auth/logout",
                body = JSONObject().put("refresh_token", account.refresh).toString(),
            )
        }
    }

    internal fun parseList(json: String, now: Long = System.currentTimeMillis()): CommentPage {
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: throw CommentsException("Comments came back in an unexpected format.")
        val data = root.optJSONArray("data") ?: JSONArray()
        val entries = (0 until data.length()).mapNotNull { i ->
            data.optJSONObject(i)?.let { entryOf(it, now) }
        }
        return CommentPage(entries = entries, hasNext = entries.size >= PAGE_SIZE)
    }

    internal fun entryOf(obj: JSONObject, now: Long = System.currentTimeMillis()): CommentEntry {
        val user = obj.optJSONObject("user")
        val epoch = runCatching { Instant.parse(obj.optString("created_at")).toEpochMilli() }.getOrNull()
        val media = buildList {
            obj.optJSONArray("media_urls")?.let { arr ->
                for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotEmpty() }?.let { add(it) }
            }
            obj.optString("gif_url").takeIf { it.isNotEmpty() && it !in this }?.let { add(it) }
        }
        val replies = obj.optJSONArray("replies")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { entryOf(it, now) } }
        }.orEmpty()
        return CommentEntry(
            id = obj.optString("id"),
            author = user?.optString("username").orEmpty()
                .ifEmpty { user?.optString("name").orEmpty() }
                .ifEmpty { "Unknown" },
            avatarUrl = user?.optString("profile_picture_url")?.takeIf { it.isNotEmpty() },
            text = obj.optString("content"),
            createdLabel = epoch?.let { com.mdreader.data.ageLabel(now, it) }
                ?: obj.optString("created_at").take(10),
            upvotes = obj.optInt("upvotes", 0),
            downvotes = obj.optInt("downvotes", 0),
            mediaUrls = media,
            replies = replies,
        )
    }

    private fun authHeaders(token: String?): Map<String, String> =
        if (token.isNullOrEmpty()) mapOf("Accept" to "application/json")
        else mapOf("Accept" to "application/json", "Authorization" to "Bearer $token")

    private fun serverError(body: String): String? = runCatching {
        val root = JSONObject(body)
        root.optString("error").ifEmpty { root.optString("message") }.ifEmpty { null }
    }.getOrNull()
}

/**
 * BatCave comments: read from the series page the app already fetches, posted through the
 * site's own form (session cookie login, or guest name + security question).
 */
object BatCaveComments {

    suspend fun load(seriesPath: String): CommentPage {
        val html = BatCaveSource.seriesHtml(seriesPath)
        return CommentPage(
            entries = BatCaveParser.parseComments(html, BatCaveSource.origin),
            hasNext = false,
        )
    }

    suspend fun login(username: String, password: String): SourceAccount {
        if (!BatCaveSource.login(username, password)) {
            throw CommentsException("The site didn't accept that username and password.")
        }
        return SourceAccount(AccountStore.SOURCE_BATCAVE, username, secret = "cookie")
    }

    suspend fun logout() = BatCaveSource.logout()

    suspend fun post(
        seriesPath: String,
        account: SourceAccount?,
        text: String,
        spoiler: Boolean,
        replyToId: String? = null,
    ) {
        val url = BatCaveSource.origin + seriesPath
        val html = BatCaveSource.seriesHtml(seriesPath)
        val form = BatCaveParser.commentForm(html)
            ?: throw CommentsException("The comment form wasn't on that page.")
        val fields = mutableListOf(
            "subaction" to "addcomment",
            "post_id" to form.postId,
            "user_hash" to form.userHash,
            "comments" to text,
            "name" to (account?.username.orEmpty()),
            "mail" to "",
        )
        if (spoiler) fields += "comm_spoiler" to "1"
        if (replyToId != null) fields += "parent_id" to replyToId
        if (form.question != null) {
            val answer = BatCaveParser.solveQuestion(form.question)
                ?: throw CommentsException(
                    "The site asked a security question (“${form.question}”). " +
                        "Log in to comment without it.",
                )
            fields += "question_answer" to answer
        }
        val body = fields.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        BatCaveSource.postForm(url, body)
        // The site answers AJAX with a fragment we do not model; the proof is the reloaded page.
        val after = BatCaveParser.parseComments(BatCaveSource.seriesHtml(seriesPath), BatCaveSource.origin)
        val landed = after.any { it.text.trim() == text.trim() } ||
            after.any { c -> c.replies.any { it.text.trim() == text.trim() } }
        if (!landed) {
            throw CommentsException(
                "The site didn't accept that comment. It may be held for moderation, " +
                    "or the security question answer was wrong.",
            )
        }
    }
}

/**
 * Free Web Novel comments: `/api/comments.php` form actions over a cookie session.
 * Account state (csrf, signed-in user) comes from `/api/account_auth.php`.
 */
object FwnComments {

    private const val ORIGIN = "https://freewebnovel.com"
    private const val USER_AGENT = "novel.md.reader/1.1 (Android)"

    private val http: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(ComicOkHttp.webViewCookieJar)
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    suspend fun load(articleId: Int, chapterId: Int, page: Int): CommentPage {
        val body = form(
            "action" to "list",
            "articleid" to articleId.toString(),
            "chapterid" to chapterId.toString(),
            "sort" to "best",
            "page" to page.toString(),
        )
        val json = post("/api/comments.php", body)
        return parseList(json)
    }

    suspend fun post(
        articleId: Int,
        chapterId: Int,
        text: String,
        spoiler: Boolean,
        replyToId: String? = null,
    ) {
        val fields = mutableListOf(
            "action" to "add",
            "articleid" to articleId.toString(),
            "chapterid" to chapterId.toString(),
            "content" to text,
            "is_spoiler" to if (spoiler) "1" else "0",
        )
        if (replyToId != null) {
            fields += "pid" to replyToId
            fields += "ppid" to replyToId
        }
        val body = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        val json = post("/api/comments.php", body)
        val root = runCatching { JSONObject(json) }.getOrNull()
        if (root == null || root.optInt("code", -1) != 0) {
            val msg = root?.optString("msg").orEmpty()
            throw CommentsException(
                when (msg.lowercase()) {
                    "unlogin" -> "Log in to comment on Free Web Novel."
                    else -> msg.ifEmpty { "Couldn't post that comment." }
                },
            )
        }
    }

    suspend fun login(email: String, password: String): SourceAccount {
        val csrf = state().optString("csrf")
        val body = form(
            "action" to "login",
            "email" to email,
            "password" to password,
            "csrf" to csrf,
        )
        val json = post("/api/account_auth.php", body)
        val loginRoot = runCatching { JSONObject(json) }.getOrNull()
        val after = state()
        val username = listOf(
            after.optString("nickname"),
            after.optString("username"),
            after.optString("name"),
            after.optString("email"),
            email,
        ).firstOrNull { it.isNotEmpty() }.orEmpty()
        if (!after.optBoolean("signed_in", false)) {
            val msg = loginRoot?.optString("msg").orEmpty()
                .ifEmpty { loginRoot?.optString("message").orEmpty() }
            throw CommentsException(msg.ifEmpty { "Login failed. Check your email and password." })
        }
        return SourceAccount(AccountStore.SOURCE_FWN, username, secret = "cookie")
    }

    suspend fun logout() {
        runCatching { post("/api/account_auth.php", form("action" to "logout")) }
        ComicOkHttp.clearHostCookies(ORIGIN)
    }

    /** Account state as the site's auth dialog sees it: csrf token and who is signed in. */
    suspend fun state(): JSONObject {
        val json = request("GET", "/api/account_auth.php", null)
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return JSONObject()
        return (root.opt("data") as? JSONObject) ?: root
    }

    internal fun parseList(json: String): CommentPage {
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: throw CommentsException("Comments came back in an unexpected format.")
        if (root.optInt("code", -1) != 0) {
            throw CommentsException(root.optString("msg").ifEmpty { "Couldn't load comments." })
        }
        val data = root.optJSONObject("data") ?: return CommentPage(emptyList(), hasNext = false)
        val rows = data.optJSONArray("data_list") ?: JSONArray()
        val entries = (0 until rows.length()).mapNotNull { i ->
            rows.optJSONObject(i)?.let { entryOf(it) }
        }
        return CommentPage(entries = entries, hasNext = !data.optBoolean("is_end", false))
    }

    internal fun entryOf(obj: JSONObject): CommentEntry {
        val user = obj.optJSONObject("user_info")
        val content = obj.optString("content")
        val replies = obj.optJSONArray("child")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { entryOf(it) } }
        }.orEmpty()
        return CommentEntry(
            id = obj.optString("id"),
            author = user?.optString("nickname").orEmpty()
                .ifEmpty { user?.optString("name").orEmpty() }
                .ifEmpty { "Unknown" },
            avatarUrl = user?.optString("picture")?.takeIf { it.isNotEmpty() },
            text = org.jsoup.Jsoup.parseBodyFragment(content).text(),
            createdLabel = obj.optString("created_at"),
            upvotes = obj.optString("agree").toIntOrNull() ?: 0,
            spoiler = obj.optString("is_spoiler") == "1",
            replies = replies,
        )
    }

    private fun form(vararg fields: Pair<String, String>): FormBody =
        FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()

    private suspend fun post(path: String, body: okhttp3.RequestBody): String =
        request("POST", path, body)

    private suspend fun request(method: String, path: String, body: okhttp3.RequestBody?): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val builder = Request.Builder()
                .url(ORIGIN + path)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", "$ORIGIN/")
            if (method == "POST") builder.post(body ?: FormBody.Builder().build()) else builder.get()
            try {
                http.newCall(builder.build()).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (response.code !in 200..299) {
                        throw CommentsException("The site returned an error (${response.code}).")
                    }
                    text
                }
            } catch (e: CommentsException) {
                throw e
            } catch (e: Exception) {
                throw CommentsException("Couldn't reach Free Web Novel. Check your connection.", cause = e)
            }
        }
}

/**
 * One door for the UI: resolves each site's numeric comment targets, reads with whatever
 * session exists (public where the site allows it), and writes through the stored account,
 * refreshing Asura's token once on a 401 before giving up.
 */
class CommentsRepository(private val context: Context) {

    fun account(sourceId: String): SourceAccount? = AccountStore.load(context, sourceId)

    suspend fun loadComments(target: CommentTarget, page: Int): CommentPage {
        val account = account(target.sourceId)
        return when (target.sourceId) {
            AccountStore.SOURCE_ASURA -> {
                val id = resolveAsuraId(target)
                val offset = (page - 1) * 20
                withAsuraRetry(account) { token -> AsuraComments.load(target.kind, id, offset, token) }
            }

            AccountStore.SOURCE_BATCAVE -> BatCaveComments.load(target.seriesPath)

            AccountStore.SOURCE_FWN -> {
                val (articleId, chapterId) = resolveFwnIds(target)
                FwnComments.load(articleId, chapterId, page)
            }

            else -> throw CommentsException("Comments are not available for this source.")
        }
    }

    suspend fun postComment(
        target: CommentTarget,
        text: String,
        spoiler: Boolean,
        replyToId: String? = null,
        image: CommentImage? = null,
    ) {
        val account = account(target.sourceId)
            ?: throw CommentsException("Log in to comment.")
        when (target.sourceId) {
            AccountStore.SOURCE_ASURA -> {
                val id = resolveAsuraId(target)
                withAsuraRetry(account) { token ->
                    val imageUrl = image?.let { AsuraComments.uploadImage(token.orEmpty(), it) }
                    AsuraComments.post(target.kind, id, token.orEmpty(), text, replyToId, imageUrl)
                }
            }

            AccountStore.SOURCE_BATCAVE -> {
                if (image != null) throw CommentsException("Image comments aren't available on BatCave yet.")
                BatCaveComments.post(target.seriesPath, account, text, spoiler, replyToId)
            }

            AccountStore.SOURCE_FWN -> {
                if (image != null) {
                    throw CommentsException("Image comments aren't available on Free Web Novel yet.")
                }
                val (articleId, chapterId) = resolveFwnIds(target)
                FwnComments.post(articleId, chapterId, text, spoiler, replyToId)
            }

            else -> throw CommentsException("Comments are not available for this source.")
        }
    }

    suspend fun login(sourceId: String, user: String, password: String): SourceAccount {
        val account = when (sourceId) {
            AccountStore.SOURCE_ASURA -> AsuraComments.login(user, password)
            AccountStore.SOURCE_BATCAVE -> BatCaveComments.login(user, password)
            AccountStore.SOURCE_FWN -> FwnComments.login(user, password)
            else -> throw CommentsException("Unknown source.")
        }
        AccountStore.save(context, account)
        return account
    }

    /**
     * Finishes an Asura browser sign-in: [resultJson] is the WebView's evaluated
     * `{a, r, u}` bundle (access token, refresh token, stored user JSON).
     */
    suspend fun finishAsuraOAuth(resultJson: String): SourceAccount? {
        val inner = runCatching { org.json.JSONTokener(resultJson).nextValue() as? String }
            .getOrNull() ?: return null
        val obj = runCatching { JSONObject(inner) }.getOrNull() ?: return null
        val access = obj.optString("a")
        if (access.isEmpty()) return null
        val user = runCatching { JSONObject(obj.optString("u")) }.getOrNull()
        val username = listOf(
            user?.optString("username").orEmpty(),
            user?.optString("name").orEmpty(),
            user?.optString("email").orEmpty(),
            "Asura member",
        ).first { it.isNotEmpty() }
        val account = SourceAccount(
            sourceId = AccountStore.SOURCE_ASURA,
            username = username,
            secret = access,
            refresh = obj.optString("r"),
        )
        AccountStore.save(context, account)
        return account
    }

    /** Polls BatCave's signed-in header after a browser sign-in; saves and returns when in. */
    suspend fun pollBatCaveAccount(): SourceAccount? {
        val username = BatCaveSource.homepageUsername() ?: return null
        val account = SourceAccount(AccountStore.SOURCE_BATCAVE, username, secret = "cookie")
        AccountStore.save(context, account)
        return account
    }

    /** Polls Free Web Novel's auth state after a browser sign-in; saves and returns when in. */
    suspend fun pollFwnAccount(): SourceAccount? {
        val state = FwnComments.state()
        if (!state.optBoolean("signed_in", false)) return null
        val username = listOf(
            state.optString("nickname"),
            state.optString("username"),
            state.optString("name"),
            state.optString("email"),
            "Free Web Novel member",
        ).first { it.isNotEmpty() }
        val account = SourceAccount(AccountStore.SOURCE_FWN, username, secret = "cookie")
        AccountStore.save(context, account)
        return account
    }

    suspend fun logout(sourceId: String) {
        val account = account(sourceId)
        runCatching {
            when (sourceId) {
                AccountStore.SOURCE_ASURA -> account?.let { AsuraComments.logout(it) }
                AccountStore.SOURCE_BATCAVE -> BatCaveComments.logout()
                AccountStore.SOURCE_FWN -> FwnComments.logout()
            }
        }
        AccountStore.clear(context, sourceId)
    }

    private suspend fun resolveAsuraId(target: CommentTarget): String {
        if (target.kind == CommentKind.CHAPTER) {
            val path = target.chapterPath
            return ComicMemo.remember("asura-chapter-id|$path", 30 * 60 * 1000L) {
                AsuraSource.chapterId(path)
                    ?: throw CommentsException("Couldn't find that chapter's comment thread.")
            }
        }
        if (target.remoteId.isNotEmpty()) return target.remoteId
        val path = target.seriesPath
        return ComicMemo.remember("asura-series-id|$path", 30 * 60 * 1000L) {
            AsuraSource.details(path).remoteId.takeIf { it.isNotEmpty() }
                ?: throw CommentsException("Couldn't find that series' comment thread.")
        }
    }

    private suspend fun resolveFwnIds(target: CommentTarget): Pair<Int, Int> {
        if (target.kind == CommentKind.CHAPTER) {
            return FreeWebNovelClient.loadChapterConfig(target.chapterPath)
                ?: throw CommentsException("Couldn't find that chapter's comment thread.")
        }
        val articleId = FreeWebNovelClient.loadNovelPage(target.seriesPath).articleId
        if (articleId <= 0) throw CommentsException("Couldn't find that novel's comment thread.")
        return articleId to 0
    }

    private suspend fun <T> withAsuraRetry(account: SourceAccount?, block: suspend (String?) -> T): T {
        try {
            return block(account?.secret?.takeIf { it.isNotEmpty() })
        } catch (e: CommentsException) {
            if (e.status != 401 || account == null || account.refresh.isEmpty()) throw e
            val refreshed = AsuraComments.refresh(account.refresh) ?: run {
                AccountStore.clear(context, account.sourceId)
                throw CommentsException("Your Asura session expired. Log in again.", 401)
            }
            val updated = account.copy(secret = refreshed.first, refresh = refreshed.second)
            AccountStore.save(context, updated)
            return block(updated.secret)
        } catch (e: ComicChallengeException) {
            throw CommentsException(e.message ?: "The site wants JavaScript before it shows content.", cause = e)
        } catch (e: ComicException) {
            throw CommentsException(e.message ?: "Couldn't reach Asura Scans.", cause = e)
        }
    }
}
