package com.nuvio.tv.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeTvUpdateFeedTest {
    private val sampleDigest = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    @Test
    fun `parseLatestJson selects armv7 asset when requested`() {
        val payload = """
            {
              "versionName": "1.3.0-beta.3+home.1000012",
              "versionCode": 1000012,
              "size": 50000000,
              "sha256": "$sampleDigest",
              "notes": "Home integration",
              "armv7": {
                "size": 42000000,
                "sha256": "$sampleDigest"
              }
            }
        """.trimIndent()

        val update = HomeTvUpdateFeed.parseLatestJson(
            body = payload,
            baseUrl = "https://updates.example.invalid",
            isArmV7 = true,
            channel = UpdateChannel.STABLE
        )

        assertEquals("1.3.0-beta.3+home.1000012", update.tag)
        assertEquals("Nuvio-Home-Launcher-1000012-armv7.apk", update.assetName)
        assertEquals("https://updates.example.invalid/apk/Nuvio-Home-Launcher-1000012-armv7.apk", update.assetUrl)
        assertEquals(42000000L, update.assetSizeBytes)
        assertEquals(sampleDigest, update.assetSha256)
    }

    @Test(expected = NoEligibleUpdateException::class)
    fun `parseLatestJson throws NoEligibleUpdateException when versionName is missing`() {
        HomeTvUpdateFeed.parseLatestJson(
            body = "{}",
            baseUrl = "https://updates.example.invalid",
            isArmV7 = false,
            channel = UpdateChannel.STABLE
        )
    }

    @Test
    fun `isEnabled requires home application id and https feed url`() {
        assertFalse(HomeTvUpdateFeed.isEnabled("bid.shahus.nuviohome.tv", ""))
        assertFalse(HomeTvUpdateFeed.isEnabled("bid.shahus.nuviohome.tv", "http://updates.example.invalid"))
        assertFalse(HomeTvUpdateFeed.isEnabled("com.nuvio.tv", "https://updates.example.invalid"))
        assertTrue(HomeTvUpdateFeed.isEnabled("bid.shahus.nuviohome.tv", "https://updates.example.invalid"))
    }

    @Test(expected = IllegalStateException::class)
    fun `parseLatestJson rejects cross-origin asset URL`() {
        val payload = """
            {
              "versionName": "1.3.0-beta.3+home.1000012",
              "versionCode": 1000012,
              "size": 50000000,
              "sha256": "$sampleDigest",
              "url": "https://evil.example.invalid/malware.apk"
            }
        """.trimIndent()

        HomeTvUpdateFeed.parseLatestJson(
            body = payload,
            baseUrl = "https://updates.example.invalid",
            isArmV7 = false,
            channel = UpdateChannel.STABLE
        )
    }

    @Test(expected = IllegalStateException::class)
    fun `parseLatestJson rejects path traversal asset name`() {
        val payload = """
            {
              "versionName": "1.3.0-beta.3+home.1000012",
              "versionCode": 1000012,
              "size": 50000000,
              "sha256": "$sampleDigest",
              "name": "../../evil.apk"
            }
        """.trimIndent()

        HomeTvUpdateFeed.parseLatestJson(
            body = payload,
            baseUrl = "https://updates.example.invalid",
            isArmV7 = false,
            channel = UpdateChannel.STABLE
        )
    }

    @Test
    fun `parseLatestJson accepts same-origin asset URL`() {
        val payload = """
            {
              "versionName": "1.3.0-beta.3+home.1000012",
              "versionCode": 1000012,
              "size": 50000000,
              "sha256": "$sampleDigest",
              "url": "https://updates.example.invalid/releases/Nuvio-Home-Launcher-1000012.apk"
            }
        """.trimIndent()

        val update = HomeTvUpdateFeed.parseLatestJson(
            body = payload,
            baseUrl = "https://updates.example.invalid",
            isArmV7 = false,
            channel = UpdateChannel.STABLE
        )
        assertEquals(
            "https://updates.example.invalid/releases/Nuvio-Home-Launcher-1000012.apk",
            update.assetUrl
        )
    }
}
