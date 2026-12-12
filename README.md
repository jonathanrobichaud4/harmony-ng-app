# harmony-ng-app

The Android, iPhone/iPad and desktop apps of [Melodious](https://github.com/schlambos/harmony-hub-control),
with support for Logitech Harmony Hubs running the [Harmony-NG](https://github.com/iranl/harmony-ng) firmware.

## Where this comes from

`Android/`, `ios/` and `desktop/` are copied from schlambos/harmony-hub-control at commit
`7001970`. Those folders are Melodious code under the MIT License (Melodious' LICENSE, section 2);
none of them existed in the all-rights-reserved upstream code it builds on. The Android tests also read
three Melodious test fixtures, kept at their original paths under `tools/`. Nothing else from
that repository is included here: not the hub software (`payload/`), not the root tool (`tools/hub-root/`).

## Building

- **Android:** `cd Android && ./gradlew :app:assembleDebug` (JDK 17, Android SDK 36).
- **iOS:** open `ios/Melodious/Melodious.xcodeproj` in Xcode.
- **Desktop:** the desktop app packages the Melodious web app and the hub Setup Wizard from the rest of
  the Melodious repository, so it only builds inside a Melodious checkout: copy `desktop/` over that
  checkout's `desktop/`.

How the apps work with Harmony-NG is in [docs/HARMONY_NG.md](docs/HARMONY_NG.md).
