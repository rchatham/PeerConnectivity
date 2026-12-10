//
//  PeerConnectionEvent.kt
//  PeerConnectivity
//
//  Created by Reid Chatham on 12/9/26.
//  Copyright © 2026 Reid Chatham. All rights reserved.
//

package com.reidchatham.peerconnectivity

import java.security.cert.X509Certificate

/**
 * Events delivered to listeners. Mirrors Swift's `PeerConnectionEvent`, minus the cases that
 * need MultipeerConnectivity (`receivedEvent`, streams and resources).
 */
public sealed class PeerConnectionEvent {
    public object Started : PeerConnectionEvent()
    public object Ended : PeerConnectionEvent()
    public class DevicesChanged(public val peer: Peer, public val connectedPeers: List<Peer>) : PeerConnectionEvent()
    public class ReceivedData(public val peer: Peer, public val data: ByteArray) : PeerConnectionEvent()

    /** A payload sent with Swift's `sendMessage` or Kotlin's [PeerConnectionManager.sendMessage]. */
    public class ReceivedMessage(public val peer: Peer, public val messageType: String, public val data: ByteArray) :
        PeerConnectionEvent()

    public class ReceivedCertificate(public val peer: Peer, public val chain: List<X509Certificate>) : PeerConnectionEvent()

    /** Call [invitationHandler] once to admit or decline. It does nothing when a policy already decided. */
    public class ReceivedInvitation(
        public val peer: Peer,
        public val context: ByteArray?,
        public val invitationHandler: (Boolean) -> Unit,
    ) : PeerConnectionEvent()

    public class FoundPeer(public val peer: Peer, public val discoveryInfo: Map<String, String>?) : PeerConnectionEvent()
    public class LostPeer(public val peer: Peer) : PeerConnectionEvent()
    public class NearbyPeersChanged(public val foundPeers: List<Peer>) : PeerConnectionEvent()
    public class Error(public val error: PeerConnectionError) : PeerConnectionEvent()
}

/** Errors surfaced through [PeerConnectionEvent.Error] or send completions. */
public sealed class PeerConnectionError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    public class NotConnected(displayName: String) : PeerConnectionError("PeerConnectivity: $displayName is not connected")
    public class InvalidDiscoveryInfo : PeerConnectionError("PeerConnectivity: invalid discovery info")
    public class DidNotStartAdvertising(cause: Throwable) : PeerConnectionError("PeerConnectivity: advertising failed", cause)
    public class DidNotStartBrowsing(cause: Throwable) : PeerConnectionError("PeerConnectivity: browsing failed", cause)
    public class ListenerFailed(cause: Throwable) : PeerConnectionError("PeerConnectivity: listener failed", cause)
}

/** Connection behavior, as in Swift. */
public enum class PeerConnectionType {
    /** Invite every found peer and apply the [PeerInvitationPolicy] to incoming invitations. */
    AUTOMATIC,

    /** Surface found peers and invitations; the app calls `invitePeer` and decides. */
    INVITE_ONLY,

    /** No default behavior. */
    CUSTOM,
}

/** How incoming invitations are decided in [PeerConnectionType.AUTOMATIC] mode. */
public sealed class PeerInvitationPolicy {
    public object Manual : PeerInvitationPolicy()
    public object AcceptAll : PeerInvitationPolicy()
    public object RejectAll : PeerInvitationPolicy()
    public class Custom(public val decide: (peer: Peer, context: ByteArray?) -> Boolean) : PeerInvitationPolicy()
}
