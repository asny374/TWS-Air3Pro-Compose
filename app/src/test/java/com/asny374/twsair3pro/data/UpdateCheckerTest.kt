package com.asny374.twsair3pro.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
    fun parsesGithubLatestReleaseJson() {
        val sampleJson = """
            {
              "tag_name": "v1.1.2",
              "html_url": "https://github.com/asny374/TWS-Air3Pro-Compose/releases/tag/v1.1.2",
              "body": "## 更新日志\r\n- 优化小组件\r\n- 修复统计待机",
              "assets": [
                {
                  "name": "TWS-Air3Pro-Compose-v1.1.2-release.apk",
                  "browser_download_url": "https://github.com/asny374/TWS-Air3Pro-Compose/releases/download/v1.1.2/TWS-Air3Pro-Compose-v1.1.2-release.apk"
                }
              ]
            }
        """.trimIndent()
        val info = UpdateChecker.parseReleaseJson(sampleJson)
        assertNotNull(info)
        assertEquals("1.1.2", info!!.version)
        assertEquals("https://github.com/asny374/TWS-Air3Pro-Compose/releases/tag/v1.1.2", info.htmlUrl)
        assertEquals(
            "https://github.com/asny374/TWS-Air3Pro-Compose/releases/download/v1.1.2/TWS-Air3Pro-Compose-v1.1.2-release.apk",
            info.apkUrl
        )
        assertTrue(info.notes.contains("优化小组件"))
    }
}
