package com.klischa.llmnotes.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.klischa.llmnotes.api.LLMProviderType
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Защищённое локальное хранилище API-ключей.
 *
 * - Шифрует каждый API-ключ с помощью AES-256-GCM и ключа в Android Keystore
 *   (уникальный 12-байтный IV для каждой записи).
 * - При первом запуске автоматически переносит старые открытые ключи из `llm_app_prefs`
 *   в зашифрованное хранилище и немедленно удаляет их открытый текст с диска.
 * - Для интерфейса отдаёт только замаскированный отпечаток (например `sk-••••••••a9f3`),
 *   чтобы открытый ключ никогда не отображался после сохранения и не попадал в логи/скриншоты.
 */
object SecureKeyStore {
    private const val TAG = "SecureKeyStore"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "llmnotes_api_keys_aes_v1"
    private const val SECURE_PREFS_NAME = "llm_secure_keys_v1"
    private const val LEGACY_PREFS_NAME = "llm_app_prefs"
    private const val PREFIX_KEYSTORE = "ks1:"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128

    @Volatile
    private var migrated = false

    private fun prefKey(provider: LLMProviderType): String = "enc_key_${provider.name}"

    /**
     * Однократная миграция старых открытых ключей из `llm_app_prefs` в зашифрованное хранилище
     * с немедленным удалением открытого текста из старых настроек.
     */
    @Synchronized
    fun migrateLegacyPlaintextKeys(context: Context) {
        if (migrated) return
        val appCtx = context.applicationContext
        val legacy = appCtx.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        val sharedOpenCodeKey = legacy.getString("opencode_api_key", null)?.trim().orEmpty()

        val legacyMap = listOf(
            LLMProviderType.DEEPSEEK to legacy.getString("deepseek_key", null),
            LLMProviderType.OPENROUTER to legacy.getString("openrouter_key", null),
            LLMProviderType.GROQ to legacy.getString("groq_key", null),
            LLMProviderType.OPENCODE_ZEN to (legacy.getString("opencode_zen_key", null) ?: sharedOpenCodeKey),
            LLMProviderType.OPENCODE_GO to (legacy.getString("opencode_go_key", null) ?: sharedOpenCodeKey)
        )

        var hadLegacyKeys = false
        var migrationFailed = false
        for ((provider, rawVal) in legacyMap) {
            val clean = rawVal?.trim().orEmpty()
            if (clean.isNotEmpty()) {
                hadLegacyKeys = true
                if (!hasKeyInternal(appCtx, provider)) {
                    try {
                        saveKeyInternal(appCtx, provider, clean)
                    } catch (e: Exception) {
                        migrationFailed = true
                        Log.e(TAG, "Не удалось перенести ключ ${provider.name} в Android Keystore: ${e.message}")
                    }
                }
            }
        }

        // Удаляем следы открытых ключей только после успешного шифрования всех перенесённых ключей.
        val hasAnyLegacyField = listOf(
            "deepseek_key",
            "openrouter_key",
            "groq_key",
            "opencode_zen_key",
            "opencode_go_key",
            "opencode_api_key"
        ).any { legacy.contains(it) }

        if ((hadLegacyKeys || hasAnyLegacyField) && !migrationFailed) {
            legacy.edit()
                .remove("deepseek_key")
                .remove("openrouter_key")
                .remove("groq_key")
                .remove("opencode_zen_key")
                .remove("opencode_go_key")
                .remove("opencode_api_key")
                .commit()
            Log.i(TAG, "Старые открытые API-ключи перенесены в зашифрованное хранилище и очищены.")
        }
        migrated = !migrationFailed
    }

    @Synchronized
    fun saveKey(context: Context, provider: LLMProviderType, rawKey: String) {
        val appCtx = context.applicationContext
        migrateLegacyPlaintextKeys(appCtx)
        saveKeyInternal(appCtx, provider, rawKey)
    }

