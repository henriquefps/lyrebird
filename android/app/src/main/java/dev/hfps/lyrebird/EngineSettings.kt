package dev.hfps.lyrebird

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class EngineMode { LOCAL, CLOUD }

/**
 * Which engine is active, the Gemini model, its custom vocabulary and the API key. The key is stored encrypted
 * with an Android Keystore key (AES-GCM), so it is unreadable outside this app and never leaves in a backup.
 */
object EngineSettings {
    private const val PREFS_NAME = "lyrebird"
    private const val KEY_MODE = "engine_mode"
    private const val KEY_API_KEY_LEGACY = "gemini_api_key"
    private const val KEY_API_KEY = "gemini_api_key_enc"
    private const val KEY_MODEL = "gemini_model"
    private const val KEY_VOCABULARY = "gemini_vocabulary"
    private const val KEYSTORE_ALIAS = "lyrebird-gemini-key"
    const val MAX_VOCABULARY = 1000

    @Volatile private var cachedKey: String? = null

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun mode(context: Context): EngineMode =
        runCatching { EngineMode.valueOf(prefs(context).getString(KEY_MODE, null) ?: "") }.getOrDefault(EngineMode.LOCAL)

    fun setMode(context: Context, mode: EngineMode) = prefs(context).edit().putString(KEY_MODE, mode.name).apply()

    fun apiKey(context: Context): String {
        cachedKey?.let { return it }
        val p = prefs(context)
        p.getString(KEY_API_KEY_LEGACY, null)?.let { plain -> // written in plain text by older versions
            setApiKey(context, plain)
            p.edit().remove(KEY_API_KEY_LEGACY).apply()
            return plain.trim()
        }
        val key = p.getString(KEY_API_KEY, null)?.let { runCatching { decrypt(it) }.getOrNull() } ?: ""
        cachedKey = key
        return key
    }

    fun setApiKey(context: Context, key: String) {
        val trimmed = key.trim()
        prefs(context).edit().apply {
            if (trimmed.isEmpty()) remove(KEY_API_KEY) else putString(KEY_API_KEY, encrypt(trimmed))
        }.apply()
        cachedKey = trimmed
    }

    /** Older versions stored any model id; only the two transcription models are offered now. */
    fun model(context: Context): String =
        prefs(context).getString(KEY_MODEL, null)?.takeIf { it in GeminiModelCatalog.ALL } ?: GeminiModelCatalog.DEFAULT

    fun setModel(context: Context, model: String) = prefs(context).edit().putString(KEY_MODEL, model).apply()

    /** Terms Gemini should recognise (names, jargon), one per line in settings. */
    fun vocabulary(context: Context): List<String> = parseVocabulary(prefs(context).getString(KEY_VOCABULARY, "") ?: "")

    fun vocabularyText(context: Context): String = vocabulary(context).joinToString("\n")

    fun setVocabulary(context: Context, text: String) =
        prefs(context).edit().putString(KEY_VOCABULARY, parseVocabulary(text).joinToString("\n")).apply()

    fun parseVocabulary(text: String): List<String> =
        text.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_VOCABULARY)

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(KEYSTORE_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
        }.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secretKey()) }
        return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(plain.toByteArray()))
    }

    private fun decrypt(stored: String): String {
        val bytes = Base64.getDecoder().decode(stored)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, bytes, 0, 12))
        return String(cipher.doFinal(bytes, 12, bytes.size - 12))
    }
}
