//
//  PeerCoordinator.kt
//  PeerConnectivity
//
//  Created by Reid Chatham on 12/9/26.
//  Copyright © 2026 Reid Chatham. All rights reserved.
//
//  Port of Sources/NetworkPeerCoordinator.swift and NetworkPeerConnectionRegistry.swift.
//  Admission, tie-break and timeout rules must stay identical for iOS peers to interoperate.
//

package com.reidchatham.peerconnectivity

import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Limits and timeouts. Defaults match Swift's `NetworkPeerConnectionPolicy`. */
public data class PeerConnectionPolicy(
    val handshakeTimeoutSeconds: Double = 10.0,
    val maxPendingConnections: Int = 16,
    val maxConnectedPeers: Int = 8,
    val maxDiscoveredPeers: Int = 64,
    val keepaliveIdleSeconds: Int = 30,
    val keepaliveIntervalSeconds: Int = 10,
    val keepaliveCount: Int = 3,
    val maxInvitationTimeoutSeconds: Double = 120.0,
) {
    init {
        require(handshakeTimeoutSeconds > 0 && maxPendingConnections > 0 && maxConnectedPeers > 0 &&
            maxDiscoveredPeers > 0 && keepaliveIdleSeconds > 0 && keepaliveIntervalSeconds > 0 &&
            keepaliveCount > 0 && maxInvitationTimeoutSeconds > 0) { "PeerConnectivity: policy values must be positive" }
    }
}

internal enum class Direction { INBOUND, OUTBOUND }

/** A framed, already-secured byte stream to one remote peer. */
internal interface FrameConnection {
    /** Leaf first; empty unless certificate mode is in use. */
    val peerCertificates: List<X509Certificate>

    /** Queues a frame. [onSent] runs after it is written, or with the failure. */
    fun send(frame: PeerFrame, onSent: ((Throwable?) -> Unit)? = null)

    fun cancel()
}

internal sealed class SessionEvent {
    class DevicesChanged(val peer: Peer, val connectedPeers: List<Peer>) : SessionEvent()
    class ReceivedData(val peer: Peer, val data: ByteArray) : SessionEvent()
    class ReceivedCertificate(val peer: Peer, val chain: List<X509Certificate>, val decide: (Boolean) -> Unit) : SessionEvent()
    class ReceivedInvitation(val peer: Peer, val context: ByteArray?, val decide: (Boolean) -> Unit) : SessionEvent()
}

/** Keeps one connection per peer; when both peers connected at once, the smaller identifier's outbound one wins. */
internal class ConnectionRegistry<C : Any>(private val localIdentity: PeerIdentity) {
    private class Entry<C>(val connection: C, val direction: Direction)

    private val entries = LinkedHashMap<PeerIdentity, Entry<C>>()

    val connectedIdentities: List<PeerIdentity> get() = entries.keys.toList()

    fun connection(identity: PeerIdentity): C? = entries[identity]?.connection

    /** Returns the tie-break loser (possibly [connection] itself), or null when the peer had none. */
    fun register(connection: C, identity: PeerIdentity, direction: Direction): C? {
        val existing = entries[identity]
        if (existing == null) {
            entries[identity] = Entry(connection, direction)
            return null
        }
        val winner = resolveDuplicate(localIdentity, identity, existing.direction, direction)
        if (winner == existing.direction) return connection
        entries[identity] = Entry(connection, direction)
        return existing.connection
    }

    fun remove(identity: PeerIdentity) {
        entries.remove(identity)
    }

    fun removeAll(): List<C> = entries.values.map { it.connection }.also { entries.clear() }

    companion object {
        /** Both sides keep the connection opened by the peer with the smaller identifier. */
        fun resolveDuplicate(local: PeerIdentity, remote: PeerIdentity, existing: Direction, incoming: Direction): Direction {
            if (existing == incoming) return existing
            // Swift's String `<` is byte order for the ASCII UUIDs both platforms generate.
            return if (local.identifier < remote.identifier) Direction.OUTBOUND else Direction.INBOUND
        }
    }
}

/**
 * Admits connections: both sides handshake, the outbound side invites, and a peer counts as
 * connected only after it has both sent and received `admitted`. All state lives on one thread.
 */
