package dev.opencharm.app

import android.view.KeyEvent.KEYCODE_BACK
import android.view.KeyEvent.KEYCODE_F9
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.opencharm.app.HeldKey.Verdict.PASS
import dev.opencharm.app.HeldKey.Verdict.SWALLOW
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** The side button as the LOKMAT really reports it, from a trace on the watch. */
@RunWith(AndroidJUnit4::class)
class HeldKeyTest {
    private var time = 0L
    private var due: Pair<Long, Runnable>? = null
    private val released = mutableListOf<Int>()
    private val key = HeldKey({ ms, r -> due = (time + ms) to r }, { due = null }, { time }, { released += it })

    private fun advance(ms: Long) {
        time += ms
        due?.let { (at, r) -> if (time >= at) { due = null; r.run() } }
    }

    private fun hold(ms: Long) {
        assertEquals(PASS, key.down(KEYCODE_F9, 0)); advance(350)
        var t = 350L; var n = 1
        while (t < ms) { assertEquals(PASS, key.down(KEYCODE_F9, n++)); advance(50); t += 50 }
    }

    @Test fun longHoldWithNoReleaseEndsWhenRepeatsStop() {
        hold(6_000); assertEquals(emptyList<Int>(), released)
        advance(300); assertEquals(listOf(KEYCODE_F9), released)
    }

    @Test fun shortPressSentAsBackIsARelease() {
        assertEquals(PASS, key.down(KEYCODE_F9, 0)); advance(100)
        assertEquals(SWALLOW, key.down(KEYCODE_BACK, 0)); assertEquals(SWALLOW, key.up(KEYCODE_BACK))
        assertEquals(listOf(KEYCODE_F9), released)
        assertEquals(SWALLOW, key.up(KEYCODE_F9))
    }

    @Test fun ordinaryReleasePassesOnce() {
        hold(500); assertEquals(PASS, key.up(KEYCODE_F9)); advance(1_000)
        assertEquals(emptyList<Int>(), released)
        assertEquals(PASS, key.down(KEYCODE_F9, 0))
    }

    @Test fun backOnItsOwnStillWorks() {
        assertEquals(PASS, key.down(KEYCODE_BACK, 0)); assertEquals(PASS, key.up(KEYCODE_BACK))
    }
}
