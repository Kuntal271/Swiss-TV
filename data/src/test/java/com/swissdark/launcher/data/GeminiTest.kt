package com.swissdark.launcher.data

import com.swissdark.launcher.domain.AskAnswer
import com.swissdark.launcher.domain.AskException
import com.swissdark.launcher.domain.AskTurn
import com.swissdark.launcher.domain.MediaType
import com.swissdark.launcher.domain.SearchHit
import com.swissdark.launcher.domain.TitleRef
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class GeminiTest {
    private fun body(inner: String, extra: String = "") =
        """{"candidates":[{"content":{"role":"model","parts":[{"text":"hmm","thought":true},{"text":${JsonPrimitive(inner)}}]},"finishReason":"STOP"$extra}]}"""

    private fun title(id: Int, type: MediaType, name: String, meta: String) =
        SearchHit.Title(TitleRef(id, type, name), null, null, meta, null, false)

    @Test fun parse_answerTitlesFollowUpsSources() {
        val r = GeminiJson.parse(
            body(
                """{"answer":" Try these. ","titles":[{"name":"Drishyam","type":"movie","year":"2015"},{"name":"","type":"tv"},{"name":"Panchayat","type":"tv","year":2020}],"followUps":["Only comedies","${"x".repeat(80)}","Only comedies"]}""",
                ""","groundingMetadata":{"groundingChunks":[{"web":{"title":"imdb.com","uri":"u"}},{"web":{"title":"imdb.com"}},{"maps":{}}]}""",
            ),
        )
        assertEquals("Try these.", r.text)
        assertEquals(listOf(Suggestion("Drishyam", MediaType.MOVIE, "2015"), Suggestion("Panchayat", MediaType.TV, "2020")), r.titles)
        assertEquals(listOf("Only comedies"), r.followUps)
        assertEquals(listOf("imdb.com"), r.sources)
    }

    @Test fun parse_fencedJson() = assertEquals("Hi", GeminiJson.parse(body("```json\n{\"answer\":\"Hi\"}\n```")).text)

    @Test fun parse_unusableRepliesAreAskExceptions() {
        for (b in listOf(
            "<html>", "{}", "[]", body("not json"), body("""{"answer":""}"""), body("[1]"),
            """{"promptFeedback":{"blockReason":"SAFETY"}}""",
            """{"candidates":[{"finishReason":"SAFETY"}]}""",
        )) assertThrows(b, AskException::class.java) { GeminiJson.parse(b) }
    }

    @Test fun match_exactNameThenTypeThenYear() {
        val hits = listOf(
            title(1, MediaType.TV, "Drishyam", "Series · 2015"),
            title(2, MediaType.MOVIE, "Drishyam", "Film · 2013"),
            title(3, MediaType.MOVIE, "Drishyam", "Film · 2015"),
            title(4, MediaType.MOVIE, "Drishyam 2", "Film · 2022"),
        )
        assertEquals(3, GeminiJson.match(Suggestion("Drishyam", MediaType.MOVIE, "2015"), hits)?.ref?.tmdbId)
        assertNull(GeminiJson.match(Suggestion("Drishyam 3", MediaType.MOVIE, null), hits))
        assertEquals(9, GeminiJson.match(Suggestion("Amelie", MediaType.MOVIE, null), listOf(title(9, MediaType.MOVIE, "Amélie", "Film")))?.ref?.tmdbId)
    }

    @Test fun request_historyAndSearchTool() {
        val h = List(6) { AskTurn("q$it", AskAnswer("a$it", listOf(title(1, MediaType.TV, "Dark", "")), emptyList(), emptyList())) }
        val r = GeminiJson.request("now", h, listOf("Netflix"), "India", LocalDate.of(2026, 12, 25), search = true)
        val roles = r.arr("contents").map { it.jsonObject.str("role") }
        assertEquals(List(4) { listOf("user", "model") }.flatten() + "user", roles)
        fun text(o: JsonObject) = (o.arr("parts").single() as JsonObject).str("text")!!
        assertEquals("q2", text(r.arr("contents").first().jsonObject))
        assertTrue("Dark" in text(r.arr("contents")[1].jsonObject))
        assertTrue("Netflix" in text(r.obj("systemInstruction")!!) && "2026-12-25" in text(r.obj("systemInstruction")!!))
        assertTrue("tools" in r)
        assertFalse("tools" in GeminiJson.request("now", h, emptyList(), "India", LocalDate.now(), search = false))
    }

    @Test fun failure_badKeyArrivesAs400() {
        assertTrue("key" in GeminiJson.failure(400, """{"error":{"message":"API key not valid. Please pass a valid API key."}}"""))
        assertTrue(GeminiJson.badKey(400, "API key not valid") && !GeminiJson.badKey(400, "Invalid argument") && !GeminiJson.badKey(429, "quota"))
        assertTrue("400" in GeminiJson.failure(400, """{"error":{"message":"Invalid argument"}}"""))
    }
}
