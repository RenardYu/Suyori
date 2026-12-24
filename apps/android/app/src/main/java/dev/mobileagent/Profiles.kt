package dev.mobileagent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class Provider(val id: String, val label: String, val defaultModel: String, val endpoint: String, val keyPage: String) {

    OPENAI("openai", "ChatGPT", "gpt-5.4-mini", "https://api.openai.com/v1/chat/completions",
        "https://platform.openai.com/api-keys"),
    DEEPSEEK("deepseek", "DeepSeek", "deepseek-flash", "https://api.deepseek.com/chat/completions",
        "https://platform.deepseek.com/api_keys"),
    CUSTOM("custom", "自定义兼容", "gpt-4o-mini", "https://api.openai.com/v1/chat/completions",
        "https://openrouter.ai/keys");

    fun taskUrl(api: String, customBaseUrl: String? = null) = when {
        this == CUSTOM && api == "chat" -> {
            val base = (customBaseUrl?.trim()?.trimEnd('/') ?: "https://api.openai.com/v1")
            if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
        }
        api == "chat" -> endpoint
        this == OPENAI && api == "responses" -> "https://api.openai.com/v1/responses"
        else -> throw IllegalArgumentException("不支持的模型协议")
    }

    fun modelsUrl(customBaseUrl: String? = null): String = if (this == CUSTOM) {
        val base = (customBaseUrl?.trim()?.trimEnd('/') ?: "https://api.openai.com/v1")
            .removeSuffix("/chat/completions")
        "$base/models"
    } else endpoint.removeSuffix("chat/completions") + "models"

    val modelsUrl get() = modelsUrl(null)
}

// 偏好文件只写随机 IV、密文和当前选项。服务名参与认证，避免密文被换到另一家。
class Profiles(context: Context, private val name: String = "dev.mobileagent.profiles") {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    val selected get() = Provider.entries.find { it.id == prefs.getString("active", null) && has(it) }
    fun has(provider: Provider) = prefs.contains(provider.id)

    fun model(provider: Provider) = prefs.getString("model.${provider.id}", null) ?: provider.defaultModel
    fun customBaseUrl(): String = prefs.getString("custom.base_url", null) ?: "https://api.openai.com/v1"

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(name, null) as? SecretKey)?.let { return it }
        check(create)
        val generator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return generator.generateKey()
    }

    fun saveSecret(slot: String, secret: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        cipher.updateAAD(slot.toByteArray())
        check(cipher.iv.size == 12)
        val encoded = Base64.encodeToString(cipher.iv + cipher.doFinal(secret.toByteArray()), Base64.NO_WRAP)
        check(prefs.edit().putString("secret.$slot", encoded).commit())
    }

    fun readSecret(slot: String): String? {
        val raw = prefs.getString("secret.$slot", null) ?: return null
        return runCatching {
            val bytes = Base64.decode(raw, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes, 0, 12))
            cipher.updateAAD(slot.toByteArray())
            String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
        }.getOrNull()
    }

    fun removeSecret(slot: String) {
        prefs.edit().remove("secret.$slot").apply()
    }

    fun save(provider: Provider, token: String, model: String = provider.defaultModel, baseUrl: String? = null) {
        require(validModelId(model))
        val edit = prefs.edit().putString("model.${provider.id}", model).putString("active", provider.id)
        if (provider == Provider.CUSTOM && !baseUrl.isNullOrBlank()) {
            val cleaned = baseUrl.trim().trimEnd('/')
            require(cleaned.startsWith("https://")) { "自定义端点仅支持 HTTPS" }
            edit.putString("custom.base_url", cleaned)
        }
        // 只切换模型时保留原密文，不要求再次粘贴密钥。
        if (token.isEmpty() && has(provider)) {
            check(edit.commit())
            return
        }
        require(token.isNotEmpty() && token.all { it in '!'..'~' })
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        cipher.updateAAD(provider.id.toByteArray())
        check(cipher.iv.size == 12)
        val encoded = Base64.encodeToString(cipher.iv + cipher.doFinal(token.toByteArray()), Base64.NO_WRAP)
        check(edit.putString(provider.id, encoded).commit())
    }

    fun read(provider: Provider): String {
        val bytes = Base64.decode(checkNotNull(prefs.getString(provider.id, null)), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(provider.id.toByteArray())
        return String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    }

    fun select(provider: Provider?) {
        require(provider == null || has(provider))
        check(prefs.edit().putString("active", provider?.id).commit())
    }

    fun remove(provider: Provider) {
        val edit = prefs.edit().remove(provider.id).remove("model.${provider.id}")
        if (provider == Provider.CUSTOM) edit.remove("custom.base_url")
        if (selected == provider) edit.remove("active")
        check(edit.commit())
    }
}
