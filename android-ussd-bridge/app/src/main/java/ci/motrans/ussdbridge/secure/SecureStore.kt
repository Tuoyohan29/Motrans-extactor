package ci.motrans.ussdbridge.secure

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// Reglages sensibles chiffres par une cle AES du Android Keystore (jamais exportable).
// URL, identifiant, jeton et PIN. Le PIN n'est jamais affiche, ni envoye, ni journalise.
class SecureStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("secure_store", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = get("url").ifEmpty { ci.motrans.ussdbridge.BuildConfig.DEFAULT_SERVER_URL }
        set(v) = put("url", v.trim())
    var extractorId: String
        get() = get("id")
        set(v) = put("id", v.trim())
    var token: String
        get() = get("token")
        set(v) = put("token", v.trim())

    fun setPin(pin: String) = put("pin", pin)
    fun pin(): String? = get("pin").ifEmpty { null }
    fun hasPin(): Boolean = prefs.contains("pin")
    fun clearPin() = prefs.edit().remove("pin").apply()

    val configured: Boolean get() = serverUrl.isNotEmpty() && extractorId.isNotEmpty() && token.isNotEmpty()

    // Arret d'urgence recu du serveur (ou bouton Arreter) : persiste pour survivre au reboot.
    var stopped: Boolean
        get() = prefs.getBoolean("stopped", false)
        set(v) = prefs.edit().putBoolean("stopped", v).apply()

    private fun put(name: String, value: String) {
        if (value.isEmpty()) { prefs.edit().remove(name).apply(); return }
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val enc = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val packed = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(enc, Base64.NO_WRAP)
        prefs.edit().putString(name, packed).apply()
    }

    private fun get(name: String): String {
        val packed = prefs.getString(name, null) ?: return ""
        return try {
            val (iv, enc) = packed.split(":")
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(enc, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) {
            ""
        }
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    companion object {
        private const val ALIAS = "motrans_agent_key"
        private const val TRANSFORM = "AES/GCM/NoPadding"
    }
}
