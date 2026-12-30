package com.example.wxredpacket

import android.content.Context

/** 简单的设置存储 */
object Prefs {
    private const val NAME = "settings"

    const val ENABLED = "enabled"            // 总开关
    const val WATCH_NOTIFY = "watch_notify"  // 监听通知栏红包
    const val WATCH_LIST = "watch_list"      // 监听会话列表中的 [微信红包]
    const val AUTO_BACK = "auto_back"        // 拆完自动返回
    const val SKIP_SELF = "skip_self"        // 跳过自己发的红包
    const val DELAY_MS = "delay_ms"          // 拆红包前延迟
    const val DEBUG_DUMP = "debug_dump"      // 调试：打印界面节点树（默认关）

    private fun sp(c: Context) = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun bool(c: Context, key: String, def: Boolean = true) = sp(c).getBoolean(key, def)
    fun setBool(c: Context, key: String, v: Boolean) = sp(c).edit().putBoolean(key, v).apply()

    fun delay(c: Context) = sp(c).getInt(DELAY_MS, 0)
    fun setDelay(c: Context, v: Int) = sp(c).edit().putInt(DELAY_MS, v).apply()
}
