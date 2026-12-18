package com.haodaer.cinema.live
import android.content.Context
import org.json.JSONObject
/** 一键反馈：独立标记 jibo-live-feedback-v1，经极系列中继分流到直播版仓 Issues。
 * 预览与发送共用 buildPayload 逐字一致，点发送才联网；日志先打码。 */
object Feedback {
    private const val RELAY_URL = "https://jiqing-feedback.1210614916.workers.dev/feedback"
    data class Payload(val title: String, val body: String, val version: String)
    fun maskSensitive(text: String): String {
        var s = text
        s = s.replace(Regex("://[^/@\\s:]+:[^/@\\s]+@"), "://***:***@")
        s = s.replace(Regex("(?i)(api[_-]?key|token|password|passwd|secret)=[^&\\s\"']+"), "$1=***")
        s = s.replace(Regex("\\b\\d{1,3}(\\.\\d{1,3}){3}\\b"), "***")
        s = s.replace(Regex("/(storage|sdcard|data|mnt|home)/[^\\s\"'\\]]*"), "/***")
        // 直播线路地址不外泄：整条 http(s) 链接打码
        s = s.replace(Regex("https?://[^\\s\"']+"), "https://***")
        return s
    }
    fun buildPayload(ctx: Context): Payload {
        val version = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
        val log = maskSensitive(Store.prefs(ctx).getString("maint_log", "") ?: "")
        val body = "- 极播直播版 版本：v$version\n\n```\n" +
            (if (log.isBlank()) "（暂无维护日志）" else log.take(18000)) + "\n```"
        return Payload("极播直播版 v$version 反馈", body, version)
    }
    fun send(payload: Payload): String {
        val json = JSONObject().put("app", "jibo-live-feedback-v1")
            .put("version", payload.version).put("title", payload.title).put("body", payload.body).toString()
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = (java.net.URL(RELAY_URL).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"; connectTimeout = 20000; readTimeout = 20000; doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8") }
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val resp = runCatching { (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText() ?: "" }.getOrDefault("")
            val obj = runCatching { JSONObject(resp) }.getOrNull()
            if (code == 200 && obj?.optBoolean("ok") == true) "反馈已发送（编号 #${obj.optInt("number")}），谢谢。"
            else obj?.optString("error")?.takeIf { it.isNotEmpty() } ?: "反馈没发出去，请稍后再试。"
        } catch (e: Exception) { "连不上反馈中继，检查网络后再试。" } finally { conn?.disconnect() }
    }
}
