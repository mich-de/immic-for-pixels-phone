# Features

The app does one thing: it runs an Immich server on this phone and keeps the originals in `DCIM/Immich`, in the
open, so Google Photos sees them and uploads them (free and unlimited on Pixel 1–5). There are no modes and almost
nothing to configure: the single screen shows the server status and address, a four-step setup checklist, updates,
the remote configuration page, battery and storage warnings, logs and diagnostics.

- [Originals in DCIM/Immich](#originals-in-dcimimmich)
- [Updating from an older version](#updating-from-an-older-version)
- [Battery reminder](#battery-reminder)
- [Storage warnings](#storage-warnings)
- [Updates](#updates)
- [Remote configuration](#remote-configuration)
- [Advanced](#advanced)

## Originals in DCIM/Immich

You upload a photo to Immich from your phone; Immich on the Pixel receives it in a hidden folder
(`DCIM/.immich-upload`, so Android never indexes a half-written file) and, once it has read the metadata, moves it
to `DCIM/Immich/<user>` with its real name (`admin` for the administrator). Same storage, so the move is an instant
rename: no copies. Every five minutes the app asks Android to index the new originals, because files that arrive by
rename from a hidden folder are not picked up on their own.

In Google Photos, once: turn on *Backup*, keep *Backup quality* on **Storage saver** on Pixel 2–5 (that is the free
unlimited one; Original quality would use your Google storage; on the first Pixel Original quality is free too), and
turn on the backup of the **admin** folder (*Settings → Backup → Back up device folders*). From then on every photo
that reaches Immich shows up in Google Photos a few minutes later. Don't back up the `DCIM/Immich` folder with the
Immich app: it would send the files back to the server.

Good to know:

- **Other apps can delete the originals** — for example Google Photos' *Free up space* after its backup, or deleting
  a photo from the gallery. Those files are the originals: leave the folder alone. If one is deleted anyway, Immich
  keeps the photo (thumbnail) without its original; the nightly integrity check in Immich administration lists them.
- **Don't delete "duplicates"** you see in Google Photos or the gallery right after the first move: it is the same
  photo seen twice (the local original and the copy already in the cloud). Deleting one deletes the original.
- Files are named after the original name (a duplicate name gets a `+1` suffix). Motion photos: the video part Immich
  extracts lands there too, as a separate short video.
- Thumbnails, transcoded videos, the database and its backups stay in the app's private storage. **Uninstalling the
  app deletes them**, database included; the originals in `DCIM/Immich` survive as plain files, but Immich's
  organisation of them does not. Updates install over the app and keep everything.
- The *Test image* button creates a picture in `DCIM/Immich/admin`, to see the folder appear in Gallery and Google
  Photos before trusting it with real photos.

## Updating from an older version

Older versions had modes (private storage, temporary gallery copies, deleting originals after N days, an Immich API
key). They are gone; the bridge above is the only behaviour. Updating over an existing install keeps photos and
database:

- **Originals already in DCIM**: nothing changes. Temporary gallery copies left over from the old version are deleted
  once, automatically; the originals stay.
- **Originals still in private storage**: nothing moves by itself. The app shows a card asking you to confirm the
  move to `DCIM/Immich` (the server restarts and moves the files, a few minutes). Afterwards, run Immich's
  *Administration → Jobs → Storage template migration → Start* once, so photos uploaded before the move are sorted
  into `DCIM/Immich/<user>` too, then press **Done** in the app. Until you confirm, Google Photos sees nothing new.
- **Deleting originals after N days** simply stops: nothing new is deleted. Photos already deleted stay deleted
  (check Google Photos for the cloud copies).

## Battery reminder

A phone that is always plugged in sits at 100%, which wears the battery. Android doesn't let an app switch the charger
on or off (not without root), but the app can remind you: tick **Remind me not to keep it charging at 100%** and choose
when to unplug (default 80%) and plug back in (default 30%). Alternatives: a smart plug, or a charge limit if your ROM
has one. Keep the phone somewhere cool: thumbnails and video transcoding heat it up.

## Storage warnings

Below 2 GB free, the app shows the free space in yellow and the server notification says *storage running low*; below
500 MB it turns red (*STORAGE ALMOST FULL*): PostgreSQL may stall. To free space on the server, in Immich use
*Utilities → Review large files*, then *Empty trash* (deleted photos only free space once the trash is emptied, or
after 30 days).

## Updates

Every new Immich version is built and published in this repository's
[Releases](https://github.com/mich-de/immic-for-pixels-phone/releases) automatically, usually within a day (see
[building.md](building.md#automatic-releases)). The app checks once a day and sends a notification when there is a new
release; the *Updates* section shows the installed version and the result of the last check.

To update, tap the notification or press **Update to vX**: the app downloads the new APK (about 300 MB), checks it
against the checksum GitHub publishes and hands it to Android, which asks you to confirm. The first time, Android also
asks you to allow *Immich Server* to install apps: allow it, go back and press the button again. Photos, database and
settings stay; the server stops for a few minutes, starts again by itself and Immich updates its database.

- Nothing is installed without your tap: an update stops the server for a while, so you choose when.
- Android only accepts an update signed with the same key as the installed app.
- A release rebuilt with fixes to the app for the same Immich version is offered too, as a *new build*.
- Untick **Check for updates every day** to turn off the automatic checks and the notification; **Check now** still
  works.
- Builds published before this feature (up to the first v3.3.1 build of 9 October 2026) don't check: install a newer
  `immich-server.apk` over them once, by hand, as described in the [README](../README.md#good-to-know).

## Remote configuration

A web page to manage the server from a computer, a tablet or another phone, without picking up the phone that runs it.
Turn on **Turn on the configuration web page** in the *Remote configuration* card: the card shows the address
(`http://<phone IP>:2284`) and the password to sign in with.

The page shows the server status, free space, battery and the Google Photos bridge status, and lets you:

- start, stop and restart the server;
- see the installed version, check for updates and download a new release (Android still wants one tap on the phone to
  install it: after the download a notification appears there);
- change the same few settings as the app: start on boot, daily update check, battery reminder, proot without
  seccomp — and, for an existing private install, confirm the one-time move of the originals to DCIM;
- read the logs (Immich, setup, PostgreSQL, Valkey).

Good to know:

- Off by default. Plain HTTP like Immich itself: use it at home or through a VPN (Tailscale, WireGuard), don't forward
  port 2284 on the router.
- The password is generated by the app; **New password** changes it and signs everyone out. After 5 wrong passwords
  the page locks for 30 seconds, then for longer and longer (up to 15 minutes). Sign-ins and wrong passwords are
  written to the setup log.
- The page lives in the app's process: it is always reachable while the server runs. If you stop the server from the
  page, Android may close the app after a while, and then the page stops answering: start the server again on the phone.

## Advanced

- **proot without seccomp**: only if the server hangs while starting (the app already tries it once by itself).
- **Repair**: reinstalls the Debian system and the Immich package; the database and the photos are not touched.
- **Network**: if the router mis-answers DNS requests and update checks fail, *Fix it* points the phone at public DNS.
- **Run diagnostics** and the log viewer: see [troubleshooting.md](troubleshooting.md).
