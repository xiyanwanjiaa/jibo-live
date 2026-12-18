package com.haodaer.cinema.live

import android.content.Context
import android.os.Bundle
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.Image
import androidx.compose.animation.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.BitmapFactory
import android.content.Intent
import android.net.Uri
import android.net.TrafficStats
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.DefaultLoadControl
import com.haodaer.cinema.mpv.MpvBridge
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*

data class Channel(val name: String, val group: String, val tvgId: String, val urls: MutableList<String>, var alive: Boolean = true, var line: Int = 0) {
    val normName: String by lazy { normalizeName(name) } // 缓存，UI每帧别重复跑正则(ANR/jank)
    val cat: String by lazy { categoryOf(this) }
}
data class Prog(val title: String, val start: Long, val stop: Long)

object Store {
    fun prefs(c: Context) = c.getSharedPreferences("jibo_live", Context.MODE_PRIVATE)
    fun log(c: Context, msg: String) {
        val t = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date())
        val old = prefs(c).getString("maint_log", "") ?: ""
        prefs(c).edit().putString("maint_log", ("$t $msg\n" + old).take(16000)).apply()
    }
    fun saveChannels(c: Context, chs: List<Channel>, src: String) {
        val arr = JSONArray()
        chs.forEach { ch -> arr.put(JSONObject().put("n", ch.name).put("g", ch.group).put("id", ch.tvgId).put("u", JSONArray(ch.urls)).put("a", ch.alive)) }
        prefs(c).edit().putString("channels", arr.toString()).putString("channels_src", src)
            .putLong("channels_at", System.currentTimeMillis()).apply()
    }
    fun loadChannels(c: Context): List<Channel> {
        val s = prefs(c).getString("channels", null) ?: return emptyList()
        return try {
            val arr = JSONArray(s); (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i); val u = o.getJSONArray("u")
                Channel(o.getString("n"), o.optString("g"), o.optString("id"),
                    (0 until u.length()).map { u.getString(it) }.toMutableList(), o.optBoolean("a", true))
            }
        } catch (e: Exception) { emptyList() }
    }
}

val CATEGORIES = listOf("全部","收藏","央视","卫视","地方","港澳台","影视轮播","其他")
/** 排序：央视在前，其后卫视/地方/港澳台/影视轮播/其他；同类按台号数字排。 */
/** 线路运营商归属：按域名/分组关键词标注，认不出标「通用」。 */
fun carrierOf(url: String, group: String = ""): String {
    val t = (url + " " + group).lowercase()
    return when {
        listOf("chinamobile","cmcc","migu","移动").any { it in t } -> "移动"
        listOf("chinaunicom","unicom","联通").any { it in t } -> "联通"
        listOf("chinatelecom","telecom","189","电信").any { it in t } -> "电信"
        else -> "通用"
    }
}
fun lineFailKey(ch: Channel, url: String) = "fail_" + normalizeName(ch.name) + "_" + url.hashCode()
/** 同网线路优先排序（手动记住的线路仍由 applyPreferredLine 覆盖）。 */
fun sortLinesByCarrier(chs: List<Channel>, pref: String) {
    if (pref == "自动" || pref.isBlank()) return
    chs.forEach { ch -> val cur = ch.urls.getOrNull(ch.line)
        ch.urls.sortByDescending { carrierOf(it, ch.group) == pref }
        ch.line = ch.urls.indexOf(cur).coerceAtLeast(0) }
}
fun sortChannels(chs: List<Channel>): List<Channel> {
    val rank = mapOf("央视" to 0, "卫视" to 1, "地方" to 2, "港澳台" to 3, "影视轮播" to 4, "其他" to 5)
    return chs.sortedWith(compareBy({ rank[it.cat] ?: 9 },
        { Regex("\\d+").find(it.name)?.value?.toIntOrNull() ?: 999 }, { it.name }))
}
/** 源分类归一：远程全表 group 字段映射，认不出的归其他。 */
private val CAT_HK = arrayOf("港澳台","香港","澳门","台湾","凤凰","TVB","翡翠","明珠")
private val CAT_MOVIE = arrayOf("影视","电影","轮播","剧场","影院")
private val CAT_LOCAL = arrayOf("地方","省","市","县")
fun categoryOf(ch: Channel): String {
    val g = ch.group; val n = ch.name
    return when {
        CAT_HK.any { it in g || it in n } -> "港澳台"
        CAT_MOVIE.any { it in g || it in n } -> "影视轮播"
        "央视" in g || n.startsWith("CCTV") || n.startsWith("CETV") || "央视" in n -> "央视"
        "卫视" in g || n.endsWith("卫视") -> "卫视"
        CAT_LOCAL.any { it in g } -> "地方"
        else -> "其他"
    }
}
/** 线路可信度排序：官方/台方域名在前，聚合数字端口(易错台)在后。 */
fun lineScore(u: String): Int { val l = u.lowercase(); return when {
    // 国内运营商/官方域名优先(国内链路快)，境外/聚合慢线靠后
    listOf("cctv","cztv","mgtv","cnr.cn","gdtv","jstv","hunan","sdtv","btime","xjtvs","nmtv",
        "chinamobile","cmvideo","unicom","chinatelecom","189.cn","10086","migu","bestv","wasu","cibn","gitv","iqiyi","youku").any { it in l } -> 0
    "metvbox" in l || ":7788/" in l || ":1234/" in l ||
        listOf(".akamaized.net","cloudfront","googlevideo",".tw/",".hk/","akamai").any { it in l } -> 2
    else -> 1 } }
fun normalizeName(n: String): String {
    val t = n.lowercase().replace(Regex("[\\s\\-_]"), "").replace("高清", "").replace("hd", "").replace("频道", "")
    // CCTV-6/CCTV6电影/CCTV-6电影频道 归一同一台，多上游线路才合得上（CCTV5+单独保留）
    Regex("cctv(\\d+)(\\+)?").find(t)?.let { return "cctv" + it.groupValues[1] + it.groupValues[2] }
    return t
}

/** 解析 m3u / txt，同名频道合并为多线路（去重合并）。 */
fun parsePlaylist(text: String): Pair<List<Channel>, String> {
    var epg = ""
    val map = LinkedHashMap<String, Channel>()
    fun add(name: String, group: String, id: String, url: String) {
        if (name.isBlank() || !url.startsWith("http")) return
        val key = normalizeName(name)
        val ch = map.getOrPut(key) { Channel(name.trim(), group, id, mutableListOf()) }
        if (url !in ch.urls && ch.urls.size < 10) ch.urls.add(url) // 每频道最多10线路，多上游补足保底5条+
    }
    var name = ""; var group = ""; var id = ""
    val reEpg = Regex("x-tvg-url=\"([^\"]+)\""); val reGroup = Regex("group-title=\"([^\"]*)\""); val reId = Regex("tvg-id=\"([^\"]*)\"")
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        when {
            line.startsWith("#EXTM3U") -> reEpg.find(line)?.let { epg = it.groupValues[1].split(",").first() }
            line.startsWith("#EXTINF") -> {
                name = line.substringAfterLast(",").trim()
                group = reGroup.find(line)?.groupValues?.get(1) ?: ""
                id = reId.find(line)?.groupValues?.get(1) ?: ""
            }
            line.startsWith("http") -> line.split(",","#").map { it.trim() }.filter { it.startsWith("http") }
                .forEach { add(name, group, id, it) } // 同频道多线路逐行/逗号分隔都收，name 不清直到下一 EXTINF
            line.contains(",http") -> { val p = line.split(",", limit = 2); add(p[0], group, "", p[1].trim()) }
            line.endsWith(",#genre#") -> group = line.removeSuffix(",#genre#")
        }
    }
    map.values.forEach { ch -> ch.urls.sortBy { lineScore(it) * 2 + if ('[' in it) 1 else 0 } } // 可信线路+IPv4优先，聚合易错台靠后
    return map.values.toList() to epg
}

suspend fun fetchText(url: String, timeoutMs: Int = 8000): String? = withContext(Dispatchers.IO) {
    try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs; conn.readTimeout = timeoutMs
        conn.setRequestProperty("User-Agent", LIVE_UA)
        if (conn.responseCode !in 200..299) null
        else conn.inputStream.bufferedReader().use { it.readText().take(8_000_000) }
    } catch (e: Exception) { null }
}

