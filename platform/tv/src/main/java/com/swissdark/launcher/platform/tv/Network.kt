package com.swissdark.launcher.platform.tv

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The network: [status] says whether there is one, [name] is "<kind> · <network or state>", which the quick settings put in words. */
class NetworkAdapter(private val context: Context) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val _status = MutableStateFlow("Checking the network")
    private val _name = MutableStateFlow("Network · Checking")
    val status: StateFlow<String> = _status
    val name: StateFlow<String> = _name

    // ACCESS_NETWORK_STATE is declared in the app manifest; this library module has none.
    @SuppressLint("MissingPermission")
    fun start() {
        update(cm.getNetworkCapabilities(cm.activeNetwork))
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = update(caps)
            override fun onLost(network: Network) = update(null)
        })
    }

    private fun update(caps: NetworkCapabilities?) {
        val (status, name) = when {
            caps == null -> "Offline" to "Not connected"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Connected by cable" to "Ethernet · Wired"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Connected to Wi-Fi" to "Wi-Fi · ${ssid(caps) ?: "Connected"}"
            else -> "Connected" to "Network · Connected"
        }
        _status.value = status
        _name.value = name
    }

    /** Null when Android withholds the name: it then reports "<unknown ssid>". */
    private fun ssid(caps: NetworkCapabilities): String? {
        val ssid = (caps.transportInfo as? WifiInfo)?.ssid
            ?: @Suppress("DEPRECATION") context.getSystemService(WifiManager::class.java)?.connectionInfo?.ssid
        return ssid?.trim('"')?.takeUnless { it.isBlank() || it.startsWith("<") }
    }
}
