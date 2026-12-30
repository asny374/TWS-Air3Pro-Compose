package com.asny374.twsair3pro.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 开发者模式自定义刷新参数。只在开发者模式开启时生效；
 * 关开发者模式所有 getter 回默认值（存储值保留，再开恢复）。
 */
object RefreshCfg {
    const val K_WIDGET = "devWidgetSec"       // 小部件刷新间隔 秒
    const val K_THROTTLE = "devThrottleMs"    // 状态节流 毫秒
    const val K_BATCH = "devBatchMs"          // 连接批查询间隔 毫秒
    const val K_BATPOLL = "devBatPollSec"     // 电量轮询间隔 秒(0=关)

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("tws", Context.MODE_PRIVATE)

    fun dev(ctx: Context): Boolean = prefs(ctx).getBoolean("devMode", false)

    private fun get(ctx: Context, key: String, def: Int, min: Int, max: Int): Int {
        if (!dev(ctx)) return def
        return prefs(ctx).getInt(key, def).coerceIn(min, max)
    }

    fun set(ctx: Context, key: String, v: Int) {
        prefs(ctx).edit().putInt(key, v).apply()
    }

    fun resetAll(ctx: Context) {
        prefs(ctx).edit()
            .remove(K_WIDGET)
            .remove(K_THROTTLE)
            .remove(K_BATCH)
            .remove(K_BATPOLL)
            .apply()
    }

    fun widgetSec(ctx: Context): Int = get(ctx, K_WIDGET, 120, 60, 1800)
    fun customWidgetMs(ctx: Context): Long =
        if (dev(ctx) && prefs(ctx).contains(K_WIDGET)) {
            prefs(ctx).getInt(K_WIDGET, 120).coerceIn(60, 1800) * 1000L
        } else 0L

    fun throttleMs(ctx: Context): Int = get(ctx, K_THROTTLE, 200, 0, 5000)
    fun batchMs(ctx: Context): Int = get(ctx, K_BATCH, 0, 0, 500)
    fun batPollSec(ctx: Context): Int {
        val v = get(ctx, K_BATPOLL, 0, 0, 600)
        return if (v == 0) 0 else v.coerceAtLeast(15)
    }

    /** 存储的原始值（开发者模式 UI 显示用，不受开关影响） */
    fun raw(ctx: Context, key: String, def: Int): Int = prefs(ctx).getInt(key, def)
}
