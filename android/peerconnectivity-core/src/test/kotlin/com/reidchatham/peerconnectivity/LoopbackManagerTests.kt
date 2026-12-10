package com.reidchatham.peerconnectivity

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** Two managers on loopback with in-memory discovery, over real sockets and TLS. */
class LoopbackManagerTests {

    /** Shared in-process "Bonjour": every browser sees every advertisement of its type. */
    private class FakeNetwork {
        private val ads = HashMap<String, Triple<String, Int, Map<String, String>>>()
        private val browsers = CopyOnWriteArrayList<Pair<String, PeerDiscovery.Listener>>()
        private var next = 0

        fun discovery() = object : PeerDiscovery {
            var key: String? = null
            var browser: Pair<String, PeerDiscovery.Listener>? = null

            override fun startAdvertising(bonjourType: String, port: Int, txtRecord: Map<String, String>, onError: (Throwable) -> Unit) {
                val key = synchronized(this@FakeNetwork) { "svc-${next++}" }.also { this.key = it }
                synchronized(this@FakeNetwork) { ads[key] = Triple(bonjourType, port, txtRecord) }
                browsers.filter { it.first == bonjourType }.forEach { it.second.found(key, txtRecord, InetAddress.getLoopbackAddress(), port) }
            }

            override fun stopAdvertising() {
                val key = key ?: return
                val ad = synchronized(this@FakeNetwork) { ads.remove(key) } ?: return
                browsers.filter { it.first == ad.first }.forEach { it.second.lost(key) }
            }

            override fun startBrowsing(bonjourType: String, listener: PeerDiscovery.Listener) {
                browser = bonjourType to listener
                browsers += browser!!
                synchronized(this@FakeNetwork) { ads.toMap() }.filter { it.value.first == bonjourType }.forEach { (key, ad) ->
                    listener.found(key, ad.third, InetAddress.getLoopbackAddress(), ad.second)
                }
            }

            override fun stopBrowsing() {
                browser?.let { browsers.remove(it) }
            }
        }
    }

    private val direct = Executor { it.run() }
    private val managers = mutableListOf<PeerConnectionManager>()

    @After
    fun tearDown() = managers.forEach { it.stop() }

    private fun manager(network: FakeNetwork, name: String, security: PeerNetworkSecurity, info: Map<String, String>? = null) =
        PeerConnectionManager(serviceType = "pc-test", displayName = name, security = security,
            discoveryInfo = info, discovery = network.discovery(), callbackExecutor = direct)
            .also { managers += it }

    private fun connectAndExchange(security: PeerNetworkSecurity, otherSecurity: PeerNetworkSecurity = security) {
        val network = FakeNetwork()
        val a = manager(network, "Android A", security, info = mapOf("room" to "lobby"))
        val b = manager(network, "Android B", otherSecurity)

        val connected = CountDownLatch(2)
        val received = CountDownLatch(2)
        val disconnected = CountDownLatch(1)
        val events = CopyOnWriteArrayList<PeerConnectionEvent>()
        listOf(a, b).forEach { manager ->
            manager.listenOn("test") { event ->
                events += event
                if (event is PeerConnectionEvent.DevicesChanged && event.peer.status == PeerStatus.CONNECTED) connected.countDown()
                if (event is PeerConnectionEvent.DevicesChanged && event.peer.status == PeerStatus.NOT_CONNECTED) disconnected.countDown()
                if (event is PeerConnectionEvent.ReceivedData && String(event.data) == "ping") received.countDown()
                if (event is PeerConnectionEvent.ReceivedMessage && event.messageType == "ChatMessage") received.countDown()
            }
        }
        a.start()
        b.start()

        assertTrue("peers did not connect", connected.await(15, TimeUnit.SECONDS))
        // Both sides invited each other; the tie-break must leave exactly one link each way.
        Thread.sleep(500)
        assertEquals(1, a.connectedPeers.size)
        assertEquals(1, b.connectedPeers.size)
        assertEquals(a.peer, b.connectedPeers.single())
        val found = events.filterIsInstance<PeerConnectionEvent.FoundPeer>().first { it.peer == a.peer }
        assertEquals(mapOf("room" to "lobby"), found.discoveryInfo)

        val failures = CopyOnWriteArrayList<Map<Peer, Throwable>>()
        a.sendData("ping".toByteArray()) { failures += it }
        b.sendMessage("ChatMessage", """{"text":"hi"}""".toByteArray())
        assertTrue("data did not arrive", received.await(10, TimeUnit.SECONDS))
        assertTrue(failures.all { it.isEmpty() })

        b.stop()
        assertTrue("disconnect not reported", disconnected.await(10, TimeUnit.SECONDS))
        // The tie-break loser closing quietly must not have reported an extra disconnect.
        assertEquals(1, events.count { it is PeerConnectionEvent.DevicesChanged && it.peer.status == PeerStatus.NOT_CONNECTED })
    }

    @Test
    fun unauthenticatedPeersConnect() = connectAndExchange(PeerNetworkSecurity.Unauthenticated)

    @Test
    fun preSharedKeyPeersConnect() = connectAndExchange(PeerNetworkSecurity.PreSharedKey(ByteArray(32) { it.toByte() }))

    @Test
    fun certificatePeersConnect() {
        val a = keyPairAndCertificate("A")
        val b = keyPairAndCertificate("B")
        // Each side pins exactly the other's certificate.
        connectAndExchange(
            PeerNetworkSecurity.Certificate(a.first, listOf(a.second), pinning(b.second)),
            PeerNetworkSecurity.Certificate(b.first, listOf(b.second), pinning(a.second)),
        )
    }

