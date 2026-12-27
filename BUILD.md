# Development build (Windows)

The VITURE SDK is separately licensed. Do not put its proprietary files in Git. Obtain Android SDK 2.4.3 from VITURE, Android SDK API 36 / Build Tools 35.0.0 / NDK 27.3.13750724, JDK 17, and PowerShell 7. The Gradle wrapper pins Gradle 8.12; the Android build uses AGP 8.10.1 and Kotlin 2.2.10. The compile SDK is 36 and the target SDK is 34 pending real-device verification of newer edge-to-edge and input/navigation behavior.

The native dependency prefix must contain Android arm64-v8a headers and shared libraries for FreeRDP 3.35.0 (revision 61927fa6a2a2176434cf9135bb70a0081da05e48), OpenSSL 4.0.1 and uriparser 1.0.2. It must also contain a licenses directory with FreeRDP.txt, OpenSSL.txt, uriparser.txt, FreeRDP-source-revision.txt, and Android-cpufeatures-NOTICE.txt (from FreeRDP's bundled Android cpufeatures). Build or obtain the exact prefix from trusted source; the native dependency rebuild recipe is in build-native-16k.ps1. It takes a pinned FreeRDP checkout, the Android NDK, a trusted 16 KiB OpenSSL prefix, and new output/work directories; it verifies the uriparser archive and resulting ELF alignments. OpenSSL acquisition/build documentation remains a separate prerequisite.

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

Run the local JVM unit tests and, on a GCC-equipped host, the standalone native input-queue tests:

~~~powershell
./gradlew.bat :app:testDebugUnitTest
~~~

~~~sh
gcc -std=c11 -Wall -Wextra -Werror app/src/test/c/input_queue_test.c -o /tmp/pmsw-input-queue-test
/tmp/pmsw-input-queue-test
~~~

CI runs these tests and compiles the Android debug target without private SDK/native dependencies. That CI APK is not a usable release and is not published. Native build and device tests still require the separately obtained dependencies.

FreeRDP, WinPR and uriparser were rebuilt with NDK r27, ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON, and linker flags -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384. All 11 packaged native libraries now have 16 KiB ELF load alignment; the build script rejects a misaligned RDP dependency. Physical test hardware uses 4 KiB pages, so a real 16 KiB runtime test is still needed. Confirm real-device behavior on a clean app installation.

## Security

The RDP connection uses TLS/NLA and a SHA-256 certificate pin. The first connection displays the received SHA-256 and SHA-1 fingerprints for independent confirmation against the Windows PC. Discovery rejects the TLS handshake without credentials; after explicit confirmation, the authenticated connection independently verifies the selected SHA-256 pin again. Newly entered pins are saved only after a successful connection. If a certificate has legitimately changed, verify the new fingerprint independently and use the connection's update prompt; there is no silent trust-on-first-use or ignore-certificate mode. Explicit confirmation requires an independent comparison; changed certificates show both previous and new SHA-256 fingerprints before confirmation. Do not expose TCP 3389 (or a custom RDP port) to the internet. Use a trusted LAN/VPN.

Unused RDP device and clipboard redirections are disabled. Standard CredSSP password credentials are still needed for Windows NLA password authentication and are supplied only to the independently pinned endpoint. Passwords are not persisted by the app. Android's system password manager is optional.

## Dependencies

- FreeRDP 3.35.0: Apache-2.0, https://github.com/FreeRDP/FreeRDP
- OpenSSL 4.0.1: Apache-2.0, https://openssl-library.org/
- uriparser 1.0.2: BSD-3-Clause, https://github.com/uriparser/uriparser
- VITURE Android SDK 2.4.3: separately obtained and licensed; the build copies the SDK LICENSE and NOTICE into the APK.
- libusb 1.0.29 in VITURE SDK: LGPL-2.1-or-later per its NOTICE. The exact matching source, including build scripts and vendor build fixes, lives in the SDK at `third_party/libusb-1.0.29-source.zip`. See below for redistribution and replacement.
- Android cpufeatures (bundled in FreeRDP): accompanying NOTICE copied to the APK by the build.
- Android NDK C++ runtime: the current dependency closure does not package `libc++_shared.so`. If that changes, the build scripts include the matching NDK NOTICE and NOTICE.toolchain when the runtime matches the specified NDK; a different supplied runtime requires its own `licenses/libc++_shared-NOTICE.txt` from the provider.

No vendor SDK binaries, headers, or raw diagnostic data are included in Git. The app displays the bundled license and notice texts; the native build scripts copy notices from the exact SDK/dependency inputs.

## Local distribution checklist

Before distributing any APK, review the SDK's redistribution terms and every dependency's obligations. VITURE SDK redistributables may be included only as permitted by the SDK agreement; do not upload the SDK archive or standalone proprietary SDK components. The public repository itself remains source-only.

The SDK build stages the exact libusb corresponding-source archive in ignored `build/sdk-compliance`, together with SHA-256 hashes of both source archive and packaged library. After building the APK, prepare a local bundle:

~~~powershell
pwsh -NoProfile -File ./prepare-distribution.ps1 -Apk app/build/outputs/apk/debug/app-debug.apk -OutputDirectory build/distribution-local
~~~

Choose a new output directory each time. The script checks the libusb binary hash and required notices inside the actual APK against the staged source and produces `PMSW.apk`, `libusb-corresponding-source.zip`, the accompanying notices, this guide, and `SHA256SUMS.txt`. It does not upload or sign anything. For a binary release, provide the complete matching source ZIP and notices from the same download location as the APK, without extra access restrictions. A link to an arbitrary upstream release is not a replacement for the exact SDK-supplied source.

### Replacing libusb for your own use

The Android library is dynamically linked as `libusb-1.0.so` (arm64-v8a). You may modify libusb, use an interface-compatible replacement, and reverse engineer for debugging those modifications as permitted by its LGPL license. The application has no library-signature requirement preventing that replacement.

1. Unpack the matching source ZIP and use its included libusb-cmake source and build scripts. Apply your changes. With CMake and Ninja on PATH, build the arm64-v8a Android shared library using the following commands (the supplied SDK source was compile-tested with this procedure). The resulting library must retain the SONAME libusb-1.0.so and 16 KiB ELF load alignment.

~~~powershell
$ndk = Join-Path $env:ANDROID_SDK_ROOT 'ndk/27.3.13750724'
Expand-Archive -LiteralPath 'build/sdk-compliance/libusb-corresponding-source.zip' -DestinationPath 'build/libusb-replacement'
# Make your changes in build/libusb-replacement/libusb-1.0.29-source before building.
cmake -S build/libusb-replacement/libusb-1.0.29-source -B build/libusb-replacement/android-build -G Ninja "-DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build/libusb-replacement/android-build --parallel
# Output: build/libusb-replacement/android-build/libusb-cmake/libusb-1.0.so
~~~
2. Make a corresponding-source ZIP containing all source files, changes and build scripts. Pass your library and source archive to the SDK build step:

~~~powershell
pwsh -NoProfile -File ./build-sdk.ps1 -LibUsbOverride '<path>/libusb-1.0.so' -LibUsbSourceArchive '<path>/libusb-modified-source.zip'
pwsh -NoProfile -File ./build-direct-rdp.ps1 -Prefix '<Android arm64 native prefix>' -Ndk $ndk
./gradlew.bat :app:assembleDebug
~~~

3. Install your locally signed APK on your own device. Android will not update an installation signed with a different key; you can uninstall that copy first (which removes local app settings) or choose a separate application ID for your local build. Do not disable Android signature checks. Check that the app starts and the glasses operate normally.

If distributing a modified APK, preserve all notices, provide the exact modified libusb corresponding source, and review the applicable redistribution and signing obligations before publishing.