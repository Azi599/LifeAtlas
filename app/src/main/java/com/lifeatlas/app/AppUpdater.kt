package com.lifeatlas.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class AppReleaseInfo(
    val versionCode: Long,
    val versionName: String,
    val tagName: String,
    val title: String,
    val notes: String,
    val apkUrl: String,
    val apkName: String,
    val sizeBytes: Long,
    val sha256: String,
    val htmlUrl: String = "",
    val publishedAt: String = ""
)

sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data class UpToDate(val checkedVersionName: String, val checkedVersionCode: Long) : AppUpdateState
    data class Available(val release: AppReleaseInfo) : AppUpdateState
    data class Downloading(
        val release: AppReleaseInfo,
        val downloadedBytes: Long,
        val totalBytes: Long
    ) : AppUpdateState {
        val progress: Float?
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null
    }
    data class ReadyToInstall(val release: AppReleaseInfo, val apkFile: File) : AppUpdateState
    data class NeedsInstallPermission(val release: AppReleaseInfo, val apkFile: File) : AppUpdateState
    data class Failed(val message: String, val release: AppReleaseInfo? = null) : AppUpdateState
}

internal object AppUpdateParser {
    private val META_COMMENT_REGEX = Regex("<!--\\s*lifeatlas-ota:\\s*(\\{.*?\\})\\s*-->", RegexOption.DOT_MATCHES_ALL)
    private val CODE_IN_NAME_REGEX = Regex("(?:[+_-]c|[+_-]vc|[+])(\\d{1,9})(?:\\b|\\.apk)", RegexOption.IGNORE_CASE)
    private val PURE_VC_TAG_REGEX = Regex("^v(\\d{2,9})$", RegexOption.IGNORE_CASE)

    internal fun isAllowedUpdateUrl(rawUrl: String): Boolean {
        val parsed = runCatching { URL(rawUrl.trim()) }.getOrNull() ?: return false
        if (!parsed.protocol.equals("https", ignoreCase = true)) return false
        val host = parsed.host.orEmpty().lowercase()
        return host.isNotBlank() && !host.contains(' ')
    }

    internal fun cleanReleaseNotes(rawBody: String): String =
        rawBody.replace(META_COMMENT_REGEX, "").trim()

    internal fun extractVersionCode(tagName: String, assetName: String, body: String): Long? {
        META_COMMENT_REGEX.find(body)?.groupValues?.getOrNull(1)?.let { jsonStr ->
            runCatching { JSONObject(jsonStr).optLong("versionCode", 0L) }.getOrNull()
                ?.takeIf { it > 0L }?.let { return it }
        }
        CODE_IN_NAME_REGEX.find(assetName)?.groupValues?.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        CODE_IN_NAME_REGEX.find(tagName)?.groupValues?.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        PURE_VC_TAG_REGEX.matchEntire(tagName.trim())?.groupValues?.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        return null
    }

    internal fun extractVersionName(tagName: String, body: String): String {
        META_COMMENT_REGEX.find(body)?.groupValues?.getOrNull(1)?.let { jsonStr ->
            runCatching { JSONObject(jsonStr).s("versionName") }.getOrNull()
                ?.takeIf(String::isNotBlank)?.let { return it }
        }
        val stripped = tagName.trim().removePrefix("v").removePrefix("V")
            .replace(Regex("(?:[+_-]c|[+_-]vc|\\+)\\d+$", RegexOption.IGNORE_CASE), "")
            .trim()
        return stripped.ifBlank { tagName.trim() }
    }

