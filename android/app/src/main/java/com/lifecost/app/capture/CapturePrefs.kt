package com.lifecost.app.capture

import android.content.Context
import android.content.SharedPreferences

/**
 * 自动记账配置：总开关 + 数据来源开关 + 去重记录。
 * 独立 prefs 文件，不与提醒设置混用。
 */
object CapturePrefs {
    private const val PREFS = "lifecost_capture"

    const val KEY_ENABLED = "capture_enabled"
    const val KEY_WECHAT = "capture_wechat"
    const val KEY_ALIPAY = "capture_alipay"
    private const val KEY_SEEN = "seen_keys"

    private const val WECHAT_PKG = "com.tencent.mm"
    private const val ALIPAY_PKG = "com.eg.android.AlipayGphone"
    private const val MAX_SEEN = 200

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun masterEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setMaster(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun wechatEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WECHAT, true)

    fun alipayEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ALIPAY, true)

    fun setWechat(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WECHAT, enabled).apply()
    }

    fun setAlipay(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ALIPAY, enabled).apply()
    }

    /** 该通知来源是否启用采集 */
    fun isSourceEnabled(pkg: String, context: Context): Boolean = when (pkg) {
        WECHAT_PKG -> wechatEnabled(context)
        ALIPAY_PKG -> alipayEnabled(context)
        else -> false
    }

    /** 通知使用权是否已在系统设置里授予本应用 */
    fun listenerEnabled(context: Context): Boolean {
        val nm = androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(context)
        return nm.contains(context.packageName)
    }

    /** 总开关 + 系统授权 都就绪才真正采集 */
    fun ready(context: Context): Boolean = masterEnabled(context) && listenerEnabled(context)

    /**
     * 去重：同一通知（同来源+同时间+同内容）只记一笔。
     * @return true = 首次出现，允许入账
     */
    @Synchronized
    fun markSeen(context: Context, key: String): Boolean {
        val p = prefs(context)
        val seen = p.getStringSet(KEY_SEEN, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (!seen.add(key)) return false
        // 控制集合大小（StringSet 无序，超出就整体重置，宁多记不漏记）
        if (seen.size > MAX_SEEN) {
            seen.clear()
            seen.add(key)
        }
        p.edit().putStringSet(KEY_SEEN, seen).apply()
        return true
    }
}
