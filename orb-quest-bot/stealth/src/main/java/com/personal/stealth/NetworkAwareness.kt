package com.personal.stealth

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlin.math.min

/**
 * Giám sát kết nối mạng; KHÔNG chặn traffic ad, không proxy.
 * Khi mất mạng/lỗi: caller nên backoff; không coi là "không phát hiện".
 */
class NetworkAwareness(context: Context) {

    data class NetworkState(
        val online: Boolean = true,
        val metered: Boolean = false,
        val roaming: Boolean = false,
        val transport: String = "unknown",
        val lastErrorAtMs: Long = 0L,
        val retryAfterMs: Long = 0L
    )

    @Volatile
    var state: NetworkState = NetworkState()
        private set

    private val cm = context.applicationContext
        .getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) {
            state = state.copy(online = false)
            refresh()
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
    }

    init {
        try {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            cm.registerNetworkCallback(req, callback)
            refresh()
        } catch (_: Exception) {
            refresh()
        }
    }

    fun refresh() {
        state = try {
            val active = cm.activeNetwork
            val caps = if (active != null) cm.getNetworkCapabilities(active) else null
            val online = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val metered = !(caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            val roaming = caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
            val transport = when {
                caps == null -> "unknown"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
            NetworkState(online, metered, roaming, transport, state.lastErrorAtMs, state.retryAfterMs)
        } catch (_: Exception) {
            state
        }
    }

    /** Ghi nhận lỗi kết nối để backoff; không che giấu lỗi. */
    fun onError(nowMs: Long, attempt: Int = 0) {
        val backoff = min(60_000L, 1000L * (1L shl attempt.coerceAtMost(5)))
        state = state.copy(lastErrorAtMs = nowMs, retryAfterMs = backoff, online = false)
    }

    fun canAttempt(nowMs: Long): Boolean =
        state.online && nowMs >= state.lastErrorAtMs + state.retryAfterMs

    fun retryAfterMs(): Long = state.retryAfterMs

    fun unregister() {
        try { cm.unregisterNetworkCallback(callback) } catch (_: Exception) {}
    }
}
