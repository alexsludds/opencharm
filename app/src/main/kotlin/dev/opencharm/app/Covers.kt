package dev.opencharm.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Cover art for the player screens: fetched once, kept on the watch (a few hundred covers at most), and in
 * memory while shown. Until a cover arrives, or if there is none, a tile in a colour picked from the
 * title stands in, so a grid never shows holes.
 */
class Covers(context: Context, private val fetch: (String) -> ByteArray?) {
    private val dir = File(context.cacheDir, "covers").apply { mkdirs() }
    private val mem = object : LruCache<String, Bitmap>(12 * 1024 * 1024) { override fun sizeOf(k: String, b: Bitmap) = b.byteCount }
    private val work = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    /** Shows [url]'s cover in [view] at about [px] pixels square. The view's last request wins. */
    fun into(view: ImageView, url: String?, px: Int, title: String = "", then: (Bitmap?) -> Unit = {}) {
        view.tag = url
        view.setImageDrawable(Placeholder(title))
        if (url == null) { then(null); return }
        val key = "$url@$px"
        mem.get(key)?.let { view.setImageBitmap(it); then(it); return }
        work.execute {
            val b = load(url, px)
            main.post {
                if (view.tag != url) return@post
                if (b != null) { mem.put(key, b); view.setImageBitmap(b) }
                then(b)
            }
        }
    }

    /** The cover as a bitmap, off the main thread; null when there isn't one. */
    fun load(url: String, px: Int): Bitmap? {
        val f = File(dir, sha(url))
        val bytes = if (f.isFile) f.readBytes() else try { fetch(url)?.also { f.writeBytes(it) } } catch (_: Exception) { null }
        bytes ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= px && bounds.outHeight / (sample * 2) >= px) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun sha(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        /** A calm colour for [title], the same every time. */
        fun tint(title: String): Int {
            val h = (((title.hashCode().toLong() * 2654435761L) ushr 8) % 360).toFloat()
            return Color.HSVToColor(floatArrayOf(h, .45f, .42f))
        }

        /** The cover's own colour, brightened enough to use for the progress ring and play button. */
        fun accent(b: Bitmap?, fallback: Int): Int {
            b ?: return fallback
            val n = 24
            val px = Bitmap.createScaledBitmap(b, n, n, true)
            // Weigh each hue by how colourful and bright its pixels are, then take the strongest hue's average.
            val weight = FloatArray(12); val sums = Array(12) { FloatArray(3) }
            val hsv = FloatArray(3)
            for (yy in 0 until n) for (xx in 0 until n) {
                val c = px.getPixel(xx, yy)
                Color.colorToHSV(c, hsv)
                if (hsv[1] < .25f || hsv[2] < .3f) continue
                val w = hsv[1] * hsv[2]
                val bin = (hsv[0] / 30).toInt().coerceIn(0, 11)
                weight[bin] += w
                sums[bin][0] += Color.red(c) * w; sums[bin][1] += Color.green(c) * w; sums[bin][2] += Color.blue(c) * w
            }
            val best = weight.indices.maxByOrNull { weight[it] } ?: return fallback
            if (weight[best] < n * n * .015f) return fallback // a grey cover: keep Kip's own colour
            val w = weight[best]
            Color.colorToHSV(Color.rgb((sums[best][0] / w).toInt(), (sums[best][1] / w).toInt(), (sums[best][2] / w).toInt()), hsv)
            hsv[1] = hsv[1].coerceIn(.45f, .85f); hsv[2] = hsv[2].coerceAtLeast(.88f)
            return Color.HSVToColor(hsv)
        }
    }

    /** The stand-in: the title's colour with its first letters. */
    private class Placeholder(val title: String) : Drawable() {
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = tint(title) }
        private val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 255, 255, 255); textAlign = Paint.Align.CENTER; isFakeBoldText = true }
        override fun draw(c: Canvas) {
            val r = bounds
            c.drawRect(r, bg)
            val letters = title.split(' ').filter { it.isNotBlank() && it[0].isLetterOrDigit() }.take(2).joinToString("") { it.take(1).uppercase() }
            fg.textSize = r.height() * .34f
            c.drawText(letters, r.exactCenterX(), r.exactCenterY() - (fg.ascent() + fg.descent()) / 2, fg)
        }
        override fun setAlpha(a: Int) { bg.alpha = a; fg.alpha = a }
        override fun setColorFilter(f: android.graphics.ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.OPAQUE
    }
}