internal class PeerCoordinator(
    private val localIdentity: PeerIdentity,
    private val policy: PeerConnectionPolicy,
    private val requiresCertificateDecision: Boolean,
    private val onEvent: (SessionEvent) -> Unit,
    private val queue: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "PeerConnectivity.Coordinator").apply { isDaemon = true }
    },
) {
    private class PendingAdmission(
        val identity: PeerIdentity,
        var isCertificateAccepted: Boolean,
        var isInvitationAccepted: Boolean,
    ) {
        var hasReceivedInvitation = false
        var hasSentAdmission = false
        var isRemotelyAdmitted = false
    }

    private class PendingConnection(val connection: FrameConnection, val direction: Direction, var timeout: ScheduledFuture<*>)

    private class RetiredConnection(val connection: FrameConnection, val identity: PeerIdentity, val closing: ScheduledFuture<*>)

    private val registry = ConnectionRegistry<FrameConnection>(localIdentity)
    private val pendingConnections = HashMap<FrameConnection, PendingConnection>()
    private val connectionIdentities = HashMap<FrameConnection, PeerIdentity>()
    private val pendingAdmissions = HashMap<FrameConnection, PendingAdmission>()
    private val retiredConnections = HashMap<FrameConnection, RetiredConnection>()

    val connectedPeers: List<Peer> get() = sync { snapshot() }

    fun connection(identity: PeerIdentity): FrameConnection? = sync { registry.connection(identity) }

    fun addPendingConnection(connection: FrameConnection, direction: Direction, invitation: PeerInvitation? = null) = onQueue {
        if (registry.connectedIdentities.size >= policy.maxConnectedPeers ||
            pendingConnections.size >= policy.maxPendingConnections ||
            connection in pendingConnections || connection in connectionIdentities
        ) {
            connection.cancel()
            return@onQueue null
        }
        val outboundInvitation = if (direction == Direction.OUTBOUND) {
            clamped(invitation ?: PeerInvitation(timeoutSeconds = policy.handshakeTimeoutSeconds))
        } else null
        pendingConnections[connection] = PendingConnection(connection, direction,
            scheduleExpiration(connection, outboundInvitation?.timeoutSeconds ?: policy.handshakeTimeoutSeconds))
        connection.send(PeerFrame(FrameKind.HANDSHAKE, HandshakeCodec.encode(localIdentity)))
        if (outboundInvitation != null) {
            if (outboundInvitation.isValid) {
                connection.send(PeerFrame(FrameKind.INVITATION, outboundInvitation.encode()))
            } else {
                rejectHandshake(connection)
            }
        }
        null
    }

    fun receiveFrame(frame: PeerFrame, connection: FrameConnection) = onQueue {
        when (frame.kind) {
            FrameKind.HANDSHAKE -> receiveHandshake(frame.payload, connection)
            FrameKind.DATA -> receiveData(frame.payload, connection)
            FrameKind.ADMITTED -> receiveAdmitted(connection)
            FrameKind.INVITATION -> receiveInvitation(frame.payload, connection)
            FrameKind.DECLINED -> {
                rejectProtocolPeer(connection)
                null
            }
        }
    }

    /** Called from I/O threads when a connection closes; handled later on the coordinator thread. */
    fun connectionClosed(connection: FrameConnection) {
        try {
            queue.execute { removeConnection(connection) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Shut down: nothing left to report.
        }
    }

    /** Forgets a closed connection and reports the peer disconnected if it was registered. */
    fun removeConnection(connection: FrameConnection) = onQueue {
        retiredConnections.remove(connection)?.let {
            it.closing.cancel(false)
            connection.cancel()
            return@onQueue null
        }
        pendingAdmissions.remove(connection)
        pendingConnections.remove(connection)?.let {
            it.timeout.cancel(false)
            connection.cancel()
        }
        val identity = connectionIdentities.remove(connection) ?: return@onQueue null
        if (registry.connection(identity) !== connection) return@onQueue null
        registry.remove(identity)
        connection.cancel()
        SessionEvent.DevicesChanged(Peer(identity, PeerStatus.NOT_CONNECTED), snapshot())
    }

    /**
     * Sends a data frame to [peers], or to every connected peer when empty. [completion] receives
     * one entry per peer that was not connected or whose write failed.
     */
    fun sendData(data: ByteArray, peers: List<Peer>, completion: ((Map<Peer, Throwable>) -> Unit)? = null) = onQueue {
        val identities = if (peers.isEmpty()) registry.connectedIdentities else peers.map { it.identity }.distinct()
        val failures = java.util.concurrent.ConcurrentHashMap<Peer, Throwable>()
        val remaining = java.util.concurrent.atomic.AtomicInteger(identities.size)
        fun finishOne() {
            if (remaining.decrementAndGet() == 0) completion?.invoke(failures.toMap())
        }
        if (identities.isEmpty()) completion?.invoke(emptyMap())
        val frame = PeerFrame(FrameKind.DATA, data)
        identities.forEach { identity ->
            val connection = registry.connection(identity)
            if (connection == null) {
                failures[Peer(identity, PeerStatus.NOT_CONNECTED)] = PeerConnectionError.NotConnected(identity.displayName)
                finishOne()
            } else {
                connection.send(frame) { error ->
                    if (error != null) failures[Peer(identity, PeerStatus.CONNECTED)] = error
                    finishOne()
                }
            }
        }
        null
    }

    fun cancelAll() = onQueue {
        pendingConnections.values.forEach { it.timeout.cancel(false); it.connection.cancel() }
        pendingConnections.clear()
        pendingAdmissions.clear()
        retiredConnections.values.forEach { it.closing.cancel(false); it.connection.cancel() }
        retiredConnections.clear()
        connectionIdentities.clear()
        registry.removeAll().forEach { it.cancel() }
        null
    }

    fun shutdown() {
        cancelAll()
        queue.shutdown()
    }

    // region Handlers (coordinator thread only)

    private fun receiveHandshake(payload: ByteArray, connection: FrameConnection): SessionEvent? {
        val identity = HandshakeCodec.decode(payload)
        if (identity == null || !PeerIdentity.isValidIdentifier(identity.identifier) ||
            !PeerIdentity.isValidDisplayName(identity.displayName) || identity == localIdentity
        ) {
            rejectHandshake(connection)
            return null
        }
        connectionIdentities[connection]?.let { registered ->
            if (registered == identity) return null
            connectionIdentities.remove(connection)
            if (registry.connection(registered) !== connection) {
                connection.cancel()
                return null
            }
            registry.remove(registered)
            connection.cancel()
            return SessionEvent.DevicesChanged(Peer(registered, PeerStatus.NOT_CONNECTED), snapshot())
        }
        if (connection in pendingAdmissions) {
            rejectHandshake(connection) // A second handshake while admission is pending.
            return null
        }
        val pending = pendingConnections[connection] ?: run {
            connection.cancel()
            return null
        }
        pendingAdmissions[connection] = PendingAdmission(identity,
            isCertificateAccepted = !requiresCertificateDecision,
            isInvitationAccepted = pending.direction == Direction.OUTBOUND)
        if (!requiresCertificateDecision) return admitIfLocallyAccepted(connection)
        return SessionEvent.ReceivedCertificate(Peer(identity, PeerStatus.NOT_CONNECTED), connection.peerCertificates,
            decisionHandler(connection) { accept -> completeCertificateDecision(accept, connection) })
    }

    private fun receiveInvitation(payload: ByteArray, connection: FrameConnection): SessionEvent? {
        val admission = pendingAdmissions[connection]
        val pending = pendingConnections[connection]
        val invitation = PeerInvitation.decode(payload)
        if (admission == null || pending == null || pending.direction != Direction.INBOUND ||
            admission.hasReceivedInvitation || invitation == null || !invitation.isValid
        ) {
            rejectProtocolPeer(connection)
            return null
        }
        admission.hasReceivedInvitation = true
        pending.timeout.cancel(false)
        pending.timeout = scheduleExpiration(connection, clamped(invitation).timeoutSeconds)
        return SessionEvent.ReceivedInvitation(Peer(admission.identity, PeerStatus.NOT_CONNECTED), invitation.context,
            decisionHandler(connection) { accept -> completeInvitationDecision(accept, connection) })
    }

    /** Runs a local decision once on the coordinator thread; late or repeated decisions are ignored. */
    private fun decisionHandler(connection: FrameConnection, apply: (Boolean) -> SessionEvent?): (Boolean) -> Unit =
        { accept ->
            if (!queue.isShutdown) queue.execute { apply(accept)?.let(onEvent) }
        }

    private fun completeCertificateDecision(accept: Boolean, connection: FrameConnection): SessionEvent? {
        val admission = pendingAdmissions[connection] ?: return null
        if (admission.isCertificateAccepted) return null
        if (!accept) {
            decline(connection)
            return null
        }
        admission.isCertificateAccepted = true
        return admitIfLocallyAccepted(connection)
    }

    private fun completeInvitationDecision(accept: Boolean, connection: FrameConnection): SessionEvent? {
        val admission = pendingAdmissions[connection] ?: return null
        if (!admission.hasReceivedInvitation || admission.isInvitationAccepted) return null
        if (!accept) {
            decline(connection)
            return null
        }
        admission.isInvitationAccepted = true
        return admitIfLocallyAccepted(connection)
    }

    private fun admitIfLocallyAccepted(connection: FrameConnection): SessionEvent? {
        val admission = pendingAdmissions[connection] ?: return null
        if (!admission.isCertificateAccepted || !admission.isInvitationAccepted || admission.hasSentAdmission) return null
        admission.hasSentAdmission = true
        connection.send(PeerFrame(FrameKind.ADMITTED))
        return registerIfAdmitted(connection)
    }

    private fun receiveAdmitted(connection: FrameConnection): SessionEvent? {
        val admission = pendingAdmissions[connection]
        if (admission == null || admission.isRemotelyAdmitted) {
            rejectProtocolPeer(connection) // Unsolicited or repeated admission.
            return null
        }
        admission.isRemotelyAdmitted = true
        return registerIfAdmitted(connection)
    }

    private fun registerIfAdmitted(connection: FrameConnection): SessionEvent? {
        val admission = pendingAdmissions[connection] ?: return null
        if (!admission.hasSentAdmission || !admission.isRemotelyAdmitted) return null
        pendingAdmissions.remove(connection)
        val pending = pendingConnections.remove(connection) ?: return null
        return register(admission.identity, connection, pending)
    }

    private fun register(identity: PeerIdentity, connection: FrameConnection, pending: PendingConnection): SessionEvent? {
        pending.timeout.cancel(false)
        val wasConnected = registry.connection(identity) != null
        if (registry.connectedIdentities.size >= policy.maxConnectedPeers && !wasConnected) {
            connection.cancel()
            return null
        }
        val loser = registry.register(connection, identity, pending.direction)
        if (loser != null) retire(loser, identity)
        if (loser === connection) return null
        connectionIdentities.entries.removeAll { it.value == identity }
        connectionIdentities[connection] = identity
        if (wasConnected) return null
        return SessionEvent.DevicesChanged(Peer(identity, PeerStatus.CONNECTED), snapshot())
    }

    /**
     * Keeps a tie-break loser open for one handshake timeout so the remote peer can finish
     * admitting the winner without seeing a disconnect.
     */
    private fun retire(connection: FrameConnection, identity: PeerIdentity) {
        retiredConnections.entries.filter { it.value.identity == identity }.forEach { (key, earlier) ->
            retiredConnections.remove(key)
            earlier.closing.cancel(false)
            earlier.connection.cancel()
        }
        connectionIdentities.remove(connection)
        val closing = queue.schedule({
            if (retiredConnections[connection]?.connection === connection) {
                retiredConnections.remove(connection)
                connection.cancel()
            }
        }, policy.handshakeTimeoutSeconds.toMillis(), TimeUnit.MILLISECONDS)
        retiredConnections[connection] = RetiredConnection(connection, identity, closing)
    }

    private fun rejectHandshake(connection: FrameConnection) {
        pendingAdmissions.remove(connection)
        val pending = pendingConnections.remove(connection) ?: return
        pending.timeout.cancel(false)
        pending.connection.cancel()
    }

    private fun rejectProtocolPeer(connection: FrameConnection) {
        rejectHandshake(connection)
        connection.cancel()
    }

    /** Tells the remote peer it was declined, then closes once the frame is written. */
    private fun decline(connection: FrameConnection) {
        pendingAdmissions.remove(connection)
        val pending = pendingConnections.remove(connection) ?: return
        pending.timeout.cancel(false)
        connection.send(PeerFrame(FrameKind.DECLINED)) { connection.cancel() }
    }

    private fun scheduleExpiration(connection: FrameConnection, seconds: Double): ScheduledFuture<*> =
        queue.schedule({
            pendingAdmissions.remove(connection)
            pendingConnections.remove(connection)?.let { it.connection.cancel() }
        }, seconds.toMillis(), TimeUnit.MILLISECONDS)

    private fun clamped(invitation: PeerInvitation): PeerInvitation {
        val timeout = invitation.timeoutSeconds.takeIf { it.isFinite() && it > 0 } ?: policy.handshakeTimeoutSeconds
        return PeerInvitation(invitation.context, minOf(timeout, policy.maxInvitationTimeoutSeconds))
    }

    private fun receiveData(data: ByteArray, connection: FrameConnection): SessionEvent? {
        // A retired duplicate delivers what the remote peer sent before it switched to the winner.
        val identity = connectionIdentities[connection] ?: retiredConnections[connection]?.identity ?: return null
        if (registry.connection(identity) == null) return null
        return SessionEvent.ReceivedData(Peer(identity, PeerStatus.CONNECTED), data)
    }

    private fun snapshot(): List<Peer> = registry.connectedIdentities.map { Peer(it, PeerStatus.CONNECTED) }

    // endregion

    /** Runs [body] on the coordinator thread and emits its event, if any, from that thread. */
    private fun onQueue(body: () -> SessionEvent?) {
        if (queue.isShutdown) return
        val event = sync(body)
        event?.let(onEvent)
    }

    private val queueThread: Thread = queue.submit<Thread> { Thread.currentThread() }.get()

    private fun <T> sync(body: () -> T): T =
        if (Thread.currentThread() === queueThread) body() else queue.submit(body).get()
}

private fun Double.toMillis(): Long = (this * 1000).toLong()
