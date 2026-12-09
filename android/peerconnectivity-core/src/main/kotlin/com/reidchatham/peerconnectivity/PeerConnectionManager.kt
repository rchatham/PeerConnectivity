//
//  PeerConnectionManager.kt
//  PeerConnectivity
//
//  Created by Reid Chatham on 12/9/26.
//  Copyright © 2026 Reid Chatham. All rights reserved.
//

package com.reidchatham.peerconnectivity

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Main entry point, mirroring Swift's `PeerConnectionManager` on the Network backend. Peers
 * interoperate with iOS and macOS peers that use `.networkFramework` with the same service
 * type and [PeerNetworkSecurity].
 *
 * @param callbackExecutor where foreground listeners run (the main thread on Android).
 */
public class PeerConnectionManager(
    public val serviceType: String,
    public val connectionType: PeerConnectionType = PeerConnectionType.AUTOMATIC,
    displayName: String,
    public val security: PeerNetworkSecurity,
    public val discoveryInfo: Map<String, String>? = null,
    public val invitationPolicy: PeerInvitationPolicy = PeerInvitationPolicy.AcceptAll,
    private val discovery: PeerDiscovery,
    private val callbackExecutor: Executor,
    private val policy: PeerConnectionPolicy = PeerConnectionPolicy(),
    private val socketConfigurator: SocketConfigurator = SocketConfigurator.Default,
) {
    init {
        require(PeerDiscoveryRecord.isValidServiceType(serviceType) || serviceType.startsWith("_")) {
            "PeerConnectivity: invalid service type '$serviceType'"
        }
    }

    /** The local peer. A new identifier is generated for every manager, as on iOS. */
    public val peer: Peer = Peer(
        PeerIdentity(PeerIdentity.newIdentifier(), PeerIdentity.sanitizedDisplayName(displayName)),
        PeerStatus.CURRENT_USER,
    )

    private class Listener(val background: Boolean, val body: (PeerConnectionEvent) -> Unit)

    private val listeners = ConcurrentHashMap<String, Listener>()
    private val backgroundExecutor = Executors.newSingleThreadExecutor(daemonThreads("PeerConnectivity.Listeners"))
    private val io = Executors.newCachedThreadPool(daemonThreads("PeerConnectivity.IO"))
    private val lock = Any()

    // Guarded by lock.
    private var coordinator: PeerCoordinator? = null
    private var serverSocket: ServerSocket? = null
    private var isAdvertising = false
    private var isBrowsing = false
    private var advertisingEnabled = true
    private val endpoints = LinkedHashMap<PeerIdentity, InetSocketAddress>()
    private val identitiesByService = HashMap<String, PeerIdentity>()
    private val discoveryInfoByIdentity = HashMap<PeerIdentity, Map<String, String>?>()

    public val connectedPeers: List<Peer> get() = synchronized(lock) { coordinator }?.connectedPeers ?: emptyList()

    public val foundPeers: List<Peer>
        get() = synchronized(lock) { endpoints.keys.map { Peer(it, PeerStatus.NOT_CONNECTED) } }

    // region Lifecycle

    /** Advertises, browses and accepts connections. */
    public fun start(): Unit = start(advertise = true, browse = true)

    public fun startAdvertisingOnly(): Unit = start(advertise = true, browse = false)

    /** Browses and accepts connections without being discoverable. */
    public fun startBrowsingOnly(): Unit = start(advertise = false, browse = true)

    private fun start(advertise: Boolean, browse: Boolean) {
        val appInfo = discoveryInfo ?: emptyMap()
        if (advertise && !PeerDiscoveryRecord.isValidAppInfo(appInfo)) {
            emit(PeerConnectionEvent.Error(PeerConnectionError.InvalidDiscoveryInfo()))
            return
        }
        synchronized(lock) {
            if (coordinator != null) return
            coordinator = PeerCoordinator(peer.identity, policy,
                requiresCertificateDecision = security is PeerNetworkSecurity.Certificate,
                onEvent = ::handleSessionEvent)
            val server = try {
                ServerSocket().apply { bind(InetSocketAddress(0)) }
            } catch (error: Exception) {
                coordinator?.shutdown()
                coordinator = null
                emit(PeerConnectionEvent.Error(PeerConnectionError.ListenerFailed(error)))
                return
            }
            serverSocket = server
            io.execute { acceptLoop(server) }
            advertisingEnabled = advertise
            if (advertise) startAdvertisingLocked()
            if (browse) {
                isBrowsing = true
                discovery.startBrowsing(PeerDiscoveryRecord.bonjourType(serviceType), discoveryListener)
            }
        }
        emit(PeerConnectionEvent.Started)
    }

    /** Disconnects every peer, stops discovery and closes the listener. */
    public fun stop() {
        synchronized(lock) {
            val current = coordinator ?: return
            if (isAdvertising) discovery.stopAdvertising()
            if (isBrowsing) discovery.stopBrowsing()
            isAdvertising = false
            isBrowsing = false
            runCatching { serverSocket?.close() }
            serverSocket = null
            current.shutdown()
            coordinator = null
            endpoints.clear()
            identitiesByService.clear()
            discoveryInfoByIdentity.clear()
        }
        emit(PeerConnectionEvent.NearbyPeersChanged(emptyList()))
        emit(PeerConnectionEvent.Ended)
    }

    /** Publishes or withdraws the advertisement while keeping existing connections. */
    public fun setAdvertisingEnabled(enabled: Boolean) {
        synchronized(lock) {
            advertisingEnabled = enabled
            if (coordinator == null) return
            if (enabled && !isAdvertising) startAdvertisingLocked()
            if (!enabled && isAdvertising) {
                discovery.stopAdvertising()
                isAdvertising = false
            }
        }
    }

    private fun startAdvertisingLocked() {
        val port = serverSocket?.localPort ?: return
        val record = PeerDiscoveryRecord.forLocal(peer.identity, discoveryInfo ?: emptyMap())
        isAdvertising = true
        discovery.startAdvertising(PeerDiscoveryRecord.bonjourType(serviceType), port, record.txtRecord) { error ->
            emit(PeerConnectionEvent.Error(PeerConnectionError.DidNotStartAdvertising(error)))
        }
    }

    // endregion

    // region Connections

    /** Connects to a found peer. The invitation context is public, unauthenticated metadata. */
    public fun invitePeer(peer: Peer, context: ByteArray? = null, timeoutSeconds: Double = 30.0) {
        val address = synchronized(lock) { endpoints[peer.identity] } ?: return
        val socket = Socket()
        secureInBackground(socket, Direction.OUTBOUND) {
            socket.connect(address, handshakeTimeoutMillis)
            // After connect: Android only has a descriptor to configure once connected.
            socketConfigurator.configure(socket, policy)
            SecureChannel.client(socket, security) to PeerInvitation(context, timeoutSeconds)
        }
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: Exception) {
                break
            }
            secureInBackground(socket, Direction.INBOUND) {
                socketConfigurator.configure(socket, policy)
                SecureChannel.server(socket, security) to null
            }
        }
    }

    private val handshakeTimeoutMillis: Int get() = (policy.handshakeTimeoutSeconds * 1000).toInt()

    /** Connections still in TCP connect or TLS, before the coordinator's own pending limit applies. */
    private val handshakeSlots = Semaphore(policy.maxPendingConnections)
    private val deadlines = Executors.newSingleThreadScheduledExecutor(daemonThreads("PeerConnectivity.Deadlines"))

    /**
     * Connects and secures [socket] on an I/O thread within one absolute handshake timeout,
     * with at most `maxPendingConnections` handshakes in flight. A peer that stalls or trickles
     * bytes is closed when the deadline passes, not just when one read goes quiet.
     */
    private fun secureInBackground(socket: Socket, direction: Direction, handshake: () -> Pair<SecuredStream, PeerInvitation?>) {
        if (!handshakeSlots.tryAcquire()) {
            runCatching { socket.close() }
            return
        }
        val deadline = deadlines.schedule({ runCatching { socket.close() } }, handshakeTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        try {
            io.execute {
                try {
                    val (stream, invitation) = handshake()
                    if (!deadline.cancel(false)) throw java.io.IOException("PeerConnectivity: handshake timed out")
                    attach(stream, direction, invitation)
                } catch (_: Exception) {
                    deadline.cancel(false)
                    runCatching { socket.close() }
                } finally {
                    handshakeSlots.release()
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            deadline.cancel(false)
            handshakeSlots.release()
            runCatching { socket.close() }
        }
    }

    private fun attach(stream: SecuredStream, direction: Direction, invitation: PeerInvitation?) {
        val current = synchronized(lock) { coordinator }
        if (current == null) {
            stream.close()
            return
        }
        val connection = SocketFrameConnection(stream,
            onFrame = { frame, connection -> current.receiveFrame(frame, connection) },
            onClosed = { connection -> current.connectionClosed(connection) })
        current.addPendingConnection(connection, direction, invitation)
        connection.startReading()
    }

    // endregion

    // region Sending

    /** Sends raw bytes to [peers], or to every connected peer when empty. */
    @JvmOverloads
    public fun sendData(data: ByteArray, peers: List<Peer> = emptyList(), completion: ((Map<Peer, Throwable>) -> Unit)? = null) {
        val current = synchronized(lock) { coordinator }
        if (current == null) {
            completion?.invoke(peers.associateWith { PeerConnectionError.NotConnected(it.displayName) })
            return
        }
        current.sendData(data, peers, completion)
    }

    /**
     * Sends a typed message that Swift receives through `observeMessages(ofType:)`. [type] must
     * equal the Swift type's `messageType` (by default its type name) and [jsonPayload] must be
     * the JSON Swift's `JSONDecoder` expects for that type.
     */
    @JvmOverloads
    public fun sendMessage(
        type: String,
        jsonPayload: ByteArray,
        peers: List<Peer> = emptyList(),
        completion: ((Map<Peer, Throwable>) -> Unit)? = null,
    ): Unit = sendData(MessageEnvelope.encode(type, jsonPayload), peers, completion)

    // endregion

    // region Listeners

    /**
     * Adds or replaces the listener for [key]. Foreground listeners run on the callback executor;
     * background listeners run in order on one library thread.
     */
    @JvmOverloads
    public fun listenOn(key: String, performListenerInBackground: Boolean = false, listener: (PeerConnectionEvent) -> Unit) {
        listeners[key] = Listener(performListenerInBackground, listener)
    }

    public fun removeListener(key: String) {
        listeners.remove(key)
    }

    public fun removeAllListeners() {
        listeners.clear()
    }

    private fun emit(event: PeerConnectionEvent) {
        listeners.values.forEach { listener ->
            val executor = if (listener.background) backgroundExecutor else callbackExecutor
            runCatching { executor.execute { listener.body(event) } }
        }
    }

    // endregion

    // region Session and discovery events

    private fun handleSessionEvent(event: SessionEvent) {
        when (event) {
            is SessionEvent.DevicesChanged -> emit(PeerConnectionEvent.DevicesChanged(event.peer, event.connectedPeers))
            is SessionEvent.ReceivedData -> {
                emit(PeerConnectionEvent.ReceivedData(event.peer, event.data))
                MessageEnvelope.decode(event.data)?.let { (type, payload) ->
                    emit(PeerConnectionEvent.ReceivedMessage(event.peer, type, payload))
                }
            }
            is SessionEvent.ReceivedCertificate -> {
                // Only certificate mode raises this event, and its policy has no default.
                when (val trust = (security as PeerNetworkSecurity.Certificate).trustPolicy) {
                    PeerCertificatePolicy.AcceptAll -> event.decide(true)
                    PeerCertificatePolicy.RejectAll -> event.decide(false)
                    is PeerCertificatePolicy.Custom -> trust.handler(event.peer, event.chain, event.decide)
                }
                emit(PeerConnectionEvent.ReceivedCertificate(event.peer, event.chain))
            }
            is SessionEvent.ReceivedInvitation -> handleInvitation(event)
        }
    }

    private fun handleInvitation(event: SessionEvent.ReceivedInvitation) {
        val ignore: (Boolean) -> Unit = {}
        if (connectionType != PeerConnectionType.AUTOMATIC) {
            emit(PeerConnectionEvent.ReceivedInvitation(event.peer, event.context, event.decide))
            return
        }
        when (val invitations = invitationPolicy) {
            PeerInvitationPolicy.Manual ->
                emit(PeerConnectionEvent.ReceivedInvitation(event.peer, event.context, event.decide))
            PeerInvitationPolicy.AcceptAll -> {
                emit(PeerConnectionEvent.ReceivedInvitation(event.peer, event.context, ignore))
                event.decide(true)
            }
            PeerInvitationPolicy.RejectAll -> {
                emit(PeerConnectionEvent.ReceivedInvitation(event.peer, event.context, ignore))
                event.decide(false)
            }
            is PeerInvitationPolicy.Custom -> {
                emit(PeerConnectionEvent.ReceivedInvitation(event.peer, event.context, ignore))
                event.decide(invitations.decide(event.peer, event.context))
            }
        }
    }

    private val discoveryListener = object : PeerDiscovery.Listener {
        override fun found(serviceKey: String, txtRecord: Map<String, String>, host: InetAddress, port: Int) {
            val record = PeerDiscoveryRecord.parse(txtRecord) ?: return
            if (record.identity.identifier == peer.identity.identifier) return
            val found = Peer(record.identity, PeerStatus.NOT_CONNECTED)
            val info = record.appInfo.ifEmpty { null }
            val snapshot = synchronized(lock) {
                if (coordinator == null) return
                // A changed record on the same service counts as losing one peer and finding another.
                identitiesByService[serviceKey]?.takeIf { it != record.identity }?.let { previous ->
                    endpoints.remove(previous)
                    discoveryInfoByIdentity.remove(previous)
                    emit(PeerConnectionEvent.LostPeer(Peer(previous, PeerStatus.NOT_CONNECTED)))
                }
                val isNew = record.identity !in endpoints
                if (isNew && endpoints.size >= policy.maxDiscoveredPeers) return
                endpoints[record.identity] = InetSocketAddress(host, port)
                identitiesByService[serviceKey] = record.identity
                discoveryInfoByIdentity[record.identity] = info
                if (!isNew) return
                endpoints.keys.map { Peer(it, PeerStatus.NOT_CONNECTED) }
            }
            emit(PeerConnectionEvent.FoundPeer(found, info))
            emit(PeerConnectionEvent.NearbyPeersChanged(snapshot))
            if (connectionType == PeerConnectionType.AUTOMATIC) invitePeer(found)
        }

        override fun lost(serviceKey: String) {
            val (identity, snapshot) = synchronized(lock) {
                val identity = identitiesByService.remove(serviceKey) ?: return
                endpoints.remove(identity)
                discoveryInfoByIdentity.remove(identity)
                identity to endpoints.keys.map { Peer(it, PeerStatus.NOT_CONNECTED) }
            }
            emit(PeerConnectionEvent.LostPeer(Peer(identity, PeerStatus.NOT_CONNECTED)))
            emit(PeerConnectionEvent.NearbyPeersChanged(snapshot))
        }

        override fun failed(error: Throwable) {
            emit(PeerConnectionEvent.Error(PeerConnectionError.DidNotStartBrowsing(error)))
        }
    }

    // endregion
}
