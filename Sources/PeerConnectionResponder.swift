//
//  PeerConnectionResponder.swift
//  PeerConnectivity
//
//  Created by Reid Chatham on 12/25/15.
//  Copyright © 2015 Reid Chatham. All rights reserved.
//

import Foundation

/**
 Network events that can be responded to via PeerConnectivity.
 */
public enum PeerConnectionEvent {
    /** 
     Event sent when the `PeerConnectionManager` is ready to start.
     */
    case ready
    /**
     Signals the `PeerConnectionManager` was started succesfully.
     */
    case started
    /**
     Devices changed event which returns the `Peer` that changed along with the connected `Peer`s. Check the passed `Peer`'s `Status` to see what changed.
     */
    case devicesChanged(peer: Peer, connectedPeers: [Peer])
    /**
     Data received from `Peer`.
     */
    case receivedData(peer: Peer, data: Data)
    /**
     Event received from `Peer`.
     */
    case receivedEvent(peer: Peer, eventInfo: [String:Any])
    /**
     Type-safe message received from `Peer`.

     Decode using:
     ```swift
     if let message = try? JSONDecoder().decode(YourMessageType.self, from: data) {
         // Handle message
     }
     ```

     Or use `observeMessages(ofType:forKey:listener:)` for automatic decoding.
     */
    case receivedMessage(peer: Peer, messageType: String, data: Data)
    /**
     Data stream received from `Peer`.

     This event is MultipeerConnectivity-only and is not emitted by the current Network backend.
     */
    case receivedStream(peer: Peer, stream: Stream, name: String)
    /**
     Started receiving a resource from `Peer` with name and `NSProgress`.

     This event is MultipeerConnectivity-only and is not emitted by the current Network backend.
     */
    case startedReceivingResource(peer: Peer, name: String, progress: Progress)
    /**
     Finished receiving resource from `Peer` with name at url with optional error.

     This event is MultipeerConnectivity-only and is not emitted by the current Network backend.
     */
    case finishedReceivingResource(peer: Peer, name: String, url: URL?, error: Error?)
    /**
     Received security certificate from `Peer` with handler.

     Certificate decisions are handled by `PeerSecurityConfiguration.certificatePolicy`.
     This event is emitted for observation/API compatibility only. Calling the supplied
     handler does not affect the certificate decision.
     */
    case receivedCertificate(peer: Peer, certificate: [Any]?, handler: (Bool)->Void)
    /**
     Received an error. The Network framework backend emits `PeerConnectionError` values;
     the MultipeerConnectivity backend emits the framework's own errors.
     */
    case error(Error)
    /**
     `PeerConnectionManager` was succesfully stopped.
     */
    case ended
    /**
     Found nearby `Peer`.
     */
    case foundPeer(peer: Peer)
    /**
     Found nearby `Peer` with advertised discovery metadata.

     Discovery info is public, unauthenticated Bonjour TXT record metadata. Do not treat it as secret
     or trusted without additional validation. Callers with exhaustive switches over
     `PeerConnectionEvent` should handle this case or include a `default` case.
     */
    case foundPeerWithDiscoveryInfo(peer: Peer, discoveryInfo: PeerDiscoveryInfo?)
    /**
     Lost nearby `Peer`.
     */
    case lostPeer(peer: Peer)
    /**
     Nearby peers changed.
     */
    case nearbyPeersChanged(foundPeers: [Peer])
    /**
     Received invitation from `Peer` with optional context data and invitation handler.

     In `.automatic` mode, invitation decisions are handled by `PeerInvitationPolicy`.
     For non-manual automatic policies, this event is emitted for observation/API
     compatibility and the supplied handler does not affect the invitation decision.
     */
    case receivedInvitation(peer: Peer, withContext: Data?, invitationHandler: (Bool)->Void)
}

/**
 Errors emitted through `PeerConnectionEvent.error` by the Network framework backend.

 The MultipeerConnectivity backend continues to emit the framework's own errors unchanged.
 */
