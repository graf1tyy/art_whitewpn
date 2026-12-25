package io.nekohasekai.sfa.artvpn

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure logic of ART VPN: share-link parsing, candidate ranking and sing-box
 * config generation. No Android imports, so scripts/test-core.sh can run it on
 * a PC against the real sing-box binary.
 */
object ArtCore {
    const val AUTO_TAG = "art-auto"
    const val SELECT_TAG = "art-select"
    const val HEALTH_URL = "https://www.gstatic.com/generate_204"

    /** Feed lists. Tier 0 are whitelist-bypass lists, tier 1 are general ones. */
    class Source(val id: String, val tier: Int, val mirrors: List<String>)

    private fun github(owner: String, repo: String, path: String) = listOf(
        "https://raw.githubusercontent.com/$owner/$repo/main/$path",
        "https://cdn.jsdelivr.net/gh/$owner/$repo@main/$path",
    )

    private fun igareck(id: String, file: String) = Source(
        id, 0,
        github("igareck", "vpn-configs-for-russia", file) + listOf(
            "https://gitlab.com/igareck/vpn-configs-for-russia/-/raw/main/$file",
            "https://codeberg.org/igareck/vpn-configs-for-russia/raw/branch/main/$file",
        ),
    )

    private fun zieng(id: String, file: String) = Source(
        id, 0,
        github("zieng2", "wl", file) + "https://codeberg.org/zieng2/wl/raw/branch/main/$file",
    )

    val SOURCES = listOf(
        igareck("wl-mobile", "Vless-Reality-White-Lists-Rus-Mobile.txt"),
        igareck("wl-cidr-checked", "WHITE-CIDR-RU-checked.txt"),
        igareck("wl-cidr", "WHITE-CIDR-RU-all.txt"),
        igareck("wl-sni", "WHITE-SNI-RU-all.txt"),
        zieng("wl-universal", "vless_universal.txt"),
        zieng("wl-lite", "vless_lite.txt"),
        Source("wl-rjsxrd", 0, github("whoahaow", "rjsxrd", "githubmirror/bypass/bypass-1.txt")),
        Source("ru-sni", 1, github("kort0881", "vpn-vless-configs-russia", "data/githubmirror/ru-sni/vless.txt")),
        Source("collector", 1, github("mehrtat", "vless-collector", "vless.txt")),
    )

    class Node(
        val tag: String,
        val link: String,
        val host: String,
        val port: Int,
        /** false for QUIC protocols, where a TCP connect proves nothing. */
        val tcp: Boolean,
        val outbound: JSONObject,
        val label: String,
        var tier: Int = 1,
    )