    @Test
    fun unpinnedCertificatesNeverConnect() {
        val network = FakeNetwork()
        val a = keyPairAndCertificate("A")
        val b = keyPairAndCertificate("B")
        val stranger = keyPairAndCertificate("C")
        val managerA = manager(network, "A", PeerNetworkSecurity.Certificate(a.first, listOf(a.second), pinning(stranger.second)))
        manager(network, "B", PeerNetworkSecurity.Certificate(b.first, listOf(b.second), pinning(a.second)))
        val connected = CountDownLatch(1)
        managerA.listenOn("test") { if (it is PeerConnectionEvent.DevicesChanged) connected.countDown() }
        managers.forEach { it.start() }
        assertTrue(!connected.await(3, TimeUnit.SECONDS))
        assertTrue(managers.all { it.connectedPeers.isEmpty() })
    }

    @Test
    fun handshakeDeadlineClosesPeersThatTrickleBytes() {
        val network = FakeNetwork()
        val discovery = network.discovery()
        val manager = PeerConnectionManager(serviceType = "pc-test", displayName = "A",
            security = PeerNetworkSecurity.PreSharedKey(ByteArray(32) { 1 }), discovery = discovery,
            callbackExecutor = direct, policy = PeerConnectionPolicy(handshakeTimeoutSeconds = 1.0)).also { managers += it }
        network.discovery().startBrowsing("_pc-test._tcp", object : PeerDiscovery.Listener {
            override fun found(serviceKey: String, txtRecord: Map<String, String>, host: InetAddress, port: Int) {
                portHolder = port
            }
            override fun lost(serviceKey: String) = Unit
            override fun failed(error: Throwable) = Unit
        })
        manager.start()
        val socket = java.net.Socket(InetAddress.getLoopbackAddress(), portHolder)
        // One byte every 300 ms never lets a single read time out; only an absolute deadline closes it.
        val started = System.nanoTime()
        val closed = runCatching {
            repeat(20) {
                socket.getOutputStream().write(0x16)
                socket.getOutputStream().flush()
                Thread.sleep(300)
            }
        }.isFailure || socket.getInputStream().read() == -1
        val elapsed = (System.nanoTime() - started) / 1_000_000_000.0
        assertTrue("trickling peer was not closed", closed)
        assertTrue("closed after ${elapsed}s, not near the 1s deadline", elapsed < 4.0)
        socket.close()
    }

    @Volatile private var portHolder = 0

    private fun pinning(expected: java.security.cert.X509Certificate) =
        PeerCertificatePolicy.Custom { _, chain, decide -> decide(chain.firstOrNull() == expected) }

    @Test
    fun mismatchedKeysNeverConnect() {
        val network = FakeNetwork()
        val a = manager(network, "A", PeerNetworkSecurity.PreSharedKey(ByteArray(32) { 1 }))
        val b = manager(network, "B", PeerNetworkSecurity.PreSharedKey(ByteArray(32) { 2 }))
        val connected = CountDownLatch(1)
        a.listenOn("test") { if (it is PeerConnectionEvent.DevicesChanged) connected.countDown() }
        a.start()
        b.start()
        assertTrue(!connected.await(3, TimeUnit.SECONDS))
        assertTrue(a.connectedPeers.isEmpty())
    }

    @Test
    fun rejectedInvitationsLeaveBothSidesDisconnected() {
        val network = FakeNetwork()
        val a = PeerConnectionManager(serviceType = "pc-test", connectionType = PeerConnectionType.INVITE_ONLY,
            displayName = "A", security = PeerNetworkSecurity.Unauthenticated, discovery = network.discovery(),
            callbackExecutor = direct).also { managers += it }
        val b = PeerConnectionManager(serviceType = "pc-test", connectionType = PeerConnectionType.INVITE_ONLY,
            displayName = "B", security = PeerNetworkSecurity.Unauthenticated, discovery = network.discovery(),
            callbackExecutor = direct).also { managers += it }
        val invited = CountDownLatch(1)
        b.listenOn("test") { event ->
            if (event is PeerConnectionEvent.ReceivedInvitation) {
                assertEquals("ctx", String(event.context!!))
                event.invitationHandler(false)
                invited.countDown()
            }
        }
        val found = CountDownLatch(1)
        a.listenOn("test") { if (it is PeerConnectionEvent.FoundPeer) found.countDown() }
        a.start()
        b.start()
        assertTrue(found.await(5, TimeUnit.SECONDS))
        a.invitePeer(a.foundPeers.single(), "ctx".toByteArray())
        assertTrue(invited.await(10, TimeUnit.SECONDS))
        Thread.sleep(500)
        assertTrue(a.connectedPeers.isEmpty() && b.connectedPeers.isEmpty())
    }

    private fun keyPairAndCertificate(name: String): Pair<java.security.PrivateKey, java.security.cert.X509Certificate> {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val subject = X500Name("CN=$name")
        val now = System.currentTimeMillis()
        val holder = JcaX509v3CertificateBuilder(subject, BigInteger.valueOf(now), Date(now - 60_000), Date(now + 86_400_000),
            subject, keys.public).build(JcaContentSignerBuilder("SHA256withECDSA").build(keys.private))
        return keys.private to JcaX509CertificateConverter().getCertificate(holder)
    }
}
