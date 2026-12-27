# MaxCloner launch reliability pilot

## Scope and status
A source-code pilot based on the `maxcloner` branch (4.1.0). It is not a verified 4.1.1 update and does not replace existing installations. No Mochi implementation or UI has been copied. The objective is ordinary manual multi-profile use with permitted accounts, keeping app data separate and avoiding false reports of launch success. No automated scrolling, engagement, account creation, device-identity changes, or access-control bypass is added.

The original launch failure was a missing host proxy provider response followed by dereferencing a null Bundle. The source declares all 50 proxy providers. The reason the Android runtime could not obtain a declared provider must still be established on the affected device. This pilot adds controlled failure handling and diagnostics, a host-only init call, PID acknowledgement, profile-specific process registry cleanup, and a separate resumed-activity marker. Virtual spaces are not equivalent to independent OS-user security boundaries; a process-index test is not a data-isolation test.

## Build
Use a JDK 21, Android SDK 35 and stable NDK 29.0.14206865 for the pilot (normal release retains the original NDK pin). Run:
```sh
sh tools/tests/run-profile-index-test.sh
./gradlew :app:assembleDebug -PmaxclonerPilot --no-daemon
```
The opt-in debug variant is `com.maxcloner.app.pilot`, for a fresh install only. Never uninstall another installation to force a signing-key match. Build output is not evidence that a third-party app works.

## Real-device acceptance matrix (all pending)
Run the same manual checks in Mochi and the pilot on the same Android 14 device, with the same installed third-party app version and permitted test accounts. Use first two profiles before expanding. Record the exact versions, OS build, profile count, success/total, launch latency, whether a window is visibly usable, and any failures. Do not capture credentials or messages.

| Check | Proposed acceptance criterion |
|---|---|
| Clean launch | 10/10 manual launches for each of two profiles; actual visible usable screen, not just request acceptance |
| Login | Both authorized test accounts sign in manually; if server prompts security verification, complete or report it normally |
| Separation | Profile A and B show their own accounts; signing out A does not sign out B; use a benign local test app to check independent data first |
| Manual playback | In each profile watch and manually scroll Reels for 5 minutes; no black screen, crash or response loss |
| Switching | Switch A/B 20 times; each remains in its own session and can resume playback |
| Concurrent windows | Try supported Android multi-window mode for A/B, report if the device or app restricts simultaneous playback; do not count background sessions as live windows |
| Persistence | Close and reopen both; reboot once and verify both logins persist; never clear storage to pass a test |
| Failure recovery | Stop one test profile and reopen; the other stays signed in; report process death and retry status |
| Expansion | Only if two profiles pass, repeat at 3 and 5; report maximum sustainable count rather than promise unlimited sessions |
| Benchmark | Compare measured median launch latency, crashes and session retention with Mochi. Pass/fail each criterion separately |

Collect narrow diagnostics after manual testing:
```sh
python3 tools/tests/collect-launch-evidence.py
```
`MC_LAUNCH_ACCEPTED` is a request acknowledgement. `MC_PROCESS_READY` indicates a live initialization handshake. `MC_ACTIVITY_RESUMED` confirms a tracked activity reached resume, not successful login nor playback. `MC_PROVIDER_NO_REPLY` and related markers indicate failures. The exporter excludes all non-allowlisted log text. Inspect any report before sharing.

Do not mark device acceptance complete unless the device results exist. No APK release or existing app migration is authorized by this pilot branch.
