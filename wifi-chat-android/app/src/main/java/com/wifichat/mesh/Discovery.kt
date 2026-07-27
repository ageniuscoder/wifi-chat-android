package com.wifichat.mesh

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.wifichat.data.FileLogger

class Discovery(
    private val context: Context,
    private val nodeId: String,
    private val port: Int,
    private val onPeerFound: (String, String, Int) -> Unit // nodeId, host, port
) {
    private val TAG = "Discovery"
    private val SERVICE_TYPE = "_wifichat._tcp."
    private val SERVICE_NAME = "WiFiChat-$nodeId"

    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val discoveredPeers = mutableSetOf<String>()

    fun start() {
        nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        registerService()
        discoverServices()
    }

    fun stop() {
        try {
            registrationListener?.let { nsdManager?.unregisterService(it) }
            discoveryListener?.let { nsdManager?.stopServiceDiscovery(it) }
        } catch (e: Exception) {
            FileLogger.w(TAG, "Stop error: ${e.message}")
        }
    }

    private fun registerService() {
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = SERVICE_NAME
            serviceType = "_wifichat._tcp"
            setPort(this@Discovery.port)
        }

        registrationListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                FileLogger.i(TAG, "Service registered: ${info.serviceName}")
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                FileLogger.e(TAG, "Registration failed: $errorCode")
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) {
                FileLogger.i(TAG, "Service unregistered")
            }
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                FileLogger.e(TAG, "Unregistration failed: $errorCode")
            }
        }

        nsdManager?.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, registrationListener)
    }

    private fun discoverServices() {
        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                FileLogger.i(TAG, "Discovery started for $serviceType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceName == SERVICE_NAME) return // Skip self
                if (serviceInfo.serviceType.contains("_wifichat._tcp")) {
                    resolveService(serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                FileLogger.i(TAG, "Service lost: ${serviceInfo.serviceName}")
                discoveredPeers.remove(serviceInfo.serviceName)
            }

            override fun onDiscoveryStopped(serviceType: String) {
                FileLogger.i(TAG, "Discovery stopped")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                FileLogger.e(TAG, "Discovery start failed: $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                FileLogger.e(TAG, "Discovery stop failed: $errorCode")
            }
        }

        nsdManager?.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
    }

    private fun resolveService(serviceInfo: NsdServiceInfo) {
        nsdManager?.resolveService(serviceInfo, object : NsdManager.ResolveListener {
            override fun onServiceResolved(info: NsdServiceInfo) {
                val host = info.host.hostAddress ?: return
                val port = info.port
                val peerName = info.serviceName

                if (discoveredPeers.contains(peerName)) return
                discoveredPeers.add(peerName)

                FileLogger.i(TAG, "Found peer: $peerName at $host:$port")
                onPeerFound(peerName, host, port)
            }

            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                FileLogger.w(TAG, "Resolve failed for ${info.serviceName}: $errorCode")
            }
        })
    }
}