public enum PeerConnectionError : Error {
    /**
     The system denied Local Network access, so Bonjour discovery or advertising cannot proceed.
     The user can grant access in Settings; the backend resumes when access is restored.
     */
    case localNetworkAccessDenied(underlying: Error)
    /**
     The Network listener that accepts inbound peer connections failed to start or stopped.
     */
    case advertisingFailed(underlying: Error)
    /**
     The Network browser that discovers nearby peers failed to start or stopped.
     */
    case browsingFailed(underlying: Error)
    /**
     A targeted send could not be attempted because the peer has no connection.
     */
    case peerNotConnected(Peer)
    /**
     The discovery info cannot be published over Bonjour. See
     `PeerConnectionManager.isValidNetworkDiscoveryInfo(_:)`. Advertising does not start.
     */
    case invalidDiscoveryInfo
    /**
     A peer was rejected because `PeerConnectionNetworkSecurity.certificate(identity:)` is in use
     with a `certificatePolicy` that makes no trust decision (`.acceptAll` or
     `.requireCertificate`). Certificate mode fails closed: set `.custom(_:)` to pin or validate
     certificates, or `.custom { _, _, decide in decide(true) }` to accept any certificate holder
     deliberately.
     */
    case certificatePolicyRequired
}

/**
 Listener for responding to `PeerConnectionEvent`s.
 */
public typealias PeerConnectionEventListener = (PeerConnectionEvent)->Void

internal class PeerConnectionResponder {
    
    fileprivate let peerEventObserver : Observable<PeerConnectionEvent>
    
    fileprivate var storedListeners : [String:PeerConnectionEventListener] = [:]
    fileprivate let listenersLock = NSLock()

    internal fileprivate(set) var listeners : [String:PeerConnectionEventListener] {
        get {
            return listenersLock.locked { storedListeners }
        }
        set {
            listenersLock.locked { storedListeners = newValue }
        }
    }
    
    internal init(observer: Observable<PeerConnectionEvent>) {
        peerEventObserver = observer
    }
    
    @discardableResult internal func addListener(_ listener: @escaping PeerConnectionEventListener, forKey key: String) -> PeerConnectionResponder {
        storeListener(listener, forKey: key)
        peerEventObserver.addObserver(listener, key: key, replayCurrentValue: false)
        return self
    }
    
    internal func addListenerAsync(_ listener: @escaping PeerConnectionEventListener, forKey key: String) async {
        storeListener(listener, forKey: key)
        await peerEventObserver.addObserverAsync(listener, key: key, replayCurrentValue: false)
    }

    @discardableResult internal func addListeners(_ listeners: [String:PeerConnectionEventListener]) -> PeerConnectionResponder {
        listeners.forEach { addListener($0.1, forKey: $0.0) }
        return self
    }
    
    internal func removeAllListeners() {
        removeStoredListeners()
        peerEventObserver.removeAllObservers()
    }

    internal func removeAllListenersAsync() async {
        removeStoredListeners()
        await peerEventObserver.removeAllObserversAsync()
    }
    
    internal func removeListenerForKey(_ key: String) {
        removeStoredListener(forKey: key)
        peerEventObserver.removeObserver(forKey: key)
    }

    internal func removeListenerForKeyAsync(_ key: String) async {
        removeStoredListener(forKey: key)
        await peerEventObserver.removeObserverAsync(forKey: key)
    }

    internal func listenerCountAsync() async -> Int {
        return await peerEventObserver.observerCount
    }

    fileprivate func storeListener(_ listener: @escaping PeerConnectionEventListener, forKey key: String) {
        listenersLock.locked { storedListeners[key] = listener }
    }

    fileprivate func removeStoredListener(forKey key: String) {
        listenersLock.locked { _ = storedListeners.removeValue(forKey: key) }
    }

    fileprivate func removeStoredListeners() {
        listenersLock.locked { storedListeners.removeAll() }
    }
}
