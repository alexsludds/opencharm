package dev.opencharm.app

import android.view.KeyEvent

/**
 * Works out when a held button is really let go. The LOKMAT firmware keeps
 * its side button (F9) for itself: after a press under a second it sends
 * Back instead of F9's release, and after a longer one it sends nothing, so
 * the key just stops repeating. Either counts as the release.
 */
class HeldKey(
    private val schedule: (Long, Runnable) -> Unit,
    private val unschedule: (Runnable) -> Unit,
    private val now: () -> Long,
    /** The button went up without Android saying so. */
    private val onRelease: (Int) -> Unit,
) {
    enum class Verdict { PASS, SWALLOW }
    private var held = 0
    private var last = 0
    private var releasedAt = -1_000L
    private var swallowBackUp = false
    private val gone = Runnable { release() }

    fun down(keyCode: Int, repeat: Int): Verdict {
        if (keyCode == KeyEvent.KEYCODE_BACK && held != 0 && held != keyCode) { release(); swallowBackUp = true; return Verdict.SWALLOW }
        if (keyCode == KeyEvent.KEYCODE_BACK && last != 0 && last != keyCode && now() - releasedAt < ECHO_MS) { swallowBackUp = true; return Verdict.SWALLOW }
        if (repeat == 0) { unschedule(gone); held = keyCode; last = keyCode; return Verdict.PASS }
        if (keyCode != held) return Verdict.SWALLOW
        unschedule(gone); schedule(GAP_MS, gone)
        return Verdict.PASS
    }

    fun up(keyCode: Int): Verdict {
        if (keyCode == KeyEvent.KEYCODE_BACK && swallowBackUp) { swallowBackUp = false; return Verdict.SWALLOW }
        if (keyCode != held) return if (keyCode == last) Verdict.SWALLOW else Verdict.PASS
        unschedule(gone); held = 0; releasedAt = now()
        return Verdict.PASS
    }

    fun reset() { unschedule(gone); held = 0; swallowBackUp = false }

    private fun release() {
        val k = held
        if (k == 0) return
        unschedule(gone); held = 0; releasedAt = now()
        onRelease(k)
    }

    companion object {
        const val GAP_MS = 300L  // repeats come every 50 ms
        const val ECHO_MS = 300L // the firmware's Back follows the release at once
    }
}
