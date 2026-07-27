# WiFi Chat Android — Architecture & Design

## Overview

WiFi Chat Android is a distributed, mesh-networked chat application for Android. Every device running the app acts as a full peer node — hosting a WebSocket server, relaying messages for other peers, and storing all data locally. The app is designed for scenarios where internet is unavailable: protests, disaster response, field operations, or any local WiFi network.

### System Diagram

```
┌──────────────────────── WiFi Network ─────────────────────────┐
│                                                                │
│  ┌──── Phone A ────┐  mesh WS  ┌──── Phone B ────┐           │
│  │  MeshRouter     │◄─────────►│  MeshRouter     │           │
│  │  Hub + Server   │           │  Hub + Server   │           │
│  │  LocalDatabase  │           │  LocalDatabase  │           │
│  │  User: Alice    │           │  User: Bob      │           │
│  └─────────────────┘           └────────┬────────┘           │
│                                         │ mesh WS            │
│                                ┌────────▼────────┐           │
│                                │  Go Server      │           │
│                                │  (laptop/PC)    │           │
│                                │  User: Carol    │           │
│                                │  (web browser)  │           │
│                                └─────────────────┘           │
│                                                                │
│  Alice ↔ Bob: direct mesh (1 hop)                             │
│  Alice ↔ Carol: via Bob (2 hops, Bob relays)                  │
│  All DMs are E2EE — relay nodes only see ciphertext           │
└────────────────────────────────────────────────────────────────┘
```

---

## Core Components

### 1. ChatServer — `server/ChatServer.kt`

**Purpose:** Embedded Ktor/Netty HTTP + WebSocket server running on the phone.

**Endpoints:**

| Route | Purpose |
|-------|---------|
| `/ws` | Client WebSocket (browsers or other apps) |
| `/ws/mesh` | Mesh peer WebSocket (Android or Go nodes) |
| `/api/upload` | Image upload (multipart, max 10MB) |
| `/uploads/*` | Serve uploaded images |

**Key Properties:**
- `hub` — Central message router
- `meshRouter` — Multi-hop mesh relay (new distributed system)
- Runs as part of `ChatServerService` foreground service

---

### 2. Hub — `server/Hub.kt`

**Purpose:** Central message router for locally connected WebSocket clients. Manages rooms, user presence, and message dispatch.

**Message Processing:**

| Type | Handler | Mesh Propagation |
|------|---------|-----------------|
| `join` | Register user, send room/user lists, history | Sync users via mesh |
| `message` | Store + broadcast to room | ✓ Propagate |
| `dm` | Store + send to target + echo to sender | ✓ Propagate |
| `delivery_ack` | Forward to target user | ✓ Propagate |
| `read_receipt` | Forward to target user | ✓ Propagate |
| `announce` | Relay to mesh | ✓ (mesh-level) |
| `key_exchange` | Forward E2EE public key | ✓ Propagate |
| `call_*` | Forward WebRTC signaling | ✓ Propagate |

**Mesh Integration:**
- `meshRouter` property for multi-hop relay
- `handleMeshMessage()` processes messages from mesh peers
- `onMeshUsersChanged()` updates user list when remote users change
- Sends `delivery_ack` back through mesh when DM is delivered locally

---

### 3. MeshRouter — `mesh/MeshRouter.kt`

**Purpose:** Multi-hop mesh relay engine. The core of the distributed system.

**Key Parameters:**

| Parameter | Value | Description |
|-----------|-------|-------------|
| `MAX_TTL` | 7 | Maximum hop count |
| `ANNOUNCE_INTERVAL_MS` | 10,000 | Topology advertisement interval |
| `TOPOLOGY_STALE_MS` | 60,000 | Time before a topology entry expires |
| `SEEN_EXPIRY_MS` | 300,000 | Seen message ID expiry (5 min) |
| `MAX_OUTBOX_PER_PEER` | 100 | Max queued messages per offline user |

**Message Relay Algorithm:**
```
relayMessage(msg, fromPeerId):
  1. Dedup: if msg.messageId in seen_set → skip
  2. Mark seen
  3. Check TTL: if ttl ≤ 0 → drop
  4. Deliver locally via onMessageReceived callback
  5. Decrement TTL, increment hops, append self to hop_path
  6. Forward to all peers EXCEPT fromPeerId (split-horizon)
```

