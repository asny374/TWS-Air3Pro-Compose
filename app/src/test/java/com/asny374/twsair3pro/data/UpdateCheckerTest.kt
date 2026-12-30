package com.asny374.twsair3pro.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun comparesSemanticVersionsCorrectly() {
        assertTrue(UpdateChecker.compareVersions("1.1.1", "v1.1.2") > 0)
        assertTrue(UpdateChecker.compareVersions("1.1.2", "1.2.0") > 0)
        assertEquals(0, UpdateChecker.compareVersions("v1.1.2", "1.1.2"))
        assertTrue(UpdateChecker.compareVersions("1.1.2", "1.1.1") < 0)
        assertTrue(UpdateChecker.compareVersions("1.1.2", "2.0") > 0)
    }

    @Test
    fun parsesSingleValidReleaseApkCorrectly() {
        val sampleJson = """
            {
              "tag_name": "v1.1.4",
              "html_url": "https://github.com/asny374/TWS-Air3Pro-Compose/releases/tag/v1.1.4",
              "body": "## 更新日志\r\n- 优化小组件\r\n- 修复统计待机",
              "assets": [
                {
                  "name": "TWS-Air3Pro-Compose-v1.1.4-release.apk",
                  "browser_download_url": "https://github.com/asny374/TWS-Air3Pro-Compose/releases/download/v1.1.4/TWS-Air3Pro-Compose-v1.1.4-release.apk"
                }
              ]
            }
        """.trimIndent()
        val info = UpdateChecker.parseReleaseJson(sampleJson)
        assertNotNull(info)
        assertEquals("1.1.4", info!!.version)
        assertEquals("https://github.com/asny374/TWS-Air3Pro-Compose/releases/tag/v1.1.4", info.htmlUrl)
        assertEquals(
            "https://github.com/asny374/TWS-Air3Pro-Compose/releases/download/v1.1.4/TWS-Air3Pro-Compose-v1.1.4-release.apk",
            info.apkUrl
        )
        assertTrue(info.notes.contains("优化小组件"))
    }

    @Test
    fun selectsOnlyReleaseApkWhenDebugAndReleaseCoexist() {
        val json = """
            {
              "tag_name": "v1.1.4",
              "html_url": "https://github.com/asny374/TWS-Air3Pro-Compose/releases/tag/v1.1.4",
              "body": "notes",
              "assets": [
                {
                  "name": "TWS-Air3Pro-Compose-v1.1.4-debug.apk",
                  "browser_download_url": "https://github.com/asny374/TWS-Air3Pro-Compose/releases/download/v1.1.4/TWS-Air3Pro-Compose-v1.1.4-debug.apk"
                },
                {
                  "name": "TWS-Air3Pro-Compose-v1.1.4-release.apk",
                  "browser_download_url": "https://github.com/asny374/TWS-Air3Pro-Compose/releases/download/v1.1.4/TWS-Air3Pro-Compose-v1.1.4-release.apk"
                }
              ]
            }
        """.trimIndent()
        val info = UpdateChecker.parseReleaseJson(json)
        assertNotNull(info)
        assertEquals(
            "https://github.com/asny374/TWS-Air3Pro-Compose/releases/download/v1.1.4/TWS-Air3Pro-Compose-v1.1.4-release.apk",
            info!!.apkUrl
        )
    }

    @Test
    fun rejectsDebugUnsignedForeignRepoWrongNameAndAmbiguousAssets() {
        // 1. 只有 unsigned / debug 包 -> apkUrl 为 null，只保留 Release 页
        val onlyBad = """
            {
              "tag_name": "v1.1.4",
              "html_url": "https://github.com/asny374/TWS-Air3Pro-Compose/releases/tag/v1.1.4",
              "assets": [
                {
                  "name": "TWS-Air3Pro-Compose-v1.1.4-release-unsigned.apk",
                  "browser_download_url": "https://github.com/asny374/TWS-Air3Pro-Compose/releases/download/v1.1.4/TWS-Air3Pro-Compose-v1.1.4-release-unsigned.apk"
                },
                {
                  "name": "TWS-Air3Pro-Compose-v1.1.4-debug.apk",
                  "browser_download_url": "https://github.com/asny374/TWS-Air3Pro-Compose/releases/download/v1.1.4/TWS-Air3Pro-Compose-v1.1.4-debug.apk"
                }
              ]
            }
        """.trimIndent()
        val r1 = UpdateChecker.parseReleaseJson(onlyBad)
        assertNotNull(r1)
        assertNull(r1!!.apkUrl)
        assertEquals("https://github.com/asny374/TWS-Air3Pro-Compose/releases/tag/v1.1.4", r1.htmlUrl)

        // 2. 资产名不符合规则（缺少 TWS-Air3Pro）或来自外部仓库 URL -> 拒绝直装链接
        val foreignAndWrongName = """
            {
              "tag_name": "v1.1.4",
              "html_url": "https://evil.example.com/releases/tag/v1.1.4",
              "assets": [
                {
                  "name": "app-release.apk",
                  "browser_download_url": "https://github.com/asny374/TWS-Air3Pro-Compose/releases/download/v1.1.4/app-release.apk"
                },
                {
                  "name": "TWS-Air3Pro-Compose-v1.1.4-release.apk",
                  "browser_download_url": "https://github.com/other/repo/releases/download/v1.1.4/TWS-Air3Pro-Compose-v1.1.4-release.apk"
                }
              ]
            }
        """.trimIndent()
        val r2 = UpdateChecker.parseReleaseJson(foreignAndWrongName)
        assertNotNull(r2)
        assertNull(r2!!.apkUrl)
        assertEquals(UpdateChecker.RELEASES_PAGE_URL, r2.htmlUrl)

        // 3. 多个同规则候选（无法选唯一） -> 不给直装链接，回退 Release 页
        val ambiguous = """
            {
              "tag_name": "v1.1.4",
              "html_url": "https://github.com/asny374/TWS-Air3Pro-Compose/releases/tag/v1.1.4",
              "assets": [
                {
                  "name": "TWS-Air3Pro-Compose-v1.1.4-arm64-release.apk",
                  "browser_download_url": "https://github.com/asny374/TWS-Air3Pro-Compose/releases/download/v1.1.4/TWS-Air3Pro-Compose-v1.1.4-arm64-release.apk"
                },
                {
                  "name": "TWS-Air3Pro-Compose-v1.1.4-universal-release.apk",
                  "browser_download_url": "https://github.com/asny374/TWS-Air3Pro-Compose/releases/download/v1.1.4/TWS-Air3Pro-Compose-v1.1.4-universal-release.apk"
                }
              ]
            }
        """.trimIndent()
        val r3 = UpdateChecker.parseReleaseJson(ambiguous)
        assertNotNull(r3)
        assertNull(r3!!.apkUrl)
    }
}
