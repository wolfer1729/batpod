# Batpod

Batpod makes the Royal Enfield **Tripper Pod** (the small round navigation pod) show a **compass**,
an arrow to north or to home, or **Google Maps turn-by-turn directions**, instead of its clock. It's an
**Android app** that talks to the Pod over Bluetooth.

**Download:** [batpod.apk](https://github.com/wolfer1729/batpod/releases/latest/download/batpod.apk)
(Android 8 or newer)

> Hobby project, not made by or connected to Royal Enfield. Set it up while stopped. The Bluetooth
> protocol comes from the open-source [wazetripper](https://github.com/jnsdias/wazetripper) project
> (Apache-2.0), which tested it on a Meteor 350.

## What it can and cannot do

- **Compass:** the Pod draws its own 8-point compass (N, NE, E, SE, S, SW, W, NW). The app tells it
  which direction to show, using the GPS course while you ride and the phone's compass when you stop.
- **Time:** the Pod's compass screen normally has no clock. Choose one of these in Settings:
  - **Time under compass, try 1 / try 2:** untested ways of asking the Pod to print the time under
    the compass. Try each one. If no time appears, the Pod doesn't support it.
  - **Swap to clock every minute:** shows the compass for 50 s, then the Pod's own clock for about 10 s.
    To get its clock back, the Pod has to drop the Bluetooth link and reconnect, so there is a short gap.
- **Other Tripper screens:** "Arrow to north" (a turn arrow pointing north, your heading in degrees and
  the clock) and "Arrow to home" (an arrow to a place you saved, the distance and the clock). The Pod
  can only draw its built-in pictures and numbers, so these reuse its turn arrows. Because the number
  field is made for distances, the Pod prints "m" after the heading.
- **Google Maps directions:** while Google Maps is navigating, the Pod shows its turn arrow and the
  distance, with arrival time, time left, distance left or the clock on the bottom line. Batpod reads
  Google Maps' navigation notification, so it needs **Notification access**. The arrows come from Maps'
  English wording; in other phone languages you get the distance without an arrow.
- **Phone screen styles:** a compass dial, a "cockpit" instrument (lean angle and pitch above a
  heading tape) and big digits (heading, speed, clock).
- **Runs in the background.** While connected, Batpod keeps going with the screen off or another app
  open, and shows a notification. Tap **Stop** to end it.
- **The Pod's default can't be changed.** When Batpod isn't connected, the Pod shows its own clock.
- **No custom firmware.** The Pod's software isn't public, and nobody has documented a way to update it
  over Bluetooth. A bad update could break the Pod for good, so Batpod only uses the screens the Pod
  already has.
- **iPhone:** not supported.

## Installing

1. On your Android phone, open the [download link](https://github.com/wolfer1729/batpod/releases/latest/download/batpod.apk).
2. Open the downloaded `batpod.apk`. If Android asks, allow your browser or file manager to
   **install unknown apps**, then tap **Install**.
3. Open Batpod and allow **Location** (choose **Precise**), **Nearby devices** and **Notifications**.
4. For Google Maps directions: in Batpod's settings, tap **Allow notification access** and turn Batpod
   on. On Android 13 and newer, Android may say "Restricted setting" because the app didn't come from
   the Play Store. Then tap **Open App info**, the **⋮** menu (top right), **Allow restricted settings**,
   and try again.

To update, download and install the new APK the same way. Your pairing and settings are kept.

## Riding with it

1. **Close the Royal Enfield app completely** (swipe it away from recent apps). The Pod accepts only
   one phone at a time.
2. Turn the ignition on. The Pod is visible over Bluetooth only for about **30 seconds** after that.
3. Open Batpod and tap **Connect to Tripper**. It finds RE_DISP by itself.
4. **First time only:** the Pod shows a PIN. Type it into Batpod and tap **Send PIN**.
5. The Pod switches to the compass as soon as Batpod has a heading. Tap **Stop** to give the Pod its
   clock back (it takes about 5 s).

If the connection drops, Batpod reconnects by itself for 90 seconds. If it gives up, turn the
ignition off and on, then tap Connect again.

## Troubleshooting

- **"Tripper not found":** turn the ignition off and on, then tap Connect within 30 seconds. Make sure
  the Royal Enfield app isn't connected.
- **It connects but nothing changes:** tap **Pair again with a new PIN**, then reconnect.
- **GPS doesn't work:** the GPS line under the dial says why. "Only approximate location" means Batpod
  was given approximate location, which never uses GPS: tap **Fix in Settings** and turn on **Use
  precise location**. "Searching" means no fix yet: GPS needs open sky and rarely works indoors. The GPS
  course only starts above about 7 km/h; when slower or stopped, Batpod uses the phone's compass.
- **Directions show no arrow:** set the phone's language to English, or copy the log (it lists
  Google Maps' exact wording) and report it.
- **The compass arrow is wrong while stopped:** the phone's compass is disturbed by the engine and the
  handlebar. Once you ride faster than about 7 km/h Batpod uses the GPS course, which is reliable.
- **Reporting a problem:** open **Activity log**, turn on **Show every packet**, reproduce the problem,
  and tap **Copy log**.

## Web version

<https://wolfer1729.github.io/batpod/> is the same screen in Chrome using Web Bluetooth. It can connect,
but the Pod didn't finish the handshake in testing: the Pod sends replies back to the phone, and a web
page can't receive them. Use the Android app instead.

## For developers

- `protocol.js`, `heading.js`, `app.js`, `index.html`: the screen, shared by the web version and the app.
  In the app, `app.js` hands its buttons to the native code through `window.BatpodNative`.
- `android/`: the Android app (plain Java, no libraries).
  - `Core.java`: Bluetooth link. The phone hosts the Pod's own GATT service, so the Pod has
    somewhere to send its replies. Also handles the handshake, keepalive, reconnect and what the Pod shows.
  - `Protocol.java`: the same packets as `protocol.js`, plus the navigation screen and its icon codes.
  - `NavListener.java`: reads Google Maps' ongoing navigation notification (standard fields and its
    own layout). `NavParser.java` turns that text into an icon, a distance and the trip line.
  - `HeadingSource.java`: GPS course (or a course from successive positions), satellite counts and
    the rotation-vector compass.
  - `BatpodService.java`: foreground service and wake lock, so it keeps running with the screen off.
  - `MainActivity.java`: shows the bundled page in a WebView.
- Build the APK: `cd android && ./gradlew assembleRelease` (needs the Android SDK and Java 17+). The web
  files are copied into the APK at build time.
- `npm test` (or `node test/protocol.test.js`): checks the packets against bytes captured from a real
  Pod in wazetripper's tests.
- `npm run test:java`: the same packets in `Protocol.java`, plus `NavParser` on sample Google Maps
  wording (needs a JDK; set `JAVA_HOME`).
- `node tools/make-icons.js`: redraws the web icons, the Android launcher icon and the notification icon.
