package com.tntmux

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.tntmux.core.workspace.NetworkHint
import com.tntmux.core.workspace.WorkspaceNetwork
import com.tntmux.diagnostics.NetworkSample
import com.tntmux.diagnostics.PHYSICAL_CAPABILITIES
import com.tntmux.diagnostics.physicalInternet
import com.tntmux.diagnostics.transportsOf

/** The physical network Android routes through: Ethernet, then Wi-Fi, then cellular, then any. */
internal fun primaryNetwork(up: Map<Network, String>): String {
    // An unknown transport's index of -1 ranks last as an unsigned number.
    val (network, transport) =
        up.entries.minByOrNull { PREFERRED_TRANSPORTS.indexOf(it.value).toUInt() }?.toPair()
            ?: return ""
    return "$transport:$network"
}

private val PREFERRED_TRANSPORTS = listOf("ethernet", "wifi", "cellular")

/** Hints only: neither Internet validation nor default-network socket binding. */
class AndroidWorkspaceNetwork(
    private val manager: ConnectivityManager,
    private val physical: (NetworkSample) -> Unit = {},
) : WorkspaceNetwork {
    override fun observe(callback: (NetworkHint) -> Unit): AutoCloseable {
        fun current() =
            if (manager.activeNetwork == null) NetworkHint.OFFLINE else NetworkHint.AVAILABLE
        val observer =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = callback(NetworkHint.AVAILABLE)

                override fun onLost(network: Network) = callback(current())
            }
        return try {
            manager.registerDefaultNetworkCallback(observer)
            callback(current())
            val handovers = observePhysical()
            AutoCloseable {
                try {
                    manager.unregisterNetworkCallback(observer)
                } finally {
                    handovers.close()
                }
            }
        } catch (_: RuntimeException) {
            // Permission/platform failures must not suppress bounded retry forever.
            callback(NetworkHint.UNKNOWN)
            AutoCloseable {}
        }
    }

    /**
     * Energy readout only: physical (non-VPN) networks coming up or going away, which a VPN's
     * default network hides, and a VPN coming up or going away, which labels them. Both override
     * only up/down (no capability or link callbacks), so they add callbacks only when a network
     * appears or disappears.
     */
    private fun observePhysical(): AutoCloseable =
        try {
            val networks = EnergyNetworks(manager)
            networks.seed()
            physical(networks.baseline())
            val handovers = registerPhysical(networks)
            val vpns =
                try {
                    registerVpn(networks)
                } catch (_: RuntimeException) {
                    AutoCloseable {}
                }
            AutoCloseable {
                try {
                    handovers.close()
                } finally {
                    vpns.close()
                }
            }
        } catch (_: RuntimeException) {
            // Energy readout only: a failure here never touches recovery hints.
            AutoCloseable {}
        }

    private fun registerPhysical(networks: EnergyNetworks): AutoCloseable {
        val observer =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) =
                    physical(networks.physical(network, true))

                override fun onLost(network: Network) = physical(networks.physical(network, false))
            }
        val request =
            NetworkRequest.Builder()
                .apply { PHYSICAL_CAPABILITIES.forEach { addCapability(it) } }
                .build()
        manager.registerNetworkCallback(request, observer)
        return AutoCloseable { manager.unregisterNetworkCallback(observer) }
    }

    private fun registerVpn(networks: EnergyNetworks): AutoCloseable {
        val observer =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = physical(networks.vpn(network, true))

                override fun onLost(network: Network) = physical(networks.vpn(network, false))
            }
        val request =
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
        manager.registerNetworkCallback(request, observer)
        return AutoCloseable { manager.unregisterNetworkCallback(observer) }
    }
}

/** The physical networks and VPNs that are up, for energy samples; any thread. */
private class EnergyNetworks(private val manager: ConnectivityManager) {
    private val up = linkedMapOf<Network, String>()
    private val vpns = mutableSetOf<Network>()

    /**
     * The networks already up, so each registration's replay (in any order) changes nothing. Only a
     * VPN carrying this app's traffic counts: the VPN request matches only those, so another (a
     * work-profile VPN, a split tunnel excluding the app) would never be reported lost.
     */
    fun seed() =
        synchronized(this) {
            @Suppress("DEPRECATION")
            for (network in manager.allNetworks) {
                if (physicalInternet(manager.getNetworkCapabilities(network)))
                    up[network] = transportsOf(manager, network)
            }
            manager.activeNetwork
                ?.takeIf { transportsOf(manager, it).contains("vpn") }
                ?.let { vpns += it }
        }

    fun baseline() = synchronized(this) { sample(true, "baseline", baseline = true) }

    fun physical(network: Network, available: Boolean) =
        synchronized(this) {
            val transport =
                if (available) transportsOf(manager, network).also { up[network] = it }
                else up.remove(network) ?: "other"
            sample(available, transport)
        }

    /** A VPN keeps the primary physical network, so it relabels without a handover. */
    fun vpn(network: Network, available: Boolean) =
        synchronized(this) {
            if (available) vpns += network else vpns -= network
            sample(available, "vpn")
        }

    private fun sample(available: Boolean, transport: String, baseline: Boolean = false) =
        NetworkSample(
            available,
            transport,
            up.values.distinct().sorted().joinToString(","),
            primaryNetwork(up),
            vpns.isNotEmpty(),
            baseline,
        )
}
