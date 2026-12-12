package dev.opencharm.app

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.view.MotionEvent
import android.view.View
import dev.opencharm.kip.States
import dev.opencharm.otp.OtpAccount
import dev.opencharm.otp.OtpImport
import dev.opencharm.otp.SmsCode
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlin.math.min

/** What the launcher lets plugins put on screen. */
interface PluginUi {
    fun askPin(title: String, onOk: () -> Unit)
    fun setPin(onDone: () -> Unit)
    fun showCodes(items: List<CodeItem>)
    fun openPending(pi: PendingIntent?)
}

/** A code on the codes screen: a live authenticator account, or a fixed code from a text message. */
class CodeItem(val label: String, val account: OtpAccount? = null, val fixed: String? = null)

/**
 * Two-factor codes on the charm, kept on the watch only.
 *
 * - Authenticator codes: accounts imported once from an Ente Auth or 2FAS
 *   export, stored sealed by the Android Keystore, and computed on the
 *   watch (works offline).
 * - Text-message codes: a code in a forwarded SMS raises an alert ("Code from
 *   your bank"); the digits only appear after the PIN.
 * - Push approvals (Duo, Microsoft Authenticator, Okta): an alert; after the
 *   PIN, the approval app opens so you can approve there.
 *
 * Codes are never put in Kip's status line, never sent to the agent or any
 * server, and only read aloud if you turn that on. The codes screen blocks
 * screenshots.
 */
class TwoFactorPlugin : Plugin("twofa", "Codes", "2FA codes behind a PIN", "#a78bfa") {
    override val buzz = longArrayOf(0, 30, 60, 30, 60, 30)
    override val settings = listOf(
        PluginSetting("sms", "Codes from texts", "Catch codes in text messages", true),
        PluginSetting("approvals", "Sign-in approvals", "Duo, Microsoft, Okta prompts", true),
        PluginSetting("readAloud", "Read codes aloud", "Off: codes only show on screen", false),
    )

    private val main = Handler(Looper.getMainLooper())
    private val store get() = host.app.store

    // ------------------------------------------------------------ accounts

    var accounts: List<OtpAccount>
        get() = store.get(K_ACCOUNTS)?.lines()?.filter { it.isNotBlank() }?.mapNotNull { runCatching { OtpImport.uri(it) }.getOrNull() } ?: emptyList()
        private set(v) = store.put(K_ACCOUNTS, v.joinToString("\n") { it.toUri() })

    /** Imports an export left in Downloads by `adb push`, then deletes the file. */
    fun importFromDownloads(): String {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val f = IMPORT_NAMES.map { File(dir, it) }.firstOrNull { it.exists() }
            ?: return "Put an export at Download/${IMPORT_NAMES[0]} first"
        return try {
            val found = OtpImport.parse(f.readText())
            if (found.isEmpty()) return "No codes found in ${f.name}"
            val merged = (accounts + found).distinct()
            accounts = merged
            "Imported ${found.size}; ${merged.size} accounts in all"
        } catch (e: Exception) { e.message ?: "Couldn't read ${f.name}" } finally {
            // The export holds every secret in plain text: never leave it behind.
            runCatching { f.writeBytes(ByteArray(f.length().toInt())); f.delete() }
        }
    }

    fun clearAccounts() = store.put(K_ACCOUNTS, null)

    // ------------------------------------------------------------ PIN

    val hasPin: Boolean get() = store.get(K_PIN) != null
    private var unlockedUntil = 0L
    private var failures = 0
    private var lockedUntil = 0L

