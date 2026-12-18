package com.haodaer.cinema.live

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 开机自启动：设置里「开机自启动」开着才生效（默认关）。
 * 开机直达直播，续上次频道/固定开机台走 MainActivity 现行开机逻辑。
 * 国产盒子常在系统层拦自启动：广播收不到时本类不会被叫醒，
 * 诊断页明说需去系统设置放行，不静默装成功。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != "com.htc.intent.action.QUICKBOOT_POWERON") return
        if (!Store.prefs(context).getBoolean("boot_autostart", false)) return
        Store.log(context, "开机自启动触发，进直播")
        val launch = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("from_boot", true)
        }
        try {
            context.startActivity(launch)
        } catch (e: Exception) {
            // 后台启动被系统拦：记账明说，诊断页能看到，不假装成功
            Store.log(context, "开机自启动被系统拦下：${e.javaClass.simpleName}，去系统设置放行自启动")
        }
    }
}
