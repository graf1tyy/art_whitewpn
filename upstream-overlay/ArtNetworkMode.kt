package io.nekohasekai.sfa.artvpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

/**
 * A quick guess about the network without the VPN: do well-known foreign and
 * Russian sites accept a connection? It is a hint for the user, nothing depends on it.
 */
object ArtNetworkMode {
    private val foreign = listOf("www.gstatic.com", "www.cloudflare.com", "github.com")
    private val russian = listOf("ya.ru", "vk.com", "www.gosuslugi.ru")

    suspend fun describe(context: Context): String? = withContext(Dispatchers.IO) {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        val network = manager.allNetworks.firstOrNull { candidate ->
            manager.getNetworkCapabilities(candidate)?.let {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            } == true
        } ?: return@withContext "Нет сети"
        coroutineScope {
            val abroad = async { foreign.map { async(Dispatchers.IO) { reachable(network, it) } }.awaitAll() }
            val home = async { russian.map { async(Dispatchers.IO) { reachable(network, it) } }.awaitAll() }
            val abroadOk = abroad.await().count { it == true }
            val homeOk = home.await().count { it == true }
            val unknown = abroad.await().all { it == null }
            when {
                // Binding is refused while a VPN is up: say nothing instead of guessing.
                unknown -> null
                abroadOk >= 2 -> "Сеть: белых списков не видно"
                abroadOk == 0 && homeOk >= 2 -> "Сеть: похоже, включены белые списки"
                abroadOk == 0 && homeOk == 0 -> "Сеть: интернет не отвечает"
                else -> "Сеть: нестабильная"
            }
        }
    }

    /** null when the check itself could not be made. */
    private fun reachable(network: Network, host: String): Boolean? {
        val socket = Socket()
        return socket.use {
            if (runCatching { network.bindSocket(it) }.isFailure) return null
            runCatching {
                it.connect(InetSocketAddress(network.getByName(host), 443), 2_500)
            }.isSuccess
        }
    }
}
