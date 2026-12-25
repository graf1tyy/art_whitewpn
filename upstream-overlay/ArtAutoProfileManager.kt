package io.nekohasekai.sfa.artvpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.telephony.TelephonyManager
import android.util.Log
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.sfa.database.Profile
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.database.TypedProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Android side of ART Auto: feeds (network, disk cache, bundled snapshot), fast
 * reachability filter and the sing-box profile itself.
 */
object ArtAutoProfileManager {
    private const val TAG = "ART-AUTO"
    private const val PROFILE_NAME = "ART Auto"
    private const val PREFS = "art_auto_profile"
    private const val KEY_UPDATED = "updated_at"
    private const val KEY_REVISION = "profile_revision"
    private const val KEY_LABELS = "server_labels"
    private const val KEY_POOL = "pool_links"
    private const val KEY_KNOWN_GOOD = "known_good"
    private const val KEY_DIRECT_RU = "direct_russian"
    private const val KEY_PINNED = "pinned_tag"
    private const val KEY_CUSTOM = "custom_source"
    private const val PROFILE_REVISION = 32
    private const val REFRESH_INTERVAL = 30L * 60 * 1000
    private const val POOL_SIZE = 40
    private const val MAX_BODY = 4 * 1024 * 1024
    private val lock = Mutex()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isDirectRussian(context: Context) = prefs(context).getBoolean(KEY_DIRECT_RU, true)

    fun pinnedTag(context: Context): String? = prefs(context).getString(KEY_PINNED, null)

    fun setPinnedTag(context: Context, tag: String?) =
        prefs(context).edit().putString(KEY_PINNED, tag).apply()

    /** The user's own subscription URL or share link; blank removes it. */
    fun customSource(context: Context): String = prefs(context).getString(KEY_CUSTOM, "").orEmpty()

    fun setCustomSource(context: Context, value: String) {
        val text = value.trim()
        require(text.isEmpty() || text.startsWith("https://") || ArtCore.parseLink(text) != null) {
            "Нужна ссылка подписки https:// или ключ vless://, trojan://, hysteria2://"
        }
        prefs(context).edit().putString(KEY_CUSTOM, text).apply()
        File(File(context.filesDir, "art-feeds"), "custom.txt").delete()
    }

    fun serverDisplayName(context: Context, tag: String): String? = runCatching {
        JSONObject(prefs(context).getString(KEY_LABELS, "{}")!!).optString(tag).takeIf { it.isNotBlank() }
    }.getOrNull()

    /** Remembers a server that carried real traffic; it goes first next time. */
    fun markWorking(context: Context, tag: String) {
        val preferences = prefs(context)
        val pool = storedPool(preferences.getString(KEY_POOL, null))
        val link = pool.firstOrNull { it.tag == tag }?.link ?: return
        val key = knownKey(context, physicalNetwork(context))
        val known = knownGood(preferences.getString(key, null))
        if (known.firstOrNull()?.link == link) return
        val updated = (listOf(link) + known.map { it.link }).distinct().take(8)
        // The shared list is the fallback for a network seen for the first time.
        preferences.edit().putString(key, JSONArray(updated).toString())
            .putString(KEY_KNOWN_GOOD, JSONArray(updated).toString()).apply()
    }

    /** Wi-Fi and each mobile operator remember their own working servers. */
    private fun knownKey(context: Context, network: Network?): String {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cellular = network != null &&
            manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        if (!cellular) return "${KEY_KNOWN_GOOD}_wifi"
        val telephony = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        return "${KEY_KNOWN_GOOD}_mobile_${telephony?.networkOperator.orEmpty()}"
    }

    private fun knownGood(raw: String?): List<ArtCore.Node> = runCatching {
        val array = JSONArray(raw ?: "[]")
        (0 until array.length()).mapNotNull { ArtCore.parseLink(array.getString(it)) }
    }.getOrDefault(emptyList())

    private fun storedPool(raw: String?): List<ArtCore.Node> = knownGood(raw)

