package com.wifichat.viewmodel

import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.IBinder
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.wifichat.WifiChatApplication
import com.wifichat.call.WebRTCManager
import com.wifichat.crypto.E2EEManager
import com.wifichat.data.FileLogger
import com.wifichat.data.LocalDatabase
import com.wifichat.mesh.MeshRouter
import com.wifichat.models.ChatMessage
import com.wifichat.models.DisplayMessage
import com.wifichat.models.MsgType
import com.wifichat.service.ChatServerService
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.UUID

class ChatViewModel(application: Application) : AndroidViewModel(application) {
    private val TAG = "ChatViewModel"
    private val gson = Gson()

    // Connection state
    val isLoggedIn = mutableStateOf(false)
    val isServerRunning = mutableStateOf(false)
    val serverAddress = mutableStateOf("")
    val myUsername = mutableStateOf("")
    val loginError = mutableStateOf("")

    // Chat state
    val currentView = mutableStateOf<ChatView>(ChatView.Room("general"))
    val rooms = mutableStateListOf("general")
    val users = mutableStateListOf<String>()
    val roomUsers = mutableStateMapOf<String, List<String>>()
    val messageStore = mutableStateMapOf<String, MutableList<DisplayMessage>>()
    val unreadCounts = mutableStateMapOf<String, Int>()
    val typingUsers = mutableStateMapOf<String, Long>()

    // Call state
    val incomingCall = mutableStateOf<IncomingCall?>(null)
    val activeCall = mutableStateOf<ActiveCall?>(null)

    // Server mode — every device is automatically a peer node + relay
    val isStartingServer = mutableStateOf(false)
    val serverPort = mutableStateOf(8000)
    val nodeId = mutableStateOf("android-${android.os.Build.MODEL}")

    // Distributed mesh stats
    val meshPeerCount = mutableStateOf(0)
    val meshReachableUsers = mutableStateOf(0)
    val outboxSize = mutableStateOf(0)

    // Local database for this device's messages
    val localDb = LocalDatabase(application)

    // E2EE
    val e2ee = E2EEManager()

    // WebRTC for voice/video calls
    val webrtc = WebRTCManager(application)
    val callConnected = mutableStateOf(false)
    val callDuration = mutableStateOf(0L)

    // WebSocket
    private var wsSession: WebSocketSession? = null
    private val httpClient = HttpClient(OkHttp) { install(WebSockets) }
    private var wsJob: Job? = null