**Announce Messages:**
- Every 10s, broadcast `{type: "announce", node_id, users, neighbors, ts}` to all peers
- On receive: update remote user list, topology map, flush outbox for newly reachable users

**Store-and-Forward:**
- If target user is unreachable, message is queued in `LocalDatabase.outbox`
- When an announce reveals the user is now reachable, outbox is flushed with fresh TTL

**Peer Connection Types:**
- **Outbound:** `connectToPeer(url)` — dials another node's `/ws/mesh`
- **Inbound:** `handleIncomingPeer(session)` — accepts peer on `/ws/mesh`

---

### 4. LocalDatabase — `data/LocalDatabase.kt`

**Purpose:** SQLite database for local-only message storage, outbox, and seen-set.

**Tables:**

| Table | Purpose |
|-------|---------|
| `messages` | Stored chat messages (rooms + DMs) |
| `outbox` | Queued messages for unreachable users |
| `seen_messages` | Message ID deduplication set |

**Key Operations:**

| Method | Purpose |
|--------|---------|
| `saveMessage(msg)` | Persist a DisplayMessage |
| `getRoomMessages(room)` | Load room history |
| `getDMs(user1, user2)` | Load DM history between two users |
| `updateMessageStatus(id, status)` | Update delivery status |
| `enqueueMessage(user, json)` | Queue for offline user |
| `getQueuedMessages(user)` | Retrieve queued messages |
| `removeQueuedMessage(id)` | Remove after successful send |
| `markSeen(messageId)` | Mark message as processed |
| `hasSeenMessage(messageId)` | Check dedup set |
| `wipeAllData()` | Emergency wipe — delete all tables |

---

### 5. FileLogger — `data/FileLogger.kt`

**Purpose:** Persistent file-based logging for all server components. Replaces `android.util.Log` calls with file-backed logging for debugging without ADB.

**Key Properties:**

| Property | Value | Description |
|----------|-------|-------------|
| `MAX_FILE_SIZE` | 5 MB | Triggers log rotation |
| `MAX_RECENT_LINES` | 500 | In-memory ring buffer size |
| Log Path | `{filesDir}/logs/server.log` | Internal storage |
| Old Log | `server.old.log` | Rotated log backup |

**Architecture:**
- **Async writer thread** — Logs are queued via `ConcurrentLinkedQueue` and written by a background daemon thread
- **In-memory buffer** — Last 500 lines cached in `ArrayDeque` for instant `/logs` access
- **Log rotation** — When file exceeds 5MB, current log renamed to `.old.log` and new file started
- **Share via FileProvider** — `createShareIntent()` generates a shareable `content://` URI
- **Level methods** — `d()`, `i()`, `w()`, `e()` (with optional throwable) — same API as `android.util.Log`

**Components Instrumented:**
- Hub, ChatServer, ChatServerService, MeshRouter, MeshManager, Discovery, ChatViewModel, MessageStore

---

### 6. ChatViewModel — `viewmodel/ChatViewModel.kt`

**Purpose:** UI state management, WebSocket client, message handling.

**Distributed Features:**
- `localDb` — LocalDatabase instance for on-device persistence
- `meshPeerCount` / `meshReachableUsers` / `outboxSize` — Live mesh stats (polled every 3s)
- `sendReadReceipt(msgId, toUser)` — Send read receipt for opened DMs
- `emergencyWipe()` — Wipe all local data, disconnect, stop server
- `updateMessageStatus(msgId, status)` — Update delivery status in memory + DB

**Message Flow (sending):**
```
sendMessage(content)
  ├── Generate unique messageId (UUID)
  ├── Room: send via WebSocket → hub broadcasts + mesh propagates
  └── DM: encrypt (if E2EE available) → send via WebSocket
      ├── Save to localDb with status="sent"
      └── Hub delivers locally OR mesh relays to remote node
```

**Message Flow (receiving):**
```
onMessage(msg)
  ├── message: save to localDb → display
  ├── dm: save to localDb with status="delivered" → display
  ├── delivery_ack: updateMessageStatus(refId, "delivered")
  └── read_receipt: updateMessageStatus(refId, "read")
```

---

### 7. Message Protocol — `models/Message.kt`

**JSON Envelope (`ChatMessage`):**

