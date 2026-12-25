package com.mdreader.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * The provider catalogue behind catalogue-backed rewrites, ported from pi-mobile's model
 * metadata system (`runtime/src/catalog-sync.mjs`, `catalog-store.mjs`, `providers.mjs`):
 * models.dev is the published overlay (context/output limits, the reasoning flag and each
 * model's own effort ladder from `reasoning_options`), fetched with its ETag and cached whole
 * so the picker works offline and a failed refresh keeps the last good catalogue. Pi limits
 * its overlay to providers its runtime can execute; here the same limit is the wire mapping:
 * a provider whose API this client can speak (OpenAI-compatible, Anthropic Messages, Google)
 * is selectable, the rest are listed but labelled not ported.
 *
 * Pi also carries cost and modality metadata into its picker rows; the rewrite settings only
 * need limits, reasoning and effort levels, so the cache stores just those.
 */
object ModelCatalog {
    const val MODELS_DEV_URL = "https://models.dev/api.json"

    /** models.dev's document is ~7 MB; anything far larger is not the catalogue we expect. */
    const val MAX_CATALOG_BYTES = 12 * 1024 * 1024

    /** How long a fetched catalogue is trusted before the next open refreshes it. */
    const val MAX_AGE_MS = 24L * 60 * 60 * 1000

    /** Pi's thinking ladder (`runtime/src/thinking.mjs`), lowest first. */
    val THINKING_LEVELS = listOf("minimal", "low", "medium", "high", "xhigh", "max")
}

/** How a provider's chat API is spoken on the wire. */
enum class WireKind { COMPAT, ANTHROPIC, GOOGLE, UNSUPPORTED }

/** One chat model from the catalogue: the fields a rewrite request is shaped by. */
data class CatalogModel(
    val id: String,
    val name: String,
    val reasoning: Boolean = false,
    /** False when the provider refuses a temperature for this model (sampling is fixed). */
    val temperatureSupported: Boolean = true,
    val contextWindow: Int? = null,
    val maxOutput: Int? = null,
    /** The model's own effort ladder, `"off"` first when it declares one; empty means none stated. */
    val effortLevels: List<String> = emptyList(),
)

/** One catalogue provider and its chat models. */
data class CatalogProvider(
    val id: String,
    val name: String,
    /** Base URL the wire speaks to; null when the catalogue does not name one we can fill. */
    val apiBase: String?,
    /** Env var names models.dev lists for the API key, shown as a hint when asking for it. */
    val envVars: List<String> = emptyList(),
    val wire: WireKind,
    val models: List<CatalogModel> = emptyList(),
) {
    /** A rewrite can actually run against this provider: a wire we speak, a base URL, chat models. */
    val selectable: Boolean
        get() = wire != WireKind.UNSUPPORTED && !apiBase.isNullOrBlank() && models.isNotEmpty()

    fun model(id: String): CatalogModel? = models.firstOrNull { it.id == id }
}

/**
 * Turn models.dev `reasoning_options` into the flat effort ladder the picker renders, as pi's
 * `effortLevels` does: `none` is the dataset's "off"; models that only declare a toggle or a
 * token budget state no ladder and keep no levels rather than having one guessed for them.
 */
fun effortLevelsOf(options: JSONArray?): List<String> {
    val found = mutableSetOf<String>()
    if (options != null) {
        for (i in 0 until options.length()) {
            val option = options.optJSONObject(i) ?: continue
            if (option.optString("type") != "effort") continue
            val values = option.optJSONArray("values") ?: continue
            for (j in 0 until values.length()) {
                when (val value = values.optString(j)) {
                    "none" -> found.add("off")
                    else -> if (value in ModelCatalog.THINKING_LEVELS) found.add(value)
                }
            }
        }
    }
    if (found.isEmpty()) return emptyList()
    // Pi's ladder rule: "off" rides along only when the model declared `none`.
    return (listOf("off") + ModelCatalog.THINKING_LEVELS).filter { it in found }
}

/** SDK packages whose providers this client cannot speak to, whatever their base URL. */
private val UNSUPPORTED_NPM_PREFIXES = listOf(
    "@ai-sdk/azure",
    "@ai-sdk/amazon-bedrock",
    "@ai-sdk/google-vertex",
    "@ai-sdk/sap",
)

/** Base URLs for the providers models.dev leaves blank, keyed by provider id. */
private val DEFAULT_BASE_URLS = mapOf(
    "anthropic" to "https://api.anthropic.com/v1",
    "google" to "https://generativelanguage.googleapis.com/v1beta",
    "openai" to "https://api.openai.com/v1",
    "mistral" to "https://api.mistral.ai/v1",
    "groq" to "https://api.groq.com/openai/v1",
    "cerebras" to "https://api.cerebras.ai/v1",
)

/**
 * The wire a models.dev provider entry speaks, from its SDK package (`npm`) and base URL:
 * Anthropic's own Messages API by that package, Google's generative API by its, everything
 * OpenAI-compatible (the package or a base URL both say so) by chat completions, and the
 * deployment-shaped SDKs (Azure, Bedrock, Vertex) not at all yet.
 */
fun wireOf(providerId: String, npm: String?, api: String?): Pair<WireKind, String?> {
    val base = api?.takeIf { it.isNotBlank() } ?: DEFAULT_BASE_URLS[providerId]
    return when {
        npm == "@ai-sdk/anthropic" -> WireKind.ANTHROPIC to base
        npm == "@ai-sdk/google" -> WireKind.GOOGLE to base
        npm != null && UNSUPPORTED_NPM_PREFIXES.any { npm.startsWith(it) } -> WireKind.UNSUPPORTED to api
        npm == "@ai-sdk/openai" || npm == "@ai-sdk/mistral" || npm == "@ai-sdk/groq" ||
            npm == "@ai-sdk/cerebras" || npm == "@ai-sdk/openai-compatible" ||
            npm == "@openrouter/ai-sdk-provider" -> WireKind.COMPAT to base
        api != null -> WireKind.COMPAT to api
        else -> WireKind.UNSUPPORTED to null
    }
}

private fun JSONObject.optIntOrNull(name: String): Int? =
    if (has(name) && !isNull(name)) optInt(name).takeIf { it > 0 } else null

/**
 * Project a models.dev document into the providers this client can list: chat models only
 * (the dataset's default when `type` is absent, as pi-ai also reads it), each with the limits,
 * reasoning flag and effort ladder models.dev publishes. A field the dataset does not publish
 * stays absent; nothing is invented.
 */
fun projectModelsDev(document: JSONObject): List<CatalogProvider> {
    val providers = mutableListOf<CatalogProvider>()
    val ids = document.keys()
    while (ids.hasNext()) {
        val providerId = ids.next()
        val provider = document.optJSONObject(providerId) ?: continue
        val models = provider.optJSONObject("models") ?: continue
        val chat = mutableListOf<CatalogModel>()
        val modelIds = models.keys()
        while (modelIds.hasNext()) {
            val modelId = modelIds.next()
            val model = models.optJSONObject(modelId) ?: continue
            val type = model.optString("type")
            if (type.isNotEmpty() && type != "chat") continue
            val levels = effortLevelsOf(model.optJSONArray("reasoning_options"))
            val limit = model.optJSONObject("limit")
            chat.add(
                CatalogModel(
                    id = modelId,
                    name = model.optString("name").ifBlank { modelId },
                    reasoning = model.optBoolean("reasoning", false) || levels.any { it != "off" },
                    temperatureSupported = if (model.has("temperature")) {
                        model.optBoolean("temperature", true)
                    } else {
                        true
                    },
                    contextWindow = limit?.optIntOrNull("context"),
                    maxOutput = limit?.optIntOrNull("output"),
                    effortLevels = levels,
                ),
            )
        }
        if (chat.isEmpty()) continue
        val api = provider.optString("api").ifBlank { null }
        val npm = provider.optString("npm").ifBlank { null }
        val (wire, base) = wireOf(providerId, npm, api)
        val env = provider.optJSONArray("env")
        providers.add(
            CatalogProvider(
                id = providerId,
                name = provider.optString("name").ifBlank { providerId },
                apiBase = base,
                envVars = if (env == null) {
                    emptyList()
                } else {
                    (0 until env.length()).mapNotNull { env.optString(it).takeIf(String::isNotBlank) }
                },
                wire = wire,
                models = chat.sortedBy { it.name.lowercase() },
            ),
        )
    }
    return providers.sortedBy { it.name.lowercase() }
}

/** What one catalogue fetch answered, kept network-free so the store logic is testable. */
sealed interface CatalogFetch {
    /** The server's ETag is still current; the cached catalogue stands. */
    data object NotModified : CatalogFetch

    /** A fresh document (its raw JSON) with the ETag it arrived with, if any. */
    data class Fresh(val etag: String?, val body: String) : CatalogFetch

    /** The fetch failed; the cached catalogue stands and the message says why. */
    data class Failed(val message: String) : CatalogFetch
}

/** How a catalogue refresh ended; a failure still carries what the cache holds. */
sealed interface CatalogRefresh {
    data class Updated(val providers: Int, val models: Int, val fetchedAt: Long) : CatalogRefresh
    data class Cached(val providers: Int, val models: Int, val fetchedAt: Long) : CatalogRefresh
    data class Failed(val message: String, val providers: Int, val models: Int) : CatalogRefresh
}

/**
 * The catalogue's on-disk store (`model-catalog.json` in app-private storage): the projected
 * providers plus the ETag and fetch time, replaced atomically on each successful refresh.
 * Restore never touches the network, and a failed refresh never takes the cached catalogue
 * away — the same contract as pi's `catalog-store`/`catalog-sync` pair.
 */
class ModelCatalogStore(private val filesDir: File) {

    private val file = File(filesDir, "model-catalog.json")

    /** Validators from the last successful fetch: ETag and epoch millis (0 when never). */
    @Volatile
    var meta: Meta = Meta(null, 0L)
        private set

    data class Meta(val etag: String?, val fetchedAt: Long) {
        fun isStale(now: Long): Boolean = fetchedAt <= 0L || now - fetchedAt > ModelCatalog.MAX_AGE_MS
    }

    private var cachedProviders: List<CatalogProvider>? = null

    /** The cached providers by name; an absent or unreadable cache is an empty catalogue. */
    @Synchronized
    fun providers(): List<CatalogProvider> {
        cachedProviders?.let { return it }
        val loaded = loadCache()
        cachedProviders = loaded.first
        meta = loaded.second
        return loaded.first
    }

    /** One provider by catalogue id, or null when the cache does not hold it. */
    fun provider(id: String): CatalogProvider? = providers().firstOrNull { it.id == id }

    private val refreshMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * Refresh the cache: a conditional fetch of models.dev (skipped while fresh unless
     * [force]), projecting and persisting whatever arrives. Never throws for a fetch
     * failure; [CatalogRefresh.Failed] carries the cached counts so the picker keeps working.
     * One refresh at a time: a caller that arrives mid-fetch gets the cache as it stands.
     */
    suspend fun refresh(
        force: Boolean = false,
        now: Long = System.currentTimeMillis(),
        fetch: suspend (String?) -> CatalogFetch = { etag -> defaultFetch(etag) },
    ): CatalogRefresh {
        if (!refreshMutex.tryLock()) {
            val current = providers()
            return CatalogRefresh.Cached(
                current.size, current.sumOf { it.models.size }, meta.fetchedAt,
            )
        }
        try {
            return refreshLocked(force, now, fetch)
        } finally {
            refreshMutex.unlock()
        }
    }

    private suspend fun refreshLocked(
        force: Boolean,
        now: Long,
        fetch: suspend (String?) -> CatalogFetch,
    ): CatalogRefresh = withContext(Dispatchers.IO) {
        val current = providers()
        val counts = current.size to current.sumOf { it.models.size }
        if (!force && !meta.isStale(now) && current.isNotEmpty()) {
            return@withContext CatalogRefresh.Cached(counts.first, counts.second, meta.fetchedAt)
        }
        val etag = if (force) null else meta.etag
        when (val outcome = fetch(etag)) {
            CatalogFetch.NotModified ->
                CatalogRefresh.Cached(counts.first, counts.second, meta.fetchedAt)
            is CatalogFetch.Failed ->
                CatalogRefresh.Failed(outcome.message, counts.first, counts.second)
            is CatalogFetch.Fresh -> {
                if (outcome.body.length > ModelCatalog.MAX_CATALOG_BYTES) {
                    CatalogRefresh.Failed(
                        "The catalogue is too large", counts.first, counts.second,
                    )
                } else {
                    val document = runCatching { JSONObject(outcome.body) }.getOrNull()
                    if (document == null) {
                        CatalogRefresh.Failed(
                            "The catalogue is not valid JSON", counts.first, counts.second,
                        )
                    } else {
                        val projected = projectModelsDev(document)
                        saveCache(projected, Meta(outcome.etag, now))
                        CatalogRefresh.Updated(
                            projected.size, projected.sumOf { it.models.size }, now,
                        )
                    }
                }
            }
        }
    }

    private suspend fun defaultFetch(etag: String?): CatalogFetch = withContext(Dispatchers.IO) {
        val connection = (URL(ModelCatalog.MODELS_DEV_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "TheReader (Android catalogue)")
            etag?.let { setRequestProperty("If-None-Match", it) }
        }
        try {
            val code = connection.responseCode
            when (code) {
                304 -> CatalogFetch.NotModified
                in 200..299 -> {
                    val body = connection.inputStream.readBytes().toString(Charsets.UTF_8)
                    CatalogFetch.Fresh(connection.getHeaderField("ETag"), body)
                }
                else -> CatalogFetch.Failed("models.dev answered $code")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            CatalogFetch.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            connection.disconnect()
        }
    }

    private fun loadCache(): Pair<List<CatalogProvider>, Meta> {
        if (!file.isFile) return emptyList<CatalogProvider>() to Meta(null, 0L)
        return runCatching {
            val root = JSONObject(file.readText())
            val array = root.optJSONArray("providers") ?: JSONArray()
            val providers = (0 until array.length()).mapNotNull { i ->
                val item = array.optJSONObject(i) ?: return@mapNotNull null
                val modelsArray = item.optJSONArray("models") ?: JSONArray()
                val models = (0 until modelsArray.length()).mapNotNull { j ->
                    val m = modelsArray.optJSONObject(j) ?: return@mapNotNull null
                    val levels = m.optJSONArray("levels")
                    CatalogModel(
                        id = m.optString("id"),
                        name = m.optString("name").ifBlank { m.optString("id") },
                        reasoning = m.optBoolean("reasoning", false),
                        temperatureSupported = m.optBoolean("temp", true),
                        contextWindow = m.optIntOrNull("ctx"),
                        maxOutput = m.optIntOrNull("out"),
                        effortLevels = if (levels == null) {
                            emptyList()
                        } else {
                            (0 until levels.length()).map { levels.optString(it) }
                        },
                    )
                }
                CatalogProvider(
                    id = item.optString("id"),
                    name = item.optString("name").ifBlank { item.optString("id") },
                    apiBase = item.optString("api").ifBlank { null },
                    envVars = item.optJSONArray("env")?.let { env ->
                        (0 until env.length()).map { env.optString(it) }
                    }.orEmpty(),
                    wire = runCatching { WireKind.valueOf(item.optString("wire")) }
                        .getOrDefault(WireKind.UNSUPPORTED),
                    models = models,
                )
            }
            providers to Meta(
                root.optString("etag").ifBlank { null },
                root.optLong("fetchedAt", 0L),
            )
        }.getOrDefault(emptyList<CatalogProvider>() to Meta(null, 0L))
    }

    private fun saveCache(providers: List<CatalogProvider>, newMeta: Meta) {
        val array = JSONArray()
        providers.forEach { provider ->
            val models = JSONArray()
            provider.models.forEach { model ->
                models.put(
                    JSONObject()
                        .put("id", model.id)
                        .put("name", model.name)
                        .apply { if (model.reasoning) put("reasoning", true) }
                        .apply { if (!model.temperatureSupported) put("temp", false) }
                        .apply { model.contextWindow?.let { put("ctx", it) } }
                        .apply { model.maxOutput?.let { put("out", it) } }
                        .apply {
                            if (model.effortLevels.isNotEmpty()) {
                                put("levels", JSONArray(model.effortLevels))
                            }
                        },
                )
            }
            array.put(
                JSONObject()
                    .put("id", provider.id)
                    .put("name", provider.name)
                    .apply { provider.apiBase?.let { put("api", it) } }
                    .put("wire", provider.wire.name)
                    .apply {
                        if (provider.envVars.isNotEmpty()) put("env", JSONArray(provider.envVars))
                    }
                    .put("models", models),
            )
        }
        val root = JSONObject()
            .apply { newMeta.etag?.let { put("etag", it) } }
            .put("fetchedAt", newMeta.fetchedAt)
            .put("providers", array)
        synchronized(this) {
            val temp = File(filesDir, "${file.name}.tmp")
            temp.writeText(root.toString())
            if (!temp.renameTo(file)) {
                file.writeText(root.toString())
                temp.delete()
            }
            cachedProviders = providers
            meta = newMeta
        }
    }
}

/** The one catalogue store per process, opened from the app's files directory. */
object ModelCatalogs {
    @Volatile
    private var shared: ModelCatalogStore? = null

    fun init(filesDir: File) {
        shared ?: synchronized(this) {
            shared ?: ModelCatalogStore(filesDir).also { shared = it }
        }
    }

    fun of(context: android.content.Context): ModelCatalogStore {
        init(context.applicationContext.filesDir)
        return shared!!
    }

    /** The named provider from the cached catalogue, or null when uncached/unknown. */
    fun provider(id: String): CatalogProvider? = shared?.provider(id)
}
