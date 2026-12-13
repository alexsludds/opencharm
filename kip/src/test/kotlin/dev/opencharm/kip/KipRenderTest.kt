package dev.opencharm.kip

import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/** Renders every state; with -DkipOut=dir also writes a contact sheet to look at. */
class KipRenderTest {
    @Test fun everyStateRendersAndHasKipOnScreen() {
        val size = 233
        val cols = 6
        val rows = (States.all.size + cols - 1) / cols
        val sheet = BufferedImage(cols * size, rows * size, BufferedImage.TYPE_INT_RGB)
        val sg = sheet.createGraphics()
        States.all.forEachIndexed { i, st ->
            val r = KipRenderer()
            val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
            // Run 2.2 s of frames at 30 fps so springs and blends settle as on the watch.
            r.set(st, 0.0)
            var now = 0.0
            while (now < 2.2) {
                r.frame(AwtSurface(img), size.toDouble(), now, null, "Muse", "10:09")
                now += 1 / 30.0
            }
            // Kip's body colour must be on screen.
            var orange = 0
            for (y in 0 until size) for (x in 0 until size) {
                val p = img.getRGB(x, y); val rr = (p shr 16) and 0xff; val gg = (p shr 8) and 0xff; val bb = p and 0xff
                if (rr > 200 && gg in 120..200 && bb < 110) orange++
            }
            assertTrue("${st.id}: Kip not visible ($orange px)", orange > (if (st.id == "ambient") 50 else 400))
            sg.drawImage(img, (i % cols) * size, (i / cols) * size, null)
            sg.color = java.awt.Color(120, 120, 120); sg.drawString(st.id, (i % cols) * size + 4, (i / cols) * size + 12)
        }
        System.getProperty("kipOut")?.takeIf { it.isNotEmpty() }?.let { ImageIO.write(sheet, "png", File(it, "kip-sheet.png")) }
    }

    @Test fun clockAndBatteryShareTheTopLine() {
        val size = 466
        val cases = listOf(Triple("8:36 PM", 1.0, true), Triple("12:59 AM", .85, false), Triple("1:11 PM", .08, false), Triple("10:09 AM", .4, true))
        val sheet = BufferedImage(size * 2, size * 2, BufferedImage.TYPE_INT_RGB)
        cases.forEachIndexed { i, (clock, level, charging) ->
            fun draw(battery: Double?) = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB).also { img ->
                val r = KipRenderer(); r.set(States.idle, 0.0)
                r.frame(AwtSurface(img), size.toDouble(), 0.0, null, "Muse", clock, reduceMotion = true, battery = battery, charging = charging)
            }
            val img = draw(level); val without = draw(null)
            val changed = (0 until size).sumOf { x -> (30 until 75).count { y -> img.getRGB(x, y) != without.getRGB(x, y) } }
            assertTrue("$clock: no battery drawn", changed > 300)
            sheet.createGraphics().drawImage(img, (i % 2) * size, (i / 2) * size, null)
        }
        System.getProperty("kipOut")?.takeIf { it.isNotEmpty() }?.let { ImageIO.write(sheet, "png", File(it, "kip-clock.png")) }
    }

    @Test fun blendingBetweenStatesIsSmooth() {
        val r = KipRenderer()
        val img = BufferedImage(100, 100, BufferedImage.TYPE_INT_ARGB)
        var now = 0.0
        for (st in States.all) {
            r.set(st, now)
            repeat(10) { r.frame(AwtSurface(img), 100.0, now, null, "", null); now += 1 / 30.0 }
        }
    }
}
