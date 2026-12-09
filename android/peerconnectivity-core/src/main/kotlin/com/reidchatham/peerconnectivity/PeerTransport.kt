//
//  PeerTransport.kt
//  PeerConnectivity
//
//  Created by Reid Chatham on 12/9/26.
//  Copyright © 2026 Reid Chatham. All rights reserved.
//

package com.reidchatham.peerconnectivity

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Service discovery (Bonjour on Apple, NSD on Android). The core library stays free of
 * platform APIs; the Android module supplies an `NsdManager` implementation.
 */
public interface PeerDiscovery {

    public interface Listener {
        /** A service was found and resolved. [serviceKey] identifies it until [lost]. */
        public fun found(serviceKey: String, txtRecord: Map<String, String>, host: InetAddress, port: Int)
        public fun lost(serviceKey: String)
        public fun failed(error: Throwable)
    }

    public fun startAdvertising(bonjourType: String, port: Int, txtRecord: Map<String, String>, onError: (Throwable) -> Unit)
    public fun stopAdvertising()
    public fun startBrowsing(bonjourType: String, listener: Listener)
    public fun stopBrowsing()
}

internal fun daemonThreads(name: String) = ThreadFactory { runnable -> Thread(runnable, name).apply { isDaemon = true } }

/** Frames over one secured socket: a blocking reader thread and a serial writer. */
internal class SocketFrameConnection(
    private val stream: SecuredStream,
    private val onFrame: (PeerFrame, SocketFrameConnection) -> Unit,
    private val onClosed: (SocketFrameConnection) -> Unit,
) : FrameConnection {

    private val writer: ExecutorService = Executors.newSingleThreadExecutor(daemonThreads("PeerConnectivity.Writer"))
    private val closed = AtomicBoolean(false)

    override val peerCertificates = stream.peerCertificates

    override fun send(frame: PeerFrame, onSent: ((Throwable?) -> Unit)?) {
        val bytes = frame.encoded()
        try {
            writer.execute {
                val error = runCatching {
                    stream.output.write(bytes)
                    stream.output.flush()
                }.exceptionOrNull()
                onSent?.invoke(error)
                if (error != null) cancel()
            }
        } catch (error: RejectedExecutionException) {
            onSent?.invoke(IOException("PeerConnectivity: connection closed", error))
        }
    }

    fun startReading() {
        Thread({
            val decoder = PeerFrameDecoder()
            val buffer = ByteArray(64 * 1024)
            try {
                while (!closed.get()) {
                    val count = stream.input.read(buffer)
                    if (count < 0) break
                    decoder.append(buffer, 0, count).forEach { onFrame(it, this) }
                }
            } catch (_: Exception) {
                // Closed, reset or invalid frame: all end the connection.
            }
            cancel()
        }, "PeerConnectivity.Reader").apply { isDaemon = true }.start()
    }

    override fun cancel() {
        if (!closed.compareAndSet(false, true)) return
        writer.shutdown()
        stream.close()
        onClosed(this)
    }
}

/** Default socket options. TCP keepalive replaces an idle timeout; see [PeerConnectionPolicy]. */
public fun interface SocketConfigurator {
    public fun configure(socket: Socket, policy: PeerConnectionPolicy)

    public companion object {
        /** Enables keepalive with the platform's timings; the Android module also sets 30/10/3. */
        public val Default: SocketConfigurator = SocketConfigurator { socket, _ ->
            socket.keepAlive = true
            socket.tcpNoDelay = true
        }
    }
}
