# WiFi Chat — Android

Native Android client for the WiFi Chat distributed mesh messenger. Every phone running this app is a **full peer node** — it runs an embedded WebSocket server, relays messages for other peers, and stores data locally. No central server required.

## Features

### Core Chat
- **Group Chat** — Multiple rooms, create/join/leave
- **Direct Messages** — Private 1-on-1 with E2EE (ECDH P-256 + AES-256-GCM)
- **Image Sharing** — Upload and share images with captions
- **Typing Indicators** — Real-time typing status
- **Unread Badges** — Per-room and per-DM unread counts
- **Push Notifications** — Native Android notifications for messages and calls
- **Code Syntax Highlighting** — Auto-detects pasted code with IDE-like rendering (Go, Python, Kotlin, JS, Rust, etc.)
- **Inline Code** — Backtick-wrapped text renders in monospace

### Voice & Video Calling
- **Voice Calls** — WebRTC peer-to-peer audio over LAN
- **Video Calls** — WebRTC peer-to-peer video with front camera
- **Cross-Platform Calls** — Compatible signaling with the Web app's `call.js`
- **Encrypted Signaling** — SDP offers/answers and ICE candidates encrypted via E2EE
- **Call Controls** — Mute, camera toggle, call timer

### Briar-Inspired Features
- **Key Fingerprints** — `/fingerprint` shows SHA-256 fingerprint for in-person identity verification
- **Disappearing Messages** — `/disappear [minutes]` auto-deletes messages after timeout
- **Slash Commands** — `/who`, `/msg`, `/clear`, `/fingerprint`, `/disappear`, `/logs`, `/logsize`, `/wipe`, `/help`

### Server Log File Storage
- **Persistent Logging** — All server, mesh, hub, and discovery logs written to `logs/server.log` on device
- **In-App Log Viewer** — `/logs [N]` slash command shows last N log lines inline
- **Share Logs** — Tap the 📄 icon in the sidebar to share logs via email, messaging, etc.
- **Log Rotation** — Auto-rotates at 5MB; keeps one old log file
- **Log File Info** — `/logsize` shows current log file path and size
- **No ADB Required** — Debug without connecting to a computer

### Distributed Mesh Networking
- **Multi-Hop Relay** — Messages traverse intermediate peers (up to 7 hops) so users out of direct WiFi range can still communicate
- **Auto-Discovery** — Peers find each other via Android NSD (mDNS/DNS-SD), no manual configuration
- **Peer Topology Tracking** — Announce messages advertise neighbors and users; topology is maintained for routing decisions
- **Store-and-Forward** — Messages for offline/unreachable users are queued in an outbox and flushed when the target becomes reachable
- **Message Deduplication** — Seen-set prevents duplicate delivery across the mesh
- **All Nodes Are Peers** — Every device auto-starts its server on login; no host/join choice
- **Server Shutdown** — "Stop Server & Logout" button in sidebar lets users shut down their mesh node

### Delivery Tracking
- **Delivery Receipts** — ✓ sent, ✓✓ delivered, ✓✓ (blue) read
- **Read Receipts** — Automatically sent when a DM conversation is opened

### Security
- **End-to-End Encryption** — ECDH P-256 key exchange + AES-256-GCM for DMs
- **Cross-Platform E2EE** — Raw key export + SHA-256 KDF for Go web interop
- **Local-Only Storage** — All messages stored on-device in SQLite (no cloud sync)
- **Emergency Data Wipe** — One-tap button or `/wipe` command to wipe all local data
- **Key Fingerprints** — SHA-256 fingerprint for contact verification (Briar-inspired)
- **Key Format Interop** — Accepts both raw (65-byte Web Crypto) and X509 public keys

### Cross-Platform Interoperability
The Android app uses the **exact same WebSocket protocol** as the Go web app. Mobile and desktop users communicate seamlessly:

| Scenario | Status |
|----------|--------|
| Android ↔ Android mesh | ✓ |
| Android ↔ Go server mesh | ✓ |
| Android host ↔ Web browser clients | ✓ |
| Android client ↔ Go server | ✓ |
| E2EE DMs: Android ↔ Web | ✓ |
| Voice/Video calls: Android ↔ Web | ✓ |
| Key fingerprint verification: Android ↔ Web | ✓ |
| Delivery/read receipts: Android ↔ Web | ✓ |

**Verified:** All 30+ message types, JSON field names, E2EE key formats (ECDH P-256 raw 65-byte keys + SHA-256 KDF), WebRTC signaling (SDP/ICE), fingerprint formatting, and delivery/read receipt flows match exactly between platforms. Both Go and Android Hubs auto-generate `delivery_ack` on local DM delivery; both platforms send `read_receipt` when opening a DM conversation. MeshManager relays all message types including `delivery_ack`, `read_receipt`, `key_exchange`, and `announce`. UUID-based dedup prevents message loss.

## Architecture

