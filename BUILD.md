# Development build (Windows)

The VITURE SDK is separately licensed. Do not put its proprietary files in Git. Obtain Android SDK 2.4.3 from VITURE, Android SDK API 32 / NDK 27.3.13750724, JDK compatible with Gradle 7.2/AGP 7.1.3, and PowerShell 7.

The native dependency prefix must contain Android arm64-v8a headers and shared libraries for FreeRDP 3.35.0 (revision 61927fa6a2a2176434cf9135bb70a0081da05e48), OpenSSL 4.0.1 and uriparser 1.0.2. It must also contain a licenses directory with FreeRDP.txt, OpenSSL.txt, uriparser.txt, and FreeRDP-source-revision.txt. Build or obtain the exact prefix from trusted source; the native dependency rebuild recipe is in build-native-16k.ps1. It takes a pinned FreeRDP checkout, the Android NDK, a trusted 16 KiB OpenSSL prefix, and new output/work directories; it verifies the uriparser archive and resulting ELF alignments. OpenSSL acquisition/build documentation remains a separate prerequisite.

~~~powershell
$env:JAVA_HOME = '<JDK>'
$env:ANDROID_SDK_ROOT = '<Android SDK>'
$env:VITURE_SDK_ROOT = '<VITURE SDK>'
$ndk = Join-Path $env:ANDROID_SDK_ROOT 'ndk/27.3.13750724'
pwsh -NoProfile -File ./build-sdk.ps1
pwsh -NoProfile -File ./build-direct-rdp.ps1 -Prefix '<Android arm64 native prefix>' -Ndk $ndk
./gradlew.bat :app:assembleDebug
~~~

The development APK is in app/build/outputs/apk/debug/app-debug.apk. The regular launcher opens the onboarding and RDP workflow. This is a debug build, not an official signed release.

FreeRDP, WinPR and uriparser were rebuilt with NDK r27, ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON, and linker flags -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384. All 11 packaged native libraries now have 16 KiB ELF load alignment; the build script rejects a misaligned RDP dependency. Physical test hardware uses 4 KiB pages, so a real 16 KiB runtime test is still needed. Confirm real-device behavior on a clean app installation.

## Security

The RDP connection uses TLS/NLA and a SHA-256 certificate pin. The first connection requires an independently verified fingerprint from the Windows PC. Do not disable certificate verification or expose TCP 3389 to the internet. Use a trusted LAN/VPN.

## Dependencies

- FreeRDP 3.35.0: Apache-2.0, https://github.com/FreeRDP/FreeRDP
- OpenSSL 4.0.1: Apache-2.0, https://openssl-library.org/
- uriparser 1.0.2: BSD-3-Clause, https://github.com/uriparser/uriparser
- VITURE Android SDK 2.4.3: separately obtained and licensed; the build copies the SDK LICENSE and NOTICE into the APK.
- libusb 1.0.29 in VITURE SDK: LGPL-2.1-or-later per its NOTICE; provide the matching source archive and replacement instructions with distributed APKs. The SDK package includes the source archive. No vendor SDK binaries, headers, or raw diagnostic data are included in Git.

The build script copies the exact native prefix's license files into the APK. Before distributing a binary, complete the compliance review and corresponding-source distribution.