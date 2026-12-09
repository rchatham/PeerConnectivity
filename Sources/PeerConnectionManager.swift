//
//  PeerConnectionManager.swift
//  PeerConnectivity
//
//  Created by Reid Chatham on 12/23/15.
//  Copyright © 2015 Reid Chatham. All rights reserved.
//

import Foundation
import MultipeerConnectivity

/// Transfers an immutable value across a known dispatch-queue boundary.
fileprivate final class SendableTransfer<Value> : @unchecked Sendable {
    fileprivate let value : Value

    fileprivate init(_ value: Value) {
        self.value = value
    }
}

/// Transfers a weak reference across a known dispatch-queue boundary.
fileprivate final class WeakSendableTransfer<Value: AnyObject> : @unchecked Sendable {
    fileprivate weak var value : Value?

    fileprivate init(_ value: Value?) {
        self.value = value
    }
}

/**
 The service type describing the channel over which connections are made.

 MultipeerConnectivity service types must be short Bonjour-style identifiers. Use
 `PeerConnectionManager.isValidServiceType(_:)` to validate caller-provided values.
 */
public typealias ServiceType = String

/**
 Discovery metadata advertised over Bonjour TXT records.

 Treat discovery info as public, unauthenticated metadata. Do not include secrets, tokens,
 emails, stable user IDs, or sensitive device information. Prefer non-secret values such as
 protocol versions, capability flags, or non-secret room/session labels.
 */
public typealias PeerDiscoveryInfo = [String:String]

/**
 Struct representing specified keys for configuring a connection manager.
 */
public struct PeerConnectivityKeys {}

// MARK: - Modern Type-Safe Messaging API

/**
 Protocol for type-safe peer-to-peer messages.

 Conform your message types to this protocol to use the modern `sendMessage`/`observeMessages` API
 instead of the legacy `[String:Any]` dictionary-based messaging.

 Example:
 ```swift
 struct ChatMessage: PeerMessage {
     let text: String
     let timestamp: Date
 }
 ```
 */
public protocol PeerMessage: Codable {
    /// Unique identifier for this message type, used for routing on the receiving end.
    static var messageType: String { get }
}

extension PeerMessage {
    /// Default implementation uses the type name as the message type identifier.
    public static var messageType: String {
        return String(describing: Self.self)
    }
}

/**
 Backend implementation used by `PeerConnectionManager`.

 The default backend is `.multipeerConnectivity`, preserving existing runtime behavior.
 The `.networkFramework` backend is an opt-in migration path. It supports Bonjour
 discovery, automatic/custom peer connection, reliable `Data`, and `PeerMessage`
 exchange. MultipeerConnectivity browser UI, data streams, resource transfer, and
 their receive events remain MultipeerConnectivity-only in the current migration;
 app-provided discovery metadata is not supported. Use
 `networkSecurity: .preSharedKey(_:)` with `.networkFramework` to require an
 authenticated encrypted connection.
 */
public enum PeerConnectionBackend : Equatable {
    /**
     Use Apple's MultipeerConnectivity framework. This is the default backend.
     */
    case multipeerConnectivity
    /**
     Use Apple's Network framework. This backend is experimental and currently supports
     discovery, automatic/custom peer connection, reliable data transport, and
     `PeerMessage` exchange only. App-provided `discoveryInfo` is ignored, and discovery
     events report `nil` metadata.
     */
    case networkFramework
    /**
     Use Bluetooth LE through Core Bluetooth, so peers connect with Wi-Fi turned off. It
     supports the same discovery, connection, data, `PeerMessage` and security features as
     `.networkFramework`.

     This backend lives in the `PeerConnectivityBluetooth` product so apps that do not use it
     never link Core Bluetooth. Create the manager with
     `PeerConnectionManager(serviceType:links:)` from that product, passing `.bluetooth`;
     passing `.bluetooth` to `init(serviceType:...backend:)` is a programmer error.
     */
    case bluetooth
    /**
     Use the Network framework and Bluetooth LE at the same time. A peer reachable over both
     radios is connected over both and reported once, and stays connected while either link is
     up. Create the manager with `PeerConnectionManager(serviceType:links:)` from the
     `PeerConnectivityBluetooth` product, passing `.all`.
     */
    case networkFrameworkAndBluetooth
}

/**
 Security configuration for Network framework connections.
 */
public enum PeerConnectionNetworkSecurity : Equatable {
    /**
     Use plaintext TCP with no authentication. This mode is available only as migration
     scaffolding and must not be used for sensitive data.
     */
    case unauthenticated
    /**
     Use TLS 1.2 with a pre-shared key. Apple's external PSK API does not support TLS 1.3,
     so negotiation is pinned to TLS 1.2 with no protocol or plaintext fallback. Peers must
     be initialized with the same non-empty key to connect successfully.
     */
    case preSharedKey(Data)
    /**
     Use mutual TLS 1.3 with certificate identities. Each peer presents `identity`, and
     connections fail unless the remote peer presents a certificate too.

     TLS proves the remote peer holds the private key for the certificate it presents.
     Whether that certificate is trusted is decided by
     `PeerSecurityConfiguration.certificatePolicy`, which receives the remote certificate
     chain after the peer's identity handshake and before the peer is reported connected.
     The decision must be made within the Network handshake timeout (10 seconds).
     A `.receivedCertificate` event is emitted for observation, matching MultipeerConnectivity.

     - Important: Certificate mode fails closed. `.acceptAll` and `.requireCertificate`
       (including the `.default` and `.encrypted` configurations) make no trust decision here,
       so every peer is rejected and `.error(PeerConnectionError.certificatePolicyRequired)` is
       emitted. Use `.custom(_:)` to pin or validate certificates; accepting any certificate
       holder takes an explicit `.custom { _, _, decide in decide(true) }`.
     */
    case certificate(identity: SecIdentity)
}

/**
 Enum represeting available connection types. `.automatic`, `.inviteOnly`, `.custom`.
 */