    private val uuidPattern =
        Regex("(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val hostPattern = Regex("^[A-Za-z0-9._-]{1,253}$|^[0-9A-Fa-f:]{2,45}$")
    private val shortIdPattern = Regex("^([0-9a-fA-F]{2}){0,8}$")
    private val linkPattern = Regex("""(?i)\b(?:vless|trojan|hysteria2|hy2)://[^\s"'<>]+""")
    private val fingerprints = setOf(
        "chrome", "firefox", "edge", "safari", "360", "qq", "ios", "android", "random", "randomized",
    )

    fun parseFeed(body: String, tier: Int): List<Node> {
        var text = body
        if (!text.contains("://")) {
            text = base64(text)?.let { String(it, Charsets.UTF_8) } ?: body
        }
        return linkPattern.findAll(text.replace("&amp;", "&"))
            .mapNotNull { parseLink(it.value) }
            .onEach { it.tier = tier }
            .toList()
    }

    /** Returns null for anything the bundled sing-box core cannot run. */
    fun parseLink(raw: String): Node? = runCatching { parseUnsafe(raw.trim()) }.getOrNull()

    private fun parseUnsafe(link: String): Node? {
        val scheme = link.substringBefore("://").lowercase()
        // java.net.URI rejects spaces, emoji and similar in the remark, so cut it off first.
        val remark = link.substringAfter('#', "")
        val main = link.substringBefore('#')
        val rest = main.substringAfter("://")
        val authority = rest.substringBefore('?').substringBefore('/')
        val params = rest.substringAfter('?', "").split('&').filter { it.isNotBlank() }.associate {
            decode(it.substringBefore('=')) to decode(it.substringAfter('=', ""))
        }
        val user = decode(authority.substringBeforeLast('@', ""))
        val address = authority.substringAfterLast('@')
        val host = address.substringBeforeLast(':').removePrefix("[").removeSuffix("]")
        val port = address.substringAfterLast(':').toInt()
        if (user.isBlank() || port !in 1..65535 || !hostPattern.matches(host)) return null

        val outbound = JSONObject().put("server", host).put("server_port", port)
        val security = params["security"].orEmpty().lowercase()
        var transport = params["type"].orEmpty().lowercase()
        if (transport == "raw" || transport == "tcp" || transport == "none") transport = ""

        when (scheme) {
            "vless" -> {
                if (!uuidPattern.matches(user)) return null
                if (params["encryption"].orEmpty() !in setOf("", "none")) return null
                if (security !in setOf("", "none", "tls", "reality")) return null
                var flow = params["flow"].orEmpty()
                if (flow == "xtls-rprx-vision-udp443") flow = "xtls-rprx-vision"
                if (flow == "none") flow = ""
                if (flow.isNotEmpty()) {
                    if (flow != "xtls-rprx-vision" || transport != "") return null
                    if (security != "tls" && security != "reality") return null
                    outbound.put("flow", flow)
                }
                outbound.put("type", "vless").put("uuid", user).put("packet_encoding", "xudp")
                if (security == "tls" || security == "reality") {
                    outbound.put("tls", tls(params, host, security == "reality") ?: return null)
                }
            }
            "trojan" -> {
                if (security !in setOf("", "tls", "reality")) return null
                outbound.put("type", "trojan").put("password", user)
                outbound.put("tls", tls(params, host, security == "reality") ?: return null)
            }
            "hysteria2", "hy2" -> {
                transport = ""
                outbound.put("type", "hysteria2").put("password", user)
                val tls = JSONObject().put("enabled", true)
                    .put("server_name", params["sni"]?.takeIf { it.isNotBlank() } ?: host)
                if (params["insecure"] == "1") tls.put("insecure", true)
                outbound.put("tls", tls)
                val obfs = params["obfs"].orEmpty()
                if (obfs.isNotEmpty()) {
                    if (obfs != "salamander") return null
                    outbound.put(
                        "obfs",
                        JSONObject().put("type", obfs).put("password", params["obfs-password"] ?: return null),
                    )
                }
            }
            else -> return null
        }

        val path = params["path"]?.takeIf { it.isNotBlank() }?.filterNot { it.isISOControl() } ?: "/"
        val safePath = URI(null, null, if (path.startsWith("/")) path else "/$path", null).rawPath
        val hostHeader = params["host"]?.takeIf { it.isNotBlank() }
        when (transport) {
            "" -> Unit
            "ws", "httpupgrade" -> {
                val value = JSONObject().put("type", transport).put("path", safePath)
                if (hostHeader != null) {
                    if (transport == "ws") value.put("headers", JSONObject().put("Host", hostHeader))
                    else value.put("host", hostHeader)
                }
                outbound.put("transport", value)
            }
            "grpc" -> {
                val value = JSONObject().put("type", "grpc")
                (params["serviceName"] ?: params["service_name"])?.takeIf { it.isNotBlank() }
                    ?.let { value.put("service_name", it) }
                outbound.put("transport", value)
            }
            "http", "h2" -> {
                val value = JSONObject().put("type", "http").put("path", safePath)
                if (hostHeader != null) value.put("host", JSONArray().put(hostHeader))
                outbound.put("transport", value)
            }
            "xhttp", "splithttp" -> outbound.put("transport", xhttp(params) ?: return null)
            // kcp, quic: not supported.
            else -> return null
        }

        // Over HTTP/3 the server listens on UDP only, so a TCP connect proves nothing.
        val quic = scheme == "hysteria2" || scheme == "hy2" ||
            (transport == "xhttp" && params["alpn"]?.trim() == "h3")

        // The identity ignores the remark, so one server from two lists is one node.
        val identity = listOf(scheme, user, host.lowercase(), port.toString()) +
            params.toSortedMap().filterKeys { it != "fp" && it != "spx" }.map { "${it.key}=${it.value}" }
        val tag = "art-" + sha256(identity.joinToString("\u001f")).take(16)
        outbound.put("tag", tag)
        return Node(tag, link, host, port, !quic, outbound, label(remark, host))
    }

    /**
     * The xhttp transport of sing-box-extended. Share links carry Xray's camelCase
     * settings as JSON in "extra"; returns null for anything that cannot be mapped.
     */
    private fun xhttp(params: Map<String, String>): JSONObject? {
        val mode = params["mode"]?.takeIf { it.isNotBlank() } ?: "auto"
        if (mode !in setOf("auto", "packet-up", "stream-up", "stream-one")) return null
        val path = params["path"]?.takeIf { it.isNotBlank() }?.filterNot { it.isISOControl() } ?: "/"
        val value = JSONObject().put("type", "xhttp").put("mode", mode)
            .put("path", if (path.startsWith("/")) path else "/$path")
            // The core refuses a config without padding; this is Xray's default.
            .put("x_padding_bytes", "100-1000")
        params["host"]?.takeIf { it.isNotBlank() }?.let { value.put("host", it) }

        val extra = params["extra"]?.takeIf { it.isNotBlank() }?.let { JSONObject(it) } ?: return value
        // A separate download server is not supported here.
        if (extra.has("downloadSettings")) return null
        range(extra.opt("xPaddingBytes"))?.let { value.put("x_padding_bytes", it) }
        range(extra.opt("scMaxEachPostBytes"))?.let { value.put("sc_max_each_post_bytes", it) }
        range(extra.opt("scMinPostsIntervalMs"))?.let { value.put("sc_min_posts_interval_ms", it) }
        if (extra.optBoolean("noGRPCHeader")) value.put("no_grpc_header", true)
        if (extra.optBoolean("xPaddingObfsMode")) {
            value.put("x_padding_obfs_mode", true)
            listOf(
                "xPaddingKey" to "x_padding_key", "xPaddingHeader" to "x_padding_header",
                "xPaddingPlacement" to "x_padding_placement", "xPaddingMethod" to "x_padding_method",
            ).forEach { (from, to) -> extra.optString(from).takeIf { it.isNotBlank() }?.let { value.put(to, it) } }
        }
        listOf(
            "uplinkHTTPMethod" to "uplink_http_method", "sessionPlacement" to "session_placement",
            "sessionKey" to "session_key", "seqPlacement" to "seq_placement", "seqKey" to "seq_key",
            "uplinkDataPlacement" to "uplink_data_placement", "uplinkDataKey" to "uplink_data_key",
        ).forEach { (from, to) -> extra.optString(from).takeIf { it.isNotBlank() }?.let { value.put(to, it) } }
        extra.optJSONObject("headers")?.let { headers ->
            val clean = JSONObject()
            headers.keys().forEach { key ->
                val name = key.toString()
                if (!name.equals("host", ignoreCase = true)) clean.put(name, headers.getString(name))
            }
            value.put("headers", clean)
        }
        extra.optJSONObject("xmux")?.let { xmux ->
            val mapped = JSONObject()
            listOf(
                "maxConcurrency" to "max_concurrency", "maxConnections" to "max_connections",
                "cMaxReuseTimes" to "c_max_reuse_times", "hMaxRequestTimes" to "h_max_request_times",
                "hMaxReusableSecs" to "h_max_reusable_secs",
            ).forEach { (from, to) -> range(xmux.opt(from))?.let { mapped.put(to, it) } }
            xmux.optLong("hKeepAlivePeriod").takeIf { it != 0L }?.let { mapped.put("h_keep_alive_period", it) }
            value.put("xmux", mapped)
        }
        return value
    }

    /** "100-1000" or a single number; anything else is ignored so the default applies. */
    private fun range(value: Any?): String? {
        val text = value?.toString()?.trim() ?: return null
        val parts = text.split("-").map { it.toLongOrNull() ?: return null }
        if (parts.size > 2 || parts.last() <= 0 || parts.first() > parts.last()) return null
        return text
    }

    private fun tls(params: Map<String, String>, host: String, reality: Boolean): JSONObject? {
        val tls = JSONObject().put("enabled", true)
        val sni = params["sni"]?.takeIf { it.isNotBlank() } ?: params["peer"]?.takeIf { it.isNotBlank() }
        tls.put("server_name", sni ?: params["host"]?.takeIf { it.isNotBlank() } ?: host)
        var fingerprint = params["fp"].orEmpty().lowercase()
        if (fingerprint !in fingerprints) fingerprint = "chrome"
        tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", fingerprint))
        params["alpn"]?.split(",")?.map(String::trim)?.filter(String::isNotBlank)
            ?.takeIf { it.isNotEmpty() }?.let { tls.put("alpn", JSONArray(it)) }
        if (reality) {
            // A malformed key makes sing-box reject the whole config, so check it here.
            val key = params["pbk"] ?: return null
            if (base64(key)?.size != 32) return null
            val shortId = params["sid"].orEmpty()
            if (!shortIdPattern.matches(shortId)) return null
            tls.put("reality", JSONObject().put("enabled", true).put("public_key", key).put("short_id", shortId))
        } else if (params["allowInsecure"] == "1" || params["insecure"] == "1") {
            tls.put("insecure", true)
        }
        return tls
    }

    /** "🇩🇪 Германия" when the remark carries a flag, otherwise the server address. */
    private fun label(remark: String, host: String): String {
        val text = runCatching { decode(remark) }.getOrDefault(remark)
        var i = 0
        while (i < text.length) {
            val first = text.codePointAt(i)
            val next = i + Character.charCount(first)
            if (next < text.length) {
                val second = text.codePointAt(next)
                val x = first - 0x1F1E6
                val y = second - 0x1F1E6
                if (x in 0..25 && y in 0..25) {
                    val code = "${'A' + x}${'A' + y}"
                    val flag = text.substring(i, next + Character.charCount(second))
                    return "$flag ${countryName(code)} · ${host.take(24)}"
                }
            }
            i = next
        }
        return host.take(40)
    }

    fun countryName(code: String): String =
        Locale("", code).getDisplayCountry(Locale("ru")).ifBlank { code }

    fun dedupe(nodes: List<Node>): List<Node> = nodes.sortedBy { it.tier }.distinctBy { it.tag }

    /**
     * Orders candidates: servers that worked before, then reachable whitelist
     * servers, then reachable general ones; faster TCP handshake first.
     * [rtt] maps tag to milliseconds, null meaning unreachable.
     */
    fun rank(
        nodes: List<Node>,
        rtt: Map<String, Long?>,
        knownGood: List<String>,
        failed: Set<String>,
        limit: Int,
    ): List<Node> {
        val probed = rtt.values.any { it != null }
        val perHost = HashMap<String, Int>()
        return nodes
            .filter { !probed || !it.tcp || rtt[it.tag] != null || it.tag in knownGood }
            .sortedBy { node ->
                val good = knownGood.indexOf(node.tag)
                when {
                    node.tag in failed -> 1_000_000L + node.tier
                    good >= 0 -> -10_000L + good
                    else -> node.tier * 700L + (rtt[node.tag] ?: 900L)
                }
            }
            .filter {
                val count = (perHost[it.host] ?: 0) + 1
                perHost[it.host] = count
                count <= 2
            }
            .take(limit)
    }

    private val directSuffixes = listOf(
        "ru", "su", "xn--p1ai", "vk.com", "vk.me", "userapi.com", "vkuseraudio.net", "vkuservideo.net",
        "yandex.net", "yandex.com", "yastatic.net",
    )

    fun buildConfig(nodes: List<Node>, directRussian: Boolean, pinned: String? = null): String {
        require(nodes.isNotEmpty()) { "empty server pool" }
        val tags = JSONArray(nodes.map { it.tag })
        val outbounds = JSONArray()
        nodes.forEach { node ->
            outbounds.put(JSONObject(node.outbound.toString()).put("domain_resolver", "local"))
        }
        outbounds.put(
            JSONObject().put("type", "urltest").put("tag", AUTO_TAG).put("outbounds", tags)
                // Sticky: another server must be 3 s faster to take over, so in practice
                // the choice changes only when the current one fails. Then old connections
                // are cut so apps reconnect at once.
                .put("url", HEALTH_URL).put("interval", "3m").put("tolerance", 3000)
                .put("interrupt_exist_connections", true),
        )
        val choices = JSONArray().put(AUTO_TAG)
        nodes.forEach { choices.put(it.tag) }
        outbounds.put(
            JSONObject().put("type", "selector").put("tag", SELECT_TAG).put("outbounds", choices)
                .put("default", pinned?.takeIf { p -> nodes.any { it.tag == p } } ?: AUTO_TAG)
                .put("interrupt_exist_connections", false),
        )
        outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))

