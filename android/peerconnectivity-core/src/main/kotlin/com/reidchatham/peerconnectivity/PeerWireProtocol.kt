//
//  PeerWireProtocol.kt
//  PeerConnectivity
//
//  Created by Reid Chatham on 12/9/26.
//  Copyright © 2026 Reid Chatham. All rights reserved.
//
//  Byte-for-byte port of Sources/PeerNetworkProtocol.swift. See docs/WireProtocol.md.
//

package com.reidchatham.peerconnectivity

import org.json.JSONObject
import java.util.Base64

/** Protocol version carried in the handshake and the `pc-v` TXT key. */
internal const val PROTOCOL_VERSION: Int = 2

internal enum class FrameKind(val raw: Int) {
    DATA(1), HANDSHAKE(2), ADMITTED(3), INVITATION(4), DECLINED(5);

    companion object {
        fun of(raw: Int): FrameKind? = entries.firstOrNull { it.raw == raw }
    }
}

/** `[kind u8][length u32 big-endian][payload]`, payload at most 1 MiB. */
internal class PeerFrame(val kind: FrameKind, val payload: ByteArray = ByteArray(0)) {

    fun encoded(): ByteArray {
        val out = ByteArray(HEADER_LENGTH + payload.size)
        out[0] = kind.raw.toByte()
        val length = payload.size
        out[1] = (length ushr 24).toByte()
        out[2] = (length ushr 16).toByte()
        out[3] = (length ushr 8).toByte()
        out[4] = length.toByte()
        payload.copyInto(out, HEADER_LENGTH)
        return out
    }

    companion object {
        const val HEADER_LENGTH: Int = 5
        const val MAX_PAYLOAD_LENGTH: Int = 1024 * 1024
    }
}

internal class InvalidFrameException : Exception("PeerConnectivity: invalid frame")

/**
 * Incremental decoder. Each payload is allocated once from its header and filled as bytes
 * arrive, so a large frame delivered in small reads is never re-copied. After one invalid
 * frame it stays terminal, as the Swift decoder does.
 */
internal class PeerFrameDecoder {
    private val header = ByteArray(PeerFrame.HEADER_LENGTH)
    private var headerFilled = 0
    private var kind: FrameKind? = null
    private var payload: ByteArray? = null
    private var payloadFilled = 0
    private var isTerminal = false

    @Throws(InvalidFrameException::class)
    fun append(data: ByteArray, offset: Int = 0, length: Int = data.size): List<PeerFrame> {
        if (isTerminal) throw InvalidFrameException()
        val frames = mutableListOf<PeerFrame>()
        var position = offset
        val end = offset + length
        while (position < end) {
            val body = payload
            if (body == null) {
                val count = minOf(PeerFrame.HEADER_LENGTH - headerFilled, end - position)
                data.copyInto(header, headerFilled, position, position + count)
                headerFilled += count
                position += count
                if (headerFilled == PeerFrame.HEADER_LENGTH) startPayload()
            } else {
                val count = minOf(body.size - payloadFilled, end - position)
                data.copyInto(body, payloadFilled, position, position + count)
                payloadFilled += count
                position += count
            }
            val ready = payload
            if (ready != null && payloadFilled == ready.size) {
                frames += PeerFrame(kind!!, ready)
                payload = null
                headerFilled = 0
            }
        }
        return frames
    }

    private fun startPayload() {
        val parsedKind = FrameKind.of(header[0].toInt() and 0xFF)
        val length = ((header[1].toLong() and 0xFF) shl 24) or ((header[2].toLong() and 0xFF) shl 16) or
            ((header[3].toLong() and 0xFF) shl 8) or (header[4].toLong() and 0xFF)
        if (parsedKind == null || length > PeerFrame.MAX_PAYLOAD_LENGTH) {
            isTerminal = true
            throw InvalidFrameException()
        }
        kind = parsedKind
        payload = ByteArray(length.toInt())
        payloadFilled = 0
    }
}

/** `{"protocolVersion":2,"identity":{"identifier":…,"displayName":…}}` */
internal object HandshakeCodec {
    fun encode(identity: PeerIdentity): ByteArray = JSONObject()
        .put("protocolVersion", PROTOCOL_VERSION)
        .put("identity", JSONObject()
            .put("identifier", identity.identifier)
            .put("displayName", identity.displayName))
        .toString().toByteArray(Charsets.UTF_8)

    /** Returns the identity only for a well-formed version-2 handshake. */
    fun decode(payload: ByteArray): PeerIdentity? = runCatching {
        val json = JSONObject(String(payload, Charsets.UTF_8))
        if (json.getInt("protocolVersion") != PROTOCOL_VERSION) return null
        val identity = json.getJSONObject("identity")
        PeerIdentity(identity.getString("identifier"), identity.getString("displayName"))
    }.getOrNull()
}

/** Invitation sent by the connecting peer. Context is public, unauthenticated metadata. */
public class PeerInvitation(public val context: ByteArray? = null, public val timeoutSeconds: Double = 30.0) {

    internal val isValid: Boolean
        get() = (context?.size ?: 0) <= MAX_CONTEXT_LENGTH && timeoutSeconds.isFinite() && timeoutSeconds > 0

