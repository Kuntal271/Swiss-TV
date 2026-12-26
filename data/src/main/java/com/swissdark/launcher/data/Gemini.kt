package com.swissdark.launcher.data

import com.swissdark.launcher.domain.AskAnswer
import com.swissdark.launcher.domain.AskEngine
import com.swissdark.launcher.domain.AskException
import com.swissdark.launcher.domain.AskTurn
import com.swissdark.launcher.domain.MediaType
import com.swissdark.launcher.domain.SearchEngine
import com.swissdark.launcher.domain.SearchHit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.LocalDate
import java.util.Locale
import java.util.concurrent.TimeUnit

/** A film or series Gemini named; looked up in the title catalogue before it is shown. */
internal data class Suggestion(val name: String, val type: MediaType, val year: String?)

internal class GeminiReply(val text: String, val titles: List<Suggestion>, val followUps: List<String>, val sources: List<String>)

/** Request and response JSON of generateContent, kept apart from the network for tests. */
internal object GeminiJson {
    const val MAX_TITLES = 4
    const val MAX_FOLLOW_UPS = 3
    private const val HISTORY = 4
    private const val FOLLOW_UP_CHARS = 44
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun request(question: String, history: List<AskTurn>, services: List<String>, country: String, today: LocalDate, search: Boolean): JsonObject = buildJsonObject {
        putJsonObject("systemInstruction") { parts(instruction(services, country, today)) }
        putJsonArray("contents") {
            for (t in history.takeLast(HISTORY)) {
                addJsonObject { put("role", "user"); parts(t.question) }
                addJsonObject {
                    put("role", "model")
                    val shown = t.answer.titles.joinToString { it.ref.name }
                    parts(t.answer.text + if (shown.isEmpty()) "" else "\nTitles shown: $shown")
                }
            }
            addJsonObject { put("role", "user"); parts(question) }
        }
        if (search) putJsonArray("tools") { addJsonObject { putJsonObject("googleSearch") {} } }
        put("store", false)
        putJsonObject("generationConfig") {
            putJsonObject("thinkingConfig") { put("thinkingLevel", "LOW") }
            put("responseMimeType", "application/json")
            put("responseJsonSchema", schema)
        }
    }

    private fun JsonObjectBuilder.parts(text: String) = putJsonArray("parts") { addJsonObject { put("text", text) } }

    private fun instruction(services: List<String>, country: String, today: LocalDate) =
        """
        You answer questions on a TV home screen, read from across a room. Today is $today. Country: $country.
        The viewer's streaming services: ${services.joinToString().ifEmpty { "not known" }}.
        answer: plain text, no markdown, at most 60 words, in the language of the question. Do not list the titles again there.
        titles: when films or series are relevant, up to $MAX_TITLES real ones, best first, by their original release name in Latin script; else empty.
        Prefer titles likely to be on the viewer's services, but never state where something streams: the TV checks that itself.
        followUps: up to $MAX_FOLLOW_UPS short next questions the viewer could ask, at most 5 words each.
        """.trimIndent()

    private val schema = json.parseToJsonElement(
        """
        {"type":"object","required":["answer","titles","followUps"],"properties":{
          "answer":{"type":"string"},
          "titles":{"type":"array","maxItems":$MAX_TITLES,"items":{"type":"object","required":["name","type"],"properties":{
            "name":{"type":"string"},"type":{"type":"string","enum":["movie","tv"]},"year":{"type":"string","description":"Release year, e.g. 2019"}}}},
          "followUps":{"type":"array","maxItems":$MAX_FOLLOW_UPS,"items":{"type":"string"}}}}
        """,
    )

    /** Throws [AskException] when there is no usable answer (blocked, cut short, empty). */
    fun parse(body: String): GeminiReply {
        val root = try { json.parseToJsonElement(body).jsonObject } catch (_: Exception) { throw AskException(UNREADABLE) }
        if (root.obj("promptFeedback")?.str("blockReason") != null) throw AskException("Gemini won’t answer that one.")
        val c = root.arr("candidates").firstOrNull() as? JsonObject ?: throw AskException(UNREADABLE)
        val text = c.obj("content")?.arr("parts").orEmpty().filterIsInstance<JsonObject>()
            .filter { (it["thought"] as? JsonPrimitive)?.booleanOrNull != true }
            .mapNotNull { it.str("text") }.joinToString("").trim()
        if (text.isEmpty()) {
            throw AskException(if (c.str("finishReason") in BLOCKED) "Gemini won’t answer that one." else UNREADABLE)
        }
        val o = try {
            json.parseToJsonElement(text.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()).jsonObject
        } catch (_: Exception) {
            throw AskException(UNREADABLE)
        }
        val answer = o.str("answer")?.trim().orEmpty()
        if (answer.isEmpty()) throw AskException(UNREADABLE)
        return GeminiReply(
            answer,
            o.arr("titles").filterIsInstance<JsonObject>().mapNotNull { t ->
                val name = t.str("name")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val year = (t["year"] as? JsonPrimitive)?.content?.take(4)?.takeIf { y -> y.length == 4 && y.all { it.isDigit() } }
                Suggestion(name, if (t.str("type") == "movie") MediaType.MOVIE else MediaType.TV, year)
            }.take(MAX_TITLES),
            // Longer ones would not fit three to a row.
            o.arr("followUps").mapNotNull { (it as? JsonPrimitive)?.content?.trim() }
                .filter { it.isNotEmpty() && it.length <= FOLLOW_UP_CHARS }.distinct().take(MAX_FOLLOW_UPS),
            c.obj("groundingMetadata")?.arr("groundingChunks").orEmpty()
                .mapNotNull { (it as? JsonObject)?.obj("web")?.str("title") }.distinct().take(3),
        )
    }