/** 线路测速：GET读首32KB计时(TTFB+首包)，失败返回极大值。并行竞速选最快备用线路。 */
suspend fun probeLineMs(url: String): Long = withContext(Dispatchers.IO) {
    val t0 = System.currentTimeMillis()
    try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 3000; conn.readTimeout = 3000; conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", LIVE_UA); conn.instanceFollowRedirects = true
        if (conn.responseCode !in 200..399) { conn.disconnect(); return@withContext Long.MAX_VALUE }
        val buf = ByteArray(32768); var got = 0
        conn.inputStream.use { ins -> while (got < 32768) { val n = ins.read(buf, got, 32768 - got); if (n < 0) break; got += n } }
        conn.disconnect()
        if (got == 0) Long.MAX_VALUE else System.currentTimeMillis() - t0
    } catch (e: Exception) { Long.MAX_VALUE }
}
data class ProbeResult(val url: String, val dnsMs: Long, val connMs: Long, val ttfbMs: Long, val totalMs: Long, val ok: Boolean)
/** 分段竞速探针：DNS/连接/首字节/首包(32KB) 分别计时，谁先出数据谁赢。 */
suspend fun probeDetail(url: String): ProbeResult = withContext(Dispatchers.IO) {
    val t0 = System.currentTimeMillis(); var dnsMs = -1L; var connMs = -1L; var ttfbMs = -1L
    try {
        val host = URL(url).host ?: ""
        DnsOpt.resolve(host); dnsMs = System.currentTimeMillis() - t0
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 2500; conn.readTimeout = 2500; conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", LIVE_UA); conn.instanceFollowRedirects = true
        conn.connect(); connMs = System.currentTimeMillis() - t0
        val code = conn.responseCode; ttfbMs = System.currentTimeMillis() - t0
        if (code !in 200..399) { conn.disconnect(); return@withContext ProbeResult(url, dnsMs, connMs, ttfbMs, Long.MAX_VALUE, false) }
        val buf = ByteArray(32768); var got = 0
        conn.inputStream.use { ins -> while (got < 32768) { val n = ins.read(buf, got, 32768 - got); if (n < 0) break; got += n } }
        conn.disconnect()
        ProbeResult(url, dnsMs, connMs, ttfbMs, if (got == 0) Long.MAX_VALUE else System.currentTimeMillis() - t0, got > 0)
    } catch (e: Exception) { ProbeResult(url, dnsMs, connMs, ttfbMs, Long.MAX_VALUE, false) }
}
/** 预连接：提前热DNS/TCP，换台时省握手。只连不读全流。 */
suspend fun preconnect(url: String) = withContext(Dispatchers.IO) {
    DnsOpt.prefetchUrl(url) // 预解析域名热缓存
    try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 3000; conn.readTimeout = 3000; conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", LIVE_UA); conn.instanceFollowRedirects = true
        conn.responseCode; conn.disconnect()
    } catch (e: Exception) { }
}

/** 测活：只把能响应的线路排前面，绝不标记频道失效（Range被拒/403会误杀，旧版病因之一）。 */
suspend fun healthCheck(chs: List<Channel>, ctx: Context) = withContext(Dispatchers.IO) {
    val sem = kotlinx.coroutines.sync.Semaphore(6)
    var responding = 0
    chs.map { ch -> async {
        sem.acquire()
        try {
            val good = mutableListOf<String>(); val rest = mutableListOf<String>()
            for (u in ch.urls.take(4)) { // 只测前4条，少抢播放带宽
                var ok = false
                try {
                    val conn = URL(u).openConnection() as HttpURLConnection
                    conn.connectTimeout = 4000; conn.readTimeout = 4000; conn.requestMethod = "GET"
                    conn.setRequestProperty("User-Agent", LIVE_UA); conn.instanceFollowRedirects = true
                    if (conn.responseCode in 200..399) ok = true
                    conn.disconnect()
                } catch (e: Exception) { }
                if (ok) good.add(u) else rest.add(u)
            }
            if (good.isNotEmpty()) { synchronized(ch) { val curUrl = ch.urls.getOrNull(ch.line); val tail = ch.urls.drop(4); ch.urls.clear(); ch.urls.addAll(good + rest + tail); ch.line = ch.urls.indexOf(curUrl).coerceAtLeast(0); ch.alive = true }; responding++ }
        } finally { sem.release() }
    } }.awaitAll()
    Store.log(ctx, "测活完成：共${chs.size}台，${responding}台有线路响应（失效不标记，播放时自动切线路）")
}

/** XMLTV 解析：手动扫描不用DOTALL正则(12MB上回溯卡死主线程的元凶之一)，且只在后台线程跑。 */
fun parseEpg(xml: String): Map<String, List<Prog>> {
    val fmt = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
    val out = mutableMapOf<String, MutableList<Prog>>()
    val alias = mutableMapOf<String, String>()
    var i = 0
    while (true) { // <channel id=".."><display-name>..</display-name>
        val c = xml.indexOf("<channel id=\"", i); if (c < 0) break
        val idEnd = xml.indexOf('"', c + 13); if (idEnd < 0) break
        val id = xml.substring(c + 13, idEnd)
        val dn = xml.indexOf("<display-name", idEnd); val close = xml.indexOf("</channel>", idEnd)
        if (dn >= 0 && (close < 0 || dn < close)) {
            val gt = xml.indexOf('>', dn); val lt = if (gt >= 0) xml.indexOf('<', gt) else -1
            if (gt >= 0 && lt > gt) alias[normalizeName(xml.substring(gt + 1, lt))] = id
        }
        i = idEnd + 1
    }
    val aliasById = alias.entries.groupBy({ it.value }, { it.key })
    fun attr(tag: String, key: String): String? {
        val k = tag.indexOf(key + "=\""); if (k < 0) return null
        val v0 = k + key.length + 2; val v1 = tag.indexOf('"', v0)
        return if (v1 > v0) tag.substring(v0, v1) else null
    }
    i = 0
    while (true) {
        val p = xml.indexOf("<programme ", i); if (p < 0) break
        val tagEnd = xml.indexOf('>', p); if (tagEnd < 0) break
        val tag = xml.substring(p, tagEnd)
        val startA = attr(tag, "start"); val stopA = attr(tag, "stop"); val chan = attr(tag, "channel")
        val t0 = xml.indexOf("<title", tagEnd); val pEnd = xml.indexOf("</programme>", tagEnd)
        if (startA != null && stopA != null && chan != null && t0 >= 0 && (pEnd < 0 || t0 < pEnd)) {
            val gt = xml.indexOf('>', t0); val lt = if (gt >= 0) xml.indexOf('<', gt) else -1
            if (gt >= 0 && lt > gt) try {
                val st = fmt.parse(startA.take(14) + " +0800")?.time
                val en = fmt.parse(stopA.take(14) + " +0800")?.time
                if (st != null && en != null) {
                    val prog = Prog(xml.substring(gt + 1, lt), st, en)
                    out.getOrPut(chan) { mutableListOf() }.add(prog)
                    out.getOrPut(normalizeName(chan)) { mutableListOf() }.add(prog)
                    aliasById[chan]?.forEach { out.getOrPut(it) { mutableListOf() }.add(prog) }
                }
            } catch (ex: Exception) { }
        }
        i = if (pEnd > tagEnd) pEnd + 12 else tagEnd + 1
    }
    return out
}

const val LIVE_UA = "Mozilla/5.0 (Linux; Android 10; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

// 臻彩三档（复用极播定版参数）：通用/动漫/真人，直播默认真人档
data class EnhTier(val label: String, val vibrance: String, val scurve: String, val cas: String)
val ENH_TIERS = listOf(EnhTier("通用","0.22","0.05","0.5"), EnhTier("动漫","0.30","0.05","0.65"), EnhTier("真人","0.15","0.08","0.45"))

fun enhanceShaderPaths(ctx: Context, tier: Int): List<String> {
    val names = listOf("Jibo_Enhance_Color.glsl", "Jibo_Enhance_CAS.glsl")
    val dir = File(ctx.filesDir, "enhance_t$tier"); if (!dir.exists()) dir.mkdirs()
    val t = ENH_TIERS[tier.coerceIn(0,2)]
    return names.map { name ->
        var text = ctx.assets.open("enhance/$name").bufferedReader().use { it.readText() }
        if (tier != 0) text = if (name.contains("Color"))
            text.replace("#define VIBRANCE 0.22", "#define VIBRANCE ${t.vibrance}").replace("#define SCURVE_S 0.05", "#define SCURVE_S ${t.scurve}")
        else text.replace("#define SHARPENING 0.5", "#define SHARPENING ${t.cas}")
        File(dir, name).apply { writeText(text) }.absolutePath
    }
}

