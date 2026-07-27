package com.wifichat.mesh

import com.google.gson.Gson
import com.wifichat.data.FileLogger
import com.wifichat.data.LocalDatabase
import com.wifichat.models.ChatMessage
import com.wifichat.models.MsgType
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Multi-hop mesh router inspired by BitChat.
 *
 * Each device is both a server and a relay. Messages carry a TTL
 * (max 7 hops) and are forwarded to all connected peers except the
 * ingress link (split-horizon). An LRU seen-set prevents duplicate
 * delivery, and a store-and-forward outbox queues messages for
 * offline peers.
 *
 * Topology: User1 ↔ User2 ↔ User3
 *   User3 cannot reach User1 directly but messages hop through User2.
 */
class MeshRouter(
    val nodeId: String,
    private val db: LocalDatabase,
    private val onMessageReceived: suspend (ChatMessage) -> Unit,
    private val onPeerListChanged: (List<String>) -> Unit,
) {
    private val TAG = "MeshRouter"
    private val gson = Gson()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Connected peer sessions keyed by peerId
    val peers = ConcurrentHashMap<String, PeerConnection>()
    private val connectedUrls = ConcurrentHashMap.newKeySet<String>()

    // Known users across the whole mesh (peerId -> list of usernames)
    val remoteUsers = ConcurrentHashMap<String, MutableSet<String>>()

    // Neighbor topology: nodeId -> set of neighbor nodeIds (for routing)
    val topology = ConcurrentHashMap<String, TopologyEntry>()

    // Local users on this device
    private val localUsers = ConcurrentHashMap.newKeySet<String>()

    private val httpClient = HttpClient(OkHttp) { install(WebSockets) }

    // Announce interval
    private var announceJob: Job? = null
    private var cleanupJob: Job? = null

    data class PeerConnection(
        val peerId: String,
        val session: WebSocketSession,
        val remoteNodeId: String = "",
        val url: String = "",
    )

    data class TopologyEntry(
        val nodeId: String,
        val neighbors: Set<String>,
        val users: Set<String>,
        val lastSeen: Long = System.currentTimeMillis(),
    )

    companion object {
        const val MAX_TTL = 7
        const val ANNOUNCE_INTERVAL_MS = 10_000L
        const val TOPOLOGY_STALE_MS = 60_000L
        const val SEEN_EXPIRY_MS = 5 * 60_000L
        const val MAX_OUTBOX_PER_PEER = 100
    }

    fun start() {
        announceJob = scope.launch {
            while (isActive) {
                broadcastAnnounce()
                delay(ANNOUNCE_INTERVAL_MS)
            }
        }
        cleanupJob = scope.launch {
            while (isActive) {
                delay(30_000)
                cleanupStaleTopology()
                db.cleanupSeen(SEEN_EXPIRY_MS)
            }
        }
    }

    // ── Peer connection management ────────────────────────────

    fun isConnectedTo(url: String): Boolean = connectedUrls.contains(url)

    fun connectToPeer(url: String) {
        if (connectedUrls.contains(url)) return
        connectedUrls.add(url)

        scope.launch {
            var retries = 0
            while (retries < 5 && isActive) {
                try {
                    httpClient.webSocket(url) {
                        val peerId = "peer-${UUID.randomUUID().toString().take(8)}"
                        val conn = PeerConnection(peerId, this, url = url)
                        peers[peerId] = conn
                        FileLogger.i(TAG, "Connected to mesh peer: $url ($peerId)")

                        // Send announce immediately
                        sendAnnounce(this)

                        // Flush queued messages for users on this peer
                        scope.launch { flushOutboxForPeer(peerId) }

                        try {
                            for (frame in incoming) {
                                if (frame is Frame.Text) {
                                    handlePeerMessage(frame.readText(), peerId)
                                }
                            }
                        } finally {
                            peers.remove(peerId)
                            val removedUsers = remoteUsers.remove(peerId) ?: emptySet()
                            if (removedUsers.isNotEmpty()) notifyPeerListChanged()
                            topology.remove(peerId)
                            connectedUrls.remove(url)
                            FileLogger.i(TAG, "Disconnected from peer: $url")
                        }
                    }
                    break // successful connection ended normally
                } catch (e: Exception) {
                    retries++
                    FileLogger.w(TAG, "Peer connect failed ($url, attempt $retries): ${e.message}")
                    delay(3000L * retries)
                }
            }
            connectedUrls.remove(url) // final cleanup
        }
    }

    suspend fun handleIncomingPeer(session: WebSocketSession) {
        val peerId = "in-${UUID.randomUUID().toString().take(8)}"
        val conn = PeerConnection(peerId, session)
        peers[peerId] = conn
        FileLogger.i(TAG, "Incoming mesh peer: $peerId")

        // Send announce
        sendAnnounce(session)

        // Flush outbox
        scope.launch { flushOutboxForPeer(peerId) }

        try {
            for (frame in session.incoming) {
                if (frame is Frame.Text) {
                    handlePeerMessage(frame.readText(), peerId)
                }
            }
        } finally {
            peers.remove(peerId)
            val removedUsers = remoteUsers.remove(peerId) ?: emptySet()
            if (removedUsers.isNotEmpty()) notifyPeerListChanged()
            topology.remove(peerId)
            FileLogger.i(TAG, "Incoming peer disconnected: $peerId")
        }
    }

    // ── Local user management ─────────────────────────────────

    fun addLocalUser(username: String) {
        localUsers.add(username)
    }

    fun removeLocalUser(username: String) {
        localUsers.remove(username)
    }

    fun getLocalUsers(): Set<String> = localUsers.toSet()

    fun getAllKnownUsers(): Set<String> {
        val all = mutableSetOf<String>()
        all.addAll(localUsers)
        remoteUsers.values.forEach { all.addAll(it) }
        return all
    }

    // ── Announce (peer topology advertisement) ────────────────

    private suspend fun broadcastAnnounce() {
        val msg = buildAnnounceMessage()
        val json = gson.toJson(msg)
        peers.values.forEach { conn ->
            scope.launch {
                try { conn.session.send(Frame.Text(json)) }
                catch (_: Exception) {}
            }
        }
    }

    private suspend fun sendAnnounce(session: WebSocketSession) {
        try {
            session.send(Frame.Text(gson.toJson(buildAnnounceMessage())))
        } catch (_: Exception) {}
    }

    private fun buildAnnounceMessage(): ChatMessage {
        return ChatMessage(
            type = MsgType.ANNOUNCE,
            nodeId = nodeId,
            users = getAllKnownUsers().toList(),
            neighbors = peers.values.map { it.remoteNodeId.ifBlank { it.peerId } },
            ts = System.currentTimeMillis(),
        )
    }

    // ── Message sending ───────────────────────────────────────

    /**
     * Send a message into the mesh. Attaches a unique message ID,
     * sets TTL, and floods to all peers.
     */
    suspend fun sendMessage(msg: ChatMessage) {
        val outMsg = msg.copy(
            messageId = msg.messageId ?: UUID.randomUUID().toString(),
            originNode = msg.originNode ?: nodeId,
            ttl = MAX_TTL,
            hops = 0,
            hopPath = listOf(nodeId),
        )

        // Mark as seen locally
        db.markSeen(outMsg.messageId!!)

        // Flood to all peers
        val json = gson.toJson(outMsg)
        peers.values.forEach { conn ->
            scope.launch {
                try { conn.session.send(Frame.Text(json)) }
                catch (e: Exception) {
                    FileLogger.w(TAG, "Send to ${conn.peerId} failed: ${e.message}")
                }
            }
        }
    }

    /**
     * Send a directed message to a specific user. If user is on a
     * connected peer, sends directly. If not reachable, queues to outbox.
     */
    suspend fun sendDirectMessage(msg: ChatMessage, targetUser: String) {
        val outMsg = msg.copy(
            messageId = msg.messageId ?: UUID.randomUUID().toString(),
            originNode = msg.originNode ?: nodeId,
            ttl = MAX_TTL,
            hops = 0,
            hopPath = listOf(nodeId),
        )

        db.markSeen(outMsg.messageId!!)

        if (isUserReachable(targetUser)) {
            // Flood — the target node will deliver locally
            val json = gson.toJson(outMsg)
            peers.values.forEach { conn ->
                scope.launch {
                    try { conn.session.send(Frame.Text(json)) }
                    catch (_: Exception) {}
                }
            }
        } else {
            // User not reachable — queue for store-and-forward
            db.enqueueMessage(targetUser, gson.toJson(outMsg))
            FileLogger.i(TAG, "Queued message for offline user: $targetUser (outbox: ${db.getOutboxSize()})")
        }
    }

    fun isUserReachable(username: String): Boolean {
        if (localUsers.contains(username)) return true
        return remoteUsers.values.any { it.contains(username) }
    }

    // ── Incoming message handling ─────────────────────────────

    private suspend fun handlePeerMessage(text: String, fromPeerId: String) {
        try {
            val msg = gson.fromJson(text, ChatMessage::class.java)
            when (msg.type) {
                MsgType.ANNOUNCE -> handleAnnounce(msg, fromPeerId)

                MsgType.MESH_SYNC, MsgType.MESH_USER_SYNC -> {
                    // Backward compat with Go server
                    msg.users?.let {
                        remoteUsers.getOrPut(fromPeerId) { ConcurrentHashMap.newKeySet() }.apply {
                            clear(); addAll(it)
                        }
                        notifyPeerListChanged()
                    }
                }

                // All relayable message types
                MsgType.MESSAGE, MsgType.DM, MsgType.IMAGE,
                MsgType.CALL_REQUEST, MsgType.CALL_ACCEPT, MsgType.CALL_REJECT,
                MsgType.CALL_OFFER, MsgType.CALL_ANSWER, MsgType.CALL_ICE,
                MsgType.CALL_END,
                MsgType.KEY_EXCHANGE, MsgType.TYPING,
                MsgType.DELIVERY_ACK, MsgType.READ_RECEIPT,
                MsgType.STORE_FORWARD -> {
                    relayMessage(msg, fromPeerId)
                }

                // Legacy wrapped mesh message
                MsgType.MESH_MESSAGE -> {
                    msg.payload?.let { relayMessage(it, fromPeerId) }
                }

                else -> {
                    // Unknown type — try to relay anyway if it has TTL
                    if (msg.ttl > 0 && msg.messageId != null) {
                        relayMessage(msg, fromPeerId)
                    }
                }
            }
        } catch (e: Exception) {
            FileLogger.w(TAG, "Failed to parse mesh message")
        }
    }

    private fun handleAnnounce(msg: ChatMessage, fromPeerId: String) {
        val remoteNodeId = msg.nodeId ?: fromPeerId

        // Update peer's remote node ID
        peers[fromPeerId]?.let { conn ->
            peers[fromPeerId] = conn.copy(remoteNodeId = remoteNodeId)
        }

        // Update user list
        val userSet = remoteUsers.getOrPut(fromPeerId) { ConcurrentHashMap.newKeySet() }
        val newUsers = msg.users?.toSet() ?: emptySet()
        if (userSet != newUsers) {
            userSet.clear()
            userSet.addAll(newUsers)
            notifyPeerListChanged()
        }

        // Update topology
        topology[remoteNodeId] = TopologyEntry(
            nodeId = remoteNodeId,
            neighbors = msg.neighbors?.toSet() ?: emptySet(),
            users = newUsers,
            lastSeen = System.currentTimeMillis(),
        )

        // Check outbox — flush messages for newly reachable users
        scope.launch {
            for (user in newUsers) {
                val queued = db.getQueuedMessages(user)
                if (queued.isNotEmpty()) {
                    flushOutboxForUser(user)
                }
            }
        }
    }

    /**
     * Core multi-hop relay logic.
     * 1. Dedup by message ID
     * 2. Deliver locally if this node has the target user
     * 3. Decrement TTL, add self to hop path
     * 4. Forward to all peers except ingress (split-horizon)
     */
    private suspend fun relayMessage(msg: ChatMessage, fromPeerId: String) {
        val msgId = msg.messageId ?: "${msg.type}:${msg.from}:${msg.ts}"

        // Dedup
        if (db.hasSeenMessage(msgId)) return
        db.markSeen(msgId)

        // Check TTL
        if (msg.ttl <= 0) {
            FileLogger.d(TAG, "Message TTL expired: $msgId")
            return
        }

        // Deliver locally if applicable
        onMessageReceived(msg)

        // Decrement TTL and forward (split-horizon: exclude ingress peer)
        val newHopPath = (msg.hopPath ?: emptyList()) + nodeId
        val forwarded = msg.copy(
            ttl = msg.ttl - 1,
            hops = msg.hops + 1,
            hopPath = newHopPath,
        )

        if (forwarded.ttl > 0) {
            val json = gson.toJson(forwarded)
            peers.forEach { (id, conn) ->
                if (id != fromPeerId) {
                    scope.launch {
                        try { conn.session.send(Frame.Text(json)) }
                        catch (_: Exception) {}
                    }
                }
            }
        }
    }

    // ── Store-and-forward outbox ──────────────────────────────

    private suspend fun flushOutboxForPeer(peerId: String) {
        val peerUsers = remoteUsers[peerId] ?: return
        for (user in peerUsers) {
            flushOutboxForUser(user)
        }
    }

    private suspend fun flushOutboxForUser(user: String) {
        val queued = db.getQueuedMessages(user)
        if (queued.isEmpty()) return

        FileLogger.i(TAG, "Flushing ${queued.size} queued messages for $user")
        for ((id, json) in queued) {
            try {
                val msg = gson.fromJson(json, ChatMessage::class.java)
                // Re-send with fresh TTL
                val refreshed = msg.copy(ttl = MAX_TTL, hops = 0, hopPath = listOf(nodeId))
                val outJson = gson.toJson(refreshed)

                peers.values.forEach { conn ->
                    scope.launch {
                        try { conn.session.send(Frame.Text(outJson)) }
                        catch (_: Exception) {}
                    }
                }
                db.removeQueuedMessage(id)
            } catch (e: Exception) {
                FileLogger.w(TAG, "Failed to flush queued message: ${e.message}")
            }
        }
    }

    // ── Topology management ──────────────────────────────────

    private fun cleanupStaleTopology() {
        val cutoff = System.currentTimeMillis() - TOPOLOGY_STALE_MS
        topology.entries.removeAll { it.value.lastSeen < cutoff }
    }

    fun getReachableNodes(): Map<String, TopologyEntry> {
        val cutoff = System.currentTimeMillis() - TOPOLOGY_STALE_MS
        return topology.filter { it.value.lastSeen >= cutoff }
    }

    fun getMeshStats(): MeshStats {
        return MeshStats(
            nodeId = nodeId,
            directPeers = peers.size,
            totalReachableUsers = getAllKnownUsers().size,
            topologyNodes = topology.size,
            outboxSize = db.getOutboxSize(),
        )
    }

    private fun notifyPeerListChanged() {
        onPeerListChanged(getAllKnownUsers().toList())
    }

    // ── Lifecycle ────────────────────────────────────────────

    fun destroy() {
        announceJob?.cancel()
        cleanupJob?.cancel()
        scope.cancel()
        httpClient.close()
    }

    data class MeshStats(
        val nodeId: String,
        val directPeers: Int,
        val totalReachableUsers: Int,
        val topologyNodes: Int,
        val outboxSize: Int,
    )
}