    // Service binding
    private var chatService: ChatServerService? = null
    private var serviceBound = false
    private var meshStatsJob: Job? = null
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = (binder as ChatServerService.LocalBinder).getService()
            chatService = service
            serviceBound = true
            isServerRunning.value = true
            startMeshStatsPolling()
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            chatService = null
            serviceBound = false
            isServerRunning.value = false
        }
    }

    fun startServer() {
        val ctx = getApplication<Application>()
        val intent = Intent(ctx, ChatServerService::class.java).apply {
            putExtra("port", serverPort.value)
            putExtra("nodeId", nodeId.value)
        }
        ctx.startForegroundService(intent)
        ctx.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        // Detect and display server IP
        viewModelScope.launch(Dispatchers.IO) {
            delay(1500) // Wait for server to start
            val ip = getLocalIpAddress()
            withContext(Dispatchers.Main) {
                serverAddress.value = "http://$ip:${serverPort.value}"
            }
        }
    }

    fun stopServer() {
        val ctx = getApplication<Application>()
        if (serviceBound) {
            ctx.unbindService(serviceConnection)
            serviceBound = false
        }
        ctx.stopService(Intent(ctx, ChatServerService::class.java))
        isServerRunning.value = false
        serverAddress.value = ""
    }

    // Base HTTP URL for API calls (image upload)
    private var baseHttpUrl = ""

    fun login(username: String) {
        val sanitized = username.trim().replace(Regex("[^a-zA-Z0-9_\\-\\.]"), "")
        if (sanitized.isBlank() || sanitized.length > 32) {
            loginError.value = "Username must be 1-32 alphanumeric characters"
            return
        }
        myUsername.value = sanitized
        loginError.value = ""

        // Every device auto-starts as a host + relay node
        if (!isServerRunning.value) {
            isStartingServer.value = true
            startServer()
            // Wait for server to be ready, then connect
            viewModelScope.launch(Dispatchers.IO) {
                // Poll until server is running (max 5 seconds)
                var waited = 0
                while (!isServerRunning.value && waited < 5000) {
                    delay(200)
                    waited += 200
                }
                withContext(Dispatchers.Main) {
                    isStartingServer.value = false
                }
                val url = "ws://127.0.0.1:${serverPort.value}/ws"
                baseHttpUrl = "http://127.0.0.1:${serverPort.value}"
                connectWebSocket(url, sanitized)
            }
        } else {
            // Server already running, just connect
            val url = "ws://127.0.0.1:${serverPort.value}/ws"
            baseHttpUrl = "http://127.0.0.1:${serverPort.value}"
            connectWebSocket(url, sanitized)
        }
    }

    private fun connectWebSocket(url: String, username: String) {
        wsJob?.cancel()
        wsJob = viewModelScope.launch(Dispatchers.IO) {
            var retries = 0
            while (retries < 5) {
                try {
                    httpClient.webSocket(url) {
                        wsSession = this
                        FileLogger.i(TAG, "WebSocket connected to $url")

                        // Send join
                        sendWs(ChatMessage(
                            type = MsgType.JOIN,
                            username = username,
                            publicKey = e2ee.publicKeyBase64
                        ))

                        // Read messages
                        for (frame in incoming) {
                            if (frame is Frame.Text) {
                                val text = frame.readText()
                                try {
                                    val msg = gson.fromJson(text, ChatMessage::class.java)
                                    withContext(Dispatchers.Main) {
                                        handleMessage(msg)
                                    }
                                } catch (e: Exception) {
                                    FileLogger.w(TAG, "Parse error: $text")
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    FileLogger.w(TAG, "WebSocket error: ${e.message}")
                    retries++
                    delay(2000L * retries)
                }
                wsSession = null
                if (!isLoggedIn.value) break
            }
        }
    }

    private fun handleMessage(msg: ChatMessage) {
        when (msg.type) {
            MsgType.ERROR -> {
                loginError.value = msg.error ?: "Unknown error"
            }
            MsgType.SYSTEM -> {
                isLoggedIn.value = true
                addSystemMessage(msg.content ?: "", msg.room ?: "general")
            }
            MsgType.ROOM_LIST -> {
                rooms.clear()
                rooms.addAll(msg.rooms ?: listOf("general"))
            }
            MsgType.USER_LIST -> {
                users.clear()
                users.addAll((msg.users ?: emptyList()).filter { it != myUsername.value })
                msg.publicKeys?.forEach { (user, key) ->
                    if (user != myUsername.value) e2ee.importPeerKey(user, key)
                }
            }
            MsgType.ROOM_USERS -> {
                msg.room?.let { room -> roomUsers[room] = msg.users ?: emptyList() }
            }
            MsgType.MESSAGE -> {
                val room = msg.room ?: "general"
                val roomDisplay = DisplayMessage(
                    id = msg.messageId ?: UUID.randomUUID().toString(),
                    type = MsgType.MESSAGE, from = msg.from ?: "",
                    content = msg.content ?: "", imageUrl = msg.imageUrl,
                    ts = msg.ts, room = room
                )
                localDb.saveMessage(roomDisplay)
                addMessage(room, roomDisplay)
            }
            MsgType.DM -> {
                val peer: String
                val key: String
                var content = msg.content ?: ""
                if (msg.from == myUsername.value) {
                    // Echo of own DM — skip, we already stored it locally
                    return
                } else {
                    peer = msg.from ?: return
                    key = "dm:$peer"
                    if (msg.encrypted) {
                        content = e2ee.decrypt(peer, content) ?: "\uD83D\uDD12 [Encrypted - key unavailable]"
                    }
                }
                val dmDisplay = DisplayMessage(
                    id = msg.messageId ?: UUID.randomUUID().toString(),
                    type = MsgType.DM, from = peer, to = msg.to ?: "",
                    content = content, imageUrl = msg.imageUrl,
                    ts = msg.ts, encrypted = msg.encrypted,
                    status = "delivered"
                )
                localDb.saveMessage(dmDisplay)
                addMessage(key, dmDisplay)
                if (!isCurrentView(key)) {
                    showNotification("DM from $peer", content)
                }
            }
            MsgType.DM_HISTORY -> {
                val peer = msg.from ?: return
                val key = "dm:$peer"
                val msgs = (msg.messages ?: emptyList()).map { m ->
                    var content = m.content ?: ""
                    if (m.encrypted) {
                        val peerName = if (m.from == myUsername.value) m.to ?: "" else m.from ?: ""
                        content = e2ee.decrypt(peerName, content) ?: "\uD83D\uDD12 [Encrypted]"
                    }
                    DisplayMessage(
                        id = m.messageId ?: UUID.randomUUID().toString(),
                        type = MsgType.DM, from = m.from ?: "", to = m.to ?: "",
                        content = content, imageUrl = m.imageUrl,
                        ts = m.ts, encrypted = m.encrypted,
                        status = m.status ?: "delivered"
                    )
                }
                // Merge with locally pending messages (status="sent") that server doesn't have yet
                val serverIds = msgs.mapNotNull { it.id.ifEmpty { null } }.toSet()
                val pendingLocal = (messageStore[key] ?: emptyList()).filter {
                    it.id.isNotEmpty() && it.status == "sent" && it.id !in serverIds
                }
                messageStore[key] = (msgs + pendingLocal).toMutableList()
            }
            MsgType.DELIVERY_ACK -> {
                val refId = msg.refId ?: return
                updateMessageStatus(refId, "delivered")
            }
            MsgType.READ_RECEIPT -> {
                val refId = msg.refId ?: return
                updateMessageStatus(refId, "read")
            }
            MsgType.HISTORY -> {
                val room = msg.room ?: return
                val msgs = (msg.messages ?: emptyList()).map { m ->
                    DisplayMessage(
                        id = m.messageId ?: UUID.randomUUID().toString(),
                        type = MsgType.MESSAGE, from = m.from ?: "",
                        content = m.content ?: "", imageUrl = m.imageUrl,
                        ts = m.ts, room = room,
                        status = m.status ?: "delivered"
                    )
                }
                messageStore[room] = msgs.toMutableList()
            }
            MsgType.USER_JOINED -> {
                msg.publicKey?.let { key ->
                    msg.username?.let { user ->
                        if (user != myUsername.value) e2ee.importPeerKey(user, key)
                    }
                }
                addSystemMessage("${msg.username} joined", msg.room ?: "general")
            }
            MsgType.USER_LEFT -> {
                addSystemMessage("${msg.username} left", msg.room ?: "general")
            }
            MsgType.TYPING -> {
                msg.username?.let { user ->
                    // For DM typing, key uses typer's name as DM identifier
                    // (the person typing IS the peer in the DM view)
                    val key = if (!msg.to.isNullOrEmpty()) {
                        "dm:${user}:$user"
                    } else {
                        "${msg.room ?: "general"}:$user"
                    }
                    typingUsers[key] = System.currentTimeMillis()
                    viewModelScope.launch {
                        delay(3000)
                        typingUsers.remove(key)
                    }
                }
            }
            MsgType.KEY_EXCHANGE -> {
                msg.publicKey?.let { key ->
                    msg.from?.let { user -> e2ee.importPeerKey(user, key) }
                }
            }
            MsgType.CALL_REQUEST -> {
                val caller = msg.from ?: return
                val type = if (msg.callType == "video") CallType.VIDEO else CallType.VOICE
                incomingCall.value = IncomingCall(caller, type)
                showNotification(
                    "Incoming ${type.name.lowercase().replaceFirstChar { it.uppercase() }} Call",
                    "$caller is calling you"
                )
            }
            MsgType.CALL_ACCEPT -> {
                // Other party accepted — we are the caller, create offer
                val from = msg.from ?: return
                val callType = activeCall.value?.type ?: CallType.VOICE
                activeCall.value = ActiveCall(from, callType)
                viewModelScope.launch(Dispatchers.IO) {
                    setupWebRTCAndCreateOffer(from, callType)
                }
            }
            MsgType.CALL_OFFER -> {
                // We are callee — received SDP offer, create answer
                val from = msg.from ?: return
                val sdp = msg.sdp ?: return
                viewModelScope.launch(Dispatchers.IO) {
                    val callType = activeCall.value?.type ?: CallType.VOICE
                    webrtc.initialize()
                    webrtc.setupLocalMedia(callType == CallType.VIDEO)
                    webrtc.onIceCandidate = { candidate -> sendIceCandidate(from, candidate) }
                    webrtc.onConnectionStateChange = { state -> onWebRTCStateChange(state) }
                    webrtc.createPeerConnection()

                    // Decrypt SDP if encrypted
                    val decryptedSdp = if (msg.encrypted) {
                        e2ee.decrypt(from, sdp) ?: sdp
                    } else sdp

                    webrtc.createAnswer(decryptedSdp) { answer ->
                        viewModelScope.launch(Dispatchers.IO) {
                            val encSdp = e2ee.encrypt(from, answer.description)
                            sendWs(ChatMessage(
                                type = MsgType.CALL_ANSWER, to = from,
                                sdp = encSdp ?: answer.description,
                                encrypted = encSdp != null
                            ))
                        }
                    }
                }
            }
            MsgType.CALL_ANSWER -> {
                // We are caller — received SDP answer
                val from = msg.from ?: return
                val sdp = msg.sdp ?: return
                viewModelScope.launch(Dispatchers.IO) {
                    val decryptedSdp = if (msg.encrypted) {
                        e2ee.decrypt(from, sdp) ?: sdp
                    } else sdp
                    webrtc.setRemoteAnswer(decryptedSdp)
                }
            }
            MsgType.CALL_ICE -> {
                // ICE candidate from remote peer
                handleIceCandidate(msg)
            }
            MsgType.CALL_REJECT -> {
                addSystemMessage("${msg.from ?: "User"} declined the call", "general")
                cleanupCall()
            }
            MsgType.CALL_END -> {
                addSystemMessage("Call ended", "general")
                cleanupCall()
            }
        }
    }

    // ── Briar-inspired: Disappearing messages ──
    var disappearingTimerMs = mutableStateOf(0L) // 0 = disabled
    private var disappearingJob: Job? = null

    fun setDisappearingTimer(minutes: Int) {
        if (minutes <= 0) {
            disappearingTimerMs.value = 0L
            disappearingJob?.cancel()
            addSystemMessage("Disappearing messages disabled.", currentViewKey())
        } else {
            disappearingTimerMs.value = minutes * 60 * 1000L
            addSystemMessage("Disappearing messages: auto-delete after $minutes min.", currentViewKey())
            scheduleDisappearingCleanup()
        }
    }

    private fun scheduleDisappearingCleanup() {
        disappearingJob?.cancel()
        disappearingJob = viewModelScope.launch {
            while (isActive && disappearingTimerMs.value > 0) {
                delay(30_000) // check every 30s
                val now = System.currentTimeMillis()
                val timer = disappearingTimerMs.value
                if (timer <= 0) break
                for ((key, msgs) in messageStore) {
                    val filtered = msgs.filter { m ->
                        m.isSystem || (now - m.ts) < timer
                    }.toMutableList()
                    if (filtered.size < msgs.size) {
                        messageStore[key] = filtered
                    }
                }
            }
        }
    }

    private fun currentViewKey(): String = when (val v = currentView.value) {
        is ChatView.Room -> v.name
        is ChatView.DM -> "dm:${v.username}"
    }

    // ── Slash commands (BitChat + Briar inspired) ──
    private fun handleSlashCommand(input: String): Boolean {
        val parts = input.split(Regex("\\s+"))
        val cmd = parts[0].lowercase()
        when (cmd) {
            "/who", "/w" -> {
                addSystemMessage("Online users: ${users.joinToString(", ").ifEmpty { "none" }}", currentViewKey())
                return true
            }
            "/clear" -> {
                messageStore.remove(currentViewKey())
                return true
            }
            "/msg", "/m" -> {
                val target = parts.getOrNull(1)?.removePrefix("@") ?: run {
                    addSystemMessage("Usage: /msg @username", currentViewKey())
                    return true
                }
                viewModelScope.launch(Dispatchers.Main) { switchToDM(target) }
                return true
            }
            "/fingerprint", "/fp" -> {
                val target = parts.getOrNull(1)?.removePrefix("@")
                val fp = if (target == null || target == myUsername.value) {
                    e2ee.getFingerprint(null)
                } else {
                    e2ee.getFingerprint(target)
                }
                val label = target ?: myUsername.value
                addSystemMessage("\uD83D\uDD10 Key fingerprint for $label:\n$fp\n\nCompare in person to verify identity.", currentViewKey())
                return true
            }
            "/disappear" -> {
                val minutes = parts.getOrNull(1)?.toIntOrNull() ?: 0
                setDisappearingTimer(minutes)
                return true
            }
            "/wipe" -> {
                emergencyWipe()
                return true
            }
            "/logs" -> {
                val count = parts.getOrNull(1)?.toIntOrNull() ?: 30
                val logs = FileLogger.getRecentLogs(count)
                if (logs.isEmpty()) {
                    addSystemMessage("No recent logs.", currentViewKey())
                } else {
                    addSystemMessage("📋 Recent server logs (${logs.size}):\n\n${logs.joinToString("\n")}", currentViewKey())
                }
                return true
            }
            "/logsize" -> {
                addSystemMessage("📁 Log file: ${FileLogger.getLogFilePath()}\n📊 Size: ${FileLogger.getLogFileSize()}", currentViewKey())
                return true
            }
            "/help" -> {
                addSystemMessage(
                    "Available commands:\n" +
                    "/who — List online users\n" +
                    "/msg @user — Open DM\n" +
                    "/clear — Clear current chat locally\n" +
                    "/fingerprint [@user] — Show key fingerprint\n" +
                    "/disappear [minutes] — Auto-delete messages (0=off)\n" +
                    "/logs [N] — Show last N server log lines (default 30)\n" +
                    "/logsize — Show log file path and size\n" +
                    "/wipe — Emergency wipe all local data\n" +
                    "/help — Show this help",
                    currentViewKey()
                )
                return true
            }
            else -> return false
        }
    }

    fun sendMessage(content: String) {
        if (content.isBlank()) return
        // Check for slash commands
        if (content.startsWith("/") && handleSlashCommand(content.trim())) return
        viewModelScope.launch(Dispatchers.IO) {
            val view = currentView.value
            val msgId = UUID.randomUUID().toString()
            when (view) {
                is ChatView.Room -> {
                    sendWs(ChatMessage(
                        type = MsgType.MESSAGE, room = view.name, content = content,
                        messageId = msgId
                    ))
                    // Don't add locally — server broadcasts back to all including sender
                }
                is ChatView.DM -> {
                    val encrypted = e2ee.encrypt(view.username, content)
                    if (encrypted != null) {
                        sendWs(ChatMessage(
                            type = MsgType.DM, to = view.username,
                            content = encrypted, encrypted = true,
                            messageId = msgId
                        ))
                    } else {
                        sendWs(ChatMessage(
                            type = MsgType.DM, to = view.username, content = content,
                            messageId = msgId
                        ))
                    }
                    // Store plaintext locally — persists on this device
                    val displayMsg = DisplayMessage(
                        id = msgId,
                        type = MsgType.DM, from = myUsername.value,
                        to = view.username, content = content,
                        ts = System.currentTimeMillis(),
                        encrypted = encrypted != null,
                        status = "sent"
                    )
                    localDb.saveMessage(displayMsg)
                    withContext(Dispatchers.Main) {
                        addMessage("dm:${view.username}", displayMsg)
                    }
                }
            }
        }
    }

    fun sendImageMessage(imageUri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val ctx = getApplication<Application>()
                val inputStream = ctx.contentResolver.openInputStream(imageUri) ?: return@launch
                val bytes = inputStream.readBytes()
                inputStream.close()

                if (bytes.size > 10 * 1024 * 1024) {
                    withContext(Dispatchers.Main) {
                        loginError.value = "Image too large (max 10MB)"
                    }
                    return@launch
                }

                // Detect MIME type
                val mimeType = ctx.contentResolver.getType(imageUri) ?: "image/jpeg"
                val ext = when {
                    mimeType.contains("png") -> ".png"
                    mimeType.contains("gif") -> ".gif"
                    mimeType.contains("webp") -> ".webp"
                    else -> ".jpg"
                }

                // Upload to server
                val response = httpClient.submitFormWithBinaryData(
                    url = "$baseHttpUrl/api/upload",
                    formData = formData {
                        append("image", bytes, Headers.build {
                            append(HttpHeaders.ContentType, mimeType)
                            append(HttpHeaders.ContentDisposition, "filename=\"image$ext\"")
                        })
                    }
                )

                if (response.status == HttpStatusCode.OK) {
                    val json = JSONObject(response.bodyAsText())
                    val imageUrl = json.getString("url")

                    val view = currentView.value
                    when (view) {
                        is ChatView.Room -> {
                            sendWs(ChatMessage(
                                type = MsgType.IMAGE, room = view.name,
                                imageUrl = imageUrl
                            ))
                        }
                        is ChatView.DM -> {
                            val imgMsgId = UUID.randomUUID().toString()
                            sendWs(ChatMessage(
                                type = MsgType.IMAGE, to = view.username,
                                imageUrl = imageUrl, messageId = imgMsgId
                            ))
                            val displayMsg = DisplayMessage(
                                id = imgMsgId,
                                type = MsgType.DM, from = myUsername.value,
                                to = view.username, content = "",
                                imageUrl = imageUrl,
                                ts = System.currentTimeMillis(),
                                status = "sent"
                            )
                            localDb.saveMessage(displayMsg)
                            withContext(Dispatchers.Main) {
                                addMessage("dm:${view.username}", displayMsg)
                            }
                        }
                    }
                } else {
                    FileLogger.w(TAG, "Image upload failed: ${response.status}")
                }
            } catch (e: Exception) {
                FileLogger.e(TAG, "Image upload error", e)
            }
        }
    }

    fun startCall(target: String, type: CallType) {
        activeCall.value = ActiveCall(target, type)
        viewModelScope.launch(Dispatchers.IO) {
            sendWs(ChatMessage(
                type = MsgType.CALL_REQUEST, to = target,
                callType = if (type == CallType.VIDEO) "video" else "voice"
            ))
        }
    }

    fun acceptCall() {
        val call = incomingCall.value ?: return
        activeCall.value = ActiveCall(call.from, call.type)
        incomingCall.value = null
        viewModelScope.launch(Dispatchers.IO) {
            sendWs(ChatMessage(
                type = MsgType.CALL_ACCEPT, to = call.from,
                callType = if (call.type == CallType.VIDEO) "video" else "voice"
            ))
            // Callee: wait for offer from caller (handled in CALL_OFFER case)
        }
    }

    fun rejectCall() {
        val call = incomingCall.value ?: return
        incomingCall.value = null
        viewModelScope.launch(Dispatchers.IO) {
            sendWs(ChatMessage(type = MsgType.CALL_REJECT, to = call.from))
        }
    }

    fun endCall() {
        val call = activeCall.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            sendWs(ChatMessage(type = MsgType.CALL_END, to = call.target))
        }
        cleanupCall()
    }

    fun toggleMute(): Boolean = webrtc.toggleMute()
    fun toggleCamera(): Boolean = webrtc.toggleCamera()

    // ── WebRTC internals ──

    private suspend fun setupWebRTCAndCreateOffer(target: String, callType: CallType) {
        webrtc.initialize()
        webrtc.setupLocalMedia(callType == CallType.VIDEO)
        webrtc.onIceCandidate = { candidate -> sendIceCandidate(target, candidate) }
        webrtc.onConnectionStateChange = { state -> onWebRTCStateChange(state) }
        webrtc.createPeerConnection()

        webrtc.createOffer { offer ->
            viewModelScope.launch(Dispatchers.IO) {
                val encSdp = e2ee.encrypt(target, offer.description)
                sendWs(ChatMessage(
                    type = MsgType.CALL_OFFER, to = target,
                    sdp = encSdp ?: offer.description,
                    callType = if (callType == CallType.VIDEO) "video" else "voice",
                    encrypted = encSdp != null
                ))
            }
        }
    }

    private fun sendIceCandidate(target: String, candidate: IceCandidate) {
        viewModelScope.launch(Dispatchers.IO) {
            val candidateJson = "{\"sdpMid\":\"${candidate.sdpMid}\",\"sdpMLineIndex\":${candidate.sdpMLineIndex},\"candidate\":\"${candidate.sdp}\"}"
            val encCandidate = e2ee.encrypt(target, candidateJson)
            if (encCandidate != null) {
                // Encrypted: send as string (Base64 ciphertext)
                sendWs(ChatMessage(
                    type = MsgType.CALL_ICE, to = target,
                    candidate = encCandidate,
                    encrypted = true
                ))
            } else {
                // Unencrypted: send as object (matches web call.js toJSON() format)
                val candidateMap = mapOf(
                    "sdpMid" to candidate.sdpMid,
                    "sdpMLineIndex" to candidate.sdpMLineIndex,
                    "candidate" to candidate.sdp
                )
                sendWs(ChatMessage(
                    type = MsgType.CALL_ICE, to = target,
                    candidate = candidateMap,
                    encrypted = false
                ))
            }
        }
    }

    private fun handleIceCandidate(msg: ChatMessage) {
        val from = msg.from ?: return
        val candidateRaw = msg.candidate ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val json: org.json.JSONObject
                if (msg.encrypted && candidateRaw is String) {
                    // Encrypted: candidate is a Base64 ciphertext string
                    val decrypted = e2ee.decrypt(from, candidateRaw) ?: candidateRaw
                    json = org.json.JSONObject(decrypted)
                } else if (candidateRaw is String) {
                    // Unencrypted string (from another Android client)
                    json = org.json.JSONObject(candidateRaw)
                } else {
                    // Unencrypted object (from web client) — Gson deserializes as LinkedTreeMap
                    json = org.json.JSONObject(gson.toJson(candidateRaw))
                }

                val sdpMid = json.optString("sdpMid", "0")
                val sdpMLineIndex = json.optInt("sdpMLineIndex", 0)
                val sdp = json.optString("candidate", "")
                if (sdp.isNotEmpty()) {
                    webrtc.addIceCandidate(sdpMid, sdpMLineIndex, sdp)
                }
            } catch (e: Exception) {
                FileLogger.w(TAG, "ICE candidate parse error")
            }
        }
    }

    private fun onWebRTCStateChange(state: PeerConnection.IceConnectionState) {
        viewModelScope.launch(Dispatchers.Main) {
            when (state) {
                PeerConnection.IceConnectionState.CONNECTED,
                PeerConnection.IceConnectionState.COMPLETED -> {
                    callConnected.value = true
                    startCallTimer()
                }
                PeerConnection.IceConnectionState.DISCONNECTED,
                PeerConnection.IceConnectionState.FAILED -> {
                    addSystemMessage("Call connection lost", "general")
                    cleanupCall()
                }
                else -> {}
            }
        }
    }

    private var callTimerJob: Job? = null
    private fun startCallTimer() {
        val startTime = System.currentTimeMillis()
        callTimerJob?.cancel()
        callTimerJob = viewModelScope.launch {
            while (isActive && activeCall.value != null) {
                callDuration.value = (System.currentTimeMillis() - startTime) / 1000
                delay(1000)
            }
        }
    }

    private fun cleanupCall() {
        activeCall.value = null
        incomingCall.value = null
        callConnected.value = false
        callDuration.value = 0L
        callTimerJob?.cancel()
        webrtc.cleanup()
    }

    fun switchToRoom(room: String) {
        currentView.value = ChatView.Room(room)
        unreadCounts.remove(room)
        // Load from local DB first
        viewModelScope.launch(Dispatchers.IO) {
            val localMsgs = localDb.getRoomMessages(room)
            if (localMsgs.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    messageStore[room] = localMsgs.toMutableList()
                }
            }
            sendWs(ChatMessage(type = MsgType.JOIN_ROOM, room = room))
        }
    }

    fun switchToDM(username: String) {
        currentView.value = ChatView.DM(username)
        unreadCounts.remove("dm:$username")
        // Load from local DB first (data stored on this phone)
        viewModelScope.launch(Dispatchers.IO) {
            val localMsgs = localDb.getDMs(myUsername.value, username)
            if (localMsgs.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    messageStore["dm:$username"] = localMsgs.toMutableList()
                }
            }
            // Also request from server for any messages not in local DB
            sendWs(ChatMessage(type = MsgType.GET_DM_HISTORY, to = username))
            // Send read receipts for unread messages from this peer
            sendReadReceiptsForPeer(username)
        }
    }

    /**
     * Send read receipts for all unread DMs from a peer when opening the conversation.
     */
    private suspend fun sendReadReceiptsForPeer(peer: String) {
        val key = "dm:$peer"
        // Snapshot the message list on Main thread to avoid race conditions
        val unreadIds = withContext(Dispatchers.Main) {
            (messageStore[key] ?: emptyList())
                .filter { it.from == peer && it.id.isNotEmpty() && it.status != "read" }
                .map { it.id }
        }
        for (id in unreadIds) {
            sendReadReceipt(id, peer)
        }
    }

    fun createRoom(name: String) {
        if (name.isBlank()) return
        val roomName = name.trim().lowercase().replace("\\s+".toRegex(), "-")
        viewModelScope.launch(Dispatchers.IO) {
            sendWs(ChatMessage(type = MsgType.CREATE_ROOM, room = roomName))
        }
    }

    fun leaveRoom(room: String) {
        if (room == "general") return
        viewModelScope.launch(Dispatchers.IO) {
            sendWs(ChatMessage(type = MsgType.LEAVE_ROOM, room = room))
        }
        messageStore.remove(room)
        switchToRoom("general")
    }

    fun sendTyping() {
        val view = currentView.value
        when (view) {
            is ChatView.Room -> {
                viewModelScope.launch(Dispatchers.IO) {
                    sendWs(ChatMessage(type = MsgType.TYPING, room = view.name))
                }
            }
            is ChatView.DM -> {
                viewModelScope.launch(Dispatchers.IO) {
                    sendWs(ChatMessage(type = MsgType.TYPING, to = view.username))
                }
            }
        }
    }

    fun logout() {
        wsJob?.cancel()
        meshStatsJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            try { wsSession?.close() } catch (_: Exception) {}
            wsSession = null
        }
        chatService?.meshRouter?.removeLocalUser(myUsername.value)
        isLoggedIn.value = false
        myUsername.value = ""
        messageStore.clear()
        unreadCounts.clear()
        rooms.clear()
        rooms.add("general")
        users.clear()
        currentView.value = ChatView.Room("general")
    }

    /**
     * Stop server and logout — shuts down the mesh node completely.
     * User can restart by logging in again.
     */
    fun stopServerAndLogout() {
        logout()
        stopServer()
    }

    /**
     * Emergency wipe — instantly deletes all local data.
     * Inspired by BitChat's triple-tap emergency wipe.
     */
    fun emergencyWipe() {
        logout()
        stopServer()
        localDb.wipeAllData()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val ctx = getApplication<Application>()
                val uploadsDir = java.io.File(ctx.filesDir, "uploads")
                uploadsDir.listFiles()?.forEach { it.delete() }
                val msgFile = java.io.File(ctx.filesDir, "messages.jsonl")
                if (msgFile.exists()) msgFile.delete()
            } catch (_: Exception) {}
        }
        FileLogger.i(TAG, "Emergency wipe completed")
    }

    /**
     * Share server logs via Android share sheet.
     */
    fun shareLogs() {
        val ctx = getApplication<Application>()
        val intent = FileLogger.createShareIntent(ctx) ?: return
        val chooser = Intent.createChooser(intent, "Share Server Logs")
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(chooser)
    }

    /**
     * Mark a DM as read and send read receipt to the sender.
     */
    fun sendReadReceipt(msgId: String, toUser: String) {
        viewModelScope.launch(Dispatchers.IO) {
            sendWs(ChatMessage(
                type = MsgType.READ_RECEIPT,
                to = toUser,
                refId = msgId,
                status = "read",
                ts = System.currentTimeMillis()
            ))
            localDb.updateMessageStatus(msgId, "read")
        }
    }

    /**
     * Update a message's delivery status in both local DB and in-memory store.
     */
    private fun updateMessageStatus(msgId: String, status: String) {
        localDb.updateMessageStatus(msgId, status)
        // Update in-memory display
        messageStore.forEach { (key, msgs) ->
            val idx = msgs.indexOfFirst { it.id == msgId }
            if (idx >= 0) {
                val updated = msgs[idx].copy(status = status)
                msgs[idx] = updated
                messageStore[key] = ArrayList(msgs) // trigger recomposition
            }
        }
    }

    /**
     * Poll mesh stats periodically for UI display.
     */
    private fun startMeshStatsPolling() {
        meshStatsJob?.cancel()
        meshStatsJob = viewModelScope.launch {
            while (isActive) {
                val router = chatService?.meshRouter
                if (router != null) {
                    val stats = router.getMeshStats()
                    meshPeerCount.value = stats.directPeers
                    meshReachableUsers.value = stats.totalReachableUsers
                    outboxSize.value = stats.outboxSize
                }
                delay(3000)
            }
        }
    }

    private suspend fun sendWs(msg: ChatMessage) {
        try {
            wsSession?.send(Frame.Text(gson.toJson(msg)))
        } catch (e: Exception) {
            FileLogger.w(TAG, "Send failed: ${e.message}")
        }
    }

    private fun addMessage(key: String, msg: DisplayMessage) {
        val list = messageStore.getOrPut(key) { mutableListOf() }
        list.add(msg)
        // Trigger recomposition with a new list instance
        messageStore[key] = ArrayList(list)

        if (!isCurrentView(key) && !msg.isSystem) {
            unreadCounts[key] = (unreadCounts[key] ?: 0) + 1
            if (msg.from != myUsername.value) {
                val title = if (key.startsWith("dm:")) "DM from ${msg.from}" else "#$key"
                val body = if (key.startsWith("dm:")) msg.content else "${msg.from}: ${msg.content}"
                showNotification(title, body)
            }
        }
    }

    private fun addSystemMessage(content: String, room: String) {
        addMessage(room, DisplayMessage(
            id = UUID.randomUUID().toString(),
            content = content, ts = System.currentTimeMillis(),
            room = room, isSystem = true
        ))
    }

    private fun isCurrentView(key: String): Boolean {
        return when (val v = currentView.value) {
            is ChatView.Room -> v.name == key
            is ChatView.DM -> "dm:${v.username}" == key
        }
    }

    private fun showNotification(title: String, body: String) {
        try {
            val ctx = getApplication<Application>()
            val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notification = NotificationCompat.Builder(ctx, WifiChatApplication.CHANNEL_MESSAGES)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle(title)
                .setContentText(body)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            manager.notify(System.currentTimeMillis().toInt(), notification)
        } catch (e: Exception) {
            FileLogger.w(TAG, "Notification failed")
        }
    }

    private fun getLocalIpAddress(): String {
        try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                        return addr.hostAddress ?: "0.0.0.0"
                    }
                }
            }
        } catch (_: Exception) {}
        return "0.0.0.0"
    }

    override fun onCleared() {
        wsJob?.cancel()
        httpClient.close()
        webrtc.destroy()
        super.onCleared()
    }
}

sealed class ChatView {
    data class Room(val name: String) : ChatView()
    data class DM(val username: String) : ChatView()
}

enum class CallType { VOICE, VIDEO }
data class IncomingCall(val from: String, val type: CallType)
data class ActiveCall(val target: String, val type: CallType)
