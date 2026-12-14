package dev.opencharm.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import dev.opencharm.nav.Geo
import dev.opencharm.nav.LatLng
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * OpenStreetMap's own raster tiles, cached on the watch. OSM's tile policy asks for an app's own
 * User-Agent, honouring cache headers and no bulk downloads: OkHttp's disk cache honours the headers,
 * only tiles on screen are fetched, and every request names opencharm.
 */
class MapTiles(context: Context, private val userAgent: String) {
    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newFixedThreadPool(3)
    private val client = OkHttpClient.Builder()
        .cache(Cache(File(context.cacheDir, "map-tiles"), 60L * 1024 * 1024))
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
    private val mem = object : LruCache<String, Bitmap>(12 * 1024 * 1024) { override fun sizeOf(k: String, b: Bitmap) = b.byteCount }
    private val loading = HashSet<String>()
    private val failedAt = HashMap<String, Long>()
    /** A different tile server, as a template with {z}, {x} and {y}; set from Kip Hub. */
    var template: String = OSM

    fun get(z: Int, x: Int, y: Int, ready: () -> Unit): Bitmap? {
        val key = "$z/$x/$y"
        mem.get(key)?.let { return it }
        if (key in loading || (failedAt[key]?.let { System.currentTimeMillis() - it < 30_000 } == true)) return null
        loading.add(key)
        val url = template.replace("{z}", "$z").replace("{x}", "$x").replace("{y}", "$y")
        work.execute {
            val b = try {
                client.newCall(Request.Builder().url(url).header("User-Agent", userAgent).build()).execute().use { r ->
                    if (r.isSuccessful) r.body?.bytes()?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } else null
                }
            } catch (_: Exception) { null }
            main.post {
                loading.remove(key)
                if (b != null) { mem.put(key, b); failedAt.remove(key) } else failedAt[key] = System.currentTimeMillis()
                ready()
            }
        }
        return null
    }

    companion object {
        const val OSM = "https://tile.openstreetmap.org/{z}/{x}/{y}.png"
    }
}

/**
 * A round map: OpenStreetMap tiles turned dark for the AMOLED screen, the walking route in blue
 * (the part behind you dimmed), the destination, and you as a dot with the way you're facing.
 * Drag to look around (it stops following you); double-tap to zoom in.
 */
@SuppressLint("ViewConstructor")
class MapView(context: Context, private val tiles: MapTiles) : View(context) {
    var center = LatLng(37.7749, -122.4194); set(v) { field = v; invalidate() }
    var zoom = 16; set(v) { field = v.coerceIn(MIN_ZOOM, MAX_ZOOM); invalidate() }
    var me: LatLng? = null; set(v) { field = v; if (follow && v != null) center = v; invalidate() }
    /** Compass heading in degrees, when moving. */
    var heading: Float? = null; set(v) { field = v; invalidate() }
    var route: List<LatLng>? = null; set(v) { field = v; invalidate() }
    /** Route points before this index are already walked. */
    var walked = 0; set(v) { field = v; invalidate() }
    var dest: LatLng? = null; set(v) { field = v; invalidate() }
    /** Keep you in the middle; a drag turns it off. */
    var follow = true; set(v) { field = v; if (v) me?.let { center = it }; onFollow(v) }
    var onFollow: (Boolean) -> Unit = {}
    /** The middle of the map sits this fraction down the screen (lower while walking, to see ahead). */
    var centreY = .5f; set(v) { field = v; invalidate() }

