package com.reidchatham.peerconnectivity

import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Live check against the Swift library on this Mac over real Bonjour. Runs only when
 * `SWIFT_PEER` points at a built Swift peer (see docs/WireProtocol.md, "Cross-stack check").
 */
class SwiftInteropTest {

    /** Bonjour through macOS's `dns-sd` tool, standing in for Android's NsdManager. */
    private class DnsSdDiscovery : PeerDiscovery {
        private val processes = CopyOnWriteArrayList<Process>()
        private var advertiser: Process? = null

        override fun startAdvertising(bonjourType: String, port: Int, txtRecord: Map<String, String>, onError: (Throwable) -> Unit) {
            val txt = txtRecord.map { (key, value) -> "$key=$value" }
            advertiser = ProcessBuilder(listOf("dns-sd", "-R", "Kotlin JVM", bonjourType, "local", port.toString()) + txt)
                .redirectErrorStream(true).start().also { processes += it }
        }

        override fun stopAdvertising() {
            advertiser?.destroy()
        }

        override fun startBrowsing(bonjourType: String, listener: PeerDiscovery.Listener) {
            val browse = ProcessBuilder("dns-sd", "-B", bonjourType, "local").redirectErrorStream(true).start()
            processes += browse
            Thread {
                browse.inputStream.bufferedReader().forEachLine { line ->
                    // "Timestamp  A/R  Flags  if  Domain  Service Type  Instance Name"
                    val match = Regex("""\s(Add|Rmv)\s+\d+\s+\d+\s+local\.\s+\S+\s+(.+)$""").find(line) ?: return@forEachLine
                    val (action, instance) = match.destructured
                    if (action == "Rmv") listener.lost(instance) else resolve(instance, bonjourType, listener)
                }
            }.apply { isDaemon = true }.start()
        }

        private fun resolve(instance: String, bonjourType: String, listener: PeerDiscovery.Listener) = Thread {
            val lookup = ProcessBuilder("dns-sd", "-L", instance, bonjourType, "local").redirectErrorStream(true).start()
            processes += lookup
            val lines = lookup.inputStream.bufferedReader()
            var host: String? = null
            var port = 0
            for (line in lines.lineSequence()) {
                Regex("""can be reached at (\S+?)\.?:(\d+)""").find(line)?.let { host = it.groupValues[1]; port = it.groupValues[2].toInt() }
                if (host != null && line.trimStart().startsWith("pc-") || host != null && "pc-id=" in line) {
                    val txt = Regex("""(\S+?)=(\S*)""").findAll(line).associate { it.groupValues[1] to it.groupValues[2] }
                    listener.found(instance, txt, InetAddress.getByName(host), port)
                    break
                }
            }
            lookup.destroy()
        }.apply { isDaemon = true }.start()

        override fun stopBrowsing() = Unit

        fun close() = processes.forEach { it.destroy() }
    }

    @Test
    fun kotlinAndSwiftPeersExchangeDataAndMessages() {
        val swiftPeer = System.getenv("SWIFT_PEER")
        Assume.assumeTrue("SWIFT_PEER not set", swiftPeer != null)
        val mode = System.getenv("SWIFT_PEER_MODE") ?: "psk"
        val security = if (mode == "psk") PeerNetworkSecurity.PreSharedKey(ByteArray(32) { 7 }) else PeerNetworkSecurity.Unauthenticated

        val swift = ProcessBuilder(swiftPeer, mode).redirectErrorStream(true).start()
        val swiftLog = CopyOnWriteArrayList<String>()
        Thread { swift.inputStream.bufferedReader().forEachLine { swiftLog += it; println("swift> $it") } }
            .apply { isDaemon = true }.start()

        val discovery = DnsSdDiscovery()
        val manager = PeerConnectionManager(serviceType = "pc-interop", displayName = "Kotlin JVM", security = security,
            discoveryInfo = mapOf("platform" to "android"), discovery = discovery, callbackExecutor = Executor { it.run() })
        val connected = CountDownLatch(1)
        val pong = CountDownLatch(1)
        val echo = CountDownLatch(1)
        manager.listenOn("test") { event ->
            println("kotlin> $event")
            when (event) {
                is PeerConnectionEvent.DevicesChanged -> if (event.peer.status == PeerStatus.CONNECTED) connected.countDown()
                is PeerConnectionEvent.ReceivedData -> if (String(event.data) == "pong") pong.countDown()
                is PeerConnectionEvent.ReceivedMessage ->
                    if (event.messageType == "ChatMessage" && JSONObject(String(event.data)).getString("text") == "echo hi") echo.countDown()
                else -> Unit
            }
        }
        try {
            manager.start()
            assertTrue("never connected to the Swift peer", connected.await(20, TimeUnit.SECONDS))
            manager.sendData("ping".toByteArray())
            manager.sendMessage("ChatMessage", """{"text":"hi"}""".toByteArray())
            assertTrue("no pong from Swift", pong.await(10, TimeUnit.SECONDS))
            assertTrue("no ChatMessage echo from Swift", echo.await(10, TimeUnit.SECONDS))
            Thread.sleep(1000)
            assertTrue("Swift did not see the Android discovery info", swiftLog.any { "android" in it && it.startsWith("INFO") })
            assertTrue("Swift saw a spurious disconnect", swiftLog.none { it.startsWith("DEVICES") && "notConnected" in it })
        } finally {
            manager.stop()
            discovery.close()
            swift.destroy()
        }
    }
}
