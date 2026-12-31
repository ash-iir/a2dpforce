# A2dpForce

**Keep music on your Bluetooth speaker/amp while Android Auto is projecting.**

When Android Auto connects it claims *all* media audio and routes it to the head
unit. If you have a Bluetooth DAC, DSP amp or headphones you would rather listen
through, there is no setting for it — Android exposes no per-app audio output
routing.

This Xposed/LSPosed module sends media audio to your Bluetooth sink instead,
while Android Auto keeps navigation guidance and the map on the head unit.

> **Sound familiar?** You connect your phone to your car with wireless Android
> Auto, open YouTube Music / Spotify / YouTube and press play — and the music
> comes out of the **car speakers** instead of your Bluetooth earbuds,
> headphones or speaker, with no setting anywhere to change it. Disconnecting
> Android Auto "fixes" it, at the cost of the dashboard you wanted. This is a
> very common Android Auto audio routing problem, and it is exactly what this
> module fixes: Android Auto keeps working on the head unit (map, navigation
> prompts, calls), while your music plays on the Bluetooth device *you* pick.

## Screenshots

Pick your output device in the app-drawer settings screen — the device you
select here is where media audio goes while Android Auto is connected.
(MAC addresses redacted.)

| Device picker | Device selected |
| --- | --- |
| ![A2dpForce device picker listing paired Bluetooth devices, with the active A2DP output marked](screenshots/device-picker.png) | ![A2dpForce with a Bluetooth headset selected as the output device while Android Auto is connected](screenshots/device-selected.png) |

Left: your paired devices, with the currently active A2DP output marked.
Right: headset selected — media audio now goes there instead of the car
speakers, while Android Auto stays connected to the head unit.

## Download