| Field | Type | Purpose |
|-------|------|---------|
| `type` | String | Message type identifier |
| `content` | String? | Text content |
| `room` | String? | Room name |
| `from` / `to` | String? | Sender / recipient |
| `ts` | Long | Unix timestamp (millis) |
| `message_id` | String? | Unique ID for dedup + delivery tracking |
| `ttl` | Int | Time-to-live (hop count remaining) |
| `hops` | Int | Number of hops traversed |
| `hop_path` | List? | Node IDs this message has passed through |
| `origin_node` | String? | Node that originated the message |
| `status` | String? | Delivery status: "sent", "delivered", "read" |
| `ref_id` | String? | References original message_id (for receipts) |
| `neighbors` | List? | Peer topology (announce messages) |
| `node_id` | String? | Announcing node's ID |
| `queued_for` | String? | Store-and-forward target user |
| `encrypted` | Boolean | Whether content is E2EE encrypted |

**Message Types:**

| Type | Direction | Purpose |
|------|-----------|---------|
| `message` | C↔S↔Mesh | Room message |
| `dm` | C↔S↔Mesh | Direct message |
| `announce` | Mesh↔Mesh | Topology advertisement |
| `delivery_ack` | Mesh↔Mesh | Delivery confirmation |
| `read_receipt` | Mesh↔Mesh | Read confirmation |
| `mesh_sync` | Mesh↔Mesh | User list sync (Go compat) |
| `store_forward` | Mesh↔Mesh | Queued message delivery |
| `join` | C→S | Join with username |
| `key_exchange` | C↔S↔Mesh | E2EE public key exchange |
| `call_*` | C↔S↔Mesh | WebRTC signaling |

---

### 8. UI Components

**MessageBubble** (`ui/components/MessageBubble.kt`):
- Displays delivery status icons for own messages:
  - ✓ (grey) = sent
  - ✓✓ (grey) = delivered
  - ✓✓ (blue) = read

**Sidebar** (`ui/components/Sidebar.kt`):
- Mesh status bar: `{peers}p · {users}u · {queued}q`
- Share Logs button (📄 icon) — opens Android share sheet with log file
- Emergency wipe button (red, alongside logout)
- Room list with unread badges
- DM list with online indicators

**ChatScreen** (`ui/screens/ChatScreen.kt`):
- Passes mesh stats and emergency wipe callback to Sidebar
- Message list with scroll-to-bottom

---

## Concurrency Model

```
Main Thread (UI)
  └── ChatViewModel
       ├── viewModelScope coroutines (IO dispatcher)
       │    ├── WebSocket read loop
       │    ├── Mesh stats polling (every 3s)
       │    └── LocalDatabase operations
       └── Service binding

ChatServerService (Foreground Service)
  ├── ChatServer (Ktor/Netty)
  │    ├── /ws → per-client coroutine (read + write)
  │    └── /ws/mesh → per-peer coroutine
  ├── MeshRouter (IO dispatcher)
  │    ├── Announce loop (every 10s)
  │    ├── Topology cleanup (every 30s)
  │    ├── Per-peer read loop
  │    └── Store-forward flush
  └── Discovery (Android NSD)
       └── onServiceResolved → connect to new peer
```

**Thread Safety:**
- `ConcurrentHashMap` for peer connections, remote users, topology
- `ConcurrentHashMap.newKeySet()` for connected URLs, local users
- SQLite with single-connection serialization
- Ktor coroutines for WebSocket I/O

---

## File Structure

