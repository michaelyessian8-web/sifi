# Sifi Direct Cast follow-up

The phone and TV now contain the end-to-end screen-cast implementation. The
build is produced by the **Build APKs** GitHub Actions workflow. Hardware
behavior still needs validation on the exact phone and onn model.

- [x] Add phone-side cast controls in `MainActivity.kt` for receiver discovery,
  screen-capture consent, and session start/stop.
- [x] Implement a framed, bounded-latency media transport over the Wi-Fi Direct
  group with explicit session setup and disconnect handling.
- [x] Add a phone foreground service using MediaProjection and MediaCodec for
  screen video; request playback audio across all usages Android exposes.
- [x] Decode and render the media stream in the onn receiver app.
- [x] Keep TV audio playing after the Activity is paused, its surface is
  destroyed, or the task is removed, until the user explicitly stops it.
- [x] Add a GitHub Actions workflow that builds both debug APKs and uploads them
  as downloadable artifacts; tag builds publish a GitHub release.
- [x] Add wired and wireless adb sideload scripts for the TV receiver that
  download the Actions APK by default and never require a local Gradle build.
- [x] Add `scripts/prepare-apks.sh` to download both APKs and copy them into
  emulated Downloads for manual install and Bluetooth transfer.
- [x] Start the phone repeater automatically on launch, advertise the
  `Sifi Repeater` Bonjour/Wi-Fi Direct service, and auto-connect the TV with
  peer-name and single-peer fallbacks.
- [x] Bundle the receiver APK in the phone app and share it through Android's
  Bluetooth share sheet for TVs without adb access.
- [x] Show the phone's proxy addresses on the receiver and provide an
  **Open TV network settings** button for manual advanced proxy setup.
- [x] Confirm the GitHub Actions build is green on the repository
  ([run 49008792330](https://github.com/michaelyessian8-web/sifi/actions/runs/49008792330)).
- [x] Add a public GitHub Pages install page and a rolling `apk-latest` release
  so an Android TV Downloader app can fetch the receiver APK by URL without
  adb, Bluetooth, or a local build.
- [x] Force the Wi-Fi Direct group to 2.4 GHz with staged retries and a
  local-hotspot fallback so the TV can join the access point by Wi-Fi; add a
  **Restart access point** button.
- [x] Add `scripts/prepare-apks.sh --watch` so Downloads are overwritten
  automatically after each successful push build.
- [x] Fix receiver "No route to host" on connect: bind cast sockets to the
  network whose subnet contains the phone (Wi-Fi Direct/hotspot), try
  candidate phone addresses (group owner, DHCP gateway, subnet gateways)
  with retries, bind the phone cast listener to all interfaces, and let
  the receiver cast over a manually joined `Sifi` hotspot as well as
  Wi-Fi Direct. The TV's default route/internet is never altered.
- [ ] Retest the cast on the target phone/onn after the "No route to host"
  fix: join `DIRECT-Sifi` (or the `Sifi` hotspot fallback), start the cast,
  and confirm video/audio; note the exact address the receiver connects to.
- [x] Stop crashes during use: guard every `startForeground` /
  `startForegroundService` call (Android 14+ `connectedDevice` permission
  refusals now stop the service cleanly instead of killing the process),
  restore the receiver's permission gate for its keep-alive service, harden
  network-interface enumeration, and record uncaught exceptions to
  `sifi-phone-crash-*.txt` / `sifi-receiver-crash-*.txt` in Downloads via
  MediaStore so crashes are diagnosable without adb/logcat.
- [ ] Reproduce the reported crash on hardware with the crash-logging build
  and read the stack trace from Downloads (`sifi-phone-crash-*.txt` for the
  phone app, `sifi-receiver-crash-*.txt` for the TV app); note which app
  crashes and what action triggers it.
- [ ] Test sideloading and Wi-Fi Direct support on the exact onn model.
- [ ] Test Bluetooth pairing/transfer and whether the onn firmware exposes a
  Downloads/file-manager package installer for the received APK.
- [ ] Verify the TV finds the `Sifi Repeater` broadcast and connects without a
  manual peer tap; verify the peer list fallback when auto-connect fails.
- [ ] Verify the proxy can be entered for the direct connection in the TV's
  network manager advanced settings, and that the TV's own internet still works.
- [ ] Test phone Wi-Fi STA plus Wi-Fi Direct concurrency on the target phone;
  do not claim upstream internet remains available unless verified.
- [ ] Verify the TV keeps its own Ethernet/Wi-Fi internet connection while the
  Wi-Fi Direct cast is active. The receiver must not alter or block the TV's
  default route. Document DRM-protected content and playback-audio limitations.
- [ ] Validate real-device audio routing (HDMI/TV speakers), underrun behavior,
  A/V synchronization, and background playback on the target hardware.
