# Car display app

Android app for a car head unit: a dashboard drawn over the unit's dashcam app, with speed from GPS,
a map with live traffic and turn-by-turn guidance, the phone's music, a voice co-pilot, call
handling and a phone remote. It began because the browser on the head unit cannot see the USB
dashcam, so the web version in `../car/` cannot show a live picture.

## Build

Needs JDK 17+, Gradle 8.9+ and the Android SDK (platform 34, build-tools 34).

```
echo "sdk.dir=/path/to/android-sdk" > local.properties
gradle :app:assembleRelease
cp app/build/outputs/apk/release/app-release.apk ../car/app.apk
```

Without `CAR_KEYSTORE` and `CAR_KEYSTORE_PASS` set, the APK is signed with the local debug key.
An APK signed with a different key will not install over an existing one; uninstall the old app first.

## How it is used on the head unit

The head unit's dashcam is a vendor USB storage device, not a camera, so its picture cannot be read.
"ซ้อนบนแอปกล้อง" starts `OverlayService`, which draws over the dashcam app in one of two layouts:

- **Dashboard** covers the screen. Left column: time, date and a brightness key; the speed dial with
  the road name; the phone's music with its controls; the co-pilot key, the menu and a camera key.
  The right side is the map, top to bottom.
- **Camera** leaves the dashcam app filling the screen with a small strip (speed, co-pilot, back to
  the dashboard) and the optional lane band. The camera key and incoming calls switch to it.

The menu holds the colour theme, the co-pilot's voice, the over-speed tone, the road-name lookup,
the automatic road briefing, starting with the head unit, the phone remote, the lane band, and a
key that opens the head unit's own sound settings. Button faces are drawn in code by `IconView`.

## Map

`MapService` runs in its own process (`:map`) and shows `assets/map/index.html` in a web view laid
over the dashboard's map space; a failing web engine then cannot take the display down. The two
processes talk in small messages (`Messenger`). The page is written in ES5 for the head unit's old
web engine (Chrome 63) and draws with Leaflet.

- Tiles, live traffic, search and routing come from TomTom when a key is set; without one, or when
  the key is refused, Esri street tiles, Photon and OSRM stand in. Failed tiles are retried until
  the internet returns.
- Choosing a place shows a preview: the whole trip with up to three ways (time, distance, tolls),
  then go, add as a stop, or cancel. While guiding: a turn band, lane arrows where known, a trip
  card, stops, re-planning when off the route, speed cameras from OpenStreetMap, spoken turn
  instructions (`NavVoice`), and the trip is resumed after the engine has been off.
- Home, work, favourites and recent places are kept by the page through the app (`Host.load/save`).
- The page reports the place by name and the state of the trip, which is passed to the co-pilot.

## Phone remote

`PhoneAsk` serves a remote-control page on the hotspot network (port 8766), opened by a QR code
shown from the menu: music keys and volume, a destination or stop (typed, or a link shared from a
maps app, read by `PlaceLink`), and questions for the co-pilot. A four-digit code guards it.

## Updating

`Updater` reads `../car/version.txt` and downloads `../car/app.apk?v=<build>`, then opens the
installer. Publish both files together: the APK and the build number it carries.

## Voice co-pilot

"ถาม AI" on the floating card records a spoken question, and the answer is read back.

- `Recorder` captures the question from the head unit's microphone and stops when the speaker goes quiet
- `Speech` turns Thai speech into text and the answer into speech through the OpenAI audio API
- `ClaudeClient` asks Claude (`claude-opus-5-5`) through the Messages API with the car's live readings, and
  runs the tool loop: web search on Anthropic's side, plus `nearby_places`, `look_at_road`,
  `set_speed_limit`, `set_path_overlay` and `media_control` in the app
- `ScreenGrab` takes one frame of the screen for `look_at_road`, after the driver allows screen capture
- `Assistant` ties these together and keeps running totals of requests and tokens

Keys are typed or pasted under "ตั้งค่า AI" and stored in the app's private preferences on the head
unit. They are never in this repository or in the APK. Speech, the screen frame and the car's position
are sent to Anthropic and OpenAI only when a question is asked, or when the optional automatic road
briefing is on.

`ClaudeClient` uses plain HTTPS rather than the Anthropic Java SDK so that the same code can be run
on the desktop JVM against a scripted server and behave identically on Android 8.1.

## On-screen reports

"ข้อมูล USB" lists every USB device the app can see and whether each is a standard (UVC) camera.
"เพลงบลูทูธ" shows what each music source reported, the Bluetooth link state and the Bluetooth or
music packages installed. A crash is saved and shown at the next start.

## Asking the co-pilot for directions

Asked to go somewhere, the co-pilot lays the route choices out on the map first, says what they are, and starts guiding once the driver picks one. Saying "go now" (ไปเลย) skips the choices.
