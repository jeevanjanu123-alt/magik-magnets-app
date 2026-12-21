# Magik Magnets — Android app

The Magik Magnets studio (https://magnets.magikballoons.com/app/) as an installable Android app, with
**direct Wi-Fi printing**: sheets go straight to the printer (tested on Epson L3250) with no print window.

- `capacitor.config.json` — the app opens the live studio, so website updates appear in the app at once.
- `native/MagikPrintPlugin.java` — finds IPP printers on the Wi-Fi, reads their status and ink, and prints a
  sheet as PWG Raster (the format IPP Everywhere / AirPrint printers print directly).
- `scripts/patch-android.py` — adds the plugin, camera/Wi-Fi permissions, icon and version to the Android project.
- `.github/workflows/android.yml` — every push to `main` builds a signed APK (Actions → latest run → Artifacts).

Test builds are signed with `keys/test.jks` (testing only). Play Store builds use the private key from the repository secrets `KEYSTORE_B64` / `KEYSTORE_PASS` when they exist. Every build is published as the `test-build` release.
