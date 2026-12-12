package com.lifecost.app.notify

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.lifecost.app.MainActivity
import com.lifecost.app.R
import org.json.JSONObject

/**
 * 通知与小米超级岛（灵动岛）焦点通知。
 * 标准 Android 通知打底；支持焦点通知/超级岛的设备在通知 extras 里追加
 * `miui.focus.param`（官方 param_v2 JSON 协议，无专用 SDK）。
 * 未通过小米开平审核（或非小米设备）时该 extra 被系统忽略，自动降级为标准通知。
 */
object FocusNotifications {

    const val CHANNEL_ID = "lifecost_reminder"
    private const val REMINDER_ID = 1001

    /** 创建通知渠道（官方文档：标准渠道即可，无特殊类型要求） */
    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "记账提醒", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "每天定时提醒记一笔"
            },
        )
    }

    /**
     * 焦点协议版本（官方探测接口）：0=不支持 1=OS1 2=OS2焦点通知 3=OS3+超级岛
     */
    fun focusProtocol(context: Context): Int = try {
        Settings.System.getInt(context.contentResolver, "notification_focus_protocol")
    } catch (_: Exception) {
        0
    }

    /** 设备是否支持焦点通知/超级岛（OS2 及以上） */
    fun isFocusSupported(context: Context): Boolean = focusProtocol(context) >= 2

    /**
     * miui.focus.param JSON：param_v2 结构，注意 timeout 单位是分钟。
     * 收录官方文档确认的字段；未过审时系统不展示岛，不影响普通通知。
     */
    private fun islandParam(): String {
        val baseInfo = JSONObject()
            .put("title", "该记一笔啦")
            .put("subTitle", "今天还没记账")
            .put("content", "打开 LifeCost 记一笔吧")
            .put("type", 1)
        val param = JSONObject()
            .put("business", "lifecost")
            .put("protocol", 1)
            .put("enableFloat", false)
            .put("updatable", false)
            .put("timeout", 60)              // 分钟：提醒落地后在岛/通知停留 1 小时
            .put("filterWhenNoPermission", false)
            .put("ticker", "该记一笔啦 · 今天还没记账")   // OS2 状态栏胶囊文案（OS4 已停用该路径，保留兼容）
            .put("baseInfo", baseInfo)
            .put("aodTitle", "该记一笔啦")
        return JSONObject().put("param_v2", param).toString()
    }

    /** 发送每日记账提醒（无通知权限时静默跳过） */
    fun postReminder(context: Context) {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) return
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        ensureChannel(context)

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("该记一笔啦")
            .setContentText("今天还没记账，打开 LifeCost 记一笔吧")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)

        if (isFocusSupported(context)) {
            builder.addExtras(Bundle().apply { putString("miui.focus.param", islandParam()) })
        }
        try {
            NotificationManagerCompat.from(context).notify(REMINDER_ID, builder.build())
        } catch (_: SecurityException) {
            // 权限在检查后、发送前被撤销的极端情况，忽略
        }
    }
}
