package com.folio.launcher.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the phone's default network can reach right now (brief folio-off-1). [None] is no default
 * network or one without internet; [Unvalidated] has internet but Android couldn't validate it (a
 * LAN-only Wi-Fi, a captive portal, Tailscale before it answers); [Validated] is a normal
 * internet connection. Pure, like the rest of the model types.
 */
enum class Net { None, Unvalidated, Validated }

/**
 * The one edge that touches [ConnectivityManager] (brief folio-off-1): the home's view of the
 * default network, seeded synchronously so a cold start never flashes "offline", then kept current
 * by the default-network callback. [refresh] re-reads at once because callbacks lag in doze
 * ([com.folio.launcher.HomeViewModel.onStarted] and every resume call it).
 */
class Connectivity(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)

    private val _network = MutableStateFlow(read())

    val network: StateFlow<Net> = _network.asStateFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            _network.value = classify(capabilities)
        }

        override fun onLost(network: Network) {
            // A handover may already have made another network the default: read it, not this loss.
            _network.value = read()
        }
    }

    init {
        // Never throws into home: without the permission the seeded value simply stands.
        runCatching { manager?.registerDefaultNetworkCallback(callback) }
    }

    /** Re-reads the default network now (callbacks lag while the phone sleeps). */
    fun refresh() {
        _network.value = read()
    }

    private fun read(): Net {
        val active = manager?.activeNetwork ?: return Net.None
        val capabilities = manager.getNetworkCapabilities(active) ?: return Net.None
        return classify(capabilities)
    }

    private fun classify(capabilities: NetworkCapabilities): Net = when {
        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> Net.None
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> Net.Validated
        else -> Net.Unvalidated
    }
}
