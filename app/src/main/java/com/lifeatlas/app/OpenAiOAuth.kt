package com.lifeatlas.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

data class ChatGptOAuthSession(
    val accessToken: String,
    val refreshToken: String,
    val clientId: String,
    val expiresAtMs: Long,
    val accountLabel: String = ""
) {
    val isValid: Boolean get() = accessToken.isNotBlank()
}

internal object OpenAiOAuth {
    const val AUTHORIZE_ENDPOINT = "https://auth.openai.com/oauth/authorize"
    const val TOKEN_ENDPOINT = "https://auth.openai.com/oauth/token"
    const val TOKEN_ENDPOINT_ALT = "https://auth.openai.com/api/accounts/oauth/token"
    const val DYNAMIC_CLIENT_ID = "dynamic_agent_client"
    const val RESOURCE = "https://api.openai.com/v1"
    const val SCOPE = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
    const val AGENT_NAME_HINT = "LifeAtlas"
    private const val PREFERRED_PORT = 1455
    private const val CALLBACK_PATH = "/auth/callback"

    private val random = SecureRandom()

    internal fun generatePkcePair(): Pair<String, String> {
        val raw = ByteArray(32)
        random.nextBytes(raw)
        val verifier = base64UrlNoPad(raw)
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val challenge = base64UrlNoPad(digest)
        return verifier to challenge
    }

    internal fun generateRandomToken(byteCount: Int = 24): String {
        val raw = ByteArray(byteCount)
        random.nextBytes(raw)
        return base64UrlNoPad(raw)
    }

    internal fun buildAuthorizeUrl(
        clientId: String,
        redirectUri: String,
        codeChallenge: String,
        state: String,
        nonce: String,
        extAgentHostId: String,
        agentNameHint: String = AGENT_NAME_HINT
    ): String {
        val isDynamic = clientId == DYNAMIC_CLIENT_ID
        val params = linkedMapOf(
            "response_type" to "code",
            "client_id" to clientId,
            "redirect_uri" to redirectUri,
            "scope" to SCOPE,
            "resource" to RESOURCE,
            "code_challenge" to codeChallenge,
            "code_challenge_method" to "S256",
            "state" to state,
            "nonce" to nonce
        )
        if (isDynamic) {
            params["agent_name_hint"] = agentNameHint
            params["ext_agent_host_id"] = extAgentHostId
        }
        val query = params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        return "$AUTHORIZE_ENDPOINT?$query"
    }

    internal fun parseQueryParams(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        rawQuery.split('&').forEach { pair ->
            if (pair.isBlank()) return@forEach
            val idx = pair.indexOf('=')
            val key = if (idx >= 0) pair.substring(0, idx) else pair
            val value = if (idx >= 0) pair.substring(idx + 1) else ""
            val decodedKey = runCatching { URLDecoder.decode(key, "UTF-8") }.getOrDefault(key)
            val decodedVal = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
            if (decodedKey.isNotBlank()) result[decodedKey] = decodedVal
        }
        return result
    }

    internal fun extractAccountLabel(idToken: String): String {
        val parts = idToken.split('.')
        if (parts.size < 2) return ""
        return runCatching {
            val payloadBytes = java.util.Base64.getUrlDecoder().decode(parts[1])
            val json = JSONObject(String(payloadBytes, Charsets.UTF_8))
            json.s("email").ifBlank { json.s("name") }.ifBlank { json.s("preferred_username") }
        }.getOrDefault("")
    }

