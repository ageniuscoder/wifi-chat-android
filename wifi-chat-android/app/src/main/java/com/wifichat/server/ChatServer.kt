package com.wifichat.server

import android.content.Context
import com.google.gson.Gson
import com.wifichat.data.FileLogger
import com.wifichat.mesh.MeshRouter
import com.wifichat.models.ChatMessage
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import java.io.File
import java.time.Duration
import java.util.UUID

class ChatServer(
    private val context: Context,
    val port: Int = 8000,
    val nodeId: String = "android-node"
) {
    private val TAG = "ChatServer"
    private val gson = Gson()
    private val maxUploadSize = 10L * 1024 * 1024 // 10 MB
    private val allowedImageTypes = mapOf(
        "image/jpeg" to ".jpg", "image/png" to ".png",
        "image/gif" to ".gif", "image/webp" to ".webp"
    )
    private val uploadDir: File by lazy {
        File(context.filesDir, "uploads").also { it.mkdirs() }
    }

    val store = MessageStore(context)
    val hub = Hub(store)
    var meshRouter: MeshRouter? = null
    private var server: ApplicationEngine? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    var onStarted: ((String) -> Unit)? = null

    fun start() {
        scope.launch {
            try {
                server = embeddedServer(Netty, port = port) {
                    install(WebSockets) {
                        pingPeriod = Duration.ofSeconds(15)
                        timeout = Duration.ofSeconds(15)
                        maxFrameSize = Long.MAX_VALUE
                        masking = false
                    }
                    routing {
                        webSocket("/ws") {
                            handleClientConnection(this)
                        }
                        webSocket("/ws/mesh") {
                            handleMeshConnection(this)
                        }
                        post("/api/upload") {
                            handleImageUpload(call)
                        }
                        get("/api/health") {
                            call.respondText(
                                "{\"status\":\"ok\"}",
                                ContentType.Application.Json
                            )
                        }
                        get("/uploads/{filename}") {
                            val filename = call.parameters["filename"] ?: return@get
                            val file = File(uploadDir, filename)
                            if (file.exists() && file.parentFile == uploadDir) {
                                call.respondFile(file)
                            } else {
                                call.respond(HttpStatusCode.NotFound, "File not found")
                            }
                        }
                    }
                }
                server?.start(wait = false)
                FileLogger.i(TAG, "Server started on port $port")
                withContext(Dispatchers.Main) {
                    onStarted?.invoke(getLocalIpAddress())
                }
            } catch (e: Exception) {
                FileLogger.e(TAG, "Failed to start server", e)
            }
        }
    }

    fun stop() {
        server?.stop(1000, 2000)
        hub.destroy()
        scope.cancel()
        FileLogger.i(TAG, "Server stopped")
    }

    private suspend fun handleClientConnection(session: DefaultWebSocketServerSession) {
        val client = Client(session)
        hub.registerClient(client)
        FileLogger.d(TAG, "Client connected")

        try {
            for (frame in session.incoming) {
                if (frame is Frame.Text) {
                    val text = frame.readText()
                    try {
                        val msg = gson.fromJson(text, ChatMessage::class.java)
                        hub.processMessage(client, msg)
                    } catch (e: Exception) {
                        FileLogger.w(TAG, "Failed to parse message: $text")
                    }
                }
            }
        } catch (e: Exception) {
            FileLogger.d(TAG, "Client disconnected: ${e.message}")
        } finally {
            hub.unregisterClient(client)
        }
    }

    private suspend fun handleImageUpload(call: ApplicationCall) {
        try {
            val multipart = call.receiveMultipart()
            var savedUrl: String? = null
            var originalFilename: String? = null
            var errorMsg: String? = null

            multipart.forEachPart { part ->
                if (part is io.ktor.http.content.PartData.FileItem && part.name == "image") {
                    originalFilename = part.originalFileName
                    val bytes = part.streamProvider().readBytes()

                    if (bytes.size > maxUploadSize) {
                        errorMsg = "File too large (max 10MB)"
                        part.dispose()
                        return@forEachPart
                    }

                    // Detect content type
                    val contentType = part.contentType?.toString() ?: "application/octet-stream"
                    val ext = allowedImageTypes[contentType]
                        ?: allowedImageTypes.entries.firstOrNull {
                            originalFilename?.endsWith(it.value, ignoreCase = true) == true
                        }?.value

                    if (ext == null) {
                        errorMsg = "Invalid file type. Allowed: JPEG, PNG, GIF, WebP"
                        part.dispose()
                        return@forEachPart
                    }

                    val filename = UUID.randomUUID().toString().replace("-", "") + ext
                    val outFile = File(uploadDir, filename)
                    outFile.writeBytes(bytes)
                    savedUrl = "/uploads/$filename"
                    FileLogger.i(TAG, "Image uploaded: $filename (${bytes.size} bytes)")
                }
                part.dispose()
            }

            when {
                savedUrl != null -> call.respondText(
                    gson.toJson(mapOf("url" to savedUrl, "filename" to (originalFilename ?: ""))),
                    ContentType.Application.Json
                )
                errorMsg != null -> call.respond(HttpStatusCode.BadRequest, errorMsg!!)
                else -> call.respond(HttpStatusCode.BadRequest, "No image file provided")
            }
        } catch (e: Exception) {
            FileLogger.e(TAG, "Upload error", e)
            if (!call.response.isCommitted) {
                call.respond(HttpStatusCode.InternalServerError, "Upload failed")
            }
        }
    }

    private suspend fun handleMeshConnection(session: DefaultWebSocketServerSession) {
        // Prefer new MeshRouter, fall back to legacy MeshManager
        if (meshRouter != null) {
            meshRouter!!.handleIncomingPeer(session)
        } else {
            val meshMgr = hub.mesh ?: return
            meshMgr.handleIncomingPeer(session)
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
}