public enum PeerConnectionType : Int {
    /**
     Connection type where all available devices attempt to connect automatically.
     */
    case automatic = 0
    /**
     Connection type providing the browser view controller and advertiser assistant giving the user the ability to handle connections with nearby peers.

     With `.networkFramework`, this mode starts without MultipeerConnectivity UI; use
     `.foundPeer` / `.lostPeer` events and `invitePeer(_:withContext:timeout:)` from app UI.
     */
    case inviteOnly
    /**
     No default connection implementation is given allowing full control for determining approval of connections using custom algorithms.
     */
    case custom
}

fileprivate enum PeerConnectionStartupMode {
    case advertisingAndBrowsing
    case browsingOnly
    case advertisingOnly
}

/**
 Functional wrapper for Apple's MultipeerConnectivity framework.
 
 Initialize a PeerConnectionManager to enable mesh-networking over Wi-Fi, including peer-to-peer Wi-Fi when no shared network is available. Configure the networking protocol of the session and then start to begin connecting to nearby peers.
 */
public class PeerConnectionManager {
    
    // MARK: Static
    /**
     Access to shared connection managers by their service type.
     */
    public fileprivate(set) static var shared : [ServiceType:PeerConnectionManager] = [:]

    /**
     Returns whether a service type satisfies MultipeerConnectivity's documented constraints.

     Valid service types are 1 to 15 characters, contain only ASCII lowercase letters,
     numbers, and hyphens, include at least one letter, do not begin or end with a hyphen,
     and do not contain consecutive hyphens. Invalid values may cause
     MultipeerConnectivity objects to fail during initialization.

     - parameter serviceType: Service type string to validate.
     - Returns: `true` when the service type matches the supported format.
     */
    public static func isValidServiceType(_ serviceType: ServiceType) -> Bool {
        guard !serviceType.isEmpty && serviceType.count <= 15 else { return false }
        guard serviceType.first != "-" && serviceType.last != "-" else { return false }
        guard !serviceType.contains("--") else { return false }

        var containsLetter = false
        for scalar in serviceType.unicodeScalars {
            switch scalar.value {
            case 45, 48...57:
                continue
            case 97...122:
                containsLetter = true
            default:
                return false
            }
        }
        return containsLetter
    }

    /**
     Validates discovery info for the `.networkFramework` backend.

     Keys must be non-empty printable ASCII without `=`, must not start with the reserved
     `pc-` prefix (case-insensitive), and each `key=value` entry must fit in 255 UTF-8 bytes.
     Keep the whole record small (Apple recommends under 400 bytes) for reliable discovery.

     - parameter discoveryInfo: Discovery metadata to validate.
     - Returns: `true` when the Network backend can publish every entry.
     */
    public static func isValidNetworkDiscoveryInfo(_ discoveryInfo: PeerDiscoveryInfo) -> Bool {
        return PeerNetworkDiscoveryInfo.isValidAppInfo(discoveryInfo)
    }
    
    // MARK: Properties
    /**
     The connection type for the connection manager. (ex. `.automatic`, `.inviteOnly`, `.custom`)
     */
    public let connectionType : PeerConnectionType

    /**
     The backend implementation used by this connection manager.

     The default value is `.multipeerConnectivity`. The `.networkFramework` backend is
     opt-in; browser UI, stream/resource sends, stream/resource receive events, and
     app-provided discovery metadata remain MultipeerConnectivity-only in the current migration.
     */
    public let backend : PeerConnectionBackend

    /**
     Security configuration used by Network framework connections.

     This value is ignored by the MultipeerConnectivity backend.
     */
    public let networkSecurity : PeerConnectionNetworkSecurity
    
    /**
     Access to the local peer representing the user.
     */
    public let peer : Peer

    /**
     Security settings used to create the underlying MultipeerConnectivity session.
     */
    public let securityConfiguration : PeerSecurityConfiguration

    /**
     Public discovery metadata advertised to nearby browsers.

     This metadata is unauthenticated and visible to nearby peers. Do not include secrets,
     tokens, emails, stable user IDs, or sensitive device information.

     - Note: With `.networkFramework`, entries are published in the Bonjour TXT record beside
     PeerConnectivity's reserved `pc-` keys. Invalid entries stop advertising with
     `PeerConnectionError.invalidDiscoveryInfo`; see `isValidNetworkDiscoveryInfo(_:)`.
     */
    public let discoveryInfo : PeerDiscoveryInfo?

    /**
     Policy used to decide whether incoming invitations are accepted in `.automatic` mode.

     Invitation context is unauthenticated metadata received before session establishment.
     Do not treat it as trusted or include raw secrets.
     */
    public let invitationPolicy : PeerInvitationPolicy
    
    /**
     Returns the peers that are connected on the current session.
     */
    public var connectedPeers : [Peer] {
        return session.connectedPeers
    }

    /**
     The MultipeerConnectivity session used by this connection manager, when available.

     Use this property to feature-detect APIs that require MultipeerConnectivity. It returns
     `nil` for the Network framework backend.
     */
    public var availableMultipeerSession : MCSession? {
        return (session as? MultipeerSessionTransport)?.multipeerSession
    }

    /**
     The MultipeerConnectivity session used by this connection manager.

     This is exposed for platform-specific helper packages such as `PeerConnectivityUI`.
     Existing callers retain the original non-optional API and behavior. New code that can
     use the Network framework backend should feature-detect with `availableMultipeerSession`.

     - Warning: Only available when `backend == .multipeerConnectivity`. Accessing this
     property with `.networkFramework` is a programmer error.
     */
    public var multipeerSession : MCSession {
        guard let session = availableMultipeerSession else {
            fatalError("PeerConnectivity: multipeerSession is only available for MultipeerConnectivity transports")
        }
        return session
    }

    /**
     The service type used by this connection manager.

     This is exposed for platform-specific helper packages such as `PeerConnectivityUI`.
     */
    public var peerServiceType : ServiceType {
        return serviceType
    }
    
