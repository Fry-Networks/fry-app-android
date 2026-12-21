# Huawei & GMS-Free Android Support (fry-app-android)

`fry-app-android` (`com.frynetworks.fryapp`) is built on **pure Android / AOSP APIs** with **zero Google Mobile Services (GMS)**, **zero Firebase**, and **zero Huawei HMS Core** dependencies. It runs natively without modification on Huawei EMUI, HarmonyOS 2–4, GrapheneOS, LineageOS, and standard Android devices.

## Export-Control Compliance Posture
- **Zero Huawei AppGallery distribution** and **zero HMS Core / AGConnect SDKs** (compliance with U.S. EAR / BIS Entity List restrictions).
- Distribution uses publicly available signed AOSP APKs hosted on `https://frynetworks.com` and GitHub Releases (`Fry-Networks/fry-app-android`) with SHA-256 verification and built-in GitHub Releases OTA self-update (`REQUEST_INSTALL_PACKAGES`).

## Install & Update on Huawei EMUI / HarmonyOS 2–4
1. Download the signed `fry-app-android` `.apk` and matching `.sha256` checksum from `https://frynetworks.com` or GitHub Releases (`https://github.com/Fry-Networks/fry-app-android/releases/latest`).
2. Verify the `SHA-256` digest matches the release checksum.
3. Open the `.apk` on the device and allow installation from your browser or file manager when prompted.
4. Subsequent updates are handled automatically by the in-app GitHub Releases updater (verifying HTTPS origin + APK signing certificate before install).

## HarmonyOS NEXT (5.0+)
HarmonyOS NEXT dropped the Android APK runtime. Users on HarmonyOS NEXT should open the Fry Networks web dashboard (`https://dashboard.frynetworks.com`) or Fry Explorer (`https://explorer.frynetworks.com`) in Huawei Browser (ArkWeb) and add it to the home screen as a W3C Progressive Web App (PWA).
