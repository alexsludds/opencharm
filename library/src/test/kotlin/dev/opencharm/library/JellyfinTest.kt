package dev.opencharm.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JellyfinTest {
    private class Fake(val routes: Map<String, Pair<Int, String>>) : Http {
        val calls = ArrayList<Triple<String, String, Map<String, String>>>()
        var lastBody: String? = null
        override fun send(method: String, url: String, headers: Map<String, String>, body: String?): Http.Response {
            calls.add(Triple(method, url, headers)); lastBody = body
            val hit = routes.entries.firstOrNull { url.contains(it.key) } ?: return Http.Response(404, "")
            return Http.Response(hit.value.first, hit.value.second)
        }
    }

    private val login = Jellyfin.Login("http://jf:8096", "U1", "TOK", "alex")

    @Test fun signInKeepsTheTokenNotThePassword() {
        val f = Fake(mapOf("/Users/AuthenticateByName" to (200 to """{"User":{"Id":"U1","Name":"alex"},"AccessToken":"TOK"}""")))
        val l = Jellyfin.signIn(f, "jf:8096/", "alex", "p@ss Word", "dev1")
        assertEquals(Jellyfin.Login("http://jf:8096", "U1", "TOK", "alex"), l)
        assertEquals("http://jf:8096/Users/AuthenticateByName", f.calls[0].second)
        assertTrue(f.lastBody!!.contains("\"Pw\":\"p@ss Word\""))
        assertFalse(l.encode().contains("p@ss"))
        assertEquals(l, Jellyfin.Login.decode(l.encode()))
    }

    @Test fun httpThatRedirectsToHttpsSignsInOverHttps() {
        val ok = 200 to """{"User":{"Id":"U1","Name":"alex"},"AccessToken":"TOK"}"""
        val f = object : Http {
            val urls = ArrayList<String>()
            override fun send(method: String, url: String, headers: Map<String, String>, body: String?): Http.Response {
                urls.add(url)
                return if (url.startsWith("http://")) Http.Response(308, "") else Http.Response(ok.first, ok.second)
            }
        }
        val l = Jellyfin.signIn(f, "jellyfin.example.com", "alex", "pw", "dev1")
        assertEquals("https://jellyfin.example.com", l.url)
        assertEquals(listOf("http://jellyfin.example.com/Users/AuthenticateByName", "https://jellyfin.example.com/Users/AuthenticateByName"), f.urls)
    }

    @Test fun unreachableSaysSo() {
        val f = Http { _, _, _, _ -> throw java.io.IOException("no route") }
        val e = assertFailsWith<LibraryException> { Jellyfin.signIn(f, "nas:8096", "a", "b", "d") }
        assertEquals("Couldn't reach http://nas:8096", e.message)
    }

    @Test fun wrongPasswordSaysSo() {
        val f = Fake(mapOf("/Users/AuthenticateByName" to (401 to "")))
        val e = assertFailsWith<LibraryException> { Jellyfin.signIn(f, "http://jf", "a", "b", "d") }
        assertTrue(e.message!!.contains("didn't accept"))
    }

    @Test fun albumsArtistsAndTracks() {
        val f = Fake(mapOf(
            "IncludeItemTypes=MusicAlbum&Recursive=true&SortBy=SortName" to (200 to
                """{"Items":[{"Id":"A1","Name":"Blue","Type":"MusicAlbum","AlbumArtist":"Joni"},{"Id":"X","Name":"Odd","Type":"Folder"}],"TotalRecordCount":2}"""),
            "ParentId=A1&IncludeItemTypes=Audio" to (200 to
                """{"Items":[{"Id":"S1","Name":"All I Want","Type":"Audio","Album":"Blue","Artists":["Joni Mitchell"],"RunTimeTicks":2140000000}]}"""),
        ))
        val j = Jellyfin(f, login, "dev1")
        val albums = j.albums()
        assertEquals(listOf(Entry("album:A1", "Blue", "Joni", browsable = true, playable = true)), albums)
        assertTrue(f.calls[0].third["Authorization"]!!.contains("Token=\"TOK\""))
        val t = j.tracks("album:A1").single()
        assertEquals("song:S1", t.id); assertEquals("Joni Mitchell", t.artist); assertEquals(214_000L, t.durationMs)
        assertTrue(t.url.startsWith("http://jf:8096/Audio/S1/universal?"))
        assertTrue(t.url.contains("ApiKey=TOK") && t.url.contains("api_key=TOK"))
    }

    @Test fun latestIsAPlainArray() {
        val f = Fake(mapOf("/Items/Latest" to (200 to """[{"Id":"A2","Name":"Hejira","Type":"MusicAlbum"}]""")))
        assertEquals("album:A2", Jellyfin(f, login, "d").recentAlbums().single().id)
    }

    @Test fun signedOutMeansSignInAgain() {
        val f = Fake(mapOf("/Items" to (401 to "")))
        val e = assertFailsWith<LibraryException> { Jellyfin(f, login, "d").albums() }
        assertTrue(e.message!!.contains("Sign in again"))
    }

    @Test fun searchEncodesTheQuery() {
        val f = Fake(mapOf("searchTerm=" to (200 to """{"Items":[{"Id":"R1","Name":"Joni","Type":"MusicArtist"}]}""")))
        val r = Jellyfin(f, login, "d").search("joni & co")
        assertEquals("artist:R1", r.single().id)
        assertTrue(f.calls[0].second.contains("searchTerm=joni%20%26%20co"))
    }
}
