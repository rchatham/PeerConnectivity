# PeerConnectivity for Android

A Kotlin port of PeerConnectivity's Network backend. Android peers discover and connect to
iPhones, iPads and Macs running `PeerConnectionManager(..., backend: .networkFramework)`, and to
each other, over a shared Wi-Fi network. The wire format is specified in
[docs/WireProtocol.md](../docs/WireProtocol.md).

| Module | Contents |
|---|---|
| `peerconnectivity-core` | Pure Kotlin/JVM: frames, admission, TLS, `PeerConnectionManager`. Tested on the JVM. |
| `peerconnectivity` | Android library: NSD discovery, main-thread callbacks, TCP keepalive. |
| `sample` | App that talks to the iOS `PeerConnectivityDemo` in Network mode. |

<img src="../docs/images/android-sample.png" alt="Android sample app after Start" width="300">

## Usage

```kotlin
val manager = PeerConnectionManager(
    context,
    serviceType = "local",                                  // same as iOS
    security = PeerNetworkSecurity.PreSharedKey(key),       // same 32+ random bytes as iOS
)
manager.listenOn("app") { event ->
    when (event) {
        is PeerConnectionEvent.DevicesChanged -> updatePeers(event.connectedPeers)
        is PeerConnectionEvent.ReceivedMessage -> handle(event.messageType, event.data)
        else -> Unit
    }
}
manager.start()
manager.sendMessage("demo.text", """{"text":"hi","sentAt":0,"senderDisplayName":"Pixel"}""".toByteArray())
```

Foreground listeners run on the main thread; pass `performListenerInBackground = true` to run a
listener in order on a library thread instead. Call `stop()` when done.

`sendMessage(type, json)` matches Swift's `sendMessage`/`observeMessages`: `type` must equal the
Swift type's `messageType`, and the JSON must decode as that type. Swift encodes `Date` as
seconds since 2001-01-01 unless the type says otherwise.

## Setup

- Permissions `INTERNET`, `ACCESS_WIFI_STATE` and `CHANGE_WIFI_MULTICAST_STATE` are merged from
  the library manifest.
- Pre-shared-key mode uses BouncyCastle (`bctls`, `bcprov`) because Android's TLS stack has no
  TLS-PSK. Its jars repeat some license files, so apps need:

  ```kotlin
  android {
      packaging {
          resources.excludes += setOf("META-INF/LICENSE.md", "META-INF/NOTICE.md",
              "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
      }
  }
  ```

## Differences from iOS

- Wi-Fi LAN only: no Bluetooth yet, and no peer-to-peer Wi-Fi (Android has no AWDL), so both
  devices must share a network that allows multicast DNS.
- No MultipeerConnectivity: streams, resources, browser UI and `sendEvent` are not available.
  Swift `sendEvent` payloads arrive as `ReceivedData`.
- Pre-shared-key TLS uses the suites Apple offers, none of which has forward secrecy.

## Build and test

```bash
./gradlew :peerconnectivity-core:test :peerconnectivity:assembleRelease :sample:assembleDebug lint
```

The core tests check `interop/vectors.json` (also checked by the Swift tests) and run two
managers over real sockets in every security mode. `SwiftInteropTest` additionally runs against
the Swift library on a Mac when `SWIFT_PEER` is set; see the wire protocol document.
