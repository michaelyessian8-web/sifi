# Sifi Repeater

Sifi Repeater is an Android Wi-Fi Direct prototype with two apps:

- `app`: runs on the phone, creates the Wi-Fi Direct group, hosts HTTP/SOCKS5
  proxies, and captures the screen for the TV.
- `receiver`: runs on an Android TV, joins the phone's group, and decodes the
  screen and audio stream. It is designed to be sideloaded on the onn device.

## Phone features

- Start the Wi-Fi Direct group automatically when the app opens (the Stop
  button still stops it), and advertise the `Sifi Repeater` Wi-Fi Direct service.
- Display connected Wi-Fi Direct peer devices.
- Serve an HTTP proxy on port `8080` and a SOCKS5 TCP proxy on port `1080`.
- Bind proxy listeners only to the Wi-Fi Direct group-owner interface.
- Smooth the phone's upstream Wi-Fi RSSI and negotiated link-rate readings.
- Compare manually measured placement spots using five signal samples each.
- Run an on-demand, low-data TCP connection-latency check for the active route.
- Capture the screen with `MediaProjection` and H.264 `MediaCodec`.
- Capture playback audio across every usage Android exposes to screen capture.
- Share the bundled receiver APK to the TV through Android's Bluetooth share sheet.

The phone keeps the Wi-Fi Direct group, proxy listeners, and screen cast in
foreground services. Rotating the phone, opening another app, or removing the
task does not stop them; only the app's Stop controls do.

Clients must configure their own applications or device proxy settings. This
does not provide transparent tethering: apps that ignore proxy settings and UDP
traffic (including SOCKS5 UDP ASSOCIATE) are not supported. The Android device's
VPN may route proxy outbound connections through its tunnel, but VPN apps can
block local-network access or exclude app traffic, so this must be tested with
the specific VPN and device.

## TV receiver features

- Scans for the phone's `Sifi Repeater` Bonjour/Wi-Fi Direct service and
  connects automatically when it is found. If the radio hides service names,
  it falls back to a matching peer name or the only nearby peer.
- Connects automatically to the phone's cast port (`9191`) once the group is up.
- Decodes H.264 into a full-screen `SurfaceView`.
- Plays the phone's raw 16-bit PCM audio through `AudioTrack`.
- Keeps audio playing when the Activity is paused or its surface is destroyed.
- Uses a foreground service and wake lock so playback continues until the user
  presses **Stop smart TV stream** or the notification's **Stop** action.

## Screen cast flow

1. Open Sifi Repeater on the phone; it starts the group automatically and
   advertises `Sifi Repeater`. The group Wi-Fi name is `DIRECT-Sifi`
   (password `sifi-tv-2026`) on 2.4 GHz. If Wi-Fi Direct cannot create a
   group on that phone, the app falls back to a local hotspot the TV can
   join like any Wi-Fi network; the app always shows the exact access-point
   name and password. Tap **Restart access point** if the TV does not see it.
2. Install and open Sifi Receiver on the TV. It scans automatically and connects
   to the phone's `Sifi Repeater` service (tap **Find Sifi phone** to retry).
3. On the phone, tap **Start screen cast** and approve capture.
4. The TV connects, receives the video codec configuration, and starts playback.

The phone displays the group name, its password, and the proxy addresses once
the group is up. A TV or computer does **not** need the Sifi Receiver app to use
the proxies:

1. In the TV's Wi-Fi settings, join `DIRECT-Sifi` with the password shown on the
   phone. Android TV Wi-Fi menus may hide `DIRECT-` networks; use "Add network"
   and type the name and password.
2. Set the HTTP proxy to `http://<phone-ip>:8080` or the SOCKS5 proxy to
   `<phone-ip>:1080` for that connection.
3. Leave the TV's normal network route alone if it has its own internet; setting
   a proxy does not remove the TV's internet connection.

Android does not expose a public API for an app to set a per-connection proxy, so
the TV-side proxy entry is manual. Wi-Fi Direct requires a group name starting
with `DIRECT-xy`, so the access point appears as `DIRECT-Sifi`; a plain `Sifi`
SSID would require privileged hotspot APIs that normal apps do not have.

The phone also serves the receiver APK at
`http://<phone-ip>:8080/sifi-receiver.apk` and a small install page at
`http://<phone-ip>:8080/`. A TV browser or Downloader app can fetch the APK over
the group without Bluetooth or adb.

