//
//  NsdPeerDiscovery.kt
//  PeerConnectivity
//
//  Created by Reid Chatham on 12/9/26.
//  Copyright © 2026 Reid Chatham. All rights reserved.
//

package com.reidchatham.peerconnectivity.android

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.annotation.TargetApi
import com.reidchatham.peerconnectivity.PeerDiscovery
import java.net.Inet4Address
import java.net.InetAddress
import java.util.ArrayDeque
import java.util.concurrent.Executors

/**
 * Bonjour-compatible discovery through Android's [NsdManager]. iOS peers advertising
 * `_<serviceType>._tcp` with PeerConnectivity's TXT keys are found, and they find this one.
 */
public class NsdPeerDiscovery(context: Context, private val instanceName: String) : PeerDiscovery {

    private val appContext = context.applicationContext
    private val nsd = appContext.getSystemService(NsdManager::class.java)
    private val wifi = appContext.getSystemService(WifiManager::class.java)
    private val callbacks = Executors.newSingleThreadExecutor { Thread(it, "PeerConnectivity.NSD").apply { isDaemon = true } }
    private val lock = Any()

    private var registration: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val infoCallbacks = HashMap<String, NsdManager.ServiceInfoCallback>()

    // Before API 34 NsdManager resolves one service at a time.
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var isResolving = false

    override fun startAdvertising(bonjourType: String, port: Int, txtRecord: Map<String, String>, onError: (Throwable) -> Unit) {
        val info = NsdServiceInfo().apply {
            serviceName = instanceName
            serviceType = bonjourType
            setPort(port)
            txtRecord.forEach { (key, value) -> setAttribute(key, value) }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) =
                onError(IllegalStateException("NSD registration failed ($errorCode)"))
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        synchronized(lock) {
            stopAdvertisingLocked()
            registration = listener
        }
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    override fun stopAdvertising(): Unit = synchronized(lock) { stopAdvertisingLocked() }

    private fun stopAdvertisingLocked() {
        val listener = registration ?: return
        registration = null
        runCatching { nsd.unregisterService(listener) }
    }

    override fun startBrowsing(bonjourType: String, listener: PeerDiscovery.Listener) {
        val discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) =
                listener.failed(IllegalStateException("NSD discovery failed ($errorCode)"))
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

            override fun onServiceFound(info: NsdServiceInfo) {
                if (Build.VERSION.SDK_INT >= 34) watch(info, listener) else enqueueResolve(info, listener)
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                if (Build.VERSION.SDK_INT >= 34) {
                    synchronized(lock) {
                        infoCallbacks.remove(info.serviceName)?.let { runCatching { nsd.unregisterServiceInfoCallback(it) } }
                    }
                }
                listener.lost(info.serviceName)
            }
        }
        synchronized(lock) {
            stopBrowsingLocked()
            discoveryListener = discovery
            multicastLock = wifi.createMulticastLock("PeerConnectivity").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        nsd.discoverServices(bonjourType, NsdManager.PROTOCOL_DNS_SD, discovery)
    }

    override fun stopBrowsing(): Unit = synchronized(lock) { stopBrowsingLocked() }

    private fun stopBrowsingLocked() {
        discoveryListener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discoveryListener = null
        if (Build.VERSION.SDK_INT >= 34) {
            infoCallbacks.values.forEach { runCatching { nsd.unregisterServiceInfoCallback(it) } }
        }
        infoCallbacks.clear()
        resolveQueue.clear()
        multicastLock?.release()
        multicastLock = null
    }

    /** API 34+: follows the service, so TXT changes and address updates are reported too. */
    @TargetApi(34)
    private fun watch(info: NsdServiceInfo, listener: PeerDiscovery.Listener) {
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit
            override fun onServiceUpdated(updated: NsdServiceInfo) = report(updated, updated.hostAddresses, listener)
            override fun onServiceLost() = Unit // onServiceLost on the discovery listener reports it.
            override fun onServiceInfoCallbackUnregistered() = Unit
        }
        synchronized(lock) {
            if (discoveryListener == null || info.serviceName in infoCallbacks) return
            infoCallbacks[info.serviceName] = callback
        }
        nsd.registerServiceInfoCallback(info, callbacks, callback)
    }

    private fun enqueueResolve(info: NsdServiceInfo, listener: PeerDiscovery.Listener) {
        synchronized(lock) {
            resolveQueue.add(info)
            if (isResolving) return
        }
        resolveNext(listener)
    }

    @Suppress("DEPRECATION")
    private fun resolveNext(listener: PeerDiscovery.Listener) {
        val next = synchronized(lock) {
            val next = resolveQueue.poll()
            isResolving = next != null
            next
        } ?: return
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = resolveNext(listener)
            override fun onServiceResolved(info: NsdServiceInfo) {
                report(info, listOfNotNull(info.host), listener)
                resolveNext(listener)
            }
        })
    }

    private fun report(info: NsdServiceInfo, addresses: List<InetAddress>, listener: PeerDiscovery.Listener) {
        // Prefer IPv4: it avoids link-local scope issues on networks that also advertise IPv6.
        val host = addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull() ?: return
        val txt = info.attributes.mapNotNull { (key, value) -> value?.let { key to String(it, Charsets.UTF_8) } }.toMap()
        listener.found(info.serviceName, txt, host, info.port)
    }
}