    private fun base64UrlNoPad(bytes: ByteArray): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /**
     * 并发接收本地回环 OAuth 回调：
     * - 每条连接在独立协程中读取，彻底免疫 Chromium/vivo 浏览器的 0 字节预热空连接（preconnect）；
     * - 完整读完 HTTP 请求头至空行再写出响应并优雅半关闭（shutdownOutput），避免触发 TCP RST；
     * - 收到有效 /auth/callback 回调后立即关闭监听端口并返回参数。
     */
    internal suspend fun awaitLoopbackCallback(
        server: ServerSocket,
        timeoutMs: Long = 180_000L
    ): Map<String, String> = coroutineScope {
        val result = CompletableDeferred<Map<String, String>>()
        val acceptJob = launch(Dispatchers.IO) {
            while (!server.isClosed && !result.isCompleted) {
                val conn: Socket = try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    break
                }
                launch(Dispatchers.IO) {
                    handleLoopbackConnection(conn, result)
                }
            }
        }
        try {
            withTimeoutOrNull(timeoutMs) { result.await() }
                ?: throw IllegalStateException("等待浏览器授权回调超时，请重新点击登录")
        } finally {
            runCatching { server.close() }
            acceptJob.cancel()
        }
    }

    private fun handleLoopbackConnection(conn: Socket, result: CompletableDeferred<Map<String, String>>) {
        runCatching {
            conn.use { socket ->
                socket.soTimeout = 4_000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine()?.trim().orEmpty()
                if (requestLine.isEmpty()) return@use
                // 完整读完 HTTP 请求头，避免未读缓冲触发内核 TCP RST 让浏览器报连接异常
                var headerCount = 0
                while (headerCount < 64) {
                    val headerLine = reader.readLine() ?: break
                    if (headerLine.isEmpty()) break
                    headerCount++
                }
                val pathWithQuery = requestLine.split(' ').getOrNull(1).orEmpty()
                val path = pathWithQuery.substringBefore('?')
                val rawQuery = pathWithQuery.substringAfter('?', "")
                if (path == CALLBACK_PATH || path == "/callback") {
                    val params = parseQueryParams(rawQuery)
                    val err = params["error"]
                    val html = if (!err.isNullOrBlank()) {
                        callbackResultHtml("授权未完成", "OpenAI 返回：$err，请切回 Life Atlas 重试。")
                    } else {
                        callbackResultHtml("ChatGPT 授权成功", "已收到授权回调，正在返回 Life Atlas 换取令牌…")
                    }
                    writeHttpHtml(socket.getOutputStream(), html)
                    runCatching { socket.shutdownOutput() }
                    result.complete(params)
                } else {
                    writeHttpHtml(socket.getOutputStream(), "<html><body>OK</body></html>", status = "404 Not Found")
                    runCatching { socket.shutdownOutput() }
                }
            }
        }
    }

    /**
     * 启动一次完整的本地回环 PKCE 授权流程：
     * 1. 在 127.0.0.1 开启临时回环监听（优先 1455，被占自动换随机端口）；
     * 2. 通过 onOpenBrowser 拉起系统浏览器进入 OpenAI 官方授权页；
     * 3. 并发捕获回调中的 code / state / 可选下发的 oaiapp_... client_id；
     * 4. 用 PKCE code_verifier 换取 access_token 与 refresh_token 并加密落盘。
     */
    suspend fun signInInteractive(
        settings: Settings,
        onOpenBrowser: (String) -> Unit,
        onStage: (String) -> Unit = {},
        onRegisterCancel: ((() -> Unit)?) -> Unit = {}
    ): ChatGptOAuthSession = withContext(Dispatchers.IO) {
        val loopback = InetAddress.getByName("127.0.0.1")
        val server = runCatching { ServerSocket(PREFERRED_PORT, 16, loopback) }
            .getOrElse { ServerSocket(0, 16, loopback) }
        onRegisterCancel { runCatching { server.close() } }
        try {
            server.soTimeout = 5_000
            val port = server.localPort
            val redirectUri = "http://127.0.0.1:$port$CALLBACK_PATH"
            val (verifier, challenge) = generatePkcePair()
            val state = generateRandomToken(20)
            val nonce = generateRandomToken(20)
            val hostId = settings.stableOAuthHostId()
            val existingClientId = settings.chatGptOAuth()?.clientId
                ?.takeIf { it.isNotBlank() && it != DYNAMIC_CLIENT_ID }
                ?: settings.prefs.getString("chatgpt_oauth_client_id", "").orEmpty()
                    .takeIf { it.isNotBlank() && it != DYNAMIC_CLIENT_ID }
            val initialClientId = existingClientId ?: DYNAMIC_CLIENT_ID
            val authorizeUrl = buildAuthorizeUrl(
                clientId = initialClientId,
                redirectUri = redirectUri,
                codeChallenge = challenge,
                state = state,
                nonce = nonce,
                extAgentHostId = hostId
            )
            withContext(Dispatchers.Main) {
                onStage("请在浏览器中完成登录与授权，完成后将自动返回…")
                onOpenBrowser(authorizeUrl)
            }

            val params = awaitLoopbackCallback(server, timeoutMs = 180_000L)
            params["error"]?.takeIf(String::isNotBlank)?.let { err ->
                val desc = params["error_description"].orEmpty()
                throw IllegalStateException(if (desc.isNotBlank()) "授权取消或失败：$desc" else "授权取消或失败：$err")
            }
            val returnedState = params["state"].orEmpty()
            require(returnedState == state) { "授权状态校验失败，请重试" }
            val code = params["code"].orEmpty()
            require(code.isNotBlank()) { "未获取到授权码，请重试" }

            withContext(Dispatchers.Main) {
                onStage("已收到授权回调，正在向 OpenAI 换取访问令牌…")
            }

            val issuedClientId = params["client_id"]?.trim()?.takeIf(String::isNotBlank)
                ?: initialClientId
            val tokenJson = exchangeAuthorizationCode(
                code = code,
                codeVerifier = verifier,
                redirectUri = redirectUri,
                clientId = issuedClientId
            )
            val finalClientId = tokenJson.s("client_id").ifBlank { issuedClientId }
            val accessToken = tokenJson.s("access_token")
            require(accessToken.isNotBlank()) { "未返回访问令牌，请确认账号已具备可用权限" }
            val refreshToken = tokenJson.s("refresh_token")
            val expiresInSec = tokenJson.optLong("expires_in", 3600L).coerceAtLeast(60L)
            val idToken = tokenJson.s("id_token")
            val label = extractAccountLabel(idToken).ifBlank {
                extractAccountLabel(accessToken)
            }
            val session = ChatGptOAuthSession(
                accessToken = accessToken,
                refreshToken = refreshToken,
                clientId = finalClientId,
                expiresAtMs = System.currentTimeMillis() + expiresInSec * 1000L,
                accountLabel = label
            )
            settings.saveChatGptOAuth(session)
            session
        } catch (e: CancellationException) {
            throw e
        } finally {
            onRegisterCancel(null)
            runCatching { server.close() }
        }
    }

    private fun exchangeAuthorizationCode(
        code: String,
        codeVerifier: String,
        redirectUri: String,
        clientId: String
    ): JSONObject {
        val form = linkedMapOf(
            "grant_type" to "authorization_code",
            "client_id" to clientId,
            "code" to code,
            "redirect_uri" to redirectUri,
            "code_verifier" to codeVerifier,
            "resource" to RESOURCE
        )
        return postTokenFormWithFallback(form)
    }

    /**
     * 同步刷新即将过期（或强制刷新）的 ChatGPT OAuth 令牌。
     */
    fun refreshIfNeeded(settings: Settings, force: Boolean = false): ChatGptOAuthSession? {
        val current = settings.chatGptOAuth() ?: return null
        val now = System.currentTimeMillis()
        if (!force && current.accessToken.isNotBlank() && current.expiresAtMs - now > 180_000L) {
            return current
        }
        if (current.refreshToken.isBlank()) return current
        val form = linkedMapOf(
            "grant_type" to "refresh_token",
            "client_id" to current.clientId.ifBlank { DYNAMIC_CLIENT_ID },
            "refresh_token" to current.refreshToken,
            "resource" to RESOURCE
        )
        return runCatching {
            val json = postTokenFormWithFallback(form)
            val nextAccess = json.s("access_token")
            if (nextAccess.isBlank()) return@runCatching current
            val nextRefresh = json.s("refresh_token").ifBlank { current.refreshToken }
            val nextClient = json.s("client_id").ifBlank { current.clientId }
            val expiresInSec = json.optLong("expires_in", 3600L).coerceAtLeast(60L)
            val nextLabel = extractAccountLabel(json.s("id_token")).ifBlank { current.accountLabel }
            val refreshed = ChatGptOAuthSession(
                accessToken = nextAccess,
                refreshToken = nextRefresh,
                clientId = nextClient,
                expiresAtMs = System.currentTimeMillis() + expiresInSec * 1000L,
                accountLabel = nextLabel
            )
            settings.saveChatGptOAuth(refreshed)
            refreshed
        }.getOrNull() ?: current
    }

    private fun postTokenFormWithFallback(params: Map<String, String>): JSONObject {
        val primary = postForm(TOKEN_ENDPOINT, params)
        if (primary.first in 200..299) return JSONObject(primary.second)
        if (primary.first in setOf(404, 405)) {
            val alt = postForm(TOKEN_ENDPOINT_ALT, params)
            if (alt.first in 200..299) return JSONObject(alt.second)
            throw IllegalStateException(parseOAuthError(alt.first, alt.second))
        }
        throw IllegalStateException(parseOAuthError(primary.first, primary.second))
    }

    private fun postForm(endpoint: String, params: Map<String, String>): Pair<Int, String> {
        val body = params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val conn = (URL(endpoint).openConnection() as HttpURLConnection)
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 20_000
            conn.readTimeout = 25_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.setRequestProperty("Accept", "application/json")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText().take(4000) }.orEmpty()
            return code to text
        } catch (e: SocketTimeoutException) {
            throw IllegalStateException("已收到授权回调，但向 OpenAI 换取令牌超时，请确认代理节点稳定后重试")
        } catch (e: java.io.IOException) {
            throw IllegalStateException("已收到授权回调，但连接 OpenAI 令牌服务失败：${e.message ?: "网络不可达"}")
        } finally {
            conn.disconnect()
        }
    }

    private fun parseOAuthError(code: Int, raw: String): String {
        val parsed = runCatching {
            val j = JSONObject(raw)
            j.s("error_description").ifBlank {
                j.optJSONObject("error")?.s("message").orEmpty()
            }.ifBlank { j.s("error") }
        }.getOrDefault("")
        return if (parsed.isNotBlank()) "ChatGPT 登录令牌交换失败（$code）：$parsed"
        else "ChatGPT 登录令牌交换失败（HTTP $code），请重试"
    }

    private fun writeHttpHtml(out: java.io.OutputStream, html: String, status: String = "200 OK") {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun callbackResultHtml(title: String, detail: String): String = """
        <!doctype html>
        <html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>$title</title>
        <style>body{font-family:system-ui,-apple-system,sans-serif;background:#f7f5fc;color:#1b1830;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:24px;text-align:center}
        .card{background:#fff;border-radius:20px;padding:28px 24px;max-width:360px;box-shadow:0 8px 28px rgba(80,60,150,.12)}
        h2{margin:0 0 10px;font-size:20px;color:#4f46e5}p{margin:0 0 18px;font-size:14px;color:#555;line-height:1.6}
        a{display:inline-block;background:#4f46e5;color:#fff;text-decoration:none;padding:10px 22px;border-radius:12px;font-size:14px}</style>
        </head><body><div class="card"><h2>$title</h2><p>$detail</p><a href="lifeatlas://oauth/done">返回 Life Atlas</a></div>
        <script>setTimeout(function(){window.location.href='lifeatlas://oauth/done';},350);</script>
        </body></html>
    """.trimIndent()
}
