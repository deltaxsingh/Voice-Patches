# Google Voice patches for Morphe

Use Google Voice without Google Play Services sign-in problems, and as the default phone app.

## Add to Morphe Manager

Add this patch source: `https://github.com/deltaxsingh/Voice-Patches`

## Patches

| Patch | What it does |
| --- | --- |
| **GmsCore support** | Uses MicroG RE (install it from Morphe Manager) instead of Google Play Services, so the re-signed app can sign in and get push messages. Installs as `app.morphe.googlevoice`, next to the original. |
| **Incoming call fix** | Makes incoming calls ring. MicroG can't wake the app for calls like Play Services does, so the app briefly shows an invisible overlay when a call arrives. Asks once for "Appear on top". |
| **MicroG keep-alive** | Uses Shizuku (when running and authorized) to apply OS-level Doze, background, wakelock, and standby-bucket exemptions to MicroG RE and Voice, disable Android's cached app freezer / Xiaomi HyperOS Greezer throttling, and periodically nudge MicroG RE's Cloud Messaging (`McsService`) so incoming call notifications stay alive. Configurable `heartbeatIntervalMinutes` (default `3`) and `applyFreezerTweaks` (default `true`). |
| **Default phone app** | Lets Voice be picked in Settings > Apps > Default apps > Phone app. Tapping a phone number opens Voice; carrier calls get a basic in-call screen; 911 and other emergency numbers bypass the default-dialer loop and place the call directly via `TelecomManager.placeCall()`, falling back to Shizuku `CALL_PRIVILEGED`, guarded 5× power-button Emergency SOS (only for real emergency numbers when enabled), or the preloaded stock Phone/Emergency dialer. Includes an optional `testEmergencyNumber` patch option for safe testing without ADB. |
| **Call recording** | Records every incoming and outgoing call, both sides, to `Recordings/Voice calls/` as .m4a, named with the contact/number, time and direction. Works for calls over Wi-Fi or mobile data (Voice settings > Calls > Making and receiving calls > Prefer Wi-Fi and mobile data); calls Voice sends through the carrier can't be recorded. |
| **Debug log** (off by default) | Saves the app's log and every push it receives to `Downloads/morphe-voice-logcat-<time>.txt`. |

Tested with Google Voice `2026.11.01.1014278023` and `2026.11.29.1036548152` (APKM from APKMirror) on a Galaxy S25, Android 17.

## After installing

1. In MicroG settings, turn on Cloud Messaging.
2. Open Voice, sign in, and allow "Appear on top" and Phone (`CALL_PHONE`) permission when asked (Phone permission lets direct 911 placement work without delay).
3. *(Optional, recommended on Xiaomi HyperOS)* Start Shizuku and approve the Shizuku prompt when Voice launches — this enables both the MicroG Cloud Messaging keep-alive watchdog and the Shizuku 911 backup. Also shorten MicroG RE's Cloud Messaging heartbeat (MicroG Settings > Cloud Messaging > ⋮ > Advanced) to 60–120 seconds.
4. Set battery to Unrestricted for Voice and for MicroG.

## Safely testing the 911 override

Do **not** test with real `911`. You can test safely in either of two ways:
- **Without ADB:** Set the optional **Test emergency number** option on the **Default phone app** patch in Morphe Manager to a safe non-emergency number (for example, your own secondary line). The 5× power-button Emergency SOS fallback is strictly disabled for custom test numbers.
- **With ADB:** Register a temporary test emergency number via `adb shell cmd phone emergency-number-test-mode -a <number>` (and clear it afterwards with `adb shell cmd phone emergency-number-test-mode -c`).
