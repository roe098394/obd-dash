package uk.mark.obddash

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The Just Eat button: opens the Just Eat Courier app and, for a few minutes after, lets the
 * auto-tap helper (UsbPopupService) fill in Mark's email and password, press Sign in, and pop up a
 * big number pad for the emailed code. It never touches the face scan.
 *
 * The login is kept only on this phone, encrypted with a key held in the Android Keystore,
 * never in the code (the repo is public).
 */
object JustEat {
    const val PKG = "com.justeat.courier.uk"
    private const val KEY_EMAIL = "je_email"
    private const val KEY_PASS = "je_pass"
    private const val KEY_ALIAS = "c1dash_justeat"

    /** The helper only acts on Just Eat's screens until this time. */
    @Volatile var armedUntil = 0L
    @Volatile var email = ""
    @Volatile var password = ""

    val armed get() = System.currentTimeMillis() < armedUntil
    val hasLogin get() = email.isNotEmpty() && password.isNotEmpty()

    fun load(prefs: SharedPreferences) {
        email = decrypt(prefs.getString(KEY_EMAIL, null)) ?: ""
        password = decrypt(prefs.getString(KEY_PASS, null)) ?: ""
    }

    fun save(prefs: SharedPreferences, newEmail: String, newPass: String) {
        prefs.edit()
            .putString(KEY_EMAIL, encrypt(newEmail))
            .putString(KEY_PASS, encrypt(newPass))
            .apply()
        email = newEmail
        password = newPass
    }

    /** The courier app's launch intent (also finds it if Just Eat ever changes the package name). */
    fun launchIntent(ctx: Context): Intent? {
        val pm = ctx.packageManager
        pm.getLaunchIntentForPackage(PKG)?.let { return it }
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val other = pm.queryIntentActivities(main, 0).firstOrNull {
            val p = it.activityInfo.packageName
            p.startsWith("com.justeat.courier") || p.startsWith("com.justeat.driver")
        } ?: return null
        return pm.getLaunchIntentForPackage(other.activityInfo.packageName)
    }

    fun isJustEat(pkg: String?) = pkg != null && (pkg.startsWith("com.justeat") || pkg.startsWith("com.just_eat"))

    /** Arms the helper for 4 minutes (long enough for the code email to arrive). */
    fun arm() {
        armedUntil = System.currentTimeMillis() + 4 * 60_000
    }

    fun disarm() {
        armedUntil = 0L
    }

    // ---------- Keystore encryption ----------

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String? = try {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.encodeToString(c.iv, Base64.NO_WRAP)
        val body = Base64.encodeToString(c.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        "$iv:$body"
    } catch (_: Exception) { null }

    private fun decrypt(stored: String?): String? = try {
        if (stored.isNullOrEmpty()) null else {
            val (iv, body) = stored.split(':', limit = 2)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(c.doFinal(Base64.decode(body, Base64.NO_WRAP)), Charsets.UTF_8)
        }
    } catch (_: Exception) { null }
}
