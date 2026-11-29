# JARVIS 1.7.4 baseline (do not publish automatically)

This repository's canonical source for the 1.7.4 baseline is the source code on the `main` branch, especially:
- `MainActivity.kt`
- `JarvisOrbView.kt`
- `LocalAiEngine.kt`
- `JarvisAgentCore.kt`
- `WakeWordService.kt`
- `MusicPlaybackService.kt`
- `.github/workflows/build.yml`
- `JARVIS_v1.3_LocalAI_GitHub.zip` (upstream Android project archive used by the build)

The installable 1.7.4 APK is retained as a GitHub Actions artifact named `JARVIS-1.7.4-baseline-apk` for up to 90 days. It is a build reference, not source code. Do not create a public GitHub Release unless the user explicitly asks.

Original successful 1.7.4 build run:
https://github.com/hamed1386H/JARVIS-UL/actions/runs/46248932722

Baseline source commit:
4a6b0df129aca6ff6580db7748ecdaf081a15e7b

When preparing the next update, start from the current `main` branch and compare against this 1.7.4 baseline. Preserve the existing package/application identity and increase versionCode/versionName.
