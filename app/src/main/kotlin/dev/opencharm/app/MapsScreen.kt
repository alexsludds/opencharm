package dev.opencharm.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.opencharm.nav.Geo
import dev.opencharm.nav.LatLng
import dev.opencharm.nav.Place
import dev.opencharm.nav.Route
import dev.opencharm.nav.Turn
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Maps on the round screen: where you are on a dark OpenStreetMap, "Where to?" by typing or by
 * holding the mic and saying it, a walking route to look over, then turn-by-turn directions with
 * a big arrow, the distance to the turn and a buzz on the wrist. Directions carry on with the screen
 * off or this screen closed ([Navigator]); opening Maps again goes straight back to them.
 */
class MapsScreen(activity: LauncherActivity, onClose: () -> Unit) : RoundScreen(activity, "Maps", onClose) {
    override val prefix = "nav:"
    private val nav = app.navigator
    private var layer: View? = null
    private var map: MapView? = null
    private var onNav: (() -> Unit)? = null
    private val listener: () -> Unit = { onNav?.invoke() }

    init {
        nav.watch(this)
        nav.listen(listener)
        start()
    }

    override fun release() { super.release(); nav.unlisten(listener); nav.unwatch(this); app.voice.cancelDictation() }

    override fun home() { if (nav.active) guiding() else browse() }

