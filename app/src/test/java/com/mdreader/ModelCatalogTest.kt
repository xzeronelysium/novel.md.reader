package com.mdreader

import com.mdreader.data.CatalogFetch
import com.mdreader.data.CatalogModel
import com.mdreader.data.CatalogRefresh
import com.mdreader.data.ModelCatalogStore
import com.mdreader.data.RewriteClient
import com.mdreader.data.RewriteSettings
import com.mdreader.data.WireKind
import com.mdreader.data.effortLevelsOf
import com.mdreader.data.projectModelsDev
import com.mdreader.data.wireOf
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The models.dev projection: pi's overlay rules (effort ladders, chat-only, nothing invented). */
class ModelCatalogTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun options(vararg values: String): JSONArray =
        JSONArray().put(JSONObject().put("type", "effort").put("values", JSONArray(values)))

    @Test
    fun `effort ladders keep only the levels the model declares, none as off`() {
        assertEquals(
            listOf("off", "low", "high"),
            effortLevelsOf(options("none", "high", "low")),
        )
        assertEquals(listOf("medium"), effortLevelsOf(options("medium")))
        // A toggle/budget-only declaration states no ladder, so none is guessed.
        val toggle = JSONArray().put(JSONObject().put("type", "toggle"))
        assertEquals(emptyList<String>(), effortLevelsOf(toggle))
        assertEquals(emptyList<String>(), effortLevelsOf(null))
        // Values outside pi's ladder are not levels this client can send.
        assertEquals(emptyList<String>(), effortLevelsOf(options("banana")))
    }

    private fun document(): JSONObject = JSONObject(
        """
        {
          "anthropic": {
            "name": "Anthropic", "npm": "@ai-sdk/anthropic", "env": ["ANTHROPIC_API_KEY"],
            "models": {
              "claude-x": {
                "name": "Claude X", "reasoning": true, "temperature": false,
                "reasoning_options": [{"type": "effort", "values": ["low", "medium", "high"]}],
                "limit": {"context": 200000, "output": 8192},
                "modalities": {"input": ["text"], "output": ["text"]}
              },
              "claude-embed": {"type": "embedding", "name": "Nope"}
            }
          },
          "deepseek": {
            "name": "DeepSeek", "api": "https://api.deepseek.com", "npm": "@ai-sdk/openai-compatible",
            "models": {"deepseek-chat": {"id": "deepseek-chat"}}
          },
          "google": {
            "name": "Google", "npm": "@ai-sdk/google",
            "models": {"gemini-x": {"name": "Gemini X", "reasoning_options": [{"type": "effort", "values": ["none", "low"]}]}}
          },
          "azure": {
            "name": "Azure", "npm": "@ai-sdk/azure",
            "models": {"gpt-x": {"name": "GPT X"}}
          },
          "empty": {"name": "Empty", "models": {"pic": {"type": "image", "name": "Pic"}}}
        }
        """.trimIndent(),
    )

    @Test
    fun `projection keeps chat models with limits, reasoning and ladders, embeddings go`() {
        val providers = projectModelsDev(document())
        // The image-only provider projects to nothing at all.
        assertEquals(listOf("anthropic", "azure", "deepseek", "google"), providers.map { it.id })

        val anthropic = providers.first { it.id == "anthropic" }
        assertEquals(WireKind.ANTHROPIC, anthropic.wire)
        assertEquals("https://api.anthropic.com/v1", anthropic.apiBase)
        assertEquals(listOf("ANTHROPIC_API_KEY"), anthropic.envVars)
        assertEquals(listOf("claude-x"), anthropic.models.map { it.id })
        val claude = anthropic.models.single()
        assertTrue(claude.reasoning)
        assertFalse(claude.temperatureSupported)
        assertEquals(200_000, claude.contextWindow)
        assertEquals(8192, claude.maxOutput)
        assertEquals(listOf("low", "medium", "high"), claude.effortLevels)
        assertTrue(anthropic.selectable)

        val deepseek = providers.first { it.id == "deepseek" }
        assertEquals(WireKind.COMPAT, deepseek.wire)
        assertEquals("https://api.deepseek.com", deepseek.apiBase)
        // A bare model entry: name falls back to the id, no ladder stated, temperature allowed.
        val chat = deepseek.models.single()
        assertEquals("deepseek-chat", chat.name)
        assertFalse(chat.reasoning)
        assertTrue(chat.temperatureSupported)
        assertNull(chat.contextWindow)

        val google = providers.first { it.id == "google" }
        assertEquals(WireKind.GOOGLE, google.wire)
        assertEquals("https://generativelanguage.googleapis.com/v1beta", google.apiBase)
        assertEquals(listOf("off", "low"), google.models.single().effortLevels)
        assertTrue(google.models.single().reasoning)

        val azure = providers.first { it.id == "azure" }
        assertEquals(WireKind.UNSUPPORTED, azure.wire)
        assertFalse(azure.selectable)
    }

    @Test
    fun `wire mapping follows the sdk package, then the base url`() {
        assertEquals(WireKind.ANTHROPIC to "https://api.anthropic.com/v1", wireOf("anthropic", "@ai-sdk/anthropic", null))
        assertEquals(WireKind.ANTHROPIC to "https://api.minimax.io/anthropic/v1", wireOf("minimax", "@ai-sdk/anthropic", "https://api.minimax.io/anthropic/v1"))
        assertEquals(WireKind.GOOGLE to "https://generativelanguage.googleapis.com/v1beta", wireOf("google", "@ai-sdk/google", null))
        assertEquals(WireKind.COMPAT to "https://api.openai.com/v1", wireOf("openai", "@ai-sdk/openai", null))
        assertEquals(WireKind.COMPAT to "https://api.groq.com/openai/v1", wireOf("groq", "@ai-sdk/groq", null))
        assertEquals(WireKind.COMPAT to "https://api.example.com/v1", wireOf("custom", "@ai-sdk/openai-compatible", "https://api.example.com/v1"))
        assertEquals(WireKind.COMPAT to "https://api.example.com/v1", wireOf("custom", null, "https://api.example.com/v1"))
        assertEquals(WireKind.UNSUPPORTED, wireOf("azure", "@ai-sdk/azure", null).first)
        assertEquals(WireKind.UNSUPPORTED, wireOf("vercel", "@ai-sdk/google-vertex/anthropic", "https://x").first)
        assertEquals(WireKind.UNSUPPORTED, wireOf("mystery", null, null).first)
    }

    @Test
    fun `refresh projects, persists and keeps the cache on failure`() = runBlocking {
        val dir = temp.newFolder()
        val store = ModelCatalogStore(dir)
        val body = document().toString()

        val first = store.refresh(force = true, now = 10_000L) { CatalogFetch.Fresh("W/\"v1\"", body) }
        assertEquals(CatalogRefresh.Updated(4, 4, 10_000L), first)
        assertEquals("W/\"v1\"", store.meta.etag)
        assertEquals(listOf("claude-x"), store.provider("anthropic")!!.models.map { it.id })

        // A fresh cache is not refetched, and the etag is what the next fetch would send.
        var calls = 0
        val cached = store.refresh(now = 20_000L) { calls++; CatalogFetch.Failed("unused") }
        assertEquals(CatalogRefresh.Cached(4, 4, 10_000L), cached)
        assertEquals(0, calls)

        // Forced, the server says not-modified and the cache stands.
        val notModified = store.refresh(force = true, now = 30_000L) { etag ->
            assertEquals(null, etag) // forced refreshes fetch unconditionally, as pi's does
            CatalogFetch.NotModified
        }
        assertEquals(CatalogRefresh.Cached(4, 4, 10_000L), notModified)

        // A failure also keeps the last good catalogue, with its counts.
        val failed = store.refresh(force = true, now = 40_000L) { CatalogFetch.Failed("offline") }
        assertEquals(CatalogRefresh.Failed("offline", 4, 4), failed)
        assertEquals(4, store.providers().size)

        // And the cache survives a cold store over the same folder.
        val reopened = ModelCatalogStore(dir)
        assertEquals("anthropic", reopened.providers().first().id)
        assertEquals("W/\"v1\"", reopened.meta.etag)
        assertEquals(10_000L, reopened.meta.fetchedAt)
        assertEquals(listOf("low", "medium", "high"), reopened.provider("anthropic")!!.models.single().effortLevels)
    }

    @Test
    fun `anthropic bodies trade temperature for thinking and clamp the budget`() {
        val settings = RewriteSettings(provider = "anthropic", model = "claude-x", effort = "high")
        val model = CatalogModel("claude-x", "Claude X", reasoning = true, maxOutput = 8192)

        val thinking = JSONObject(RewriteClient.anthropicBody(settings, model, "sys", "user", 0.2))
        assertEquals(8192, thinking.getInt("max_tokens"))
        assertEquals("sys", thinking.getString("system"))
        // Budget clamps under the output cap, and temperature goes when thinking is on.
        assertEquals(7168, thinking.getJSONObject("thinking").getInt("budget_tokens"))
        assertFalse(thinking.has("temperature"))

        val plain = JSONObject(
            RewriteClient.anthropicBody(settings.copy(effort = ""), model, "sys", "user", 0.2),
        )
        assertFalse(plain.has("thinking"))
        assertEquals(0.2, plain.getDouble("temperature"), 0.0)

        // A model that refuses temperatures never gets one even without thinking.
        val fixed = CatalogModel("claude-x", "Claude X", temperatureSupported = false)
        val noTemp = JSONObject(
            RewriteClient.anthropicBody(settings.copy(effort = ""), fixed, "sys", "user", 0.2),
        )
        assertFalse(noTemp.has("temperature"))
    }

    @Test
    fun `compat effort mapping and google bodies`() {
        assertNull(RewriteClient.compatEffort("off"))
        assertNull(RewriteClient.compatEffort("none"))
        assertEquals("high", RewriteClient.compatEffort("xhigh"))
        assertEquals("high", RewriteClient.compatEffort("max"))
        assertEquals("low", RewriteClient.compatEffort("low"))

        val settings = RewriteSettings(provider = "google", model = "gemini-x")
        val model = CatalogModel("gemini-x", "Gemini X", maxOutput = 2048)
        val body = JSONObject(RewriteClient.googleBody(settings, model, "sys", "user", 0.7))
        assertEquals("sys", body.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text"))
        assertEquals("user", body.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"))
        assertEquals(2048, body.getJSONObject("generationConfig").getInt("maxOutputTokens"))
    }

    @Test
    fun `stream deltas read anthropic and google shapes`() {
        assertEquals(
            "ab",
            RewriteClient.anthropicDeltaOf(
                """data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"ab"}}""",
            ),
        )
        assertNull(RewriteClient.anthropicDeltaOf("""data: {"type":"message_start"}"""))
        assertNull(RewriteClient.anthropicDeltaOf("event: ping"))
        assertEquals(
            "The provider stopped: overloaded",
            RewriteClient.anthropicErrorOf("""data: {"type":"error","error":{"message":"overloaded"}}"""),
        )
        assertEquals(
            "ab",
            RewriteClient.googleDeltaOf(
                """data: {"candidates":[{"content":{"parts":[{"text":"a"},{"text":"b"}]}}]}""",
            ),
        )
        assertNull(RewriteClient.googleDeltaOf("""data: {"candidates":[]}"""))
    }
}
