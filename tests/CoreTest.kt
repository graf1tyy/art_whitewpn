import io.nekohasekai.sfa.artvpn.ArtCore
import org.json.JSONObject
import java.io.File

/** Usage: CoreTest <out-dir> <feed files...>. Writes configs for `sing-box check`. */
fun main(args: Array<String>) {
    val key = "mpo4BIcoWiMXAQGt5a8IJ4MFkPJQyLC50dO_bXzC7z0"
    val id = "06ec3898-f952-52a5-8547-51ae1e6f0a62"
    val good = ArtCore.parseLink("vless://$id@example.com:443?security=reality&pbk=$key&sid=ab&sni=a.com&flow=xtls-rprx-vision&type=tcp#%F0%9F%87%A9%F0%9F%87%AA x y")
    check(good != null && good.label.contains("Германия")) { "reality link with flag: ${good?.label}" }
    check(ArtCore.parseLink("vless://$id@example.com:443?security=reality&pbk=short&sni=a.com") == null) { "bad key accepted" }
    check(ArtCore.parseLink("vless://$id@example.com:443?security=reality&pbk=$key&sid=zz") == null) { "bad short id accepted" }
    check(ArtCore.parseLink("vless://$id@example.com:443?security=tls&type=xhttp") == null) { "xhttp accepted" }
    check(ArtCore.parseLink("vless://nope@example.com:443") == null) { "bad uuid accepted" }
    val same = ArtCore.parseLink("vless://$id@example.com:443?security=reality&pbk=$key&sid=ab&sni=a.com&flow=xtls-rprx-vision&type=tcp&fp=qq#other")
    check(same?.tag == good.tag) { "duplicate not detected" }
    val extra = listOf(
        "trojan://pass@t.example.com:443?sni=a.com&type=ws&path=%2Fa%25&host=a.com",
        "hysteria2://pass@h.example.com:443?sni=a.com&obfs=salamander&obfs-password=x",
        "vless://$id@[2001:db8::1]:443?security=tls&type=httpupgrade&host=a.com&path=/x",
        "vless://$id@g.example.com:443?security=tls&type=grpc&serviceName=s&alpn=h2",
    ).map { checkNotNull(ArtCore.parseLink(it)) { it } }

    // Ranking: known-good first, unreachable dropped, whitelist before general, failed last.
    val pool = (1..5).map { ArtCore.parseLink("vless://$id@h$it.example.com:443?security=tls")!!.also { n -> n.tier = if (it < 4) 0 else 1 } }
    val rtt = mapOf(pool[0].tag to null, pool[1].tag to 300L, pool[2].tag to 100L, pool[3].tag to 10L, pool[4].tag to 500L)
    val ranked = ArtCore.rank(pool, rtt, listOf(pool[4].tag), setOf(pool[2].tag), 10).map { it.host.substringBefore('.') }
    check(ranked == listOf("h5", "h2", "h4", "h3")) { "ranking: $ranked" }

    // A shared CDN endpoint is probed once, then its result is applied to both profiles.
    val sharedTcp = checkNotNull(ArtCore.parseLink("vless://$id@shared.example.com:443?security=tls"))
    val sharedWs = checkNotNull(ArtCore.parseLink("vless://$id@shared.example.com:443?security=tls&type=ws&path=/edge"))
    val sharedQuic = checkNotNull(ArtCore.parseLink("hysteria2://pass@shared.example.com:443?sni=shared.example.com"))
    sharedTcp.tier = 1
    sharedWs.tier = 0
    sharedQuic.tier = 0
    val sharedTargets = ArtCore.probeTargets(listOf(sharedTcp, sharedWs, sharedQuic))
    check(sharedTargets.size == 1) { "same host:port should be one TCP probe: ${sharedTargets.size}" }
    check(sharedTargets.single().tags.toSet() == setOf(sharedTcp.tag, sharedWs.tag)) {
        "one endpoint must fan its result out to all TCP profile tags"
    }
    check(sharedTargets.single().tier == 0) { "shared endpoint must keep its highest priority tier" }

    // Large feeds are bounded; tier-0 endpoints survive the cap ahead of general servers.
    val manyCandidates = (1..300).map { index ->
        checkNotNull(ArtCore.parseLink("vless://$id@seed$index.example.com:443?security=tls")).also {
            it.tier = if (index > 280) 0 else 1
        }
    }
    val boundedTargets = ArtCore.probeTargets(manyCandidates)
    check(boundedTargets.size == ArtCore.PROBE_TARGET_LIMIT) { "probe cap: ${boundedTargets.size}" }
    check(boundedTargets.take(20).all { it.tier == 0 }) { "tier-0 probe targets were not prioritized" }
    check(boundedTargets.count { it.tier == 0 } == 20) { "unexpected tier-0 target count" }
    val probeWaves =
        (ArtCore.PROBE_TARGET_LIMIT + ArtCore.PROBE_PARALLELISM - 1) / ArtCore.PROBE_PARALLELISM
    check(probeWaves.toLong() * ArtCore.PROBE_CONNECT_TIMEOUT_MS < ArtCore.PROBE_TIMEOUT_MS) {
        "nominal endpoint probe budget exceeds wall-clock timeout"
    }

    // Even when a large new list has reachable entries, previously working nodes remain first.
    val knownTags = manyCandidates.take(8).map { it.tag }
    val reachableNewTag = manyCandidates[20].tag
    val guardedRank = ArtCore.rank(
        manyCandidates,
        mapOf(reachableNewTag to 35L),
        knownTags,
        emptySet(),
        40,
    )
    check(guardedRank.take(8).map { it.tag } == knownTags) {
        "new feed displaced a known-good server: ${guardedRank.take(8).map { it.tag }}"
    }

    // DoH stays pinned to its IP while TLS hostname verification remains enabled.
    val config = JSONObject(ArtCore.buildConfig(nodes = listOf(good), directRussian = true))
    val remoteDns = config.getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
    val remoteDnsTls = remoteDns.getJSONObject("tls")
    check(remoteDns.getString("server") == "1.1.1.1") { "Cloudflare DoH bootstrap IP changed" }
    check(remoteDnsTls.optBoolean("enabled")) { "Cloudflare DoH TLS must remain enabled" }
    check(remoteDnsTls.optString("server_name") == ArtCore.REMOTE_DNS_SERVER_NAME) {
        "Cloudflare DoH certificate hostname is not configured"
    }
    check(!remoteDnsTls.optBoolean("insecure")) { "Cloudflare DoH TLS verification must not be disabled" }

    val out = File(args[0]).apply { mkdirs() }
    val nodes = ArtCore.dedupe(args.drop(1).flatMap { ArtCore.parseFeed(File(it).readText(), 0) } + extra + good)
    println("parsed ${nodes.size} unique supported nodes")
    File(out, "all.json").writeText(ArtCore.buildConfig(nodes, true, nodes.first().tag))
    File(out, "plain.json").writeText(ArtCore.buildConfig(nodes.take(40), false))
    println("UNIT TESTS PASSED")
}
