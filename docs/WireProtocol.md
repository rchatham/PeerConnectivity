# PeerConnectivity wire protocol (Network backend, version 2)

This is the on-the-wire contract shared by the Swift `.networkFramework` backend and the Android
library in [`android/`](../android). It was written from the Swift sources; where this document
and the code disagree, the code wins and this document is the bug. Golden values for every
section below live in [`interop/vectors.json`](../interop/vectors.json) and are checked by both
`PeerConnectivityTests/PeerWireVectorTests.swift` and
`android/peerconnectivity-core/.../WireVectorTests.kt`. Change a vector, and both sides must pass.

MultipeerConnectivity is Apple-only and is not part of this protocol.

## Discovery (DNS-SD / Bonjour)

- **Service type**: `_<serviceType>._tcp`, unless `serviceType` already has that form. Valid
  service types are 1–15 characters of `[a-z0-9-]` with at least one letter and no leading,
  trailing or doubled hyphen.
- **Instance name**: chosen by the platform (device name on Apple, the display name on
  Android). Peers are identified by the TXT record, never by the instance name.
- **TXT record**:

  | Key | Value |
  |---|---|
  | `pc-id` | Per-launch identifier, an uppercase UUID string. Non-empty, ≤180 UTF-8 bytes. |
  | `pc-name` | Display name, ≤247 bytes in TXT (≤63 accepted in the handshake). |
  | `pc-v` | `2`. Records with any other version are ignored. |
  | app keys | Printable ASCII without `=`, never starting with `pc-` (any case); each `key=value` ≤255 bytes. |

  Reserved keys override app keys. Remote reserved or malformed app entries are dropped. TXT
  data is public and unauthenticated.
- A changed record on the same instance counts as one peer lost and another found.

## Transport security

Every peer in a session must use the same mode.

| Mode | Swift | Android |
|---|---|---|
| Unauthenticated | `.unauthenticated`: plain TCP | `PeerNetworkSecurity.Unauthenticated` |
| Pre-shared key | `.preSharedKey(key)` | `PeerNetworkSecurity.PreSharedKey(key)` (BouncyCastle TLS) |
| Certificate | `.certificate(identity:)` | `PeerNetworkSecurity.Certificate(privateKey, chain, trustPolicy)` (platform TLS) |

**Pre-shared key**: TLS 1.2 only (Apple's external-PSK API cannot negotiate PSK in TLS 1.3).
The PSK is the raw key bytes, with identity `PeerConnectivity.NetworkFramework.PSK.v1` and no
identity hint. Apple's client offers only `TLS_PSK_WITH_AES_128_GCM_SHA256`,
`TLS_PSK_WITH_AES_256_GCM_SHA384`, `TLS_PSK_WITH_AES_256_CBC_SHA384` and
`TLS_PSK_WITH_AES_128_CBC_SHA256` (measured on macOS 27.2). Android offers and accepts the two
GCM suites; Apple and Android both settle on `TLS_PSK_WITH_AES_128_GCM_SHA256`. None of these
suites has forward secrecy: anyone who later learns the key can decrypt recorded traffic.

A server must not acknowledge the client's `status_request` extension in PSK mode. Apple's
client aborts with `decode_error` if it does.

**Certificate**: mutual TLS 1.3. Any non-empty peer chain completes TLS (TLS still proves key
possession); trust is decided after the identity handshake by the app's certificate policy,
within the handshake timeout. Both stacks fail closed: Android requires the policy as a
constructor argument, and Swift's certificate mode rejects every peer (with
`PeerConnectionError.certificatePolicyRequired`) unless the policy is `.custom(_:)`.

**TCP keepalive**: idle 30 s, interval 10 s, 3 probes.

## Framing

Every message on the secured stream is a frame:

```
[kind: u8][length: u32 big-endian][payload: length bytes]   length ≤ 1 MiB
```

| Kind | Name | Payload |
|---|---|---|
| 1 | data | App bytes |
| 2 | handshake | `{"protocolVersion":2,"identity":{"identifier":…,"displayName":…}}` |
| 3 | admitted | empty |
| 4 | invitation | `{"context":<base64>,"timeout":<seconds>}`, `context` omitted when absent |
| 5 | declined | empty |

An unknown kind or an oversized length ends the connection; the decoder never recovers.

## Admission

1. Both sides send a handshake as soon as the connection opens. The connecting (outbound) side
   follows it immediately with an invitation.
2. A handshake with another version, an invalid identifier or display name, or the receiver's own
   identity closes the connection. So does a second handshake, an invitation on an outbound
   connection, or a repeated or unsolicited `admitted`.
3. The inbound side decides the invitation (context ≤64 KiB, timeout > 0, clamped to 120 s) and,
   in certificate mode, the certificate. It then sends `admitted`, or `declined` and closes.
4. The outbound side sends `admitted` after the handshake (and the certificate decision).
5. A peer is connected only once it has both sent and received `admitted`. Data from peers not
   yet connected is dropped. Pending connections expire after 10 s or the invitation timeout.

**Simultaneous connections.** When both peers connect to each other, each keeps the outbound
connection if its own identifier sorts before the remote one (byte order), otherwise the
inbound one. Both sides therefore keep the connection opened by the smaller identifier. The
loser stays open for one handshake timeout, still delivering data, then closes without a
disconnect being reported.

Limits: 8 connected, 16 pending, 64 discovered peers.

## Payloads

- `sendData` sends a data frame with the raw bytes.
- `sendMessage` sends a data frame containing
  `{"type":<base64 of the UTF-8 type name>,"payload":<base64 of the message JSON>}`. Receivers
  report both `receivedData` and `receivedMessage`. Swift's default type name is the Swift type
  name; set `messageType` explicitly for types shared with Android. Swift encodes `Date` as
  seconds since 2001-01-01 by default, not the Unix epoch.
- Swift's deprecated `sendEvent` uses `NSKeyedArchiver` and cannot be read on Android; Android
  apps still receive it as `ReceivedData`.

## Cross-stack check

`android/peerconnectivity-core/src/test/.../SwiftInteropTest.kt` runs the Kotlin manager against
a Swift `PeerConnectionManager` on the same Mac over real Bonjour (through `dns-sd`). Build a
small Swift executable that starts a `.networkFramework` manager on service type `pc-interop`
with a 32-byte key of `0x07` bytes and echoes `ping` → `pong` and `ChatMessage` → `echo …`, then:

```bash
SWIFT_PEER=/path/to/swiftpeer SWIFT_PEER_MODE=psk ./gradlew :peerconnectivity-core:test --tests '*SwiftInteropTest*' --rerun
```

Without `SWIFT_PEER` the test is skipped.