    internal fun isNewerSemanticVersion(remote: String, current: String): Boolean {
        val rParts = remote.trim().removePrefix("v").split('.', '-', '+').mapNotNull { it.toIntOrNull() }
        val cParts = current.trim().removePrefix("v").split('.', '-', '+').mapNotNull { it.toIntOrNull() }
        if (rParts.isEmpty() || cParts.isEmpty()) return false
        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val rv = rParts.getOrElse(i) { 0 }
            val cv = cParts.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    /**
     * 解析 GitHub Releases `/releases/latest` 响应与可选的 `latest.json` 清单：
     * 仅当远端版本确实高于当前版本且提供合法 HTTPS APK 下载地址时返回 [AppReleaseInfo]，否则返回 null。
     */
    internal fun parseLatestRelease(
        releaseRaw: String,
        manifestRaw: String?,
        currentVersionCode: Long,
        currentVersionName: String
    ): AppReleaseInfo? {
        val root = runCatching { JSONObject(releaseRaw) }.getOrNull() ?: return null
        if (root.optBoolean("draft") || root.optBoolean("prerelease")) return null
        val manifest = manifestRaw?.takeIf(String::isNotBlank)?.let {
            runCatching { JSONObject(it) }.getOrNull()
        }
        val body = root.s("body")
        val embeddedMeta = META_COMMENT_REGEX.find(body)?.groupValues?.getOrNull(1)?.let {
            runCatching { JSONObject(it) }.getOrNull()
        }

        val assets = root.optJSONArray("assets")?.objects().orEmpty()
        val apkAsset = assets.firstOrNull { a ->
            val name = a.s("name").lowercase()
            name.endsWith(".apk") && !name.endsWith("-androidtest.apk")
        }

        val apkUrl = listOf(
            manifest?.s("apkUrl").orEmpty(),
            apkAsset?.s("browser_download_url").orEmpty()
        ).firstOrNull { it.isNotBlank() && isAllowedUpdateUrl(it) } ?: return null

        val apkName = manifest?.s("apkName")?.takeIf(String::isNotBlank)
            ?: apkAsset?.s("name")?.takeIf(String::isNotBlank)
            ?: "LifeAtlas-update.apk"

        val tagName = root.s("tag_name")
        val remoteVersionCode = manifest?.optLong("versionCode", 0L)?.takeIf { it > 0L }
            ?: extractVersionCode(tagName, apkName, body)
            ?: 0L
        val remoteVersionName = manifest?.s("versionName")?.takeIf(String::isNotBlank)
            ?: extractVersionName(tagName, body)

        val isNewer = when {
            remoteVersionCode > 0L -> remoteVersionCode > currentVersionCode
            else -> isNewerSemanticVersion(remoteVersionName, currentVersionName)
        }
        if (!isNewer) return null

        val rawDigest = apkAsset?.s("digest").orEmpty() // GitHub 原生格式 "sha256:abcdef..."
        val githubAssetSha = if (rawDigest.startsWith("sha256:", ignoreCase = true)) {
            rawDigest.substringAfter(':').trim()
        } else ""
        val sha256 = listOf(
            manifest?.s("sha256").orEmpty(),
            embeddedMeta?.s("sha256").orEmpty(),
            githubAssetSha
        ).firstOrNull { it.matches(Regex("^[0-9a-fA-F]{64}$")) }.orEmpty().lowercase()

        val sizeBytes = manifest?.optLong("sizeBytes", 0L)?.takeIf { it > 0L }
            ?: embeddedMeta?.optLong("sizeBytes", 0L)?.takeIf { it > 0L }
            ?: apkAsset?.optLong("size", 0L)
            ?: 0L

        val notes = manifest?.s("notes")?.takeIf(String::isNotBlank)
            ?: cleanReleaseNotes(body).ifBlank { "包含体验优化与问题修复。" }
        val title = root.s("name").ifBlank { "Life Atlas $remoteVersionName" }

        return AppReleaseInfo(
            versionCode = if (remoteVersionCode > 0L) remoteVersionCode else currentVersionCode + 1L,
            versionName = remoteVersionName.ifBlank { tagName },
            tagName = tagName,
            title = title,
            notes = notes,
            apkUrl = apkUrl,
            apkName = apkName,
            sizeBytes = sizeBytes,
            sha256 = sha256,
            htmlUrl = root.s("html_url"),
            publishedAt = root.s("published_at")
        )
    }

    internal fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

internal fun formatUpdateByteSize(bytes: Long): String {
    if (bytes <= 0L) return ""
    val mb = bytes.toDouble() / (1024.0 * 1024.0)
    return if (mb >= 1.0) "%.1f MB".format(mb) else "${(bytes / 1024L).coerceAtLeast(1L)} KB"
}

class AppUpdateManager(
    private val appContext: Context,
    private val scope: CoroutineScope
) {
    private val prefs = appContext.getSharedPreferences("atlas_app_updater", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow<AppUpdateState>(AppUpdateState.Idle)
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    private val _promptVisible = MutableStateFlow(false)
    val promptVisible: StateFlow<Boolean> = _promptVisible.asStateFlow()

    private var activeJob: Job? = null

    val isSupportedChannel: Boolean
        get() = BuildConfig.CHANNEL == "standalone"

    val currentVersionCode: Long
        get() = BuildConfig.VERSION_CODE.toLong()

    val currentVersionName: String
        get() = BuildConfig.VERSION_NAME

    fun dismissPrompt(skipThisVersion: Boolean = false) {
        if (skipThisVersion) {
            val rel = when (val s = _state.value) {
                is AppUpdateState.Available -> s.release
                is AppUpdateState.ReadyToInstall -> s.release
                else -> null
            }
            if (rel != null) {
                prefs.edit().putLong("skipped_version_code", rel.versionCode).apply()
            }
        }
        _promptVisible.value = false
    }

    /**
     * 启动时静默检查（限流每 4 小时最多自动查一次；无网络或已是最新时静默不打扰）。
     */
    fun checkSilentlyIfDue() {
        if (!isSupportedChannel) return
        val lastCheck = prefs.getLong("last_auto_check_ms", 0L)
        val now = System.currentTimeMillis()
        if (now - lastCheck < 4L * 3600_000L) return
        checkForUpdates(manual = false)
    }

    fun checkForUpdates(manual: Boolean = true) {
        if (!isSupportedChannel) return
        if (_state.value is AppUpdateState.Downloading || _state.value is AppUpdateState.Checking) return
        activeJob?.cancel()
        activeJob = scope.launch(Dispatchers.IO) {
            if (manual) _state.value = AppUpdateState.Checking
            try {
                val repo = BuildConfig.UPDATE_REPO.trim()
                val apiUrl = "https://api.github.com/repos/$repo/releases/latest"
                val releaseJson = httpGetText(apiUrl, accept = "application/vnd.github+json", timeoutMs = 15_000)
                if (!manual) {
                    prefs.edit().putLong("last_auto_check_ms", System.currentTimeMillis()).apply()
                }
                if (releaseJson == null) {
                    // 仓库尚未发布首个 Release 时视作当前已是最新
                    if (manual) {
                        _state.value = AppUpdateState.UpToDate(currentVersionName, currentVersionCode)
                    }
                    return@launch
                }
                val root = JSONObject(releaseJson)
                val manifestUrl = root.optJSONArray("assets")?.objects().orEmpty()
                    .firstOrNull { it.s("name").equals("latest.json", ignoreCase = true) }
                    ?.s("browser_download_url")
                    ?.takeIf(AppUpdateParser::isAllowedUpdateUrl)
                val manifestJson = manifestUrl?.let { runCatching { httpGetText(it, timeoutMs = 12_000) }.getOrNull() }

                val parsed = AppUpdateParser.parseLatestRelease(
                    releaseRaw = releaseJson,
                    manifestRaw = manifestJson,
                    currentVersionCode = currentVersionCode,
                    currentVersionName = currentVersionName
                )
                if (parsed == null) {
                    _state.value = AppUpdateState.UpToDate(currentVersionName, currentVersionCode)
                    return@launch
                }

                // 若本地缓存已有同版本校验通过的 APK，直接进入就绪安装态
                val cachedApk = File(File(appContext.cacheDir, "updates"), "LifeAtlas-${parsed.versionCode}.apk")
                val cachedReady = cachedApk.exists() && cachedApk.length() > 0L &&
                    (parsed.sha256.isBlank() || AppUpdateParser.computeFileSha256(cachedApk) == parsed.sha256) &&
                    verifyApkArchive(cachedApk, parsed.versionCode) == null

                if (cachedReady) {
                    _state.value = AppUpdateState.ReadyToInstall(parsed, cachedApk)
                } else {
                    _state.value = AppUpdateState.Available(parsed)
                }

                val skipped = prefs.getLong("skipped_version_code", 0L)
                if (manual || parsed.versionCode != skipped) {
                    if (!manual) _promptVisible.value = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (manual) {
                    _state.value = AppUpdateState.Failed(
                        e.message?.takeIf(String::isNotBlank) ?: "检查更新失败，请确认网络可访问 GitHub 后重试"
                    )
                }
            }
        }
    }

    fun startDownload(release: AppReleaseInfo) {
        if (_state.value is AppUpdateState.Downloading) return
        _promptVisible.value = false
        activeJob?.cancel()
        activeJob = scope.launch(Dispatchers.IO) {
            val updatesDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
            // 清理旧版本临时包，节省缓存空间
            updatesDir.listFiles()?.forEach { f ->
                if (f.name != "LifeAtlas-${release.versionCode}.apk") runCatching { f.delete() }
            }
            val partFile = File(updatesDir, "LifeAtlas-${release.versionCode}.apk.part")
            val targetFile = File(updatesDir, "LifeAtlas-${release.versionCode}.apk")
            var activeConn: HttpURLConnection? = null
            try {
                _state.value = AppUpdateState.Downloading(release, 0L, release.sizeBytes)
                val conn = openHttpsWithRedirects(release.apkUrl, accept = "application/octet-stream", timeoutMs = 30_000)
                activeConn = conn
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("下载安装包失败（HTTP $code）")
                }
                val total = conn.contentLengthLong.takeIf { it > 0L } ?: release.sizeBytes
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastEmitMs = 0L

                conn.inputStream.buffered(65536).use { input ->
                    FileOutputStream(partFile).use { out ->
                        val buffer = ByteArray(32768)
                        while (true) {
                            ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= 120L) {
                                lastEmitMs = now
                                _state.value = AppUpdateState.Downloading(release, downloaded, total)
                            }
                        }
                        out.flush()
                        runCatching { out.fd.sync() }
                    }
                }
                _state.value = AppUpdateState.Downloading(release, downloaded, total)

                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (release.sha256.isNotBlank() && !actualSha.equals(release.sha256, ignoreCase = true)) {
                    partFile.delete()
                    throw IllegalStateException("安装包 SHA-256 校验不一致，已拦截安装，请重试")
                }

                val archiveError = verifyApkArchive(partFile, release.versionCode)
                if (archiveError != null) {
                    partFile.delete()
                    throw IllegalStateException(archiveError)
                }

                if (targetFile.exists()) targetFile.delete()
                check(partFile.renameTo(targetFile)) { "保存更新包失败" }

                withContext(Dispatchers.Main) {
                    requestInstallOrPermission(release, targetFile)
                }
            } catch (e: CancellationException) {
                partFile.delete()
                _state.value = AppUpdateState.Available(release)
                throw e
            } catch (e: Exception) {
                partFile.delete()
                _state.value = AppUpdateState.Failed(
                    e.message?.takeIf(String::isNotBlank) ?: "下载失败，请检查网络连接后重试",
                    release = release
                )
            } finally {
                activeConn?.disconnect()
            }
        }
    }

    fun cancelDownload() {
        val current = _state.value
        if (current is AppUpdateState.Downloading) {
            activeJob?.cancel()
            _state.value = AppUpdateState.Available(current.release)
        }
    }

    fun requestInstallOrPermission(release: AppReleaseInfo, apkFile: File) {
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            _state.value = AppUpdateState.Available(release)
            return
        }
        val pm = appContext.packageManager
        if (!pm.canRequestPackageInstalls()) {
            _state.value = AppUpdateState.NeedsInstallPermission(release, apkFile)
            openUnknownSourcesSettings()
            return
        }
        _state.value = AppUpdateState.ReadyToInstall(release, apkFile)
        launchSystemInstaller(apkFile)
    }

    fun openUnknownSourcesSettings() {
        runCatching {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${appContext.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
        }
    }

    /**
     * 用户从系统设置开启「允许安装未知应用」返回 App 时，自动无缝调起系统安装器。
     */
    fun onHostResume() {
        val current = _state.value
        if (current is AppUpdateState.NeedsInstallPermission && appContext.packageManager.canRequestPackageInstalls()) {
            requestInstallOrPermission(current.release, current.apkFile)
        }
    }

    private fun launchSystemInstaller(apkFile: File) {
        val contentUri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.updates",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        appContext.startActivity(installIntent)
    }

    private fun verifyApkArchive(apkFile: File, expectedMinVersionCode: Long): String? {
        val pm = appContext.packageManager
        val info: PackageInfo = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
        } ?: return "下载的文件不是有效的 Android 安装包"

        if (info.packageName != appContext.packageName) {
            return "安装包应用标识（${info.packageName}）与当前应用不匹配"
        }
        val archiveCode = info.longVersionCode
        if (archiveCode <= currentVersionCode) {
            return "更新包版本号（$archiveCode）不高于当前已安装版本（$currentVersionCode）"
        }
        if (expectedMinVersionCode > 0L && archiveCode < expectedMinVersionCode) {
            return "更新包实际版本号（$archiveCode）低于声明版本"
        }
        return null
    }

    private fun httpGetText(url: String, accept: String = "application/json", timeoutMs: Int = 15_000): String? {
        val conn = openHttpsWithRedirects(url, accept = accept, timeoutMs = timeoutMs)
        return try {
            when (val code = conn.responseCode) {
                404 -> null
                in 200..299 -> conn.inputStream.bufferedReader().use { it.readText() }
                403 -> throw IllegalStateException("GitHub API 访问受限（HTTP 403），请稍后再试")
                else -> throw IllegalStateException("服务器返回 HTTP $code")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun openHttpsWithRedirects(
        initialUrl: String,
        accept: String,
        timeoutMs: Int
    ): HttpURLConnection {
        var currentUrl = initialUrl
        for (hop in 0..5) {
            require(AppUpdateParser.isAllowedUpdateUrl(currentUrl)) { "安全校验拦截：仅允许通过 HTTPS 下载更新" }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "LifeAtlas-Android/${BuildConfig.VERSION_NAME}")
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location").orEmpty().trim()
                val resolved = if (location.startsWith("http", ignoreCase = true)) {
                    location
                } else {
                    URL(URL(currentUrl), location).toString()
                }
                conn.disconnect()
                currentUrl = resolved
                continue
            }
            return conn
        }
        throw IllegalStateException("更新链接重定向次数过多")
    }
}

@Composable
internal fun AppUpdatePanel(updater: AppUpdateManager) {
    val updateState by updater.state.collectAsState()
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current

    LaunchedEffect(Unit) {
        if (updateState is AppUpdateState.Idle) {
            updater.checkForUpdates(manual = true)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        OutlinedCard(Modifier.fillMaxWidth().testTag("app-update-card")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    AtlasDawnEmblem(size = 48.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Life Atlas", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "当前版本 v${updater.currentVersionName} (${updater.currentVersionCode})",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                    if (updateState !is AppUpdateState.Downloading && updateState !is AppUpdateState.Checking) {
                        OutlinedButton(
                            onClick = { updater.checkForUpdates(manual = true) },
                            modifier = Modifier.testTag("app-update-check-btn")
                        ) {
                            Text("检查更新")
                        }
                    }
                }

                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.7f))

                when (val s = updateState) {
                    AppUpdateState.Idle, AppUpdateState.Checking -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            AtlasThinkingOrb(size = 20.dp)
                            Text("正在从 GitHub Releases 检查最新版本…", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        }
                    }
                    is AppUpdateState.UpToDate -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            AtlasGlyph(AtlasSymbol.Check, colors.primary, size = 18.dp)
                            Text(
                                "当前已是最新版本（v${s.checkedVersionName}）",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.primary
                            )
                        }
                    }
                    is AppUpdateState.Available -> {
                        ReleaseUpdateContent(
                            release = s.release,
                            primaryLabel = "立即下载并更新",
                            onPrimary = { updater.startDownload(s.release) }
                        )
                    }
                    is AppUpdateState.Downloading -> {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val pct = s.progress?.let { "${(it * 100).toInt()}%" } ?: ""
                            val progressDetail = listOfNotNull(
                                "正在下载 v${s.release.versionName}",
                                pct.takeIf(String::isNotBlank),
                                if (s.totalBytes > 0) "${formatUpdateByteSize(s.downloadedBytes)} / ${formatUpdateByteSize(s.totalBytes)}"
                                else formatUpdateByteSize(s.downloadedBytes).takeIf(String::isNotBlank)
                            ).joinToString(" · ")
                            Text(progressDetail, style = MaterialTheme.typography.labelLarge, color = colors.primary)
                            if (s.progress != null) {
                                LinearProgressIndicator(
                                    progress = { s.progress!! },
                                    modifier = Modifier.fillMaxWidth().height(6.dp),
                                    color = colors.primary,
                                    trackColor = colors.surfaceContainerHigh
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth().height(6.dp),
                                    color = colors.primary,
                                    trackColor = colors.surfaceContainerHigh
                                )
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = updater::cancelDownload) { Text("取消下载") }
                            }
                        }
                    }
                    is AppUpdateState.ReadyToInstall -> {
                        ReleaseUpdateContent(
                            release = s.release,
                            statusHint = "新版本安装包已下载并通过 SHA-256 完整性校验",
                            primaryLabel = "立即安装升级",
                            onPrimary = { updater.requestInstallOrPermission(s.release, s.apkFile) }
                        )
                    }
                    is AppUpdateState.NeedsInstallPermission -> {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                "安装包已准备就绪。首次应用内更新请开启「允许来自此来源的应用」，返回后会自动拉起安装。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurface
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = updater::openUnknownSourcesSettings) { Text("去开启安装权限") }
                                OutlinedButton(onClick = { updater.requestInstallOrPermission(s.release, s.apkFile) }) {
                                    Text("已开启，直接安装")
                                }
                            }
                        }
                    }
                    is AppUpdateState.Failed -> {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(s.message, style = MaterialTheme.typography.bodyMedium, color = colors.error)
                            if (s.release != null) {
                                Button(onClick = { updater.startDownload(s.release) }) { Text("重新下载") }
                            }
                        }
                    }
                }
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = colors.surfaceContainerLow.copy(alpha = 0.72f),
            border = BorderStroke(1.dp, tokens.controlBorder.copy(alpha = 0.7f))
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("安全覆盖升级说明", style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
                Text(
                    "更新包直接拉取自官方仓库（${BuildConfig.UPDATE_REPO}），下载后自动校验 SHA-256 与包签名版本号，覆盖升级完整保留本地全部账目、照片与 ChatGPT 登录状态。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ReleaseUpdateContent(
    release: AppReleaseInfo,
    statusHint: String = "",
    primaryLabel: String,
    onPrimary: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val sizeText = formatUpdateByteSize(release.sizeBytes)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                listOfNotNull("发现新版本 v${release.versionName}", sizeText.takeIf(String::isNotBlank)).joinToString(" · "),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = colors.primary
            )
        }
        if (statusHint.isNotBlank()) {
            Text(statusHint, style = MaterialTheme.typography.labelMedium, color = colors.primary)
        }
        if (release.notes.isNotBlank()) {
            Surface(
                modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp),
                shape = RoundedCornerShape(12.dp),
                color = colors.surfaceContainerLow.copy(alpha = 0.75f)
            ) {
                Column(Modifier.padding(12.dp).verticalScroll(rememberScrollState())) {
                    ChatMarkdownText(markdown = release.notes, selectable = true, compact = true, muted = false)
                }
            }
        }
        Button(
            onClick = onPrimary,
            modifier = Modifier.fillMaxWidth().testTag("app-update-install-btn")
        ) {
            Text(primaryLabel)
        }
    }
}

