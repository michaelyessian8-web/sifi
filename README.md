# Sifi Repeater

Sifi Repeater is an Android Wi-Fi Direct proxy prototype. The phone creates a
Wi-Fi Direct group and hosts HTTP CONNECT and SOCKS5 TCP proxies for connected
group members.

## Current prototype

- Start or stop a Wi-Fi Direct group from the app.
- Display the connected Wi-Fi Direct peer devices.
- Serve an HTTP proxy on port `8080` and a SOCKS5 TCP proxy on port `1080`.
- Bind proxy listeners only to the Wi-Fi Direct group-owner interface.
- Smooth the phone's upstream Wi-Fi RSSI and negotiated link-rate readings.
- Compare manually measured placement spots using five signal samples each.
- Run an on-demand, low-data TCP connection-latency check for the active route.

Clients must configure their own applications or device proxy settings. This
does not provide transparent tethering: apps that ignore proxy settings and
UDP traffic (including SOCKS5 UDP ASSOCIATE) are not supported. The Android
device's VPN may route proxy outbound connections through its tunnel, but VPN
apps can block local-network access or exclude app traffic, so this must be
tested with the specific VPN and device.

Wi-Fi Direct group membership is protected by Android's group credentials.
Only share those credentials with trusted clients. The prototype does not
decrypt HTTPS traffic, provide AI-based threat detection, or guarantee that
every VPN allows the proxy to accept local connections. Placement readings
describe the phone's upstream Wi-Fi association; some phones drop that
association while hosting Wi-Fi Direct. The app cannot inspect every client's
RSSI or control router channels, transmit power, or device-specific radio
behavior. Link speed is a negotiated estimate, and the latency check measures
TCP connection setup rather than streaming throughput.

## Build

Open this project in Android Studio and allow Gradle sync. Build and run the
`app` module on an Android device with Wi-Fi Direct support. Emulators generally
do not provide useful Wi-Fi Direct testing.

## Sifi Receiver compatibility prototype

The `receiver` module is a separate Android TV app intended to be sideloaded on
the onn device. It can scan for nearby Wi-Fi Direct devices and request a
connection to the phone's group. This is only a connectivity probe: screen
capture, audio/video transport, and TV playback have not been implemented.

The onn model must expose Android Wi-Fi Direct APIs. The phone must also support
keeping its upstream Wi-Fi connection while using Wi-Fi Direct for the TV.
Neither capability can be assumed without testing the actual devices. The
receiver's Wi-Fi Direct group does not provide internet routing to the TV.
