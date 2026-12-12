package com.lifecost.app.capture

import android.app.Notification
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.lifecost.app.data.AppDatabase
import com.lifecost.app.data.Repository
import com.lifecost.app.data.TokenStore
import com.lifecost.app.net.ApiFactory
import com.lifecost.app.sync.SyncRetryWorker
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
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
    private val tokenStore by lazy { TokenStore(applicationContext) }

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
            if (CapturePrefs.GROUPS.none { pkg in it.packages }) return
            val owner = tokenStore.userId
            if (!CapturePrefs.ready(ctx, owner) || !CapturePrefs.isSourceEnabled(pkg, ctx, owner)) return

            val extras = n.notification?.extras ?: return
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
            val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString() ?: ""

            val parsed = PaymentParser.parse(pkg, title, text) ?: return

            val timestamp = n.notification.`when`.takeIf { it > 0 } ?: n.postTime
            val id = parsed.syncId(owner, pkg, n.key, timestamp)
            val date = Instant.ofEpochMilli(n.postTime).atZone(ZoneId.systemDefault()).toLocalDate().toString()
            scope.launch {
                try {
                    captureTransaction(parsed, owner, pkg, id, date)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@launch
                }
            }
        } catch (_: Exception) {
            // 任何异常都静默，绝不影响系统通知栏
        }
    }

    /** 离线入账（pendingSync）→ 触发增量同步上传 */
    private suspend fun captureTransaction(payment: PaymentParser.Parsed, owner: Long, source: String, id: String, date: String) {
        val ctx = applicationContext
        if (tokenStore.userId != owner) return
        val db = AppDatabase.get(ctx, tokenStore.databaseName(owner))
        val repo = Repository(ApiFactory.service, db, tokenStore, owner) { SyncRetryWorker.schedule(ctx, it) }

        val accountType = when (source) {
            "com.tencent.mm" -> "wechat"
            "com.eg.android.AlipayGphone" -> "alipay"
            else -> "card"
        }
        val accounts = db.accountDao().getAll().filter { it.isDeleted == 0 }
        val account = accounts.firstOrNull { it.type == accountType } ?: accounts.firstOrNull() ?: return
        val categories = db.categoryDao().getAll().filter { it.isDeleted == 0 }
        val defName = if (payment.type == "income") "其他收入" else "其他支出"
        val category = categories.firstOrNull { it.type == payment.type && it.name == defName }
            ?: categories.firstOrNull { it.type == payment.type }
            ?: return

        if (tokenStore.userId != owner || !CapturePrefs.masterEnabled(ctx, owner)) return
        val inserted = repo.addTransaction(
            accountId = account.id,
            categoryId = category.id,
            type = payment.type,
            amount = payment.amount,
            description = "自动 · ${payment.description}",
            date = date,
            syncId = id,
        )
        if (inserted) repo.incrementalSync()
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
