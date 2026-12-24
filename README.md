# Batpod

Batpod is a web app that makes the Royal Enfield **Tripper Pod** (the small round navigation pod) show a
**compass** instead of its clock, with optional ways to also see the time. It runs in **Chrome on
Android** and talks to the Pod over Bluetooth (Web Bluetooth).

**Open the app:** <https://wolfer1729.github.io/batpod/>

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
- **It only works while the app is open.** The Pod's default screen can't be changed. When the app is
  closed, the phone screen turns off, or you switch to another app, Chrome pauses the app and the Pod
  goes back to its clock. The app keeps the screen on while it's connected, so mount the phone on the
  handlebar or keep it awake.
- **iPhone:** not supported. No iPhone browser allows Bluetooth from a web page.

## Installing it on your phone

Open <https://wolfer1729.github.io/batpod/> once in Chrome on your phone, then use
**⋮ → Add to Home screen**. After that it opens like an app and works without mobile data.

The app is hosted with GitHub Pages from the `main` branch of this repository. Every push to `main`
updates it within a minute or two. Chrome only allows Bluetooth and GPS on **https://** pages, so it
can't run from a file on the phone.

## Riding with it

1. Make sure the official Royal Enfield app is **not** connected to the Tripper. The Pod accepts only
   one phone at a time.
2. Turn the ignition on. The Pod is visible over Bluetooth only for about **30 seconds** after that.
3. Open the app, tap **Connect to Tripper**, and choose **RE_DISP**.
4. **First time only:** the Pod shows a PIN. Type it into the app and tap **Send PIN**.
5. The Pod switches to the compass as soon as the app has a heading. Tap **Stop** to give the Pod its
   clock back (it takes about 5 s).

If the connection drops, the app reconnects by itself for 90 seconds. If it gives up, turn the
ignition off and on, then tap Connect again.

## Troubleshooting

- **RE_DISP isn't in the list:** turn the ignition off and on, then connect within 30 seconds. On some
  bikes the name may differ; turn on **Show every Bluetooth device when connecting**.
- **It connects but nothing changes:** tap **Pair again with a new PIN**, then reconnect.
- **The compass arrow is wrong while stopped:** the phone's compass is disturbed by the engine and the
  handlebar. Once you ride faster than about 7 km/h the app uses the GPS course, which is reliable.
- **Reporting a problem:** open **Activity log**, turn on **Show every packet**, reproduce the problem,
  and tap **Copy log**.

## For developers

- `protocol.js`: Tripper Pod packets (20 bytes with CRC-16/CCITT-FALSE), the handshake, the compass
  screen and the clock.
- `heading.js`: GPS and phone-compass heading.
- `app.js`: Web Bluetooth link, keepalive, reconnect, UI.
- `npm test` (or `node test/protocol.test.js`): checks the packets against bytes captured from a real
  Pod in wazetripper's tests.
- `npm run serve`: serves the folder at `http://localhost:8000`. Chrome on a PC with Bluetooth can
  use Web Bluetooth there, because localhost counts as secure.
- `node tools/make-icons.js`: redraws the app icons.