    /**
     Nearby peers available for connecting. 
     
     - Note: Can be observed by listening for PeerConnectivityEvent.nearbyPeersChanged(foundPeers:).
     */
    public fileprivate(set) var foundPeers: [Peer] = [] {
        didSet {
            emit(.nearbyPeersChanged(foundPeers: foundPeers))
        }
    }
    
    
    // Private
    fileprivate let serviceType : ServiceType
    fileprivate var startupMode : PeerConnectionStartupMode = .advertisingAndBrowsing
    
    fileprivate let observer = Observable<PeerConnectionEvent>(.ready)
    
    fileprivate let sessionObserver = Observable<PeerSessionEvent>(.none)
    fileprivate let browserObserver = Observable<PeerBrowserEvent>(.none)
    fileprivate let advertiserObserver = Observable<PeerAdvertiserEvent>(.none)
    fileprivate let advertiserAssisstantObserver = Observable<PeerAdvertiserAssisstantEvent>(.none)
    
    fileprivate let session : PeerSessionTransport
    fileprivate let browser : PeerBrowserTransport
    fileprivate let advertiser : PeerAdvertiserTransport
    fileprivate let advertiserAssisstant : PeerAdvertiserAssisstantTransport
    fileprivate let transportEventGenerationLock = NSLock()
    fileprivate var transportEventGeneration = 0
    
    fileprivate let responder : PeerConnectionResponder
    
    
    // MARK: Initializer
    /**
     The display name used when an initializer is not given one: the computer's name on macOS,
     and the local host name elsewhere.

     It is read without a network lookup. `ProcessInfo.hostName` resolves the name over DNS, which
     with Wi-Fi off can block an app's launch long enough for iOS to terminate it, exactly when a
     Bluetooth app is most likely to be offline.
     */
    public static var defaultDisplayName : String {
        #if os(macOS)
        if let computerName = Host.current().localizedName, !computerName.isEmpty {
            return computerName
        }
        #endif
        var buffer = [CChar](repeating: 0, count: 256)
        guard gethostname(&buffer, buffer.count) == 0 else { return "Peer" }
        let hostName = String(cString: buffer)
        return hostName.isEmpty ? "Peer" : hostName
    }

    /**
     Initializer for a connection manager. Requires the requested service type. If the connectionType and displayName are not specified the connection manager defaults to .Automatic and `defaultDisplayName`. The `PeerConnectivityUI` product provides an iOS convenience initializer that uses the current device name.
     
     - parameter serviceType: The requested service type describing the channel on which peers are able to connect. Use `isValidServiceType(_:)` to validate caller-provided values before initialization.
     - parameter connectionType: Takes a PeerConnectionType case determining the default behavior of the framework.
     - parameter displayName: The local user's display name to other peers. Display names are visible to nearby peers; empty or overlong values are sanitized to a non-empty maximum of 63 UTF-8 bytes.
     - parameter securityConfiguration: Security settings used to create the underlying MultipeerConnectivity session.
     - parameter discoveryInfo: Public, unauthenticated metadata advertised to nearby browsers.
       With `.networkFramework`, it is published in the Bonjour TXT record; validate it with
       `isValidNetworkDiscoveryInfo(_:)`.
     - parameter invitationPolicy: Policy used to decide whether incoming invitations are accepted in `.automatic` mode.
     - parameter backend: Backend implementation to use. Defaults to `.multipeerConnectivity`.
     - parameter networkSecurity: Security configuration for `.networkFramework`. Defaults to
       `.unauthenticated` for source compatibility; use `.preSharedKey(_:)` for authenticated
       encrypted Network framework sessions.
     
     - Returns: A fully initialized `PeerConnectionManager`.
     */
    public convenience init(serviceType: ServiceType,
                connectionType: PeerConnectionType = .automatic,
                displayName: String = PeerConnectionManager.defaultDisplayName,
                securityConfiguration: PeerSecurityConfiguration = .default,
                discoveryInfo: PeerDiscoveryInfo? = nil,
                invitationPolicy: PeerInvitationPolicy = .acceptAll,
                backend: PeerConnectionBackend = .multipeerConnectivity,
                networkSecurity: PeerConnectionNetworkSecurity = .unauthenticated) {
        self.init(serviceType: serviceType,
            connectionType: connectionType,
            displayName: displayName,
            securityConfiguration: securityConfiguration,
            discoveryInfo: discoveryInfo,
            invitationPolicy: invitationPolicy,
            backend: backend,
            networkSecurity: networkSecurity,
            transportFactory: PeerConnectionManager.transportFactory(for: backend, networkSecurity: networkSecurity),
            shouldRegisterSharedManager: true)
    }

    package convenience init(serviceType: ServiceType,
        connectionType: PeerConnectionType = .automatic,
        displayName: String,
        securityConfiguration: PeerSecurityConfiguration = .default,
        discoveryInfo: PeerDiscoveryInfo? = nil,
        invitationPolicy: PeerInvitationPolicy = .acceptAll,
        backend: PeerConnectionBackend = .multipeerConnectivity,
        networkSecurity: PeerConnectionNetworkSecurity = .unauthenticated,
        transportFactory: PeerConnectionTransportFactory,
        registersSharedManager: Bool = false) {
        self.init(serviceType: serviceType,
            connectionType: connectionType,
            displayName: displayName,
            securityConfiguration: securityConfiguration,
            discoveryInfo: discoveryInfo,
            invitationPolicy: invitationPolicy,
            backend: transportFactory.backend,
            networkSecurity: networkSecurity,
            transportFactory: transportFactory,
            shouldRegisterSharedManager: registersSharedManager)
    }