    /** Puts a full-screen page over the list (or takes it away), under the small player. */
    private fun setLayer(v: View?) {
        layer?.let(::removeView)
        layer = v; map = null; onNav = null
        if (v != null) { addView(v, 1, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)); hideMiniPlayer() }
    }

    private fun newMap() = MapView(context, nav.tiles).also { m ->
        map = m
        (nav.fix ?: nav.recent.firstOrNull()?.at)?.let { m.center = it }
        m.me = nav.fix; m.heading = nav.heading
    }

    // ------------------------------------------------------------------ the map, and where to

    private fun browse() {
        header(null)
        val m = newMap()
        val status = label("", 3.2, 170)
        val recentre = roundButton(Glyph(Glyph.Kind.CIRCLE, Color.WHITE), u(10.0)) { m.follow = true; m.zoom = 16 }
        val page = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            addView(m, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(status.apply { setPadding(u(6.0), 0, u(6.0), 0) }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = u(9.0) })
            addView(recentre, LayoutParams(u(10.0), u(10.0), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = u(15.0) })
            addZoom(this, m)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(pill(Glyph.Kind.SEARCH, "Where to?", RoundScreen.ACCENT) { open { search(null) } })
                addView(micButton(), LinearLayout.LayoutParams(u(13.0), u(13.0)).apply { leftMargin = u(2.0) })
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = u(9.0) })
        }
        setLayer(page)
        map = m
        m.onFollow = { f -> recentre.visibility = if (f || nav.fix == null) View.GONE else View.VISIBLE }
        m.onFollow(true)
        fun show() {
            m.me = nav.fix; m.heading = nav.heading
            status.text = when {
                !nav.hasPermission -> "Location isn't allowed yet"
                !nav.locationOn -> "Location is off"
                nav.fix == null -> "Finding you…"
                else -> ""
            }
            status.visibility = if (status.text.isEmpty()) View.GONE else View.VISIBLE
            if (nav.fix != null && recentre.visibility == View.GONE && !m.follow) recentre.visibility = View.VISIBLE
        }
        onNav = ::show
        show()
        if (!nav.hasPermission) askPermission()
        else if (!nav.locationOn) status.setOnClickListener { activity.openOutside(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
    }

    private fun askPermission() {
        nav.grantIfOwner()
        if (nav.hasPermission) { nav.retryGps(); return }
        activity.requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION), 3)
        postDelayed({ if (nav.hasPermission) { nav.retryGps(); refresh() } }, 4000)
    }

    /** Hold to say where; let go to search. A tap without speaking does nothing. */
    @SuppressLint("ClickableViewAccessibility")
    private fun micButton() = ImageView(context).apply {
        setImageDrawable(Glyph(Glyph.Kind.MIC, Color.WHITE)); val p = u(3.0); setPadding(p, p, p, p)
        val bg = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(200, 30, 32, 36)); setStroke(u(.4), Color.argb(80, 255, 255, 255)) }
        background = bg
        contentDescription = "Hold and say where"
        visibility = if (app.voice.canDictate) View.VISIBLE else View.GONE
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    Buzz.tick(context); bg.setColor(Color.rgb(255, 90, 95))
                    app.voice.dictate({}, { said -> post { open { search(said) } } }, { why -> post { android.widget.Toast.makeText(context, why, android.widget.Toast.LENGTH_SHORT).show() } })
                }
                MotionEvent.ACTION_UP -> { bg.setColor(Color.argb(200, 30, 32, 36)); app.voice.stopDictation() }
                MotionEvent.ACTION_CANCEL -> { bg.setColor(Color.argb(200, 30, 32, 36)); app.voice.cancelDictation() }
            }
            true
        }
    }

    private fun search(said: String?) {
        setLayer(null)
        var recentBox: LinearLayout? = null
        searchPage("Place or address") { q, results ->
            recentBox?.let { list.removeView(it) }
            loadInto(results, { nav.directions.search(q, nav.fix) }) { places ->
                if (places.isEmpty()) results.addView(text("Nothing found nearby", 3.8, alpha = 120))
                places.forEach { p -> placeCard(p, results) }
            }
        }
        val recent = nav.recent
        if (recent.isNotEmpty()) {
            val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
            box.addView(caption("Recent").apply { setPadding(0, u(3.0), 0, u(.5)) })
            recent.forEach { p -> placeCard(p, box) }
            list.addView(box, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            recentBox = box
        }
        if (said != null) post {
            // Fill the box and run the search, as if typed.
            fun find(v: View): android.widget.EditText? = v as? android.widget.EditText ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
            find(list)?.let { box -> box.setText(said); box.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) }
        }
    }

    private fun placeCard(p: Place, into: LinearLayout) {
        val away = nav.fix?.let { Geo.spoken(Geo.distance(it, p.at), nav.imperial) }
        card(p.name, listOfNotNull(away, p.detail.ifBlank { null }).joinToString("  ·  "), into = into) { open { preview(p) } }
    }

    // ------------------------------------------------------------------ a route to look over

    private fun preview(p: Place) {
        header(null)
        val m = newMap()
        m.dest = p.at; m.follow = false
        val title = label(p.name, 4.6, 255, bold = true, lines = 2)
        val sub = label("Finding a walking route…", 3.4, 170)
        val go = pill(Glyph.Kind.PLAY, "Go", RoundScreen.ACCENT) {}.apply { visibility = View.GONE }
        val page = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            addView(m, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(View(context).apply { background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.TRANSPARENT, Color.argb(235, 0, 0, 0))) },
                LayoutParams(LayoutParams.MATCH_PARENT, u(44.0), Gravity.BOTTOM))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                addView(title.apply { setPadding(u(16.0), 0, u(16.0), 0) })
                addView(sub.apply { setPadding(u(14.0), u(.6), u(14.0), u(1.2)) })
                addView(go)
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply { bottomMargin = u(8.0) })
            addZoom(this, m)
        }
        setLayer(page)
        post { m.fit(nav.fix ?: p.at, p.at) }
        val gen = generation
        fun ask() {
            sub.text = "Finding a walking route…"
            nav.plan(p) { r, err ->
                if (gen != generation) return@plan
                if (r == null) {
                    sub.text = err ?: "No walking route"
                    if (nav.fix != null) { go.visibility = View.VISIBLE; setPill(go, Glyph.Kind.RESTART, "Try again") { ask() } }
                    else postDelayed({ if (gen == generation) ask() }, 4000) // waiting for GPS
                    return@plan
                }
                show(m, r)
                sub.text = "${Geo.spoken(r.metres, nav.imperial)}  ·  ${Geo.duration(r.seconds)} walk  ·  ${eta(r.seconds)}"
                go.visibility = View.VISIBLE
                setPill(go, Glyph.Kind.PLAY, "Go") { nav.start(p, r); replaceWithGuiding() }
            }
        }
        ask()
    }

    private fun show(m: MapView, r: Route) {
        m.route = r.points
        m.fit(r.points.first(), r.end)
        // Fit the whole line, not just its ends.
        var minLat = 90.0; var maxLat = -90.0; var minLon = 180.0; var maxLon = -180.0
        r.points.forEach { minLat = minOf(minLat, it.lat); maxLat = maxOf(maxLat, it.lat); minLon = minOf(minLon, it.lon); maxLon = maxOf(maxLon, it.lon) }
        m.fit(LatLng(minLat, minLon), LatLng(maxLat, maxLon))
    }

    /** Going: the route page gives way to directions, so the crown from there leaves Maps. */
    private fun replaceWithGuiding() { while (back()) {}; refresh() }

    // ------------------------------------------------------------------ turn by turn

    private fun guiding() {
        header(null)
        val m = newMap()
        m.zoom = 17; m.centreY = .62f; m.follow = true
        m.dest = nav.place?.at
        val arrow = TurnArrow(context)
        val dist = label("", 7.6, 255, bold = true)
        val street = label("", 3.8, 200, lines = 2)
        val left = label("", 3.3, 190)
        val recentre = roundButton(Glyph(Glyph.Kind.CIRCLE, Color.WHITE), u(10.0)) { m.follow = true; m.zoom = 17 }
        var ending = false
        val end = pill(null, "End", Color.argb(60, 255, 255, 255)) {}
        setPill(end, null, "End") {
            if (nav.progress?.arrived == true || ending) { nav.stop(); while (back()) {}; refresh(); return@setPill }
            ending = true; setPill(end, null, "Tap to end", Color.rgb(255, 90, 95)) { nav.stop(); while (back()) {}; refresh() }
            postDelayed({ if (ending && nav.active) { ending = false; refresh() } }, 3000)
        }
        val voice = label(if (nav.speakTurns) "Voice on" else "Voice off", 3.0, 150).apply {
            setPadding(u(3.0), u(1.2), u(3.0), u(1.2)); isClickable = true
            setOnClickListener { nav.speakTurns = !nav.speakTurns; text = if (nav.speakTurns) "Voice on" else "Voice off"; Buzz.tick(context) }
        }
        val page = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            addView(m, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(View(context).apply { background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.argb(245, 0, 0, 0), Color.argb(200, 0, 0, 0), Color.TRANSPARENT)) },
                LayoutParams(LayoutParams.MATCH_PARENT, u(50.0), Gravity.TOP))
            addView(View(context).apply { background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.TRANSPARENT, Color.argb(230, 0, 0, 0))) },
                LayoutParams(LayoutParams.MATCH_PARENT, u(30.0), Gravity.BOTTOM))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    addView(arrow, LinearLayout.LayoutParams(u(15.0), u(15.0)).apply { rightMargin = u(2.0) })
                    addView(dist)
                })
                addView(street.apply { setPadding(u(15.0), u(.4), u(15.0), 0) })
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP).apply { topMargin = u(8.0) })
            addView(recentre, LayoutParams(u(10.0), u(10.0), Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = u(5.0); topMargin = u(14.0) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                addView(left)
                addView(LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; addView(voice); addView(end) })
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply { bottomMargin = u(6.5) })
        }
        setLayer(page)
        map = m
        m.onFollow = { f -> recentre.visibility = if (f) View.GONE else View.VISIBLE }
        m.onFollow(true)
        fun show() {
            if (!nav.active) { post { while (back()) {}; refresh() }; return }
            val g = nav.guide ?: return
            m.route = g.route.points
            m.me = nav.fix; m.heading = nav.heading
            val p = nav.progress
            m.walked = p?.segment ?: 0
            when {
                p == null -> { arrow.turn = Turn.DEPART; dist.text = "…"; street.text = "Finding you. Step outside for GPS." }
                p.arrived -> { arrow.turn = Turn.ARRIVE; dist.text = "Here"; street.text = nav.place?.name ?: "" ; setPill(end, Glyph.Kind.CHECK, "Done", RoundScreen.ACCENT) { nav.stop(); while (back()) {}; refresh() } }
                p.offRoute || nav.isRerouting -> { arrow.turn = Turn.UTURN; dist.text = "Off route"; street.text = if (nav.isRerouting) "Finding a new way…" else "Head back to the blue line" }
                else -> {
                    val s = p.next
                    arrow.turn = s?.turn ?: Turn.STRAIGHT
                    dist.text = Geo.spoken(p.toNext, nav.imperial)
                    street.text = s?.instruction ?: ""
                }
            }
            left.text = p?.let { "${Geo.spoken(it.remaining, nav.imperial)}  ·  ${eta(it.remaining / WALK_MPS)}" } ?: (nav.place?.name ?: "")
        }
        onNav = ::show
        show()
    }

    // ------------------------------------------------------------------ pieces

    private fun eta(seconds: Double) = SimpleDateFormat("h:mm", Locale.getDefault()).format(Date(System.currentTimeMillis() + (seconds * 1000).toLong()))

    private fun label(s: String, pct: Double, alpha: Int, bold: Boolean = false, lines: Int = 1) = TextView(context).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(pct)); setTextColor(Color.argb(alpha, 255, 255, 255)); gravity = Gravity.CENTER
        typeface = if (bold) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.DEFAULT
        maxLines = lines; ellipsize = android.text.TextUtils.TruncateAt.END
        setShadowLayer(uf(.8), 0f, 0f, Color.BLACK)
    }

    private fun roundButton(g: Glyph, side: Int, go: () -> Unit) = ImageView(context).apply {
        setImageDrawable(g); val p = side / 4; setPadding(p, p, p, p)
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(200, 30, 32, 36)); setStroke(u(.3), Color.argb(70, 255, 255, 255)) }
        isClickable = true; setOnClickListener { Buzz.tick(context); go() }
    }

    private fun addZoom(into: FrameLayout, m: MapView) {
        val minus = roundButton(Glyph(Glyph.Kind.CIRCLE, Color.TRANSPARENT), u(10.0)) { m.zoom -= 1 }
        val plus = roundButton(Glyph(Glyph.Kind.CIRCLE, Color.TRANSPARENT), u(10.0)) { m.zoom += 1 }
        into.addView(FrameLayout(context).apply { addView(minus); addView(sign("−")) }, LayoutParams(u(10.0), u(10.0), Gravity.START or Gravity.CENTER_VERTICAL).apply { leftMargin = u(3.5) })
        into.addView(FrameLayout(context).apply { addView(plus); addView(sign("+")) }, LayoutParams(u(10.0), u(10.0), Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = u(3.5) })
    }

    private fun sign(s: String) = TextView(context).apply {
        text = s; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(6.0)); gravity = Gravity.CENTER
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT); isClickable = false; isFocusable = false
    }

    /** A round-ended button, as on the player screens. */
    private fun pill(g: Glyph.Kind?, s: String, bg: Int, go: () -> Unit) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { setMargins(u(1.0), u(1.0), u(1.0), u(1.0)) }
        setPill(this, g, s, bg, go)
    }

    private fun setPill(v: LinearLayout, g: Glyph.Kind?, s: String, bg: Int = RoundScreen.ACCENT, go: () -> Unit) {
        v.removeAllViews()
        v.setPadding(u(if (g == null) 4.6 else 3.6), u(2.6), u(4.6), u(2.6))
        v.background = GradientDrawable().apply { cornerRadius = uf(10.0); setColor(bg) }
        val fg = if (Color.red(bg) + Color.green(bg) + Color.blue(bg) > 380 && Color.alpha(bg) > 200) Color.BLACK else Color.WHITE
        if (g != null) v.addView(ImageView(context).apply { setImageDrawable(Glyph(g, fg)) }, LinearLayout.LayoutParams(u(5.0), u(5.0)).apply { rightMargin = u(1.4) })
        v.addView(TextView(context).apply { text = s; setTextColor(fg); setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(4.0)); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); maxLines = 1 })
        v.isClickable = true; v.setOnClickListener { Buzz.tick(context); go() }
    }

    companion object {
        /** A steady walking pace, for the time left. */
        const val WALK_MPS = 1.35
    }
}

