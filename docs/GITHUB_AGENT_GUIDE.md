# JARVIS GitHub work guide

## Current truth about the app

The current `JarvisAgentCore.kt` sends chat requests to a user-configured OpenAI-compatible endpoint. It does **not** itself implement GitHub repository access, file edits, commits, pull requests, Actions dispatch, artifact download, or APK installation. Never tell the user that those operations happened unless an implemented tool or backend returned a verifiable success result.

The Android app's source is currently assembled by `.github/workflows/build.yml` from `JARVIS_v1.3_LocalAI_GitHub.zip` plus overlay files at the repository root. The archive is a base template, not proof that the shipped app is version 1.3. The workflow currently sets Android versionCode 179 and versionName 1.7.9, and refuses release output unless the configured signing certificate matches the saved SHA-256 fingerprint. Do not remove that check or generate a new signing key for an update.

## Required GitHub agent architecture

A real in-app GitHub agent requires all of these pieces before it can claim to operate GitHub:

1. A dedicated GitHub API client using HTTPS and the minimum required repository permissions.
2. A secure credential entry/storage flow. Never embed a personal access token in source, resources, logs, prompts, or an APK. Prefer a small backend that stores credentials as server-side secrets; if direct user tokens are used, explain the exposure risks and never print them.
3. Explicit repository selection and branch selection. Read before writing; show a diff and request confirmation before destructive or release-affecting changes.
4. Implemented operations: read repository/file, create a working branch, create/update files using the current blob SHA, create commits/PRs, dispatch or inspect Actions, fetch logs, and download artifacts. Each operation must report its actual GitHub response.
5. A build pipeline that builds debug/release, verifies the release signature against the pinned fingerprint, and uploads artifacts only on success. Pull requests targeting `main` must run this build before merge.
6. Final installation and behavior verification must be performed on the user's actual Android phone. Do not use an emulator or claim a CI build proves installation on the phone.

Do not attempt to turn free-form model text into arbitrary shell commands. Use typed, allow-listed operations and validate repository, path, branch, URL, and artifact identifiers. Never expose token values in exceptions or logs.

## Beginner-friendly Persian status messages

Every user-visible operation report must answer these questions in plain Persian:

- چه کاری خواستم انجام بدهم؟
- چه کاری واقعاً انجام شد؟
- نتیجه چه بود؟ (موفق / ناموفق / متوقف‌شده / نیازمند تأیید)
- اگر ناموفق بود، علت ساده و قدم بعدی چیست؟
- آیا فایل یا APK جدید واقعاً ساخته شده؟ لینک/شناسه اجرای GitHub چیست؟

Explain technical words once in everyday language. Example: “Commit یعنی ثبت یک بسته تغییرات در تاریخچه پروژه.” Never overwhelm the user with raw stack traces; attach a short summary and keep detailed logs available separately.

## Safe self-repair rules

- Preserve existing features unless a change is necessary and explained.
- Never edit the default branch directly during diagnosis; use a repair branch and pull request.
- Back up/read the original file and verify its current SHA before replacing it.
- Run available static checks and Gradle build. Do not run Android emulator or Appium tests; reserve final installation checks for the user's physical phone.
- If any test fails, do not publish or label the APK as ready.
- Preserve the existing applicationId, version progression, signing keystore, alias, and pinned signing fingerprint.
- A successful workflow upload is not proof the APK installs over the user's current app. Verify signature compatibility and versionCode first.

## Physical-device verification

A successful CI build proves only that GitHub Actions produced an APK and that the release certificate matched the pinned fingerprint. It does not prove installation or runtime behavior on the user's Xiaomi phone. Report these as separate stages. Do not claim phone installation, chat, microphone, audio, wake-word, settings, or scrolling checks passed until the user performs or supplies results from those checks.
