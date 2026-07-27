package com.wifichat.server

import com.wifichat.data.FileLogger
import com.wifichat.mesh.MeshManager
import com.wifichat.mesh.MeshRouter
import com.wifichat.models.ChatMessage
import com.wifichat.models.MsgType
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

class Hub(val store: MessageStore) {
    private val TAG = "Hub"
    private val mutex = Mutex()

    val clients = ConcurrentHashMap<Client, Boolean>()
    val userClients = ConcurrentHashMap<String, Client>()
    val rooms = ConcurrentHashMap<String, MutableSet<Client>>()

    // Public keys for E2EE
    val publicKeys = ConcurrentHashMap<String, String>()

    // Join cooldown to suppress duplicate "joined" on refresh
    private val joinCooldown = ConcurrentHashMap<String, Long>()

    // Remote users from mesh
    val remoteUsers = ConcurrentHashMap<String, List<String>>()

    var mesh: MeshManager? = null
    var meshRouter: MeshRouter? = null

    // Rate limiting
    private val rateLimiter = ConcurrentHashMap<String, Long>()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    companion object {
        const val MAX_MESSAGE_LENGTH = 10000
    }

    init {
        rooms["general"] = ConcurrentHashMap.newKeySet()
    }

    fun getLocalUsernames(): List<String> = userClients.keys().toList()

    fun getAllUsernames(): List<String> {
        val all = mutableSetOf<String>()
        all.addAll(userClients.keys())
        remoteUsers.values.forEach { all.addAll(it) }
        meshRouter?.getAllKnownUsers()?.let { all.addAll(it) }
        return all.toList()
    }

    fun getAllPublicKeys(): Map<String, String> = publicKeys.toMap()

    suspend fun registerClient(client: Client) {
        clients[client] = true
    }

    suspend fun unregisterClient(client: Client) {
        clients.remove(client)
        val username = client.username
        if (username.isNotEmpty()) {
            // Only broadcast "user left" if this client is still the owner
            val isOwner = userClients[username] == client
            if (isOwner) {
                userClients.remove(username)
                publicKeys.remove(username)

                rooms.forEach { (room, members) ->
                    if (members.remove(client)) {
                        broadcastToRoom(room, ChatMessage(
                            type = MsgType.USER_LEFT, username = username,
                            room = room, ts = System.currentTimeMillis()
                        ), exclude = null)
                    }
                }
                broadcastUserList()
                mesh?.let { m ->
                    scope.launch { m.syncUsers(getLocalUsernames()) }
                }
                meshRouter?.removeLocalUser(username)
                FileLogger.i(TAG, "User $username left")
            } else {
                // Stale client from refresh; silently remove from rooms
                rooms.values.forEach { it.remove(client) }
            }
        }
    }

    suspend fun processMessage(client: Client, msg: ChatMessage) {
        // Rate limit: max 30 messages per second per client
        val now = System.currentTimeMillis()
        val key = "rate:${client.username}"
        val lastTs = rateLimiter[key] ?: 0L
        if (now - lastTs < 33) return // throttle
        rateLimiter[key] = now

        when (msg.type) {
            MsgType.JOIN -> handleJoin(client, msg)
            MsgType.MESSAGE -> handleMessage(client, msg)
            MsgType.IMAGE -> handleImage(client, msg)
            MsgType.DM -> handleDM(client, msg)
            MsgType.CREATE_ROOM -> handleCreateRoom(client, msg)
            MsgType.JOIN_ROOM -> handleJoinRoom(client, msg)
            MsgType.LEAVE_ROOM -> handleLeaveRoom(client, msg)
            MsgType.TYPING -> handleTyping(client, msg)
            MsgType.LIST_ROOMS -> handleListRooms(client)
            MsgType.LIST_USERS -> handleListUsers(client)
            MsgType.GET_DM_HISTORY -> handleGetDMHistory(client, msg)
            MsgType.KEY_EXCHANGE -> handleKeyExchange(client, msg)
            MsgType.CALL_REQUEST, MsgType.CALL_ACCEPT, MsgType.CALL_REJECT,
            MsgType.CALL_OFFER, MsgType.CALL_ANSWER, MsgType.CALL_ICE,
            MsgType.CALL_END -> handleCallSignal(client, msg)
            MsgType.DELIVERY_ACK, MsgType.READ_RECEIPT -> handleDeliveryStatus(client, msg)
            else -> {
                client.sendJson(ChatMessage(
                    type = MsgType.ERROR,
                    error = "Unknown message type: ${msg.type}"
                ))
            }
        }
    }

