//
//  MainActivity.kt
//  PeerConnectivity sample
//
//  Created by Reid Chatham on 12/9/26.
//  Copyright © 2026 Reid Chatham. All rights reserved.
//

package com.reidchatham.peerconnectivity.sample

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.reidchatham.peerconnectivity.PeerConnectionEvent
import com.reidchatham.peerconnectivity.PeerConnectionManager
import com.reidchatham.peerconnectivity.PeerNetworkSecurity
import com.reidchatham.peerconnectivity.android.PeerConnectionManager
import org.json.JSONObject
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

/**
 * Talks to the iOS PeerConnectivityDemo in Network mode: same `local` service type, same
 * Base64 TLS key, and the same `demo.text` message.
 */
class MainActivity : Activity() {

    private var manager: PeerConnectionManager? = null
    private lateinit var keyField: EditText
    private lateinit var startButton: Button
    private lateinit var status: TextView
    private lateinit var messageField: EditText
    private lateinit var log: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val padding = (16 * resources.displayMetrics.density).toInt()
        keyField = EditText(this).apply {
            hint = "Base64 shared key (32+ decoded bytes)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            intent.getStringExtra("psk")?.let(::setText)
        }
        val generate = Button(this).apply {
            text = "Generate test key"
            setOnClickListener {
                keyField.setText(Base64.getEncoder().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes)))
                keyField.inputType = InputType.TYPE_CLASS_TEXT
            }
        }
        startButton = Button(this).apply { text = "Start"; setOnClickListener { toggle() } }
        status = TextView(this).apply { text = "Stopped" }
        messageField = EditText(this).apply { hint = "Message" }
        val send = Button(this).apply { text = "Send to all"; setOnClickListener { sendMessage() } }
        log = TextView(this).apply { setTextIsSelectable(true) }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
            listOf(keyField, generate, startButton, status, messageField, send, log).forEach { addView(it, MATCH_PARENT, WRAP_CONTENT) }
        }
        setContentView(ScrollView(this).apply { addView(column, MATCH_PARENT, WRAP_CONTENT) })
        if (intent.getBooleanExtra("autostart", false)) toggle()
    }

    override fun onDestroy() {
        manager?.stop()
        super.onDestroy()
    }

    private fun toggle() {
        manager?.let {
            it.stop()
            manager = null
            startButton.text = "Start"
            return
        }
        val key = runCatching { Base64.getDecoder().decode(keyField.text.toString().trim()) }.getOrNull()
        if (key == null || key.size < 32) {
            append("Enter a Base64 key of at least 32 bytes, the same as on iOS.")
            return
        }
        manager = PeerConnectionManager(this, serviceType = "local", security = PeerNetworkSecurity.PreSharedKey(key)).also {
            it.listenOn("sample", listener = ::handle)
            it.start()
        }
        startButton.text = "Stop"
    }

    private fun handle(event: PeerConnectionEvent) {
        val manager = manager ?: return
        when (event) {
            PeerConnectionEvent.Started -> append("Started as ${manager.peer.displayName}")
            PeerConnectionEvent.Ended -> append("Stopped")
            is PeerConnectionEvent.FoundPeer -> append("Found ${event.peer.displayName}")
            is PeerConnectionEvent.LostPeer -> append("Lost ${event.peer.displayName}")
            is PeerConnectionEvent.DevicesChanged -> append("${event.peer.displayName}: ${event.peer.status}")
            is PeerConnectionEvent.ReceivedMessage -> if (event.messageType == DEMO_MESSAGE_TYPE) {
                val json = JSONObject(String(event.data))
                append("${json.optString("senderDisplayName")}: ${json.optString("text")}")
            }
            is PeerConnectionEvent.Error -> append("Error: ${event.error.message}")
            else -> Unit
        }
        val connected = manager.connectedPeers.joinToString { it.displayName }.ifEmpty { "none" }
        status.text = "Connected: $connected · Nearby: ${manager.foundPeers.size}"
    }

    private fun sendMessage() {
        val manager = manager ?: return
        val text = messageField.text.toString().ifBlank { return }
        // Swift's default Date encoding is seconds since 2001-01-01, not the Unix epoch.
        val payload = JSONObject()
            .put("text", text)
            .put("sentAt", System.currentTimeMillis() / 1000.0 - APPLE_REFERENCE_DATE_OFFSET)
            .put("senderDisplayName", manager.peer.displayName)
        manager.sendMessage(DEMO_MESSAGE_TYPE, payload.toString().toByteArray()) { failures ->
            runOnUiThread { if (failures.isNotEmpty()) append("Send failed to ${failures.keys.joinToString { it.displayName }}") }
        }
        append("Me: $text")
        messageField.text.clear()
    }

    private fun append(line: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        log.append("$time  $line\n")
    }

    private companion object {
        const val DEMO_MESSAGE_TYPE = "demo.text"
        const val APPLE_REFERENCE_DATE_OFFSET = 978_307_200.0
    }
}
