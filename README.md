# RingLink S26

An experimental Android client for RingConn Gen 3, designed for Galaxy S26 Ultra on Android 17. This fork retains [RingLink](https://github.com/zazaulola/ringlink)'s offline approach. The new package is `uk.co.mattkneale.ringlink`.

**Start with [the handover guide](docs/S26.md).** Keep your Bluetooth pairing and RingConn account. Only one app should collect history. An acknowledged page may never be available to the other app. Standalone collection is disabled on install. Back up first and test in the daytime. This is pre-release software without a physical S26 Ultra or Gen 3 compatibility result.

[APK releases](https://github.com/anonymort/ringlink/releases) · [Device tests](docs/S26.md) · [History storage](docs/HISTORY.md) · [Local API](docs/BRIDGE.md)

## What changed

- Consent before connecting, an explicit pause and a handover back to RingConn. A protected window disconnects the ring, so live step and temperature coverage can gap.
- Adjustable daytime and overnight sleep protection, manual holds and previews of extra holds from locally selected rota events.
- A private Room archive for original pages and 30-second motion details. Separate time evidence and retry tracking. A clock marked verified is consistent with recent counters, not an independent guarantee of accuracy.
- Encrypted .rlb files for portable backups and rotation. Store the passphrase separately. The app can also import trusted older ZIPs. CSV remains plaintext.
- Per-app alert choices, bounded vibration patterns, worn and charging checks, connection diagnostics and battery measurements.
- Per-metric Health Connect consent, local-only retry, export preview, a Galaxy Watch profile and trend charts. Sleep periods are estimates. This client does not provide clinical diagnoses or measured sleep stages, blood pressure or continuous PPG.
- A signature-protected Android interface for a separate authorised companion. No network permission. Notification-only coexistence with the official app stays unavailable pending firmware trials.

## Building

Use JDK 21, Android platform 36 and build tools 35.0.0. Run `./gradlew :app:assembleDebug` for a separate test install. For a personal release, generate your own keystore outside git and follow [the local release checks](docs/S26.md#release-checks-without-actions). Do not give a third party your signing key.

## Credits

Based on [zazaulola/ringlink](https://github.com/zazaulola/ringlink). Protocol research by [OpenCircuit](https://github.com/perezjuanj/OpenCircuit) and [RingVibe](https://github.com/zazaulola/lsposed-ringconn-notification-vibrator). See [LICENSE](LICENSE), [NOTICE](NOTICE) and [protocol notes](docs/PROTOCOL.md). Independent of RingConn and Samsung.
