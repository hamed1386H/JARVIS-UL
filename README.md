# JARVIS-UL

Android assistant project and automated build/test workflows.

## Source layout
The Android project template is stored in `JARVIS_v1.3_LocalAI_GitHub.zip`. The build workflow extracts it and overlays the maintained Kotlin/C++ files from the repository root. Therefore, the archive's internal version label is not necessarily the version of the APK produced by CI.

## Build and signing
Use **Actions → Build JARVIS APK from source ZIP → Run workflow**. Release APK generation requires the existing signing secrets. The workflow verifies the release certificate SHA-256 fingerprint and intentionally fails rather than publishing an update signed with a different key.

Current build workflow version settings are versionCode 179 and versionName 1.7.9. Do not change the signing key or fingerprint casually: an APK signed by a different key cannot update the already-installed app.

## Testing
No Android emulator or Appium test is used. Pull requests targeting `main` run the real APK build workflow. The release APK is uploaded only after the existing signing-certificate fingerprint check passes. Final installation and behavior checks are performed on the user's actual Android phone; a CI build alone is not described as a successful phone installation.

## GitHub agent status
See [docs/GITHUB_AGENT_GUIDE.md](docs/GITHUB_AGENT_GUIDE.md). Important: the current in-app chat core is not yet a full GitHub client. Do not claim that JARVIS can edit repositories or run Actions until those operations are implemented and verified.

## User-facing reporting
JARVIS should explain progress and failures in simple Persian, clearly separating completed actions from suggestions and unverified assumptions.