    fileprivate init(serviceType: ServiceType,
        connectionType: PeerConnectionType,
        displayName: String,
        securityConfiguration: PeerSecurityConfiguration,
        discoveryInfo: PeerDiscoveryInfo?,
        invitationPolicy: PeerInvitationPolicy,
        backend: PeerConnectionBackend,
        networkSecurity: PeerConnectionNetworkSecurity,
        transportFactory: PeerConnectionTransportFactory,
        shouldRegisterSharedManager: Bool) {
        self.connectionType = connectionType
        self.backend = backend
        self.networkSecurity = networkSecurity
        self.serviceType = serviceType
        let sanitizedDisplayName = Peer.sanitizedDisplayName(displayName)
        switch backend {
        case .multipeerConnectivity:
            self.peer = Peer(displayName: sanitizedDisplayName)
        case .networkFramework, .bluetooth, .networkFrameworkAndBluetooth:
            self.peer = Peer(networkDisplayName: sanitizedDisplayName)
        }
        self.securityConfiguration = securityConfiguration
        self.discoveryInfo = discoveryInfo
        self.invitationPolicy = invitationPolicy

        session = transportFactory.makeSession(peer, securityConfiguration, sessionObserver)
        browser = transportFactory.makeBrowser(session, serviceType, browserObserver)
        advertiser = transportFactory.makeAdvertiser(session, serviceType, discoveryInfo, advertiserObserver)
        advertiserAssisstant = transportFactory.makeAdvertiserAssisstant(session,
                                                                         serviceType,
                                                                         discoveryInfo,
                                                                         advertiserAssisstantObserver)

        responder = PeerConnectionResponder(observer: observer)

        guard shouldRegisterSharedManager else { return }
        // Prevent mingling signals from the same device
        if let existing = PeerConnectionManager.shared[serviceType] {
            existing.stop()
            existing.removeAllListeners()
            PeerConnectionManager.shared[serviceType] = self
        }
    }

    deinit {
        stop()
        removeAllListeners()
        if let existing = PeerConnectionManager.shared[serviceType], existing === self {
            PeerConnectionManager.shared.removeValue(forKey: serviceType)
        }
    }

    internal var isUsingMultipeerConnectivityTransport : Bool {
        return session is MultipeerSessionTransport
    }

    internal var isUsingNetworkFrameworkTransport : Bool {
        if #available(iOS 13.0, macOS 10.15, *) {
            return session is NetworkPeerSessionTransport
        }
        return false
    }

    private static func transportFactory(for backend: PeerConnectionBackend,
        networkSecurity: PeerConnectionNetworkSecurity) -> PeerConnectionTransportFactory {
        switch backend {
        case .multipeerConnectivity:
            return .multipeerConnectivity
        case .networkFramework:
            if #available(iOS 13.0, macOS 10.15, *) {
                return .networkFramework(security: networkSecurity)
            }
            fatalError("PeerConnectivity: Network framework backend requires iOS 13.0 or macOS 10.15")
        case .bluetooth, .networkFrameworkAndBluetooth:
            fatalError("PeerConnectivity: Bluetooth backends are in the PeerConnectivityBluetooth product; "
                + "create the manager with PeerConnectionManager(serviceType:links:)")
        }
    }

    /**
     Whether certificate trust must come from an explicit decision. Network and Bluetooth
     certificate mode always receives a proven chain, so `.acceptAll` and `.requireCertificate`
     would admit any certificate holder; they fail closed there instead.
     */
    internal var requiresExplicitCertificateTrust : Bool {
        guard backend != .multipeerConnectivity, case .certificate = networkSecurity else { return false }
        return true
    }

    internal func handleCertificate(peer: Peer, certificate: [Any]?, handler: @escaping (Bool) -> Void) {
        switch securityConfiguration.certificatePolicy {
        case .acceptAll where requiresExplicitCertificateTrust,
             .requireCertificate where requiresExplicitCertificateTrust:
            handler(false)
            emit(.error(PeerConnectionError.certificatePolicyRequired))
        case .acceptAll:
            handler(true)
        case .rejectAll:
            handler(false)
        case .requireCertificate:
            handler(certificate?.isEmpty == false)
        case .custom(let certificateHandler):
            certificateHandler(peer, certificate, handler)
        }

        emit(.receivedCertificate(peer: peer, certificate: certificate, handler: { _ in }))
    }

    /**
     Applies the connection type and invitation policy to an inbound invitation.

     - parameter decide: Backend-specific completion that admits (`true`) or declines the peer.
     */
    internal func handleInvitation(peer: Peer,
                                   context: Data?,
                                   decide: @escaping (Bool) -> Void) {
        let completeInvitation = decide

        guard connectionType == .automatic else {
            emit(.receivedInvitation(peer: peer,
                                     withContext: context,
                                     invitationHandler: completeInvitation))
            return
        }

        switch invitationPolicy {
        case .manual:
            emit(.receivedInvitation(peer: peer,
                                     withContext: context,
                                     invitationHandler: completeInvitation))
        case .acceptAll:
            emit(.receivedInvitation(peer: peer,
                                     withContext: context,
                                     invitationHandler: { _ in }))
            completeInvitation(true)
        case .rejectAll:
            emit(.receivedInvitation(peer: peer,
                                     withContext: context,
                                     invitationHandler: { _ in }))
            completeInvitation(false)
        case .custom(let invitationPolicy):
            emit(.receivedInvitation(peer: peer,
                                     withContext: context,
                                     invitationHandler: { _ in }))
            completeInvitation(invitationPolicy(peer, context))
        }
    }
}

extension PeerConnectionManager {
    // MARK: Using the PeerConnectionManager
    
    /**
     Start the connection manager with optional completion. Calling this initiates browsing and advertising using the specified connection type.
     
     - parameter completion: Called once session is initialized. Default is `nil`.
     */
    public func start(_ completion: (()->Void)? = nil) {
        startAdvertisingAndBrowsing(completion)
    }

