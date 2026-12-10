//
//  PeerIdentity.kt
//  PeerConnectivity
//
//  Created by Reid Chatham on 12/9/26.
//  Copyright © 2026 Reid Chatham. All rights reserved.
//

package com.reidchatham.peerconnectivity

import java.util.UUID

/**
 * Identity exchanged in the handshake and published in discovery. Matches Swift's `PeerIdentity`.
 *
 * Both fields are self-asserted: in pre-shared-key mode any key holder can claim any identity.
 */
public data class PeerIdentity(val identifier: String, val displayName: String) {

    public companion object {
        internal const val MAX_IDENTIFIER_BYTES: Int = 180
        internal const val MAX_DISPLAY_NAME_BYTES: Int = 63

        /** A fresh per-launch identifier, formatted like Swift's `UUID().uuidString`. */
        public fun newIdentifier(): String = UUID.randomUUID().toString().uppercase()

        internal fun isValidIdentifier(identifier: String): Boolean =
            identifier.isNotEmpty() && identifier.utf8Size() <= MAX_IDENTIFIER_BYTES

        /** Non-empty and no more than 63 UTF-8 bytes, as Swift's `Peer.isValidDisplayName`. */
        public fun isValidDisplayName(displayName: String): Boolean =
            displayName.isNotEmpty() && displayName.utf8Size() <= MAX_DISPLAY_NAME_BYTES

        /** Truncates to 63 UTF-8 bytes on a code-point boundary, falling back to `fallback` when empty. */
        public fun sanitizedDisplayName(displayName: String, fallback: String = "Peer"): String {
            val candidate = truncateUtf8(displayName.ifEmpty { fallback }, MAX_DISPLAY_NAME_BYTES)
            if (candidate.isNotEmpty()) return candidate
            return truncateUtf8(fallback, MAX_DISPLAY_NAME_BYTES).ifEmpty { "Peer" }
        }
    }
}

/** Status of a peer relative to the local session. */
public enum class PeerStatus { CURRENT_USER, CONNECTED, CONNECTING, NOT_CONNECTED }

/** A peer on the network. Peers compare equal by identity, as in Swift. */
public class Peer(public val identity: PeerIdentity, public val status: PeerStatus) {
    public val displayName: String get() = identity.displayName

    override fun equals(other: Any?): Boolean = other is Peer && other.identity == identity
    override fun hashCode(): Int = identity.hashCode()
    override fun toString(): String = "Peer(${identity.displayName}, $status)"
}

internal fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size

/** Truncates to at most [maxBytes] UTF-8 bytes without splitting a code point. */
internal fun truncateUtf8(value: String, maxBytes: Int): String {
    if (value.utf8Size() <= maxBytes) return value
    var bytes = 0
    var end = 0
    while (end < value.length) {
        val codePoint = value.codePointAt(end)
        val size = String(Character.toChars(codePoint)).utf8Size()
        if (bytes + size > maxBytes) break
        bytes += size
        end += Character.charCount(codePoint)
    }
    return value.substring(0, end)
}
