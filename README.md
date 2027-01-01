# Astrion HA Dashboard

An Android app that turns the Sanytron Astrion HA100 remote into a Home Assistant dashboard. It talks to Home Assistant directly over one WebSocket connection. Pages, cards and buttons are set in one JSON file.

## What it does

- Swipeable pages with cards for lights, scenes, climate, covers, media players, weather, a tappable floorplan, launcher buttons and Plex posters
- Maps the physical buttons to Home Assistant services, TV infrared codes or page jumps, with separate tap and hold actions
- Voice control through Home Assistant Assist
- Wakes when picked up, and sleeps when you hold Power
- Reports the remote's battery level to Home Assistant
- Runs as the home app and returns to the dashboard if the stock app opens

Keep the stock app installed. It runs the infrared blaster.

## Screenshots

These use demo data, not a real home. The pages are the ones in `dashboard.example.json`, with one light left out.

| Lights | Main | Media | Climate |
|---|---|---|---|
| <img src="docs/images/page-lights.png" alt="Lights page with brightness sliders and scene buttons" width="200"> | <img src="docs/images/page-main.png" alt="Main page with clock, weather, floorplan and two launcher tiles" width="200"> | <img src="docs/images/page-media.png" alt="Media page with two rows of Plex posters" width="200"> | <img src="docs/images/page-climate.png" alt="Climate page with thermostat controls" width="200"> |

## Changes since the last published version

Compared with the previous `main` branch (the v0.2.0 app plus later README and docs edits).

Added:

- Charging screen. Putting the remote on its base shows the battery level for 10 seconds, then the screen sleeps. Touching the screen or pressing a button cancels the sleep.
- Connection bar. A red bar appears after 5 seconds without a connection and says whether the problem is Wi-Fi, the Home Assistant login or reaching Home Assistant.
- `image`, `tile_aspect` and `icon_size` options for launcher buttons, and a built-in Relax picture.
- `preset_labels` option to rename climate presets on screen.
- `play_script` option to run your own Home Assistant script when a Plex poster is tapped. The script gets the exact movie or episode as `rating_key`. For a season or show, that is the next unwatched episode.

Changed:

- The app asks Home Assistant only for the entities your cards use, not every entity. If Home Assistant refuses, it falls back to all of them.
- Updates stop while the screen is off or another app is in front, and the cards refresh when the dashboard is shown again.
- Button presses made while disconnected are dropped. They no longer run later when the connection returns.
- Dead connections are found sooner. The app checks on wake, after each command and when Wi-Fi returns.
- After a rejected token, the app stops retrying in a loop. It tries again on wake or when Wi-Fi returns, at most once every 5 minutes.
- Voice shows an error right away if Home Assistant is not connected.
- Page buttons jump straight to the page with no slide animation.
- Page titles stay in place while the cards scroll.
- The app now asks for the network state permission, which the connection bar needs.
- Release builds are signed with your local Android debug key. The custom signing settings were removed.

Removed from the repo: the old setup and architecture guides, the recovery script, the photo and the wireless ADB instructions. They are still on the `main` branch.

## Build

You need JDK 17 and the Android SDK with platform 34.

1. Set `JAVA_HOME` to your JDK 17 folder and `ANDROID_HOME` to your Android SDK folder.
2. Run `./gradlew assembleRelease`, or `.\gradlew.bat assembleRelease` on Windows.

The APK is written to `app/build/outputs/apk/release/app-release.apk`. Use the release build. Debug builds are very slow on this remote.

## Set up

1. In Home Assistant, open your user profile, go to Security and create a long-lived access token.
2. Copy `dashboard.example.json` to `dashboard.json`. Put in your Home Assistant address, token and entity IDs. Replace every `YOUR_*` and `your_*` value.
3. Set the button codes for your TV. The example codes are for LG.

Card options are in [docs/CONFIG.md](docs/CONFIG.md), button codes in [docs/IR-CODES.md](docs/IR-CODES.md) and device notes in [docs/HARDWARE.md](docs/HARDWARE.md).

## Install

On the HA100 the USB-C port is inside the case. Turn on USB debugging on the remote, connect it, then run:

```
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell pm grant com.astrion.remote android.permission.READ_EXTERNAL_STORAGE
adb shell pm grant com.astrion.remote android.permission.WRITE_EXTERNAL_STORAGE
adb shell pm grant com.astrion.remote android.permission.RECORD_AUDIO
adb shell pm grant com.astrion.remote android.permission.WRITE_SECURE_SETTINGS
adb shell settings put secure enabled_accessibility_services com.astrion.remote/com.astrion.remote.input.KeyRescueService
adb shell settings put secure accessibility_enabled 1
adb shell cmd package set-home-activity com.astrion.remote/.MainActivity
adb shell dpm set-active-admin com.astrion.remote/.input.SleepAdminReceiver
adb shell mkdir -p /sdcard/astrion
adb push dashboard.json /sdcard/astrion/dashboard.json
adb shell am start -n com.astrion.remote/.MainActivity
```

- If a copy signed with a different key is installed, such as the v0.2.0 APK, uninstall it first.
- Run the two `settings` commands again after every install. Android turns the accessibility service off when the app is updated.
- To change the layout later, push `dashboard.json` again and reopen the app. No rebuild is needed.

## Security

`dashboard.json` holds your Home Assistant token in plain text. Do not commit it. If you put real details in `default_dashboard.json` before building, the APK contains them too, so do not share that APK.

## Credits and license

The idea of asking only for the entities in use came from [marcusadolfsson](https://github.com/marcusadolfsson/astrion-custom).

The Plex card was adapted from [baes-cloud/astrion-dashboard](https://github.com/baes-cloud/astrion-dashboard).

MIT. See [LICENSE](LICENSE). Not affiliated with Sanytron, Home Assistant or Plex.
