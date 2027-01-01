# 5G Band Pilot

Shizuku-only Android app to lock Jio 5G/LTE bands, monitor the live serving cell,
auto-fallback 5G → LTE → 5G, and run a real speed test. Built and verified on a
**motorola edge 70 fusion** (Snapdragon 7s Gen 2, Jio PLMN 405 858, Android 17),
with no root required.

## What works
- **Band lock (Shizuku)**: per-band toggles for `n28`, `n78` (5G NR) and `B5`, `B3`, `B40` (4G LTE), max 4 at a time, all OFF = Auto.
- **Channel / ARFCN lock**: pin the exact NR ARFCN (auto-detected from the live serving cell when available, with `n28 = 156510` / `n78 = 634080` defaults) when exactly one 5G band is ON.
- **Network mode**: Auto / LTE only / NR only + Force 5G only — all switch the actual radio.
- **Smart Auto-Fallback + Recovery**: weak 5G → temporary LTE-band lock → restore full 5G lock after recovery; optional auto-unlock after prolonged no signal; vibration on switch; manual Jio `405 858` operator pin.
- **Live signal dashboard**: RAT, band, RSRP, SINR, PCI, bandwidth, RSRP trend sparkline, and a clear explanation when the modem falls back to LTE while a 5G band is locked.
- **Speed test**: real HTTP ping + download + upload against Cloudflare with automatic OVH mirror fallback; results tagged with the **actual serving band** and persisted locally for band comparison.
- **Browser preview**: `preview.html` uses the same UI/JS with simulated data when `window.Native` is absent.

## How the band lock works (no root)
Motorola's `motoexttelephony` OEM RIL setters call `enforceModifyPermission()` and reject
ADB shell / Shizuku UID 2000 (`"ADB Shell is not allowed to call this API"`).

Instead, this app uses the shell-writable Android API that NetMonster also uses:

```
ITelephony.getSystemSelectionChannels(subId)
ITelephony.setSystemSelectionChannels(List<RadioAccessSpecifier>, subId, IBooleanConsumer)
```

`RadioAccessSpecifier` RAN ids on this firmware: `GERAN=1`, `UTRAN=2`, `EUTRAN=3`, `NGRAN=6`.
The original channel list is saved on first lock and restored verbatim on Unlock All.
Android's `setAllowedNetworkTypesForReason` is kept in "all RATs allowed" so selection
channels alone decide the band/RAT. Requires Android 11+ (API 30) and Radio HAL ≥ 1.5 for NR
locks; on older Android the app still provides live signal monitor and speed test.

## Requirements
- Android device with **Shizuku** (wireless debugging or root) and permission granted to this app.
- `READ_PHONE_STATE` + location permission for live cell info.
- Band/channel lock: Android 11+ with a modem that supports `setSystemSelectionChannels`.

## Build from source
Tools needed: JDK 8+, Android SDK platform 35 (`android.jar`), Android build-tools
(`d8`, `aapt`/`aapt2`, `zipalign`, `apksigner`), `node`, `zip`, `keytool`.

```bash
export ANDROID_JAR=/path/to/android-sdk/platforms/android-35/android.jar
bash apk/build.sh
```

Outputs `5G-Band-Pilot-v<version>.apk` in the repo root (a local release keystore is
auto-generated if none exists). Env overrides: `BANDPILOT_KEYSTORE`,
`BANDPILOT_STOREPASS`, `BANDPILOT_KEYPASS`, `BANDPILOT_OUT_DIR`,
`BANDPILOT_DOWNLOAD_DIR`.

To regenerate the browser/APK WebView asset only:

```bash
node make_app_html.js   # preview.html -> apk/assets/index.html
```

Quick codec check (pure JVM, no Android device needed):

```bash
javac -d /tmp/bp apk/test/com/fiveg/bandpilot/CodecTest.java apk/src/com/fiveg/bandpilot/BandProtocol.java
java -cp /tmp/bp com.fiveg.bandpilot.CodecTest   # (run with Android runtime / stub for dalvik.system.PathClassLoader)
```

## Preview
Open `preview.html` in any browser for the simulated UI. To reproduce the real
"n28 locked but serving LTE B40" view: **n28 ON → Smart Auto-Fallback OFF →
Simulate weak 5G**.

## Safety & disclaimer
- Locking a band can cause **no service** (especially NR-only / Force 5G with weak signal).
  Keep **Auto-unlock if no signal** ON; recovery is Unlock All, airplane toggle, or
  network settings reset.
- Run **only one band-lock app at a time** — NetMonster and this app share the same
  `setSystemSelectionChannels` API and will override each other.
- Manual Jio pin limits fallback to other operators; turn it OFF if you need multi-operator fallback.
- Not affiliated with Motorola, Reliance Jio, or NetMonster. Use at your own risk.
- Bundled Shizuku SDK jars are © Rikka/Shizuku contributors (Apache-2.0).
