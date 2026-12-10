//
//  PeerSecurity.kt
//  PeerConnectivity
//
//  Created by Reid Chatham on 12/9/26.
//  Copyright © 2026 Reid Chatham. All rights reserved.
//
//  Mirrors Swift's PeerConnectionNetworkSecurity (Sources/NetworkPeerTransport.swift).
//

package com.reidchatham.peerconnectivity

import org.bouncycastle.tls.BasicTlsPSKIdentity
import org.bouncycastle.tls.CipherSuite
import org.bouncycastle.tls.PSKTlsClient
import org.bouncycastle.tls.PSKTlsServer
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.TlsClientProtocol
import org.bouncycastle.tls.TlsPSKIdentityManager
import org.bouncycastle.tls.TlsServerProtocol
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager

/** How each link is secured. Peers must all use the same mode (and key) to connect. */
public sealed class PeerNetworkSecurity {

    /** Plain TCP. For migration and diagnostics only; never for sensitive data. */
    public object Unauthenticated : PeerNetworkSecurity()

    /**
     * TLS 1.2 with an external pre-shared key, identity `PeerConnectivity.NetworkFramework.PSK.v1`.
     * Authenticates membership in the key-holding group, not individual peers. Use ≥32 random bytes.
     */
    public class PreSharedKey(key: ByteArray) : PeerNetworkSecurity() {
        internal val key: ByteArray = key.copyOf()

        init {
            require(key.isNotEmpty()) { "PeerConnectivity: pre-shared key must not be empty" }
        }
    }

    /**
     * Mutual TLS 1.3. Any presented chain completes TLS, which proves the peer holds its key;
     * whether that key is trusted is entirely [trustPolicy]'s decision, made after the identity
     * handshake. There is deliberately no default: pin the peer certificates you expect with
     * [PeerCertificatePolicy.Custom]. [PeerCertificatePolicy.AcceptAll] admits anyone.
     */
    public class Certificate(
        internal val privateKey: PrivateKey,
        internal val chain: List<X509Certificate>,
        public val trustPolicy: PeerCertificatePolicy,
    ) : PeerNetworkSecurity() {
        init {
            require(chain.isNotEmpty()) { "PeerConnectivity: certificate chain must not be empty" }
        }
    }
}

/** Decides whether a certificate-mode peer is trusted, after the identity handshake. */
public sealed class PeerCertificatePolicy {
    /** Trusts every certificate holder: encrypts the link but authenticates no one. */
    public object AcceptAll : PeerCertificatePolicy()
    public object RejectAll : PeerCertificatePolicy()

    /** Call `decide` once, within the 10-second handshake timeout. Chain is leaf first. */
    public class Custom(
        public val handler: (peer: Peer, chain: List<X509Certificate>, decide: (Boolean) -> Unit) -> Unit,
    ) : PeerCertificatePolicy()
}

/** A secured byte stream over a connected socket. */
internal class SecuredStream(
    val input: InputStream,
    val output: OutputStream,
    val peerCertificates: List<X509Certificate>,
    /** Closes the secured layer and the socket under it. */
    val close: () -> Unit,
)

/** Runs the TLS (or no-op) handshake for one accepted or connected socket. Blocking. */
internal object SecureChannel {
    internal const val PSK_IDENTITY = "PeerConnectivity.NetworkFramework.PSK.v1"

    /**
     * Apple's Network framework offers only TLS_PSK_WITH_AES_{128,256}_GCM / _CBC suites for an
     * external PSK (measured on macOS 27). These are the two AEAD ones; neither has forward secrecy.
     */
    internal val PSK_CIPHER_SUITES = intArrayOf(
        CipherSuite.TLS_PSK_WITH_AES_128_GCM_SHA256,
        CipherSuite.TLS_PSK_WITH_AES_256_GCM_SHA384,
    )