        // DNS: apps' queries go through the tunnel (no leak to the ISP). Only the
        // VPN server names, and Russian domains when routed directly, use the system resolver.
        val dns = JSONObject()
            .put(
                "servers",
                JSONArray()
                    .put(JSONObject().put("type", "https").put("tag", "remote").put("server", "1.1.1.1").put("detour", SELECT_TAG))
                    .put(JSONObject().put("type", "local").put("tag", "local")),
            )
            .put("final", "remote")
            .put("strategy", "ipv4_only")

        val rules = JSONArray()
            .put(JSONObject().put("action", "sniff"))
            .put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
            .put(JSONObject().put("ip_is_private", true).put("outbound", "direct"))
            // IPv6 is captured by the TUN and refused, so it cannot bypass the VPN.
            .put(JSONObject().put("ip_version", 6).put("action", "reject"))
        if (directRussian) {
            dns.put(
                "rules",
                JSONArray().put(JSONObject().put("domain_suffix", JSONArray(directSuffixes)).put("server", "local")),
            )
            rules.put(JSONObject().put("domain_suffix", JSONArray(directSuffixes)).put("outbound", "direct"))
        }
        // QUIC over VLESS is slow and unreliable; refusing it makes apps use TCP at once.
        rules.put(JSONObject().put("network", "udp").put("port", 443).put("action", "reject"))

