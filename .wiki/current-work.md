# Current work

The current state of the app and the repository. Open work is in [GitHub Issues](https://github.com/bmartensen/my-audio/issues), version history in the [changelog](../CHANGELOG.md), checksums in each [GitHub release](https://github.com/bmartensen/my-audio/releases).

## Release

**My Audio 0.11.6 / versionCode 45** for Android and Windows, tag `v0.11.6` on `main`. Milestone [0.11.x](https://github.com/bmartensen/my-audio/milestone/2) sharpens the direct recording workflow: undo/redo instead of confirmations, a start marker for Play and Record, per-track latency and offset by value, reliable takes and finer levels.

- Android: signed APK on the GitHub release, no `INTERNET` permission.
- Windows: the [Microsoft Store](microsoft-store.md) listing [9N3X8S3HC311](https://apps.microsoft.com/detail/9N3X8S3HC311) (MSIX, signed by Microsoft) and the unsigned MSI on the GitHub release, which also carries the source of the bundled Temurin 21.0.13 runtime. Both share the projects in *Documents/My Audio*.
- Pages links the APK of the release and the Store for Windows; martensening.com links the stable Pages address `/download/android/` and the Store ([Pages and releases](site-publication.md)).

0.11.6 makes takes reliable on Android (start check of the input, calibrated stream path, backlog guard, performance hints, screen on during transport, only lasting focus loss stops, every unrequested stop names its reason; [#55](https://github.com/bmartensen/my-audio/issues/55), [#56](https://github.com/bmartensen/my-audio/issues/56), [#61](https://github.com/bmartensen/my-audio/issues/61)), records without a prepared track from the defaults ([#52](https://github.com/bmartensen/my-audio/issues/52)), restores the Mute state when a take is deleted ([#51](https://github.com/bmartensen/my-audio/issues/51)), scales volume sliders in dB down to −60 dB ([#53](https://github.com/bmartensen/my-audio/issues/53)), adds a master playback volume ([#54](https://github.com/bmartensen/my-audio/issues/54)) and track duplication ([#59](https://github.com/bmartensen/my-audio/issues/59)). 0.11.5 replaced the practice loop with the removable start marker. 0.11.4 shortens the share menu labels (Share OGG, Share MP3, SoundCraft). 0.11.3 added the mix as MP3 (LAME, [#42](https://github.com/bmartensen/my-audio/issues/42)), the input channel choice on Windows ([#16](https://github.com/bmartensen/my-audio/issues/16)), a project hint for effects of newer versions ([#3](https://github.com/bmartensen/my-audio/issues/3)) and the stable download address ([#43](https://github.com/bmartensen/my-audio/issues/43)). 0.11.2 brought the confirmation before closing a project with undo history, Back closing the notes first, Redo left of Undo and track spans.

## Implemented state

The shared Kotlin/Compose module owns the project model, UI and session logic. C++ shares offline mixing and effects; Oboe and miniaudio provide Android and Windows transport. The app supports calibrated overdubbing, mono capture with input selection for two-channel interfaces on Android and Windows, stereo import, non-destructive effects, six-slot track/master chains, 478 Airwindows effects, amp models (NAM A1/A2) and cabinet IRs, loudness matching and A/B previews. The effect library lets each effect be auditioned with adjustable, unsaved parameters. Live monitoring runs a track chain in real time while recording and as Live audition in the library and track editors; takes stay dry. A global audio buffer setting applies to calibration, takes and live monitoring. Every project change can be undone while the project is open; Play and Record start at a start marker; each track has a latency and an offset by value. Tracks can be duplicated with their audio; track and master volumes are dB sliders, and the master volume sets the playback level without changing shared mixes. A take opens its streams on the calibrated path and starts only after a short silent check of its input, so it is never saved silent or shifted ([reliable takes](app-requirements.md#record-track-and-live-effects)). Projects keep fields and effects of newer app versions when saved. Notes, tuner, envelopes, Opus and MP3 sharing, project backups and SoundCraft session exchange complete the current scope. See [requirements](app-requirements.md) and [modeling](modeling.md).

`build.ps1` builds Android, Windows (MSI) and the Store package (`-Target WindowsStore`), checks prerequisites read-only and installs missing tools only on request. Debug APKs and unsigned MSIs need no publisher credentials; release signing accepts developer-owned keys. The debug build is the separate app `com.martensening.my_audio_debug` („My Audio (Debug)“) with its own data, so it installs next to the release; only it contains the adb test commands (`state`, `record`, `stop`, `live`, `new-track`, `delete-take`) and logs each take's stream path, input backlog and dropouts. See [development](development.md#device-checks).

Original work is MIT-licensed. The MP3 encoder LAME (LGPL) is vendored unmodified with its complete source and built as its own shared library. [`licenses/`](../licenses/README.md) holds the third-party inventory, full license texts with source hashes, resolved runtime coordinates and the reference Java runtime's module notices. About shows the project license, the inventory and all texts.

## Verification

Automated tests are the verification ([development](development.md#build-and-test)); deviations noticed in use become issues.

- Shared desktop tests (JVM, two gated SoundCraft tests skip without their environment), Android JVM tests and Android lint run with `gradlew`. They cover the project format and version exchange with the verbatim 0.8.5/0.8.6 readers, history, timing, start-marker takes and the MP3 encoder through the desktop native library, import and SoundCraft exchange.
- Native tests (`tools/native_tests.ps1`) run on an Android device or emulator: bleed removal, volume envelope, stream warm-up, master tone, stereo mix, live chain and amp/cabinet.
- Recording reliability is checked on a real phone and interface with the debug app: a script drives long takes, back-to-back bursts and live monitoring through the test commands, and measures each take's real latency from the playback bleed in the take against its reference, flat (silent) runs and jumps. The script is not part of the repository; the approach is described in [development](development.md#device-checks).
- Releases pass the [publication audit](publication-checks.md) (`prepare_public_repo.py` and Gitleaks) and `check_site_downloads.ps1 -RequireGitHubRelease`.

## Known limits

- The round trip of a take varies by about ±1 ms between stream openings (in steps of half a burst), within the calibration's tolerance; keeping the streams open would remove it ([#62](https://github.com/bmartensen/my-audio/issues/62)).
- Right after a take stops, the app saves it and renders the mix again (about 3 s for a 3-minute project); taps on Record or a track action during that time are dropped ([#60](https://github.com/bmartensen/my-audio/issues/60)).
- `native_tests.ps1` lists neither NAM nor a response file, so `stereo_mix_test` and `live_chain_test`, which link the Airwindows catalogue and `AmpCabinet.cpp` with NAM, fail on Windows at the command-line limit or at linking; they build through a response file with NAM added.
- The Store package fails only the optional blocked-executables test of the App Certification Kit (`cmd`/`reg` strings in JARs, `CreateProcess` in the Java runtime), which matters only for Windows S mode.
- SoundCraft approximates My Audio's EQ, compressor and reverb, so a bounced session is about 1.7 dB quieter than My Audio's −14 LUFS mix.
- Guide screenshots date from 0.9.18 and 0.10.4; the calibration image is an earlier capture.
- Pages is checked with a local Liquid/Markdown approximation, not a Jekyll build.
