package dev.opencharm.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AudiobookshelfTest {
    /** Answers by the first matching path; a route can answer differently once the token has been refreshed. */
    private class Fake(val routes: MutableMap<String, (Map<String, String>, String?) -> Pair<Int, String>>) : Http {
        val calls = ArrayList<Triple<String, String, String?>>()
        override fun send(method: String, url: String, headers: Map<String, String>, body: String?): Http.Response {
            calls.add(Triple(method, url, body))
            val hit = routes.entries.firstOrNull { url.contains(it.key) } ?: return Http.Response(404, "")
            val (c, b) = hit.value(headers, body)
            return Http.Response(c, b)
        }
    }

    private val login = Audiobookshelf.Login("http://abs:13378", "U1", "L1", "ACC", "REF", null, "alex")

    @Test fun signInKeepsTokensNotThePassword() {
        var hdr: Map<String, String> = emptyMap()
        val f = Fake(mutableMapOf("/login" to { h, _ -> hdr = h; 200 to
            """{"user":{"id":"U1","username":"alex","token":"OLD","accessToken":"ACC","refreshToken":"REF"},"userDefaultLibraryId":"L1"}""" }))
        val l = Audiobookshelf.signIn(f, "http://abs:13378", "alex", "p@ss")
        assertEquals("true", hdr["x-return-tokens"])
        assertEquals(Audiobookshelf.Login("http://abs:13378", "U1", "L1", "ACC", "REF", "OLD", "alex"), l)
        assertEquals("ACC", l.token)
        assertFalse(l.encode().contains("p@ss"))
        assertEquals(l, Audiobookshelf.Login.decode(l.encode()))
    }

    @Test fun olderServersGiveOneToken() {
        val f = Fake(mutableMapOf("/login" to { _, _ -> 200 to """{"user":{"id":"U1","token":"OLD"},"userDefaultLibraryId":"L1"}""" }))
        val l = Audiobookshelf.signIn(f, "http://abs", "a", "b")
        assertNull(l.access); assertEquals("OLD", l.token)
    }

    @Test fun wrongPassword() {
        val f = Fake(mutableMapOf("/login" to { _, _ -> 401 to "Unauthorized" }))
        assertTrue(assertFailsWith<LibraryException> { Audiobookshelf.signIn(f, "http://abs", "a", "b") }.message!!.contains("didn't accept"))
    }

    @Test fun refreshesAnExpiredTokenAndKeepsTheNewOnes() {
        var saved: Audiobookshelf.Login? = null
        val f = Fake(mutableMapOf(
            "/auth/refresh" to { h, _ -> if (h["x-refresh-token"] == "REF") 200 to """{"user":{"accessToken":"ACC2","refreshToken":"REF2"}}""" else 401 to "" },
            "/api/me/items-in-progress" to { h, _ -> if (h["Authorization"] == "Bearer ACC2") 200 to
                """{"libraryItems":[{"id":"B1","mediaType":"book","media":{"metadata":{"title":"Dune","authorName":"Frank Herbert"},"duration":75600.5}},
                    {"id":"P1","mediaType":"podcast","media":{"metadata":{"title":"A show"}}}]}""" else 401 to "" },
        ))
        val a = Audiobookshelf(f, login, "dev") { saved = it }
        val books = a.inProgress()
        assertEquals(listOf(Entry("book:B1", "Dune", "Frank Herbert", browsable = true, playable = true, durationMs = 75_600_500, image = "abs:/api/items/B1/cover?width=400&format=jpeg")), books)
        assertEquals("ACC2", saved!!.access); assertEquals("REF2", saved!!.refresh)
    }

    @Test fun signedOutWhenRefreshFails() {
        val f = Fake(mutableMapOf("/auth/refresh" to { _, _ -> 401 to "" }, "/api/" to { _, _ -> 401 to "" }))
        assertTrue(assertFailsWith<LibraryException> { Audiobookshelf(f, login, "d").recent() }.message!!.contains("Sign in again"))
    }

    @Test fun openABookSplitIntoFiles() {
        val f = Fake(mutableMapOf("/api/items/B1/play" to { _, body ->
            assertTrue(body!!.contains("\"forceDirectPlay\":true")); assertTrue(body.contains("\"deviceId\":\"dev\""))
            200 to """{"id":"S1","libraryItemId":"B1","displayTitle":"Dune","displayAuthor":"Frank Herbert","duration":200,"currentTime":130.5,
              "chapters":[{"id":0,"start":0,"end":90,"title":"One"},{"id":1,"start":90,"end":200,"title":"Two"}],
              "audioTracks":[{"index":1,"startOffset":0,"duration":100,"contentUrl":"/api/items/B1/file/11"},
                             {"index":2,"startOffset":100,"duration":100,"contentUrl":"/api/items/B1/file/12"}]}""" }))
        val a = Audiobookshelf(f, login, "dev")
        val s = a.open("book:B1")
        assertEquals(130_500L, s.currentMs); assertEquals("Two", s.chapterAt(s.currentMs)!!.title)
        assertEquals(1 to 30_500L, s.locate(130_500))
        val t = a.tracks(s)
        assertEquals(1, t.size)
        assertEquals(30_500L, t[0].startMs); assertEquals(100_000L, t[0].offsetMs)
        assertEquals("http://abs:13378/api/items/B1/file/12?token=ACC", a.resolve(t[0].url))
        assertEquals(2, a.tracks(s, 0).size)
    }

    @Test fun syncSendsSeconds() {
        val f = Fake(mutableMapOf("/api/session/S1/sync" to { _, _ -> 200 to "" }))
        Audiobookshelf(f, login, "d").sync("S1", 130_500, 15, 200_000)
        val body = f.calls.single().third!!
        assertTrue(body.contains("\"currentTime\":130.5")); assertTrue(body.contains("\"timeListened\":15"))
    }

    @Test fun findsTheBookLibraryWhenNoneIsSet() {
        val f = Fake(mutableMapOf(
            "/api/libraries/L9/items" to { _, _ -> 200 to """{"results":[{"id":"B2","mediaType":"book","media":{"metadata":{"title":"Emma"},"duration":10}}],"total":1}""" },
            "/api/libraries" to { _, _ -> 200 to """{"libraries":[{"id":"L8","name":"Pods","mediaType":"podcast"},{"id":"L9","name":"Books","mediaType":"book"}]}""" },
        ))
        val a = Audiobookshelf(f, login.copy(libraryId = null), "d")
        assertEquals("book:B2", a.books().single().id)
        assertEquals("L9", a.login.libraryId)
    }
}
