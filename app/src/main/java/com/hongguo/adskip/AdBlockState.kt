package com.hongguo.adskip

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 广告拦截的状态与统计（供界面订阅）。
 * 与 AdSkipService 的 MutableStateFlow 用法一致，旋转屏幕不丢状态。
 */
object AdBlockState {
    val running = MutableStateFlow(false)

    /** 本次安装累计拦截次数（服务内部实时更新，写入 Prefs 做持久化） */
    val blockedCount = MutableStateFlow(0)

    /** 最近拦截记录（倒序，最多 12 条） */
    val recent = MutableStateFlow<List<String>>(emptyList())

    fun load(ctx: Context) {
        blockedCount.value = Prefs.getAdBlockBlockedCount(ctx)
    }

    fun onBlocked(ctx: Context, host: String) {
        val n = blockedCount.value + 1
        blockedCount.value = n
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        recent.value = (listOf("$ts  $host") + recent.value).take(12)
        if (n % 10 == 0) Prefs.setAdBlockBlockedCount(ctx, n)
    }

    fun persist(ctx: Context) {
        Prefs.setAdBlockBlockedCount(ctx, blockedCount.value)
    }

    fun reset(ctx: Context) {
        blockedCount.value = 0
        recent.value = emptyList()
        Prefs.setAdBlockBlockedCount(ctx, 0)
    }
}
