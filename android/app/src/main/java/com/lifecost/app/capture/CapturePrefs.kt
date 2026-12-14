package com.lifecost.app.capture

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.lifecost.app.data.AccountEntity

/**
 * 自动记账配置：总开关、来源分组和按账号隔离的入账账户。
 * 来源按"组"管理（京东系、手机银行都是多个包名一组），新增 App 只需改 GROUPS。
 */
object CapturePrefs {
    private const val PREFS = "lifecost_capture"

    const val KEY_ENABLED = "capture_enabled"
    private const val KEY_GROUPS = "capture_groups"   // StringSet<groupId>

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
    private fun prefs(context: Context, owner: Long): SharedPreferences =
        context.getSharedPreferences("${PREFS}_$owner", Context.MODE_PRIVATE)

    fun masterEnabled(context: Context, owner: Long): Boolean =
        owner > 0 && prefs(context, owner).getBoolean(KEY_ENABLED, false)

    fun setMaster(context: Context, owner: Long, enabled: Boolean) {
        require(owner > 0)
        prefs(context, owner).edit { putBoolean(KEY_ENABLED, enabled) }
    }

    /** 已启用的来源组 id 集合（默认仅微信+支付宝） */
    fun enabledGroups(context: Context, owner: Long): Set<String> =
        prefs(context, owner).getStringSet(KEY_GROUPS, null)
            ?: DEFAULT_GROUPS.split(",").toSet()

    fun setGroupEnabled(context: Context, owner: Long, groupId: String, enabled: Boolean) {
        require(owner > 0)
        val current = enabledGroups(context, owner).toMutableSet()
        if (enabled) current.add(groupId) else current.remove(groupId)
        prefs(context, owner).edit { putStringSet(KEY_GROUPS, current) }
    }

    fun boundAccount(context: Context, owner: Long, groupId: String): String? =
        prefs(context, owner).getString("account_$groupId", null)

    fun bindAccount(context: Context, owner: Long, groupId: String, syncId: String?) {
        require(owner > 0 && GROUPS.any { it.id == groupId })
        require(syncId == null || syncId.isNotBlank())
        prefs(context, owner).edit { putString("account_$groupId", syncId) }
    }

    /** 明确绑定的账户失效时暂停这一来源，不把钱记到另一个账户。 */
    fun resolveAccount(groupId: String, bound: String?, accounts: List<AccountEntity>): AccountEntity? {
        val active = accounts.filter { it.isDeleted == 0 }
        if (bound != null) return active.singleOrNull { it.syncId == bound }
        val preferred = when (groupId) {
            "wechat", "alipay" -> groupId
            else -> "card"
        }
        return active.firstOrNull { it.type == preferred } ?: active.firstOrNull()
    }

    /** 该通知来源（包名）是否启用采集 */
    fun isSourceEnabled(pkg: String, context: Context, owner: Long): Boolean {
        val group = GROUPS.firstOrNull { pkg in it.packages } ?: return false
        return group.id in enabledGroups(context, owner)
    }

    /** 通知使用权是否已在系统设置里授予本应用 */
    fun listenerEnabled(context: Context): Boolean {
        val nm = androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(context)
        return nm.contains(context.packageName)
    }

    /** 总开关 + 系统授权 都就绪才真正采集 */
    fun ready(context: Context, owner: Long): Boolean = masterEnabled(context, owner) && listenerEnabled(context)
}
