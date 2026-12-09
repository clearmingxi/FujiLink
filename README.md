# FujiLink for Android

English · [简体中文](README.zh-CN.md)

FujiLink is an independent Android app for transferring files from Fujifilm cameras. Browse the camera gallery, import original files in batches, resume interrupted transfers, and detect duplicate imports. Once imported, files can be opened in the Android gallery or shared with other apps. FujiLink accesses the camera’s memory card in read-only mode.

## Camera compatibility

| Camera | BLE + Wi-Fi | USB-C |
| --- | --- | --- |
| **X-T30 III (firmware 1.10)** | Tested with gallery browsing and original JPEG imports | Tested with JPEG, RAF, and MOV imports |
| Other cameras compatible with FUJIFILM XApp | Pairing, hotspot association, browsing, and original-file transfers need testing on each model | Cameras with a USB PTP interface are candidates for testing |
| Cameras that only support the older FUJIFILM Camera Remote app | Untested. The connection workflow may vary by model | Depends on the camera’s USB mode and PTP interface |

Hardware testing used a OnePlus 12 running ColorOS 17. USB discovery detects Fujifilm cameras that expose a PTP interface. Wireless transfers depend on the camera’s BLE services and Wi-Fi transfer protocol. The X-T30 III has its own file-size parsing rule. Official XApp support and features vary by model and firmware. [FUJIFILM XApp compatibility chart](https://www.fujifilm-x.com/global/support/compatibility/software/xapp/)

## Connect and import

- **Wi-Fi.** Start Bluetooth pairing on the camera, add it from the FujiLink home screen, and confirm the pairing code on both devices. Once connected, browse the camera gallery and import original JPEGs.
- **USB-C.** Set the X-T30 III connection mode to **USB CARD READER**. Use a data cable to connect it to an Android phone with USB OTG support, then grant FujiLink USB access when prompted. Use USB-C to import RAW (RAF) and MOV files. [X-T30 III network and USB manual](https://fujifilm-dsc.com/en/manual/x-t30-iii/connections/network_usb_menu/)

When reporting compatibility in Issues, include the camera model and firmware, phone model and Android version, connection type, and which browsing and import operations worked. If logs are useful, export redacted diagnostics from the app settings.

## Build and test

The app requires Android 12 (API 31) or later. To build it, install JDK 17, Android SDK Platform 35, and Build Tools 35.0.0. Open the repository root in Android Studio, or point `JAVA_HOME` and `ANDROID_HOME` to your local installations and run this command from the repository root.

```sh
./gradlew :app:assembleDebug
```

The first build downloads Gradle and the project dependencies. Find the debug APK at `app/build/outputs/apk/debug/app-debug.apk`. On Windows, run the same tasks with `gradlew.bat`.

```sh
./gradlew :core-protocol:test :data-transfer:testDebugUnitTest \
  :feature-gallery:testDebugUnitTest :app:testDebugUnitTest \
  :app:lintDebug :data-transfer:lintDebug :feature-gallery:lintDebug
```

Each module writes test reports to `build/reports/tests/`. Android modules write lint reports to `build/reports/lint-results-debug.html`.

## Project modules

- `:core-protocol` implements the camera protocol as a standalone Kotlin/JVM library.
- `:data-transfer` handles Android connections, the persistent transfer queue, media publishing, and diagnostics.
- `:feature-gallery` includes the home screen, on-demand gallery, multi-resolution viewer, transfer center, and settings.
- `:app` provides the application entry point, Navigation Compose routing, runtime permission prompts, USB-C discovery and authorization, the `connectedDevice` foreground service, and Android viewing, sharing, and redacted diagnostic export.

## Application integration

`FujiLinkApplication` holds a process-wide `AppContainer`. This keeps `FujiLinkData`, `UsbCameraManager`, `TransferForeground`, and `ViewModelProvider.Factory` available across screen rotation and other configuration changes. `FujiLinkNavHost` connects the four bottom tabs and the full-screen viewer. It hides the tab bar in the viewer and shows the active job count on the Transfers tab.

`UsbCameraManager` uses `RECEIVER_NOT_EXPORTED` to listen for Fujifilm camera (`0x04CB`) attach and detach events and permission results. It handles `USB_DEVICE_ATTACHED` on cold launch and through `onNewIntent` in the `singleTop` activity. `FujiTransferForegroundService` runs as a `connectedDevice` foreground service while a connection or transfer is active. It records `ForegroundServiceStartNotAllowedException` and `SecurityException` in redacted diagnostics. Its notification shows live progress and provides pause and cancel-all actions. The service stops after disconnection once active jobs have cleared. `DiagnosticFileProvider` limits diagnostic export to redacted `.jsonl` files under `cache/diagnostics/`.

## Screen integration

The five screen ViewModels can share one `FujiLinkData` instance. The gallery and viewer use `CameraMedia` to share memory and disk thumbnail caches. Tests can exercise the same connection and queue interfaces with a simulated camera transport, an in-memory Room database, and a replaceable `MediaPublisher`.

The gallery groups and filters files as their metadata arrives. The option to select a day selects the files already identified for that day within the current filter. For Wi-Fi, import-history matches inform the interface. When a download is queued, the queue reads the actual original file size and verifies its identity. USB high-resolution JPEG previews have a 32 MiB per-file read limit.

## Data layer

Each app process holds one `FujiLinkData` instance. App-scoped coroutines manage the connection and transfer queue. `connection.state` and `queue.state` are independent. `connection.handles` lists the newest entries first, and `queue.progress` observes tasks stored in Room. The caller supplies runtime Bluetooth and USB permissions. A USB reconnection uses the same camera profile key.

`queue.enqueue` accepts a `ConnectionState.Ready` and the selected handles from that session. It verifies the identity of each original file before saving the job. After disconnection or a process restart, the queue matches files to the new session’s catalog and resumes from the 512-byte boundary recorded in Room. Pause and cancel take effect between transfer chunks. Verified files are written to pending MediaStore entries and published after the write is checked. Recovery can continue the publication using the URI stored with the job.

## Protocol interfaces

- `FujiWifiLink.useSession` sequences the BLE wake, Wi-Fi association, and PTP/IP initialization. The platform layer handles BLE connection and pairing, joining the hidden WPA2 hotspot, Wi-Fi locks, and callback cleanup. It applies the requested TCP options before connecting through the camera network’s `socketFactory`.
- `FujiCardSession.useSession` serializes multi-step commands and handles session cleanup. A USB adapter can pass its bulk endpoints to `UsbBulkPtpTransport`, which handles 16 KiB receive buffers and zero-length packets (ZLPs). Cancellation attempts to send `CloseSession`. If the physical link is gone, delivery depends on the transport.
- Over Wi-Fi, `describe`, `thumbnail`, and `refreshCatalog` use browsing mode. `startOriginalReads` refreshes only the selected handles and returns the original file sizes for download. Subsequent original-file reads automatically use original mode. Repeated rejection of a catalog property results in a PTP error.
- `PartFileTransfer` requires a dedicated `.part` path for each media object. It checks the file length and header after transfer, computes a SHA-256 digest, and compares it with a reference digest when supplied. The Android publisher calls `requirePublicationSpace` with the free space on the destination volume and publishes completed files atomically through MediaStore.

## Automated test coverage

| Suite | Coverage |
| --- | --- |
| `FirewallSecurityTests` | Deny-by-default rules, blocked PTP operations, property payload validation, `DF28` read-and-echo enforcement, and GATT characteristic and CCCD constraints |
| `BleWifiLinkTests` | MTU negotiation and registration timing, three CCCD subscriptions, hotspot and route readiness, cooldown after release, and BLE recovery after disconnection |
| `WifiSessionStateTests` | Busy-response retry windows, empty cards, cursor resets, two-stage original size lookup, warm-up after a cold reboot, heartbeats, socket recreation during initialization, and cancellation |
| `UsbTransferResumeTests` | Resume over both transports, rollback of incomplete writes, aligned RAF previews, ZLPs, chunked MOV reads, malformed packets, `GetDeviceInfo`, card-replacement metadata, and session cleanup |

Tests cover all 16 `FakeFujiCamera` failure scenarios. The card-replacement cases check metadata used for duplicate detection. The Android data layer handles persistent file identity matching.

## License and credits

FujiLink is released under the [MIT License](LICENSE). The bundled Gradle Wrapper uses the [Apache License 2.0](gradle/wrapper/LICENSE).

The protocol research drew on [FujiKit](https://github.com/maam00/fujikit), [fuji-bridge](https://github.com/Th0rgal/fuji-bridge), [libfuji](https://github.com/petabyt/libfuji), [fffw](https://github.com/tiredboffin/fffw), and [furble](https://github.com/gkoh/furble).