    fun savePin(pin: String) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        store.put(K_PIN, b64(salt) + ":" + b64(hash(pin, salt)))
    }

    /** Checks a PIN. Five wrong tries lock it for five minutes. */
    fun checkPin(pin: String): PinResult {
        val now = SystemClock.elapsedRealtime()
        if (now < lockedUntil) return PinResult.LOCKED
        val (s, h) = (store.get(K_PIN) ?: return PinResult.OK).split(':')
        return if (MessageDigest.isEqual(hash(pin, unb64(s)), unb64(h))) {
            failures = 0; unlockedUntil = now + UNLOCK_MS; PinResult.OK
        } else {
            failures++
            if (failures >= 5) { failures = 0; lockedUntil = now + 5 * 60_000; PinResult.LOCKED } else PinResult.WRONG
        }
    }

    /** Runs [then] after the PIN, or straight away within a minute of the last unlock. */
    fun withPin(title: String, then: () -> Unit) {
        val ui = host.ui ?: return
        if (!hasPin) { ui.setPin { then() }; return }
        if (SystemClock.elapsedRealtime() < unlockedUntil) then() else ui.askPin(title, then)
    }

    private fun hash(pin: String, salt: ByteArray): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(PBEKeySpec(pin.toCharArray(), salt, 20_000, 256)).encoded
    private fun b64(b: ByteArray) = android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP)
    private fun unb64(s: String) = android.util.Base64.decode(s, android.util.Base64.NO_WRAP)

    // ------------------------------------------------------------ showing codes

    fun showAll() = withPin("Codes") {
        val items = accounts.map { CodeItem(it.label, account = it) }
        host.ui?.showCodes(items)
        if (setting("readAloud") && items.size == 1) speakCode(items[0].account!!.code(System.currentTimeMillis()))
    }

    private fun speakCode(code: String) = host.app.voice.speak(code.toCharArray().joinToString(" "))

    // ------------------------------------------------------------ notifications

    private class SmsHit(val from: String, val code: String)
    private class Approval(val app: String, val pi: PendingIntent?)

    override fun onNotification(sbn: StatusBarNotification) {
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val ex = n.extras
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString() ?: ""
        val approver = APPROVERS[sbn.packageName]
        when {
            approver != null && setting("approvals") ->
                host.post(Alert(this, sbn.key, States.approve, "$approver: approve sign-in?", Approval(approver, n.contentIntent)))
            setting("sms") && (sbn.packageName in SMS_APPS || n.category == Notification.CATEGORY_MESSAGE) &&
                sbn.packageName !in MESSENGERS -> {
                val code = SmsCode.find("$title $text") ?: return
                // Only "who it's from" goes on screen; the digits wait for the PIN.
                host.post(Alert(this, "sms." + sbn.key, States.nudge, "Code from ${title.ifBlank { "a text" }}", SmsHit(title, code)))
                main.postDelayed({ host.dismiss("sms." + sbn.key) }, 10 * 60_000L) // codes go stale
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (APPROVERS.containsKey(sbn.packageName)) host.dismiss(sbn.key)
    }

    override fun onTap(a: Alert): Boolean {
        when (val p = a.payload) {
            is SmsHit -> withPin("Code") {
                host.ui?.showCodes(listOf(CodeItem("From ${p.from}", fixed = p.code)))
                if (setting("readAloud")) speakCode(p.code)
                host.dismiss(a.key)
            }
            is Approval -> withPin(p.app) { host.dismiss(a.key); host.ui?.openPending(p.pi) }
            else -> return false
        }
        return true
    }

    companion object {
        const val K_ACCOUNTS = "otp.accounts"
        const val K_PIN = "otp.pin"
        const val UNLOCK_MS = 60_000L
        val IMPORT_NAMES = listOf("opencharm-2fa.txt", "opencharm-2fa.2fas")
        val SMS_APPS = setOf("com.google.android.apps.messaging", "com.android.mms", "com.android.messaging", "com.samsung.android.messaging")
        val MESSENGERS = setOf("org.thoughtcrime.securesms", "com.whatsapp")
        val APPROVERS = mapOf("com.duosecurity.duomobile" to "Duo", "com.azure.authenticator" to "Microsoft", "com.okta.android.auth" to "Okta")
    }
}

enum class PinResult { OK, WRONG, LOCKED }

/** A round keypad. Four to eight digits, then the check. */
class PinPad(context: Context, private val title: String, private val onPin: (String) -> Unit, private val onCancel: () -> Unit) : View(context) {
    private var entered = ""
    var message: String? = null; set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif", Typeface.BOLD); textAlign = Paint.Align.CENTER }
    private val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "✕", "0", "✓")
    private val rects = ArrayList<RectF>()

    init { setBackgroundColor(Color.BLACK); isClickable = true; contentDescription = "PIN pad" }

    fun clear() { entered = ""; invalidate() }

    override fun onDraw(c: Canvas) {
        val s = min(width, height).toFloat()
        val cx = width / 2f; val top = height / 2f - s / 2
        p.color = Color.WHITE; p.textSize = s * .055f
        c.drawText(message ?: title, cx, top + s * .17f, p)
        // Dots for what's typed.
        val n = maxOf(4, entered.length)
        for (i in 0 until n) {
            p.color = if (i < entered.length) Color.parseColor("#a78bfa") else Color.rgb(58, 62, 69)
            c.drawCircle(cx + (i - (n - 1) / 2f) * s * .05f, top + s * .235f, s * .015f, p)
        }
        rects.clear()
        val kw = s * .17f; val kh = s * .125f
        for ((i, k) in keys.withIndex()) {
            val col = i % 3; val row = i / 3
            val x = cx + (col - 1) * kw * 1.08f; val y = top + s * .36f + row * kh * 1.06f
            val r = RectF(x - kw / 2, y - kh / 2, x + kw / 2, y + kh / 2); rects.add(r)
            p.color = when (k) { "✓" -> Color.parseColor("#4ade80"); "✕" -> Color.rgb(58, 62, 69); else -> Color.rgb(34, 37, 42) }
            c.drawRoundRect(r, kh / 2, kh / 2, p)
            p.color = if (k == "✓") Color.rgb(29, 27, 25) else Color.WHITE; p.textSize = s * .06f
            c.drawText(k, x, y + p.textSize * .35f, p)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked != MotionEvent.ACTION_UP) return true
        val i = rects.indexOfFirst { it.contains(e.x, e.y) }
        if (i < 0) return true
        Buzz.tick(context)
        when (val k = keys[i]) {
            "✕" -> if (entered.isEmpty()) onCancel() else entered = entered.dropLast(1)
            "✓" -> if (entered.length >= 4) onPin(entered)
            else -> if (entered.length < 8) entered += k
        }
        message = null
        invalidate()
        return true
    }
}

