package com.wifichat.mesh

import com.google.gson.Gson
import com.wifichat.data.FileLogger
import com.wifichat.models.ChatMessage
import com.wifichat.models.MsgType
import com.wifichat.server.Hub
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class MeshManager(
    private val nodeId: String,
    private val hub: Hub,
    private val port: Int
) {
    private val TAG = "MeshManager"
    private val gson = Gson()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val peers = ConcurrentHashMap<String, WebSocketSession>()
    private val connectedUrls = ConcurrentHashMap.newKeySet<String>()
    private val seenMessages = ConcurrentHashMap<String, Long>()

    private val httpClient = HttpClient(OkHttp) {
        install(WebSockets)
    }

    fun isConnectedTo(url: String): Boolean = connectedUrls.contains(url)

    fun connectToPeer(url: String) {
        if (connectedUrls.contains(url)) return
        connectedUrls.add(url)

        scope.launch {
            var retries = 0
            while (retries < 3) {
                try {
                    httpClient.webSocket(url) {
                        // Send hello with Go-compatible mesh_sync
                        send(Frame.Text(gson.toJson(ChatMessage(
                            type = MsgType.MESH_SYNC,
                            nodeId = nodeId,
                            users = hub.getLocalUsernames()
                        ))))

                        val peerId = "peer-${url.hashCode()}"
                        peers[peerId] = this
                        FileLogger.i(TAG, "Connected to peer: $url")

                        try {
                            for (frame in incoming) {
                                if (frame is Frame.Text) {
                                    handlePeerMessage(frame.readText(), peerId)
                                }
                            }
                        } finally {
                            peers.remove(peerId)
                            connectedUrls.remove(url)
                            FileLogger.i(TAG, "Disconnected from peer: $url")
                        }
                    }
                    break
                } catch (e: Exception) {
                    retries++
                    FileLogger.w(TAG, "Peer connect failed ($url): ${e.message} — retrying in 5s")
                    delay(5000)
                }
            }
        }
    }

    suspend fun handleIncomingPeer(session: WebSocketSession) {
        val peerId = "incoming-${UUID.randomUUID()}"
        peers[peerId] = session
        FileLogger.i(TAG, "Incoming peer connection: $peerId")

        // Send our users with Go-compatible mesh_sync
        session.send(Frame.Text(gson.toJson(ChatMessage(
            type = MsgType.MESH_SYNC,
            nodeId = nodeId,
            users = hub.getLocalUsernames()
        ))))

        try {
            for (frame in session.incoming) {
                if (frame is Frame.Text) {
                    handlePeerMessage(frame.readText(), peerId)
                }
            }
        } finally {
            peers.remove(peerId)
            hub.remoteUsers.remove(peerId)
            FileLogger.i(TAG, "Peer disconnected: $peerId")
        }
    }

    private suspend fun handlePeerMessage(text: String, peerId: String) {
        try {
            val msg = gson.fromJson(text, ChatMessage::class.java)
            when (msg.type) {
                // Go-compatible mesh_sync
                MsgType.MESH_SYNC, MsgType.MESH_USER_SYNC -> {
                    hub.updateRemoteUsers(peerId, msg.users ?: emptyList())
                }
                // Announce — topology advertisement (Go + Android interop)
                MsgType.ANNOUNCE -> {
                    val msgKey = msg.messageId ?: msg.id ?: "${msg.type}:${msg.nodeId}:${msg.ts}"
                    if (seenMessages.containsKey(msgKey)) return
                    seenMessages[msgKey] = System.currentTimeMillis()

                    hub.updateRemoteUsers(peerId, msg.users ?: emptyList())
                    forwardToPeers(text, peerId)
                    cleanupSeenMessages()
                }
                // All relayable message types (Go sends raw messages directly over mesh)
                MsgType.MESSAGE, MsgType.DM, MsgType.IMAGE,
                MsgType.CALL_REQUEST, MsgType.CALL_ACCEPT, MsgType.CALL_REJECT,
                MsgType.CALL_OFFER, MsgType.CALL_ANSWER, MsgType.CALL_ICE,
                MsgType.CALL_END,
                MsgType.KEY_EXCHANGE, MsgType.TYPING,
                MsgType.DELIVERY_ACK, MsgType.READ_RECEIPT,
                MsgType.STORE_FORWARD -> {
                    // Deduplicate by message_id (UUID), falling back to id field
                    val msgKey = msg.messageId ?: msg.id ?: "${msg.type}:${msg.from}:${msg.ts}"
                    if (seenMessages.containsKey(msgKey)) return
                    seenMessages[msgKey] = System.currentTimeMillis()

                    hub.handleMeshMessage(msg)
                    forwardToPeers(text, peerId)
                    cleanupSeenMessages()
                }
                // Legacy Android wrapped mesh message
                MsgType.MESH_MESSAGE -> {
                    val msgId = msg.messageId ?: return
                    if (seenMessages.containsKey(msgId)) return
                    seenMessages[msgId] = System.currentTimeMillis()

                    msg.payload?.let { hub.handleMeshMessage(it) }
                    forwardToPeers(text, peerId)
                    cleanupSeenMessages()
                }
            }
        } catch (e: Exception) {
            FileLogger.w(TAG, "Failed to parse mesh message")
        }
    }

    suspend fun broadcastMessage(msg: ChatMessage) {
        // Send raw message (Go-compatible) — no wrapping
        val msgKey = msg.messageId ?: msg.id ?: "${msg.type}:${msg.from}:${msg.ts}"
        seenMessages[msgKey] = System.currentTimeMillis()

        val json = gson.toJson(msg)

        peers.values.forEach { session ->
            scope.launch {
                try {
                    session.send(Frame.Text(json))
                } catch (e: Exception) {
                    FileLogger.w(TAG, "Failed to send to peer")
                }
            }
        }
    }

    suspend fun syncUsers(users: List<String>) {
        val msg = gson.toJson(ChatMessage(
            type = MsgType.MESH_SYNC,
            nodeId = nodeId,
            users = users
        ))
        peers.values.forEach { session ->
            scope.launch {
                try { session.send(Frame.Text(msg)) } catch (_: Exception) {}
            }
        }
    }

    private suspend fun forwardToPeers(json: String, excludePeerId: String) {
        peers.forEach { (id, session) ->
            if (id != excludePeerId) {
                scope.launch {
                    try { session.send(Frame.Text(json)) } catch (_: Exception) {}
                }
            }
        }
    }

    private fun cleanupSeenMessages() {
        val cutoff = System.currentTimeMillis() - 300_000 // 5 minutes, matches Go mesh and MeshRouter
        seenMessages.entries.removeAll { it.value < cutoff }
    }

    fun destroy() {
        scope.cancel()
        httpClient.close()
    }
}
