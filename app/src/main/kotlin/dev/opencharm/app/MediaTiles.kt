package dev.opencharm.app

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Swipe left or right on Kip: big tiles for the installed players (music, podcasts, audiobooks)
 * and earbuds, one tap to open. Swipe again, tap the edge or press the button to go back to Kip.
 */
class MediaTiles(private val activity: LauncherActivity) : FrameLayout(activity) {
    private val app = activity.application as CharmApp
    private val size = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
    private fun u(pct: Double) = (size * pct / 100).toInt()
    private var downX = 0f
    var isOpen = false; private set

    init {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(245, 11, 12, 14)) }
        visibility = GONE
        isClickable = true
        setOnClickListener { close() }
    }

    fun open(fromRight: Boolean) {
        if (isOpen) return
        isOpen = true
        build()
        visibility = VISIBLE
        translationX = if (fromRight) size.toFloat() else -size.toFloat()
        animate().translationX(0f).setDuration(240).start()
        Buzz.tick(context)
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        val to = if (translationX >= 0) size.toFloat() else -size.toFloat()
        animate().translationX(to).setDuration(200).withEndAction { visibility = GONE }.start()
    }

    // A sideways swipe on the tiles closes them too.
    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> downX = e.rawX
            MotionEvent.ACTION_MOVE -> if (kotlin.math.abs(e.rawX - downX) > u(14.0)) {
                translationX = if (e.rawX > downX) 1f else -1f
                close(); return true
            }
        }
        return false
    }

    private fun build() {
        removeAllViews()
        val tiles = ArrayList<Triple<String, android.graphics.drawable.Drawable?, () -> Unit>>()
        for (kind in Media.Kind.values()) {
            // Kip plays these itself. Until Kip is signed in, its screen says how, and links to the app.
            val own: (() -> Unit)? = when (kind) {
                Media.Kind.MUSIC -> activity::showLibrary
                Media.Kind.BOOKS -> activity::showBooks
                Media.Kind.PODCASTS -> activity::showPodcasts
                else -> null
            }
            if (own != null) {
                val icon = app.media.player(kind)?.let { try { context.packageManager.getApplicationIcon(it) } catch (_: Exception) { null } }
                    ?: context.getDrawable(android.R.drawable.ic_media_play)
                tiles.add(Triple(kind.label, icon) { close(); own() }); continue
            }
            val pkg = app.media.player(kind) ?: continue
            val icon = try { context.packageManager.getApplicationIcon(pkg) } catch (_: Exception) { null }
            tiles.add(Triple(kind.label, icon) { close(); activity.showPlayer(pkg, kind.label) })
        }
        val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        if (tiles.isEmpty()) {
            grid.addView(TextView(context).apply {
                text = "No players yet.\nAdd music, podcasts or audiobooks in the setup window on your Mac."
                setTextColor(Color.argb(200, 255, 255, 255)); setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, u(4.6).toFloat()); gravity = Gravity.CENTER
                setPadding(u(14.0), 0, u(14.0), u(4.0))
            })
        }
        tiles.add(Triple("Maps", MapsIcon()) { close(); activity.showMaps() })
        // Brings your earbuds over; with none paired yet (or none to ask for), opens Bluetooth settings.
        tiles.add(Triple("Earbuds", context.getDrawable(android.R.drawable.stat_sys_data_bluetooth)) {
            close()
            if (app.earbuds.connect("tile", force = true)) android.widget.Toast.makeText(context, "Connecting your earbuds…", android.widget.Toast.LENGTH_SHORT).show()
            else if (app.earbuds.connected) android.widget.Toast.makeText(context, "Earbuds connected", android.widget.Toast.LENGTH_SHORT).show()
            else activity.openOutside(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS))
        })
        // Two per row, a lone last tile centred. Five or more tiles go three across, a little smaller, so every row stays inside the circle.
        val three = tiles.size > 4
        tiles.chunked(if (three) 3 else 2).forEach { pair ->
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
            pair.forEach { (label, icon, go) -> row.addView(tile(label, icon, if (three) 21.0 else 25.0, go)) }
            grid.addView(row)
        }
        addView(grid, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun tile(label: String, icon: android.graphics.drawable.Drawable?, side: Double, go: () -> Unit) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        val d = u(side)
        val pad = if (side < 25) 1.6 else 3.0
        setPadding(u(pad), u(2.0), u(pad), u(2.0))
        addView(ImageView(context).apply {
            setImageDrawable(icon); scaleType = ImageView.ScaleType.FIT_CENTER
            // Kip's own drawn icons fill their circle; app icons sit inside it.
            val p = if (icon is MapsIcon) u(.9) else u(3.5); setPadding(p, p, p, p)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(40, 255, 255, 255)) }
        }, LinearLayout.LayoutParams(d, d))
        addView(TextView(context).apply {
            text = label; setTextColor(Color.WHITE); setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, u(4.3).toFloat()); typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            setPadding(0, u(1.5), 0, 0)
        })
        contentDescription = label
        isClickable = true
        setOnClickListener { go() }
    }
}
