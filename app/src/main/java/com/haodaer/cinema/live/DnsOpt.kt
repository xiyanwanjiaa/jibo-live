package com.haodaer.cinema.live
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * 内置 DNS 优化：国内公共 DoH 优选（阿里 AliDNS / 腾讯 DNSPod），
 * 解析缓存 10 分钟，失败自动换一家重试，再失败回落系统解析。
 * 作用面明说：应用侧请求（清单更新/节目单/测速/预连接）走优选解析与缓存；
 * MPV 内核用系统解析器，预解析上下台域名热缓存、测速排序间接提速，
 * 不改写线路地址（改 IP 会破 TLS 与虚拟主机）。
 */
object DnsOpt {
    @Volatile var enabled = true
    @Volatile var lastMs: Long = -1
    @Volatile var lastProvider: String = "-"
    @Volatile var cacheHits = 0
    private data class Entry(val addrs: List<InetAddress>, val at: Long)
    private val cache = ConcurrentHashMap<String, Entry>()
    private val providers = listOf(
        "阿里DNS" to "https://dns.alidns.com/resolve?name=%s&type=A",
        "腾讯DNS" to "https://doh.pub/dns-query?name=%s&type=A")
    @Volatile private var providerIdx = 0

    fun cacheSize() = cache.size

    /** 同步解析（后台线程调用）。 */
    fun resolve(host: String): List<InetAddress> {
        if (host.isBlank() || host.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+")))
            return runCatching { listOf(InetAddress.getByName(host)) }.getOrDefault(emptyList())
        cache[host]?.let { if (System.currentTimeMillis() - it.at < 600_000) { cacheHits++; return it.addrs } }
        if (enabled) {
            for (tryIdx in providers.indices) {
                val (name, tpl) = providers[(providerIdx + tryIdx) % providers.size]
                val t0 = System.currentTimeMillis()
                try {
                    val conn = URL(tpl.format(host)).openConnection() as HttpURLConnection
                    conn.connectTimeout = 3000; conn.readTimeout = 3000
                    conn.setRequestProperty("Accept", "application/dns-json")
                    val text = conn.inputStream.bufferedReader().readText(); conn.disconnect()
                    val ans = JSONObject(text).optJSONArray("Answer")
                    val addrs = mutableListOf<InetAddress>()
                    if (ans != null) for (i in 0 until ans.length()) {
                        val o = ans.getJSONObject(i)
                        if (o.optInt("type") == 1) runCatching {
                            addrs.add(InetAddress.getByAddress(host,
                                o.getString("data").split(".").map { it.toInt().toByte() }.toByteArray()))
                        }
                    }
                    if (addrs.isNotEmpty()) {
                        lastMs = System.currentTimeMillis() - t0; lastProvider = name
                        providerIdx = (providerIdx + tryIdx) % providers.size
                        cache[host] = Entry(addrs, System.currentTimeMillis())
                        return addrs
                    }
                } catch (e: Exception) { /* 换下一家重试 */ }
            }
        }
        val t0 = System.currentTimeMillis()
        val sys = runCatching { InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList())
        if (sys.isNotEmpty()) { lastMs = System.currentTimeMillis() - t0; lastProvider = "系统DNS"
            cache[host] = Entry(sys, System.currentTimeMillis()) }
        return sys
    }

    fun prefetchUrl(url: String) {
        if (!enabled) return
        runCatching { URL(url).host?.let { resolve(it) } }
    }
    fun stats(): String =
        if (lastMs < 0) "DNS 未解析" else "DNS $lastProvider ${lastMs}ms 缓存${cacheSize()}条 命中$cacheHits"
}