Grab the ready-made APK from the [Releases page](https://github.com/ash-iir/a2dpforce/releases)
(`a2dpforce.apk`, built by GitHub Actions — see `.github/workflows/build.yml`).
Every `v*` tag builds and publishes a new release with the APK attached; the
APK is also available as a workflow artifact on every build.

Install it, enable the module in LSPosed/Vector, scope it to your media apps
(YouTube Music, YouTube, Spotify, ...) plus System UI, then pick your device
in the app-drawer settings screen. Note: release APKs are signed with a
CI-generated debug certificate, so uninstall any other A2dpForce build first
if Android reports a signature mismatch.

The interesting part is *why the obvious approach fails*. If you have found forum
threads suggesting `AudioTrack.setPreferredDevice()`, they are wrong, and the
measurements below show why.

---

## Why `setPreferredDevice()` does not work

It returns `true` and the track still lands on `REMOTE_SUBMIX`.

`AudioPolicyManager::getDeviceForStrategy` (AOSP `android-9.0.0_r35:5074`) really
does honour explicit session routes — *"use it in priority over default routing
rules"* — but the track never reaches that code.

What actually intercepts it, from `dumpsys media.audio_policy`:

```
Audio Policy Mix 2:
  - mix type:    MIX_TYPE_PLAYERS
  - Route Flags: MIX_ROUTE_FLAG_LOOP_BACK
  - device type: AUDIO_DEVICE_OUT_REMOTE_SUBMIX
  - Criterion 0: Usage: AUDIO_USAGE_MEDIA
                 Rule:  RULE_MATCH_ATTRIBUTE_USAGE
```

Android Auto registers a **dynamic AudioPolicy mix** matching on audio **attribute
usage**, loop-backing anything tagged `USAGE_MEDIA` to `remote_submix`. That match
runs inside `getOutputForAttr`, *before* device selection — so no device
preference, on any Android version, can win.

## The fix

Stop matching the rule. Retag the track's usage from `USAGE_MEDIA` to
`USAGE_GAME`: AA's criterion no longer matches, the track falls through to
ordinary device routing, and `setPreferredDevice()` then pins it to the A2DP sink.
`USAGE_GAME` still maps to `STREAM_MUSIC`, so volume keys behave normally, and AA
keeps its own `remote_submix` path for navigation guidance.

Verified (Android 9, AA projecting, aptX sink at 44.1 kHz):

```
media track    usage=USAGE_GAME content=CONTENT_TYPE_MUSIC
AudioOut_3D    0x80   BLUETOOTH_A2DP  44100Hz  1 active   <- music -> amp
AudioOut_65    0x8000 REMOTE_SUBMIX   48000Hz             <- AA guidance
STREAM_MUSIC   Devices: bt_a2dp
```

Side benefit: the AA path runs at 48 kHz. Going direct to A2DP keeps 44.1 kHz end
to end and drops a sample-rate conversion.

### Known cost

A stock `USAGE_MEDIA` track ends up with `FLAG_DEEP_BUFFER` (`0x200`); a retagged
one shows `0x0`. That flag is derived by `AudioTrack` from the usage *after*
construction, so it cannot be carried across — `USAGE_GAME` and `USAGE_UNKNOWN`
both measured `0x0`. Likely immaterial over A2DP, which uses large buffers
regardless, but it is a real difference from stock playback.

## Tested on

Verified on **one** configuration: Samsung SM-G955F (Exynos), Android 9 / API 28,
stock firmware, Magisk + Vector, wireless Android Auto, aptX A2DP amplifier.

The mechanism is not device-specific — Android Auto's mix rule is the same
everywhere — but that is the only combination actually measured. Reports from
other devices and Android versions are welcome; behaviour on newer releases may
differ, particularly around dynamic audio policy handling.

## Requirements

- Rooted Android with **Magisk** + **LSPosed**, or
  [Vector](https://github.com/JingMatrix/Vector) (the maintained LSPosed successor)
- Android 9+ (developed and verified on Android 9 / API 28)
- A Bluetooth A2DP sink

There is no non-root path: the hook must run inside the media app's process, which
Shizuku's shell UID cannot do.

## Install

Take the APK from Releases, or build it, then:

```sh
adb install -r a2dpforce.apk
```

Enable it in LSPosed/Vector, add your media apps to its scope, and **reboot** —
the framework caches its module list at boot, so restarting the app is not enough.

## Build

```sh
./build.sh          # -> a2dpforce.apk
```

No Gradle: `aapt2` / `javac` / `d8` / `zipalign` / `apksigner` directly. The Xposed
API jar is fetched automatically. Override `ANDROID_SDK` or `JAVA_HOME` if your
paths differ.

## Configuration

### Choosing the output device (v1.7+)

Open **A2dpForce** from the app drawer. The device picker lists your paired
Bluetooth devices, those connected over A2DP, and the device currently
presented as the A2DP audio output. Tap the device media audio should go to
while Android Auto is connected — the choice is saved and picked up by the
hooked apps within a few seconds, no restart or reboot needed. The first
entry, **Automatic**, clears the choice and uses the first connected A2DP
output again.

How it works: the picker stores the chosen device's MAC/name in the module's
own storage; hooked processes read it cross-process through the module's
exported `SettingsProvider`. If Android Auto takes the A2DP slot for the
car, the periodic recovery reactivates your chosen device (in a process
holding `BLUETOOTH_CONNECT`, e.g. System UI).

Root/script users can override the picker with a system property (it takes
precedence):

```sh
adb shell su -c "setprop persist.a2dpforce.mac AA:BB:CC:DD:EE:FF"   # pin this device
adb shell su -c "setprop persist.a2dpforce.mac ''"                  # back to picker/automatic
```

### Other configuration

- `res/values/arrays.xml` — packages in `xposedscope`.

## Kill switch

Goes inert without uninstalling or opening the manager:

```sh
adb shell su -c "setprop persist.a2dpforce.disable 1"   # off
adb shell su -c "setprop persist.a2dpforce.disable 0"   # on
```

Effective within ~2s (sink cache TTL), no reboot or app restart, and survives
reboots via the `persist.` prefix. A failed property read fails *open*, so a broken
prop can never silently kill your audio.

## Behaviour notes

- **Gated on A2DP presence.** With no Bluetooth sink connected the module is fully
  inert — no retag, no pin, attributes untouched. Ordinary phone audio stays stock.
- **Scope may not be enforced** by Vector's legacy bridge — the module can load
  into apps outside its configured scope. Combined with the gate above, the effect
  is "when a Bluetooth sink is connected, media goes to it".
- If wired headphones and A2DP are both connected, A2DP wins.

## Verifying / troubleshooting

With AA connected and music playing:

```sh
adb shell dumpsys media.audio_flinger | grep -E "^Output thread|Output device:|are active"
```

Success is the active track sitting on the `BLUETOOTH_A2DP` thread rather than
`REMOTE_SUBMIX`.

If AA ever changes its mix criteria and the retag stops escaping it, the module
says so rather than quietly reverting to the head unit:

```
A2dpForce: WARNING routed to type=N not A2DP -- policy override,
           retag may no longer be escaping the AA mix
```

## Rollback

Disable the module, or `adb uninstall io.github.ash_iir.a2dpforce`. Nothing outside the
module is modified — no system files, no audio policy edits.

## License

MIT — see [LICENSE](LICENSE).

---

## Fork changes (v1.6, Android 17 / Vector-LSPosed)

Based on upstream `BadAccuracyID/a2dpforce`. Changes made for newer Android
(where Android Auto's policy mix captures **both** `USAGE_MEDIA` and
`USAGE_GAME`, so the original GAME retag no longer escapes):

- Retags `USAGE_MEDIA` -> `USAGE_ASSISTANCE_ACCESSIBILITY` instead (aliases to
  `STREAM_MUSIC`, captured by neither AA mix), then pins the track to the
  Bluetooth A2DP sink via `setPreferredDevice()`.
- Periodic automation (every 10s): re-pins the latest `AudioTrack` so playback
  reroutes live once a sink appears (no pause/resume needed), and attempts to
  make the target device the active A2DP device again via
  `BluetoothA2dp.setActiveDevice()` when AA has stolen the A2DP slot
  (effective in processes holding `BLUETOOTH_CONNECT`, e.g. SystemUI).
- Target device selection: pick a device in the A2dpForce settings screen
  (app drawer icon, v1.7+), or set system property `persist.a2dpforce.mac`
  as a root override. When neither is set the first A2DP output is used.
- Kill switch: `setprop persist.a2dpforce.disable 1`.

Suggested LSPosed/Vector scope: your media apps (YouTube Music, YouTube,
Spotify, ...) plus System UI for the active-device recovery.
Tested with Vector (LSPosed successor) on Android 17, wireless Android Auto
connected, media playing on a Bluetooth headset while navigation audio stays
on the car path.
