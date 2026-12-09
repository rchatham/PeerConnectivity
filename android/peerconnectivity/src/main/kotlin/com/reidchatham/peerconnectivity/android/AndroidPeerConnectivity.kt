//
//  AndroidPeerConnectivity.kt
//  PeerConnectivity
//
//  Created by Reid Chatham on 12/9/26.
//  Copyright © 2026 Reid Chatham. All rights reserved.
//

package com.reidchatham.peerconnectivity.android

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import com.reidchatham.peerconnectivity.PeerConnectionManager
import com.reidchatham.peerconnectivity.PeerConnectionPolicy
import com.reidchatham.peerconnectivity.PeerConnectionType
import com.reidchatham.peerconnectivity.PeerIdentity
import com.reidchatham.peerconnectivity.PeerInvitationPolicy
import com.reidchatham.peerconnectivity.PeerNetworkSecurity
import com.reidchatham.peerconnectivity.SocketConfigurator

/**
 * Creates a manager that discovers peers with NSD and delivers foreground listeners on the
 * main thread. Interoperates with iOS/macOS managers created with `backend: .networkFramework`,
 * the same `serviceType` and the same security mode.
 *
 * Display names are visible to nearby peers; avoid personal device names in production.
 */
@Suppress("FunctionName")
public fun PeerConnectionManager(
    context: Context,
    serviceType: String,
    security: PeerNetworkSecurity,
    connectionType: PeerConnectionType = PeerConnectionType.AUTOMATIC,
    displayName: String = defaultDisplayName(context),
    discoveryInfo: Map<String, String>? = null,
    invitationPolicy: PeerInvitationPolicy = PeerInvitationPolicy.AcceptAll,
    policy: PeerConnectionPolicy = PeerConnectionPolicy(),
): PeerConnectionManager {
    val name = PeerIdentity.sanitizedDisplayName(displayName)
    return PeerConnectionManager(
        serviceType = serviceType,
        connectionType = connectionType,
        displayName = name,
        security = security,
        discoveryInfo = discoveryInfo,
        invitationPolicy = invitationPolicy,
        discovery = NsdPeerDiscovery(context, name),
        callbackExecutor = context.mainExecutor,
        policy = policy,
        socketConfigurator = AndroidKeepalive,
    )
}

/** The user-visible device name when set, otherwise the model name. */
public fun defaultDisplayName(context: Context): String =
    Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL

/**
 * Sets TCP keepalive to the policy's 30/10/3 seconds so a vanished peer drops in under a
 * minute, matching the iOS link. Android has no public constants for these Linux options.
 */
internal object AndroidKeepalive : SocketConfigurator {
    private const val TCP_KEEPIDLE = 4
    private const val TCP_KEEPINTVL = 5
    private const val TCP_KEEPCNT = 6

    override fun configure(socket: java.net.Socket, policy: PeerConnectionPolicy) {
        SocketConfigurator.Default.configure(socket, policy)
        runCatching {
            ParcelFileDescriptor.fromSocket(socket).use { descriptor ->
                val fd = descriptor.fileDescriptor
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPIDLE, policy.keepaliveIdleSeconds)
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPINTVL, policy.keepaliveIntervalSeconds)
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPCNT, policy.keepaliveCount)
            }
        }
    }
}
