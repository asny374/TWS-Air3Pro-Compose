package com.asny374.twsair3pro.data

import java.nio.charset.StandardCharsets

/**
 * 导出/复制/分享边界校验（条目 7）：
 * 拒绝空文本、超 Binder 体积限制（防 TransactionTooLargeException 静默失败或截断），
 * 让 UI 在任何失败路径都明确报失败。
 */
internal object ExportValidator {
    const val MAX_CLIPBOARD_BYTES = 150_000
    const val MAX_SHARE_CHARS = 60_000

    sealed class CheckResult {
        data class Ok(val text: String) : CheckResult()
        data class Fail(val message: String) : CheckResult()
    }

    fun validateForClipboard(text: String?, emptyLabel: String = "暂无内容可复制"): CheckResult {
        if (text.isNullOrBlank()) return CheckResult.Fail("复制失败：$emptyLabel")
        val bytes = text.toByteArray(StandardCharsets.UTF_8).size
        if (bytes > MAX_CLIPBOARD_BYTES) {
            return CheckResult.Fail("复制失败：内容超过剪贴板安全限制（${bytes / 1024}KB），请改用「导出文件」")
        }
        return CheckResult.Ok(text)
    }

    fun validateForShare(text: String?, emptyLabel: String = "暂无内容可分享"): CheckResult {
        if (text.isNullOrBlank()) return CheckResult.Fail("分享失败：$emptyLabel")
        if (text.length > MAX_SHARE_CHARS) {
            return CheckResult.Fail("分享失败：内容超过系统 Binder 分享限制（${text.length} 字符），请改用「导出文件」")
        }
        return CheckResult.Ok(text)
    }

    fun validateForFile(text: String?, emptyLabel: String = "暂无内容可导出"): CheckResult {
        if (text.isNullOrBlank()) return CheckResult.Fail("导出失败：$emptyLabel")
        return CheckResult.Ok(text)
    }
}
