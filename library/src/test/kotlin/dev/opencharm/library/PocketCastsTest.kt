package dev.opencharm.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PocketCastsTest {
    private class Fake(val routes: Map<String, (Map<String, String>, String?) -> Pair<Int, String>>) : Http {
        val calls = ArrayList<Triple<String, String, String?>>()
        override fun send(method: String, url: String, headers: Map<String, String>, body: String?): Http.Response {
            calls.add(Triple(method, url, body))
            val hit = routes.entries.firstOrNull { url.endsWith(it.key) || url.contains(it.key + "?") } ?: return Http.Response(404, "")
            val (c, b) = hit.value(headers, body)
            return Http.Response(c, b)
        }
    }

    private val login = PocketCasts.Login("ACC", "REF", "a@b.c")

    private val feed = """{"podcast":{"uuid":"P1","title":"The Show","author":"Host","episodes":[
        {"uuid":"E1","title":"Old","url":"https://x/1.mp3","duration":1000,"published":"2026-01-01T00:00:00Z"},
        {"uuid":"E2","title":"New","url":"https://x/2.mp3","duration":2000,"published":"2026-12-01T00:00:00Z"},
        {"uuid":"E3","title":"Gone","url":"https://x/3.mp3","duration":10,"published":"2026-06-01T00:00:00Z"}]}}"""

    @Test fun signInKeepsTokens() {
        val f = Fake(mapOf("/user/login_pocket_casts" to { _, b ->
            assertTrue(b!!.contains("\"scope\":\"mobile\"")); 200 to """{"email":"a@b.c","uuid":"U","isNew":false,"accessToken":"ACC","refreshToken":"REF","tokenType":"Bearer","expiresIn":3600}""" }))
        val l = PocketCasts.signIn(f, " a@b.c ", "p@ss")
        assertEquals(login, l)
        assertFalse(l.encode().contains("p@ss"))
        assertEquals(l, PocketCasts.Login.decode(l.encode()))
    }

    @Test fun wrongPassword() {
        val f = Fake(mapOf("/user/login_pocket_casts" to { _, _ -> 401 to """{"errorMessage":"Email not found"}""" }))
        assertTrue(assertFailsWith<LibraryException> { PocketCasts.signIn(f, "a", "b") }.message!!.contains("didn't accept"))
    }

    @Test fun showsGetTitlesFromTheCacheWhenTheListHasNone() {
        val f = Fake(mapOf(
            "/user/podcast/list" to { _, _ -> 200 to """{"podcasts":[{"uuid":"P1"},{"uuid":"P2","title":"Another","author":"Z"}]}""" },
            "/mobile/podcast/full/P1" to { _, _ -> 200 to feed },
        ))
        assertEquals(listOf(PocketCasts.Show("P1", "The Show", "Host"), PocketCasts.Show("P2", "Another", "Z")), PocketCasts(f, login).shows())
    }

    @Test fun episodesNewestFirstWithYourPlace() {
        val f = Fake(mapOf(
            "/mobile/podcast/full/P1" to { _, _ -> 200 to feed },
            "/user/podcast/episodes" to { _, _ -> 200 to """{"episodes":[{"uuid":"E2","playingStatus":2,"playedUpTo":600,"duration":2000},
                {"uuid":"E1","playingStatus":3,"playedUpTo":1000},{"uuid":"E3","isDeleted":true}]}""" },
        ))
        val eps = PocketCasts(f, login).episodes("P1")
        assertEquals(listOf("E2", "E1"), eps.map { it.uuid })
        assertEquals(600_000L, eps[0].playedMs); assertEquals(600_000L, eps[0].track().startMs)
        assertTrue(eps[1].played); assertEquals(0L, eps[1].track().startMs)
        assertEquals("The Show", eps[0].showTitle)
        assertEquals("/sdcard/x.mp3", eps[0].track("/sdcard/x.mp3").url)
    }

    @Test fun refreshesAndRetries() {
        var saved: PocketCasts.Login? = null
        val f = Fake(mapOf(
            "/user/token" to { _, b -> assertTrue(b!!.contains("\"refresh_token\":\"REF\"")); 200 to """{"accessToken":"ACC2","refreshToken":"REF2"}""" },
            "/user/new_releases" to { h, _ -> if (h["Authorization"] == "Bearer ACC2") 200 to
                """{"episodes":[{"uuid":"E9","podcastUuid":"P1","podcastTitle":"The Show","title":"Fresh","url":"https://x/9.mp3","duration":60,"playedUpTo":0,"playingStatus":1}]}""" else 401 to "" },
        ))
        val pc = PocketCasts(f, login) { saved = it }
        assertEquals("Fresh", pc.newReleases().single().title)
        assertEquals("ACC2", saved!!.access)
    }

    @Test fun updateSendsSecondsAndStatus() {
        val f = Fake(mapOf("/sync/update_episode" to { _, _ -> 200 to "" }))
        val t = Track("episode:E2", "New", "The Show", "P1", 2_000_000, "u")
        PocketCasts(f, login).update(t, 601_500, played = false)
        val b = f.calls.single().third!!
        assertTrue(b.contains("\"uuid\":\"E2\"")); assertTrue(b.contains("\"podcast\":\"P1\""))
        assertTrue(b.contains("\"position\":601")); assertTrue(b.contains("\"status\":2"))
    }

    private fun ordered(gridOrder: Int?): List<String> {
        val list = """{"podcasts":[
            {"uuid":"A","title":"The Zebra Show","sortPosition":2,"dateAdded":"2024-01-01T00:00:00Z","lastEpisodePublished":"2026-12-01T00:00:00Z"},
            {"uuid":"B","title":"Ámbar","sortPosition":0,"dateAdded":"2025-01-01T00:00:00Z","lastEpisodePublished":"2026-11-01T00:00:00Z"},
            {"uuid":"C","title":"Middle","sortPosition":1,"dateAdded":"2023-01-01T00:00:00Z","lastEpisodePublished":"2026-12-10T00:00:00Z","folderUuid":"F"},
            {"uuid":"D","title":"Delta","sortPosition":0,"dateAdded":"2022-01-01T00:00:00Z","lastEpisodePublished":"2026-01-01T00:00:00Z","folderUuid":"F"}],
          "folders":[{"folderUuid":"F","name":"Folder","sortPosition":1,"dateAdded":"2024-06-01T00:00:00Z","podcastsSortType":1}]}"""
        val f = Fake(mapOf("/user/podcast/list" to { _, _ -> 200 to list },
            "/user/named_settings/update" to { _, _ -> if (gridOrder == null) 500 to "" else 200 to """{"gridOrder":{"value":$gridOrder,"changed":false}}""" }))
        return PocketCasts(f, PocketCasts.Login("ACC", "REF")).shows().map { it.uuid }
    }

    @Test fun showsComeInThePhonesOrder() {
        assertEquals(listOf("B", "D", "C", "A"), ordered(PocketCasts.SORT_DRAG_DROP)) // folder at 1, its shows by name
        assertEquals(listOf("B", "D", "C", "A"), ordered(PocketCasts.SORT_NAME)) // Ámbar, Folder, Zebra (no "The")
        assertEquals(listOf("D", "C", "A", "B"), ordered(PocketCasts.SORT_LATEST_EPISODE)) // folder's newest is Dec 10
        assertEquals(listOf("B", "D", "C", "A"), ordered(PocketCasts.SORT_DATE_ADDED))
        assertEquals(listOf("B", "D", "C", "A"), ordered(null)) // setting unavailable: date added
    }

    @Test fun episodeActionsReachTheAccount() {
        val f = Fake(mapOf("/sync/update_episode" to { _, _ -> 200 to "{}" }, "/up_next/sync" to { _, _ -> 200 to "{}" }))
        val pc = PocketCasts(f, PocketCasts.Login("ACC", "REF"))
        val e = PocketCasts.Episode("E1", "P1", "Ep", "Show", "https://x/1.mp3", 600_000, 300_000, PocketCasts.IN_PROGRESS, "2026-12-01T00:00:00Z")
        pc.setStatus(e, 0, PocketCasts.UNPLAYED)
        pc.changeUpNext(e, PocketCasts.UP_NEXT_LAST)
        val status = f.calls.first { it.second.endsWith("/sync/update_episode") }.third!!
        assertTrue(status.contains("\"position\":0") && status.contains("\"status\":1") && status.contains("\"podcast\":\"P1\""))
        val up = f.calls.first { it.second.endsWith("/up_next/sync") }.third!!
        assertTrue(up.contains("\"action\":3") && up.contains("\"uuid\":\"E1\"") && up.contains("\"url\":\"https://x/1.mp3\""))
    }
}
