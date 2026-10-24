package fr.yvespetit.androiddatv

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import java.net.Inet4Address

/** Prefer the LAN: cellular and VPN addresses are not destinations for the Pluto. */
private fun ConnectivityManager.phoneLanIpv4(): String? =
    allNetworks.sortedBy { if (it == activeNetwork) 0 else 1 }.firstNotNullOfOrNull { network ->
        val caps = getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@firstNotNullOfOrNull null
        getLinkProperties(network)?.linkAddresses?.firstOrNull {
            it.address is Inet4Address && !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress
        }?.address?.hostAddress
    }

@Composable internal fun rememberPhoneIpv4Address(): String? {
    val context = LocalContext.current.applicationContext
    val manager = remember(context) { context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager }
    var address by remember(manager) { mutableStateOf(manager.phoneLanIpv4()) }
    DisposableEffect(manager) {
        val handler = Handler(Looper.getMainLooper())
        var disposed = false
        fun refresh() { handler.post { if (!disposed) address = manager.phoneLanIpv4() } }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refresh()
            override fun onLost(network: Network) = refresh()
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = refresh()
        }
        // No INTERNET capability: also observe a local-only Wi-Fi network.
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build()
        manager.registerNetworkCallback(request, callback)
        refresh()
        onDispose { disposed = true; manager.unregisterNetworkCallback(callback) }
    }
    return address
}

internal fun automaticLongmyndAddress(saved: String?, automatic: Boolean?): Boolean =
    automatic ?: (saved.isNullOrBlank() || saved == SdrSettings().longmyndTsAddress)

internal fun resolveLongmyndAddress(saved: String?, automatic: Boolean, phoneIp: String?): String =
    if (automatic && !phoneIp.isNullOrBlank()) phoneIp
    else saved?.takeIf { it.isNotBlank() } ?: SdrSettings().longmyndTsAddress
