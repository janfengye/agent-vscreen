# ADR-008: Privileged-Process Ownership of Dual-Record `PLAY_AUDIO` Muting

- **Status**: Accepted
- **Scope**: `core/PlayAudio.kt`, `core/SilentRoute.kt`, `core/VScreenMute.kt`, `core/VScreenDisplayService.kt`, `core/ExecAllowlist.kt`

## Context
Background apps launched on the virtual display play audio through the phone speaker while the user is using the main screen. However, if the app process is killed or crashes while an app is muted, audio can stay permanently muted. Moreover, Android's `appops` stores `PLAY_AUDIO` separately at both the package level and the UID level, and muting via `sh -c` with unvalidated package strings introduces command-injection risk.

## Decision
1. **Privileged Service Owns Mute State (`VScreenDisplayService.Sound`)**: The longer-lived privileged service tracks which packages it muted, persists the list safely (with `Os.lstat` symlink checks and `PackageNames.isValid` filtering on `/data/local/tmp/agent-vscreen-muted.json`), and automatically restores audio on screen release, app death, or service `DESTROY_CODE`.
2. **Main-Screen Foreground Protection**: Apps currently in the foreground on the main screen (`display 0`), Agent-VScreen itself, protected system apps, and user-allowlisted apps (`sound plays <app> on`) are never muted.
3. **Dual-Record Package + UID Verification (`PlayAudio`)**: Both muting and restoring apply to package AND UID `PLAY_AUDIO` records; an app is considered restored only when both records read back `allow`.
4. **Zero `sh -c` Execution**: All `cmd appops get/set` invocations are constructed as validated direct argv arrays (`PlayAudio.silenceArgvs`, `giveBackArgvs`, `readArgv`) vetted by `PackageNames.isValid` and `ExecAllowlist`.
5. **A Route Where the App-Op Is Not Kept (`SilentRoute`, 2.1.1-beta8, #154)**: OriginOS and some ColorOS builds accept `cmd appops set`, report success and store nothing. When the read-back shows that, the service registers an `AudioPolicy` whose single mix matches the app's UID with `ROUTE_FLAG_LOOP_BACK` and without `RENDER`: its sound goes to a loopback nobody reads. It needs `MODIFY_AUDIO_ROUTING`, which the shell has from Android 13 on, and an app UID that no other package shares. The route is made under the service's own identity, not the calling app's, and as root it records in the shell's name: the audio server believes whom root names and refuses an app UID paired with the shell's package. The loopback exists only while it is recorded, and recording holds a wake lock in the audio server; for apps muted by hand it therefore records only while the app has a player at work and for 30 s after. Rejected: attenuating every player through `PlayerProxy` (new players have to be caught one by one, and native players may ignore it).
6. **Muted While It Opens (2.1.1-beta8)**: An app used to be muted once its picture had settled, after its first sound. `VScreenMute.opening` now asks the service while the app is being started, beside the start and without waiting for it. The service holds such an app for up to 20 s although it is on none of its screens yet, then treats it like any other.

## Consequences
- A routed mute leaves nothing behind: it ends with the service process, whatever ended it. For the same reason a mute by hand holds only while the service runs; the app asks for it again when a new service process answers.
- Eliminates lingering muted apps after crashes/force-stops and closes the UID 2000→0 shell command-injection surface.
