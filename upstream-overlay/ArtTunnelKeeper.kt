package io.nekohasekai.sfa.artvpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.OutboundGroup
import io.nekohasekai.sfa.utils.CommandClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

data class ArtTunnelState(
    val verified: Boolean = false,
    /** No traffic for a long time and nothing to switch to. */
    val stuck: Boolean = false,
    val exit: String? = null,
    val activeTag: String? = null,
    /** Server tag to last HTTPS delay in ms; 0 means failed or not checked yet. */
    val delays: Map<String, Int> = emptyMap(),
)

/**
 * Looks after a running tunnel. One server is chosen and kept for as long as it
 * carries traffic; it is replaced only when it stops working. Lives in the app
 * process (shared with the VPN service), so it keeps working without the screen.
 */
object ArtTunnelKeeper : CommandClient.Handler {
    private const val TAG = "ART-KEEPER"

    /** Consecutive failed checks before an established connection is called dead. */
    private const val FAILURES_TO_SWITCH = 3

    val state = MutableStateFlow(ArtTunnelState())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val client = CommandClient(scope, CommandClient.ConnectionType.Groups, this)
    private var job: Job? = null
    private lateinit var app: Context

    /** When each server was last checked, epoch seconds as reported by the core. */
    private var checkedAt: Map<String, Long> = emptyMap()
    private var everVerified = false

    fun start(context: Context) {
        if (job?.isActive == true) return
        app = context.applicationContext
        everVerified = false
        checkedAt = emptyMap()
        state.value = ArtTunnelState()
        client.connect()
        job = scope.launch { watch() }
    }

    fun stop() {
        job?.cancel()
        job = null
        client.disconnect()
        state.value = ArtTunnelState()
    }

    fun testAll() {
        scope.launch(Dispatchers.IO) {
            runCatching { Libbox.newStandaloneCommandClient().urlTest(ArtCore.AUTO_TAG) }
                .onFailure { Log.w(TAG, "URL test failed: ${it.message}") }
        }
    }

    /** Manual choice from the server list; null returns to automatic selection. */
    fun choose(tag: String?) {
        ArtAutoProfileManager.setPinnedTag(app, tag)
        select(tag ?: ArtCore.AUTO_TAG)
    }

    private fun select(tag: String) {
        scope.launch(Dispatchers.IO) {
            runCatching { Libbox.newStandaloneCommandClient().selectOutbound(ArtCore.SELECT_TAG, tag) }
                .onFailure { Log.w(TAG, "Unable to select server: ${it.message}") }
        }
        if (tag != ArtCore.AUTO_TAG) state.update { it.copy(activeTag = tag) }
    }

    private suspend fun watch() {
        var failures = 0
        var failingSince = 0L
        var lastTest = 0L
        var lastRebuild = 0L
        var testStarted = 0L
        var exitTag: String? = null
        var vpnMissing = 0
        while (true) {
            // Stopped from the quick-settings tile or notification while the screen was closed.
            if (!hasNetwork(vpn = true)) {
                if (++vpnMissing >= 8) return stop()
                delay(1_000L)
                continue
            }
            vpnMissing = 0
            val connecting = !everVerified
            val ok = verify(if (connecting) 3_000 else 6_000)
            val now = SystemClock.elapsedRealtime()
            if (ok) {
                failures = 0
                everVerified = true
                val tag = state.value.activeTag
                state.update { it.copy(verified = true, stuck = false) }
                if (tag != null) {
                    ArtAutoProfileManager.markWorking(app, tag)
                    if (tag != exitTag || state.value.exit == null) {
                        val exit = exitAddress()
                        exitTag = tag
                        state.update { it.copy(exit = exit) }
                    }
                }
                delay(if (state.value.exit == null) 3_000L else 20_000L)
                continue
            }

            if (failures++ == 0) failingSince = now
            if (!hasNetwork(vpn = false)) {
                // Airplane mode or no signal: nothing is wrong with the server.
                state.update { it.copy(verified = false, exit = null) }
                failures = 0
                delay(2_000L)
                continue
            }

            if (!everVerified) {
                // Still connecting: collect() already jumps to the first server that answers.
                if (lastTest == 0L || now - lastTest >= 10_000L) {
                    lastTest = now
                    testAll()
                }
                // The first answering server still does not carry traffic: take another.
                if (failures % 4 == 0) switchToAlive(since = 0L)
            } else if (failures >= FAILURES_TO_SWITCH) {
                state.update { it.copy(verified = false, exit = null) }
                if (now - lastTest >= 15_000L) {
                    lastTest = now
                    testStarted = System.currentTimeMillis() / 1000
                    testAll()
                }
                val current = state.value.activeTag
                val currentAnswers = current != null && (state.value.delays[current] ?: 0) > 0 &&
                    (checkedAt[current] ?: 0L) >= testStarted - 1
                // A server that passes its own check gets more time before being dropped.
                if (!currentAnswers || failures >= FAILURES_TO_SWITCH * 2) {
                    if (switchToAlive(since = testStarted - 1)) failures = 1
                }
            }

            if (now - failingSince >= 45_000L) {
                state.update { it.copy(stuck = true) }
                val noneAlive = state.value.delays.values.none { it > 0 }
                // Last resort, restarts the tunnel: only when the whole pool is dead.
                if (noneAlive && now - lastRebuild >= 180_000L) {
                    lastRebuild = now
                    rebuild()
                }
            }
            delay(if (everVerified) 2_000L else 300L)
        }
    }

