import io.nekohasekai.sfa.artvpn.ArtCore
import java.io.File

/** Usage: CoreTest <out-dir> <feed files...>. Writes configs for `sing-box check`. */
fun main(args: Array<String>) {
    val key = "mpo4BIcoWiMXAQGt5a8IJ4MFkPJQyLC50dO_bXzC7z0"
    val id = "06ec3898-f952-52a5-8547-51ae1e6f0a62"
    val good = ArtCore.parseLink("vless://$id@example.com:443?security=reality&pbk=$key&sid=ab&sni=a.com&flow=xtls-rprx-vision&type=tcp#%F0%9F%87%A9%F0%9F%87%AA x y")
    check(good != null && good.label.contains("Германия")) { "reality link with flag: ${good?.label}" }
    check(ArtCore.parseLink("vless://$id@example.com:443?security=reality&pbk=short&sni=a.com") == null) { "bad key accepted" }
    check(ArtCore.parseLink("vless://$id@example.com:443?security=reality&pbk=$key&sid=zz") == null) { "bad short id accepted" }
    val xhttp = ArtCore.parseLink(
        "vless://$id@x.example.com:443?security=reality&pbk=$key&sni=a.com&type=xhttp&mode=packet-up&path=%2Fp" +
            "&extra=%7B%22xPaddingBytes%22%3A%22200-600%22%2C%22xmux%22%3A%7B%22maxConcurrency%22%3A%2216-32%22%7D%7D",
    )
    check(xhttp != null && xhttp.outbound.getJSONObject("transport").getString("x_padding_bytes") == "200-600") { "xhttp rejected" }
    check(ArtCore.parseLink("vless://$id@example.com:443?security=tls&type=xhttp&mode=bad") == null) { "bad xhttp mode accepted" }
    check(ArtCore.parseLink("vless://$id@example.com:443?security=tls&type=kcp") == null) { "kcp accepted" }
    check(ArtCore.parseLink("vless://nope@example.com:443") == null) { "bad uuid accepted" }
    val same = ArtCore.parseLink("vless://$id@example.com:443?security=reality&pbk=$key&sid=ab&sni=a.com&flow=xtls-rprx-vision&type=tcp&fp=qq#other")
    check(same?.tag == good.tag) { "duplicate not detected" }
    val extra = listOf(
        "trojan://pass@t.example.com:443?sni=a.com&type=ws&path=%2Fa%25&host=a.com",
        "hysteria2://pass@h.example.com:443?sni=a.com&obfs=salamander&obfs-password=x",
        "vless://$id@[2001:db8::1]:443?security=tls&type=httpupgrade&host=a.com&path=/x",
        "vless://$id@g.example.com:443?security=tls&type=grpc&serviceName=s&alpn=h2",
    ).map { checkNotNull(ArtCore.parseLink(it)) { it } } + xhttp

    // Ranking: known-good first, unreachable dropped, whitelist before general, failed last.
    val pool = (1..5).map { ArtCore.parseLink("vless://$id@h$it.example.com:443?security=tls")!!.also { n -> n.tier = if (it < 4) 0 else 1 } }
    val rtt = mapOf(pool[0].tag to null, pool[1].tag to 300L, pool[2].tag to 100L, pool[3].tag to 10L, pool[4].tag to 500L)
    val ranked = ArtCore.rank(pool, rtt, listOf(pool[4].tag), setOf(pool[2].tag), 10).map { it.host.substringBefore('.') }
    check(ranked == listOf("h5", "h2", "h4", "h3")) { "ranking: $ranked" }

    val out = File(args[0]).apply { mkdirs() }
    val nodes = ArtCore.dedupe(args.drop(1).flatMap { ArtCore.parseFeed(File(it).readText(), 0) } + extra + good)
    println("parsed ${nodes.size} unique supported nodes")
    File(out, "all.json").writeText(ArtCore.buildConfig(nodes, true, nodes.first().tag))
    File(out, "plain.json").writeText(ArtCore.buildConfig(nodes.take(40), false))
    println("UNIT TESTS PASSED")
}