The transport is a length-prefixed TCP protocol on port `9191` using magic
`0x53494643`, version `1`. Video is H.264 with codec config (SPS/PPS) sent before
frames. Audio is raw 16-bit PCM at 48 kHz stereo.

Latency is bounded rather than frame-perfect:

- The phone keeps at most three queued video frames and about two seconds of
  audio. New audio is preferred over video when both are ready.
- The phone retains the latest video key frame for late-connecting receivers.
- The receiver queues at most two video access units and drops non-key frames
  first when decoding falls behind.
- Audio is pre-buffered briefly and written with non-blocking `AudioTrack`
  writes so a stalled TV output cannot freeze the network reader.

## Build with GitHub Actions

This repository includes `.github/workflows/build-apks.yml`. Every push to
`main`, pull request, or manual **Build APKs** run builds both debug APKs on an
Ubuntu runner with Java 17 and Android SDK 35.

1. Open the repository's **Actions** tab.
2. Select **Build APKs** and wait for the run to finish.
3. Download the `sifi-debug-apks` artifact.
4. Extract `sifi-receiver-debug.apk` and, if needed, `sifi-repeater-debug.apk`.

The debug APKs are debug-signed. That is suitable for personal sideloading; a
published release would need your own signing key. The phone build copies the
matching receiver APK into its assets so the Bluetooth share button always
offers the same receiver version.

You do not need an Android SDK, Gradle, or a local build to install the app.
The installer script downloads the receiver APK from the latest successful
Actions run (or the latest release) automatically. A local build is only needed
by someone changing the source:

```bash
./gradlew :receiver:assembleDebug
./gradlew :app:assembleDebug
```

## Sideload the TV receiver

`scripts/install-tv.sh` downloads the receiver APK from the latest successful
**Build APKs** run, connects over USB or Wi-Fi, installs it, grants the runtime
Wi-Fi permissions when possible, and launches the receiver. It does not run
Gradle unless you explicitly pass `--build`.

### Download both APKs to Downloads

`scripts/prepare-apks.sh` fetches both CI-built APKs and copies them into
emulated Downloads in one step:

```bash
scripts/prepare-apks.sh
```

It only downloads and extracts files; it never runs Gradle or opens an
installer. Install `sifi-repeater-debug.apk` from Downloads on the phone, and
share `sifi-receiver-debug.apk` from Downloads with Bluetooth for the TV. Use
`--run` or `--dir` to pick a specific build or folder. Run
`scripts/prepare-apks.sh --watch` to keep Downloads updated automatically:
after each push, once CI finishes successfully, the newest APKs overwrite the
copies in Downloads. Run `scripts/install-auto-update.sh` once to leave that
watcher running in the background. If Downloads is not
visible, run `termux-setup-storage` once.

### Web download (Downloader app, no cable or adb)

Every push to `main` publishes the newest receiver APK to a fixed download
page and to a rolling GitHub release, so the URL never changes:

- Install page: <https://michaelyessian8-web.github.io/sifi/>
- Direct receiver APK:
  <https://github.com/michaelyessian8-web/sifi/releases/latest/download/sifi-receiver-debug.apk>

On the TV, open the **Downloader** app and enter the install-page URL (or the
direct APK URL). Downloader accepts a URL directly in its address bar. The
familiar six-digit Downloader codes are registered by the Downloader publisher,
so this project cannot mint its own numeric code; use the URL instead. Then
allow **Install unknown apps** for Downloader if prompted.

The page and release are rebuilt by the **Build APKs** workflow; the release tag
`apk-latest` only has its assets replaced, so the direct link stays stable.

### Wired USB

Enable **Developer options > USB debugging** on the TV, connect USB, accept the
debugging prompt, then run:

```bash
scripts/install-tv.sh --wired
```

### Wireless debugging (Android 11+)

Enable **Developer options > Wireless debugging** on the TV. Use the pairing
address and six-digit code shown there, then the TV's wireless-debugging port:

```bash
scripts/install-tv.sh \
  --pair 192.168.1.42:37123 --pair-code 123456 \
  --wireless 192.168.1.42:5555
```

The pairing port and the regular adb port are different. If you already enabled
`adb tcpip 5555` (for example, from a prior USB connection), this is enough:

```bash
scripts/install-tv.sh --wireless 192.168.1.42
```

### Bluetooth transfer (best effort)

The phone app bundles the matching receiver APK and can send it through Android's
share sheet. This is a file transfer, not a remote install: Android does not
allow an APK to be installed automatically over Bluetooth.

