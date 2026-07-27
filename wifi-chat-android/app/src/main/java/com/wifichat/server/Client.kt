package com.wifichat.server

import com.google.gson.Gson
import com.wifichat.models.ChatMessage
import io.ktor.websocket.*
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

class Client(
    val session: WebSocketSession,
    var username: String = "",
    var publicKey: String = "",
) {
    private val gson = Gson()
    private val sendMutex = Mutex()
    private var closed = false
    val rooms = ConcurrentHashMap.newKeySet<String>()

    fun joinRoom(room: String) { rooms.add(room) }
    fun leaveRoom(room: String) { rooms.remove(room) }

    suspend fun sendJson(msg: ChatMessage) {
        if (closed) return
        try {
            sendMutex.withLock {
                if (!closed) {
                    session.send(Frame.Text(gson.toJson(msg)))
                }
            }
        } catch (e: ClosedSendChannelException) {
            closed = true
        } catch (e: Exception) {
            closed = true
        }
    }

    suspend fun close() {
        closed = true
        try {
            session.close(CloseReason(CloseReason.Codes.GOING_AWAY, "Disconnected"))
        } catch (_: Exception) {}
    }
}
