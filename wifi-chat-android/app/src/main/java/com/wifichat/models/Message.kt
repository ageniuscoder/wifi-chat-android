package com.wifichat.models

import com.google.gson.annotations.SerializedName

// Message types matching the Go server protocol
object MsgType {
    const val JOIN = "join"
    const val SYSTEM = "system"
    const val ERROR = "error"
    const val MESSAGE = "message"
    const val DM = "dm"
    const val DM_HISTORY = "dm_history"
    const val GET_DM_HISTORY = "get_dm_history"
    const val HISTORY = "history"
    const val USER_LIST = "user_list"
    const val ROOM_LIST = "room_list"
    const val ROOM_USERS = "room_users"
    const val USER_JOINED = "user_joined"
    const val USER_LEFT = "user_left"
    const val CREATE_ROOM = "create_room"
    const val JOIN_ROOM = "join_room"
    const val LEAVE_ROOM = "leave_room"
    const val TYPING = "typing"
    const val LIST_ROOMS = "list_rooms"
    const val LIST_USERS = "list_users"
    const val IMAGE = "image"
    const val KEY_EXCHANGE = "key_exchange"
    const val CALL_REQUEST = "call_request"
    const val CALL_ACCEPT = "call_accept"
    const val CALL_REJECT = "call_reject"
    const val CALL_OFFER = "call_offer"
    const val CALL_ANSWER = "call_answer"
    const val CALL_ICE = "call_ice"
    const val CALL_END = "call_end"
    // Mesh-specific (Go-compatible)
    const val MESH_SYNC = "mesh_sync"
    // Legacy Android mesh types
    const val MESH_MESSAGE = "mesh_message"
    const val MESH_USER_SYNC = "mesh_user_sync"
    // Distributed mesh types
    const val ANNOUNCE = "announce"
    const val DELIVERY_ACK = "delivery_ack"
    const val READ_RECEIPT = "read_receipt"
    const val PEER_DISCOVERY = "peer_discovery"
    const val STORE_FORWARD = "store_forward"
}

data class ChatMessage(
    val type: String = "",
    val id: String? = null,
    val username: String? = null,
    val from: String? = null,
    val to: String? = null,
    val room: String? = null,
    val content: String? = null,
    @SerializedName("image_url") val imageUrl: String? = null,
    val ts: Long = 0,
    @SerializedName("message") val error: String? = null,
    val users: List<String>? = null,
    val rooms: List<String>? = null,
    @SerializedName("public_key") val publicKey: String? = null,
    @SerializedName("public_keys") val publicKeys: Map<String, String>? = null,
    val messages: List<ChatMessage>? = null,
    val encrypted: Boolean = false,
    @SerializedName("call_type") val callType: String? = null,
    val sdp: String? = null,
    val candidate: Any? = null,
    // Mesh fields
    @SerializedName("message_id") val messageId: String? = null,
    @SerializedName("origin_node") val originNode: String? = null,
    val payload: ChatMessage? = null,
    @SerializedName("node_id") val nodeId: String? = null,
    // Multi-hop distributed mesh fields
    val ttl: Int = 0,
    val hops: Int = 0,
    @SerializedName("hop_path") val hopPath: List<String>? = null,
    // Delivery receipts
    val status: String? = null,  // "delivered", "read"
    @SerializedName("ref_id") val refId: String? = null, // references original message id
    // Peer topology
    val neighbors: List<String>? = null,
    // Store-and-forward: queued messages for offline peer
    @SerializedName("queued_for") val queuedFor: String? = null,
)

data class StoredMessage(
    val id: Long = 0,
    @SerializedName("msg_id") val msgId: String = "",
    val room: String = "",
    val from: String = "",
    val to: String = "",
    val content: String = "",
    @SerializedName("image_url") val imageUrl: String = "",
    val ts: Long = System.currentTimeMillis(),
    @SerializedName("is_dm") val isDm: Boolean = false,
    val encrypted: Boolean = false,
    val status: String = "", // "sent", "delivered", "read"
)

// UI-level message for display
data class DisplayMessage(
    val id: String = "",
    val type: String = MsgType.MESSAGE,
    val from: String = "",
    val to: String = "",
    val content: String = "",
    val imageUrl: String? = null,
    val ts: Long = System.currentTimeMillis(),
    val room: String = "",
    val encrypted: Boolean = false,
    val isSystem: Boolean = false,
    val status: String = "", // "sent", "delivered", "read"
)
