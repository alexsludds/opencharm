package dev.opencharm.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Process
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Drives the launcher on the round test emulator: Kip, the swipe-up panel,
 * plugin pages, Signal / WhatsApp / code alerts and an offline command.
 * Saves a screenshot of each step to the app's files/screens folder, which
 * CI pulls and publishes.
 */
@RunWith(AndroidJUnit4::class)
class LauncherScreensTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context get() = inst.targetContext
    private val app get() = ctx.applicationContext as CharmApp
    private val device = UiDevice.getInstance(inst)
    private lateinit var scenario: ActivityScenario<LauncherActivity>
    private val shots = File(ctx.getExternalFilesDir(null), "screens").apply { mkdirs() }

    @Before fun start() {
        // The command only runs if its output is read to the end.
        for (p in listOf("RECORD_AUDIO", "ACCESS_COARSE_LOCATION")) {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand("pm grant ${ctx.packageName} android.permission.$p")).use { it.readBytes() }
        }
        // The emulator has no sound card, and its Pico voice crashes when asked to speak.
        app.settings.setFlag("plugin.signal.readAloud", false)
        app.settings.setFlag("plugin.whatsapp.readAloud", false)
        app.settings.speakReplies = false
        scenario = ActivityScenario.launch(LauncherActivity::class.java)
        SystemClock.sleep(2500)
    }

    @After fun stop() = scenario.close()

    /** Saves a screenshot; returns false if the screen refused (a secure screen such as the PIN pad). */
    private fun shot(name: String): Boolean {
        SystemClock.sleep(900) // let Kip's transition finish
        val b: Bitmap = inst.uiAutomation.takeScreenshot() ?: return false
        File(shots, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return true
    }

    private fun onMain(block: () -> Unit) = inst.runOnMainSync(block)

    private fun sbn(pkg: String, title: String, text: String, key: Int): StatusBarNotification {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("t", "t", NotificationManager.IMPORTANCE_DEFAULT))
        val n = Notification.Builder(ctx, "t").setContentTitle(title).setContentText(text)
            .setCategory(Notification.CATEGORY_MESSAGE).setSmallIcon(android.R.drawable.star_on).build()
        @Suppress("DEPRECATION")
        return StatusBarNotification(pkg, pkg, key, null, Process.myUid(), Process.myPid(), 0, n, Process.myUserHandle(), System.currentTimeMillis())
    }

    @Test fun approvalWaitingShowsUntilTapped() {
        val d = app.director
        inst.runOnMainSync { d.onEvent(AgentEvent.ApprovalElsewhere(true)); Buzz.attention(ctx, quiet = false) }
        SystemClock.sleep(1500)
        assertEquals("Approve in the Muse app", d.face.value.status)
        // The end of a turn must not replace it.
        inst.runOnMainSync { d.onEvent(AgentEvent.TurnDone) }
        assertEquals("Approve in the Muse app", d.face.value.status)
        shot("00-approval-waiting")
        device.click(device.displayWidth / 2, device.displayHeight / 2)
        SystemClock.sleep(800)
        assertFalse("a tap hides it", d.face.value.status == "Approve in the Muse app")
    }

    /** A message like the LOKMAT firmware's, in the same place, must be hidden and then leave nothing behind. */
    @Test fun sosMessageIsCovered() {
        fun bright(): Int {
            val b = inst.uiAutomation.takeScreenshot()
            // Count the message's light grey in the dark gap beside Kip's feet.
            var n = 0
            for (y in (b.height * .6).toInt() until (b.height * .73).toInt()) for (x in (b.width * .3).toInt() until (b.width * .7).toInt()) {
                val p = b.getPixel(x, y); val r = (p shr 16) and 255; val g = (p shr 8) and 255; val bl = p and 255
                if (r in 150..245 && maxOf(r, g, bl) - minOf(r, g, bl) < 14) n++
            }
            return n
        }
        fun toast() = inst.runOnMainSync {
            android.widget.Toast.makeText(ctx, "SOS not enabled", android.widget.Toast.LENGTH_LONG).apply {
                setGravity(android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL, 0, (device.displayHeight * .597).toInt())
            }.show()
        }
        toast(); SystemClock.sleep(900)
        val open = bright()
        scenario.onActivity { it.sosCover.show() }
        SystemClock.sleep(500)
        val covered = bright(); shot("00-sos-covered")
        scenario.onActivity { it.sosCover.hide() }
        assertTrue("the test message shows when not covered ($open)", open > 1000)
        assertTrue("the message shows through the cover ($covered of $open)", covered < open / 10)
    }

    /** Swiping sideways on Kip shows the player tiles; the button goes back. */
    @Test fun swipeShowsPlayerTiles() {
        val w = device.displayWidth; val h = device.displayHeight
        device.swipe((w * .8).toInt(), h / 2, (w * .2).toInt(), h / 2, 12)
        assertNotNull("tiles open", device.wait(Until.findObject(By.text("Earbuds")), 3000))
        SystemClock.sleep(400); shot("00-tiles")
        device.pressBack()
        assertTrue("tiles close", device.wait(Until.gone(By.text("Earbuds")), 3000))
    }

    @Test fun walkThroughScreens() {
        shot("01-kip-idle")

        // Swipe up from the lower half opens the panel.
        val w = device.displayWidth; val h = device.displayHeight
        device.swipe(w / 2, (h * .85).toInt(), w / 2, (h * .35).toInt(), 12)
        assertNotNull("panel opens", device.wait(Until.findObject(By.text("Plugins")), 3000))
        shot("02-panel")
        device.findObject(By.text("Plugins")).click()
        assertNotNull(device.wait(Until.findObject(By.text("WhatsApp")), 3000))
        shot("03-plugins")
        device.findObject(By.text("Signal")).click()
        assertNotNull(device.wait(Until.findObject(By.text("Read aloud on tap")), 3000))
        shot("04-signal-settings")
        device.pressBack(); device.pressBack()
        assertNotNull(device.wait(Until.findObject(By.text("Plugins")), 3000))
        // Brain is further down the panel: scroll to it.
        val brain = device.findObject(By.scrollable(true)).scrollUntil(Direction.DOWN, Until.findObject(By.text("Brain")))
        assertNotNull("Brain row reachable by scrolling", brain)
        shot("05-panel-scrolled")
        brain.click()
        assertNotNull(device.wait(Until.findObject(By.text("Offline only")), 3000))
        shot("06-brain")
        device.pressBack(); device.pressBack()
        assertTrue("panel closes", device.wait(Until.gone(By.text("Plugins")), 3000))

        // A Signal message: Kip holds up the letter, antenna in Signal blue.
        onMain { app.plugins.onNotification(sbn("org.thoughtcrime.securesms", "Sam", "still on for 7?", 1)) }
        shot("07-signal-message")
        assertTrue(app.director.face.value.status!!.startsWith("Sam:"))
        onMain { app.plugins.tap() } // seen

        onMain { app.plugins.onNotification(sbn("com.whatsapp", "Jo", "running 10 min late", 2)) }
        shot("08-whatsapp-message")
        onMain { app.plugins.tap() }

        // A texted code: the alert names the sender, never the digits.
        onMain { app.plugins.onNotification(sbn("com.google.android.apps.messaging", "Bank", "Your verification code is 482913", 3)) }
        shot("09-code-alert")
        val status = app.director.face.value.status!!
        assertEquals("Code from Bank", status)
        assertFalse(status.contains("482913"))
        // Tapping asks for a PIN first (none set yet: choose one).
        device.click(w / 2, h / 2)
        assertNotNull("tapping a code asks for a PIN", device.wait(Until.findObject(By.desc("PIN pad")), 3000))
        assertFalse("the PIN pad blocks screenshots", shot("10-pin-pad"))
        device.pressBack()

        // Offline: a spoken command handled on the watch.
        runBlocking { app.offline.handle("set a timer for 5 minutes") }
        shot("11-offline-timer")
        assertNotNull(app.timers.running)
        onMain { app.timers.cancel(); app.director.setTimer(null, "") }
    }
}