    private val accent = Color.rgb(74, 163, 255)
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(DARK) }
    private val emptyPaint = Paint().apply { color = Color.rgb(24, 26, 30) }
    private val routeCasing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = Color.argb(200, 0, 30, 70) }
    private val routeAhead = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = accent }
    private val routeDone = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = Color.argb(110, 150, 170, 190) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val attribution = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 255, 255, 255); textAlign = Paint.Align.CENTER }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (follow) follow = false
            val z = zoom.toDouble()
            center = LatLng(Geo.latAt(Geo.worldY(center.lat, z) + dy, z), Geo.lonAt(Geo.worldX(center.lon, z) + dx, z))
            return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean { zoom += 1; Buzz.tick(context); return true }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        return gestures.onTouchEvent(e) || super.onTouchEvent(e)
    }

    /** Zooms and centres so both points fit inside the circle. */
    fun fit(a: LatLng, b: LatLng) {
        val usable = minOf(width, height).takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        var z = MAX_ZOOM
        while (z > MIN_ZOOM) {
            val dx = Math.abs(Geo.worldX(a.lon, z.toDouble()) - Geo.worldX(b.lon, z.toDouble()))
            val dy = Math.abs(Geo.worldY(a.lat, z.toDouble()) - Geo.worldY(b.lat, z.toDouble()))
            if (Math.hypot(dx, dy) < usable * .55) break
            z--
        }
        follow = false
        zoom = z
        center = LatLng((a.lat + b.lat) / 2, (a.lon + b.lon) / 2)
    }

    private fun sx(p: LatLng, cx: Double): Float = (Geo.worldX(p.lon, zoom.toDouble()) - cx + width / 2.0).toFloat()
    private fun sy(p: LatLng, cy: Double): Float = (Geo.worldY(p.lat, zoom.toDouble()) - cy + height * centreY).toFloat()

    override fun onDraw(c: Canvas) {
        val z = zoom.toDouble()
        val cx = Geo.worldX(center.lon, z); val cy = Geo.worldY(center.lat, z)
        val left = cx - width / 2.0; val top = cy - height * centreY
        val n = 1 shl zoom
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), emptyPaint)
        val tx0 = Math.floor(left / 256).toInt(); val ty0 = Math.floor(top / 256).toInt()
        val tx1 = Math.floor((left + width) / 256).toInt(); val ty1 = Math.floor((top + height) / 256).toInt()
        val dst = RectF()
        for (ty in ty0..ty1) for (tx in tx0..tx1) {
            if (ty < 0 || ty >= n) continue
            val b = tiles.get(zoom, Math.floorMod(tx, n), ty) { invalidate() } ?: continue
            val x = (tx * 256 - left).toFloat(); val y = (ty * 256 - top).toFloat()
            dst.set(x, y, x + 256, y + 256)
            c.drawBitmap(b, null, dst, tilePaint)
        }
        val unit = width / 100f
        route?.takeIf { it.size > 1 }?.let { r ->
            routeCasing.strokeWidth = unit * 2.6f; routeAhead.strokeWidth = unit * 1.6f; routeDone.strokeWidth = unit * 1.4f
            val split = walked.coerceIn(0, r.size - 1)
            if (split > 0) c.drawPath(path(r, 0, split, cx, cy), routeDone)
            val ahead = path(r, split, r.size - 1, cx, cy, me.takeIf { split > 0 })
            c.drawPath(ahead, routeCasing); c.drawPath(ahead, routeAhead)
        }
        dest?.let { d ->
            val x = sx(d, cx); val y = sy(d, cy)
            fill.color = Color.WHITE; c.drawCircle(x, y, unit * 2.6f, fill)
            fill.color = Color.rgb(255, 90, 95); c.drawCircle(x, y, unit * 1.8f, fill)
        }
        me?.let { m ->
            val x = sx(m, cx); val y = sy(m, cy)
            heading?.let { h ->
                c.save(); c.rotate(h, x, y)
                fill.color = Color.argb(90, 74, 163, 255)
                c.drawPath(Path().apply { moveTo(x, y); lineTo(x - unit * 4f, y - unit * 8f); lineTo(x + unit * 4f, y - unit * 8f); close() }, fill)
                c.restore()
            }
            fill.color = Color.WHITE; c.drawCircle(x, y, unit * 2.4f, fill)
            fill.color = accent; c.drawCircle(x, y, unit * 1.7f, fill)
        }
        attribution.textSize = unit * 2.4f
        c.drawText("© OpenStreetMap", width / 2f, height * .965f, attribution)
    }

    private fun path(r: List<LatLng>, from: Int, to: Int, cx: Double, cy: Double, startAt: LatLng? = null) = Path().apply {
        val first = startAt ?: r[from]
        moveTo(sx(first, cx), sy(first, cy))
        for (i in from + 1..to) lineTo(sx(r[i], cx), sy(r[i], cy))
    }

    companion object {
        const val MIN_ZOOM = 3
        const val MAX_ZOOM = 19
        /** Invert, then turn the hues back round, so roads are light on dark and water stays blue. */
        val DARK = ColorMatrix(floatArrayOf(
            -1f, 0f, 0f, 0f, 255f,
            0f, -1f, 0f, 0f, 255f,
            0f, 0f, -1f, 0f, 255f,
            0f, 0f, 0f, 1f, 0f,
        )).apply {
            postConcat(ColorMatrix(floatArrayOf(
                -.574f, 1.43f, .144f, 0f, 0f,
                .426f, .43f, .144f, 0f, 0f,
                .426f, 1.43f, -.856f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f,
            )))
            postConcat(ColorMatrix().apply { setScale(.82f, .86f, .92f, 1f) })
        }
    }
}
