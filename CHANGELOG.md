# Changelog

All notable changes to Foreground 2.0. Versions follow `versionName` in `app/build.gradle.kts`.

## [1.2.0] — 2026-12-05

### Fixed

- A swipe-home gesture started and then cancelled during the breath no longer drops the breath. Front-app detection
  now tracks which activities are resumed and waits for the old app to pause before another one counts as in front.

### Added

- A safety net that starts the breath if a watched app is ever in front without a window, a lock or a breath.

### Changed

- The allowed window now runs on the clock across app switches: coming back inside the window opens the app with no
  breath, and the usage pill shows the time left. When it ends with the app in front, the breath appears on the
  spot; otherwise the next entry gets it.

### Known issues

- Opening a watched app right after unlocking the phone may skip the breath on some devices; under investigation.

## [1.1.0] — 2026-11-21

### Added

- **Watch modes.** Each watched app has its own window after the breath: **Mindful · 10 min**, **Focused · 5 min**
  or **Strict · 1 min**. Switching an app on asks for its mode; the chip next to each watched app on Home changes it.
  The usage pill counts down the app's own window.
- **Loosening is slow.** A looser mode, or unwatching an app, first takes a 5-minute countdown that has to be sat
  through on screen; leaving the screen cancels it. Tightening applies at once. A locked app can't be loosened or
  unwatched.

### Changed

- A mode change applies from the next window, never to one that's running.
- Apps watched before this version are Mindful, the 10-minute window they had. Watched apps, locks and history are
  kept by a database migration.

## [1.0.4] — 2026-10-24

### Fixed

- The home-screen widgets stopped updating after an app update and kept showing old numbers. Refreshes now find
  the placed widgets directly from Android instead of a record that went stale when a release build renamed the
  widget classes.

## [1.0.3] — 2026-10-24

### Added

- **Usage pill.** During the 10-minute window, a pill at the top right shows the time left and today's use of the app,
  e.g. `7:42 · 1h 12m`, updating every second. It stays in the same place in portrait, landscape and fullscreen video,
  and taps go through it to the app.

## [1.0.2] — 2026-10-24

### Added

- **Lock from Home.** Tap a watched app on the Home screen to lock it in the same picker as the overlay. A locked app
  shows its time left and unlock time instead.

### Changed

- A lock started from Home takes effect immediately and overrides an active 10-minute window: the next open shows the
  lock screen.

## [1.0.1] — 2026-10-16

### Fixed

- The release build crashed on launch. R8 renamed an enum that type-safe navigation looks up by name.

## 1.0.0 — 2026-10-16

First release.

- Breath gate: a 60-second breathing pause each time a watched app is opened, then *Block this app?*
- **No** gives a 10-minute window, after which the breath returns. **Yes** opens a duration picker (days, hours,
  minutes; up to 30 days); a lock can't be cancelled or shortened.
- **Lock it now** on the breath screen, with **Back to breath** that keeps the breath's remaining time.
- Lock screen with a live countdown and a **Go home** button. Locks are per app and survive reboots.
- Media is paused and muted while an overlay shows, and never resumed.
- Watched-apps picker with search; Home with locks, permission status and one-tap fixes.
- Onboarding for Usage access, overlay, notifications and battery, plus autostart guidance for Infinix XOS.
- Stats: unlocks and screen time with weekly history, a stacked chart of the week's top apps, per-day app lists and
  an hourly unlocks chart. Each finished day is saved on the device.
- Unlocks and Screen time home-screen widgets.
- Detection survives reboots and app updates, and alerts when a required permission is revoked.
- Release signing from `keystore.properties`; the APK is named `foreground2-<version>.apk`.

[1.2.0]: https://github.com/Aladin-03/forground2.0/compare/v1.1.0...v1.2.0
[1.1.0]: https://github.com/Aladin-03/forground2.0/compare/v1.0.4...v1.1.0
[1.0.4]: https://github.com/Aladin-03/forground2.0/compare/v1.0.3...v1.0.4
[1.0.3]: https://github.com/Aladin-03/forground2.0/compare/v1.0.2...v1.0.3
[1.0.2]: https://github.com/Aladin-03/forground2.0/compare/v1.0.1...v1.0.2
[1.0.1]: https://github.com/Aladin-03/forground2.0/releases/tag/v1.0.1
