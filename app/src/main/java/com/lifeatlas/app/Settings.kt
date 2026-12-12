package com.lifeatlas.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.net.URI
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class Settings(context:Context) {
    val prefs=context.getSharedPreferences("atlas_settings",Context.MODE_PRIVATE)
    init {
        val oldBuildSettings=listOf("build_repo","build_branch","github_build_token","build_url","build_token")
        if(oldBuildSettings.any(prefs::contains)) {
            prefs.edit().apply { oldBuildSettings.forEach { remove(it) } }.apply()
        }
    }
    private fun secret():SecretKey {
        val store=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
        (store.getKey("atlas-settings",null) as? SecretKey)?.let{return it}
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply{init(KeyGenParameterSpec.Builder("atlas-settings",KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())}.generateKey()
    }
    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }
    fun getSecret(name:String):String=runCatching {val data=Base64.decode(prefs.getString(name,null) ?: return "",Base64.NO_WRAP);val cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,secret(),GCMParameterSpec(128,data.copyOfRange(0,12)));String(cipher.doFinal(data.copyOfRange(12,data.size)))}.getOrDefault("")
    fun ai(): AiConfig {
        val mode = AiAuthMode.fromId(prefs.getString("auth_mode", null))
        val oauth = if (mode == AiAuthMode.CHATGPT_OAUTH) chatGptOAuth() else null
        val customHeaders = parseCustomHeadersText(getSecret("custom_headers"))
        val openCodeSid = stableOpenCodeSessionId()
        return if (mode == AiAuthMode.CHATGPT_OAUTH && oauth != null) {
            AiConfig(
                endpoint = prefs.getString("endpoint", "").orEmpty().ifBlank { AiConfig.OPENAI_RESPONSES_ENDPOINT },
                key = oauth.accessToken,
                model = prefs.getString("model", "").orEmpty().ifBlank { AiConfig.OPENAI_RESPONSES_MODEL },
                thinkingLevel = ThinkingLevel.fromId(prefs.getString("thinking_level", null)),
                authMode = AiAuthMode.CHATGPT_OAUTH,
                oauthAccount = oauth.accountLabel,
                customHeaders = customHeaders,
                openCodeSessionId = openCodeSid
            )
        } else {
            AiConfig(
                endpoint = prefs.getString("endpoint", "").orEmpty(),
                key = getSecret("api_key"),
                model = prefs.getString("model", "").orEmpty(),
                thinkingLevel = ThinkingLevel.fromId(prefs.getString("thinking_level", null)),
                authMode = AiAuthMode.API_KEY,
                customHeaders = customHeaders,
                openCodeSessionId = openCodeSid
            )
        }
    }
    fun hasAi(): Boolean = ai().configured
    /** 零 KeyStore 解密的轻量摘要标签，用于设置首页副标题展示。 */
    fun aiSummaryLabel(): String {
        val mode = AiAuthMode.fromId(prefs.getString("auth_mode", null))
        val model = prefs.getString("model", "").orEmpty().trim()
        val endpoint = prefs.getString("endpoint", "").orEmpty().trim()
        if (mode == AiAuthMode.CHATGPT_OAUTH) {
            val hasToken = !prefs.getString("chatgpt_oauth_access", null).isNullOrBlank()
            if (!hasToken) return "未连接"
            return "ChatGPT · ${model.ifBlank { AiConfig.OPENAI_RESPONSES_MODEL }}"
        }
        val parsed = aiEndpoint(endpoint)
        if (model.isBlank() || parsed == null) return "未连接"
        val host = parsed.host.orEmpty().lowercase()
        val path = parsed.path.orEmpty().lowercase()
        val provider = when {
            host.contains("deepseek.com") -> "DeepSeek"
            host.contains("openai.com") -> "OpenAI"
            host.contains("generativelanguage.googleapis.com") -> "Gemini"
            host.contains("dashscope.aliyuncs.com") -> "通义千问"
            host.contains("opencode.ai") -> if (path.contains("/go")) "OpenCode Go" else "OpenCode"
            else -> null
        }
        return listOfNotNull(provider, model).joinToString(" · ")
    }
    fun stableOpenCodeSessionId(): String {
        val existing = prefs.getString("opencode_session_id", "").orEmpty()
        if (existing.isNotBlank()) return existing
        val created = java.util.UUID.randomUUID().toString()
        prefs.edit().putString("opencode_session_id", created).apply()
        return created
    }
    fun stableOAuthHostId(): String {
        val existing = prefs.getString("chatgpt_oauth_host_id", "").orEmpty()
        if (existing.isNotBlank()) return existing
        val created = "urn:uuid:${java.util.UUID.randomUUID()}"
        prefs.edit().putString("chatgpt_oauth_host_id", created).apply()
        return created
    }
    fun chatGptOAuth(): ChatGptOAuthSession? {
        val access = getSecret("chatgpt_oauth_access")
        if (access.isBlank()) return null
        return ChatGptOAuthSession(
            accessToken = access,
            refreshToken = getSecret("chatgpt_oauth_refresh"),
            clientId = prefs.getString("chatgpt_oauth_client_id", "").orEmpty(),
            expiresAtMs = prefs.getLong("chatgpt_oauth_expires_at", 0L),
            accountLabel = prefs.getString("chatgpt_oauth_account", "").orEmpty()
        )
    }
    fun saveChatGptOAuth(session: ChatGptOAuthSession, activateProvider: Boolean = true) {
        val encAccess = encrypt(session.accessToken)
        val encRefresh = session.refreshToken.takeIf(String::isNotBlank)?.let(::encrypt)
        val currentModel = prefs.getString("model", "").orEmpty().trim()
        val keepModel = currentModel.isNotBlank() &&
            !currentModel.contains("deepseek", ignoreCase = true) &&
            !currentModel.contains("gemini", ignoreCase = true) &&
            !currentModel.contains("qwen", ignoreCase = true)
        prefs.edit().apply {
            putString("chatgpt_oauth_access", encAccess)
            if (encRefresh != null) putString("chatgpt_oauth_refresh", encRefresh) else remove("chatgpt_oauth_refresh")
            if (session.clientId.isNotBlank()) putString("chatgpt_oauth_client_id", session.clientId)
            putLong("chatgpt_oauth_expires_at", session.expiresAtMs)
            putString("chatgpt_oauth_account", session.accountLabel)
            if (activateProvider) {
                putString("auth_mode", AiAuthMode.CHATGPT_OAUTH.id)
                putString("endpoint", AiConfig.OPENAI_RESPONSES_ENDPOINT)
                if (!keepModel) putString("model", AiConfig.OPENAI_RESPONSES_MODEL)
            }
        }.apply()
    }
    fun clearChatGptOAuth() {
        prefs.edit()
            .remove("chatgpt_oauth_access")
            .remove("chatgpt_oauth_refresh")
            .remove("chatgpt_oauth_expires_at")
            .remove("chatgpt_oauth_account")
            .putString("auth_mode", AiAuthMode.API_KEY.id)
            .apply()
    }
    fun keepEventMediaLocal(): Boolean = prefs.getBoolean("keep_event_media_local", true)
    fun setKeepEventMediaLocal(enabled: Boolean) {
        prefs.edit().putBoolean("keep_event_media_local", enabled).apply()
    }

    fun saveAi(
        endpoint: String,
        model: String,
        key: String,
        thinkingLevel: ThinkingLevel = ThinkingLevel.DEFAULT,
        authMode: AiAuthMode = AiAuthMode.API_KEY,
        customHeadersText: String = ""
    ) {
        val address = aiEndpoint(endpoint) ?: error("请填写可用的 HTTPS API 地址")
        require(model.isNotBlank()) { "请填写模型名称" }
        if (authMode == AiAuthMode.API_KEY) {
            require(!address.host.equals("api.deepseek.com", ignoreCase = true) || key.isNotBlank()) {
                "请填写 DeepSeek API 密钥"
            }
        }
        val storedKey = if (authMode == AiAuthMode.API_KEY) key.trim().takeIf(String::isNotBlank)?.let(::encrypt) else null
        val normalizedHeaders = formatCustomHeadersText(parseCustomHeadersText(customHeadersText))
        val storedHeaders = normalizedHeaders.takeIf(String::isNotBlank)?.let(::encrypt)
        prefs.edit()
            .putString("endpoint", address.toASCIIString())
            .putString("model", model.trim())
            .putString("thinking_level", thinkingLevel.id)
            .putString("auth_mode", authMode.id)
            .apply {
                if (authMode == AiAuthMode.API_KEY) {
                    if (storedKey == null) remove("api_key") else putString("api_key", storedKey)
                }
                if (storedHeaders == null) remove("custom_headers") else putString("custom_headers", storedHeaders)
            }.apply()
    }
}

internal fun aiEndpoint(raw: String): URI? = runCatching { URI(raw.trim()) }.getOrNull()?.takeIf {
    it.scheme.equals("https", ignoreCase = true) && !it.host.isNullOrBlank() && it.userInfo == null && it.fragment == null
}

internal fun normalizedChatEndpoint(raw: String): String {
    val address = aiEndpoint(raw) ?: return raw.trim()
    val path = address.path.trimEnd('/')
    val normalized = when {
        path.endsWith("/chat/completions") || path.endsWith("/responses") -> path
        path.isBlank() && address.host.equals("api.deepseek.com", ignoreCase = true) -> "/chat/completions"
        path.isBlank() -> "/v1/chat/completions"
        path.endsWith("/v1") || path.endsWith("/beta") -> "$path/chat/completions"
        (address.host.equals("opencode.ai", ignoreCase = true) || address.host.orEmpty().lowercase().endsWith(".opencode.ai")) &&
            (path == "/zen/go" || path == "/inference/go") -> "$path/v1/chat/completions"
        else -> return address.toASCIIString()
    }
    return URI(address.scheme, null, address.host, address.port, normalized, address.query, null).toASCIIString()
}
