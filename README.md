# Sifi Repeater

Sifi Repeater is an Android Wi-Fi Direct prototype with two apps:

- `app`: runs on the phone, creates the Wi-Fi Direct group, hosts HTTP/SOCKS5
  proxies, and captures the screen for the TV.
- `receiver`: runs on an Android TV, joins the phone's group, and decodes the
  screen and audio stream. It is designed to be sideloaded on the onn device.

## Phone features

- Start or stop a Wi-Fi Direct group from the app.
- Display connected Wi-Fi Direct peer devices.
- Serve an HTTP proxy on port `8080` and a SOCKS5 TCP proxy on port `1080`.
- Bind proxy listeners only to the Wi-Fi Direct group-owner interface.
- Smooth the phone's upstream Wi-Fi RSSI and negotiated link-rate readings.
- Compare manually measured placement spots using five signal samples each.
- Run an on-demand, low-data TCP connection-latency check for the active route.
- Capture the screen with `MediaProjection` and H.264 `MediaCodec`.
- Capture playback audio when Android and the source app permit it.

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

- Joins the phone's Wi-Fi Direct group.
- Connects automatically to the phone's cast port (`9191`) once the group is up.
- Decodes H.264 into a full-screen `SurfaceView`.
- Plays the phone's raw 16-bit PCM audio through `AudioTrack`.
- Keeps audio playing when the Activity is paused or its surface is destroyed.
- Uses a foreground service and wake lock so playback continues until the user
  presses **Stop smart TV stream** or the notification's **Stop** action.

## Screen cast flow

1. Start the repeater on the phone and wait for the group address.
2. Install and open Sifi Receiver on the TV.
3. Tap **Find Sifi phone**, then choose the phone.
4. On the phone, tap **Start screen cast** and approve capture.
5. The TV connects, receives the video codec configuration, and starts playback.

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
published release would need your own signing key.

To build locally on a machine with Android SDK 35 and Java 17:

```bash
./gradlew :receiver:assembleDebug
./gradlew :app:assembleDebug
```

## Sideload the TV receiver

`scripts/install-tv.sh` builds the receiver (when Gradle is available), connects
over USB or Wi-Fi, installs the APK, grants the runtime Wi-Fi permissions when
possible, and launches the receiver.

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

### Install a downloaded Actions artifact

If you do not have an Android SDK locally, download the APK from the Actions
run and install it directly:

```bash
scripts/install-tv.sh \
  --apk ~/Downloads/sifi-receiver-debug.apk \
  --no-build \
  --wireless 192.168.1.42
```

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
- **Playback audio capture is restricted.** Android only permits capture from
  apps that allow it. DRM-protected audio/video, some streaming apps, and some
  system sounds are intentionally blocked or may appear silent/black.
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
