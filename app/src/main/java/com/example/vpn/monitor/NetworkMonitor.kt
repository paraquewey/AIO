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
import java.util.concurrent.ConcurrentHashMap

class NetworkMonitor(
    context: Context,
    private val onUnderlyingNetworkChanged: () -> Unit
) {
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val lock = Any()
    private val activeNetworks = ConcurrentHashMap.newKeySet<String>()

    private val _hasInternetCapability = MutableStateFlow(false)
    val hasInternetCapability: StateFlow<Boolean> = _hasInternetCapability.asStateFlow()

    var onAllNetworksLost: (() -> Unit)? = null
    var onNetworkReadyForReconnect: (() -> Unit)? = null

    @Volatile
    private var registered = false
    private var lastPrimaryNetworkId: String? = null

    val hasActiveNetworks: Boolean
        get() = activeNetworks.isNotEmpty()

    private fun isValidNonVpnInternet(caps: NetworkCapabilities?): Boolean {
        if (caps == null) return false
        return isValidNonVpnFlags(
            hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            isNotVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            isVpnTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        )
    }

    private fun isValidNonVpnFlags(
        hasInternet: Boolean,
        isNotVpn: Boolean,
        isVpnTransport: Boolean
    ): Boolean = hasInternet && isNotVpn && !isVpnTransport

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = runCatching { connectivityManager.getNetworkCapabilities(network) }.getOrNull()
            val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            val isNotVpn = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
            val isVpnTransport = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            evaluateNetworkAvailable(
                networkId = network.toString(),
                hasInternet = hasInternet,
                isNotVpn = isNotVpn,
                isVpnTransport = isVpnTransport
            )
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            evaluateCapabilitiesChanged(
                networkId = network.toString(),
                hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                isNotVpn = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                isVpnTransport = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            )
        }

        override fun onLost(network: Network) {
            evaluateNetworkLost(network.toString())
        }
    }

    internal fun evaluateNetworkAvailable(
        networkId: String,
        hasInternet: Boolean,
        isNotVpn: Boolean,
        isVpnTransport: Boolean
    ) {
        if (!isValidNonVpnFlags(hasInternet, isNotVpn, isVpnTransport)) {
            AppLogger.debug(TAG, "Red ignorada en onAvailable (no válida / VPN): $networkId")
            return
        }
        var becameReady = false
        var networkSwitched = false
        synchronized(lock) {
            val wasEmpty = activeNetworks.isEmpty()
            activeNetworks.add(networkId)
            _hasInternetCapability.value = true
            if (wasEmpty) {
                becameReady = true
            } else if (lastPrimaryNetworkId != null && lastPrimaryNetworkId != networkId) {
                networkSwitched = true
            }
            lastPrimaryNetworkId = networkId
        }
        if (becameReady) {
            AppLogger.info(TAG, "Red subyacente disponible con Internet: $networkId")
            onNetworkReadyForReconnect?.invoke()
        } else if (networkSwitched) {
            AppLogger.info(TAG, "Cambio de red subyacente detectado hacia $networkId")
            onUnderlyingNetworkChanged()
        }
    }

    internal fun evaluateCapabilitiesChanged(
        networkId: String,
        hasInternet: Boolean,
        isNotVpn: Boolean,
        isVpnTransport: Boolean
    ) {
        val valid = isValidNonVpnFlags(hasInternet, isNotVpn, isVpnTransport)
        var becameReady = false
        var allLost = false
        synchronized(lock) {
            if (valid) {
                val wasEmpty = activeNetworks.isEmpty()
                if (activeNetworks.add(networkId)) {
                    _hasInternetCapability.value = true
                    if (lastPrimaryNetworkId == null) {
                        lastPrimaryNetworkId = networkId
                    }
                    if (wasEmpty) {
                        becameReady = true
                    }
                }
            } else {
                if (activeNetworks.remove(networkId) && activeNetworks.isEmpty()) {
                    _hasInternetCapability.value = false
                    lastPrimaryNetworkId = null
                    allLost = true
                }
            }
        }
        if (becameReady) {
            AppLogger.info(TAG, "Capacidades de Internet listas en red: $networkId")
            onNetworkReadyForReconnect?.invoke()
        } else if (allLost) {
            AppLogger.warn(TAG, "Red $networkId perdió capacidad de Internet; no quedan redes activas")
            onAllNetworksLost?.invoke()
        }
    }

    internal fun evaluateNetworkLost(networkId: String) {
        var allLost = false
        var failedOver = false
        synchronized(lock) {
            val removed = activeNetworks.remove(networkId)
            if (activeNetworks.isEmpty()) {
                _hasInternetCapability.value = false
                lastPrimaryNetworkId = null
                if (removed) {
                    allLost = true
                }
            } else if (removed && lastPrimaryNetworkId == networkId) {
                lastPrimaryNetworkId = activeNetworks.firstOrNull()
                failedOver = lastPrimaryNetworkId != null
            }
        }
        if (allLost) {
            AppLogger.warn(TAG, "TODAS las redes subyacentes se han perdido ($networkId)")
            onAllNetworksLost?.invoke()
        } else if (failedOver) {
            AppLogger.info(TAG, "Red primaria perdida ($networkId); failover hacia $lastPrimaryNetworkId")
            onUnderlyingNetworkChanged()
        }
    }

    fun start() {
        if (registered) return
        synchronized(lock) {
            activeNetworks.clear()
            lastPrimaryNetworkId = null
            val currentActive = runCatching { connectivityManager.activeNetwork }.getOrNull()
            val caps = currentActive?.let { net ->
                runCatching { connectivityManager.getNetworkCapabilities(net) }.getOrNull()
            }
            if (currentActive != null && isValidNonVpnInternet(caps)) {
                val id = currentActive.toString()
                activeNetworks.add(id)
                lastPrimaryNetworkId = id
                _hasInternetCapability.value = true
            } else {
                _hasInternetCapability.value = false
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching {
            connectivityManager.registerNetworkCallback(request, callback)
            registered = true
        }.onFailure { err ->
            AppLogger.warn(TAG, "No se pudo registrar NetworkCallback: ${err.message}")
        }
    }

    fun stop() {
        if (!registered) return
        runCatching { connectivityManager.unregisterNetworkCallback(callback) }
        registered = false
        synchronized(lock) {
            lastPrimaryNetworkId = null
            activeNetworks.clear()
            _hasInternetCapability.value = false
        }
    }

    companion object {
        private const val TAG = "NetworkMonitor"
    }
}