    internal fun encode(): ByteArray {
        val json = JSONObject()
        context?.let { json.put("context", Base64.getEncoder().encodeToString(it)) }
        json.put("timeout", timeoutSeconds)
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    internal companion object {
        const val MAX_CONTEXT_LENGTH: Int = 64 * 1024

        fun decode(payload: ByteArray): PeerInvitation? = runCatching {
            val json = JSONObject(String(payload, Charsets.UTF_8))
            val context = if (json.has("context") && !json.isNull("context")) {
                Base64.getDecoder().decode(json.getString("context"))
            } else null
            PeerInvitation(context, json.getDouble("timeout"))
        }.getOrNull()
    }
}

/**
 * Typed-message envelope shared with Swift's `sendMessage`/`observeMessages`:
 * `{"type":<base64 UTF-8 type name>,"payload":<base64 JSON>}`.
 */
internal object MessageEnvelope {
    fun encode(type: String, payload: ByteArray): ByteArray = JSONObject()
        .put("type", Base64.getEncoder().encodeToString(type.toByteArray(Charsets.UTF_8)))
        .put("payload", Base64.getEncoder().encodeToString(payload))
        .toString().toByteArray(Charsets.UTF_8)

    fun decode(data: ByteArray): Pair<String, ByteArray>? = runCatching {
        val json = JSONObject(String(data, Charsets.UTF_8))
        val type = String(Base64.getDecoder().decode(json.getString("type")), Charsets.UTF_8)
        type to Base64.getDecoder().decode(json.getString("payload"))
    }.getOrNull()
}

/** Bonjour/NSD discovery record: reserved `pc-` keys plus app-provided metadata. */
public class PeerDiscoveryRecord internal constructor(
    public val identity: PeerIdentity,
    /** App entries only; reserved and malformed remote entries are dropped. */
    public val appInfo: Map<String, String>,
) {
    /** Entries to publish. Reserved keys always win over app keys. */
    public val txtRecord: Map<String, String>
        get() = appInfo + mapOf(
            IDENTIFIER_KEY to identity.identifier,
            DISPLAY_NAME_KEY to identity.displayName,
            VERSION_KEY to PROTOCOL_VERSION.toString(),
        )

    public companion object {
        internal const val IDENTIFIER_KEY = "pc-id"
        internal const val DISPLAY_NAME_KEY = "pc-name"
        internal const val VERSION_KEY = "pc-v"
        private const val RESERVED_PREFIX = "pc-"
        private const val MAX_ENTRY_BYTES = 255
        private const val MAX_TXT_DISPLAY_NAME_BYTES = 247

        /** `_<serviceType>._tcp`, unless the caller already passed a full Bonjour type. */
        public fun bonjourType(serviceType: String): String =
            if (serviceType.startsWith("_") && serviceType.endsWith("._tcp")) serviceType else "_$serviceType._tcp"

        /** Same rules as Swift's `isValidServiceType`: 1–15 of `[a-z0-9-]`, a letter, no edge or double hyphens. */
        public fun isValidServiceType(serviceType: String): Boolean =
            serviceType.length in 1..15 &&
                serviceType.all { it in 'a'..'z' || it in '0'..'9' || it == '-' } &&
                serviceType.any { it in 'a'..'z' } &&
                !serviceType.startsWith("-") && !serviceType.endsWith("-") && "--" !in serviceType

        /** Same rules as Swift's `isValidNetworkDiscoveryInfo`. */
        public fun isValidAppInfo(appInfo: Map<String, String>): Boolean =
            appInfo.all { (key, value) -> isValidAppEntry(key, value) }

        internal fun forLocal(identity: PeerIdentity, appInfo: Map<String, String>): PeerDiscoveryRecord =
            PeerDiscoveryRecord(
                PeerIdentity(
                    truncateUtf8(identity.identifier, PeerIdentity.MAX_IDENTIFIER_BYTES),
                    truncateUtf8(identity.displayName, MAX_TXT_DISPLAY_NAME_BYTES),
                ),
                appInfo,
            )

        /** Parses a remote record; returns null for missing, malformed or other-version records. */
        public fun parse(txt: Map<String, String>): PeerDiscoveryRecord? {
            val identifier = txt[IDENTIFIER_KEY] ?: return null
            val displayName = txt[DISPLAY_NAME_KEY] ?: return null
            val version = txt[VERSION_KEY] ?: return null
            if (version.toIntOrNull() != PROTOCOL_VERSION) return null
            if (!PeerIdentity.isValidIdentifier(identifier)) return null
            if (displayName.isEmpty() || displayName.utf8Size() > MAX_TXT_DISPLAY_NAME_BYTES) return null
            if (!isEntryByteSafe(IDENTIFIER_KEY, identifier) ||
                !isEntryByteSafe(DISPLAY_NAME_KEY, displayName) ||
                !isEntryByteSafe(VERSION_KEY, version)
            ) return null
            return PeerDiscoveryRecord(
                PeerIdentity(identifier, displayName),
                txt.filter { (key, value) -> isValidAppEntry(key, value) },
            )
        }

        private fun isValidAppEntry(key: String, value: String): Boolean =
            key.isNotEmpty() &&
                !key.lowercase().startsWith(RESERVED_PREFIX) &&
                key.all { it.code in 0x20..0x7E && it != '=' } &&
                isEntryByteSafe(key, value)

        private fun isEntryByteSafe(key: String, value: String): Boolean =
            key.utf8Size() + 1 + value.utf8Size() <= MAX_ENTRY_BYTES
    }
}
