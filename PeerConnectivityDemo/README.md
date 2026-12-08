# PeerConnectivity Demo

The demo exposes every transport backend, connection behavior, and backend-specific security without changing library defaults. Choose **Multipeer**, **Network**, **Bluetooth**, or **Both** (Wi-Fi and Bluetooth together), **Automatic** or **Require Invitation**, and a security mode before starting. It runs on iPhone, iPad, and the Mac (Mac Catalyst), so a Mac and an iPhone can test each other. Each backend remembers its choices while the app runs. Security and connection behavior are independent, and all related controls are disabled while networking runs.

## Security

### MultipeerConnectivity

- **Compatible** maps to `PeerSecurityConfiguration.default` (optional encryption).
- **Require Encryption** maps to `.encrypted` (required session encryption).

Neither mode authenticates individual peers in this demo. The manager has no local certificate identity and accepts all remote certificates, so even required encryption remains vulnerable to man-in-the-middle attacks.

### Network, Bluetooth, and Both

These backends share `PeerConnectionNetworkSecurity`, so the same choice applies to every link:

- **Unauthenticated** maps to `.unauthenticated` plaintext and is only for non-sensitive local testing.
- **Shared Key** maps to `.preSharedKey` only after strict Base64 validation succeeds. Network uses TLS 1.2 PSK; Bluetooth uses an authenticated, encrypted Noise channel.

Key input rejects whitespace and malformed Base64 and must decode to at least 32 bytes. Invalid input displays an inline error and blocks **Start**; it never silently downgrades to unauthenticated transport. A shared key authenticates membership in the shared-key group, not an individual person, device, account, or installation. Both peers must use identical key bytes.

**Generate Test Key** creates 32 bytes with `SecRandomCopyBytes`. The secure field disables autocorrection, spell checking, smart substitutions, and password autofill. Key material stays in memory, is excluded from logs/status/accessibility/export, and is never placed in Bonjour metadata. **Stop** preserves the current selection and key for restart. **Reset Demo** drops the demo's key references; this is not a claim of secure memory erasure.

Enter an identical key manually on both instances or use the debug-only launch argument below. The demo intentionally provides no copy/export action for keys.

## Connection behavior

- **Automatic** creates the selected backend's manager with `.automatic`.
- **Require Invitation** creates it with `.custom`; `PeerBrowserModel` supplies app-owned discovery state and explicit **Invite _peer name_** actions.

The manager keeps `invitationPolicy: .acceptAll`; the selector remains an independent connection-flow choice for every security mode and backend. **Bluetooth** and **Both** create the manager with `PeerConnectionManager(serviceType:links:)` from the `PeerConnectivityBluetooth` product.

The app target declares `NSLocalNetworkUsageDescription` and `_local._tcp` in `NSBonjourServices`, matching `serviceType: "local"`, and `NSBluetoothAlwaysUsageDescription`. The Mac Catalyst build is sandboxed with the Bluetooth and network client/server entitlements (`PeerConnectivityDemo.entitlements`). Adopting apps must declare equivalent values for every service type in their own target.

## Launch arguments

| Argument | Effect |
|---|---|
| `PCNetworkBackend` | Select Network.framework. Without a backend argument, MultipeerConnectivity remains selected. |
| `PCBluetoothBackend` | Select Bluetooth LE. |
| `PCBothBackends` | Select Wi-Fi and Bluetooth together. |
| `PCAutomatic` | Select **Automatic** connection behavior instead of the backend's default. |
| `PCAutoStart` | Start advertising and browsing after launch. Invalid TLS input still blocks Start. |
| `PCDisplayName <name>` | Use a deterministic local display name. |
| `PCNetworkPSKBase64 <value>` | **Debug builds only:** select **Shared Key** (and Network, if Multipeer was selected) and validate the supplied Base64 key. |

Example for two debug instances (replace the placeholder with the same test value on each process):

```text
PCNetworkBackend PCNetworkPSKBase64 <test-base64> PCAutoStart PCDisplayName Alice
PCNetworkBackend PCNetworkPSKBase64 <test-base64> PCAutoStart PCDisplayName Bob
```