    /**
     * First launch: builds a profile from cache or the bundled snapshot without
     * waiting for any download, so Connect is available within seconds.
     * Otherwise refreshes when stale or [force]d. [failed] servers go last.
     */
    suspend fun installOrRefresh(
        context: Context,
        force: Boolean = false,
        failed: Set<String> = emptySet(),
    ) = lock.withLock {
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val preferences = prefs(app)
            val existing = ProfileManager.list().firstOrNull { it.name == PROFILE_NAME }
            if (existing != null && Settings.selectedProfile != existing.id) {
                Settings.selectedProfile = existing.id
                Settings.rebuildServiceMode()
            }
            val current = preferences.getInt(KEY_REVISION, 0) == PROFILE_REVISION
            val fresh = System.currentTimeMillis() - preferences.getLong(KEY_UPDATED, 0L) < REFRESH_INTERVAL
            if (!force && existing != null && current && fresh) return@withContext

            // Never disturb a live tunnel from a passive (background) refresh.
            if (!force && existing != null && current && vpnActive(app)) return@withContext

            val network = physicalNetwork(app)
            val firstRun = existing == null || !current
            if (firstRun) {
                // Offline copy first: under a whitelist the list hosts may be unreachable.
                build(app, loadFeeds(app, network, download = false), network, failed, reload = force)
            }
            val downloaded = loadFeeds(app, network, download = true)
            build(app, downloaded, network, failed, reload = force)
            preferences.edit().putLong(KEY_UPDATED, System.currentTimeMillis()).apply()
        }
    }

    /** Applies a settings change using the current pool, without network access. */
    suspend fun setDirectRussian(context: Context, enabled: Boolean) = lock.withLock {
        withContext(Dispatchers.IO) {
            val preferences = prefs(context)
            preferences.edit().putBoolean(KEY_DIRECT_RU, enabled).apply()
            val pool = storedPool(preferences.getString(KEY_POOL, null))
            if (pool.isNotEmpty()) save(context.applicationContext, pool, reload = true)
        }
    }

    private suspend fun build(
        context: Context,
        feeds: List<ArtCore.Node>,
        network: Network?,
        failed: Set<String>,
        reload: Boolean,
    ) {
        val preferences = prefs(context)
        val known = knownGood(
            preferences.getString(knownKey(context, network), null)
                ?: preferences.getString(KEY_KNOWN_GOOD, null),
        )
        val nodes = ArtCore.dedupe(feeds + known)
        if (nodes.isEmpty()) {
            Log.w(TAG, "No servers in any feed, keeping the current profile")
            return
        }
        val rtt = probe(nodes, network)
        val pool = ArtCore.rank(nodes, rtt, known.map { it.tag }, failed, POOL_SIZE)
            // Nothing answered (no network yet): still produce a profile.
            .ifEmpty { nodes.take(POOL_SIZE) }
        Log.i(TAG, "Pool: ${pool.size} of ${nodes.size}, reachable=${rtt.values.count { it != null }}")
        save(context, pool, reload)
    }

    private suspend fun save(context: Context, candidates: List<ArtCore.Node>, reload: Boolean) {
        val preferences = prefs(context)
        val directRussian = isDirectRussian(context)
        var pool = candidates
        var config = ArtCore.buildConfig(pool, directRussian, pinnedTag(context))
        if (runCatching { Libbox.checkConfig(config) }.isFailure) {
            // One broken public entry must not disable the whole VPN.
            pool = pool.filter {
                runCatching { Libbox.checkConfig(ArtCore.buildConfig(listOf(it), directRussian)) }.isSuccess
            }
            require(pool.isNotEmpty()) { "Ни один сервер из списка не принят ядром" }
            config = ArtCore.buildConfig(pool, directRussian, pinnedTag(context))
            Libbox.checkConfig(config)
        }

        val labels = JSONObject()
        pool.forEach { labels.put(it.tag, it.label) }
        preferences.edit()
            .putString(KEY_LABELS, labels.toString())
            .putString(KEY_POOL, JSONArray(pool.map { it.link }).toString())
            .putInt(KEY_REVISION, PROFILE_REVISION)
            .apply()

        val existing = ProfileManager.list().firstOrNull { it.name == PROFILE_NAME }
        val target = existing ?: Profile(name = PROFILE_NAME, typed = TypedProfile())
        val file = File(File(context.filesDir, "configs").apply { mkdirs() }, "art-auto.json")
        val unchanged = existing != null && file.isFile && file.readText() == config
        if (unchanged) return
        file.writeText(config)
        target.typed.type = TypedProfile.Type.Local
        target.typed.remoteURL = ""
        target.typed.path = file.absolutePath
        if (existing == null) {
            target.userOrder = ProfileManager.nextOrder()
            ProfileManager.create(target, andSelect = true)
        } else {
            ProfileManager.update(target)
        }
        Settings.selectedProfile = target.id
        Settings.rebuildServiceMode()
        // Fails harmlessly when the service is not running.
        if (reload) runCatching { Libbox.newStandaloneCommandClient().serviceReload() }
    }

    @Suppress("DEPRECATION")
    private fun vpnActive(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        manager.allNetworks.any {
            manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }.getOrDefault(false)

    private fun physicalNetwork(context: Context): Network? {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        return runCatching {
            val usable: (Network) -> Boolean = { network ->
                manager.getNetworkCapabilities(network)?.let {
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                } == true
            }
            manager.activeNetwork?.takeIf(usable) ?: manager.allNetworks.firstOrNull(usable)
        }.getOrNull()
    }

    private suspend fun loadFeeds(context: Context, network: Network?, download: Boolean): List<ArtCore.Node> =
        coroutineScope {
            val cache = File(context.filesDir, "art-feeds").apply { mkdirs() }
            val own = customSource(context)
            val ownSources = if (own.startsWith("https://")) {
                listOf(ArtCore.Source("custom", 0, listOf(own)))
            } else {
                emptyList()
            }
            val ownNodes = listOfNotNull(ArtCore.parseLink(own)?.also { it.tier = 0 })
            ownNodes + (ArtCore.SOURCES + ownSources).map { source ->
                async(Dispatchers.IO) {
                    val cached = File(cache, "${source.id}.txt")
                    var body: String? = null
                    if (download) {
                        // A valid list may be empty or hold only unsupported servers. Its
                        // mirrors carry the same file, so do not try them all in that case.
                        val fetched = withTimeoutOrNull(9_000L) {
                            source.mirrors.firstNotNullOfOrNull { url ->
                                ensureActive()
                                runCatching { fetch(url, network) }.getOrNull()?.takeIf { text ->
                                    val start = text.trimStart()
                                    !start.startsWith("<") && (start.startsWith("#") || "://" in start ||
                                        ArtCore.parseFeed(text, source.tier).isNotEmpty())
                                }
                            }
                        }
                        // Only a usable list replaces the cached one.
                        body = fetched?.takeIf { ArtCore.parseFeed(it, source.tier).isNotEmpty() }
                        body?.let { cached.writeText(it) }
                    }
                    if (body == null && cached.isFile) body = cached.readText()
                    if (body == null) {
                        body = runCatching {
                            context.assets.open("art-seed/${source.id}.txt").use { readLimited(it) }
                        }.getOrNull()
                    }
                    body?.let { ArtCore.parseFeed(it, source.tier) }.orEmpty()
                }
            }.awaitAll().flatten()
        }

    private fun fetch(url: String, network: Network?): String {
        fun read(connection: HttpURLConnection): String = try {
            connection.connectTimeout = 3_000
            connection.readTimeout = 4_000
            connection.setRequestProperty("User-Agent", "ART-VPN-Android/1.0")
            require(connection.responseCode == 200) { "HTTP ${connection.responseCode}" }
            connection.inputStream.use { readLimited(it) }
        } finally {
            connection.disconnect()
        }
        // Binding to the physical network can be refused while a VPN is up.
        if (network != null) {
            runCatching { return read(network.openConnection(URL(url)) as HttpURLConnection) }
        }
        return read(URL(url).openConnection() as HttpURLConnection)
    }

    private fun readLimited(input: InputStream): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size() + count <= MAX_BODY) { "Feed too large" }
            output.write(buffer, 0, count)
        }
        return output.toString("UTF-8")
    }

    /**
     * Parallel TCP handshake with every server. Under mobile whitelists this
     * removes all blocked addresses in seconds; sing-box then checks real HTTPS.
     */
    private suspend fun probe(nodes: List<ArtCore.Node>, network: Network?): Map<String, Long?> {
        val result = ConcurrentHashMap<String, Long>()
        val gate = Semaphore(64)
        withTimeoutOrNull(9_000L) {
            coroutineScope {
                // Whitelist servers first, so they are measured even if time runs out.
                // Many links share one address: connect to each address only once.
                nodes.filter { it.tcp }.sortedBy { it.tier }.groupBy { it.host to it.port }.values.map { same ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            connectTime(same.first(), network)?.let { time ->
                                same.forEach { result[it.tag] = time }
                            }
                        }
                    }
                }.awaitAll()
            }
        }
        return nodes.associate { it.tag to result[it.tag] }
    }

    private fun connectTime(node: ArtCore.Node, network: Network?): Long? = runCatching {
        Socket().use { socket ->
            // Without binding, a running TUN would accept every handshake locally and
            // make dead servers look instant; if binding fails, report "unknown".
            checkNotNull(network).bindSocket(socket)
            val start = System.nanoTime()
            socket.connect(InetSocketAddress(node.host, node.port), 1_800)
            (System.nanoTime() - start) / 1_000_000
        }
    }.getOrNull()
}