/** The next turn as a big arrow: straight up, bent left or right, round for a U-turn, a pin on arrival. */
class TurnArrow(context: Context) : View(context) {
    var turn = Turn.STRAIGHT; set(v) { if (field != v) { field = v; invalidate() } }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = Color.WHITE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.WHITE }

    override fun onDraw(c: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        line.strokeWidth = s * .13f
        when (turn) {
            Turn.ARRIVE -> {
                fill.color = Color.rgb(255, 90, 95); c.drawCircle(cx, cy - s * .08f, s * .26f, fill)
                fill.color = Color.WHITE; c.drawCircle(cx, cy - s * .08f, s * .1f, fill)
                c.drawPath(Path().apply { moveTo(cx - s * .18f, cy + s * .08f); lineTo(cx, cy + s * .42f); lineTo(cx + s * .18f, cy + s * .08f); close() }, fill.apply { color = Color.rgb(255, 90, 95) })
                fill.color = Color.WHITE
            }
            Turn.UTURN -> {
                val r = s * .2f
                c.drawPath(Path().apply { moveTo(cx + r, cy + s * .4f); lineTo(cx + r, cy - s * .05f); arcTo(cx - r, cy - s * .05f - r, cx + r, cy - s * .05f + r, 0f, -180f, false); lineTo(cx - r, cy + s * .15f) }, line)
                head(c, cx - r, cy + s * .3f, 180f, s)
            }
            Turn.ROUNDABOUT -> {
                c.drawCircle(cx, cy, s * .22f, line)
                head(c, cx + s * .22f, cy, 180f, s * .8f)
            }
            else -> {
                val angle = when (turn) {
                    Turn.SLIGHT_LEFT -> -45f; Turn.LEFT -> -90f; Turn.SHARP_LEFT -> -135f
                    Turn.SLIGHT_RIGHT -> 45f; Turn.RIGHT -> 90f; Turn.SHARP_RIGHT -> 135f
                    else -> 0f
                }
                // A stem up from the bottom to the middle, then off in the turn's direction.
                val mx = cx; val my = cy + s * .05f
                val len = s * .34f
                val rad = Math.toRadians(angle.toDouble())
                val dx = Math.sin(rad).toFloat(); val dy = -Math.cos(rad).toFloat()
                val ex = mx + len * .7f * dx; val ey = my + len * .7f * dy
                c.drawPath(Path().apply { moveTo(mx, cy + s * .45f); lineTo(mx, my); lineTo(ex, ey) }, line)
                head(c, mx + len * dx, my + len * dy, angle, s)
            }
        }
    }

    /** An arrowhead with its tip at ([x], [y]) pointing at compass [deg] (0 up, 90 right). */
    private fun head(c: Canvas, x: Float, y: Float, deg: Float, s: Float) {
        c.save(); c.rotate(deg, x, y)
        c.drawPath(Path().apply { moveTo(x, y); lineTo(x - s * .2f, y + s * .22f); lineTo(x + s * .2f, y + s * .22f); close() }, fill)
        c.restore()
    }
}
