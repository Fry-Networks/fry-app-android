package com.frynetworks.fryapp.util

import java.net.URI
import java.util.Locale

/**
 * Pure-AOSP device compatibility and sanctions-safe direct APK channel helpers.
 *
 * Fry App Android has zero Google Mobile Services (GMS), zero Firebase, and zero
 * Huawei HMS Core dependencies. Huawei EMUI and HarmonyOS 2-4 devices run the
 * standard signed AOSP APK directly and receive updates via the built-in GitHub
 * Releases self-updater.
 */
object DevicePlatformCompat {
    const val REQUIRES_GOOGLE_PLAY_SERVICES: Boolean = false
    const val USES_HUAWEI_HMS_SDK: Boolean = false

    enum class DeviceChannel {
        HUAWEI_AOSP_DIRECT_APK,
        GENERIC_AOSP_DIRECT_APK,
        STANDARD_ANDROID,
    }

    private val ALLOWED_DIRECT_APK_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "frynetworks.com",
        "www.frynetworks.com",
        "downloads.frynetworks.com",
    )

    fun classifyDevice(
        manufacturer: String,
        brand: String,
        display: String,
        hasGooglePlayServices: Boolean,
    ): DeviceChannel {
        if (hasGooglePlayServices) return DeviceChannel.STANDARD_ANDROID
        val combined = "$manufacturer $brand $display".lowercase(Locale.US)
        return if (
            combined.contains("huawei") ||
            combined.contains("emui") ||
            combined.contains("harmonyos")
        ) {
            DeviceChannel.HUAWEI_AOSP_DIRECT_APK
        } else {
            DeviceChannel.GENERIC_AOSP_DIRECT_APK
        }
    }

    /**
     * Validates that a direct-download APK URL uses HTTPS on an official first-party
     * or GitHub Releases host (never third-party or blocked proprietary app stores).
     */
    fun isSanctionsSafeDirectApkUrl(rawUrl: String): Boolean {
        val uri = try {
            URI(rawUrl.trim())
        } catch (_: Exception) {
            return false
        }
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        if (uri.userInfo != null) return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        if (host !in ALLOWED_DIRECT_APK_HOSTS) return false
        val rawPath = uri.rawPath ?: return false
        if (rawPath.contains("..") || rawPath.contains("%2e", ignoreCase = true) || rawPath.contains("\\")) {
            return false
        }
        val normalizedPath = uri.normalize().path ?: return false
        if (normalizedPath.contains("..")) return false
        if (host == "github.com" && !normalizedPath.startsWith("/Fry-Networks/")) return false
        return normalizedPath.endsWith(".apk", ignoreCase = true)
    }
}
