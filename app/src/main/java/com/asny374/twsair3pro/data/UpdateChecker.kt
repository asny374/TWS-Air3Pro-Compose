package com.asny374.twsair3pro.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.regex.Pattern

/**
 * GitHub Releases 在线检查更新工具（支持纯函数版本比较与 JSON 解析，可单测）。
 */
object UpdateChecker {
    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/asny374/TWS-Air3Pro-Compose/releases/latest"
    const val RELEASES_PAGE_URL =
        "https://github.com/asny374/TWS-Air3Pro-Compose/releases"

    data class ReleaseInfo(
        val version: String,
        val htmlUrl: String,
        val apkUrl: String?,
        val notes: String
    )

    sealed class CheckResult {
        data class UpdateAvailable(val info: ReleaseInfo) : CheckResult()
        data class UpToDate(val currentVersion: String, val latestVersion: String) : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    private val TAG_PATTERN = Pattern.compile("\"tag_name\"\\s*:\\s*\"([^\"]+)\"")
    private val HTML_URL_PATTERN = Pattern.compile("\"html_url\"\\s*:\\s*\"(https://github\\.com/[^\"]+/releases/tag/[^\"]+)\"")
    private val APK_URL_PATTERN = Pattern.compile("\"browser_download_url\"\\s*:\\s*\"(https://[^\"]+\\.apk)\"")
    private val BODY_PATTERN = Pattern.compile("\"body\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")

    /** 比较语义化版本号（支持前缀 v，例如 v1.1.2 > 1.1.1）。返回值 >0 表示 latest 更新。 */
    internal fun compareVersions(current: String, latest: String): Int {
        val cParts = normalizeVersion(current)
        val lParts = normalizeVersion(latest)
        val maxLen = maxOf(cParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val c = cParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (l != c) return l.compareTo(c)
        }
        return 0
    }

    private fun normalizeVersion(v: String): List<Int> =
        v.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-')
            .split('.')
            .map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }

    internal fun parseReleaseJson(json: String): ReleaseInfo? {
        val tagMatcher = TAG_PATTERN.matcher(json)
        if (!tagMatcher.find()) return null
        val tag = tagMatcher.group(1).orEmpty().trim()
        if (tag.isEmpty()) return null
        val htmlUrl = HTML_URL_PATTERN.matcher(json).let {
            if (it.find()) it.group(1).orEmpty() else RELEASES_PAGE_URL
        }
        val apkUrl = APK_URL_PATTERN.matcher(json).let {
            if (it.find()) it.group(1) else null
        }
        val rawBody = BODY_PATTERN.matcher(json).let {
            if (it.find()) it.group(1).orEmpty() else ""
        }
        val notes = rawBody
            .replace("\\r\\n", "\n")
            .replace("\\n", "\n")
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .trim()
        return ReleaseInfo(
            version = tag.removePrefix("v").removePrefix("V"),
            htmlUrl = htmlUrl,
            apkUrl = apkUrl,
            notes = notes.take(800)
        )
    }

    suspend fun checkLatest(currentVersion: String): CheckResult = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "TWS-Air3Pro-Compose/$currentVersion")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return@withContext CheckResult.Error("检查更新失败（HTTP $code），可稍后重试")
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val info = parseReleaseJson(body)
                ?: return@withContext CheckResult.Error("解析更新信息失败，可前往 GitHub 查看")
            if (compareVersions(currentVersion, info.version) > 0) {
                CheckResult.UpdateAvailable(info)
            } else {
                CheckResult.UpToDate(currentVersion = currentVersion, latestVersion = info.version)
            }
        } catch (e: Exception) {
            CheckResult.Error("网络请求失败：${e.javaClass.simpleName}，请检查网络后重试")
        } finally {
            conn?.disconnect()
        }
    }
}