    /**
     Start browsing and advertising with optional completion.

     - parameter completion: Called once session is initialized. Default is `nil`.
     */
    public func startAdvertisingAndBrowsing(_ completion: (()->Void)? = nil) {
        startupMode = .advertisingAndBrowsing
        startCurrentMode(completion)
    }

    /**
     Start browsing without advertising the local peer.

     Use this mode when the local device should discover and invite nearby
     advertisers, but should not itself be discoverable by other peers.

     - parameter completion: Called once session is initialized. Default is `nil`.
     */
    public func startBrowsingOnly(_ completion: (()->Void)? = nil) {
        startupMode = .browsingOnly
        startCurrentMode(completion)
    }

    /**
     Start advertising without browsing for nearby peers.

     Use this mode when the local device should be discoverable and accept
     invitations, but should not itself discover or invite nearby peers.

     - parameter completion: Called once session is initialized. Default is `nil`.
     */
    public func startAdvertisingOnly(_ completion: (()->Void)? = nil) {
        startupMode = .advertisingOnly
        startCurrentMode(completion)
    }
    
    /**
     Use to invite peers that have been found locally to join the current session.

     With `.networkFramework`, `context` and `timeout` are currently ignored and the
     discovered peer endpoint is connected directly when available.
     
     - parameter peer: `Peer` object to invite to current session.
     - parameter withContext: `Data` object associated with the invitation.
     - parameter timeout: Time interval until the invitation expires.
     */
    public func invitePeer(_ peer: Peer, withContext context: Data? = nil, timeout: TimeInterval = 30) {
        browser.invitePeer(peer, withContext: context, timeout: timeout)
    }
    
    /**
     Send data to connected users. If no peer is specified it broadcasts to all users on a current session.
     
     - parameter data: Data to be sent to specified peers.
     - parameter toPeers: Specified `Peer` objects to send data.
     */
    public func sendData(_ data: Data, toPeers peers: [Peer] = []) {
        session.sendData(data, toPeers: peers)
    }

    /**
     Send data to connected users and report which sends failed. If no peer is specified it
     broadcasts to all users on a current session.

     The completion runs once on the main queue after the local networking stack has processed
     the send. An empty dictionary means every send was accepted locally; it does **not** confirm
     that a peer received the data. Broadcasting with no connected peers completes with no failures.

     - parameter data: Data to be sent to specified peers.
     - parameter toPeers: Specified `Peer` objects to send data.
     - parameter completion: Errors keyed by the `Peer` whose send failed. Targeted peers without a
       Network connection fail with `PeerConnectionError.peerNotConnected`.
     */
    public func sendData(_ data: Data, toPeers peers: [Peer] = [], completion: @escaping ([Peer:Error]) -> Void) {
        session.sendData(data, toPeers: peers) { failures in
            DispatchQueue.main.async { completion(failures) }
        }
    }
    
    /**
     Send events to connected users. Encoded as Data using the NSKeyedArchiver. If no peer is specified it broadcasts to all users on a current session.

     - parameter eventInfo: Dictionary of Any data which is encoded with the NSKeyedArchiver and passed to the specified peers.
     - parameter toPeers: Specified `Peer` objects to send event.
     */
    @available(*, deprecated, message: "Use sendMessage(_:toPeers:) with PeerMessage types for type-safe messaging")
    public func sendEvent(_ eventInfo: [String:Any], toPeers peers: [Peer] = []) {
        do {
            let eventData = try NSKeyedArchiver.archivedData(withRootObject: eventInfo, requiringSecureCoding: true)
            session.sendData(eventData, toPeers: peers)
        } catch {
            NSLog(error.localizedDescription)
        }
    }

    /**
     Send a type-safe Codable message to connected peers.

     This is the modern alternative to `sendEvent(_:toPeers:)`. Messages are JSON-encoded
     and include type information for routing on the receiving end.

     Example:
     ```swift
     struct ChatMessage: PeerMessage {
         let text: String
         let timestamp: Date
     }

     let message = ChatMessage(text: "Hello!", timestamp: Date())
     pcm.sendMessage(message)
     ```

     - parameter message: The message conforming to `PeerMessage` protocol.
     - parameter toPeers: Specific peers to send to, or empty to broadcast to all connected peers.
     */
    public func sendMessage<T: PeerMessage>(_ message: T, toPeers peers: [Peer] = []) {
        do {
            session.sendData(try PeerConnectionManager.messageEnvelope(for: message), toPeers: peers)
        } catch {
            NSLog("PeerConnectivity: Failed to encode message: \(error.localizedDescription)")
        }
    }

    /**
     Send a typed message and report which sends failed. Completion semantics match
     `sendData(_:toPeers:completion:)`.

     - Throws: The encoding error if the message cannot be encoded; nothing is sent.
     */
    public func sendMessage<T: PeerMessage>(_ message: T,
        toPeers peers: [Peer] = [],
        completion: @escaping ([Peer:Error]) -> Void) throws {
        sendData(try PeerConnectionManager.messageEnvelope(for: message), toPeers: peers, completion: completion)
    }

    private static func messageEnvelope<T: PeerMessage>(for message: T) throws -> Data {
        var envelope: [String: Data] = [:]
        envelope["type"] = T.messageType.data(using: .utf8)
        envelope["payload"] = try JSONEncoder().encode(message)
        return try JSONEncoder().encode(envelope)
    }

    /**
     Send a data stream to a connected user. This method throws an error if the stream cannot be established. This method returns the NSOutputStream with which you can send events to the connected users.

     This API is MultipeerConnectivity-only in the current migration. The Network
     framework backend throws a `PeerConnectivity.NetworkPeerSessionTransport`
     unsupported-operation error.
     
     - parameter streamName: The name of the stream to be established between two users.
     - parameter toPeer: The peer with which to start a data stream
     
     - Throws: Propagates errors thrown by Apple's MultipeerConnectivity framework, or a Network backend unsupported-operation error.
     
     - Returns: The OutputStream for sending information to the specified `Peer` object.
     */
    public func sendDataStream(streamName name: String, toPeer peer: Peer) throws -> OutputStream {
        do { return try session.sendDataStream(name, toPeer: peer) }
        catch let error { throw error }
    }
    
