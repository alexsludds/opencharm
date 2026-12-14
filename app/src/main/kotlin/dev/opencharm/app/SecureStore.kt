package dev.opencharm.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Small key-value store whose values are sealed with an AES key that lives
 * in the Android Keystore, for device tokens, the SDK token and the TP-Link
 * login. Keys (names) are stored in the clear.
 */
class SecureStore(context: Context) {
    private val prefs = context.getSharedPreferences("opencharm.secure", Context.MODE_PRIVATE)

    private val key: SecretKey by lazy {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    }

    @Synchronized fun put(name: String, value: String?) {
        if (value == null) { prefs.edit().remove(name).apply(); return }
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key)
        val sealed = c.iv + c.doFinal(value.toByteArray())
        prefs.edit().putString(name, Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
    }

    @Synchronized fun get(name: String): String? {
        val raw = prefs.getString(name, null) ?: return null
        return try {
            val b = Base64.decode(raw, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, b, 0, 12))
            String(c.doFinal(b, 12, b.size - 12))
        } catch (e: Exception) { null }
    }

    /** Whether a value is stored under [name], readable or not. */
    @Synchronized fun has(name: String): Boolean = prefs.contains(name)

    @Synchronized fun clear(vararg names: String) { prefs.edit().apply { names.forEach { remove(it) } }.apply() }

    private companion object { const val ALIAS = "opencharm.store" }
}

/** Plain settings. */
class Settings(context: Context) {
    companion object { const val ANY_KEY = -1 }
    private val p = context.getSharedPreferences("opencharm.settings", Context.MODE_PRIVATE)
    /** Key code of the button held to talk; [ANY_KEY] means any button except volume. */
    var talkKey: Int get() = p.getInt("talkKey", ANY_KEY); set(v) = p.edit().putInt("talkKey", v).apply()
    var quiet: Boolean get() = p.getBoolean("quiet", false); set(v) = p.edit().putBoolean("quiet", v).apply()
    var micOff: Boolean get() = p.getBoolean("micOff", false); set(v) = p.edit().putBoolean("micOff", v).apply()
    var alwaysOn: Boolean get() = p.getBoolean("alwaysOn", false); set(v) = p.edit().putBoolean("alwaysOn", v).apply()
    var holdScreenToTalk: Boolean get() = p.getBoolean("holdScreen", true); set(v) = p.edit().putBoolean("holdScreen", v).apply()
    /** Never use the agent: answer only what the watch can do by itself. */
    var offlineOnly: Boolean get() = p.getBoolean("offlineOnly", false); set(v) = p.edit().putBoolean("offlineOnly", v).apply()
    var autoUpdate: Boolean get() = p.getBoolean("autoUpdate", true); set(v) = p.edit().putBoolean("autoUpdate", v).apply()
    /** Screen brightness for the launcher window, 0..1. */
    var brightness: Float get() = p.getFloat("brightness", .6f); set(v) = p.edit().putFloat("brightness", v).apply()
    fun pluginOn(id: String, default: Boolean = true) = p.getBoolean("plugin.$id", default)
    fun setPluginOn(id: String, on: Boolean) = p.edit().putBoolean("plugin.$id", on).apply()
    fun flag(key: String, default: Boolean) = p.getBoolean(key, default)
    fun setFlag(key: String, v: Boolean) = p.edit().putBoolean(key, v).apply()
    var speakReplies: Boolean get() = p.getBoolean("speakReplies", true); set(v) = p.edit().putBoolean("speakReplies", v).apply()
    var provider: String get() = p.getString("provider", "muse") ?: "muse"; set(v) = p.edit().putString("provider", v).apply()
    var kasaHosts: Set<String> get() = p.getStringSet("kasaHosts", emptySet()) ?: emptySet(); set(v) = p.edit().putStringSet("kasaHosts", v).apply()
}