    @Synchronized
    fun deleteKey(context: Context, provider: LLMProviderType) {
        val appCtx = context.applicationContext
        migrateLegacyPlaintextKeys(appCtx)
        appCtx.getSharedPreferences(SECURE_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(prefKey(provider))
            .commit()
    }

    @Synchronized
    fun getKey(context: Context, provider: LLMProviderType): String {
        val appCtx = context.applicationContext
        migrateLegacyPlaintextKeys(appCtx)
        val stored = appCtx.getSharedPreferences(SECURE_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(prefKey(provider), null)
            ?: return ""
        return decrypt(stored) ?: ""
    }

    @Synchronized
    fun hasKey(context: Context, provider: LLMProviderType): Boolean {
        val appCtx = context.applicationContext
        migrateLegacyPlaintextKeys(appCtx)
        return hasKeyInternal(appCtx, provider)
    }

    /** Stores arbitrary app secrets encrypted with the same Android Keystore AES-GCM key. */
    @Synchronized
    fun saveSecret(context: Context, key: String, value: String) {
        val prefs = context.applicationContext.getSharedPreferences(SECURE_PREFS_NAME, Context.MODE_PRIVATE)
        if (value.isBlank()) prefs.edit().remove("secret_$key").commit()
        else prefs.edit().putString("secret_$key", encrypt(value.trim())).commit()
    }

    @Synchronized
    fun getSecret(context: Context, key: String): String {
        val stored = context.applicationContext.getSharedPreferences(SECURE_PREFS_NAME, Context.MODE_PRIVATE)
            .getString("secret_$key", null) ?: return ""
        return decrypt(stored).orEmpty()
    }

    /**
     * Возвращает безопасную замаскированную строку для показа в UI (например `sk-••••••••a9f3`),
     * либо пустую строку, если ключ не задан.
     */
    @Synchronized
    fun getKeyMask(context: Context, provider: LLMProviderType): String {
        val raw = getKey(context, provider)
        return maskSecret(raw)
    }

    @Synchronized
    fun getAllKeyMasks(context: Context): Map<LLMProviderType, String> {
        val appCtx = context.applicationContext
        migrateLegacyPlaintextKeys(appCtx)
        val result = mutableMapOf<LLMProviderType, String>()
        for (provider in LLMProviderType.values()) {
            val mask = getKeyMask(appCtx, provider)
            if (mask.isNotEmpty()) {
                result[provider] = mask
            }
        }
        return result
    }

    fun maskSecret(secret: String): String {
        val s = secret.trim()
        if (s.isEmpty()) return ""
        return when {
            s.length >= 12 -> "${s.take(3)}••••••••${s.takeLast(4)}"
            s.length >= 8 -> "${s.take(2)}••••••${s.takeLast(2)}"
            else -> "••••••••"
        }
    }

    private fun hasKeyInternal(appCtx: Context, provider: LLMProviderType): Boolean {
        val stored = appCtx.getSharedPreferences(SECURE_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(prefKey(provider), null)
            ?: return false
        return !decrypt(stored).isNullOrEmpty()
    }

    private fun saveKeyInternal(appCtx: Context, provider: LLMProviderType, rawKey: String) {
        val clean = rawKey.trim()
        val prefs = appCtx.getSharedPreferences(SECURE_PREFS_NAME, Context.MODE_PRIVATE)
        if (clean.isEmpty()) {
            prefs.edit().remove(prefKey(provider)).commit()
            return
        }
        val encrypted = encrypt(clean)
        prefs.edit().putString(prefKey(provider), encrypted).commit()
    }

    private fun getOrCreateKeystoreSecretKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun encrypt(plainText: String): String {
        val plainBytes = plainText.toByteArray(Charsets.UTF_8)
        val key = try {
            getOrCreateKeystoreSecretKey()
        } catch (e: Exception) {
            // Fail closed: never fall back to a predictable software key.
            Log.e(TAG, "AndroidKeyStore недоступен: ${e.message}")
            throw IllegalStateException("Защищённое хранилище Android Keystore недоступно", e)
        }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val cipherBytes = cipher.doFinal(plainBytes)
            val combined = ByteArray(iv.size + cipherBytes.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(cipherBytes, 0, combined, iv.size, cipherBytes.size)
            return PREFIX_KEYSTORE + Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось зашифровать секрет: ${e.message}")
            throw IllegalStateException("Ошибка шифрования секрета", e)
        }
    }

    private fun decrypt(stored: String): String? {
        return try {
            // Legacy "fb1:" values used a key derived from ANDROID_ID. That scheme is
            // intentionally not accepted anymore; the user must re-enter the secret.
            if (!stored.startsWith(PREFIX_KEYSTORE)) return null
            val b64 = stored.removePrefix(PREFIX_KEYSTORE)
            val combined = Base64.decode(b64, Base64.NO_WRAP)
            if (combined.size <= GCM_IV_BYTES) return null
            val iv = combined.copyOfRange(0, GCM_IV_BYTES)
            val cipherBytes = combined.copyOfRange(GCM_IV_BYTES, combined.size)
            val key = getOrCreateKeystoreSecretKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "Не удалось расшифровать API-ключ: ${e.message}")
            null
        }
    }
}