1. Pair the TV and phone in the TV's **Settings > Remotes & accessories >
   Bluetooth** screen (or the phone's Bluetooth settings).
2. On the phone, tap **Share receiver APK (Bluetooth or files)**.
3. Choose **Bluetooth** in the Android share sheet, then the paired TV.
4. Accept the incoming file on the TV.
5. Open the TV's **Downloads** or file manager, select
   `sifi-receiver-debug.apk`, and confirm installation. If the TV blocks it,
   allow **Install unknown apps** for the Downloads/file-manager app.

Many Android TV builds do not implement Bluetooth object transfer, so nothing
arrives even when pairing works. In that case use one of these instead:

- On the TV connected to `DIRECT-Sifi`, open
  `http://<phone-ip>:8080/sifi-receiver.apk` in a browser or Downloader app
  (the phone shows the exact address).
- Copy the APK to a USB drive, plug it into the TV, and install it from the TV's
  file manager.
- Use USB or wireless adb with `scripts/install-tv.sh`.

A plain HTTP install page is also available at `http://<phone-ip>:8080/`.

### Install a downloaded Actions artifact

`scripts/install-tv.sh` already downloads the latest APK for you. To install a
specific downloaded copy instead:

```bash
scripts/install-tv.sh \
  --apk ~/Downloads/sifi-receiver-debug.apk \
  --wireless 192.168.1.42
```

Set `SIFI_REPO=owner/repo` if you are installing from a fork.

`scripts/adb-wireless.sh` can also switch a USB-connected TV to `tcpip` mode and
run `adb connect` for you.

## Limitations and safety notes

- **Wi-Fi Direct hardware is required.** The onn model must expose Android Wi-Fi
  Direct APIs. The phone must support keeping its upstream Wi-Fi connection while
  hosting a group; some phones cannot do both.
- **Internet is not blocked on the TV.** The receiver only opens a TCP socket to
  the phone's Wi-Fi Direct group-owner address; it does not change the TV's
  default route or disable its Ethernet/Wi-Fi connection. If the TV already has
  internet through its own network, it can keep using it while casting. The
  phone's Wi-Fi Direct group is not transparent tethering or a virtual Ethernet
  adapter, so it does not automatically provide a new internet route. The phone's
  HTTP/SOCKS5 proxy is optional and only works for apps that support proxy
  configuration.
- **Proxy setup does not require the TV app.** Join `DIRECT-Sifi` from the TV's
  Wi-Fi settings and set the HTTP or SOCKS5 proxy manually. Android does not let
  an ordinary app change another connection's proxy, and the receiver cannot
  join the group for the user. Setting a global proxy in TV settings routes all
  TV traffic through the phone; leave it unset if the phone's proxy is not
  reachable.
- **The access point name must start with `DIRECT-xy`.** Wi-Fi Direct enforces
  that prefix, so the group is `DIRECT-Sifi`. A plain `Sifi` SSID is attempted
  through the local-hotspot configuration API and is honored only on some
  Android versions; when it is not honored, the app falls back to the
  framework-generated hotspot name shown in the app.
- **Auto-connect prefers the advertised service.** The TV connects automatically
  to the `Sifi Repeater` Bonjour service, then to a matching peer name, then to
  the only nearby peer. If several phones are nearby, choose the correct device
  manually from the peer list.
- **Playback audio capture follows Android's platform policy.** Sifi requests
  every usage Android exposes to playback capture, but an app can still opt out
  at the platform level. DRM-protected audio/video and some streaming apps may
  therefore appear silent or black; this cannot be bypassed by a normal app.
- **Audio and video are approximately synchronized.** The stream is designed
  for bounded latency and stable playback, not frame-accurate A/V sync.
- **One receiver at a time.** A newer connection replaces the older one.
- **Screen capture is capped at 1920x1080** and 30 fps. Bitrate is chosen from
  the capture size and capped at 12 Mbps.
- **Cast transport is unencrypted TCP** inside the Wi-Fi Direct group. Only
  connect trusted devices and share group credentials only with them.
- **Debug builds only.** The current APK is not production-signed or hardened.

Wi-Fi Direct group membership is protected by Android's group credentials. The
prototype does not decrypt HTTPS traffic, provide AI-based threat detection, or
guarantee that every VPN allows local connections. Placement readings describe
the phone's upstream Wi-Fi association; the app cannot inspect every client's
RSSI or control router channels, transmit power, or device-specific radio
behavior. Link speed is a negotiated estimate, and the latency check measures
TCP connection setup rather than streaming throughput.
