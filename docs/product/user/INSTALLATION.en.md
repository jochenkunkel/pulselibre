# Install PulseLibre and connect the CIRQA band

> **Pre-release:** PulseLibre is under development. The builds described here are pre-release builds for testing,
> not a finished release and not an app-store release. There is currently no public release channel.

> This guide was written while moving a band to a new Android phone (Samsung Galaxy, Android 15). Names and menus
> may differ slightly between phone makers and Android versions. The screenshots show no real health data and come
> from a German-language phone. Screens of the maker's app and vendor-dependent Android system dialogs are only
> described, not shown. German version: [INSTALLATION.md](INSTALLATION.md).

## Overview

PulseLibre works **locally and without an account**. The band maker's app (Garmin Connect) is needed once, to pair
the band with the phone. After that it is **stopped and archived**, so it does not compete with PulseLibre for the
Bluetooth connection.

| Step | What happens |
| --- | --- |
| 1 | Pair the band with Garmin Connect (**skip** "link device") |
| 2 | Stop and archive Garmin Connect |
| 3 | Install PulseLibre |
| 4 | Open PulseLibre and start CIRQA collection |
| 5 | Optional: bring over data from an old phone's backup |

```mermaid
flowchart TD
    A[Pair band with Garmin Connect] --> B["'Link device': Skip"]
    B --> C[Stop and archive Garmin Connect]
    C --> D[Install PulseLibre]
    D --> E[Allow permissions]
    E --> F[Device → Start CIRQA collection → Start]
    F --> G{Data from an old phone?}
    G -- yes --> H[Restore backup]
    G -- no --> I[Done]
    H --> I
```

## Requirements

- An Android phone with Bluetooth (Android 8 or newer; Android 13+ recommended).
- The Garmin CIRQA band, charged.
- The PulseLibre APK as a **pre-release**, see “Where do I get the APK?” below and
  [APK signing and updates](../release/APK_SIGNING_AND_UPDATES.md).
- When moving phones: a recent PulseLibre backup from the old phone (**Device → Open data and backup → Create
  backup**).

## Where do I get the APK?

There is currently **no public release channel, no app-store release and no stable version**. The following ways
provide pre-release builds for testing only:

- **Signed CI test artifact:** Open the project's GitHub Actions overview
  ([Android CI](https://github.com/jochenkunkel/pulselibre/actions/workflows/android.yml)), choose a successful run
  and download the artifact `pulselibre-signed-release-update-apk`. It is created only when the signing check
  succeeded and is a temporary CI artifact (currently retained for 7 days). Artifacts that are no longer available
  cannot be downloaded again.
- **Own build:** Build a signed release from the source code using the documented signing procedure
  ([APK signing and updates](../release/APK_SIGNING_AND_UPDATES.md)). Never store credentials or signing keys in
  the repository.

Debug builds from pull requests are not suitable as an update for an existing installation because they may not
use a stable signing key. An update requires the new APK to be signed with the **same certificate** as the existing
installation; otherwise a fresh install after creating a backup is required.

## 1. Pair the band with Garmin Connect

1. Install and open Garmin Connect and add a device. The app shows the CIRQA SMART BAND as available. Tap
   **Connect**.
2. The app asks to **link the device** (permission to manage it in the background permanently).
   **Choose "Skip" here.** Otherwise Garmin Connect keeps the connection in the background and PulseLibre receives
   data only unreliably.

3. Garmin Connect shows that it is connecting and asks you to accept the **Bluetooth pairing request** in the
   Android notification shade. Pull down the notifications and accept the pairing. (The Android pairing request
   looks different depending on the phone maker, so it is only described here.)
4. The band **vibrates** and the app reports the device as connected. Finish with **Continue**.

## 2. Stop and archive Garmin Connect

So that only PulseLibre talks to the band:

1. Open **Settings → Apps**.

   <img src="images/install/02-einstellungen-apps.png" alt="Android settings with the Apps entry" width="270">

2. Select **Garmin Connect**.

3. Choose **Force stop**, then **Archive**. The app then shows as not installed, with a **Restore** button. The
   band's Bluetooth pairing stays in the system.

> Archiving removes the app but keeps its data, so you can bring it back later with **Restore**, for example for
> band firmware updates.

## 3. Install PulseLibre

1. Copy the APK to the phone and open it.
2. If Android asks, allow installs from this source once.
3. To update an existing installation, the APK must be signed with the **same certificate**. Your data is then
   kept.

## 4. Open PulseLibre and start collection

1. Open PulseLibre and allow the requested permissions (**Nearby devices**, **Notifications**).

   <img src="images/install/06-berechtigung-geraete-in-der-naehe.png" alt="Android dialog: allow PulseLibre to access nearby devices (German UI)" width="270">

2. Under **Device**, tap **Start CIRQA collection**. The dialog explains that PulseLibre connects to the band over
   Bluetooth, stores readings only on the phone, and that Android shows a permanent notification with a stop
   button. Confirm with **Start**.

   <img src="images/install/05-pulselibre-sammlung-starten.png" alt="PulseLibre: Start CIRQA collection dialog" width="270">

3. Under **Device**, check that the band shows as **connected** and that readings arrive. The device page is
   divided into collapsible sections; the following picture shows its structure with demo data (example without a
   connected band):

   <img src="images/handbuch/07-geraet-uebersicht.png" alt="PulseLibre: Device page with collapsible sections (demo data)" width="270">

## 5. Optional: bring over data from an old phone

1. On the old phone, in PulseLibre choose **Device → Open data and backup → Create backup**. Copy the ZIP file to
   the new phone.
2. On the new phone, in the same place choose **Restore backup** and open the ZIP file.
   <img src="images/install/07-daten-backup-erstellen.png" alt="PulseLibre: Data screen with Create backup (German UI)" width="270">

3. The app checks the file first. This takes a while for large backups. A dialog then shows what the backup
   contains. Tap **Continue…** and choose whether to restore only the settings or the health data as well.
4. The transfer succeeded when **"Database restored from backup."** appears. The app may then keep working in the
   background for a few minutes until every screen shows data again.

> **Note from earlier versions:** In older builds, a restore right after an install or update could stop with a
> message that maintenance did not finish writing in time. Existing data stayed unchanged, and trying again helped.
> Since the fix in #1046 this has not happened again in the checks so far. That does not prove it can never happen.
> If it does: wait a moment and start the restore again.

## Next

- [User manual](USER_MANUAL.en.md) – every screen and feature
- [Troubleshooting (German)](FEHLERBEHEBUNG.md) – for example "no data" or "Bluetooth permission missing"

_The images in sections 4 and 5 come from an emulator with demo data and show the German interface. The
Nearby-devices dialog is shown as an example of an Android permission dialog; other permission and system dialogs
may differ depending on Android version and phone maker and are described in the text._
