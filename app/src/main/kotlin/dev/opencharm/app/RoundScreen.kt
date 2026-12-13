package dev.opencharm.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The round, Kip-sized frame for music, books and podcasts: a label, what's playing with big controls,
 * and below it a stack of list pages. The crown or "‹ Back" goes up one page. Sizes are a share of the
 * screen, like the rest of Kip. Kip plays everything itself ([KipPlayer]).
 */
abstract class RoundScreen(protected val activity: LauncherActivity, private val label: String, protected val onClose: () -> Unit) : FrameLayout(activity) {
    protected val app = activity.application as CharmApp
    protected val sources = app.sources
    protected val player = sources.player
    private val size = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
    protected fun uf(pct: Double) = (size * pct / 100).toFloat()
    protected fun u(pct: Double) = (size * pct / 100).toInt()

    private val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false; overScrollMode = OVER_SCROLL_NEVER }
    protected val now = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
    protected val title = text("", 5.0, bold = true)
    protected val sub = text("", 3.8, alpha = 170)
    protected val playBtn = button("▶") { player.toggle() }
    protected val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }

    /** The pages opened so far; the last one is on screen. */
    private class Page(val show: () -> Unit)
    private val pages = ArrayList<Page>()
    /** Bumped on every page change, so a slow answer for a page that's gone is dropped. */
    protected var generation = 0; private set

    private val onPlayer: () -> Unit = { showNow() }

    /** The buttons under what's playing, around [playBtn]. */
    protected abstract fun controls(): List<View>
    /** The first page. */
    protected abstract fun home()
    /** Fills [title], [sub] and [playBtn] for what's playing. */
    protected abstract fun showNow()

    /** Call at the end of the subclass's init, once its own fields are set. */
    protected fun start() {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.BLACK) }
        isClickable = true
        now.addView(title); now.addView(sub)
        now.addView(LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; controls().forEach(::addView) })
        scroll.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(u(15.0), u(11.0), u(15.0), u(24.0))
            addView(text(label, 3.3, alpha = 150))
            addView(now); addView(list)
        })
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        player.listen(onPlayer)
        showNow()
        open { home() }
    }

    open fun release() { player.unlisten(onPlayer) }

    /** The watch's button: up one page; false at the top, to close. */
    fun back(): Boolean {
        if (pages.size <= 1) return false
        pages.removeAt(pages.size - 1); pages.last().show(); scroll.scrollTo(0, 0)
        return true
    }

    protected fun open(show: () -> Unit) { pages.add(Page(show)); show(); scroll.scrollTo(0, 0) }

    /** Redraws the page on screen. */
    protected fun refresh() { pages.lastOrNull()?.show?.invoke() }

    /** Clears the list for a new page, with a way back unless it's the first. */
    protected fun header() {
        list.removeAllViews()
        generation++
        if (pages.size > 1) list.addView(row("‹ Back") { back() }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = u(3.0) })
    }

    /** Shows "Loading…", fetches in the background, then [render]s the result into the list, or says what went wrong. */
    protected fun <T> loadInto(into: LinearLayout = list, get: () -> T, render: (T) -> Unit) {
        val loading = text("Loading…", 3.8, alpha = 120)
        into.addView(loading)
        val gen = generation
        sources.fetch(get) { r, err ->
            if (gen != generation) return@fetch
            into.removeView(loading)
            if (r == null) into.addView(text(err ?: "Something went wrong", 3.8, alpha = 170)) else render(r)
        }
    }

    /** A search box (and dictation, if the watch has it); [run] fills the results for what was typed or said. */
    protected fun searchPage(hint: String, run: (String, LinearLayout) -> Unit) {
        header()
        val box = EditText(context).apply {
            this.hint = hint; setHintTextColor(Color.argb(110, 255, 255, 255)); setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(4.3)); setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT; imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = GradientDrawable().apply { cornerRadius = u(4.0).toFloat(); setColor(Color.argb(40, 255, 255, 255)) }
            setPadding(u(4.0), u(2.6), u(4.0), u(2.6))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = u(2.0) }
        }
        val results = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        fun go(q: String) {
            if (q.isBlank()) return
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(box.windowToken, 0)
            results.removeAllViews()
            run(q, results)
        }
        box.setOnEditorActionListener { _, action, ev ->
            if (action == EditorInfo.IME_ACTION_SEARCH || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { go(box.text.toString()); true } else false
        }
        list.addView(box)
        if (app.voice.canDictate) list.addView(row("🎤  Say it") {
            results.removeAllViews(); results.addView(text("Listening…", 3.8, alpha = 150))
            app.voice.dictate({}, { said -> post { box.setText(said); go(said) } }, { why -> post { results.removeAllViews(); results.addView(text(why, 3.8, alpha = 150)) } })
        })
        list.addView(results)
        box.requestFocus()
    }

    /** A row that opens the installed app for [kind], for anything Kip's screens don't do. */
    protected fun openAppRow(kind: Media.Kind) {
        val pkg = app.media.player(kind) ?: return
        list.addView(row("Open ${app.media.label(pkg)}", null) {
            onClose(); context.packageManager.getLaunchIntentForPackage(pkg)?.let { activity.openOutside(it) }
        })
    }

    protected fun clock(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    /** "3 h 20 min" or "45 min", for whole books and episodes. */
    protected fun length(ms: Long): String {
        val m = ms / 60_000
        return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
    }

    protected fun text(s: String, pct: Double, bold: Boolean = false, alpha: Int = 255) = TextView(context).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(pct)); setTextColor(Color.argb(alpha, 255, 255, 255)); gravity = Gravity.CENTER
        if (bold) typeface = Typeface.DEFAULT_BOLD
        maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
    }

    protected fun button(s: String, go: () -> Unit) = TextView(context).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(5.6)); setTextColor(Color.WHITE); gravity = Gravity.CENTER
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(45, 255, 255, 255)) }
        layoutParams = LinearLayout.LayoutParams(u(15.0), u(15.0)).apply { setMargins(u(1.5), u(3.0), u(1.5), u(3.0)) }
        isClickable = true; setOnClickListener { Buzz.tick(context); go() }
    }

    protected fun row(t: String, s: String? = null, go: () -> Unit): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(u(4.0), u(2.6), u(4.0), u(2.6))
        background = GradientDrawable().apply { cornerRadius = u(4.0).toFloat(); setColor(Color.argb(28, 255, 255, 255)) }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = u(1.4) }
        addView(TextView(context).apply { text = t; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(4.3)); setTextColor(Color.WHITE); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
        if (!s.isNullOrBlank()) addView(TextView(context).apply { text = s; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(3.3)); setTextColor(Color.argb(150, 255, 255, 255)); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        isClickable = true; setOnClickListener { Buzz.tick(context); go() }
    }

    /** Plain words under the list, e.g. what to do when nothing's set up. */
    protected fun note(s: String) = list.addView(text(s, 4.0, alpha = 200).apply { setPadding(0, u(4.0), 0, u(2.0)) })
}