/** MPV 内核（复用极播自编 libmpv + JNI 桥，包名保持 com.haodaer.cinema.mpv）。 */
class MpvController(private val ctx: Context, val onLoaded: () -> Unit, val onError: (String) -> Unit, val onInitFail: (String) -> Unit) {
    private var bridge: MpvBridge? = null
    @Volatile private var ready = false
    @Volatile private var pending: String? = null
    @Volatile var enhanceOn = true; @Volatile var tier = 2; @Volatile var interp = false
    private val main = Handler(Looper.getMainLooper())
    // 所有MPV JNI调用走专用单线程：loadfile/属性读写在内核忙/网络卡时可能阻塞，
    // 绝不许堵主线程(ANR)。UI只发令不等结果。
    private val cmd = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "mpv-live-cmd") }
    @Volatile private var cachedRes: Pair<Int,Int>? = null
    @Volatile private var resAskedAt = 0L
    fun attach(surface: Surface) {
        if (bridge != null) { cmd.execute { try { bridge?.attachSurface(surface) } catch (e: Throwable) {} }; return }
        Thread({
            try {
                System.loadLibrary("mpv"); System.loadLibrary("jibompv")
                val b = MpvBridge()
                b.onEvent = { ev ->
                    when {
                        ev == "event|file-loaded" -> main.post { onLoaded() }
                        ev.startsWith("event|end-file|") -> {
                            val err = Regex("error=(-?\\d+)").find(ev)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                            if (err != 0) main.post { onError("MPV end-file error=$err") }
                        }
                    }
                }
                b.create(); bridge = b
                listOf("terminal" to "no", "msg-level" to "all=warn", "vo" to "gpu", "force-window" to "no",
                    "gpu-context" to "android", "ao" to "audiotrack,opensles", "hwdec" to "auto",
                    "keep-open" to "yes", "pause" to "no", "osd-level" to "0",
                    "input-default-bindings" to "no", "input-vo-keyboard" to "no",
                    // 低延迟起播：首帧优先不等缓存攒满(cache-pause-initial=no)，预读4秒够抗抖又不拖起播
                    "demuxer-max-bytes" to "16MiB", "demuxer-max-back-bytes" to "4MiB",
                    "cache" to "yes", "cache-secs" to "4", "cache-pause" to "no", "cache-pause-initial" to "no",
                    "demuxer-readahead-secs" to "4", "demuxer-hysteresis-secs" to "1",
                    "stream-buffer-size" to "512KiB", "video-latency-hacks" to "yes",
                    "demuxer-lavf-analyzeduration" to "0.5", "demuxer-lavf-probesize" to "262144",
                    "user-agent" to LIVE_UA, "network-timeout" to "5", "tls-verify" to "no",
                    // 音频：FFmpeg软解全格式(AAC/MP3/MP2/AC3/EAC3/DTS)，audiotrack输出；
                    // 低延迟缓冲+下混归一(5.1转立体声不爆音)+音画同步以音频时钟为准
                    "audio-buffer" to "0.2", "audio-pitch-correction" to "yes",
                    "audio-normalize-downmix" to "yes", "audio-channels" to "auto-safe",
                    "ad-lavc-threads" to "2", "volume" to "100", "volume-max" to "100",
                    // 性能：直播源多为1080p，4K电视上默认spline36放大+臻彩双着色器吃GPU；
                    // 缩放降bilinear(臻彩锐化补回观感)，关sigmoid/temporal-dither减负，丢帧保同步
                    "scale" to "bilinear", "cscale" to "bilinear", "dscale" to "bilinear",
                    "sigmoid-upscaling" to "no", "temporal-dither" to "no",
                    "correct-downscaling" to "no", "framedrop" to "vo"
                ).forEach { (k, v) -> b.setOption(k, v) }
                try { b.setOption("log-file", File(ctx.filesDir, "mpv-live.log").absolutePath) } catch (e: Throwable) {}
                b.attachSurface(surface)
                val r = b.init()
                if (r < 0) { main.post { onInitFail("MPV初始化失败 r=$r") }; return@Thread }
                ready = true; applySettings()
                Store.log(ctx, "MPV内核已启动（臻彩${if (enhanceOn) ENH_TIERS[tier].label else "关"}）")
                pending?.let { val u = it; pending = null; cmd.execute { try { b.loadFile(u) } catch (e: Throwable) {} } }
            } catch (t: Throwable) {
                Store.log(ctx, "MPV内核启动失败，切Exo兜底：${t.javaClass.simpleName} ${t.message}")
                main.post { onInitFail(t.message ?: "MPV启动失败") }
            }
        }, "mpv-live-init").start()
    }
    fun detach() { cmd.execute { try { bridge?.detachSurface() } catch (e: Throwable) {} } }
    fun play(url: String) { val b = bridge; if (ready && b != null) cmd.execute { try { b.loadFile(url) } catch (e: Throwable) {} } else pending = url }
    fun stop() { cmd.execute { try { bridge?.command("stop") } catch (e: Throwable) {} } }
    /** 非阻塞：返回缓存值，后台最多1秒刷一次真值。主线程永不等JNI。 */
    fun resolution(): Pair<Int,Int>? {
        val now = System.currentTimeMillis()
        if (ready && now - resAskedAt > 1000) { resAskedAt = now
            cmd.execute { val b = bridge; if (b != null && ready) try {
                val w = b.getPropertyDouble("video-params/w").toInt(); val h = b.getPropertyDouble("video-params/h").toInt()
                cachedRes = if (w > 0 && h > 0) w to h else null
            } catch (e: Throwable) { cachedRes = null } } }
        return cachedRes
    }
    @Volatile private var cachedAudio: String? = null
    @Volatile private var cachedStats: String? = null
    /** 非阻塞读音频格式/帧率/丢帧（诊断用），后台最多1秒刷一次。 */
    fun audioAndStats(): Pair<String?,String?> {
        val now = System.currentTimeMillis()
        if (ready && now - resAskedAt > 1000) { /* 与resolution共用节流由调用方保证 */ }
        if (ready) cmd.execute { val b = bridge; if (b != null && ready) try {
            val codec = b.getPropertyString("audio-codec-name") ?: "?"
            val ch = b.getPropertyString("audio-params/channel-count") ?: "?"
            val sr = b.getPropertyDouble("audio-params/samplerate").toInt()
            cachedAudio = "$codec ${ch}声道 ${if (sr>0) "${sr}Hz" else ""}".trim()
            val fps = b.getPropertyDouble("container-fps")
            val drop = b.getPropertyDouble("frame-drop-count").toInt()
            val ddrop = b.getPropertyDouble("decoder-frame-drop-count").toInt()
            cachedStats = "源帧率${if (fps>0) "%.0f".format(fps) else "?"}fps 丢帧$drop 解码丢帧$ddrop"
        } catch (e: Throwable) {} }
        return cachedAudio to cachedStats
    }
    fun applySettings() { cmd.execute { applySettingsSync() } }
    private fun applySettingsSync() {
        val b = bridge ?: return; if (!ready) return
        try {
            if (enhanceOn) {
                b.setPropertyString("deband", "yes"); b.setPropertyString("deband-iterations", "1"); b.setPropertyString("deband-grain", "4")
                b.setPropertyString("glsl-shaders", enhanceShaderPaths(ctx, tier).joinToString(":"))
            } else { b.setPropertyString("deband", "no"); b.setPropertyString("glsl-shaders", "") }
            if (interp) { b.setPropertyString("video-sync", "display-resample"); b.setPropertyString("tscale", "oversample"); b.setPropertyString("interpolation", "yes") }
            else { b.setPropertyString("interpolation", "no"); b.setPropertyString("video-sync", "audio") }
        } catch (e: Throwable) { Store.log(ctx, "臻彩/补帧设置失败：${e.message}") }
    }
    fun release() { ready = false; val b = bridge; bridge = null
        Thread({ try { b?.destroy() } catch (e: Throwable) {} }, "mpv-live-release").start() } // destroy会join内核线程，不堵主线程
}

class MainActivity : ComponentActivity() {
    var keyHandler: ((Int) -> Boolean)? = null
    var longKeyHandler: ((Int) -> Boolean)? = null
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (event?.repeatCount == 0) event.startTracking()
        return if (keyHandler?.invoke(keyCode) == true) true else super.onKeyDown(keyCode, event)
    }
    override fun onKeyLongPress(keyCode: Int, event: KeyEvent?): Boolean =
        if (longKeyHandler?.invoke(keyCode) == true) true else super.onKeyLongPress(keyCode, event)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { LiveApp({ h -> keyHandler = h }, { h -> longKeyHandler = h }) }
    }
}