```
┌──────────────────────────────────────────────────────┐
│                    MainActivity                      │
│  ┌────────────────────────────────────────────────┐  │
│  │          Jetpack Compose UI                    │  │
│  │  LoginScreen ↔ ChatScreen                      │  │
│  │  Sidebar (mesh stats, emergency wipe)          │  │
│  │  MessageBubble (delivery status icons)         │  │
│  └───────────────────┬────────────────────────────┘  │
│                      │                               │
│  ┌───────────────────▼────────────────────────────┐  │
│  │            ChatViewModel                       │  │
│  │  WebSocket Client (Ktor) · E2EE Manager        │  │
│  │  LocalDatabase (SQLite) · Mesh Stats Polling   │  │
│  │  Delivery/Read Receipt Handling                │  │
│  └───────────────────┬────────────────────────────┘  │
│                      │                               │
│  ┌───────────────────▼────────────────────────────┐  │
│  │         ChatServerService (Foreground)         │  │
│  │  ┌──────────────────────────────────────────┐  │  │
│  │  │  ChatServer (Ktor/Netty)                 │  │  │
│  │  │  Hub · Client · MessageStore             │  │  │
│  │  └──────────────────────────────────────────┘  │  │
│  │  ┌──────────────────────────────────────────┐  │  │
│  │  │  MeshRouter (multi-hop relay)            │  │  │
│  │  │  TTL · Dedup · Announce · Store-Forward  │  │  │
│  │  └──────────────────────────────────────────┘  │  │
│  │  ┌──────────────────────────────────────────┐  │  │
│  │  │  MeshManager (Go server compat)          │  │  │
│  │  │  Discovery (Android NSD)                 │  │  │
│  │  └──────────────────────────────────────────┘  │  │
│  └────────────────────────────────────────────────┘  │
└──────────────────────────────────────────────────────┘
```

### Multi-Hop Mesh Example

```
     User A (phone)          User B (phone)          User C (phone)
     connects to WiFi 1      connects to WiFi 1+2    connects to WiFi 2
           │                       │                       │
     ┌─────▼─────┐           ┌─────▼─────┐           ┌─────▼─────┐
     │  Node A   │◄─────────►│  Node B   │◄─────────►│  Node C   │
     │ MeshRouter│   mesh    │ MeshRouter│   mesh    │ MeshRouter│
     └───────────┘           └───────────┘           └───────────┘

User A sends a DM to User C:
  1. Node A floods message (TTL=7) to Node B
  2. Node B decrements TTL, adds self to hop_path, forwards to Node C
  3. Node C delivers locally to User C
  4. Node C sends delivery_ack back through the mesh
  Node B cannot read E2EE encrypted DMs — it only relays ciphertext.
```

## Build & Run

### Prerequisites
- Android Studio Hedgehog (2023.1) or later
- JDK 17
- Android SDK 35 (min SDK 31)

### Steps
1. Open `wifi-chat-android/` in Android Studio
2. Sync Gradle
3. Run on device (API 31+ / Android 12+)

### Using the App
1. Enter a username → tap "Join Chat"
   - The app automatically starts an embedded server and mesh relay node
   - Your device IP is shown on-screen — other devices can also open it in a browser
2. Peers are auto-discovered via NSD on the local network (no manual config needed)
3. To stop your mesh node, open the sidebar and tap "Stop Server & Logout"

## Tech Stack

| Component | Technology |
|-----------|-----------|
| UI | Jetpack Compose + Material 3 |
| Server | Ktor (Netty engine) |
| WebSocket | Ktor WebSockets |
| WebRTC | stream-webrtc-android (voice/video) |
| Discovery | Android NSD (mDNS/DNS-SD) |
| Mesh Routing | MeshRouter (TTL flood + split-horizon) |
| E2EE | Java Crypto (ECDH + AES-GCM) |
| Local Storage | SQLite (LocalDatabase) |
| Service | Android Foreground Service |
| Notifications | Android NotificationManager |

## Key Differences from Go Web App

| Feature | Go Web App | Android App |
|---------|-----------|-------------|
| Server | Go binary | Ktor embedded in app |
| Discovery | UDP broadcast | Android NSD (mDNS) |
| E2EE | Web Crypto API | Java Crypto API |
| E2EE Interop | ECDH + SHA-256 raw keys | ECDH + SHA-256 raw keys |
| Storage | JSONL files (50k cap) | SQLite on-device |
| Mesh | Gossip relay | MeshRouter (TTL + announce + store-forward) |
| Delivery Tracking | ✓✓ sent/delivered/read | ✓✓ sent/delivered/read receipts |
| Notifications | Browser Notification API | Android Notifications |
| Emergency Wipe | ✓ `/wipe` command | ✓ `/wipe` command + one-tap |
| Slash Commands | ✓ `/who /msg /clear /slap /hug /fp /disappear /wipe` | ✓ `/who /msg /clear /fp /disappear /logs /logsize /wipe /help` |
| Code Highlighting | ✓ Auto-detect + fenced blocks + copy btn | ✓ Auto-detect + fenced blocks (Compose) |
| Voice/Video Calls | ✓ WebRTC (browser) | ✓ WebRTC (stream-webrtc-android) |
| Key Fingerprints | ✓ `/fingerprint` | ✓ `/fingerprint` |
| Disappearing Msgs | ✓ `/disappear [min]` | ✓ `/disappear [min]` |
| Rate Limiting | ✓ 30 msg/sec | — (client-side) |
| Server Logging | stdout/stderr | ✓ File logging (`FileLogger`) + share + `/logs` command |
| UI | Vanilla HTML/CSS/JS | Jetpack Compose |