    private fun switchToAlive(since: Long): Boolean {
        val snapshot = state.value
        val next = snapshot.delays
            .filter { it.value > 0 && it.key != snapshot.activeTag && (checkedAt[it.key] ?: 0L) >= since }
            .minByOrNull { it.value }?.key ?: return false
        Log.i(TAG, "Switching to another server")
        // A manual choice that stopped working must not keep the user offline.
        ArtAutoProfileManager.setPinnedTag(app, null)
        select(next)
        return true
    }

    private suspend fun rebuild() {
        ArtTelemetry.report(app, "tunnel_verification_failed", "https_timeout", state.value.activeTag)
        runCatching {
            ArtAutoProfileManager.installOrRefresh(app, force = true, failed = state.value.delays.keys)
        }.onFailure { Log.w(TAG, "Unable to rebuild the server pool: ${it.message}") }
        everVerified = false
    }

    override fun onDisconnected() {
        state.update { it.copy(delays = emptyMap()) }
    }

    override fun updateGroups(newGroups: MutableList<OutboundGroup>) {
        val auto = newGroups.firstOrNull { it.tag == ArtCore.AUTO_TAG } ?: return
        val choice = newGroups.firstOrNull { it.tag == ArtCore.SELECT_TAG }?.selected
        val delays = LinkedHashMap<String, Int>()
        val times = HashMap<String, Long>()
        val iterator = auto.items
        while (iterator.hasNext()) {
            val item = iterator.next()
            delays[item.tag] = item.urlTestDelay
            times[item.tag] = item.urlTestTime
        }
        scope.launch {
            if (job?.isActive != true) return@launch
            checkedAt = times
            val automatic = choice == null || choice == ArtCore.AUTO_TAG
            val active = (if (automatic) auto.selected else choice)?.takeIf { it.startsWith("art-") }
            state.update { it.copy(activeTag = active, delays = delays) }
            // While connecting, do not wait for all servers to be checked: the first
            // one that answers wins. A pinned server that answers nothing is replaced too.
            if (!everVerified && active != null && (delays[active] ?: 0) <= 0) {
                delays.filter { it.value > 0 }.minByOrNull { it.value }?.key?.let(::select)
            }
        }
    }

    private fun hasNetwork(vpn: Boolean): Boolean = runCatching {
        val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        manager.allNetworks.any { network ->
            manager.getNetworkCapabilities(network)?.let {
                it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == vpn &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } == true
        }
    }.getOrDefault(true)

    private fun get(address: String, timeout: Int): HttpURLConnection =
        (URL(address).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeout
            readTimeout = timeout
            instanceFollowRedirects = false
            useCaches = false
            setRequestProperty("Connection", "close")
            setRequestProperty("User-Agent", "ART-VPN-Android/1.0")
        }

    private suspend fun verify(timeout: Int): Boolean = withContext(Dispatchers.IO) {
        listOf(ArtCore.HEALTH_URL, "https://cp.cloudflare.com/generate_204").any { address ->
            runCatching {
                val connection = get(address, timeout)
                try {
                    connection.responseCode == 204
                } finally {
                    connection.disconnect()
                }
            }.getOrDefault(false)
        }
    }

    /** The address websites now see, e.g. "IP 1.2.3.4 · Германия". */
    private suspend fun exitAddress(): String? = withContext(Dispatchers.IO) {
        runCatching {
            val connection = get("https://www.cloudflare.com/cdn-cgi/trace", 5_000)
            val fields = try {
                connection.inputStream.bufferedReader().readLines().associate {
                    it.substringBefore('=') to it.substringAfter('=')
                }
            } finally {
                connection.disconnect()
            }
            fields["ip"]?.let { ip -> "IP $ip" + fields["loc"]?.let { " · ${ArtCore.countryName(it)}" }.orEmpty() }
        }.getOrNull()
    }
}