    /**
     Send a resource with a specified url for retrieval on a connected device. This method can send a resource to multiple peers and returns an Progress associated with each Peer. This method takes an error completion handler if the resource fails to send.

     This API is MultipeerConnectivity-only in the current migration. The Network
     framework backend returns `nil` progress for each requested peer and calls the
     completion handler with a `PeerConnectivity.NetworkPeerSessionTransport`
     unsupported-operation error.
     
     - parameter resourceURL: The url that the resource will be passed with for retrieval.
     - parameter withName: The name with which the progress is associated with.
     - parameter toPeers: The specified peers for the resource to be sent to.
     - parameter withCompletionHandler: the completion handler called when an error is thrown sending a resource.
     
     - Returns: A dictionary of optional Progress associated with each peer that the resource was sent to.
     */
    public func sendResourceAtURL(_ resourceURL: URL, withName name: String, toPeers peers: [Peer] = [], withCompletionHandler completion: ((Error?) -> Void)? ) -> [Peer:Progress?] {
        
        var progress : [Peer:Progress?] = [:]
        let peers = (peers.isEmpty) ? self.connectedPeers : peers
        for peer in peers {
            progress[peer] = session.sendResourceAtURL(resourceURL, withName: name, toPeer: peer, withCompletionHandler: completion)
        }
        return progress
    }
    
    /**
     Refresh the current session. This call disconnects the user from the current session and then restarts the session with completion maintaing the current sessions configuration.
     
     - parameter completion: Completion handler called after the session has completed refreshing.
     */
    public func refresh(_ completion: (()->Void)? = nil) {
        stop()
        startCurrentMode(completion)
    }
    
    /**
     Stop the current connection manager from listening to delegate callbacks and disconnects from the current session.
     */
    public func stop() {
        let stoppedGeneration = advanceTransportEventGeneration()
        emit(.ended)
        
        session.stopSession()
        browser.stopBrowsing()
        advertiser.stopAdvertising()
        advertiserAssisstant.stopAdvertisingAssisstant()
        foundPeers = []
        
        removeTransportObservers(for: stoppedGeneration)
        sessionObserver.update(.none)
        browserObserver.update(.none)
        advertiserObserver.update(.none)
        advertiserAssisstantObserver.update(.none)
        
        emit(.ready)
    }
    
    /**
     Turns discoverability on or off without ending the session.

     Existing connections and the session stay alive; only advertising is withdrawn or restored.
     Under `.networkFramework`, the listener keeps accepting connections from peers that already
     know its endpoint, and only the Bonjour service is unpublished. Under MultipeerConnectivity,
     this stops or starts the nearby-service advertiser, and the advertiser assistant in
     `.inviteOnly` mode. Call it after `start`; stopping or restarting the manager resets
     advertising to the started mode's default.

     - parameter isEnabled: `true` to be discoverable, `false` to stop advertising.
     */
    public func setAdvertisingEnabled(_ isEnabled: Bool) {
        if isEnabled {
            advertiser.startAdvertising()
        } else {
            advertiser.stopAdvertising()
        }
        guard connectionType == .inviteOnly else { return }
        if isEnabled {
            advertiserAssisstant.startAdvertisingAssisstant()
        } else {
            advertiserAssisstant.stopAdvertisingAssisstant()
        }
    }

    /**
     Close session for browsing peers to invite.
     */
    public func closeSession() {
        browser.stopBrowsing()
    }
    
    /**
     Open session for browsing peers to invite.
     */
    public func openSession() {
        browser.startBrowsing()
    }

    private func emit(_ event: PeerConnectionEvent) {
        observer.update(event)
    }

    @discardableResult
    private func advanceTransportEventGeneration() -> Int {
        return transportEventGenerationLock.locked {
            let previousGeneration = transportEventGeneration
            transportEventGeneration += 1
            return previousGeneration
        }
    }

    private func currentTransportEventGeneration() -> Int {
        return transportEventGenerationLock.locked { transportEventGeneration }
    }

    private func isCurrentTransportEventGeneration(_ generation: Int) -> Bool {
        return currentTransportEventGeneration() == generation
    }

    private func transportObserverKey(_ role: String, generation: Int) -> String {
        return "PeerConnectionManager.\(role).\(generation)"
    }

    private func removeTransportObservers(for generation: Int) {
        sessionObserver.removeObserver(forKey: transportObserverKey("session-events", generation: generation))
        sessionObserver.removeObserver(forKey: transportObserverKey("session-refresh", generation: generation))
        browserObserver.removeObserver(forKey: transportObserverKey("browser-events", generation: generation))
        browserObserver.removeObserver(forKey: transportObserverKey("browser-found-peers", generation: generation))
        browserObserver.removeObserver(forKey: transportObserverKey("browser-automatic-invite", generation: generation))
        advertiserObserver.removeObserver(forKey: transportObserverKey("advertiser-events", generation: generation))
    }

    private func startCurrentMode(_ completion: (() -> Void)? = nil) {
        let previousGeneration = advanceTransportEventGeneration()
        removeTransportObservers(for: previousGeneration)
        let generation = currentTransportEventGeneration()
        let mode = startupMode

        Task {
            switch mode {
            case .advertisingAndBrowsing:
                await prepareForStart(includeBrowserObservers: true, includeAdvertiserObservers: true, generation: generation)
                await startConfiguredSession(shouldBrowse: true, shouldAdvertise: true, generation: generation, completion)
            case .browsingOnly:
                await prepareForStart(includeBrowserObservers: true, includeAdvertiserObservers: false, generation: generation)
                await startConfiguredSession(shouldBrowse: true, shouldAdvertise: false, generation: generation, completion)
            case .advertisingOnly:
                await prepareForStart(includeBrowserObservers: false, includeAdvertiserObservers: true, generation: generation)
                await startConfiguredSession(shouldBrowse: false, shouldAdvertise: true, generation: generation, completion)
            }
        }
    }

