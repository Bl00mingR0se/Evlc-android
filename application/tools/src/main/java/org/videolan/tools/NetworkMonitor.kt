package org.videolan.tools

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import androidx.core.content.getSystemService
import androidx.lifecycle.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.NetworkInterface
import java.net.SocketException

class NetworkMonitor(private val context: Context) : DefaultLifecycleObserver {
    private var registered = false
    private val cm = context.getSystemService<ConnectivityManager>()!!
    val connectionFlow = MutableStateFlow(Connection(connected = false, mobile = true, vpn = false))
    val connected : Boolean
        get() = connectionFlow.value.connected
    val isLan : Boolean
        get() = connectionFlow.value.run { connected && !mobile }
    val lanAllowed : Boolean
        get() = connectionFlow.value.run { connected && (!mobile || vpn) }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            updateNetworkState()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            updateNetworkState()
        }

        override fun onLost(network: Network) {
            updateNetworkState()
        }
    }

    init {
        updateNetworkState()
        ProcessLifecycleOwner.get().lifecycle.addObserver(this@NetworkMonitor)
    }

    @SuppressLint("MissingPermission")
    private fun updateNetworkState() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val activeNetwork = cm.activeNetwork
            val caps = activeNetwork?.let { cm.getNetworkCapabilities(it) }
            val isConnected = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            val isMobile = isConnected &&
                caps!!.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            val isVPN = isConnected && (caps!!.hasTransport(NetworkCapabilities.TRANSPORT_VPN) || updateVPNStatus())
            connectionFlow.value = Connection(isConnected, isMobile, isVPN)
        } else {
            @Suppress("DEPRECATION")
            val networkInfo = cm.activeNetworkInfo
            @Suppress("DEPRECATION")
            val isConnected = networkInfo != null && networkInfo.isConnected
            @Suppress("DEPRECATION")
            val isMobile = isConnected && networkInfo!!.type == ConnectivityManager.TYPE_MOBILE
            val isVPN = isConnected && updateVPNStatus()
            connectionFlow.value = Connection(isConnected, isMobile, isVPN)
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        if (registered) return
        registered = true
        updateNetworkState()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            cm.registerDefaultNetworkCallback(networkCallback)
        }
    }

    override fun onStop(owner: LifecycleOwner) = stop()

    fun stop() {
        if (!registered) return
        registered = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                cm.unregisterNetworkCallback(networkCallback)
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    protected fun finalize() {
        stop()
    }

    @SuppressLint("MissingPermission")
    @TargetApi(Build.VERSION_CODES.LOLLIPOP)
    private fun updateVPNStatus(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            for (network in cm.allNetworks) {
                val nc = cm.getNetworkCapabilities(network) ?: continue
                if (nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return true
            }
            return false
        } else {
            try {
                val networkInterfaces = NetworkInterface.getNetworkInterfaces()
                while (networkInterfaces.hasMoreElements()) {
                    val networkInterface = networkInterfaces.nextElement()
                    val name = networkInterface.displayName
                    if (name.startsWith("ppp") || name.startsWith("tun") || name.startsWith("tap"))
                        return true
                }
            } catch (ignored: SocketException) {}
            return false
        }
    }

    companion object : SingletonHolder<NetworkMonitor, Context>({ NetworkMonitor(it.applicationContext) })
}

class Connection(val connected: Boolean, val mobile: Boolean, val vpn: Boolean)
