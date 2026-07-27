package com.wifichat.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.content.ContentValues
import com.wifichat.data.FileLogger
import com.wifichat.models.DisplayMessage
import com.wifichat.models.MsgType
import java.util.UUID
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Local-first message database. Every device stores its own messages —
 * there is no central server that owns the data. This enables true
 * distributed operation: messages persist even when the peer that
 * sent them goes offline.
 */
class LocalDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    private val lock = ReentrantReadWriteLock()

    companion object {
        private const val TAG = "LocalDatabase"
        private const val DB_NAME = "wifichat.db"
        private const val DB_VERSION = 2

        // Messages table
        private const val T_MSG = "messages"
        private const val C_ID = "id"
        private const val C_MSG_ID = "msg_id"
        private const val C_TYPE = "type"
        private const val C_FROM = "sender"
        private const val C_TO = "recipient"
        private const val C_ROOM = "room"
        private const val C_CONTENT = "content"
        private const val C_IMAGE_URL = "image_url"
        private const val C_TS = "ts"
        private const val C_ENCRYPTED = "encrypted"
        private const val C_STATUS = "status"
        private const val C_IS_SYSTEM = "is_system"

        // Outbox table — messages queued for offline peers
        private const val T_OUTBOX = "outbox"

        // Seen message IDs for dedup
        private const val T_SEEN = "seen_messages"
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE $T_MSG (
                $C_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $C_MSG_ID TEXT NOT NULL UNIQUE,
                $C_TYPE TEXT NOT NULL DEFAULT 'message',
                $C_FROM TEXT NOT NULL DEFAULT '',
                $C_TO TEXT NOT NULL DEFAULT '',
                $C_ROOM TEXT NOT NULL DEFAULT '',
                $C_CONTENT TEXT NOT NULL DEFAULT '',
                $C_IMAGE_URL TEXT DEFAULT '',
                $C_TS INTEGER NOT NULL DEFAULT 0,
                $C_ENCRYPTED INTEGER NOT NULL DEFAULT 0,
                $C_STATUS TEXT NOT NULL DEFAULT 'sent',
                $C_IS_SYSTEM INTEGER NOT NULL DEFAULT 0
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE $T_OUTBOX (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                target_user TEXT NOT NULL,
                msg_json TEXT NOT NULL,
                created_at INTEGER NOT NULL DEFAULT 0,
                attempts INTEGER NOT NULL DEFAULT 0
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE $T_SEEN (
                msg_id TEXT PRIMARY KEY,
                seen_at INTEGER NOT NULL DEFAULT 0
            )
        """.trimIndent())

        db.execSQL("CREATE INDEX idx_msg_room ON $T_MSG($C_ROOM)")
        db.execSQL("CREATE INDEX idx_msg_dm ON $T_MSG($C_FROM, $C_TO)")
        db.execSQL("CREATE INDEX idx_msg_ts ON $T_MSG($C_TS)")
        db.execSQL("CREATE INDEX idx_outbox_target ON $T_OUTBOX(target_user)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("DROP TABLE IF EXISTS $T_SEEN")
            db.execSQL("DROP TABLE IF EXISTS $T_OUTBOX")
            db.execSQL("DROP TABLE IF EXISTS $T_MSG")
            onCreate(db)
        }
    }

    // ── Messages ──────────────────────────────────────────────

    fun saveMessage(msg: DisplayMessage): Boolean {
        return lock.write {
            try {
                val db = writableDatabase
                val cv = ContentValues().apply {
                    put(C_MSG_ID, msg.id.ifBlank { UUID.randomUUID().toString() })
                    put(C_TYPE, msg.type)
                    put(C_FROM, msg.from)
                    put(C_TO, msg.to)
                    put(C_ROOM, msg.room)
                    put(C_CONTENT, msg.content)
                    put(C_IMAGE_URL, msg.imageUrl ?: "")
                    put(C_TS, msg.ts)
                    put(C_ENCRYPTED, if (msg.encrypted) 1 else 0)
                    put(C_STATUS, msg.status.ifBlank { "sent" })
                    put(C_IS_SYSTEM, if (msg.isSystem) 1 else 0)
                }
                db.insertWithOnConflict(T_MSG, null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L
            } catch (e: Exception) {
                FileLogger.e(TAG, "saveMessage error", e)
                false
            }
        }
    }

    fun getRoomMessages(room: String, limit: Int = 100): List<DisplayMessage> {
        return lock.read {
            val list = mutableListOf<DisplayMessage>()
            try {
                val db = readableDatabase
                val cursor = db.rawQuery(
                    "SELECT * FROM $T_MSG WHERE $C_ROOM = ? AND $C_TO = '' ORDER BY $C_TS ASC LIMIT ?",
                    arrayOf(room, limit.toString())
                )
                cursor.use { c ->
                    while (c.moveToNext()) {
                        list.add(cursorToDisplayMessage(c))
                    }
                }
            } catch (e: Exception) {
                FileLogger.e(TAG, "getRoomMessages error", e)
            }
            list
        }
    }

    fun getDMs(user1: String, user2: String, limit: Int = 100): List<DisplayMessage> {
        return lock.read {
            val list = mutableListOf<DisplayMessage>()
            try {
                val db = readableDatabase
                val cursor = db.rawQuery(
                    """SELECT * FROM $T_MSG WHERE
                       (($C_FROM = ? AND $C_TO = ?) OR ($C_FROM = ? AND $C_TO = ?))
                       AND $C_TYPE IN ('dm', 'image')
                       ORDER BY $C_TS ASC LIMIT ?""",
                    arrayOf(user1, user2, user2, user1, limit.toString())
                )
                cursor.use { c ->
                    while (c.moveToNext()) {
                        list.add(cursorToDisplayMessage(c))
                    }
                }
            } catch (e: Exception) {
                FileLogger.e(TAG, "getDMs error", e)
            }
            list
        }
    }

    fun updateMessageStatus(msgId: String, status: String) {
        lock.write {
            try {
                val db = writableDatabase
                val cv = ContentValues().apply { put(C_STATUS, status) }
                db.update(T_MSG, cv, "$C_MSG_ID = ?", arrayOf(msgId))
            } catch (e: Exception) {
                FileLogger.e(TAG, "updateMessageStatus error", e)
            }
        }
    }

    private fun cursorToDisplayMessage(c: android.database.Cursor): DisplayMessage {
        return DisplayMessage(
            id = c.getString(c.getColumnIndexOrThrow(C_MSG_ID)),
            type = c.getString(c.getColumnIndexOrThrow(C_TYPE)),
            from = c.getString(c.getColumnIndexOrThrow(C_FROM)),
            to = c.getString(c.getColumnIndexOrThrow(C_TO)),
            room = c.getString(c.getColumnIndexOrThrow(C_ROOM)),
            content = c.getString(c.getColumnIndexOrThrow(C_CONTENT)),
            imageUrl = c.getString(c.getColumnIndexOrThrow(C_IMAGE_URL)).ifBlank { null },
            ts = c.getLong(c.getColumnIndexOrThrow(C_TS)),
            encrypted = c.getInt(c.getColumnIndexOrThrow(C_ENCRYPTED)) == 1,
            isSystem = c.getInt(c.getColumnIndexOrThrow(C_IS_SYSTEM)) == 1,
            status = c.getString(c.getColumnIndexOrThrow(C_STATUS)),
        )
    }

    // ── Seen message deduplication ────────────────────────────

    fun hasSeenMessage(msgId: String): Boolean {
        return lock.read {
            try {
                val db = readableDatabase
                val cursor = db.rawQuery(
                    "SELECT 1 FROM $T_SEEN WHERE msg_id = ?", arrayOf(msgId)
                )
                val exists = cursor.use { it.moveToFirst() }
                exists
            } catch (e: Exception) { false }
        }
    }

    fun markSeen(msgId: String) {
        lock.write {
            try {
                val db = writableDatabase
                val cv = ContentValues().apply {
                    put("msg_id", msgId)
                    put("seen_at", System.currentTimeMillis())
                }
                db.insertWithOnConflict(T_SEEN, null, cv, SQLiteDatabase.CONFLICT_IGNORE)
            } catch (e: Exception) {
                FileLogger.e(TAG, "markSeen error", e)
            }
        }
    }

    fun cleanupSeen(maxAgeMs: Long = 5 * 60 * 1000) {
        lock.write {
            try {
                val cutoff = System.currentTimeMillis() - maxAgeMs
                writableDatabase.delete(T_SEEN, "seen_at < ?", arrayOf(cutoff.toString()))
            } catch (_: Exception) {}
        }
    }

    // ── Outbox (store-and-forward) ───────────────────────────

    fun enqueueMessage(targetUser: String, msgJson: String) {
        lock.write {
            try {
                val db = writableDatabase
                val cv = ContentValues().apply {
                    put("target_user", targetUser)
                    put("msg_json", msgJson)
                    put("created_at", System.currentTimeMillis())
                    put("attempts", 0)
                }
                db.insert(T_OUTBOX, null, cv)
            } catch (e: Exception) {
                FileLogger.e(TAG, "enqueueMessage error", e)
            }
        }
    }

    fun getQueuedMessages(targetUser: String, limit: Int = 100): List<Pair<Long, String>> {
        return lock.read {
            val list = mutableListOf<Pair<Long, String>>()
            try {
                val db = readableDatabase
                val cursor = db.rawQuery(
                    "SELECT id, msg_json FROM $T_OUTBOX WHERE target_user = ? ORDER BY created_at ASC LIMIT ?",
                    arrayOf(targetUser, limit.toString())
                )
                cursor.use { c ->
                    while (c.moveToNext()) {
                        list.add(c.getLong(0) to c.getString(1))
                    }
                }
            } catch (e: Exception) {
                FileLogger.e(TAG, "getQueuedMessages error", e)
            }
            list
        }
    }

    fun getAllQueuedTargets(): List<String> {
        return lock.read {
            val targets = mutableListOf<String>()
            try {
                val db = readableDatabase
                val cursor = db.rawQuery(
                    "SELECT DISTINCT target_user FROM $T_OUTBOX", null
                )
                cursor.use { c ->
                    while (c.moveToNext()) {
                        targets.add(c.getString(0))
                    }
                }
            } catch (_: Exception) {}
            targets
        }
    }

    fun removeQueuedMessage(id: Long) {
        lock.write {
            try {
                writableDatabase.delete(T_OUTBOX, "id = ?", arrayOf(id.toString()))
            } catch (_: Exception) {}
        }
    }

    fun removeQueuedMessagesFor(targetUser: String) {
        lock.write {
            try {
                writableDatabase.delete(T_OUTBOX, "target_user = ?", arrayOf(targetUser))
            } catch (_: Exception) {}
        }
    }

    fun getOutboxSize(): Int {
        return lock.read {
            try {
                val cursor = readableDatabase.rawQuery("SELECT COUNT(*) FROM $T_OUTBOX", null)
                cursor.use { if (it.moveToFirst()) it.getInt(0) else 0 }
            } catch (_: Exception) { 0 }
        }
    }

    // ── Emergency wipe ───────────────────────────────────────

    fun wipeAllData() {
        lock.write {
            try {
                val db = writableDatabase
                db.delete(T_MSG, null, null)
                db.delete(T_OUTBOX, null, null)
                db.delete(T_SEEN, null, null)
                FileLogger.i(TAG, "All data wiped")
            } catch (e: Exception) {
                FileLogger.e(TAG, "wipeAllData error", e)
            }
        }
    }
}