```
wifi-chat-android/
├── app/src/main/java/com/wifichat/
│   ├── models/
│   │   └── Message.kt            # ChatMessage, MsgType, DisplayMessage
│   ├── data/
│   │   ├── FileLogger.kt         # Async file logger with rotation + share
│   │   └── LocalDatabase.kt      # SQLite: messages, outbox, seen-set
│   ├── mesh/
│   │   └── MeshRouter.kt         # Multi-hop relay engine
│   ├── server/
│   │   ├── ChatServer.kt         # Ktor HTTP + WS server
│   │   ├── Hub.kt                # Message router + room manager
│   │   ├── Client.kt             # WebSocket client wrapper
│   │   ├── MeshManager.kt        # Legacy mesh (Go compat)
│   │   ├── MessageStore.kt       # JSONL persistence (legacy)
│   │   └── Discovery.kt          # Android NSD peer discovery
│   ├── service/
│   │   └── ChatServerService.kt  # Foreground service lifecycle
│   ├── viewmodel/
│   │   └── ChatViewModel.kt      # UI state + WS client
│   ├── ui/
│   │   ├── screens/
│   │   │   ├── LoginScreen.kt
│   │   │   └── ChatScreen.kt
│   │   ├── components/
│   │   │   ├── MessageBubble.kt  # Message display + delivery icons
│   │   │   └── Sidebar.kt        # Rooms, DMs, mesh stats, wipe
│   │   └── theme/
│   ├── crypto/
│   │   └── E2EEManager.kt        # ECDH + AES-GCM encryption
│   └── MainActivity.kt
├── README.md
└── ARCHITECTURE.md                # This file
```

---

## Go/Web Desktop Interoperability

Android users can communicate seamlessly with desktop users running the Go server + web frontend. All protocols are cross-platform compatible.

### Protocol Compatibility

| Feature | Android App | Go Server / Web Frontend |
|---------|-------------|--------------------------|
| **Message JSON envelope** | `ChatMessage` with `@SerializedName` | `models.Message` with `json:"snake_case"` tags |
| **Field naming** | `@SerializedName("snake_case")` on camelCase fields | `snake_case` JSON tags |
| **Message types** | 30+ constants in `MsgType` object | Identical constants in `models` package |
| **Serialization** | Gson | `encoding/json` (Go) / `JSON.parse` (Web) |
| **Dedup ID** | `message_id` | `id` + `message_id` |
| **User sync** | `announce` (with neighbors) | `mesh_sync` + `announce` (both supported) |
| **TTL relay** | ✓ (decrement + forward) | ✓ (same algorithm) |
| **Store-forward** | SQLite outbox | In-memory outbox |
| **Delivery acks** | Auto-generated by server on local DM delivery + mesh delivery | Auto-generated by server on local DM delivery + mesh delivery |
| **Read receipts** | Sent on DM conversation open (`switchToDM`) | Sent on DM conversation open (`switchToDM`) |

### E2EE Cross-Platform

| Aspect | Android (`E2EEManager.kt`) | Web (`crypto.js`) |
|--------|---------------------------|-------------------|
| **Key algorithm** | ECDH secp256r1 | ECDH P-256 (same curve) |
| **Public key format** | Raw uncompressed (65 bytes, `0x04 \|\| x \|\| y`) — auto-detects X509 from other Android devices | Raw uncompressed (65 bytes) |
| **Key exchange** | Base64-encoded raw key in `public_key` field | Same Base64 raw format |
| **Shared secret derivation** | `KeyAgreement.ECDH` → `SHA-256` → AES key | `deriveBits(ECDH, 256)` → `SHA-256` → AES key |
| **Encryption** | AES/GCM/NoPadding, 12-byte IV | AES-256-GCM, random 12-byte IV |
| **Ciphertext format** | `base64(IV \|\| ciphertext)` | `base64(IV \|\| ciphertext)` |
| **Fingerprint** | SHA-256 of raw key → uppercase hex grouped by 4 chars | Same format (verified matching) |

### WebRTC Call Signaling

| Aspect | Android (`ChatViewModel.kt`) | Web (`call.js`) |
|--------|------------------------------|-----------------|
| **Signaling types** | `call_request`, `call_accept`, `call_reject`, `call_offer`, `call_answer`, `call_ice`, `call_end` | Same types |
| **SDP field** | `sdp` (string, optionally E2EE encrypted) | `sdp` (string, optionally E2EE encrypted) |
| **ICE candidate (encrypted)** | `candidate` = Base64 ciphertext string | Same — decrypts to `{sdpMid, sdpMLineIndex, candidate}` JSON |
| **ICE candidate (unencrypted)** | `candidate` = object (map), also accepts string from other Android clients | `candidate` = object via `toJSON()` |
| **Call flow** | Caller sends `call_request` → callee sends `call_accept` → caller creates offer → SDP/ICE exchange | Identical flow |
| **ICE servers** | None (LAN-direct) | None (LAN-direct) |

---

## Key Design Decisions

