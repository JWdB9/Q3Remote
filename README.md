# Tether: USB remote for the Leica Q3

A small Android app that only does remote control: live view, shutter, and
shutter speed / aperture / ISO / exposure compensation. It talks to the camera
over a USB-C cable using PTP (the standard camera protocol) plus the Leica
vendor commands for live view. No Leica code or assets are used.

## Build the APK

**Option A: GitHub (no software needed)**
1. Create a new repository on github.com and upload the contents of this folder
   (including the hidden `.github` folder).
2. Open the repository's **Actions** tab. The "Build APK" run starts by itself.
   You can also start it with "Run workflow".
3. When it finishes (about 3–5 minutes), open the run and download
   **Tether-apk** under Artifacts. Unzip it to get `app-debug.apk`.

**Option B: Android Studio**
Open this folder in Android Studio, let it sync, then choose
Build > Build App Bundle(s) / APK(s) > Build APK(s).

## Install
Copy `app-debug.apk` to the phone and open it. Android will ask you to allow
installing apps from that source (your file manager or browser); allow it once.

## Use
1. Switch the Q3 on and connect it to the phone with a USB-C to USB-C cable.
2. Android asks which app to open for the camera; pick **Tether** and allow access.
   (Or open Tether and tap **Connect**.)
3. Live view appears. Tap the round button or press a volume button to shoot.
4. Use – / + under each setting. A setting only changes remotely when the
   camera's own dial or ring for it is on **A** (auto). If the shutter dial
   is on 1/250, for example, the camera keeps that value.

## Troubleshooting
- "No camera found": try another cable (some are charge-only), and check that
  the phone supports USB OTG / USB host.
- If the camera shows a USB mode choice when connected, choose the PTP/camera
  control option, not mass storage.
- Close Leica FOTOS if it is connected to the camera at the same time.
