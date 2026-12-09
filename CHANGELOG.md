# Changelog

* **Unreleased** Add peer security configuration
  - New: `PeerSecurityConfiguration`, `PeerCertificatePolicy`, and `PeerInvitationPolicy` for explicit session security and invitation handling
  - New: `PeerDiscoveryInfo` support for advertised discovery metadata
  - New: `foundPeerWithDiscoveryInfo` event case in `PeerConnectionEvent`; callers with exhaustive switches should handle this case or include `default`
  - New: `PeerConnectivityUI` browser peer filtering with discovery metadata
  - Compatibility: `foundPeer` remains emitted alongside `foundPeerWithDiscoveryInfo`, so listeners should handle one discovery event to avoid processing the same peer twice
  - Compatibility: automatic non-manual invitation policies still emit `.receivedInvitation` for observation, but the event handler is a no-op and policy decisions remain authoritative
  - Compatibility: listener registration now observes future connection events only instead of replaying the responder's most recently stored event; state-oriented internal observables still replay their current value
  - New: `PeerConnectionError`; the Network backend now reports listener and browser failures, Local Network denial, and listener creation errors through `.error`
  - New: `PeerConnectionManager.setAdvertisingEnabled(_:)` toggles discoverability without ending the session or dropping connections on both backends
  - Network backend: `startBrowsingOnly()` no longer publishes a Bonjour service, and `.lostPeer` is now emitted when a peer's advertisement disappears (Bonjour removal results carry no TXT record, so peers are resolved by endpoint)
  - Network backend: app `discoveryInfo` is published in the Bonjour TXT record and surfaced in `.foundPeerWithDiscoveryInfo`; new `PeerConnectionManager.isValidNetworkDiscoveryInfo(_:)` and `PeerConnectionError.invalidDiscoveryInfo`
  - Network backend: invitations now carry `context`, honor `timeout`, and are admitted by the invitee's connection type and `invitationPolicy`; `.inviteOnly` and `.custom` apps must answer `.receivedInvitation`. Previously, inbound Network connections bypassed the policy
  - Network backend (wire-breaking): protocol version 2 adds invitation and two-sided admission frames; version 1 peers are rejected
  - New: `PeerConnectionNetworkSecurity.certificate(identity:)` for mutual TLS 1.3 under `.networkFramework`; peer certificates go through `certificatePolicy` and `.receivedCertificate`, and peers connect only after both sides accept
  - New: `sendData(_:toPeers:completion:)` and `sendMessage(_:toPeers:completion:)` report per-peer send failures on both backends (local processing, not delivery); `PeerConnectionError.peerNotConnected` for targeted peers without a Network connection
  - Network backend: discovery tracks at most 64 peers, and TCP keepalive detects dead peers in about 60 seconds; `.lostPeer` is no longer emitted for peers that were never reported found
  - Fixed: Network backend certificate mode no longer stalls connections when `trustd` is slow; the TLS verify block reads the peer chain from the TLS metadata instead of calling `SecTrustGetCertificateCount`
  - Fixed: Network backend now reports `.lostPeer` when a peer stops advertising and Bonjour hands its service name to another advertiser, which happens when devices share a default name. Bonjour reports that as changed metadata rather than a removal, so the peer was never lost and inviting it could connect to whoever took over the name
  - Fixed: when two peers invite each other at the same moment, neither reports the other disconnected and connected again within a second. Each side keeps the one connection the tie-break prefers; the losing duplicate now stays open for one handshake timeout (10 seconds by default) instead of closing at once, so the other side can finish switching to the winner, and data already sent on the loser still arrives
  - Packaging: the core target now links both Network.framework and MultipeerConnectivity.framework
  - New: `PeerConnectivityBluetooth` SwiftPM product with `PeerConnectionManager(bluetoothServiceType:)`, a Core Bluetooth backend so nearby peers connect with Wi-Fi off. It takes the same `PeerConnectionNetworkSecurity` as the Network backend: plaintext, pre-shared key (Noise NNpsk0 with forward secrecy) or certificates (Noise NN plus signed certificates, trust left to `certificatePolicy`). Peers are reported lost after `lostPeerTimeout` (default 5 seconds) without an advertisement. A link sends a keepalive after 10 quiet seconds and closes after 30 seconds with nothing from the peer, so a peer whose app is suspended or killed disconnects in 30 to 35 seconds, in line with TCP keepalive on the Network backend; without it, the system kept such a link open for minutes. Apps need `NSBluetoothAlwaysUsageDescription`; data streams and resource transfer are not supported
  - New: `PeerConnectionBackend.bluetooth` and `PeerBluetoothError`; callers with exhaustive switches over `PeerConnectionBackend` should handle the new case or include `default`. Passing `.bluetooth` to `init(serviceType:...backend:)` traps; use the Bluetooth product's initializer
  - Packaging: the internal transport seam now uses Swift `package` access so a transport can live in its own SwiftPM product; the Xcode project and podspec pass `-package-name PeerConnectivity`. No public API change
  - Tooling: the Swift package manifest uses Swift tools 6.0, so SwiftPM consumers need a Swift 6 toolchain (Xcode 16 or newer); the library remains compiled in Swift 5 language mode
  - Platforms: the minimum supported versions increase to iOS 13 and macOS 10.15; CocoaPods consumers need an Xcode version with those platform SDKs (Xcode 11 or newer)
  - New: Android library in `android/` (Kotlin, API 29+). Android peers join `.networkFramework` sessions with iPhones and Macs on the same Wi-Fi network: NSD discovery, the same frames, admission and tie-break, and all three security modes. Pre-shared-key mode uses BouncyCastle TLS because Android has no TLS-PSK. `sendEvent` payloads arrive on Android only as raw data. See `docs/WireProtocol.md`; Bluetooth is not yet supported on Android

* **0.7.0** Fixed deprecated NSKeyedUnarchiver and added modern type-safe messaging API
  - Fixed: Replaced deprecated `NSKeyedUnarchiver.unarchiveObject(with:)` with secure coding API
  - New: `PeerMessage` protocol for type-safe, Codable-based messaging
  - New: `sendMessage(_:toPeers:)` method for sending typed messages
  - New: `receivedMessage` event case in `PeerConnectionEvent`
  - New: `observeMessages(ofType:forKey:listener:)` for type-safe message listening
  - Deprecated: `sendEvent(_:toPeers:)` - use `sendMessage` instead
  - Deprecated: `observeEventListenerForKey(_:listener:)` - use `observeMessages` instead
  - Legacy APIs remain functional for backward compatibility

* **0.6.0** Updated to Swift 5.0

* **0.4.1** Swift 3 and iOS 10 compatibility

* **0.5.0** Changed instances of AnyObject to Any

* **0.5.1** Lowered iOS target to 8.0+

* **0.5.2** Added shortcut method for listening to events

* **0.5.3** Fixed documentation issue

* **0.5.4** Added listening for nearby devices changed
