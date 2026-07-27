package com.wifichat.server

import android.content.Context
import com.google.gson.Gson
import com.wifichat.data.FileLogger
import com.wifichat.models.StoredMessage
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

class MessageStore(context: Context) {
    private val gson = Gson()
    private val lock = ReentrantReadWriteLock()
    private val messages = mutableListOf<StoredMessage>()
    private val nextId = AtomicLong(1)
    private val file: File = File(context.filesDir, "messages.jsonl")

    init {
        loadFromDisk()
    }

    private fun loadFromDisk() {
        if (!file.exists()) return
        try {
            file.readLines().forEach { line ->
                if (line.isNotBlank()) {
                    val msg = gson.fromJson(line, StoredMessage::class.java)
                    messages.add(msg)
                    if (msg.id >= nextId.get()) nextId.set(msg.id + 1)
                }
            }
            FileLogger.i("MessageStore", "Loaded ${messages.size} messages from disk")
        } catch (e: Exception) {
            FileLogger.e("MessageStore", "Failed to load messages", e)
        }
    }

    private fun appendToDisk(msg: StoredMessage) {
        try {
            file.appendText(gson.toJson(msg) + "\n")
        } catch (e: Exception) {
            FileLogger.e("MessageStore", "Failed to write message", e)
        }
    }

    companion object {
        const val MAX_IN_MEMORY = 50000
    }

    fun saveMessage(room: String, from: String, content: String, imageUrl: String = "", msgId: String = ""): StoredMessage {
        val msg = StoredMessage(
            id = nextId.getAndIncrement(),
            msgId = msgId,
            room = room, from = from, content = content,
            imageUrl = imageUrl, ts = System.currentTimeMillis(),
            isDm = false
        )
        lock.write {
            messages.add(msg)
            evictOld()
            appendToDisk(msg)
        }
        return msg
    }

    fun saveDM(from: String, to: String, content: String, imageUrl: String = "", encrypted: Boolean = false, msgId: String = ""): StoredMessage {
        val msg = StoredMessage(
            id = nextId.getAndIncrement(),
            msgId = msgId,
            from = from, to = to, content = content,
            imageUrl = imageUrl, ts = System.currentTimeMillis(),
            isDm = true, encrypted = encrypted
        )
        lock.write {
            messages.add(msg)
            evictOld()
            appendToDisk(msg)
        }
        return msg
    }

    private fun evictOld() {
        if (messages.size > MAX_IN_MEMORY) {
            val excess = messages.size - MAX_IN_MEMORY
            repeat(excess) { messages.removeAt(0) }
        }
    }

    fun getRoomMessages(room: String, limit: Int = 50): List<StoredMessage> {
        return lock.read {
            messages.filter { !it.isDm && it.room == room }.takeLast(limit)
        }
    }

    fun updateDMStatus(msgId: String, status: String): Boolean {
        if (msgId.isEmpty()) return false
        lock.write {
            for (i in messages.indices.reversed()) {
                if (messages[i].isDm && messages[i].msgId == msgId) {
                    if (messages[i].status == status) return true // no change needed
                    messages[i] = messages[i].copy(status = status)
                    rewriteDisk()
                    return true
                }
            }
        }
        return false
    }

    private fun rewriteDisk() {
        try {
            val sb = StringBuilder()
            for (msg in messages) {
                sb.appendLine(gson.toJson(msg))
            }
            file.writeText(sb.toString())
        } catch (e: Exception) {
            FileLogger.e("MessageStore", "Failed to rewrite messages file", e)
        }
    }

    fun getDMs(user1: String, user2: String, limit: Int = 50): List<StoredMessage> {
        return lock.read {
            messages.filter {
                it.isDm && ((it.from == user1 && it.to == user2) || (it.from == user2 && it.to == user1))
            }.takeLast(limit)
        }
    }
}
