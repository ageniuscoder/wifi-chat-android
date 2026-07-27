package com.wifichat.service

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.wifichat.data.FileLogger
import com.wifichat.MainActivity
import com.wifichat.WifiChatApplication
import com.wifichat.data.LocalDatabase
import com.wifichat.mesh.Discovery
import com.wifichat.mesh.MeshManager
import com.wifichat.mesh.MeshRouter
import com.wifichat.server.ChatServer

class ChatServerService : Service() {
    private val TAG = "ChatServerService"
    private val binder = LocalBinder()

    var chatServer: ChatServer? = null
        private set
    var meshRouter: MeshRouter? = null
        private set
    private var discovery: Discovery? = null
    private var localDb: LocalDatabase? = null

    inner class LocalBinder : Binder() {
        fun getService(): ChatServerService = this@ChatServerService
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val port = intent?.getIntExtra("port", 8000) ?: 8000
        val nodeId = intent?.getStringExtra("nodeId") ?: "android-${Build.MODEL}"
        val peerUrl = intent?.getStringExtra("peerUrl")

        startForegroundWithNotification()
        startServer(port, nodeId, peerUrl)

        return START_STICKY
    }

    private fun startForegroundWithNotification() {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, WifiChatApplication.CHANNEL_SERVER)
            .setContentTitle("WiFi Chat Server")
            .setContentText("Running as relay node")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1, notification)
        }
    }

    private fun startServer(port: Int, nodeId: String, peerUrl: String?) {
        // Create local database for this device
        localDb = LocalDatabase(applicationContext)

        chatServer = ChatServer(applicationContext, port, nodeId).also { server ->
            // Setup legacy mesh (for Go server compatibility)
            val mesh = MeshManager(nodeId, server.hub, port)
            server.hub.mesh = mesh

            // Setup new distributed MeshRouter
            val router = MeshRouter(
                nodeId = nodeId,
                db = localDb!!,
                onMessageReceived = { msg -> server.hub.handleMeshMessage(msg) },
                onPeerListChanged = { users -> server.hub.onMeshUsersChanged(users) },
            )
            server.hub.meshRouter = router
            server.meshRouter = router
            meshRouter = router
            router.start()

            // Setup NSD discovery — auto-connect to all found peers
            discovery = Discovery(applicationContext, nodeId, port) { peerId, host, peerPort ->
                val url = "ws://$host:$peerPort/ws/mesh"
                if (!mesh.isConnectedTo(url) && !router.isConnectedTo(url)) {
                    FileLogger.i(TAG, "Auto-connecting to peer: $peerId at $url")
                    mesh.connectToPeer(url)
                    router.connectToPeer(url)
                }
            }

            server.onStarted = { ip ->
                FileLogger.i(TAG, "Server started at http://$ip:$port")
                discovery?.start()
            }

            server.start()

            // Connect to manual peer if specified
            if (!peerUrl.isNullOrBlank()) {
                mesh.connectToPeer(peerUrl)
                router.connectToPeer(peerUrl)
            }
        }
    }

    override fun onDestroy() {
        discovery?.stop()
        meshRouter?.destroy()
        chatServer?.hub?.mesh?.destroy()
        chatServer?.stop()
        chatServer = null
        meshRouter = null
        localDb?.close()
        localDb = null
        FileLogger.i(TAG, "Service destroyed")
        super.onDestroy()
    }
}
