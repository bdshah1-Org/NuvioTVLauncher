package com.nuvio.tv.updater

import android.os.Build
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.updater.model.AppUpdate
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Private Home update feed configured via build properties (`NUVIO_HOME_UPDATE_FEED_URL` and
 * optional `NUVIO_HOME_UPDATE_FEED_LAN_IP`), with safe no-feed fallback when unconfigured.
 */
internal object HomeTvUpdateFeed {
    val isHomeBuild: Boolean
        get() = BuildConfig.APPLICATION_ID.startsWith("bid.shahus.nuviohome.")

    private fun parseFeedUrl(rawFeedUrl: String): HttpUrl? =
        rawFeedUrl.trim().trimEnd('/').toHttpUrlOrNull()
            ?.takeIf { it.scheme == "https" }

    private val feedUrl: HttpUrl?
        get() = parseFeedUrl(BuildConfig.HOME_UPDATE_FEED_URL)

    val host: String?
        get() = feedUrl?.host

    val enabled: Boolean
        get() = isEnabled(BuildConfig.APPLICATION_ID, BuildConfig.HOME_UPDATE_FEED_URL)

    internal fun isEnabled(applicationId: String, rawFeedUrl: String): Boolean =
        applicationId.startsWith("bid.shahus.nuviohome.") && parseFeedUrl(rawFeedUrl) != null

    private val safeAssetNamePattern = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.apk$")
    private val ipv4LiteralPattern = Regex("^(\\d{1,3}\\.){3}\\d{1,3}$")
    private val ipv6LiteralPattern = Regex("^[0-9A-Fa-f:]+$")

    private fun isIpLiteral(value: String): Boolean =
        ipv4LiteralPattern.matches(value) || (value.contains(':') && ipv6LiteralPattern.matches(value))

    fun clientFrom(client: OkHttpClient): OkHttpClient {
        val targetHost = host
        val lanIp = BuildConfig.HOME_UPDATE_FEED_LAN_IP.trim().takeIf(::isIpLiteral)
        return client.newBuilder()
            .apply {
                if (targetHost != null && lanIp != null) {
                    dns(object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> =
                            if (hostname == targetHost) listOf(InetAddress.getByName(lanIp))
                            else client.dns.lookup(hostname)
                    })
                }
            }
            .followRedirects(false)
            .build()
    }

    suspend fun latest(client: OkHttpClient, channel: UpdateChannel): AppUpdate = withContext(Dispatchers.IO) {
        val baseUrl = feedUrl?.toString()?.trimEnd('/') ?: throw NoEligibleUpdateException(channel)
        val request = Request.Builder().url("$baseUrl/latest.json").build()
        client.newCall(request).execute().use { response ->
            if (response.code == 404) throw NoEligibleUpdateException(channel)
            if (!response.isSuccessful) error("Couldn't check for home launcher updates (${response.code})")
            val body = response.body?.string() ?: error("Empty home launcher update response")
            parseLatestJson(
                body = body,
                baseUrl = baseUrl,
                isArmV7 = Build.SUPPORTED_ABIS.firstOrNull() == "armeabi-v7a",
                channel = channel
            )
        }
    }

    internal fun parseLatestJson(
        body: String,
        baseUrl: String,
        isArmV7: Boolean,
        channel: UpdateChannel
    ): AppUpdate {
        val feedBase = baseUrl.trim().trimEnd('/').toHttpUrlOrNull()
            ?.takeIf { it.scheme == "https" }
            ?: error("Home launcher update feed URL is invalid")
        val json = JSONObject(body)
        val version = json.optString("versionName").takeIf { it.isNotBlank() }
            ?: throw NoEligibleUpdateException(channel)
        val build = VersionUtils.homeBuildNumber(version)
        if (VersionUtils.parse(version) == null || build == null || build.toLong() != json.optLong("versionCode", -1L)) {
            error("Home launcher update has an invalid version")
        }
        val armv7 = json.optJSONObject("armv7")?.takeIf { isArmV7 }
        val asset = armv7 ?: json
        val size = asset.optLong("size", -1L).takeIf { it > 0 }
            ?: error("Home launcher update has an invalid APK size")
        val sha256 = Checksum.fromDigest(asset.optString("sha256"))
            ?: error("Home launcher update has no SHA-256 digest")
        val suffix = if (armv7 != null) "-armv7" else ""
        val defaultName = "Nuvio-Home-Launcher-$build$suffix.apk"
        val name = asset.optString("name").trim().ifBlank { defaultName }
        if (name.contains("..") || !safeAssetNamePattern.matches(name)) {
            error("Home launcher update has an invalid asset name")
        }
        val rawUrl = asset.optString("url").trim()
        val assetUrl = if (rawUrl.isNotEmpty()) {
            val parsed = rawUrl.toHttpUrlOrNull()
                ?.takeIf {
                    it.scheme == "https" &&
                        it.host == feedBase.host &&
                        it.port == feedBase.port &&
                        it.pathSegments.none { seg -> seg == ".." || seg == "." }
                }
                ?: error("Home launcher update has an untrusted asset URL")
            parsed.toString()
        } else {
            feedBase.newBuilder().addPathSegment("apk").addPathSegment(name).build().toString()
        }
        return AppUpdate(
            tag = version,
            title = "Nuvio Home Launcher $version", // theme-check: ok: release title from versionName
            notes = json.optString("notes"),
            releaseUrl = null,
            assetName = name,
            assetUrl = assetUrl,
            assetSizeBytes = size,
            assetSha256 = sha256
        )
    }
}
