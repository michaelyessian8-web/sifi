# Sifi Direct Cast follow-up

The `receiver` app currently provides a Wi-Fi Direct discovery/connection
compatibility probe only. It does not receive or display media.

- [ ] Add phone-side cast controls in `MainActivity.kt` for receiver discovery,
  screen-capture consent, and session start/stop.
- [ ] Implement a framed, bounded-latency media transport over the Wi-Fi Direct
  group with explicit session setup and disconnect handling.
- [ ] Add a phone foreground service using MediaProjection and MediaCodec for
  screen video; capture playback audio where Android and the source app permit.
- [ ] Decode and render the media stream in the onn receiver app.
- [ ] Build both modules and fix any platform/API issues once Gradle and the
  Android SDK are available.
- [ ] Test sideloading and Wi-Fi Direct support on the exact onn model.
- [ ] Test phone Wi-Fi STA plus Wi-Fi Direct concurrency on the target phone;
  do not claim upstream internet remains available unless verified.
- [ ] Verify the TV gets no internet route, and document DRM-protected content
  and playback-audio capture limitations.

The current environment could not edit the existing phone activity or run an
Android build, and no onn device or target phone was available for hardware
validation.