@Composable
internal fun AppUpdatePromptDialog(
    updater: AppUpdateManager,
    onOpenUpdatePanel: () -> Unit = {}
) {
    val visible by updater.promptVisible.collectAsState()
    val state by updater.state.collectAsState()
    if (!visible) return
    val release = when (val s = state) {
        is AppUpdateState.Available -> s.release
        is AppUpdateState.ReadyToInstall -> s.release
        else -> null
    } ?: return
    val sizeText = formatUpdateByteSize(release.sizeBytes)
    AlertDialog(
        onDismissRequest = { updater.dismissPrompt(skipThisVersion = false) },
        title = {
            Text(listOfNotNull("发现新版本 v${release.versionName}", sizeText.takeIf(String::isNotBlank)).joinToString(" · "))
        },
        text = {
            Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                ChatMarkdownText(markdown = release.notes, selectable = false, compact = true, muted = false)
            }
        },
        confirmButton = {
            Button(onClick = {
                if (state is AppUpdateState.ReadyToInstall) {
                    val ready = state as AppUpdateState.ReadyToInstall
                    updater.dismissPrompt(false)
                    updater.requestInstallOrPermission(ready.release, ready.apkFile)
                } else {
                    updater.startDownload(release)
                    onOpenUpdatePanel()
                }
            }) {
                Text(if (state is AppUpdateState.ReadyToInstall) "立即安装" else "立即更新")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { updater.dismissPrompt(skipThisVersion = true) }) { Text("跳过此版") }
                TextButton(onClick = { updater.dismissPrompt(skipThisVersion = false) }) { Text("稍后") }
            }
        }
    )
}