    fun client(socket: Socket, security: PeerNetworkSecurity): SecuredStream = when (security) {
        PeerNetworkSecurity.Unauthenticated -> plain(socket)
        is PeerNetworkSecurity.PreSharedKey -> {
            val protocol = TlsClientProtocol(socket.getInputStream(), socket.getOutputStream())
            protocol.connect(PskClient(security.key))
            SecuredStream(protocol.inputStream, protocol.outputStream, emptyList()) { closeQuietly(protocol::close, socket) }
        }
        is PeerNetworkSecurity.Certificate -> certificate(socket, security, clientMode = true)
    }

    fun server(socket: Socket, security: PeerNetworkSecurity): SecuredStream = when (security) {
        PeerNetworkSecurity.Unauthenticated -> plain(socket)
        is PeerNetworkSecurity.PreSharedKey -> {
            val protocol = TlsServerProtocol(socket.getInputStream(), socket.getOutputStream())
            protocol.accept(PskServer(security.key))
            SecuredStream(protocol.inputStream, protocol.outputStream, emptyList()) { closeQuietly(protocol::close, socket) }
        }
        is PeerNetworkSecurity.Certificate -> certificate(socket, security, clientMode = false)
    }

    private fun plain(socket: Socket) =
        SecuredStream(socket.getInputStream(), socket.getOutputStream(), emptyList()) { closeQuietly(socket::close, socket) }

    private fun certificate(socket: Socket, security: PeerNetworkSecurity.Certificate, clientMode: Boolean): SecuredStream {
        val keyStore = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("peer", security.privateKey, CharArray(0), security.chain.toTypedArray())
        }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keyStore, CharArray(0)) }.keyManagers
        val context = SSLContext.getInstance("TLSv1.3").apply {
            init(keyManagers, arrayOf(PresentedChainTrustManager), SecureRandom())
        }
        val host = socket.inetAddress?.hostAddress
        val ssl = context.socketFactory.createSocket(socket, host, socket.port, true) as SSLSocket
        ssl.enabledProtocols = arrayOf("TLSv1.3")
        ssl.useClientMode = clientMode
        if (!clientMode) ssl.needClientAuth = true
        ssl.startHandshake()
        @Suppress("UNCHECKED_CAST")
        val chain = (ssl.session.peerCertificates.toList() as List<X509Certificate>)
        return SecuredStream(ssl.inputStream, ssl.outputStream, chain) { closeQuietly(ssl::close, socket) }
    }

    private fun closeQuietly(close: () -> Unit, socket: Socket) {
        runCatching(close)
        runCatching { socket.close() }
    }

    /** TLS 1.2 only: Apple's external-PSK API negotiates PSK only in TLS 1.2. */
    private class PskClient(key: ByteArray) :
        PSKTlsClient(BcTlsCrypto(SecureRandom()), BasicTlsPSKIdentity(PSK_IDENTITY, key)) {
        override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.TLSv12.only()
        override fun getSupportedCipherSuites(): IntArray = PSK_CIPHER_SUITES
    }

    private class PskServer(key: ByteArray) : PSKTlsServer(BcTlsCrypto(SecureRandom()), Identities(key)) {
        override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.TLSv12.only()
        override fun getSupportedCipherSuites(): IntArray = PSK_CIPHER_SUITES

        // PSK has no certificate to staple. Echoing the client's status_request makes Apple's
        // TLS stack abort the handshake with decode_error.
        override fun allowCertificateStatus(): Boolean = false
    }

    private class Identities(private val key: ByteArray) : TlsPSKIdentityManager {
        override fun getHint(): ByteArray? = null
        override fun getPSK(identity: ByteArray): ByteArray? =
            if (identity.contentEquals(PSK_IDENTITY.toByteArray(Charsets.US_ASCII))) key.copyOf() else null
    }

    /**
     * Accepts any non-empty chain: TLS proves key possession, and trust is the certificate
     * policy's decision after the identity handshake (as Swift's verify block does).
     */
    private object PresentedChainTrustManager : X509ExtendedTrustManager() {
        private fun requireChain(chain: Array<out X509Certificate>?) {
            if (chain.isNullOrEmpty()) throw CertificateException("PeerConnectivity: peer presented no certificate")
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = requireChain(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = requireChain(chain)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = requireChain(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = requireChain(chain)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = requireChain(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = requireChain(chain)
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
