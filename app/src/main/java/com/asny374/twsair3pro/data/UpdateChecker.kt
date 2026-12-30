package com.asny374.twsair3pro.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * GitHub Releases 在线检查更新工具（3.3：结构化 JSON 解析 + 严格仓库路径与正式签名包命名校验）。
 */
object UpdateChecker {
    private const val REPO_SLUG = "asny374/TWS-Air3Pro-Compose"
    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/$REPO_SLUG/releases/latest"
    const val RELEASES_PAGE_URL =
        "https://github.com/$REPO_SLUG/releases"
    private const val RELEASE_TAG_URL_PREFIX =
        "https://github.com/$REPO_SLUG/releases/tag/"
    private const val RELEASE_DOWNLOAD_URL_PREFIX =
        "https://github.com/$REPO_SLUG/releases/download/"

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

    /**
     * 严格校验单个 Release 资产是否为本仓库的正式签名发布包：
     * - URL 必须指向本仓库 releases/download/ 且末段文件名与 name 一致；
     * - 文件名必须为 .apk、包含 "TWS-Air3Pro" 与 "release"（不区分大小写），并排除 debug / unsigned。
     */
    internal fun isEligibleReleaseApk(name: String, downloadUrl: String): Boolean {
        val trimmedName = name.trim()
        val trimmedUrl = downloadUrl.trim()
        if (trimmedName.isEmpty() || trimmedUrl.isEmpty()) return false
        if (!trimmedUrl.startsWith(RELEASE_DOWNLOAD_URL_PREFIX)) return false
        val urlFileName = trimmedUrl.substringAfterLast('/').substringBefore('?')
        if (!urlFileName.equals(trimmedName, ignoreCase = false)) return false
        val lower = trimmedName.lowercase(Locale.US)
        if (!lower.endsWith(".apk")) return false
        if (lower.contains("debug") || lower.contains("unsigned")) return false
        if (!lower.contains("tws-air3pro") || !lower.contains("release")) return false
        return true
    }

    internal fun parseReleaseJson(json: String): ReleaseInfo? {
        val root = MiniJsonParser(json).parseValue() as? Map<*, *> ?: return null
        val tag = (root["tag_name"] as? String)?.trim().orEmpty()
        if (tag.isEmpty()) return null

        val rawHtmlUrl = (root["html_url"] as? String)?.trim().orEmpty()
        val htmlUrl = if (rawHtmlUrl.startsWith(RELEASE_TAG_URL_PREFIX)) {
            rawHtmlUrl
        } else {
            RELEASES_PAGE_URL
        }

        val notes = (root["body"] as? String)
            .orEmpty()
            .replace("\r\n", "\n")
            .trim()
            .take(800)

        val assets = root["assets"] as? List<*> ?: emptyList<Any>()
        val candidates = mutableListOf<String>()
        for (item in assets) {
            val obj = item as? Map<*, *> ?: continue
            val name = obj["name"] as? String ?: continue
            val url = obj["browser_download_url"] as? String ?: continue
            if (isEligibleReleaseApk(name, url)) {
                candidates.add(url.trim())
            }
        }
        // 仅当严格匹配出唯一正式签名安装包时才提供直装链接；0 个或多个歧义候选均降级跳转 Release 页面
        val apkUrl = candidates.singleOrNull()

        return ReleaseInfo(
            version = tag.removePrefix("v").removePrefix("V"),
            htmlUrl = htmlUrl,
            apkUrl = apkUrl,
            notes = notes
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

    /** 零外部依赖的轻量 RFC 8259 JSON 递归下降解析器（在 Android 运行期与纯 JVM 单测环境行为完全一致）。 */
    private class MiniJsonParser(private val s: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWs()
            if (pos >= s.length) return null
            return when (s[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> if (s.startsWith("true", pos)) { pos += 4; true } else null
                'f' -> if (s.startsWith("false", pos)) { pos += 5; false } else null
                'n' -> if (s.startsWith("null", pos)) { pos += 4; null } else null
                '-', in '0'..'9' -> parseNumber()
                else -> null
            }
        }

        private fun parseObject(): Map<String, Any?>? {
            if (pos >= s.length || s[pos] != '{') return null
            pos++
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return map
            }
            while (pos < s.length) {
                skipWs()
                val key = parseString() ?: return null
                skipWs()
                if (pos >= s.length || s[pos] != ':') return null
                pos++
                val value = parseValue()
                map[key] = value
                skipWs()
                if (pos >= s.length) return null
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return map }
                    else -> return null
                }
            }
            return null
        }

        private fun parseArray(): List<Any?>? {
            if (pos >= s.length || s[pos] != '[') return null
            pos++
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return list
            }
            while (pos < s.length) {
                list.add(parseValue())
                skipWs()
                if (pos >= s.length) return null
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return list }
                    else -> return null
                }
            }
            return null
        }

        private fun parseString(): String? {
            if (pos >= s.length || s[pos] != '"') return null
            pos++
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= s.length) return null
                        when (val esc = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) return null
                                val code = s.substring(pos, pos + 4).toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            return null
        }

        private fun parseNumber(): Number? {
            val start = pos
            if (pos < s.length && s[pos] == '-') pos++
            while (pos < s.length && s[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < s.length && s[pos] == '.') {
                isFloat = true
                pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            val token = s.substring(start, pos)
            return if (isFloat) token.toDoubleOrNull() else token.toLongOrNull()
        }

        private fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }
    }
}