/** The codes screen: big digits and a countdown ring per account. Swipe to page; tap to close. */
class CodesView(context: Context, private val items: List<CodeItem>, private val onClose: () -> Unit) : View(context) {
    private var index = 0
    private var downX = 0f
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val opened = SystemClock.elapsedRealtime()

    init { setBackgroundColor(Color.BLACK); isClickable = true }

    override fun onDraw(c: Canvas) {
        // Close by itself after two minutes so codes don't sit on screen.
        if (SystemClock.elapsedRealtime() - opened > 120_000) { onClose(); return }
        val s = min(width, height).toFloat(); val cx = width / 2f; val cy = height / 2f
        if (items.isEmpty()) {
            p.color = Color.WHITE; p.textSize = s * .05f; p.typeface = Typeface.DEFAULT_BOLD
            c.drawText("No codes yet", cx, cy - s * .02f, p)
            p.color = Color.rgb(154, 160, 168); p.textSize = s * .036f; p.typeface = Typeface.DEFAULT
            c.drawText("Import them from the panel: Plugins › Codes", cx, cy + s * .05f, p)
            return
        }
        val it = items[index]
        val now = System.currentTimeMillis()
        val code = it.fixed ?: it.account!!.code(now)
        val acc = it.account
        if (acc != null) {
            val left = acc.secondsLeft(now).toFloat() - (now % 1000) / 1000f
            ring.strokeWidth = s * .018f
            ring.color = Color.rgb(34, 37, 42); c.drawCircle(cx, cy, s * .46f, ring)
            ring.color = if (left < 6) Color.parseColor("#ff5a4f") else Color.parseColor("#a78bfa")
            c.drawArc(RectF(cx - s * .46f, cy - s * .46f, cx + s * .46f, cy + s * .46f), -90f, 360f * left / acc.period, false, ring)
        }
        p.color = Color.rgb(184, 188, 196); p.textSize = s * .05f; p.typeface = Typeface.DEFAULT_BOLD
        c.drawText(ellipsize(it.label, 26), cx, cy - s * .13f, p)
        p.color = Color.WHITE; p.textSize = s * (if (code.length > 6) .13f else .16f); p.typeface = Typeface.MONOSPACE
        val shown = if (code.length == 6) code.substring(0, 3) + " " + code.substring(3) else code
        c.drawText(shown, cx, cy + p.textSize * .35f, p)
        if (items.size > 1) {
            for (i in items.indices.take(12)) {
                p.color = if (i == index) Color.WHITE else Color.rgb(58, 62, 69)
                c.drawCircle(cx + (i - (min(items.size, 12) - 1) / 2f) * s * .035f, cy + s * .2f, s * .009f, p)
            }
            p.color = Color.rgb(107, 112, 120); p.textSize = s * .033f; p.typeface = Typeface.DEFAULT
            c.drawText("Swipe for more · tap to close", cx, cy + s * .29f, p)
        }
        postInvalidateDelayed(250)
    }

    private fun ellipsize(s: String, n: Int) = if (s.length <= n) s else s.take(n - 1) + "…"

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> downX = e.x
            MotionEvent.ACTION_UP -> {
                val dx = e.x - downX
                when {
                    dx < -width * .12f && index < items.size - 1 -> index++
                    dx > width * .12f && index > 0 -> index--
                    kotlin.math.abs(dx) < width * .05f -> onClose()
                }
                invalidate()
            }
        }
        return true
    }
}