        return JSONObject()
            .put("log", JSONObject().put("level", "warn").put("timestamp", true))
            .put("dns", dns)
            .put(
                "inbounds",
                JSONArray().put(
                    JSONObject().put("type", "tun").put("tag", "tun-in")
                        .put("address", JSONArray().put("172.19.0.1/30").put("fdfe:dcba:9876::1/126"))
                        .put("mtu", 1400).put("auto_route", true).put("strict_route", true),
                ),
            )
            .put("outbounds", outbounds)
            .put(
                "route",
                JSONObject().put("auto_detect_interface", true).put("default_domain_resolver", "local")
                    .put("rules", rules).put("final", SELECT_TAG),
            )
            .toString()
    }

    /** java.util.Base64 needs Android 8; this accepts both alphabets on any version. */
    private fun base64(value: String): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        var bits = 0
        var count = 0
        for (c in value) {
            val v = when (c) {
                in 'A'..'Z' -> c - 'A'
                in 'a'..'z' -> c - 'a' + 26
                in '0'..'9' -> c - '0' + 52
                '+', '-' -> 62
                '/', '_' -> 63
                '=', '\n', '\r', ' ' -> continue
                else -> return null
            }
            bits = (bits shl 6) or v
            count += 6
            if (count >= 8) {
                count -= 8
                out.write(bits shr count and 0xFF)
            }
        }
        return out.toByteArray()
    }

    private fun decode(value: String): String =
        URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}
