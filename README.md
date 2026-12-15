# PhonePilot Mobile

[![CI](https://github.com/axcel-blade/PhonePilot-Mobile/actions/workflows/ci.yml/badge.svg?branch=develop)](https://github.com/axcel-blade/PhonePilot-Mobile/actions/workflows/ci.yml)
[![Website](https://github.com/axcel-blade/PhonePilot-Mobile/actions/workflows/pages.yml/badge.svg)](https://axcel-blade.github.io/PhonePilot-Mobile/)
[![Latest release](https://img.shields.io/github/v/release/axcel-blade/PhonePilot-Mobile?display_name=tag&logo=github)](https://github.com/axcel-blade/PhonePilot-Mobile/releases/latest)
[![License: MIT](https://img.shields.io/badge/license-MIT-c4f82a)](LICENSE)
[![Android](https://img.shields.io/badge/Android-11%2B-3DDC84?logo=android&logoColor=white)](https://www.android.com/)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.5-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org/)
[![Jetpack Compose](https://img.shields.io/badge/UI-Jetpack%20Compose-4285F4?logo=jetpackcompose&logoColor=white)](https://developer.android.com/compose)
[![MCP](https://img.shields.io/badge/works%20with-MCP-555)](https://modelcontextprotocol.io)
[![No cloud](https://img.shields.io/badge/cloud-none-555)](SECURITY.md)

The Android app for [PhonePilot](https://github.com/axcel-blade/PhonePilot-Desktop). It connects your phone to your own
PC over USB, Wi-Fi or Bluetooth, so an AI client on that PC can see and control the phone.

See the [website](https://axcel-blade.github.io/PhonePilot-Mobile/) for an overview.

It needs Android 11 or newer. It is installed directly, not through Google Play.

## Install

Follow the [setup guide](https://github.com/axcel-blade/PhonePilot-Desktop/blob/main/docs/SETUP_GUIDE.md). To build the app yourself, see
[Develop](#develop).

## Set up

1. Open PhonePilot, tap **Set up**, and allow **Show notifications**.
2. Under **Phone control**, tap **Open settings**, then open PhonePilot in the list and turn it on.
   If Android says "Restricted setting": open App info, tap the three dots, choose _Allow restricted
   settings_, and try again.
3. Turn on only what else you want to use.
4. On the PC, open PhonePilot, go to **Phones** and press **Pair a phone**.
5. In the app, tap **Pair with a PC** and scan the code. Check the PC's name before you accept.

### Bluetooth

1. Pair the phone with the PC in the Bluetooth settings of both.
2. Connect by USB or Wi-Fi once, so the app learns where the PC is.
3. In **Set up**, allow **Bluetooth**. Android calls this permission "Nearby devices".

It is slower: screenshots are smaller, and only small files can be copied.

## Good to know

- **STOP** is in the notification and in the app. It blocks everything until you lift it in the app.
  It survives a restart.
- PhonePilot only connects while its notification is allowed.
- If you force-stop the app, Android also turns off phone control. Turn it on again in Set up.
- Reading the clipboard opens an invisible screen for a moment, because Android only lets the app in
  front read it. Android may show a message about it. Text marked as sensitive is refused.
- Many phones close background apps to save battery. Allow **Stay connected**, and check the phone's
  own battery settings if the connection keeps dropping.
- The PC cannot operate PhonePilot itself, so only you can pair, unpair or lift STOP.
- Unpairing on the phone deletes its key. The PC then lists the phone as offline until you press
  **Unpair** there.

## Updates

PhonePilot asks GitHub for a new release at most once a day and shows it on the home screen. Nothing is downloaded
until you tap **Update**, and Android asks you before it installs. You can turn this off under **Set up**. Version
1.0.0 cannot update itself yet, so install the next `.apk` by hand once.

## Develop

You need JDK 21 and the Android SDK (platform 37).

```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-21.0.10"
```

```powershell
.\gradlew.bat testDebugUnitTest lintDebug
```

`.\gradlew.bat installDebug` puts a test build on a phone with USB debugging. It is signed with another key
than the release, so Android does not replace one with the other: uninstall first.

`protocol/` holds copies of the schemas and test fixtures from PhonePilot-Desktop. Do not edit them
here: change them there and run `pnpm sync:mobile`.

### Website

The [website](https://axcel-blade.github.io/PhonePilot-Mobile/) is an [Astro](https://astro.build) project of its own in
`site`. With Node 22.23.4 or newer and pnpm, run `pnpm install` and `pnpm dev` there. Changes that reach `main` are
published automatically.

### Signed release

1. Once, create the signing key:

   ```powershell
   powershell -ExecutionPolicy Bypass -File scripts\create-signing-key.ps1
   ```

   It goes to `%USERPROFILE%\.phonepilot-signing`, outside this repository. **Back that folder up
   somewhere private.** Without it you cannot update the installed app, only replace it. Anyone who has
   it can make updates that your phone accepts.

2. Increase `versionCode` and `versionName` in `app/build.gradle.kts`.
3. Build:

   ```powershell
   .\gradlew.bat assembleRelease
   ```

The result is `app/build/outputs/apk/release/app-release.apk`. To publish it, name it `PhonePilot-<version>.apk` and
attach it to a release with the tag `v<version>`. The app only finds updates with exactly these names. Without a
higher `versionCode`, Android may refuse the update.

## Help and contributing

- [Get help](SUPPORT.md)
- [Contribute](CONTRIBUTING.md), following the [code of conduct](CODE_OF_CONDUCT.md)
- [Report a security problem](SECURITY.md#report-a-security-problem)
- [What changed](CHANGELOG.md)

Released under the [MIT License](LICENSE).

<a href="https://github.com/axcel-blade">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="site/public/axcel-blade-white.svg">
    <img src="site/public/axcel-blade-black.svg" width="190" alt="Developed by Axcel Blade">
  </picture>
</a>
