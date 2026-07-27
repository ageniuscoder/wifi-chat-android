package com.wifichat

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.wifichat.data.FileLogger

class WifiChatApplication : Application() {
    companion object {
        const val CHANNEL_SERVER = "wifi_chat_server"
        const val CHANNEL_MESSAGES = "wifi_chat_messages"
        const val CHANNEL_CALLS = "wifi_chat_calls"
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        FileLogger.init(this)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)

            val serverChannel = NotificationChannel(
                CHANNEL_SERVER, "Chat Server",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "WiFi Chat server running" }

            val messageChannel = NotificationChannel(
                CHANNEL_MESSAGES, "Messages",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "New chat messages"
                enableVibration(true)
            }

            val callChannel = NotificationChannel(
                CHANNEL_CALLS, "Calls",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Incoming voice and video calls"
                enableVibration(true)
            }

            manager.createNotificationChannels(listOf(serverChannel, messageChannel, callChannel))
        }
    }
}
