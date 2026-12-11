package com.lifecost.app.capture

import android.app.Notification
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.lifecost.app.data.AppDatabase
import com.lifecost.app.data.Repository
import com.lifecost.app.data.TokenStore
import com.lifecost.app.ui.ApiFactoryHolder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 自动记账：监听微信/支付宝的支付通知，解析金额后离线入账并自动上传。
 * 需要"通知使用权"系统授权；未登录 / 开关关闭 / 解析不出金额时全部静默跳过。
 */
class AutoCaptureService : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        try {
            val pkg = n.packageName ?: return
            if (pkg == packageName) return               // 不采集自己的通知
            val ctx = applicationContext
            if (!CapturePrefs.ready(ctx)) return
            if (!CapturePrefs.isSourceEnabled(pkg, ctx)) return

            val extras = n.notification?.extras ?: return
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
            val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString() ?: ""

            val parsed = PaymentParser.parse(pkg, title, text) ?: return

            // 去重：同来源+同时间+同内容 只记一笔
            val key = "$pkg|${n.notification?.`when` ?: 0}|${parsed.amount}|${parsed.type}|${parsed.description.hashCode()}"
            if (!CapturePrefs.markSeen(ctx, key)) return

            if (!TokenStore(ctx).isLoggedIn) return      // 未登录不入账
            scope.launch { captureTransaction(parsed) }
        } catch (_: Exception) {
            // 任何异常都静默，绝不影响系统通知栏
        }
    }

    /** 离线入账（pendingSync）→ 触发增量同步上传 */
    private suspend fun captureTransaction(p: PaymentParser.Parsed) {
        val ctx = applicationContext
        val tokenStore = TokenStore(ctx)
        if (!tokenStore.isLoggedIn) return
        val db = AppDatabase.get(ctx)

        val account = db.accountDao().getAll().firstOrNull { it.isDeleted == 0 } ?: return
        val categories = db.categoryDao().getAll().filter { it.isDeleted == 0 }
        val defName = if (p.type == "income") "其他收入" else "其他支出"
        val category = categories.firstOrNull { it.type == p.type && it.name == defName }
            ?: categories.firstOrNull { it.type == p.type }
            ?: return

        val repo = Repository(ApiFactoryHolder.get(tokenStore), db, tokenStore)
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date())
        repo.addTransaction(
            accountId = account.id,
            categoryId = category.id,
            type = p.type,
            amount = p.amount,
            description = "自动 · ${p.description}",
            date = date,
        )
        // 自动上传；断网时同步失败也没关系，pendingSync 会在下次同步补传
        runCatching { repo.incrementalSync() }
    }

    companion object {
        /** 跳转系统"通知使用权"设置页 */
        fun openListenerSettings(context: android.content.Context) {
            context.startActivity(
                Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}