    private suspend fun handleJoin(client: Client, msg: ChatMessage) {
        val username = msg.username?.let { sanitizeUsername(it) } ?: return
        if (username.isBlank() || username.length > 32) {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "Invalid username (1-32 alphanumeric characters)"))
            return
        }

        val now = System.currentTimeMillis()
        val isReconnect: Boolean

        // Check cooldown
        val lastJoin = joinCooldown[username]
        if (lastJoin != null && (now - lastJoin) < 5000) {
            isReconnect = true
        } else {
            joinCooldown[username] = now
            // Kick old client if present
            isReconnect = userClients.containsKey(username)
            if (isReconnect) {
                val old = userClients[username]
                if (old != null) {
                    rooms.values.forEach { it.remove(old) }
                    clients.remove(old)
                    scope.launch { old.close() }
                }
            }
        }
        // Cleanup expired cooldowns
        joinCooldown.entries.removeAll { (now - it.value) > 30000 }

        client.username = username
        client.publicKey = msg.publicKey ?: ""
        userClients[username] = client
        if (msg.publicKey?.isNotEmpty() == true) {
            publicKeys[username] = msg.publicKey!!
        }

        // Auto-join general
        rooms.getOrPut("general") { ConcurrentHashMap.newKeySet() }.add(client)
        client.joinRoom("general")

        // Send room list
        client.sendJson(ChatMessage(type = MsgType.ROOM_LIST, rooms = rooms.keys.toList()))

        // Send user list with public keys
        client.sendJson(ChatMessage(
            type = MsgType.USER_LIST,
            users = getAllUsernames(),
            publicKeys = getAllPublicKeys()
        ))

        // Send history for general
        val history = store.getRoomMessages("general")
        val histMsgs = history.map { m ->
            ChatMessage(type = MsgType.MESSAGE, from = m.from, room = m.room,
                content = m.content, imageUrl = m.imageUrl, ts = m.ts,
                messageId = m.msgId, status = "delivered")
        }
        client.sendJson(ChatMessage(type = MsgType.HISTORY, room = "general", messages = histMsgs))

        // Broadcast user joined only for new logins
        if (!isReconnect) {
            broadcastToRoom("general", ChatMessage(
                type = MsgType.USER_JOINED, username = username, room = "general",
                publicKey = msg.publicKey, ts = System.currentTimeMillis()
            ), exclude = client)
            FileLogger.i(TAG, "User $username joined")
        }

        // Welcome
        client.sendJson(ChatMessage(
            type = MsgType.SYSTEM,
            content = "Welcome to WiFi Chat, $username! You've joined #general.",
            ts = System.currentTimeMillis()
        ))

        broadcastUserList()
        sendRoomUsers("general")

        mesh?.let { m -> scope.launch { m.syncUsers(getLocalUsernames()) } }
        meshRouter?.addLocalUser(username)
    }

    private suspend fun handleMessage(client: Client, msg: ChatMessage) {
        if (client.username.isEmpty()) {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "You must join first"))
            return
        }
        val room = msg.room ?: "general"
        if (!rooms.containsKey(room)) {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "Room does not exist: $room"))
            return
        }
        if (!client.rooms.contains(room)) {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "You are not in room: $room"))
            return
        }
        val content = (msg.content ?: "").take(MAX_MESSAGE_LENGTH)

        val msgId = msg.messageId ?: java.util.UUID.randomUUID().toString()
        store.saveMessage(room, client.username, content, msg.imageUrl ?: "", msgId = msgId)

        val outMsg = ChatMessage(
            type = MsgType.MESSAGE, from = client.username, room = room,
            content = content, imageUrl = msg.imageUrl,
            ts = System.currentTimeMillis(), messageId = msgId
        )
        broadcastToRoom(room, outMsg, exclude = null)
        mesh?.let { m -> scope.launch { m.broadcastMessage(outMsg) } }
        meshRouter?.let { r -> scope.launch { r.sendMessage(outMsg) } }
    }

    private suspend fun handleImage(client: Client, msg: ChatMessage) {
        if (client.username.isEmpty()) {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "You must join first"))
            return
        }
        if (msg.imageUrl.isNullOrBlank()) {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "Image URL is required"))
            return
        }
        // Route as DM or room message based on presence of "to" field
        if (!msg.to.isNullOrBlank()) {
            handleDM(client, msg.copy(type = MsgType.DM))
        } else {
            handleMessage(client, msg.copy(type = MsgType.MESSAGE))
        }
    }

    private suspend fun handleDM(client: Client, msg: ChatMessage) {
        if (client.username.isEmpty()) {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "You must join first"))
            return
        }
        val to = msg.to ?: return
        if (to == client.username) {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "Cannot DM yourself"))
            return
        }
        val content = (msg.content ?: "").take(MAX_MESSAGE_LENGTH)

        val msgId = msg.messageId ?: java.util.UUID.randomUUID().toString()

        val outMsg = ChatMessage(
            type = MsgType.DM, from = client.username, to = to,
            content = content, imageUrl = msg.imageUrl,
            ts = System.currentTimeMillis(), encrypted = msg.encrypted,
            messageId = msgId
        )

        // Send to recipient
        val target = userClients[to]
        if (target != null) {
            target.sendJson(outMsg)
        } else if ((mesh != null || meshRouter != null) && isRemoteUser(to)) {
            // Target on remote mesh node — will be delivered via mesh
        } else {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "User not found: $to"))
            return
        }

        // Store DM only after confirming target exists (local or remote)
        store.saveDM(client.username, to, content, msg.imageUrl ?: "", msg.encrypted, msgId = msgId)
        // Echo to sender
        client.sendJson(outMsg)

        // Auto-send delivery_ack for locally-delivered DMs so sender can update status
        if (target != null && msgId.isNotEmpty()) {
            store.updateDMStatus(msgId, "delivered")
            client.sendJson(ChatMessage(
                type = MsgType.DELIVERY_ACK,
                from = to,
                to = client.username,
                refId = msgId,
                status = "delivered",
                ts = System.currentTimeMillis()
            ))
        }

        mesh?.let { m -> scope.launch { m.broadcastMessage(outMsg) } }
        meshRouter?.let { r -> scope.launch { r.sendDirectMessage(outMsg, to) } }
    }

    private fun isRemoteUser(username: String): Boolean {
        if (remoteUsers.values.any { it.contains(username) }) return true
        return meshRouter?.isUserReachable(username) == true
    }

    private suspend fun handleGetDMHistory(client: Client, msg: ChatMessage) {
        if (client.username.isEmpty()) return
        val peer = msg.to ?: msg.from ?: return
        val history = store.getDMs(client.username, peer)
        val histMsgs = history.map { m ->
            ChatMessage(type = MsgType.DM, from = m.from, to = m.to,
                content = m.content, imageUrl = m.imageUrl, ts = m.ts,
                encrypted = m.encrypted, messageId = m.msgId,
                status = m.status.ifEmpty { "delivered" })
        }
        client.sendJson(ChatMessage(
            type = MsgType.DM_HISTORY, from = peer, messages = histMsgs
        ))
    }

    private suspend fun handleCreateRoom(client: Client, msg: ChatMessage) {
        if (client.username.isEmpty()) {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "You must join first"))
            return
        }
        val room = msg.room ?: return
        if (room.isBlank() || room.length > 64) {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "Invalid room name"))
            return
        }
        if (rooms.containsKey(room)) {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "Room already exists: $room"))
            return
        }
        val members = ConcurrentHashMap.newKeySet<Client>()
        members.add(client)
        rooms[room] = members
        client.joinRoom(room)

        broadcastAll(ChatMessage(type = MsgType.ROOM_LIST, rooms = rooms.keys.toList()))
        client.sendJson(ChatMessage(
            type = MsgType.SYSTEM,
            content = "Room #$room created. You've been added.",
            room = room, ts = System.currentTimeMillis()
        ))
        sendRoomUsers(room)
        FileLogger.i(TAG, "Room $room created by ${client.username}")
    }

    private suspend fun handleJoinRoom(client: Client, msg: ChatMessage) {
        if (client.username.isEmpty()) {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "You must join first"))
            return
        }
        val room = msg.room ?: return
        val members = rooms[room] ?: return
        members.add(client)
        client.joinRoom(room)

        // Send room history
        val history = store.getRoomMessages(room)
        val histMsgs = history.map { m ->
            ChatMessage(type = MsgType.MESSAGE, from = m.from, room = m.room,
                content = m.content, imageUrl = m.imageUrl, ts = m.ts,
                messageId = m.msgId, status = "delivered")
        }
        client.sendJson(ChatMessage(type = MsgType.HISTORY, room = room, messages = histMsgs))
        sendRoomUsers(room)
    }

    private suspend fun handleLeaveRoom(client: Client, msg: ChatMessage) {
        if (client.username.isEmpty()) {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "You must join first"))
            return
        }
        val room = msg.room ?: return
        if (room == "general") return
        rooms[room]?.remove(client)
        client.leaveRoom(room)
        sendRoomUsers(room)
    }

    private suspend fun handleTyping(client: Client, msg: ChatMessage) {
        if (client.username.isEmpty()) return

        // DM typing: forward to specific recipient
        val to = msg.to
        if (!to.isNullOrEmpty()) {
            val target = userClients[to]
            if (target != null) {
                target.sendJson(ChatMessage(
                    type = MsgType.TYPING, username = client.username, to = to
                ))
            }
            // Propagate DM typing to mesh
            val typingMsg = ChatMessage(type = MsgType.TYPING, username = client.username, to = to)
            mesh?.let { m -> scope.launch { m.broadcastMessage(typingMsg) } }
            meshRouter?.let { r -> scope.launch { r.sendDirectMessage(typingMsg, to) } }
            return
        }

        // Room typing
        val room = msg.room ?: return
        broadcastToRoom(room, ChatMessage(
            type = MsgType.TYPING, username = client.username, room = room
        ), exclude = client)
    }

    private suspend fun handleKeyExchange(client: Client, msg: ChatMessage) {
        if (msg.to.isNullOrBlank() || client.username.isEmpty()) return
        val outMsg = ChatMessage(
            type = MsgType.KEY_EXCHANGE,
            from = client.username,
            to = msg.to,
            publicKey = msg.publicKey ?: client.publicKey
        )
        val target = userClients[msg.to]
        if (target != null) {
            target.sendJson(outMsg)
        }
        // Propagate via mesh so remote peers can establish E2EE
        mesh?.let { m -> scope.launch { m.broadcastMessage(outMsg) } }
        meshRouter?.let { r -> scope.launch { r.sendDirectMessage(outMsg, msg.to!!) } }
    }

    private suspend fun handleListRooms(client: Client) {
        client.sendJson(ChatMessage(type = MsgType.ROOM_LIST, rooms = rooms.keys.toList()))
    }

    private suspend fun handleListUsers(client: Client) {
        client.sendJson(ChatMessage(
            type = MsgType.USER_LIST,
            users = getAllUsernames(),
            publicKeys = getAllPublicKeys()
        ))
    }

    private suspend fun handleCallSignal(client: Client, msg: ChatMessage) {
        if (client.username.isEmpty()) {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "You must join first"))
            return
        }
        val to = msg.to ?: return
        val target = userClients[to]
        val outMsg = msg.copy(from = client.username)

        if (target != null) {
            target.sendJson(outMsg)
        } else if ((mesh != null || meshRouter != null) && isRemoteUser(to)) {
            // Target might be on a remote mesh node — propagate
            scope.launch { mesh?.broadcastMessage(outMsg) }
            scope.launch { meshRouter?.sendDirectMessage(outMsg, to) }
            FileLogger.i(TAG, "Call signal ${msg.type}: ${client.username} -> $to (via mesh)")
            return
        } else {
            client.sendJson(ChatMessage(type = MsgType.ERROR, error = "User not online: $to"))
            return
        }

        // Also propagate call signals to mesh
        mesh?.let { m -> scope.launch { m.broadcastMessage(outMsg) } }
        meshRouter?.let { r -> scope.launch { r.sendDirectMessage(outMsg, to) } }
        FileLogger.i(TAG, "Call signal ${msg.type}: ${client.username} -> $to")
    }

    private suspend fun handleDeliveryStatus(client: Client, msg: ChatMessage) {
        val refId = msg.refId ?: return
        val to = msg.to ?: return
        val outMsg = msg.copy(from = client.username)

        // Update stored message status so dm_history reflects delivery/read state
        val status = msg.status ?: if (msg.type == MsgType.READ_RECEIPT) "read" else "delivered"
        store.updateDMStatus(refId, status)

        val target = userClients[to]
        if (target != null) {
            target.sendJson(outMsg)
        }
        // Propagate via both mesh systems so remote peers get receipts
        mesh?.let { m -> scope.launch { m.broadcastMessage(outMsg) } }
        meshRouter?.let { r -> scope.launch { r.sendDirectMessage(outMsg, to) } }
    }

    suspend fun broadcastToRoom(room: String, msg: ChatMessage, exclude: Client?) {
        rooms[room]?.forEach { c ->
            if (c != exclude) {
                scope.launch { c.sendJson(msg) }
            }
        }
    }

    suspend fun broadcastAll(msg: ChatMessage) {
        clients.keys.forEach { c ->
            scope.launch { c.sendJson(msg) }
        }
    }

    private suspend fun broadcastUserList() {
        val msg = ChatMessage(
            type = MsgType.USER_LIST,
            users = getAllUsernames(),
            publicKeys = getAllPublicKeys()
        )
        broadcastAll(msg)
    }

    private suspend fun sendRoomUsers(room: String) {
        val members = rooms[room]?.mapNotNull { it.username.takeIf { u -> u.isNotEmpty() } } ?: return
        broadcastToRoom(room, ChatMessage(
            type = MsgType.ROOM_USERS, room = room, users = members
        ), exclude = null)
    }

    // Called by mesh when receiving a relayed message
    suspend fun handleMeshMessage(msg: ChatMessage) {
        when (msg.type) {
            MsgType.MESSAGE -> {
                val room = msg.room ?: return
                // Store mesh message so it appears in room history
                store.saveMessage(room, msg.from ?: "", msg.content ?: "", msg.imageUrl ?: "", msgId = msg.messageId ?: "")
                broadcastToRoom(room, msg, exclude = null)
            }
            MsgType.DM -> {
                val to = msg.to ?: return
                val target = userClients[to]
                if (target != null) {
                    target.sendJson(msg)
                    // Send delivery ack back through mesh
                    sendDeliveryAck(msg)
                }
                // Store mesh DM so it appears in DM history
                store.saveDM(msg.from ?: "", to, msg.content ?: "", msg.imageUrl ?: "", msg.encrypted, msgId = msg.messageId ?: "")
            }
            MsgType.CALL_REQUEST, MsgType.CALL_ACCEPT, MsgType.CALL_REJECT,
            MsgType.CALL_OFFER, MsgType.CALL_ANSWER, MsgType.CALL_ICE,
            MsgType.CALL_END -> {
                val to = msg.to ?: return
                userClients[to]?.sendJson(msg)
            }
            MsgType.DELIVERY_ACK, MsgType.READ_RECEIPT -> {
                val to = msg.to ?: return
                // Update stored message status
                val refId = msg.refId
                if (!refId.isNullOrEmpty()) {
                    val status = msg.status ?: if (msg.type == MsgType.READ_RECEIPT) "read" else "delivered"
                    store.updateDMStatus(refId, status)
                }
                userClients[to]?.sendJson(msg)
            }
            MsgType.KEY_EXCHANGE -> {
                val to = msg.to ?: return
                userClients[to]?.sendJson(msg)
            }
            MsgType.TYPING -> {
                if (!msg.to.isNullOrEmpty()) {
                    // DM typing from mesh — forward to local recipient
                    userClients[msg.to]?.sendJson(msg)
                } else {
                    val room = msg.room ?: return
                    broadcastToRoom(room, msg, exclude = null)
                }
            }
            MsgType.STORE_FORWARD -> {
                // Unwrap stored messages and deliver them
                msg.messages?.forEach { stored ->
                    handleMeshMessage(stored)
                }
            }
        }
    }

    private fun sendDeliveryAck(original: ChatMessage) {
        val ack = ChatMessage(
            type = MsgType.DELIVERY_ACK,
            from = original.to,
            to = original.from,
            refId = original.messageId ?: original.id,
            status = "delivered",
            ts = System.currentTimeMillis(),
        )
        scope.launch {
            val sender = userClients[original.from ?: ""] 
            if (sender != null) {
                sender.sendJson(ack)
            }
            meshRouter?.let { r -> r.sendDirectMessage(ack, original.from ?: "") }
            mesh?.let { m -> m.broadcastMessage(ack) }
        }
    }

    // Called by mesh when remote users change
    fun updateRemoteUsers(peerId: String, users: List<String>) {
        remoteUsers[peerId] = users
        scope.launch { broadcastUserList() }
    }

    // Called by MeshRouter when the global user list changes
    fun onMeshUsersChanged(allUsers: List<String>) {
        scope.launch { broadcastUserList() }
    }

    private fun sanitizeUsername(raw: String): String {
        return raw.trim().replace(Regex("[^a-zA-Z0-9_\\-\\.]"), "").take(32)
    }

    fun destroy() {
        scope.cancel()
    }
}
