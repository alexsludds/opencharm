package dev.opencharm.app

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.opencharm.library.Audiobookshelf
import dev.opencharm.library.Http
import dev.opencharm.library.Jellyfin
import dev.opencharm.library.PocketCasts
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Screenshots of Kip's own music, audiobook and podcast screens. Pocket Casts and Audiobookshelf answer
 * from fixtures (show art and episode feeds are Pocket Casts' public ones); music uses Jellyfin's public
 * demo server when the emulator can reach it.
 */
@RunWith(AndroidJUnit4::class)
class PlayerScreensTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext.applicationContext as CharmApp
    private lateinit var scenario: ActivityScenario<LauncherActivity>
    private val shots = File(inst.targetContext.getExternalFilesDir(null), "screens").apply { mkdirs() }

    private val shows = listOf(
        "4eb5b260-c933-0134-10da-25324e2a541d" to "The Daily", "3782b780-0bc5-012e-fb02-00163e1b201c" to "This American Life",
        "f5b97290-0422-012e-f9a0-00163e1b201c" to "Radiolab", "12012c20-0423-012e-f9a0-00163e1b201c" to "Stuff You Should Know",
        "0cc43410-1d2f-012e-0175-00163e1b201c" to "99% Invisible", "c59b45b0-0bc4-012e-fb02-00163e1b201c" to "Planet Money",
        "7868f900-21de-0133-2464-059c869cc4eb" to "Hidden Brain", "c507d410-fd89-0138-4167-0acc26574db2" to "The Rest Is History",
        "3ec78c50-0d62-012e-fb9c-00163e1b201c" to "Hardcore History", "d81fbcb0-0422-012e-f9a0-00163e1b201c" to "Freakonomics Radio",
    )

    @Before fun start() {
        val real = app.sources.http
        val pc = PocketCasts(Http { method, url, headers, body ->
            when {
                url.endsWith("/user/podcast/list") -> Http.Response(200, """{"podcasts":[${shows.joinToString(",") { (u, t) -> """{"uuid":"$u","title":"$t","author":"Host"}""" }}]}""")
                url.endsWith("/user/podcast/episodes") -> Http.Response(200, """{"episodes":[]}""")
                url.contains("/mobile/podcast/full/") -> real.send(method, url, headers, body)
                else -> Http.Response(200, "{}")
            }
        }, PocketCasts.Login("A", "R"))
        val abs = Audiobookshelf(Http { _, url, _, _ ->
            fun item(id: String, t: String, a: String, h: Int) = """{"id":"$id","mediaType":"book","media":{"metadata":{"title":"$t","authorName":"$a"},"duration":${h * 3600}}}"""
            val all = listOf(item("B1", "Project Hail Mary", "Andy Weir", 16), item("B2", "Dune", "Frank Herbert", 21), item("B3", "The Hobbit", "J. R. R. Tolkien", 10),
                item("B4", "Educated", "Tara Westover", 12), item("B5", "Sapiens", "Yuval Noah Harari", 15), item("B6", "Circe", "Madeline Miller", 12))
            when {
                url.contains("items-in-progress") -> Http.Response(200, """{"libraryItems":[${all.take(2).joinToString(",")}]}""")
                url.contains("/items?") -> Http.Response(200, """{"results":[${all.joinToString(",")}],"total":6}""")
                url.contains("/play") -> Http.Response(200, """{"id":"S1","libraryItemId":"B1","displayTitle":"Project Hail Mary","displayAuthor":"Andy Weir","duration":57600,"currentTime":20000,
                  "chapters":[{"id":0,"start":0,"end":1800,"title":"Chapter 1"},{"id":1,"start":1800,"end":4000,"title":"Chapter 2"},{"id":2,"start":4000,"end":21000,"title":"Chapter 3"},{"id":3,"start":21000,"end":57600,"title":"Chapter 4"}],
                  "audioTracks":[{"index":1,"startOffset":0,"duration":57600,"contentUrl":"/x.mp3"}]}""")
                else -> Http.Response(200, "{}")
            }
        }, Audiobookshelf.Login("http://abs.test", "U", "L1", "A", "R", null, "me"), "test")
        val jf = try { Jellyfin(real, Jellyfin.signIn(real, "https://demo.jellyfin.org/stable", "demo", "", "test"), "test") } catch (_: Exception) { null }
        inst.runOnMainSync { app.sources.useForTests(jf, abs, pc) }
        app.settings.speakReplies = false
        scenario = ActivityScenario.launch(LauncherActivity::class.java)
        SystemClock.sleep(2000)
    }

    @After fun stop() { inst.runOnMainSync { app.sources.player.stop() }; scenario.close() }

    private fun shot(name: String, wait: Long = 2500) {
        SystemClock.sleep(wait)
        val b: Bitmap = inst.uiAutomation.takeScreenshot() ?: return
        File(shots, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun find(a: LauncherActivity): RoundScreen? {
        fun walk(v: android.view.View): RoundScreen? = v as? RoundScreen ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { walk(g.getChildAt(it)) } }
        return walk(a.window.decorView)
    }
    private fun tapCover(name: String) = scenario.onActivity { a ->
        fun walk(v: android.view.View): android.view.View? = if (v.contentDescription == name) v else (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { walk(g.getChildAt(it)) } }
        walk(a.window.decorView)?.performClick()
    }

    @Test fun podcasts() {
        scenario.onActivity { it.showPodcasts() }
        shot("p1-podcasts", 5000)
        tapCover("99% Invisible")
        shot("p2-show", 5000)
        scenario.onActivity { a ->
            fun walk(v: android.view.View): android.widget.TextView? = if (v is android.widget.TextView && v.text.toString() == "Latest") v else (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { walk(g.getChildAt(it)) } }
            (walk(a.window.decorView)?.parent as? android.view.View)?.performClick()
        }
        shot("p3-now-playing", 5000)
        scenario.onActivity { find(it)?.back() }
        shot("p4-mini-player", 1500)
        scenario.onActivity { a ->
            fun walk(v: android.view.View): android.view.View? = if (v.isLongClickable && v is android.widget.LinearLayout) v else (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { walk(g.getChildAt(it)) } }
            walk(a.window.decorView)?.performLongClick()
        }
        shot("p5-episode-menu", 1500)
    }

    @Test fun audiobooks() {
        scenario.onActivity { it.showBooks() }
        shot("b1-books", 3000)
        tapCover("Project Hail Mary")
        shot("b2-book", 3000)
    }

    @Test fun music() {
        if (app.sources.jellyfin == null) return
        scenario.onActivity { it.showLibrary() }
        shot("m1-music", 3000)
        tapCover("Albums")
        shot("m2-albums", 8000)
    }
}