1. **Every Device Is a Peer** — No host/join distinction; all phones auto-start servers and discover each other
2. **Multi-Hop TTL Relay** — Messages carry TTL (max 7), enabling communication beyond direct WiFi range
3. **Split-Horizon Forwarding** — Messages are forwarded to all peers except the ingress link, preventing loops
4. **Deduplication via Seen-Set** — Message IDs tracked in SQLite to prevent duplicate delivery
5. **Store-and-Forward Outbox** — Messages for unreachable users are queued and delivered when they come online
6. **Local-Only Storage** — All messages in SQLite on-device; no cloud dependency
7. **Announce-Based Topology** — Periodic topology advertisements allow nodes to know the full mesh state
8. **Delivery Receipts** — End-to-end delivery and read confirmation via mesh relay
9. **Emergency Data Wipe** — One-tap destruction of all local data for security-sensitive scenarios
10. **Go Interop** — Supports both `mesh_sync` (Go gossip) and `announce` (Android MeshRouter) protocols
11. **Foreground Service** — Keeps the mesh relay alive even when the app is in background
12. **Cross-Platform E2EE** — Raw uncompressed key export + SHA-256 KDF matches Web Crypto API exactly
13. **Flexible ICE Parsing** — Handles both object (web) and string (Android) ICE candidate formats
14. **Hub Delivery Acks** — Android Hub auto-generates `delivery_ack` for locally-delivered DMs, matching Go server behavior
15. **DM Store After Validation** — DMs are stored only after confirming target exists (local or remote), preventing ghost messages
16. **MeshManager UUID Dedup** — Uses `message_id` UUIDs for deduplication instead of weak hash, preventing legitimate message loss
17. **Full Message Type Relay** — MeshManager relays all message types including `delivery_ack`, `read_receipt`, `key_exchange`, and `announce`
18. **Persistent Message Status** — `MessageStore.updateDMStatus()` updates stored DM status on delivery/read receipts, so `dm_history` reflects true state
19. **Dual-Mesh Receipt Propagation** — `handleDeliveryStatus` propagates receipts via both MeshManager and MeshRouter for maximum reach
20. **Mesh Message Persistence** — Messages arriving via mesh (`handleMeshMessage`) are stored in `MessageStore`, so room and DM history includes mesh-relayed content
21. **Mesh Key Exchange** — `handleKeyExchange` propagates via both mesh systems, enabling E2EE between users on different nodes
22. **Mesh Typing + Key Exchange** — `handleMeshMessage` handles `KEY_EXCHANGE` and `TYPING` from mesh peers
23. **Image DM Tracking** — Image DMs include `messageId` and are saved to `localDb` with `status = "sent"` for delivery tracking
24. **5-Minute Dedup Window** — MeshManager seen-set expiry matches Go mesh and MeshRouter (5 minutes), preventing duplicates on slow mesh paths
25. **Auto-Host Every User** — Removed host/client mode selector; every device auto-starts its server + relay on login. No manual mode choice needed.
26. **Server Shutdown** — Users can stop their mesh node via "Stop Server & Logout" button in sidebar, returning to login screen. Server restarts on next login.
27. **Simplified Login** — Login screen only requires username; server starts automatically in background with loading indicator during startup.
28. **File-Based Logging** — `FileLogger` singleton replaces `android.util.Log` across all server components, writing to `logs/server.log` with async I/O via background daemon thread
29. **Log Rotation** — Auto-rotates at 5MB; keeps one old backup file (`server.old.log`)
30. **In-App Log Access** — `/logs [N]` slash command reads from in-memory ring buffer (last 500 lines) for instant display without file I/O
31. **Log Sharing** — FileProvider-based sharing via Android share sheet; sidebar button for one-tap access
32. **Announce All Known Users** — `MeshRouter.buildAnnounceMessage` and Go `mesh.broadcastAnnounce` announce all known users (local + transitive remote) for multi-hop discovery
33. **Announce Forwarding** — Both Go and Android forward announce messages with TTL+dedup+split-horizon for topology propagation beyond direct peers
34. **Dual-Path DM Routing** — `Hub.handleDM` checks both `mesh` and `meshRouter` for remote user detection, ensuring DMs reach users regardless of which mesh system connected them
35. **Dual-Path Call Routing** — `Hub.handleCallSignal` propagates via both MeshManager and MeshRouter for remote call establishment