    /** Google sends a bad key as 400, not 401. */
    fun badKey(code: Int, body: String): Boolean = code == 401 || code == 403 || (code == 400 && "API key" in body)

    /** What to show for a failed request. */
    fun failure(code: Int, body: String): String = when {
        badKey(code, body) -> "Gemini refused the key."
        code == 429 -> "The Gemini key has reached its limit. Try again later."
        code >= 500 -> "Gemini is busy. Try again in a moment."
        else -> "Gemini couldn’t answer (error $code)."
    }

    /**
     * The catalogue entry Gemini meant: same name (accents and punctuation aside), then the same
     * kind, then the same year where the catalogue shows one. Null rather than a near miss:
     * opening the wrong film is worse than showing one fewer.
     */
    fun match(s: Suggestion, hits: List<SearchHit>): SearchHit.Title? {
        val n = LocalIndex.normalize(s.name)
        return hits.filterIsInstance<SearchHit.Title>()
            .filter { LocalIndex.normalize(it.ref.name) == n }
            .maxByOrNull { (if (it.ref.type == s.type) 2 else 0) + (if (s.year != null && s.year in it.meta) 1 else 0) }
    }

    private const val UNREADABLE = "Gemini sent no usable answer. Try asking another way."
    private val BLOCKED = setOf("SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII", "RECITATION")
}

/**
 * Ask Gemini: the question, the last few turns, the names of the viewer's services, the country
 * and the date go to Google's Gemini API; nothing about apps or watch history does. The titles it
 * names are resolved through the launcher's own sources, so posters and where-to-watch are real.
 */
class GeminiAsk(
    http: OkHttpClient,
    private val key: () -> String,
    private val services: () -> List<String>,
    private val titles: TitleSources,
    private val search: SearchEngine,
) : AskEngine {
    // A grounded answer regularly takes longer than the 10 s that catalogue lookups get.
    private val http = http.newBuilder().readTimeout(45, TimeUnit.SECONDS).build()

    override val ready: Boolean get() = key().isNotBlank()

    override suspend fun ask(question: String, history: List<AskTurn>): AskAnswer = withContext(Dispatchers.Default) {
        if (!ready) throw AskException("No Gemini key yet.")
        val reply = GeminiJson.parse(post(question, history))
        val found = coroutineScope {
            reply.titles.map { s ->
                async {
                    try {
                        GeminiJson.match(s, titles.searchMulti(s.name))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
            }.awaitAll()
        }.filterNotNull().distinctBy { it.key }
        AskAnswer(reply.text, if (found.isEmpty()) found else search.availability(found), reply.followUps, reply.sources)
    }

    private suspend fun post(question: String, history: List<AskTurn>): String {
        var (code, body) = send(question, history, search = true)
        // Web search has its own quota (none on some keys): answer without it rather than not at all.
        if (code == 429) send(question, history, search = false).let { code = it.first; body = it.second }
        if (code !in 200..299) throw AskException(GeminiJson.failure(code, body), GeminiJson.badKey(code, body))
        return body
    }

    private suspend fun send(question: String, history: List<AskTurn>, search: Boolean): Pair<Int, String> {
        val country = Locale.getDefault().let { it.getDisplayCountry(Locale.ENGLISH).ifEmpty { "not known" } }
        val json = GeminiJson.request(question, history, services(), country, LocalDate.now(), search).toString()
        return try {
            http.fetch(
                Request.Builder().url("https://generativelanguage.googleapis.com/v1beta/models/$MODEL:generateContent")
                    .header("x-goog-api-key", key())
                    .post(json.toRequestBody("application/json".toMediaType())).build(),
            )
        } catch (_: IOException) {
            throw AskException("Can’t reach Gemini. Check the network.")
        }
    }

    private companion object {
        const val MODEL = "gemini-helium"
    }
}
