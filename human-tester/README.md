# JARVIS HUMAN TESTER 0.1
Independent Android APK smoke-testing lab.

## Run
1. Open repository Actions and select **JARVIS HUMAN TESTER**.
2. Select **Run workflow**.
3. Enter a direct HTTPS URL that downloads APK bytes (not a webpage/Drive preview).
4. Wait for the Android 15 emulator job to finish.
5. Download the `jarvis-human-test-results` artifact.

The workflow installs the APK into Android Emulator API 35, launches it through Appium, captures the initial UI, explores up to ten visible clickable controls, attempts text entry in the first visible EditText, and saves screenshots, UI hierarchy, Logcat, and JSON report.

## Safety
- APK URL is supplied manually; workflow does not modify source or publish builds.
- Use only APKs you own or are authorized to test.
- Avoid private signed URLs containing long-lived credentials.
- Artifacts include app binaries and logs; keep them private.

## Limitations
This is an automated smoke-test harness, not a fully autonomous human-level agent. Generic button exploration can trigger navigation or actions and is not a substitute for curated scenarios. Emulator audio is not representative of a physical phone. Audio, speech recognition quality, semantic correctness, and full conversational flows require dedicated fixtures and later iterations.
