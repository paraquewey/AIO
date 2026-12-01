package com.example.vpn.monitor

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.example.core.logger.AppLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class NetworkMonitor(
    context: Context,
    private val onUnderlyingNetworkChanged: () -> Unit
) {
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val activeNetworks = Collections.newSetFromMap(ConcurrentHashMap<Network, Boolean>())

    private val _hasInternetCapability = MutableStateFlow(true)
    val hasInternetCapability: StateFlow<Boolean> = _hasInternetCapability.asStateFlow()

    var onAllNetworksLost: (() -> Unit)? = null
    var onNetworkReadyForReconnect: ((Network) -> Unit)? = null

    private var registered = false
    private var lastNetworkId: String? = null

    val hasActiveNetworks: Boolean
        get() = activeNetworks.isNotEmpty()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val id = network.toString()
            val caps = runCatching { connectivityManager.getNetworkCapabilities(network) }.getOrNull()
            val isInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            val isNotVpn = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true

            if (isInternet && isNotVpn) {
                val wasEmpty = activeNetworks.isEmpty()
                activeNetworks.add(network)
                _hasInternetCapability.value = true
                if (wasEmpty) {
                    AppLogger.info(TAG, "Red subyacente disponible con Internet: $network")
                    onNetworkReadyForReconnect?.invoke(network)
                }
            }

            if (lastNetworkId != null && lastNetworkId != id) {
                AppLogger.info(TAG, "Cambio de red subyacente detectado ($lastNetworkId -> $id)")
                onUnderlyingNetworkChanged()
            }
            lastNetworkId = id
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val isInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val isNotVpn = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            if (isInternet && isNotVpn) {
                val wasEmpty = activeNetworks.isEmpty()
                if (activeNetworks.add(network)) {
                    _hasInternetCapability.value = true
                    if (wasEmpty) {
                        AppLogger.info(TAG, "Capacidades de Internet listas en red: $network")
                        onNetworkReadyForReconnect?.invoke(network)
                    }
                }
            } else {
                if (activeNetworks.remove(network) && activeNetworks.isEmpty()) {
                    _hasInternetCapability.value = false
                    AppLogger.warn(TAG, "Red $network perdió capacidad de Internet; no quedan redes activas")
                    onAllNetworksLost?.invoke()
                }
            }
        }

        override fun onLost(network: Network) {
            activeNetworks.remove(network)
            AppLogger.warn(TAG, "Red subyacente perdida: $network (restantes: ${activeNetworks.size})")
            if (activeNetworks.isEmpty()) {
                _hasInternetCapability.value = false
                AppLogger.warn(TAG, "TODAS las redes subyacentes se han perdido")
                onAllNetworksLost?.invoke()
            }
        }
    }

    fun start() {
        if (registered) return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching {
            connectivityManager.registerNetworkCallback(request, callback)
            registered = true
        }
    }

    fun stop() {
        if (!registered) return
        runCatching { connectivityManager.unregisterNetworkCallback(callback) }
        registered = false
        lastNetworkId = null
        activeNetworks.clear()
    }

    companion object {
        private const val TAG = "NetworkMonitor"
    }
}
