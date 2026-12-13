package dev.opencharm.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * A watch-sized front end for an installed player (Jellify, Pocket Casts, Audiobookshelf): what's playing,
 * big controls, and the app's own library through its media browser, the same way Android Auto
 * sees it. The full app only opens if asked, or if it doesn't let other apps browse.
 */
class PlayerScreen(private val activity: LauncherActivity, private val pkg: String, private val label: String, private val onClose: () -> Unit) :
    FrameLayout(activity) {
    private val size = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
    /** Sizes are a share of the screen, like the rest of Kip, so they match the watch whatever its density. */
    private fun uf(pct: Double) = (size * pct / 100).toFloat()
    private fun u(pct: Double) = (size * pct / 100).toInt()
    private val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
    private val title = text("", 5.0, bold = true)
    private val sub = text("", 3.8, alpha = 170)
    private val playBtn = button("▶") { toggle() }
    private var browser: MediaBrowser? = null
    private var controller: MediaController? = null
    private val path = ArrayList<Pair<String, String>>() // (media id, title) from the root down

    init {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.BLACK) }
        isClickable = true
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(u(15.0), u(12.0), u(15.0), u(22.0))
            addView(text(label, 3.3, alpha = 150))
            addView(title); addView(sub)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
                addView(button("↺") { seek(-30) }); addView(playBtn); addView(button("↻") { seek(30) }); addView(button("⏭") { controller?.transportControls?.skipToNext() })
            })
            addView(list)
        }
        addView(ScrollView(context).apply { isVerticalScrollBarEnabled = false; overScrollMode = OVER_SCROLL_NEVER; addView(col) },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        title.text = "Connecting…"
        connect()
    }

    private fun connect() {
        val svc = context.packageManager.queryIntentServices(Intent(MediaBrowserServiceAction).setPackage(pkg), 0).firstOrNull()?.serviceInfo
        if (svc == null) { fallback("This app doesn't share its library"); return }
        browser = MediaBrowser(context, ComponentName(svc.packageName, svc.name), object : MediaBrowser.ConnectionCallback() {
            override fun onConnected() {
                val b = browser ?: return
                controller = MediaController(context, b.sessionToken).also { it.registerCallback(sessionCb) }
                showNow()
                path.clear(); path.add(b.root to label); browse()
            }
            override fun onConnectionFailed() { fallback("This app doesn't let Kip browse it") }
            override fun onConnectionSuspended() { controller?.unregisterCallback(sessionCb); controller = null }
        }, null).also { try { it.connect() } catch (e: Exception) { Log.w("PlayerScreen", "connect: ${e.javaClass.simpleName}"); fallback("Couldn't reach the app") } }
    }

    private val sessionCb = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = showNow()
        override fun onMetadataChanged(metadata: MediaMetadata?) = showNow()
    }

    private fun showNow() {
        val c = controller
        val md = c?.metadata
        title.text = md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "Nothing playing"
        sub.text = md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: ""
        playBtn.text = if (c?.playbackState?.state == PlaybackState.STATE_PLAYING) "⏸" else "▶"
    }

    private fun browse() {
        val b = browser ?: return
        val (id, name) = path.last()
        list.removeAllViews()
        list.addView(text(if (path.size > 1) name else "Library", 3.8, alpha = 150).apply { setPadding(0, u(3.0), 0, u(1.0)) })
        if (path.size > 1) list.addView(row("‹ Back") { path.removeAt(path.size - 1); browse() })
        list.addView(text("Loading…", 3.8, alpha = 120))
        b.subscribe(id, object : MediaBrowser.SubscriptionCallback() {
            override fun onChildrenLoaded(parentId: String, children: MutableList<MediaBrowser.MediaItem>) {
                b.unsubscribe(parentId)
                if (path.lastOrNull()?.first != parentId) return
                list.removeViewAt(list.childCount - 1)
                if (children.isEmpty()) list.addView(text("Nothing here", 3.8, alpha = 120))
                children.take(60).forEach { item ->
                    val t = item.description.title?.toString() ?: "Untitled"
                    list.addView(row(if (item.isBrowsable) "$t  ›" else t, item.description.subtitle?.toString()) {
                        when {
                            item.isBrowsable -> { path.add(item.mediaId!! to t); browse() }
                            item.isPlayable -> controller?.transportControls?.playFromMediaId(item.mediaId, null)
                        }
                    })
                }
                list.addView(row("Open the full app", null) { openApp() })
            }
            override fun onError(parentId: String) {
                if (list.childCount > 0) list.removeViewAt(list.childCount - 1)
                list.addView(text("The app didn't share this list", 3.8, alpha = 120))
                list.addView(row("Open the full app", null) { openApp() })
            }
        })
    }

    /** No library: the controls still work through the app's playing session; offer the full app. */
    private fun fallback(why: String) {
        post {
            controller = (activity.application as CharmApp).media.controllerFor(pkg)?.also { it.registerCallback(sessionCb) }
            showNow()
            list.removeAllViews()
            list.addView(text(why, 3.8, alpha = 150).apply { setPadding(0, u(3.0), 0, u(2.0)) })
            list.addView(row("Open the full app", null) { openApp() })
        }
    }

    private fun toggle() {
        val c = controller ?: return
        if (c.playbackState?.state == PlaybackState.STATE_PLAYING) c.transportControls.pause() else c.transportControls.play()
    }

    private fun seek(seconds: Long) {
        val c = controller ?: return
        val pos = c.playbackState?.position ?: return
        c.transportControls.seekTo(maxOf(0L, pos + seconds * 1000))
    }

    private fun openApp() {
        onClose()
        context.packageManager.getLaunchIntentForPackage(pkg)?.let { activity.openOutside(it) }
    }

    fun release() {
        controller?.unregisterCallback(sessionCb)
        try { browser?.disconnect() } catch (_: Exception) {}
    }

    private fun text(s: String, pct: Double, bold: Boolean = false, alpha: Int = 255) = TextView(context).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(pct)); setTextColor(Color.argb(alpha, 255, 255, 255)); gravity = Gravity.CENTER
        if (bold) typeface = Typeface.DEFAULT_BOLD
        maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun button(s: String, go: () -> Unit) = TextView(context).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(5.6)); setTextColor(Color.WHITE); gravity = Gravity.CENTER
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(45, 255, 255, 255)) }
        layoutParams = LinearLayout.LayoutParams(u(15.0), u(15.0)).apply { setMargins(u(1.0), u(3.0), u(1.0), u(3.0)) }
        isClickable = true; setOnClickListener { Buzz.tick(context); go() }
    }

    private fun row(t: String, s: String? = null, go: () -> Unit): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(u(4.0), u(2.6), u(4.0), u(2.6))
        background = GradientDrawable().apply { cornerRadius = u(4.0).toFloat(); setColor(Color.argb(28, 255, 255, 255)) }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = u(1.4) }
        addView(TextView(context).apply { text = t; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(4.3)); setTextColor(Color.WHITE); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
        if (!s.isNullOrBlank()) addView(TextView(context).apply { text = s; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(3.3)); setTextColor(Color.argb(150, 255, 255, 255)); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        isClickable = true; setOnClickListener { go() }
    }

    private companion object { const val MediaBrowserServiceAction = "android.media.browse.MediaBrowserService" }
}
