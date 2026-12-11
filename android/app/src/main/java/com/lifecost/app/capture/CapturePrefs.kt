package com.lifecost.app.capture

import android.content.Context
import android.content.SharedPreferences

/**
 * 自动记账配置：总开关 + 来源分组开关 + 去重记录。
 * 来源按"组"管理（京东系、手机银行都是多个包名一组），新增 App 只需改 GROUPS。
 */
object CapturePrefs {
    private const val PREFS = "lifecost_capture"

    const val KEY_ENABLED = "capture_enabled"
    private const val KEY_GROUPS = "capture_groups"   // StringSet<groupId>
    private const val KEY_SEEN = "seen_keys"

    /** 来源分组：id / 显示名 / 包名列表 */
    data class SourceGroup(val id: String, val label: String, val packages: List<String>)

    val BANK_PACKAGES = listOf(
        "com.chinamworld.main",     // 中国银行
        "com.icbc",                 // 工商银行
        "com.android.bankabc",      // 农业银行
        "com.ccb.ccbnetpay",        // 建设银行
        "cmb.pb",                   // 招商银行
        "com.cmb.pb",               // 招商银行（兼容）
        "com.psbc",                 // 邮储银行
        "com.spdbccc.app",          // 浦发信用卡
        "com.citicbank.card",       // 中信银行
        "com.ebank.cgbchina",       // 广发银行
    )

    val GROUPS = listOf(
        SourceGroup("wechat", "微信", listOf("com.tencent.mm")),
        SourceGroup("alipay", "支付宝", listOf("com.eg.android.AlipayGphone")),
        SourceGroup("unionpay", "云闪付", listOf("com.unionpay")),
        SourceGroup("mipay", "小米钱包", listOf("com.mipay.wallet")),
        SourceGroup("meituan", "美团", listOf("com.sankuai.meituan")),
        SourceGroup("jd", "京东/京东金融", listOf("com.jingdong.app.mall", "com.jd.jrapp")),
        SourceGroup("bank", "手机银行", BANK_PACKAGES),
    )

    private const val DEFAULT_GROUPS = "wechat,alipay"
    private const val MAX_SEEN = 300

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun masterEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setMaster(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** 已启用的来源组 id 集合（默认仅微信+支付宝） */
    fun enabledGroups(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_GROUPS, null)
            ?: DEFAULT_GROUPS.split(",").toSet()

    fun setGroupEnabled(context: Context, groupId: String, enabled: Boolean) {
        val current = enabledGroups(context).toMutableSet()
        if (enabled) current.add(groupId) else current.remove(groupId)
        prefs(context).edit().putStringSet(KEY_GROUPS, current).apply()
    }

    /** 该通知来源（包名）是否启用采集 */
    fun isSourceEnabled(pkg: String, context: Context): Boolean {
        val group = GROUPS.firstOrNull { pkg in it.packages } ?: return false
        return group.id in enabledGroups(context)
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
