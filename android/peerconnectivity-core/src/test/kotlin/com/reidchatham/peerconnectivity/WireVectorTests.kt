package com.reidchatham.peerconnectivity

import org.bouncycastle.tls.CipherSuite
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.Base64

/** Checks the Kotlin codecs against interop/vectors.json, which the Swift tests also check. */
class WireVectorTests {

    private val vectors = JSONObject(File(System.getProperty("peerconnectivity.vectors")).readText())

    private fun String.hex(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun framesEncodeAndDecodeToGoldenBytes() {
        val frames = vectors.getJSONArray("frames")
        val stream = java.io.ByteArrayOutputStream()
        for (i in 0 until frames.length()) {
            val vector = frames.getJSONObject(i)
            val frame = PeerFrame(FrameKind.of(vector.getInt("kind"))!!, vector.getString("payloadHex").hex())
            assertArrayEquals(vector.getString("encodedHex").hex(), frame.encoded())
            stream.write(frame.encoded())
        }
        // Delivered one byte at a time, the decoder still yields every frame.
        val decoder = PeerFrameDecoder()
        val decoded = stream.toByteArray().flatMap { decoder.append(byteArrayOf(it)) }
        assertEquals(frames.length(), decoded.size)
        decoded.forEachIndexed { i, frame ->
            assertEquals(frames.getJSONObject(i).getInt("kind"), frame.kind.raw)
            assertArrayEquals(frames.getJSONObject(i).getString("payloadHex").hex(), frame.payload)
        }
    }

    @Test
    fun invalidHeadersMakeTheDecoderTerminal() {
        val headers = vectors.getJSONArray("invalidFrameHeadersHex")
        for (i in 0 until headers.length()) {
            val decoder = PeerFrameDecoder()
            assertThrows { decoder.append(headers.getString(i).hex()) }
            assertThrows { decoder.append(PeerFrame(FrameKind.DATA).encoded()) }
        }
    }

    @Test
    fun handshakeDecodesAndRoundTrips() {
        val vector = vectors.getJSONObject("handshake")
        val identity = HandshakeCodec.decode(vector.getString("json").toByteArray())
        assertEquals(PeerIdentity(vector.getString("identifier"), vector.getString("displayName")), identity)
        assertEquals(identity, HandshakeCodec.decode(HandshakeCodec.encode(identity!!)))

        val rejected = vectors.getJSONArray("rejectedHandshakes")
        for (i in 0 until rejected.length()) assertNull(HandshakeCodec.decode(rejected.getString(i).toByteArray()))
    }

    @Test
    fun invitationsDecodeAndRoundTrip() {
        val vector = vectors.getJSONObject("invitation")
        val invitation = PeerInvitation.decode(vector.getString("json").toByteArray())!!
        assertArrayEquals(Base64.getDecoder().decode(vector.getString("contextBase64")), invitation.context)
        assertEquals(vector.getDouble("timeout"), invitation.timeoutSeconds, 0.0)
        val again = PeerInvitation.decode(invitation.encode())!!
        assertArrayEquals(invitation.context, again.context)

        val bare = vectors.getJSONObject("invitationWithoutContext")
        val decoded = PeerInvitation.decode(bare.getString("json").toByteArray())!!
        assertNull(decoded.context)
        assertEquals(bare.getDouble("timeout"), decoded.timeoutSeconds, 0.0)
        assertTrue(!JSONObject(String(decoded.encode())).has("context"))
    }

    @Test
    fun messageEnvelopeMatchesSwiftSendMessage() {
        val vector = vectors.getJSONObject("messageEnvelope")
        val (type, payload) = MessageEnvelope.decode(vector.getString("json").toByteArray())!!
        assertEquals(vector.getString("type"), type)
        assertEquals(vector.getString("payloadJson"), String(payload))
        val encoded = JSONObject(String(MessageEnvelope.encode(type, payload)))
        val expected = JSONObject(vector.getString("json"))
        assertEquals(expected.getString("type"), encoded.getString("type"))
        assertEquals(expected.getString("payload"), encoded.getString("payload"))
    }

    @Test
    fun bonjourTypesAndTxtRecordsMatch() {
        val types = vectors.getJSONArray("bonjourTypes")
        for (i in 0 until types.length()) {
            val vector = types.getJSONObject(i)
            assertEquals(vector.getString("bonjourType"), PeerDiscoveryRecord.bonjourType(vector.getString("serviceType")))
        }
        val records = vectors.getJSONArray("txtRecords")
        for (i in 0 until records.length()) {
            val vector = records.getJSONObject(i)
            val txt = vector.getJSONObject("txt").let { json -> json.keySet().associateWith { json.getString(it) } }
            val record = PeerDiscoveryRecord.parse(txt)
            if (!vector.getBoolean("valid")) {
                assertNull(record)
                continue
            }
            assertNotNull(record)
            assertEquals(vector.getString("identifier"), record!!.identity.identifier)
            assertEquals(vector.getString("displayName"), record.identity.displayName)
            val appInfo = vector.getJSONObject("appInfo").let { json -> json.keySet().associateWith { json.getString(it) } }
            assertEquals(appInfo, record.appInfo)
            assertEquals(txt.filterKeys { it.startsWith("pc-") } + appInfo, record.txtRecord)
        }
    }

    @Test
    fun tieBreakKeepsTheSameConnectionAsSwift() {
        val cases = vectors.getJSONArray("tieBreak")
        for (i in 0 until cases.length()) {
            val vector = cases.getJSONObject(i)
            val local = PeerIdentity(vector.getString("local"), "L")
            val remote = PeerIdentity(vector.getString("remote"), "R")
            val expected = if (vector.getString("keep") == "outbound") Direction.OUTBOUND else Direction.INBOUND
            assertEquals(expected, ConnectionRegistry.resolveDuplicate(local, remote, Direction.INBOUND, Direction.OUTBOUND))
            assertEquals(expected, ConnectionRegistry.resolveDuplicate(local, remote, Direction.OUTBOUND, Direction.INBOUND))
        }
    }

    @Test
    fun pskParametersMatch() {
        val psk = vectors.getJSONObject("psk")
        assertEquals(psk.getString("identity"), SecureChannel.PSK_IDENTITY)
        val names = psk.getJSONArray("cipherSuites").let { array -> (0 until array.length()).map { array.getString(it) } }
        assertEquals(names.map { CipherSuite::class.java.getField(it).getInt(null) }, SecureChannel.PSK_CIPHER_SUITES.toList())
    }

    private fun assertThrows(body: () -> Unit) {
        try {
            body()
        } catch (_: InvalidFrameException) {
            return
        }
        fail("expected InvalidFrameException")
    }
}
