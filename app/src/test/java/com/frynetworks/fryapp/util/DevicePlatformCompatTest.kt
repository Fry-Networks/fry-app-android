package com.frynetworks.fryapp.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DevicePlatformCompatTest {

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "settings.gradle.kts").exists()) {
            dir = dir.parentFile
        }
        return dir
    }

    @Test
    fun `app requires zero Google Play Services and zero Huawei HMS`() {
        assertFalse(DevicePlatformCompat.REQUIRES_GOOGLE_PLAY_SERVICES)
        assertFalse(DevicePlatformCompat.USES_HUAWEI_HMS_SDK)
    }

    @Test
    fun `detects Huawei EMUI and HarmonyOS 2-4 AOSP devices for direct APK update guidance`() {
        val emui = DevicePlatformCompat.classifyDevice(
            manufacturer = "HUAWEI",
            brand = "HUAWEI",
            display = "EMUI 12.0.0.250",
            hasGooglePlayServices = false,
        )
        assertEquals(DevicePlatformCompat.DeviceChannel.HUAWEI_AOSP_DIRECT_APK, emui)

        val harmony3 = DevicePlatformCompat.classifyDevice(
            manufacturer = "HUAWEI",
            brand = "HUAWEI",
            display = "HarmonyOS 3.0.0.165",
            hasGooglePlayServices = false,
        )
        assertEquals(DevicePlatformCompat.DeviceChannel.HUAWEI_AOSP_DIRECT_APK, harmony3)

        val graphene = DevicePlatformCompat.classifyDevice(
            manufacturer = "Google",
            brand = "google",
            display = "TQ3A.230901.001",
            hasGooglePlayServices = false,
        )
        assertEquals(DevicePlatformCompat.DeviceChannel.GENERIC_AOSP_DIRECT_APK, graphene)

        val standard = DevicePlatformCompat.classifyDevice(
            manufacturer = "Samsung",
            brand = "samsung",
            display = "UP1A.231005.007",
            hasGooglePlayServices = true,
        )
        assertEquals(DevicePlatformCompat.DeviceChannel.STANDARD_ANDROID, standard)
    }

    @Test
    fun `direct APK update channel allows Fry Networks and GitHub Releases only and rejects AppGallery`() {
        assertTrue(
            DevicePlatformCompat.isSanctionsSafeDirectApkUrl(
                "https://github.com/Fry-Networks/fry-app-android/releases/latest/download/fry-app.apk"
            )
        )
        assertTrue(
            DevicePlatformCompat.isSanctionsSafeDirectApkUrl(
                "https://frynetworks.com/downloads/fry-app-android.apk"
            )
        )
        assertFalse(
            DevicePlatformCompat.isSanctionsSafeDirectApkUrl(
                "https://appgallery.huawei.com/app/C123456"
            )
        )
        assertFalse(
            DevicePlatformCompat.isSanctionsSafeDirectApkUrl(
                "http://frynetworks.com/downloads/fry-app-android.apk"
            )
        )
        assertFalse(
            DevicePlatformCompat.isSanctionsSafeDirectApkUrl(
                "https://github.com/Fry-Networks/../attacker/evil.apk"
            )
        )
        assertFalse(
            DevicePlatformCompat.isSanctionsSafeDirectApkUrl(
                "https://github.com/Fry-Networks/%2e%2e/attacker/evil.apk"
            )
        )
    }

    @Test
    fun `build files and manifest contain zero GMS Firebase or Huawei HMS dependencies`() {
        val root = repoRoot()
        val files = listOf(
            File(root, "app/build.gradle.kts"),
            File(root, "gradle/libs.versions.toml"),
            File(root, "app/src/main/AndroidManifest.xml"),
        )
        val forbidden = listOf(
            "com.google.gms",
            "com.google.android.gms",
            "com.google.firebase",
            "com.huawei.hms",
            "agconnect",
            "developer.huawei.com",
        )
        for (f in files) {
            val content = f.readText()
            for (token in forbidden) {
                assertFalse("${f.name} must not contain $token", content.contains(token, ignoreCase = true))
            }
        }
    }

    @Test
    fun `Huawei support doc and MIT plus NO assistant license are present`() {
        val root = repoRoot()
        val doc = File(root, "docs/HUAWEI_SUPPORT.md")
        assertTrue("docs/HUAWEI_SUPPORT.md must exist", doc.exists())
        val docText = doc.readText()
        assertTrue(docText.contains("EMUI"))
        assertTrue(docText.contains("HarmonyOS NEXT"))
        assertTrue(docText.contains("AppGallery"))
        assertTrue(docText.contains("HMS Core"))

        val lic = File(root, "LICENSE").readText()
        assertTrue(lic.contains("MIT + NO assistant License"))
        assertTrue(lic.contains("Copyright (c) 2026 Fry Networks"))
        assertTrue(lic.contains("NO assistant ADDENDUM"))
        assertTrue(lic.contains("AI tooling"))
        assertTrue(lic.contains("automated tooling"))
    }
}