Process arguments can be inspected by local tooling and are not production secret storage. This argument is only a debug test-transfer convenience. Never place a production key in arguments, source, screenshots, logs, or the app bundle.

## Validation flow

1. Run two instances and select the same backend, security mode, and compatible connection behavior.
2. For **Shared Key**, enter the same valid 32+-byte Base64 key on both instances.
3. Tap **Start**. For **Require Invitation**, tap an enabled invite action after discovery.
4. Wait for **Connected**, then exchange typed messages or raw data.
5. Confirm malformed/short/mismatched keys do not establish a session and no key material appears in logs.

Use physical devices for Local Network permission, Bluetooth, and release-topology validation; Bluetooth does not run in the Simulator. The Network backend needs Wi-Fi turned on: its peer-to-peer opt-in does not guarantee a particular interface and is not a Bluetooth transport. Network, Bluetooth, and Both do not support the demo resource exercise; that action reports the unsupported-operation error.

Multipeer is not wire-compatible with the others. Network and Bluetooth peers each reach a **Both** peer over their own radio, but not each other.

## Testing between a Mac and an iPhone

<img src="../docs/images/demo-wifi-bluetooth.png" alt="The demo with Both (Wi-Fi + Bluetooth) selected" width="280">

Run the demo on the Mac with the **My Mac (Mac Catalyst)** destination and on the iPhone with the phone selected (Developer Mode on, phone unlocked). Allow Local Network and Bluetooth access when asked on each device.

Keep the iPhone demo in front: peers are only reachable while the app is active. The demo keeps the screen awake while it is networking, but switching to another app suspends it, including to follow a remote session on the same phone, and the Mac then drops it (step 6). Follow along on the Mac.

To turn the iPhone's Wi-Fi radio off mid-test, use **Airplane Mode** in Control Center, then turn Bluetooth back on there; Control Center does not suspend the app. The Control Center Wi-Fi button only disconnects from the network and leaves peer-to-peer Wi-Fi running, and opening Settings suspends the demo. Before a test starts, Settings is fine.

1. **Bluetooth with Wi-Fi off.** Turn Wi-Fi off on both. Select **Bluetooth** and **Automatic** on both and tap **Start**. Each should discover the other, then show **Connected**; send a message each way.
2. **Lost peer.** Tap **Stop** on the iPhone. About 5 seconds later the Mac's log should show the peer lost and **Discovered** should clear.
3. **Shared key.** Select **Shared Key** on both with the same key (pass it with `PCNetworkPSKBase64` in each scheme's launch arguments rather than typing it). Repeat step 1. Then use different keys on each: they still discover each other but never connect.
4. **Both radios.** Turn Wi-Fi on for both and select **Both**. Connect and send a message. Turn the iPhone's Wi-Fi off with Airplane Mode as above: the peer must stay **Connected** (no disconnect in the log) and messages keep arriving over Bluetooth. Turn Wi-Fi back on; the side that invited reconnects over Wi-Fi by itself.
5. **Bluetooth off.** With **Bluetooth** selected, turn Bluetooth off on one device and tap **Start**: the log should show a browsing or advertising error rather than a silent wait.
6. **Suspended peer.** While connected, switch the iPhone to another app. The Mac shows the peer lost after about 5 seconds and disconnected within about 35. With **Bluetooth** alone, the Mac's log says the peer "did not answer a keepalive".
7. **Restart.** Relaunch the iPhone app, which gives it a new identity. The Mac drops the old instance and lists the new one once, connected within a few seconds. Over Wi-Fi, a killed app's old connection can linger for up to a minute until TCP keepalive notices.

Note the devices, OS versions, and results of each step when reporting.

For scripted runs, both apps print `PeerConnectivityDemo ...` lines for start, found and lost peers, the nearby list, connection changes and received messages. Launch the Mac app with `open -n --stdout <file> --stderr <file> --env NSUnbufferedIO=YES <app> --args ...` and the iPhone app with `xcrun devicectl device process launch --device <id> --terminate-existing <bundle id> ...`, passing `PCAutomatic PCAutoStart` and a backend argument, so neither side needs a tap. The iPhone must be unlocked for `devicectl` to launch it.

See the [Network backend guide](../NetworkBackendGuide.md) for production guidance and limitations.