@Composable
fun LiveApp(registerKeys: (((Int) -> Boolean)) -> Unit, registerLongKeys: (((Int) -> Boolean)) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var channels by remember { mutableStateOf<List<Channel>>(emptyList()) }
    var index by remember { mutableStateOf(0) }
    var showList by remember { mutableStateOf(false) }
    var showDiag by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showFeedback by remember { mutableStateOf(false) }
    var updateTick2 by remember { mutableStateOf(0) }
    var kernel by remember { mutableStateOf(Store.prefs(ctx).getString("kernel", "mpv") ?: "mpv") } // 默认MPV
    var enhOn by remember { mutableStateOf(Store.prefs(ctx).getBoolean("enh_on", true)) } // 臻彩默认开
    var enhTier by remember { mutableStateOf(
        // 新装默认真人档；老配置一次性迁移到真人并明说，之后用户自选尊重不强改
        if (!Store.prefs(ctx).getBoolean("enh_tier_v2", false)) {
            Store.prefs(ctx).edit().putInt("enh_tier", 2).putBoolean("enh_tier_v2", true).apply()
            Store.log(ctx, "臻彩默认档已迁移为真人档（直播默认），可在设置改")
            2
        } else Store.prefs(ctx).getInt("enh_tier", 2)) }
    var interp by remember { mutableStateOf(Store.prefs(ctx).getBoolean("interp", false)) } // 补帧默认关
    var playToken by remember { mutableStateOf(0) }
    var playStartedAt = 0L
    var rankedUrls: List<String> = emptyList()
    val triedUrls = mutableSetOf<String>()
    var bufferCount = 0; var bufferMsTotal = 0L
    var loadedToken by remember { mutableStateOf(-1) }
    var failStreak by remember { mutableStateOf(0) }
    var updateTick by remember { mutableStateOf(0) }
    var banner by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var digitBuf by remember { mutableStateOf("") }
    var epg by remember { mutableStateOf<Map<String, List<Prog>>>(emptyMap()) }
    var catIndex by remember { mutableStateOf(CATEGORIES.indexOf("央视")) } // 频道表默认打开央视分类
    var pickingStartup by remember { mutableStateOf(false) }
    var startupMode by remember { mutableStateOf(Store.prefs(ctx).getString("startup_mode", "last") ?: "last") }
    var startupChannel by remember { mutableStateOf(Store.prefs(ctx).getString("startup_channel", "") ?: "") }
    var bootAuto by remember { mutableStateOf(Store.prefs(ctx).getBoolean("boot_autostart", false)) } // 开机自启动默认关
    var exitArmedAt by remember { mutableStateOf(0L) }
    var showSpeed by remember { mutableStateOf(Store.prefs(ctx).getBoolean("show_speed", true)) }
    var showRes by remember { mutableStateOf(Store.prefs(ctx).getBoolean("show_res", true)) }
    var dnsOpt by remember { mutableStateOf(Store.prefs(ctx).getBoolean("dns_opt", true)) } // DNS优化默认开
    var carrierPref by remember { mutableStateOf(Store.prefs(ctx).getString("carrier_pref", "自动") ?: "自动") }
    val detectedCarrier = remember {
        val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
        val n = (tm?.simOperatorName ?: "") + (tm?.networkOperatorName ?: "")
        when { "移动" in n -> "移动"; "联通" in n -> "联通"; "电信" in n -> "电信"; else -> "未识别" } }
    var speedMBs by remember { mutableStateOf(0.0) }
    var resolution by remember { mutableStateOf("") }
    var prevResolution by remember { mutableStateOf("") }
    val favs = remember { mutableStateListOf<String>().apply { addAll(Store.prefs(ctx).getStringSet("favs", emptySet()) ?: emptySet()) } }
    val xiaoji = remember { try { ctx.assets.open("loading_chibi.webp").use { BitmapFactory.decodeStream(it) }?.asImageBitmap() } catch (e: Exception) { null } }
    val player = remember {
        val http = DefaultHttpDataSource.Factory().setUserAgent(LIVE_UA).setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(5000).setReadTimeoutMs(5000)
        // 低延迟：攒0.5秒就出画(默认2.5秒)，上限10秒抗抖
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(2000, 10000, 500, 1000).build()
        ExoPlayer.Builder(ctx).setLoadControl(loadControl).setMediaSourceFactory(DefaultMediaSourceFactory(ctx).setDataSourceFactory(http)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(1))).build()
    }
    DisposableEffect(Unit) { onDispose { player.release() } }

    var switchHolder: () -> Unit = {}
    var playHolder: (Int) -> Unit = {}
    var loadedHook: () -> Unit = {}
    val mpv = remember { MpvController(ctx,
        onLoaded = { loadedHook() },
        onError = { msg -> Store.log(ctx, msg); error = "这个台暂时放不出来，正在换线路…"; switchHolder() },
        onInitFail = { msg ->
            if (kernel == "mpv") { kernel = "exo"; Store.prefs(ctx).edit().putString("kernel", "exo").apply()
                banner = "MPV内核起不来，已切Exo兜底"; playHolder(index) }
        }) }
    fun visible(): List<Channel> {
        val cat = CATEGORIES[catIndex]
        val base = when (cat) { "全部" -> channels; "收藏" -> channels.filter { it.name in favs }
            else -> channels.filter { it.cat == cat } }
        return base.sortedByDescending { it.name in favs } // 收藏台排最前
    }
    loadedHook = { if (loadedToken != playToken) { loadedToken = playToken; failStreak = 0; error = ""
            val ch = visible().getOrNull(index); val url = ch?.urls?.getOrNull(ch.line)
            if (ch != null && url != null) {
                Store.prefs(ctx).edit().putString("line_" + normalizeName(ch.name), url)
                    .putLong("goodat_" + normalizeName(ch.name), System.currentTimeMillis())
                    .putInt(lineFailKey(ch, url), 0).apply()
                val (au, st) = mpv.audioAndStats()
                Store.log(ctx, "${ch.name} 首帧 ${System.currentTimeMillis() - playStartedAt}ms 音频${au ?: "未知"} ${st ?: ""} 缓冲累计${bufferCount}次/${bufferMsTotal}ms")
            } } }
    fun catCount(cat: String) = when (cat) { "全部" -> channels.size; "收藏" -> channels.count { it.name in favs }
        else -> channels.count { it.cat == cat } }
    fun toggleFav(ch: Channel) {
        if (ch.name in favs) favs.remove(ch.name) else favs.add(ch.name)
        Store.prefs(ctx).edit().putStringSet("favs", favs.toSet()).apply() // 按台名记，清单更新不丢
        banner = if (ch.name in favs) "已收藏 ${ch.name}" else "已取消收藏 ${ch.name}"
    }
    fun applyPreferredLine(ch: Channel) {
        val pref = Store.prefs(ctx).getString("line_" + normalizeName(ch.name), null)
        val i = ch.urls.indexOf(pref); if (i >= 0) ch.line = i
    }
    fun blacklistCurrentLine() {
        val ch = visible().getOrNull(index) ?: return
        val bad = ch.urls.getOrNull(ch.line) ?: return
        val set = (Store.prefs(ctx).getStringSet("bad_lines", emptySet()) ?: emptySet()).toMutableSet()
        set.add(normalizeName(ch.name) + "|" + bad)
        Store.prefs(ctx).edit().putStringSet("bad_lines", set).apply()
        ch.urls.remove(bad); ch.line = 0
        Store.log(ctx, "${ch.name} 线路错台已拉黑：$bad")
        banner = "已拉黑错台线路，换下一条"
        if (ch.urls.isEmpty()) playHolder(index + 1) else playHolder(index)
    }
    fun applyBlacklist(chs: List<Channel>) {
        val set = Store.prefs(ctx).getStringSet("bad_lines", emptySet()) ?: return
        chs.forEach { ch -> ch.urls.removeAll { normalizeName(ch.name) + "|" + it in set } }
    }
    fun switchLine(delta: Int) {
        val ch = visible().getOrNull(index) ?: return
        if (ch.urls.size <= 1) { banner = "${ch.name} 只有1条线路"; return }
        prevResolution = resolution
        ch.line = ((ch.line + delta) % ch.urls.size + ch.urls.size) % ch.urls.size
        Store.prefs(ctx).edit().putString("line_" + normalizeName(ch.name), ch.urls[ch.line]).apply() // 手动优先记住好用线路
        banner = "${ch.name} 线路${ch.line + 1}/${ch.urls.size}（${carrierOf(ch.urls[ch.line], ch.group)}）" + if (prevResolution.isNotEmpty()) "（上一条 $prevResolution）" else ""
        playHolder(index)
    }
    fun demoteSlow(ch: Channel, url: String, reason: String) {
        val k = lineFailKey(ch, url)
        val n = Store.prefs(ctx).getInt(k, 0) + 1
        Store.prefs(ctx).edit().putInt(k, n).apply()
        Store.log(ctx, "${ch.name} 切线原因：$reason（该线累计失败$n 次${if (n >= 3) "，已降权到队尾" else ""}）")
        if (n >= 3) synchronized(ch) { ch.urls.remove(url); ch.urls.add(url) }
    }
    fun startUrl(ch: Channel, url: String) {
        ch.line = ch.urls.indexOf(url).coerceAtLeast(0)
        triedUrls.add(url); playStartedAt = System.currentTimeMillis(); resolution = ""
        if (kernel == "mpv") { player.stop(); mpv.play(url) }
        else {
            mpv.stop()
            val item = MediaItem.Builder().setUri(url).apply {
                if (url.contains(".m3u8") || !Regex("\\.(ts|mp4|flv|mkv)(\\?|$)").containsMatchIn(url))
                    setMimeType(MimeTypes.APPLICATION_M3U8)
            }.build()
            player.setMediaItem(item); player.prepare(); player.play()
        }
    }
    fun playAt(i: Int, announce: Boolean = true) {
        val list = visible(); if (list.isEmpty()) return
        val idx = ((i % list.size) + list.size) % list.size
        index = idx; error = ""
        val ch = list[idx]; applyPreferredLine(ch)
        Store.prefs(ctx).edit().putString("last_channel", ch.name).apply()
        playToken++; val token = playToken; triedUrls.clear()
        val remembered = Store.prefs(ctx).getString("line_" + normalizeName(ch.name), null)
        val goodAt = Store.prefs(ctx).getLong("goodat_" + normalizeName(ch.name), 0)
        if (announce) banner = "${idx + 1}  ${ch.name}  线路竞速中…"
        if (remembered != null && remembered in ch.urls && System.currentTimeMillis() - goodAt < 86_400_000L) {
            // 好线路记忆跨启动：24小时内成功过的直接起播不等竞速，竞速只在后台排名次
            rankedUrls = listOf(remembered) + ch.urls.filter { it != remembered }
            startUrl(ch, remembered)
            Store.log(ctx, "${ch.name} 好线路记忆直达起播（${carrierOf(remembered, ch.group)}）")
        }
        // 起播前并行竞速全部线路：谁先出数据用谁，不等排序逐条试
        scope.launch(Dispatchers.IO) {
            val results = java.util.Collections.synchronizedList(mutableListOf<ProbeResult>())
            val jobs = ch.urls.map { u -> async { val r = probeDetail(u); results.add(r); r } }
            var winner: ProbeResult? = null
            val raceStart = System.currentTimeMillis()
            while (System.currentTimeMillis() - raceStart < 1500 && winner == null) {
                winner = results.filter { it.ok }.minByOrNull { it.totalMs }
                if (winner == null) delay(30)
            }
            val all = jobs.awaitAll()
            val ranked = all.sortedBy { it.totalMs }
            Store.log(ctx, "${ch.name} 线路竞速成绩：" + ranked.joinToString("；") { r ->
                val li = ch.urls.indexOf(r.url) + 1
                "线$li(${carrierOf(r.url, ch.group)}) DNS${r.dnsMs} 连接${r.connMs} 首字节${r.ttfbMs} 首包${if (r.ok) r.totalMs.toString() + "ms" else "失败"}" })
            ranked.filter { !it.ok }.forEach { demoteSlow(ch, it.url, "竞速无数据") }
            withContext(Dispatchers.Main) {
                if (token != playToken) return@withContext
                rankedUrls = ranked.filter { it.ok }.map { it.url } + ranked.filter { !it.ok }.map { it.url }
                val w = winner ?: ranked.firstOrNull { it.ok }
                if (loadedToken != token && w != null && w.url !in triedUrls) {
                    Store.log(ctx, "${ch.name} 竞速胜者线${ch.urls.indexOf(w.url) + 1}（${w.totalMs}ms）起播")
                    startUrl(ch, w.url)
                    banner = "${idx + 1}  ${ch.name}  线路${ch.line + 1}/${ch.urls.size}（${carrierOf(w.url, ch.group)}）"
                } else if (triedUrls.isEmpty()) {
                    val u = ch.urls[ch.line.coerceIn(0, ch.urls.size - 1)]
                    Store.log(ctx, "${ch.name} 竞速无胜者，兜底线${ch.line + 1}起播")
                    startUrl(ch, u)
                }
            }
            list.getOrNull((idx + 1) % list.size)?.urls?.firstOrNull()?.let { preconnect(it) }
            list.getOrNull((idx - 1 + list.size) % list.size)?.urls?.firstOrNull()?.let { preconnect(it) }
        }
    }
    fun switchLineOrNext() {
        if (loadedToken == playToken) return
        failStreak++
        val list = visible(); val ch = list.getOrNull(index) ?: return
        val cur = ch.urls.getOrNull(ch.line)
        if (cur != null) demoteSlow(ch, cur, "首帧超时/播放失败")
        if (failStreak > 24) { error = "多条线路都放不出来，检查网络后按上下键重试"; banner = error; failStreak = 0; return }
        val next = rankedUrls.firstOrNull { it !in triedUrls } ?: ch.urls.firstOrNull { it !in triedUrls }
        if (next != null) { playToken++; Store.log(ctx, "${ch.name} 切竞速下一名线${ch.urls.indexOf(next) + 1}"); startUrl(ch, next) }
        else { Store.log(ctx, "${ch.name} 全部线路失效，跳下一台"); banner = "${ch.name} 暂时看不了，已跳下一台"; playAt(index + 1) }
    }
    switchHolder = { switchLineOrNext() }; playHolder = { playAt(it) }
    DisposableEffect(Unit) { onDispose { mpv.release() } }
    LaunchedEffect(Unit) { UpdateCheck.checkAtStartup(ctx); DnsOpt.enabled = dnsOpt } // 静默查更新，不弹窗不红点
    LaunchedEffect(enhOn, enhTier, interp) { mpv.enhanceOn = enhOn; mpv.tier = enhTier; mpv.interp = interp; mpv.applySettings() }
    DisposableEffect(player) {
        val l = object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) { error = "这个台暂时放不出来，正在换线路…"; switchLineOrNext() }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) { loadedToken = playToken; failStreak = 0; error = "" }
            }
        }; player.addListener(l); onDispose { player.removeListener(l) }
    }
    // 首帧超时1.5秒切竞速下一名，不等缓冲半天
    LaunchedEffect(playToken) {
        if (playToken > 0) { val t = playToken; val t0 = System.currentTimeMillis()
            delay(1500)
            if (loadedToken != t && playToken == t) {
                bufferCount++; bufferMsTotal += System.currentTimeMillis() - t0
                error = "这条线路太慢，正在换快线路…"; switchLineOrNext() } }
    }
    LaunchedEffect(banner) { if (banner.isNotEmpty()) { delay(3500); banner = "" } }
    LaunchedEffect(Unit) { // 网速(MB/s)+实际分辨率，1秒一刷
        var lastRx = TrafficStats.getTotalRxBytes(); var lastT = System.currentTimeMillis()
        while (true) { delay(1000)
            val rx = TrafficStats.getTotalRxBytes(); val now = System.currentTimeMillis()
            if (rx >= 0 && lastRx >= 0 && now > lastT) speedMBs = (rx - lastRx) * 1000.0 / (now - lastT) / 1_000_000.0
            lastRx = rx; lastT = now
            val r = if (kernel == "mpv") mpv.resolution()
                else player.videoSize.let { if (it.width > 0 && it.height > 0) it.width to it.height else null }
            resolution = r?.let { "${it.second}p (${it.first}×${it.second})" } ?: ""
        }
    }
    LaunchedEffect(digitBuf) {
        if (digitBuf.isNotEmpty()) { delay(1600); digitBuf.toIntOrNull()?.let { playAt(it - 1) }; digitBuf = "" }
    }

    // 首启：缓存→内置默认→远程更新→测活→EPG，全自动，老人零维护
    LaunchedEffect(updateTick) {
        // 清单载入/解析/存取全在IO线程，主线程只接结果播台(ANR修复)
        val (chs, src) = withContext(Dispatchers.IO) {
            var c = Store.loadChannels(ctx)
            var s0 = Store.prefs(ctx).getString("channels_src", "") ?: ""
            if (c.isEmpty()) {
                val text = ctx.assets.open("default_sources.m3u").bufferedReader().readText()
                c = parsePlaylist(text).first; s0 = "内置默认清单"
                Store.saveChannels(ctx, c, s0); Store.log(ctx, "首启载入内置默认清单 ${c.size} 台")
            }
            applyBlacklist(c); c to s0
        }
        channels = sortChannels(chs); sortLinesByCarrier(channels, if (carrierPref == "自动") detectedCarrier else carrierPref)
        val target = if (startupMode == "fixed" && startupChannel.isNotBlank()) startupChannel
            else Store.prefs(ctx).getString("last_channel", null)
        // 逻辑默认央视：首次启动/无记录默认 CCTV-1；记录台不在清单也落回央视第一台
        val targetCh = channels.firstOrNull { it.name == target }
            ?: channels.firstOrNull { normalizeName(it.name) == "cctv1" }
            ?: channels.firstOrNull { it.cat == "央视" } ?: channels.firstOrNull()
        if (startupMode == "fixed" && targetCh?.name != startupChannel)
            banner = "固定台 $startupChannel 不在清单里，先看 ${targetCh?.name ?: "第一台"}"
        if (targetCh != null) catIndex = CATEGORIES.indexOf(targetCh.cat).takeIf { it >= 0 } ?: CATEGORIES.indexOf("央视")
        val ti = visible().indexOfFirst { it.name == targetCh?.name }
        playAt(ti.coerceAtLeast(0), announce = false)
        banner = "极播直播 · ${chs.getOrNull(index)?.name ?: ""}"
        // 远程更新（固定CDN地址在 source_config.json，换源不发版）
        // 解析/合并/EPG/存取全在IO线程，绝不堵主线程(ANR修复)
        scope.launch(Dispatchers.IO) {
            try {
                val cfg = JSONObject(ctx.assets.open("source_config.json").bufferedReader().readText())
                val urls = cfg.optJSONArray("updateUrls") ?: JSONArray()
                val lastAt = Store.prefs(ctx).getLong("channels_at", 0)
                val intervalH = cfg.optInt("updateIntervalHours", 6)
                if (urls.length() > 0 && (updateTick > 0 || src == "内置默认清单" || System.currentTimeMillis() - lastAt > intervalH * 3600_000L)) { // 首启立即拉远程全表，之后按间隔
                    var done = false
                    val merged = LinkedHashMap<String, Channel>(); var epgUrl = ""; var srcOk = 0
                    for (i in 0 until urls.length()) { // 多上游订阅合并去重，每台最多8线路
                        val text = fetchText(urls.getString(i)) ?: continue; srcOk++
                        val (part, eu) = parsePlaylist(text); if (eu.isNotBlank()) epgUrl = eu
                        part.forEach { ch -> val old = merged.getOrPut(normalizeName(ch.name)) { ch }
                            if (old !== ch) ch.urls.forEach { u -> if (u !in old.urls && old.urls.size < 10) old.urls.add(u) } }
                    }
                    val newChs = merged.values.toList()
                    if (newChs.size >= 10) { // 校验通过才替换，防空表/坏表冲掉旧清单
                        val curName = visible().getOrNull(index)?.name
                        applyBlacklist(newChs); Store.saveChannels(ctx, newChs, "远程更新"); Store.prefs(ctx).edit().putInt("channels_src_count", srcOk).apply()
                        withContext(Dispatchers.Main) { channels = sortChannels(newChs)
                            if (loadedToken != playToken) { val ni = visible().indexOfFirst { it.name == curName }; playAt(if (ni >= 0) ni else 0, announce = false) } }
                        Store.log(ctx, "源已自动更新：${newChs.size} 台/${newChs.sumOf { it.urls.size }} 线路（$srcOk 个上游合并校验通过）"); done = true
                        if (epgUrl.isNotBlank()) fetchText(epgUrl, 15000)?.let { epg = parseEpg(it) }
                    }
                    if (!done) Store.log(ctx, "源更新失败，沿用旧清单（不影响观看）")
                }
                val epgUrls = cfg.optJSONArray("epgUrls") ?: JSONArray()
                if (epg.isEmpty()) for (i in 0 until epgUrls.length()) {
                    val t = fetchText(epgUrls.getString(i), 20000) ?: continue
                    val parsed = parseEpg(t)
                    if (parsed.isNotEmpty()) { epg = parsed; Store.log(ctx, "节目单已更新（${parsed.size} 个台）"); break }
                }
                delay(20000) // 测活延后，别和起播抢带宽/CPU
                healthCheck(channels, ctx)
                Store.saveChannels(ctx, channels, src.ifBlank { "缓存清单" })
            } catch (e: Exception) { Store.log(ctx, "自动维护异常，沿用旧清单：${e.javaClass.simpleName}") }
        }
    }

    registerLongKeys { code ->
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
            visible().getOrNull(index)?.let { toggleFav(it) }; true
        } else false
    }
    registerKeys { code ->
        when {
            showSettings || showDiag || showFeedback -> when (code) {
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> { showSettings = !showSettings; showDiag = false; true }
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> { showSettings = false; showDiag = false; showFeedback = false; true } // ESC只关面板不退出
                else -> false // 上下/确定交给焦点遍历
            }
            showList -> when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { catIndex = (catIndex + CATEGORIES.size - 1) % CATEGORIES.size; true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { catIndex = (catIndex + 1) % CATEGORIES.size; true }
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> { showList = false; pickingStartup = false; true } // ESC只关频道表
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> { showList = false; showSettings = true; true }
                else -> false // 上下选台/确定选中交给焦点
            }
            else -> when (code) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { playAt(index - 1); true }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { playAt(index + 1); true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { switchLine(-1); true } // 左右键切线路
                KeyEvent.KEYCODE_DPAD_RIGHT -> { switchLine(1); true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { showList = true; true }
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> { showSettings = true; true }
                KeyEvent.KEYCODE_BOOKMARK, KeyEvent.KEYCODE_GUIDE ->
                    { visible().getOrNull(index)?.let { toggleFav(it) }; true }
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> { digitBuf += (code - KeyEvent.KEYCODE_0).toString(); true }
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> { // 全关时二次确认才退出，防ESC误退
                    val now = System.currentTimeMillis()
                    if (now - exitArmedAt < 2000) (ctx as? android.app.Activity)?.finish()
                    else { exitArmedAt = now; banner = "再按一次返回/ESC退出极播直播" }
                    true }
                KeyEvent.KEYCODE_W -> { playAt(index - 1); true } // 键盘映射：W/S换台 A/D切线路
                KeyEvent.KEYCODE_S -> { playAt(index + 1); true }
                KeyEvent.KEYCODE_A -> { switchLine(-1); true }
                KeyEvent.KEYCODE_D -> { switchLine(1); true }
                else -> false
            }
        }
    }

    val teal = Color(0xFF0E7C6B); val orange = Color(0xFFF85A0C)
    // TV版逻辑宽归一1280dp：不管盒子/MuMu报多少dp，UI都按1280宽画布缩放，避免平板大字占满屏
    val cfg = LocalConfiguration.current
    val baseDensity = LocalDensity.current
    val uiScale = (cfg.screenWidthDp / 1280f).coerceIn(0.5f, 1.5f)
    CompositionLocalProvider(LocalDensity provides Density(density = baseDensity.density * uiScale, fontScale = 1f)) {
    MaterialTheme(colorScheme = darkColorScheme(primary = teal, background = Color(0xFF0B1512))) {
        Box(Modifier.fillMaxSize().background(Color.Black)
            .pointerInput(Unit) { detectVerticalDragGestures { _, dy -> if (dy < -60) playAt(index + 1) else if (dy > 60) playAt(index - 1) } }) {
            if (kernel == "mpv") {
                AndroidView(factory = { c -> SurfaceView(c).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(h: SurfaceHolder) { mpv.attach(h.surface) }
                        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {}
                        override fun surfaceDestroyed(h: SurfaceHolder) { mpv.detach() }
                    }) } }, Modifier.fillMaxSize())
            } else {
                AndroidView(factory = { PlayerView(it).apply { this.player = player; useController = false } }, Modifier.fillMaxSize())
            }
            // 触屏右上角齿轮设置入口
            Text("⚙", fontSize = 28.sp, color = Color.White,
                modifier = Modifier.align(Alignment.TopEnd).padding(20.dp)
                    .background(Color(0x880B1512), RoundedCornerShape(12.dp))
                    .clickable { showSettings = true }.padding(horizontal = 14.dp, vertical = 4.dp))
            if (channels.isEmpty()) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("极播直播", fontSize = 34.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text("正在准备频道，稍等一下…", fontSize = 20.sp, color = Color.White)
                    xiaoji?.let { Image(it, "小极", Modifier.size(130.dp)) }
                    Text("小极陪你看电视", fontSize = 16.sp, color = teal)
                }
            }
            // 触屏切线路按钮
            visible().getOrNull(index)?.let { ch ->
                Text("线路 ${ch.line + 1}/${ch.urls.size} ⇄", fontSize = 16.sp, color = Color.White,
                    modifier = Modifier.align(Alignment.TopEnd).padding(top = 76.dp, end = 20.dp)
                        .background(Color(0x880B1512), RoundedCornerShape(12.dp))
                        .clickable { switchLine(1) }.padding(horizontal = 14.dp, vertical = 6.dp))
            }
            if (showSpeed && channels.isNotEmpty()) {
                if (loadedToken != playToken) // 缓冲时大字速度+进度
                    Column(Modifier.align(Alignment.BottomCenter).padding(bottom = 36.dp)
                        .background(Color(0xCC0B1512), RoundedCornerShape(14.dp)).padding(horizontal = 22.dp, vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("缓冲中… ${"%.2f".format(speedMBs)} MB/s", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White)
                        Text("线路不通会自动换下一条", fontSize = 15.sp, color = teal)
                    }
                else Text("${"%.2f".format(speedMBs)} MB/s" + if (showRes && resolution.isNotEmpty()) " · $resolution" else "",
                    fontSize = 14.sp, color = Color(0xCCFFFFFF),
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp)
                        .background(Color(0x660B1512), RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 4.dp))
            }
            if (banner.isNotEmpty() || digitBuf.isNotEmpty()) {
                val ch = visible().getOrNull(index)
                val now = System.currentTimeMillis()
                val progs = ch?.let { epg[it.tvgId] ?: epg[it.normName] } ?: emptyList()
                val cur = progs.firstOrNull { now in it.start..it.stop }
                val next = progs.firstOrNull { it.start > now }
                Column(Modifier.align(Alignment.BottomStart).padding(start = 20.dp, bottom = 16.dp).widthIn(max = 560.dp)
                    .background(Color(0xCC0B1512), RoundedCornerShape(12.dp)).padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        xiaoji?.let { Image(it, "小极", Modifier.size(38.dp)); Spacer(Modifier.width(8.dp)) }
                        Text(if (digitBuf.isNotEmpty()) digitBuf else banner, fontSize = 23.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    }
                    if (showRes && resolution.isNotEmpty()) Text("清晰度 $resolution" + if (prevResolution.isNotEmpty() && prevResolution != resolution) "（上一条 $prevResolution）" else "", fontSize = 14.sp, color = orange)
                    if (cur != null) Text("正在播：${cur.title}", fontSize = 15.sp, color = Color.White)
                    if (next != null) Text("接下来：${next.title}", fontSize = 14.sp, color = Color(0xFFBFE8DD))
                    if (error.isNotEmpty()) Text(error, fontSize = 14.sp, color = orange)
                }
            }
            AnimatedVisibility(showList, enter = slideInHorizontally { -it } + fadeIn(), exit = slideOutHorizontally { -it } + fadeOut()) {
                val list = visible(); val state = rememberLazyListState()
                LaunchedEffect(Unit) { state.scrollToItem(index.coerceAtLeast(0)) }
                Column(Modifier.align(Alignment.CenterStart).fillMaxHeight().width(420.dp)
                    .background(Color(0xE60B1512)).padding(16.dp)) {
                    Text(if (pickingStartup) "选开机固定台（收藏台也能选）" else "频道 · 左右键切分类", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Row {
                        CATEGORIES.forEachIndexed { ci, cat ->
                            Text("$cat ${catCount(cat)}", fontSize = 15.sp,
                                fontWeight = if (ci == catIndex) FontWeight.Bold else FontWeight.Normal,
                                color = if (ci == catIndex) orange else teal,
                                modifier = Modifier.clickable { catIndex = ci }.padding(horizontal = 5.dp, vertical = 6.dp))
                        }
                        Text("⚙", fontSize = 17.sp, color = orange,
                            modifier = Modifier.clickable { showList = false; showSettings = true }.padding(6.dp))
                    }
                    val focusReq = remember { FocusRequester() }
                    LaunchedEffect(Unit) { try { focusReq.requestFocus() } catch (e: Exception) {} }
                    LazyColumn(state = state) {
                        var lastGroup = ""
                        itemsIndexed(list) { i, ch ->
                            val grp = ch.cat
                            if (grp != lastGroup) { lastGroup = grp
                                Text(grp, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = teal,
                                    modifier = Modifier.padding(top = 10.dp, bottom = 3.dp)) }
                            var focused by remember { mutableStateOf(false) }
                            val nowMs = System.currentTimeMillis()
                            val progs = epg[ch.tvgId] ?: epg[ch.normName] ?: emptyList()
                            val cur = progs.firstOrNull { nowMs in it.start..it.stop }
                            val nxt = progs.firstOrNull { it.start > nowMs }
                            Column(Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }
                                .background(if (focused) teal else if (i == index) Color(0x33F85A0C) else Color.Transparent, RoundedCornerShape(10.dp))
                                .border(if (focused) 3.dp else 0.dp, orange, RoundedCornerShape(10.dp))
                                .then(if (i == index) Modifier.focusRequester(focusReq) else Modifier)
                                .focusable().clickable {
                                    if (pickingStartup) { startupChannel = ch.name; startupMode = "fixed"
                                        Store.prefs(ctx).edit().putString("startup_mode", "fixed").putString("startup_channel", ch.name).apply()
                                        pickingStartup = false; showList = false; showSettings = true; banner = "开机固定台：${ch.name}" }
                                    else { playAt(i); showList = false } }.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                Text("${i + 1}  ${ch.name}" + (if (ch.name in favs) "  ★" else "") + "  线路${ch.line + 1}/${ch.urls.size}" +
                                    (if (i == index) "  ▶ 正在看" + if (showRes && resolution.isNotEmpty()) " $resolution" else "" else ""),
                                    fontSize = 23.sp, fontWeight = if (i == index) FontWeight.Bold else FontWeight.Normal,
                                    color = if (i == index && !focused) orange else Color.White)
                                if (focused || i == index) {
                                    if (cur != null) Text("正在播：${cur.title}", fontSize = 16.sp, color = Color(0xFFBFE8DD))
                                    if (nxt != null) Text("接下来：${nxt.title}", fontSize = 15.sp, color = Color(0xFF9FD8CC))
                                    if (cur == null && nxt == null) Text("节目单暂未匹配到这个台", fontSize = 15.sp, color = Color(0xFF9FD8CC))
                                }
                            }
                        }
                    }
                }
            }

            AnimatedVisibility(showSettings, enter = fadeIn() + scaleIn(initialScale = 0.96f), exit = fadeOut() + scaleOut(targetScale = 0.96f)) {
                @Composable fun settingRow(label: String, value: String, action: () -> Unit) {
                    var focused by remember { mutableStateOf(false) }
                    Row(Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }
                        .background(if (focused) teal else Color(0x33FFFFFF), RoundedCornerShape(12.dp)).border(if (focused) 3.dp else 0.dp, orange, RoundedCornerShape(12.dp))
                        .focusable().clickable { action() }.padding(horizontal = 18.dp, vertical = 11.dp),
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(label, fontSize = 23.sp, color = Color.White)
                        Text(value, fontSize = 23.sp, fontWeight = FontWeight.Bold, color = if (focused) Color.White else orange)
                    }
                    Spacer(Modifier.height(9.dp))
                }
                Box(Modifier.fillMaxSize().clickable { showSettings = false }) { // 点面板外关闭
                Column(Modifier.align(Alignment.Center).width(680.dp)
                    .background(Color(0xF20B1512), RoundedCornerShape(16.dp)).clickable { }.padding(24.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("设置", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Color.White)
                        Text("✕ 关闭", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = orange,
                            modifier = Modifier.background(Color(0x33FFFFFF), RoundedCornerShape(10.dp))
                                .focusable().clickable { showSettings = false }.padding(horizontal = 16.dp, vertical = 8.dp))
                    }
                    Spacer(Modifier.height(14.dp))
                    settingRow("播放内核", if (kernel == "mpv") "MPV" else "Exo") {
                        kernel = if (kernel == "mpv") "exo" else "mpv"
                        Store.prefs(ctx).edit().putString("kernel", kernel).apply(); playAt(index)
                    }
                    settingRow("臻彩", if (!enhOn) "关" else ENH_TIERS[enhTier].label) {
                        if (!enhOn) { enhOn = true; enhTier = 0 }
                        else if (enhTier < 2) enhTier++ else enhOn = false
                        Store.prefs(ctx).edit().putBoolean("enh_on", enhOn).putInt("enh_tier", enhTier).apply()
                        if (kernel != "mpv") banner = "臻彩只在MPV内核生效"
                    }
                    settingRow("补帧", if (interp) "开" else "关") {
                        interp = !interp; Store.prefs(ctx).edit().putBoolean("interp", interp).apply()
                        if (kernel != "mpv") banner = "补帧只在MPV内核生效"
                    }
                    settingRow("开机方式", if (startupMode == "fixed") "固定频道" else "续上次频道") {
                        if (startupMode == "fixed") { startupMode = "last"; Store.prefs(ctx).edit().putString("startup_mode", "last").apply() }
                        else if (startupChannel.isNotBlank()) { startupMode = "fixed"; Store.prefs(ctx).edit().putString("startup_mode", "fixed").apply() }
                        else { pickingStartup = true; showSettings = false; showList = true }
                    }
                    settingRow("固定开机台", startupChannel.ifBlank { "未选，点这里选" }) {
                        pickingStartup = true; showSettings = false; showList = true }
                    settingRow("开机自启动", if (bootAuto) "开" else "关") {
                        bootAuto = !bootAuto; Store.prefs(ctx).edit().putBoolean("boot_autostart", bootAuto).apply()
                        banner = if (bootAuto) "开机自启动已开：开机自动进直播，盒子拦自启动时去系统设置放行"
                                 else "开机自启动已关"
                    }
                    settingRow("切换线路", visible().getOrNull(index)?.let { "线路${it.line + 1}/${it.urls.size}" } ?: "-") { switchLine(1) }
                    settingRow("画面不对台", "拉黑这条线路") { blacklistCurrentLine(); showSettings = false }
                    settingRow("DNS优化", if (dnsOpt) "开" else "关") {
                        dnsOpt = !dnsOpt; DnsOpt.enabled = dnsOpt
                        Store.prefs(ctx).edit().putBoolean("dns_opt", dnsOpt).apply() }
                    settingRow("网络运营商", carrierPref + if (carrierPref == "自动") "（识别：$detectedCarrier）" else "") {
                        val opts = listOf("自动","电信","联通","移动")
                        carrierPref = opts[(opts.indexOf(carrierPref) + 1) % opts.size]
                        Store.prefs(ctx).edit().putString("carrier_pref", carrierPref).apply()
                        sortLinesByCarrier(channels, if (carrierPref == "自动") detectedCarrier else carrierPref)
                        banner = "同网线路优先：$carrierPref" }
                    settingRow("网速显示", if (showSpeed) "开" else "关") {
                        showSpeed = !showSpeed; Store.prefs(ctx).edit().putBoolean("show_speed", showSpeed).apply() }
                    settingRow("清晰度显示", if (showRes) "开" else "关") {
                        showRes = !showRes; Store.prefs(ctx).edit().putBoolean("show_res", showRes).apply() }
                    settingRow("更新频道清单", "立即更新") { updateTick++; banner = "正在更新频道清单…" }
                    run { val localV = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
                        val latest = UpdateCheck.latestFound(ctx)
                        val hasNew = latest != null && UpdateCheck.isNewer(latest.first, localV) && UpdateCheck.ignoredTag(ctx) != latest.first
                        settingRow("关于 · 极播直播版", "v$localV") { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateCheck.REPO_URL))) }
                        if (hasNew && latest != null) {
                            settingRow("有新版 ${latest.first}", "去下载") { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateCheck.releaseUrl(latest.first)))) }
                            settingRow("忽略这个版本", latest.first) { UpdateCheck.setIgnoredTag(ctx, latest.first); updateTick2++ }
                        } }
                    settingRow("一键反馈", "预览后发送") { showSettings = false; showFeedback = true }
                    settingRow("维护诊断", "查看") { showSettings = false; showDiag = true }
                    Text("极系列家族", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = teal)
                    Spacer(Modifier.height(7.dp))
                    settingRow("极播（手机/TV播放器）", "打开") { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/xiyanwanjiaa/jibo-player"))) }
                    settingRow("极调（调度管理器）", "打开") { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/xiyanwanjiaa/jitiao"))) }
                    settingRow("小极 · 极系列看板娘", "打开") { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://xiyanwanjiaa.github.io/jiqing/xiaoji.html"))) }
                }
                }
            }
            AnimatedVisibility(showFeedback, enter = fadeIn() + scaleIn(initialScale = 0.96f), exit = fadeOut() + scaleOut(targetScale = 0.96f)) {
                val payload = remember(showFeedback) { Feedback.buildPayload(ctx) }
                Column(Modifier.align(Alignment.Center).width(820.dp)
                    .background(Color(0xF20B1512), RoundedCornerShape(14.dp)).padding(22.dp)) {
                    Text("一键反馈（预览，确认后再发送）", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text("日志已打码（线路地址/IP/路径不外泄），点发送才联网。", fontSize = 15.sp, color = teal)
                    Text(payload.body.take(1500), fontSize = 14.sp, color = Color.White)
                    Row {
                        Text("发送", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = orange,
                            modifier = Modifier.background(Color(0x33FFFFFF), RoundedCornerShape(10.dp)).focusable().clickable {
                                showFeedback = false; banner = "正在发送反馈…"
                                Thread { val r = Feedback.send(payload)
                                    android.os.Handler(android.os.Looper.getMainLooper()).post { banner = r } }.start()
                            }.padding(horizontal = 20.dp, vertical = 10.dp))
                        Spacer(Modifier.width(16.dp))
                        Text("取消", fontSize = 20.sp, color = Color.White,
                            modifier = Modifier.background(Color(0x33FFFFFF), RoundedCornerShape(10.dp)).focusable()
                                .clickable { showFeedback = false }.padding(horizontal = 20.dp, vertical = 10.dp))
                    }
                }
            }
            AnimatedVisibility(showDiag, enter = fadeIn() + scaleIn(initialScale = 0.96f), exit = fadeOut() + scaleOut(targetScale = 0.96f)) {
                Column(Modifier.align(Alignment.Center).width(820.dp)
                    .background(Color(0xF20B1512), RoundedCornerShape(14.dp)).padding(22.dp)) {
                    Text("维护诊断（自动维护日志）", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text("频道 ${channels.size} 台 · ${channels.sumOf { it.urls.size }} 线路 · 上游 ${Store.prefs(ctx).getInt("channels_src_count", 0)} 家 · 清单来源 ${Store.prefs(ctx).getString("channels_src", "-")} · 内核 ${if (kernel == "mpv") "MPV" else "Exo"} · 臻彩 ${if (enhOn) ENH_TIERS[enhTier].label + "档" else "关"} · 补帧 ${if (interp) "开" else "关"} · 开机自启动 ${if (bootAuto) "开" else "关"}",
                        fontSize = 17.sp, color = Color(0xFFBFE8DD))
                    run { val (au, st) = if (kernel == "mpv") mpv.audioAndStats() else null to null
                        Text("音频 ${au ?: "未知"} · ${st ?: "帧率未知"} · ${DnsOpt.stats()} · 网络 $carrierPref/识别$detectedCarrier", fontSize = 16.sp, color = Color(0xFFBFE8DD)) }
                    if (bootAuto) Text("开机自启动已开：若开机没自己进直播，多半是盒子系统拦了自启动，去系统设置的应用管理/自启动管理里放行「极播直播」，再重启试。",
                        fontSize = 15.sp, color = orange)
                    Text(Store.prefs(ctx).getString("maint_log", "暂无记录") ?: "", fontSize = 15.sp, color = Color.White)
                    Text("上下换台 · 左右切线路 · 确定频道表 · 长按确定收藏 · 菜单设置", fontSize = 15.sp, color = teal)
                }
            }
        }
    }
    }
}
