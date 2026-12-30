# Changelog

User-visible changes by released version, newest first. Intermediate test builds are folded into the next listed version. Current behavior is documented in the [user guide](https://bmartensen.github.io/my-audio/en/guide/) and the [wiki](.wiki/index.md).

## 0.14.1

- **Play** starts almost at once, also in long songs with amp models and cabinets, and a change while listening is heard within moments. My Audio computes the mix while it plays and finishes it in the background.
- **Record** says when it still prepares the mix.
- **New** on the home screen also imports a project.

## 0.14.0

- **Mix while listening:** mute, solo, volume, pan and effects of tracks and the master can be changed during playback. **Undo** and **Redo** work during playback, too.
- Track and master settings open with a **tap** on the card, as a sheet from the bottom on Android and at the right edge on Windows. Every change applies at once, with **Play**, **Solo** and **Undo** always in view. Metronome and project settings open the same way.
- **Add effect** opens the whole effect library inside the project, with search and audition. The effects you selected in the library are now your **favorites** and come first.
- **New track** offers an empty track or an audio file to import.
- Changes to tracks are calculated faster, because My Audio only processes the tracks that changed.

## 0.13.2

- Switching **Live** audition directly between effects in the library keeps the audio stream open and switches the effect seamlessly; rapid switching between effects, clip preview and **Live** no longer leaves the audio port blocked.
- Windows: the **Record** button on the home screen stays centered at the bottom.

## 0.13.0

- **Effect chain presets:** save any track or master effect chain under a name with **Save preset** and apply it to any track, the record track or the master with **Load preset**. Saved chains appear under **Effect chains** in the effect library to audition, rename or delete.
- Importing a ZIP of stems or dropping audio files removes a shared song prefix from the track names.
- Tapping **Record** right after stopping a take starts the next take as soon as saving finishes; track actions stay visibly disabled until then.

## 0.12.0

- **Setlists** take your songs on stage: **New → Setlist** on the home screen plays your projects in order, with their notes. Add projects, drag them into order, and the next song is ready when one ends.
- Android: band members can follow the notes on their own phones. Open the setlist for joining with the group icon; others choose **New → Join setlist** and see the current song's notes where you are. The phones connect directly, without internet, and keep nothing. While anyone follows, leaving and removing songs ask first.
- Android: **Settings → Your name** sets the name others see when you join a setlist.
- **New** on the home screen replaces **New project** and offers Project, Setlist and Join setlist.

## 0.11.7

- A stop you did not ask for keeps its message on screen until you tap it, so you notice it even while playing. A stop by the system now names that as its reason.
- Android: takes no longer stop when the audio input falls behind for a moment; the recording catches up without losing its timing.
- The waveform of a long take draws as lightly as that of a short one.
- My Audio keeps a small log of every start and stop on the device, to find out afterwards why a take stopped.

## 0.11.6

- **Record** without a prepared track starts with the default settings instead of the effects of the previous take.
- Deleting a take keeps monitoring off again if it was off before the take.
- Track volume reaches down to −60 dB.
- The **Master** has a **Volume** for playback and recording; shared mixes keep their level.
- Android: more reliable takes. Short interruptions by other apps no longer stop a take, the screen stays on while recording or playing, and a take only starts on the calibrated audio path and once the input runs in step, so it is never saved silent or shifted.
- An unexpected stop now names its reason in one short line.
- **Duplicate track** in the track settings adds a copy with the same recordings and settings below the original.

## 0.11.5

- The practice loop is gone: the **start marker** repeats a passage from the same spot. Tap a waveform to set it, tap the marker again to remove it.

## 0.11.4

- The share menu has shorter names: **Share OGG**, **Share MP3** and **SoundCraft**, each with a one-line description.

## 0.11.3

- **Mix as MP3** in the share menu: the same mix as **Share mix**, as an MP3 for any player and upload form.
- A project with effects from a newer version of My Audio says so at the top, before you open a track.
- Windows: an interface with two inputs offers **Input 1**, **Input 2** or **Input 1 and 2 mixed**, as on Android.
- The guide explains what to check when an interface passes only its first input to My Audio.

## 0.11.2

- **Back** in a project asks for confirmation once something can be undone, so a stray tap no longer discards the undo history.
- **Back** with the notes open closes the notes and stays in the project.
- **Undo** keeps its place in the top bar. **Redo** appears to its left, so tapping Undo twice in a row no longer hits Redo.
- A track is drawn from where it starts to where it ends, so a track that starts later, for example after an **Offset** or from a SoundCraft session, is visible at a glance.
- Windows: My Audio is available in the Microsoft Store.

## 0.11.0

- **Undo** and **Redo** in a project: every change can be reverted while the project is open, including a take, an import and a deleted track. Deleting a track or a recording, removing an effect and resetting a volume envelope therefore no longer ask for confirmation. On Windows also with **Ctrl+Z** and **Ctrl+Y**.
- **Start marker:** a tap on the stopped timeline sets where **Play** and **Record** begin, and Stop returns there. Takes can start later in the song.
- **Timing** in the track settings: move a track by an **Offset** in milliseconds, and enter the **Latency** of a take recorded without calibration or take the current measurement.
- Effect previews play on the output selected in the settings, and stop when the app goes to the background.
- Windows: dropping several ZIP or audio files imports all of them.
- Windows: a package for the Microsoft Store, with the same app and the same projects as the installer.

## 0.10.4

- Importing audio files and stems on Android is several times faster.
- Windows: a right-click on a track or the master opens its options, in addition to the long press.

## 0.10.3

- Amp models and cabinets: import Neural Amp Modeler profiles (.nam) and cabinet impulse responses (.wav) you downloaded, for example from TONE3000, also as ZIP. They work like every other effect, live and in the mix, with **Input**, **Output** and **Match level**.
- Project backups contain the amp models and cabinets they use.
- **SoundCraft session:** a fourth share option exports the project with tracks at their positions, levels, pan, volume envelope and effects for the desktop DAW SoundCraft. **Import project** opens such a session again, with every track at its position.
- Android's backup and transfer to a new phone include projects and the effect library; calibration stays on the device.

## 0.9.18

- The record track is optional: delete the empty track and add one again with **New track**, also in an empty project. **Record** works without a prepared track as well.
- Removing an effect and resetting a volume envelope ask for confirmation.
- **About** links the privacy policy.
- UI improvements in landscape, on the home screen and in the effect library.

## 0.9.8

- Record track: new tracks can be prepared with effects and settings before recording. “Delete recording?” on the last take keeps its settings for a retake. New tracks start muted and are unmuted when a take is saved; an empty record track shows “Empty”, or “Monitoring” when unmuted.
- Live effects: an unmuted empty record track monitors the microphone through its effects while recording. The effect library and track effect editors offer “Listen” and “Live” side by side, with with/without comparison. Recordings always stay dry. Loudspeaker and Bluetooth outputs warn before monitoring.
- Settings → Audio buffer: Automatic, Short or Long for calibration, recording and live monitoring; each choice is calibrated separately.
- Recording is possible without calibration; such takes are saved without latency compensation and marked “Recorded without calibration”.
- Projects move freely between app versions: fields written by a newer version are kept when saving, and effects only a newer version knows stay silent in their slot, marked “Requires a newer version”.
- Airwindows effects render identically every time.
- Track cards list their active effects in one line and show the volume envelope over the waveform. Each effect in a chain has a trash icon in its header.
- Shorter dialogs and notices; explanations moved to the new German/English user guide on GitHub Pages.

## 0.8.6

- Tapping an effect in the library unfolds its description and parameters; ▶ plays with these values and changes are heard in the running loop. Values are not stored.
- Track and master dialogs use the screen width, and expanded effect controls start at the left edge, giving sliders more room on phones.

## 0.8.5

- Source published under the MIT license; third-party notices and full license texts are in `licenses/` and in About → Open-source licenses.
- About and the effect library credit Google's Material Icons and Paul Walker's Airwin Consolidated alongside Airwindows.

## 0.8.4

- Android app with calibrated multitrack overdubbing over the built-in speaker and microphone, device selection, metronome with count-in, silent pre-roll and optional click/bleed cleanup.
- Windows app with the same project UI, import by dialog or drop, and mix, stem and backup export.
- Track volume, pan/balance, normalization, volume envelopes, solo/mute and a practice loop. Mono and stereo imports keep their channel count through mixing, playback and export.
- Ordered chains of up to six bypassable effects per track and on the master: My Audio EQ/compressor and reverb plus 478 Airwindows effects in a searchable library, with per-slot loudness matching and looping A/B previews.
- Stereo mix at −14 LUFS with limiter, background playback and recording, Ogg/Opus sharing, aligned WAV stems, project ZIP backup and import, including ZIPs of audio files as aligned tracks.
- Song notes with chord highlighting and teleprompter scrolling, guitar tuner, Android two-channel input selection and dB-scaled waveforms.
- About with version, contributors, contact, privacy and licenses.
