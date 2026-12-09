//
//  NetworkPeerConnectionRegistry.swift
//  PeerConnectivity
//
//  Created by Reid Chatham on 12/23/15.
//  Copyright © 2015 Reid Chatham. All rights reserved.
//

import Foundation

internal protocol NetworkPeerConnectionCancellable : AnyObject {
    func cancel()
}

internal enum NetworkPeerConnectionDirection {
    case inbound
    case outbound
}

internal final class NetworkPeerConnectionRegistry<Connection: NetworkPeerConnectionCancellable> {

    internal typealias DuplicateResolver = (_ local: PeerIdentity,
        _ remote: PeerIdentity,
        _ existing: NetworkPeerConnectionDirection,
        _ incoming: NetworkPeerConnectionDirection) -> NetworkPeerConnectionDirection

    fileprivate struct Entry {
        internal let connection : Connection
        internal let direction : NetworkPeerConnectionDirection
    }

    fileprivate let localIdentity : PeerIdentity
    fileprivate let duplicateResolver : DuplicateResolver
    fileprivate let lock = NSLock()
    fileprivate var entries : [PeerIdentity:Entry] = [:]

    internal init(localIdentity: PeerIdentity,
        duplicateResolver: @escaping DuplicateResolver = NetworkPeerConnectionRegistry.defaultDuplicateResolver) {
        self.localIdentity = localIdentity
        self.duplicateResolver = duplicateResolver
    }

    internal var connectedPeerIdentities : [PeerIdentity] {
        return lock.locked { Array(entries.keys) }
    }

    internal func connection(for identity: PeerIdentity) -> Connection? {
        return lock.locked { entries[identity]?.connection }
    }

    /**
     Registers a connection for a peer. When the peer already has one, the tie-break keeps one of
     the two and returns the other without closing it: the caller decides when to close it.

     - Returns: The duplicate that lost the tie-break, or nil when the peer had no connection.
       It is `connection` itself when the existing connection won.
     */
    @discardableResult
    internal func register(_ connection: Connection,
        for identity: PeerIdentity,
        direction: NetworkPeerConnectionDirection) -> Connection? {
        return lock.locked {
            guard let existing = entries[identity] else {
                entries[identity] = Entry(connection: connection, direction: direction)
                return nil
            }

            let winningDirection = duplicateResolver(localIdentity, identity, existing.direction, direction)
            guard winningDirection != existing.direction else { return connection }
            entries[identity] = Entry(connection: connection, direction: direction)
            return existing.connection
        }
    }

    internal func remove(identity: PeerIdentity) {
        lock.locked { _ = entries.removeValue(forKey: identity) }
    }

    internal func cancelAll() {
        lock.locked {
            entries.values.forEach { $0.connection.cancel() }
            entries = [:]
        }
    }

    internal static func defaultDuplicateResolver(local: PeerIdentity,
        remote: PeerIdentity,
        existing: NetworkPeerConnectionDirection,
        incoming: NetworkPeerConnectionDirection) -> NetworkPeerConnectionDirection {
        guard existing != incoming else { return existing }
        let shouldPreferOutbound = local.identifier < remote.identifier
        return shouldPreferOutbound ? .outbound : .inbound
    }
}