    private func prepareForStart(includeBrowserObservers: Bool, includeAdvertiserObservers: Bool, generation: Int) async {
        guard isCurrentTransportEventGeneration(generation) else { return }
        // A stop can run while an awaited registration is in flight. Remove any
        // late registrations after the last await, not just before starting.
        defer {
            if !isCurrentTransportEventGeneration(generation) {
                removeTransportObservers(for: generation)
            }
        }
        if includeBrowserObservers {
            await browserObserver.addObserverAsync({ [weak self] event in
                guard self?.isCurrentTransportEventGeneration(generation) == true else { return }

                switch event {
                case .foundPeer(let peer, let discoveryInfo):
                    self?.emit(.foundPeer(peer: peer))
                    self?.emit(.foundPeerWithDiscoveryInfo(peer: peer, discoveryInfo: discoveryInfo))
                case .lostPeer(let peer):
                    self?.emit(.lostPeer(peer: peer))
                case .didNotStartBrowsingForPeers(let error):
                    self?.emit(.error(error))
                default: break
                }
            }, key: transportObserverKey("browser-events", generation: generation))
        }

        if includeAdvertiserObservers {
            await advertiserObserver.addObserverAsync({ [weak self] event in
                guard self?.isCurrentTransportEventGeneration(generation) == true else { return }

                switch event {
                case .didReceiveInvitationFromPeer(peer: let peer, withContext: let context, invitationHandler: let invite):
                    self?.handleInvitation(peer: peer, context: context) { [weak self] accept in
                        guard let strongSelf = self,
                              let session = strongSelf.session as? MultipeerSessionTransport else { return }
                        invite(accept, session)
                        // Historical MultipeerConnectivity behavior: stop advertising once joined.
                        if accept && strongSelf.connectionType == .automatic {
                            strongSelf.advertiser.stopAdvertising()
                        }
                    }
                case .didNotStartAdvertisingPeer(let error):
                    self?.emit(.error(error))
                default: break
                }
            }, key: transportObserverKey("advertiser-events", generation: generation))
        }

        await sessionObserver.addObserverAsync({ [weak self] event in
            guard self?.isCurrentTransportEventGeneration(generation) == true else { return }

            switch event {
            case .devicesChanged(peer: let peer, connectedPeers: let connectedPeers):
                self?.emit(.devicesChanged(peer: peer, connectedPeers: connectedPeers))
            case .didReceiveData(peer: let peer, data: let data):
                self?.emit(.receivedData(peer: peer, data: data))

                // Try modern JSON envelope first (from sendMessage)
                if let envelope = try? JSONDecoder().decode([String: Data].self, from: data),
                   let typeData = envelope["type"],
                   let messageType = String(data: typeData, encoding: .utf8),
                   let payload = envelope["payload"] {
                    self?.emit(.receivedMessage(peer: peer, messageType: messageType, data: payload))
                    return
                }

                // Fall back to legacy NSKeyedArchiver format (from sendEvent)
                guard let eventInfo = try? NSKeyedUnarchiver.unarchivedObject(
                    ofClasses: [NSDictionary.self, NSArray.self, NSString.self, NSNumber.self, NSDate.self, NSData.self],
                    from: data
                ) as? [String: Any] else { return }
                self?.emit(.receivedEvent(peer: peer, eventInfo: eventInfo))
            case .didReceiveCertificate(peer: let peer, certificate: let certificate, handler: let handler):
                self?.handleCertificate(peer: peer, certificate: certificate, handler: handler)
            case .didReceiveInvitation(peer: let peer, context: let context, handler: let handler):
                self?.handleInvitation(peer: peer, context: context, decide: handler)
            case .didReceiveStream(peer: let peer, stream: let stream, name: let name):
                self?.emit(.receivedStream(peer: peer, stream: stream, name: name))
            case .startedReceivingResource(peer: let peer, name: let name, progress: let progress):
                self?.emit(.startedReceivingResource(peer: peer, name: name, progress: progress))
            case .finishedReceivingResource(peer: let peer, name: let name, url: let url, error: let error):
                self?.emit(.finishedReceivingResource(peer: peer, name: name, url: url, error: error))
            default: break
            }
        }, key: transportObserverKey("session-events", generation: generation))

        if includeBrowserObservers {
            await browserObserver.addObserverAsync({ [weak self] event in
                guard self?.isCurrentTransportEventGeneration(generation) == true else { return }

                let managerTransfer = WeakSendableTransfer(self)
                let eventTransfer = SendableTransfer(event)
                DispatchQueue.main.async {
                    guard let manager = managerTransfer.value,
                          manager.isCurrentTransportEventGeneration(generation) else { return }

                    switch eventTransfer.value {
                    case .foundPeer(let peer, _):
                        guard !manager.foundPeers.contains(peer) else { break }
                        manager.foundPeers.append(peer)
                    case .lostPeer(let peer):
                        guard let index = manager.foundPeers.firstIndex(of: peer) else { break }
                        manager.foundPeers.remove(at: index)
                    default: break
                    }
                }
            }, key: transportObserverKey("browser-found-peers", generation: generation))
        }

        await sessionObserver.addObserverAsync({ [weak self] event in
            guard self?.isCurrentTransportEventGeneration(generation) == true else { return }

            let managerTransfer = WeakSendableTransfer(self)
            let eventTransfer = SendableTransfer(event)
            DispatchQueue.main.async {
                guard let manager = managerTransfer.value,
                      manager.isCurrentTransportEventGeneration(generation),
                      manager.backend == .multipeerConnectivity else { return }
                let peerCount = manager.connectedPeers.count

                switch eventTransfer.value {
                case .devicesChanged(peer: let peer, connectedPeers: _) where peerCount <= 0:
                    switch peer.status {
                    case .notConnected:
                        manager.refresh()
                    default: break
                    }
                default: break
                }
            }
        }, key: transportObserverKey("session-refresh", generation: generation))
    }