## Interoperability Audit — Round 2 Fixes

Deep cross-platform audit between Android and Go/Web identified and fixed 14 bugs:

### Message Status Persistence
- **`MessageStore.kt`**: Added `updateDMStatus()` — delivery/read receipts now update stored message status
- **`Hub.kt`**: `handleDeliveryStatus` calls `updateDMStatus` so `dm_history` reflects true state
- **`Hub.kt`**: `handleGetDMHistory` uses stored status instead of hardcoded "delivered"
- **`Hub.kt`**: `handleDM` updates stored status to "delivered" on local auto-ack

### Mesh Interop
- **`Hub.kt`**: `handleDeliveryStatus` now propagates via both MeshManager and MeshRouter (was MeshRouter only)
- **`Hub.kt`**: `handleMeshMessage` now handles `KEY_EXCHANGE` and `TYPING` from mesh peers
- **`Hub.kt`**: `handleMeshMessage` stores `MESSAGE` and `DM` from mesh — mesh history was previously lost
- **`Hub.kt`**: `handleKeyExchange` propagates via both mesh systems — E2EE was failing for cross-mesh users
- **`MeshManager.kt`**: Seen-set expiry increased from 60s to 5 minutes — prevented duplicates on slow mesh paths

### Client (ChatViewModel)
- **`ChatViewModel.kt`**: Image DMs now include `messageId` and are saved to `localDb` with `status = "sent"` for delivery tracking

## Auto-Host & Server Control — Architecture Changes

Removed the host/client mode selector from the login screen. Every user now automatically acts as both a host and a relay node:

### Changes
- **`LoginScreen.kt`**: Removed `FilterChip` mode selector ("Host + Chat" / "Join Server"). Login now only requires a username. Shows node status indicator and loading state during server startup.
- **`ChatViewModel.kt`**: Removed `isHostMode` and `connectUrl` state. `login()` auto-starts the embedded server via `startServer()` before connecting. Added `isStartingServer` state for UI feedback. Added `stopServerAndLogout()` to fully shut down the mesh node.
- **`MainActivity.kt`**: Simplified `WifiChatApp()` composable — removed host mode, port, and connect URL parameters.
- **`Sidebar.kt`**: Added "Stop Server & Logout" button with `PowerSettingsNew` icon. Shows server address in footer. Added `onStopServerAndLogout` callback.
- **`ChatScreen.kt`**: Passes `onStopServerAndLogout` and `serverAddress` to `ChatSidebar`.

### User Flow (Before → After)
| Step | Before | After |
|------|--------|-------|
| 1 | Choose "Host + Chat" or "Join Server" | Enter username only |
| 2 | If host: set port, tap "Start Server" | Server auto-starts on login |
| 3 | Enter username, tap "Join Chat" | Tap "Join Chat" |
| 4 | Server runs indefinitely | "Stop Server & Logout" in sidebar |

## Cross-Network Discovery Fixes (Session 6)

8 critical bugs fixed enabling full multi-hop user discovery across different WiFi networks:

### Android
- **MeshRouter.kt**: `buildAnnounceMessage` now announces all known users (local + transitive remote) for multi-hop discovery
- **Hub.kt**: `handleDM` checks both `mesh` and `meshRouter` for remote user detection
- **Hub.kt**: `handleCallSignal` propagates via both MeshManager and MeshRouter
- **Hub.kt**: `unregisterClient` notifies `meshRouter.removeLocalUser()` to prevent stale user advertisements
- **MeshManager.kt**: ANNOUNCE messages now forwarded to other peers with dedup

### Go Server
- **mesh.go**: `broadcastAnnounce` announces all known users (local + remote)
- **mesh.go**: `readPump` forwards announce messages with TTL+dedup+split-horizon
- **mesh.go**: `handleAnnounce` triggers `OnUsersFromPeer` callback for web client user lists

## Server Log File Storage (Session 7)

Added persistent file logging to aid debugging without ADB:

- **`FileLogger.kt`**: Singleton logger writes all server/mesh/hub/discovery logs to `logs/server.log`
- **Async I/O**: Background writer thread with `ConcurrentLinkedQueue` — zero latency impact
- **Log Rotation**: Auto-rotates at 5MB, keeps one old file (`server.old.log`)
- **In-Memory Ring Buffer**: Last 500 lines cached for instant `/logs` command access
- **Share via Android**: FileProvider-based sharing via any app (email, Telegram, etc.)
- **Sidebar Button**: 📄 icon in sidebar opens Android share sheet
- **Slash Commands**: `/logs [N]` shows last N lines; `/logsize` shows file info
- **All components instrumented**: Hub, ChatServer, MeshRouter, MeshManager, Discovery, ChatViewModel, MessageStore

## License

MIT
