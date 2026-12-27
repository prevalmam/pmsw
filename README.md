# Poor Man's SpaceWalker

**Literally Just RDP.**

One pair of XR glasses. One virtual monitor. One remote Windows PC.

No ambitious vision of spatial computing. Just a way to get some work done.

[日本語](README.ja.md)

> Early alpha. Built for personal use, currently tested on one hardware combination. Other glasses and phones may behave differently.

## What it does

- Connects directly to Windows over RDP using FreeRDP. No screen mirroring and no companion server to install on Windows.
- Keeps a single virtual monitor anchored in your viewing space using 3DoF head tracking.
- Supports a Bluetooth keyboard and mouse, including Windows-key shortcuts on supported Android versions.
- Provides guided initial calibration, a head-tracking check, and an adjustable tap-to-recenter gesture.
- Lets you change the size of the virtual monitor without changing the remote desktop resolution.
- Shows a small directional indicator when the monitor is fully outside the view, without interrupting the remote session. Uses a black, minimum-brightness phone standby screen during RDP. Tap to restore controls; after five seconds without phone touch input, it dims again. Android back navigation remains available.
- Supports English and Japanese.

## What it does not do (yet)

- Audio forwarding.
- Multiple or ultrawide virtual monitors.
- 6DoF positional tracking.
- Guarantee drift-free tracking. A 3DoF headset does not know where your chair is pointing.

## Tested hardware

| Item | Tested configuration |
| --- | --- |
| Glasses | VITURE Pro 2 |
| Phone | Google Pixel 11, Android 17 |
| Input | Bluetooth keyboard and mouse |
| Host | Windows 11 Pro with Remote Desktop enabled |
| Network | Tailscale |
| Display | 1920 × 1080 at 60 Hz |

A USB-C port with DisplayPort Alt Mode and compatible USB motion data is required. This is a tested configuration, not a support guarantee.

## Before you start

First, make sure Microsoft's [Windows App](https://play.google.com/store/apps/details?id=com.microsoft.rdc.androidx) can connect to your PC from your phone.

If that does not work, please fix the connection there before blaming this little app. It will save both of us some time.

Windows must be configured to accept Remote Desktop connections, and your phone must be able to reach it through a trusted network or VPN. Do not expose RDP directly to the public internet.

## Getting started

1. Connect the glasses to your phone over USB-C and pair your keyboard and mouse.
2. Follow the initial setup. Place the glasses on a stable desk for the 35-second calibration.
3. Put on the glasses, choose your center position, and finish the tracking and tap-sensitivity checks.
4. Enter the PC name or IP address, username (DOMAIN\user if needed), and password. Verify the SHA-256 fingerprint of your PC's RDP certificate independently before connecting.
5. Connect. Tap the temple of the glasses to recenter, or use the recenter button on the phone. Set the virtual monitor size on the phone.

For password-manager autofill, use the phone screen. The app does not copy the system password-manager chooser to the glasses.

On the tested Pixel 11 / Android 17, an unexpected unplug during use has caused Android's SurfaceFlinger to crash and the system UI to restart. PMSW handles USB/display removal, releases input and stops its session. Three consecutive unplug tests completed without a system restart (two during RDP and one at the login screen), but PMSW cannot guarantee prevention of an OS-level crash.

## Installation and build

This project is still being prepared for an alpha release. A distributable APK is not available yet.

The source requires the separately licensed VITURE Android SDK 2.4.3 and native FreeRDP/OpenSSL dependencies for Android arm64. Get the VITURE SDK from VITURE. Proprietary SDK binaries and headers are intentionally not included here.

The current development build uses Android SDK API 32, NDK 27.3.13750724, and PowerShell on Windows. See [development build instructions](BUILD.md). The native dependency recipe and release artifacts are still being finalized.

## Found a bug?

Please open an issue with your glasses model, phone/Android version, app version, what you expected, and what actually happened. Check whether Microsoft Windows App connects first. If sharing logs or screenshots, remove passwords, certificate fingerprints, IP addresses, and any private desktop content.

## Credits and license

Based on [FreeRDP](https://github.com/FreeRDP/FreeRDP) and the VITURE Android SDK. Dependency licenses and notices must be respected; the VITURE SDK is licensed separately.

The original code and artwork in this repository are licensed under the [Apache License, Version 2.0](LICENSE), except where otherwise noted. This license does not apply to the separately licensed VITURE SDK or third-party components. Binary distribution notices are being finalized.

This is an independent project. It is not affiliated with or endorsed by VITURE or Microsoft.