    private func startConfiguredSession(
        shouldBrowse: Bool,
        shouldAdvertise: Bool,
        generation: Int,
        _ completion: (() -> Void)? = nil
    ) async {
        guard isCurrentTransportEventGeneration(generation) else {
            completion?()
            return
        }

        switch connectionType {
        case .automatic:
            if shouldBrowse {
                await prepareAutomaticInviteObserver(generation: generation)
            }
        case .inviteOnly where shouldAdvertise:
            advertiserAssisstant.startAdvertisingAssisstant()
        case .inviteOnly, .custom:
            break
        }

        guard isCurrentTransportEventGeneration(generation) else {
            completion?()
            return
        }

        session.startSession()
        if shouldBrowse {
            browser.startBrowsing()
        }
        if shouldAdvertise {
            advertiser.startAdvertising()
        }

        emit(.started)
        completion?()
    }

    private func prepareAutomaticInviteObserver(generation: Int) async {
        guard isCurrentTransportEventGeneration(generation) else { return }
        defer {
            if !isCurrentTransportEventGeneration(generation) {
                removeTransportObservers(for: generation)
            }
        }
        await browserObserver.addObserverAsync({ [weak self] event in
            guard self?.isCurrentTransportEventGeneration(generation) == true else { return }

            let managerTransfer = WeakSendableTransfer(self)
            let eventTransfer = SendableTransfer(event)
            DispatchQueue.main.async {
                guard let manager = managerTransfer.value,
                      manager.isCurrentTransportEventGeneration(generation) else { return }

                switch eventTransfer.value {
                case .foundPeer(let peer, _):
                    manager.browser.invitePeer(peer)
                default: break
                }
            }
        }, key: transportObserverKey("browser-automatic-invite", generation: generation))
    }
}

extension PeerConnectionManager {
    // MARK: Listening to PeerConnectivity generated events
    
    /**
     Takes a `PeerConnectionEventListener` to respond to events.

     Event delivery is asynchronous. Back-to-back events emitted from synchronous
     call sites are not guaranteed to be delivered in FIFO order by this simple
     actor-backed bridge.
     
     - parameter listener: Takes a `PeerConnectionEventListener`.
     - parameter performListenerInBackground: Default is `false`. Set to `true` to perform the listener asyncronously.
     - parameter withKey: The key with which to associate the listener.
     */
    public func listenOn(_ listener: @escaping PeerConnectionEventListener, performListenerInBackground background: Bool = false, withKey key: String) {
        
        switch background {
        case true:
            responder.addListener(listener, forKey: key)
        case false:
            responder.addListener({ (event) in
                DispatchQueue.main.async(execute: { 
                    listener(event)
                })
            }, forKey: key)
        }
    }
    
    internal func listenOnAsync(_ listener: @escaping PeerConnectionEventListener,
        performListenerInBackground background: Bool,
        withKey key: String) async {
        switch background {
        case true:
            await responder.addListenerAsync(listener, forKey: key)
        case false:
            await responder.addListenerAsync({ event in
                let listenerTransfer = SendableTransfer(listener)
                let eventTransfer = SendableTransfer(event)
                DispatchQueue.main.async {
                    listenerTransfer.value(eventTransfer.value)
                }
            }, forKey: key)
        }
    }

    /**
     Takes a key to register the callback and calls the listener when an event is recieved and also passes back the `Peer` that sent it.

     - parameter key: `String` key with which to keep track of the listener for later removal.
     - parameter listener: Callback that returns the event info and the `Peer` whenever an event is received.
     */
    @available(*, deprecated, message: "Use observeMessages(ofType:forKey:listener:) for type-safe messaging")
    public func observeEventListenerForKey(_ key: String, listener: @escaping ([String:Any], Peer)->Void) {
        responder.addListener({ (event) in
            switch event {
            case .receivedEvent(let peer, let eventInfo):
                listener(eventInfo, peer)
            default: break
            }
        }, forKey: key)
    }

    /**
     Listen for specific message types using the modern type-safe API.

     This method automatically decodes incoming messages that match the specified type
     and calls your listener with the decoded message.

     Example:
     ```swift
     struct ChatMessage: PeerMessage {
         let text: String
         let timestamp: Date
     }

     pcm.observeMessages(ofType: ChatMessage.self, forKey: "chat") { message, peer in
         print("\(peer.displayName): \(message.text)")
     }
     ```

     - parameter type: The `PeerMessage` type to listen for.
     - parameter key: The key with which to associate the listener for later removal.
     - parameter listener: Callback that receives the decoded message and the `Peer` that sent it.
     */
    public func observeMessages<T: PeerMessage>(
        ofType type: T.Type,
        forKey key: String,
        listener: @escaping (T, Peer) -> Void
    ) {
        responder.addListener({ event in
            switch event {
            case .receivedMessage(let peer, let messageType, let data)
                where messageType == T.messageType:
                if let message = try? JSONDecoder().decode(T.self, from: data) {
                    DispatchQueue.main.async {
                        listener(message, peer)
                    }
                }
            default: break
            }
        }, forKey: key)
    }

    /**
     Remove a listener associated with a specified key.
     
     - parameter key: The key with which to attempt to find and remove a listener with.
     */
    public func removeListenerForKey(_ key: String) {
        responder.removeListenerForKey(key)
    }

    internal func removeListenerForKeyAsync(_ key: String) async {
        await responder.removeListenerForKeyAsync(key)
    }

    internal func listenerCountAsync() async -> Int {
        return await responder.listenerCountAsync()
    }
    
    /**
     Remove all listeners.
     */
    public func removeAllListeners() {
        responder.removeAllListeners()
    }

    internal func removeAllListenersAsync() async {
        await responder.removeAllListenersAsync()
    }
}
