package com.example.vpn.monitor

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.example.core.logger.AppLogger
import com.example.core.network.VpnRouteHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap

class NetworkMonitor(
    context: Context,
    private val onUnderlyingNetworkChanged: () -> Unit
) {
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private data class TrackedNetworkInfo(
        val networkId: String,
        val network: Network? = null,
        val hasInternet: Boolean = true,
        val isNotVpn: Boolean = true,
        val isVpnTransport: Boolean = false,
        val isValidated: Boolean = false,
        val transportPriority: Int = TRANSPORT_PRIORITY_OTHER,
        val dnsServers: List<String> = emptyList()
    )

    private val lock = Any()
    private val activeNetworks = ConcurrentHashMap.newKeySet<String>()
    private val trackedNetworks = LinkedHashMap<String, TrackedNetworkInfo>()

    private val _hasInternetCapability = MutableStateFlow(false)
    val hasInternetCapability: StateFlow<Boolean> = _hasInternetCapability.asStateFlow()

    var onAllNetworksLost: (() -> Unit)? = null
    var onNetworkReadyForReconnect: (() -> Unit)? = null
    var onPhysicalDnsChanged: ((List<String>) -> Unit)? = null

    @Volatile
    private var registered = false
    private var lastPrimaryNetworkId: String? = null
    private var lastEmittedPhysicalDns: List<String> = emptyList()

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

    private fun transportPriority(caps: NetworkCapabilities?): Int = when {
        caps == null -> TRANSPORT_PRIORITY_OTHER
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> TRANSPORT_PRIORITY_ETHERNET
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> TRANSPORT_PRIORITY_WIFI
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> TRANSPORT_PRIORITY_CELLULAR
        else -> TRANSPORT_PRIORITY_OTHER
    }

    private fun sanitizeDnsList(raw: List<String>): List<String> =
        raw.asSequence()
            .mapNotNull { candidate -> VpnRouteHelper.sanitizeIpv4Address(candidate) }
            .filter { VpnRouteHelper.isUsablePublicDnsIpv4(it) }
            .distinct()
            .toList()

    private fun extractUsableDns(lp: LinkProperties?): List<String> {
        if (lp == null) return emptyList()
        return lp.dnsServers
            .asSequence()
            .filterIsInstance<Inet4Address>()
            .mapNotNull { addr -> addr.hostAddress }
            .mapNotNull { raw -> VpnRouteHelper.sanitizeIpv4Address(raw) }
            .filter { VpnRouteHelper.isUsablePublicDnsIpv4(it) }
            .distinct()
            .toList()
    }

    private fun currentPhysicalDnsLocked(): List<String> {
        val candidates = trackedNetworks.values.filter { info ->
            isValidNonVpnFlags(info.hasInternet, info.isNotVpn, info.isVpnTransport) &&
                info.dnsServers.isNotEmpty()
        }
        if (candidates.isEmpty()) return emptyList()

        // Prefer validated networks first; within the tier pick Ethernet > Wi-Fi > Cellular > Other.
        val validated = candidates
            .filter { it.isValidated }
            .minByOrNull { it.transportPriority }
        if (validated != null) {
            return validated.dnsServers
        }
        // Fallback policy when no physical network currently holds NET_CAPABILITY_VALIDATED
        val nonValidated = candidates.minByOrNull { it.transportPriority }
        return nonValidated?.dnsServers.orEmpty()
    }

    /**
     * Returns usable public IPv4 DNS servers learned from the preferred physical network
     * (NET_CAPABILITY_VALIDATED prioritized, then Ethernet > Wi-Fi > Cellular).
     * Never represents guaranteed parity with Android Private DNS strict mode.
     */
    fun currentPhysicalDns(): List<String> = synchronized(lock) {
        currentPhysicalDnsLocked()
    }

    fun currentUnderlyingNetworks(): Array<Network>? = synchronized(lock) {
        val list = trackedNetworks.values
            .filter { it.network != null && isValidNonVpnFlags(it.hasInternet, it.isNotVpn, it.isVpnTransport) }
            .sortedWith(compareByDescending<TrackedNetworkInfo> { it.isValidated }.thenBy { it.transportPriority })
            .mapNotNull { it.network }
        if (list.isEmpty()) null else list.toTypedArray()
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = runCatching { connectivityManager.getNetworkCapabilities(network) }.getOrNull()
            val lp = runCatching { connectivityManager.getLinkProperties(network) }.getOrNull()
            val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            val isNotVpn = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
            val isVpnTransport = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            val isValidated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            val priority = transportPriority(caps)
            val dns = extractUsableDns(lp)
            evaluateNetworkAvailable(
                networkId = network.toString(),
                hasInternet = hasInternet,
                isNotVpn = isNotVpn,
                isVpnTransport = isVpnTransport,
                isValidated = isValidated,
                transportPriority = priority,
                dnsServers = dns,
                network = network
            )
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val lp = runCatching { connectivityManager.getLinkProperties(network) }.getOrNull()
            val dns = if (lp != null) extractUsableDns(lp) else null
            evaluateCapabilitiesChanged(
                networkId = network.toString(),
                hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                isNotVpn = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                isVpnTransport = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                isValidated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                transportPriority = transportPriority(networkCapabilities),
                dnsServers = dns,
                network = network
            )
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            evaluateLinkPropertiesChanged(
                networkId = network.toString(),
                dnsServers = extractUsableDns(linkProperties)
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
        isVpnTransport: Boolean,
        isValidated: Boolean = false,
        transportPriority: Int = TRANSPORT_PRIORITY_OTHER,
        dnsServers: List<String> = emptyList(),
        network: Network? = null
    ) {
        if (!isValidNonVpnFlags(hasInternet, isNotVpn, isVpnTransport)) {
            AppLogger.debug(TAG, "Red ignorada en onAvailable (no válida / VPN): $networkId")
            return
        }
        val cleanDns = sanitizeDnsList(dnsServers)
        var becameReady = false
        var networkSwitched = false
        var dnsChangedTo: List<String>? = null
        synchronized(lock) {
            val wasEmpty = activeNetworks.isEmpty()
            activeNetworks.add(networkId)
            val existing = trackedNetworks[networkId]
            trackedNetworks[networkId] = TrackedNetworkInfo(
                networkId = networkId,
                network = network ?: existing?.network,
                hasInternet = hasInternet,
                isNotVpn = isNotVpn,
                isVpnTransport = isVpnTransport,
                isValidated = isValidated,
                transportPriority = transportPriority,
                dnsServers = if (cleanDns.isNotEmpty()) cleanDns else existing?.dnsServers.orEmpty()
            )
            _hasInternetCapability.value = true
            if (wasEmpty) {
                becameReady = true
            } else if (lastPrimaryNetworkId != null && lastPrimaryNetworkId != networkId) {
                networkSwitched = true
            }
            lastPrimaryNetworkId = networkId
            val nextDns = currentPhysicalDnsLocked()
            if (nextDns != lastEmittedPhysicalDns) {
                lastEmittedPhysicalDns = nextDns
                dnsChangedTo = nextDns
            }
        }
        if (becameReady) {
            AppLogger.info(TAG, "Red subyacente disponible con Internet: $networkId")
            onNetworkReadyForReconnect?.invoke()
        } else if (networkSwitched) {
            AppLogger.info(TAG, "Cambio de red subyacente detectado hacia $networkId")
            onUnderlyingNetworkChanged()
        }
        dnsChangedTo?.let { onPhysicalDnsChanged?.invoke(it) }
    }

    internal fun evaluateCapabilitiesChanged(
        networkId: String,
        hasInternet: Boolean,
        isNotVpn: Boolean,
        isVpnTransport: Boolean,
        isValidated: Boolean = false,
        transportPriority: Int = TRANSPORT_PRIORITY_OTHER,
        dnsServers: List<String>? = null,
        network: Network? = null
    ) {
        val valid = isValidNonVpnFlags(hasInternet, isNotVpn, isVpnTransport)
        val cleanDns = dnsServers?.let { sanitizeDnsList(it) }
        var becameReady = false
        var allLost = false
        var dnsChangedTo: List<String>? = null
        synchronized(lock) {
            if (valid) {
                val wasEmpty = activeNetworks.isEmpty()
                val added = activeNetworks.add(networkId)
                val existing = trackedNetworks[networkId]
                trackedNetworks[networkId] = TrackedNetworkInfo(
                    networkId = networkId,
                    network = network ?: existing?.network,
                    hasInternet = hasInternet,
                    isNotVpn = isNotVpn,
                    isVpnTransport = isVpnTransport,
                    isValidated = isValidated,
                    transportPriority = transportPriority,
                    dnsServers = cleanDns ?: existing?.dnsServers.orEmpty()
                )
                if (added) {
                    _hasInternetCapability.value = true
                    if (lastPrimaryNetworkId == null) {
                        lastPrimaryNetworkId = networkId
                    }
                    if (wasEmpty) {
                        becameReady = true
                    }
                }
            } else {
                trackedNetworks.remove(networkId)
                if (activeNetworks.remove(networkId) && activeNetworks.isEmpty()) {
                    _hasInternetCapability.value = false
                    lastPrimaryNetworkId = null
                    allLost = true
                }
            }
            val nextDns = currentPhysicalDnsLocked()
            if (nextDns != lastEmittedPhysicalDns) {
                lastEmittedPhysicalDns = nextDns
                dnsChangedTo = nextDns
            }
        }
        if (becameReady) {
            AppLogger.info(TAG, "Capacidades de Internet listas en red: $networkId")
            onNetworkReadyForReconnect?.invoke()
        } else if (allLost) {
            AppLogger.warn(TAG, "Red $networkId perdió capacidad de Internet; no quedan redes activas")
            onAllNetworksLost?.invoke()
        }
        dnsChangedTo?.let { onPhysicalDnsChanged?.invoke(it) }
    }

    internal fun evaluateLinkPropertiesChanged(
        networkId: String,
        dnsServers: List<String>
    ) {
        val cleanDns = sanitizeDnsList(dnsServers)
        var dnsChangedTo: List<String>? = null
        synchronized(lock) {
            // Protect against late onLinkPropertiesChanged callbacks arriving after onLost()
            val existing = trackedNetworks[networkId] ?: return
            if (!activeNetworks.contains(networkId)) return
            trackedNetworks[networkId] = existing.copy(dnsServers = cleanDns)
            val nextDns = currentPhysicalDnsLocked()
            if (nextDns != lastEmittedPhysicalDns) {
                lastEmittedPhysicalDns = nextDns
                dnsChangedTo = nextDns
            }
        }
        dnsChangedTo?.let { onPhysicalDnsChanged?.invoke(it) }
    }

    internal fun evaluateNetworkLost(networkId: String) {
        var allLost = false
        var failedOver = false
        var dnsChangedTo: List<String>? = null
        synchronized(lock) {
            trackedNetworks.remove(networkId)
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
            val nextDns = currentPhysicalDnsLocked()
            if (nextDns != lastEmittedPhysicalDns) {
                lastEmittedPhysicalDns = nextDns
                dnsChangedTo = nextDns
            }
        }
        if (allLost) {
            AppLogger.warn(TAG, "TODAS las redes subyacentes se han perdido ($networkId)")
            onAllNetworksLost?.invoke()
        } else if (failedOver) {
            AppLogger.info(TAG, "Red primaria perdida ($networkId); failover hacia $lastPrimaryNetworkId")
            onUnderlyingNetworkChanged()
        }
        dnsChangedTo?.let { onPhysicalDnsChanged?.invoke(it) }
    }

    fun start() {
        if (registered) return
        synchronized(lock) {
            activeNetworks.clear()
            trackedNetworks.clear()
            lastPrimaryNetworkId = null
            lastEmittedPhysicalDns = emptyList()
            val currentActive = runCatching { connectivityManager.activeNetwork }.getOrNull()
            val caps = currentActive?.let { net ->
                runCatching { connectivityManager.getNetworkCapabilities(net) }.getOrNull()
            }
            if (currentActive != null && isValidNonVpnInternet(caps)) {
                val id = currentActive.toString()
                val lp = runCatching { connectivityManager.getLinkProperties(currentActive) }.getOrNull()
                val dns = extractUsableDns(lp)
                activeNetworks.add(id)
                trackedNetworks[id] = TrackedNetworkInfo(
                    networkId = id,
                    network = currentActive,
                    hasInternet = true,
                    isNotVpn = true,
                    isVpnTransport = false,
                    isValidated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
                    transportPriority = transportPriority(caps),
                    dnsServers = dns
                )
                lastPrimaryNetworkId = id
                lastEmittedPhysicalDns = currentPhysicalDnsLocked()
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
            lastEmittedPhysicalDns = emptyList()
            activeNetworks.clear()
            trackedNetworks.clear()
            _hasInternetCapability.value = false
        }
    }

    companion object {
        private const val TAG = "NetworkMonitor"
        internal const val TRANSPORT_PRIORITY_ETHERNET = 0
        internal const val TRANSPORT_PRIORITY_WIFI = 1
        internal const val TRANSPORT_PRIORITY_CELLULAR = 2
        internal const val TRANSPORT_PRIORITY_OTHER = 3
    }
}
