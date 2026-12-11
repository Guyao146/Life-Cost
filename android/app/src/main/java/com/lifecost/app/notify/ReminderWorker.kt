package com.lifecost.app.notify

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.time.Duration
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit

/**
 * 每日记账提醒调度：自续期的一次性任务（跑完排下一班，无周期漂移）。
 * WorkManager 自动持久化任务，重启/覆盖安装后无需额外恢复逻辑。
 */
class ReminderWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (!ReminderSettings.isEnabled(ctx)) return Result.success()
        FocusNotifications.postReminder(ctx)
        ReminderSettings.scheduleNext(ctx) // 排下一班
        return Result.success()
    }
}

object ReminderSettings {
    const val KEY_ENABLED = "reminder_enabled"
    const val KEY_HOUR = "reminder_hour"
    const val KEY_MINUTE = "reminder_minute"

    private const val PREFS = "lifecost_settings"
    private const val WORK_NAME = "lifecost_daily_reminder"

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun hour(context: Context): Int = prefs(context).getInt(KEY_HOUR, 21)
    fun minute(context: Context): Int = prefs(context).getInt(KEY_MINUTE, 0)

    /** 开关提醒（可同时改时间），并同步排期 */
    fun setEnabled(
        context: Context,
        enabled: Boolean,
        hour: Int = hour(context),
        minute: Int = minute(context),
    ) {
        prefs(context).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putInt(KEY_HOUR, hour)
            .putInt(KEY_MINUTE, minute)
            .apply()
        if (enabled) scheduleNext(context)
        else WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }

    /** 只改时间，立即重新排期 */
    fun setTime(context: Context, hour: Int, minute: Int) {
        setEnabled(context, isEnabled(context), hour, minute)
    }

    /** 排下一次到点 */
    fun scheduleNext(context: Context) {
        if (!isEnabled(context)) return
        val now = LocalDateTime.now()
        var next = now.toLocalDate().atTime(hour(context), minute(context))
        if (!next.isAfter(now)) next = next.plusDays(1)
        val request = OneTimeWorkRequestBuilder<ReminderWorker>()
            .setInitialDelay(Duration.between(now, next).toMillis(), TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    // ==================== 保活三件套 ====================
    // HyperOS/MIUI 的后台管控会冻结 App、推迟 WorkManager 任务，导致提醒延迟。
    // 无法用代码绕过系统限制（黑科技不可靠且有风险），但可以：检测 → 引导 → 自愈。

    /**
     * ① 检测：当前保活状态。
     * @return "normal"=电池优化已豁免；"battery"=被省电策略管辖（提醒可能延迟）
     */
    fun aliveStatus(context: Context): String = try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm == null || pm.isIgnoringBatteryOptimizations(context.packageName)) "normal" else "battery"
    } catch (_: Exception) {
        "normal" // API 不可用的极端情况按放行处理
    }

    /** ② 引导：跳到系统"忽略电池优化"授权页（用户手动确认，非静默提权） */
    fun openBatterySettings(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:" + context.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (_: Exception) {
            // 个别 ROM 砍掉了该 action，退回常规电池优化列表
            try {
                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                // 放弃，用户可手动前往 设置 → 省电与电池
            }
        }
    }

    /** 小米自启动管理页（安全中心），打不开则回退应用详情页 */
    fun openAutoStartPage(context: Context) {
        val miui = Intent().setClassName(
            "com.miui.securitycenter",
            "com.miui.permcenter.autostart.AutoStartManagementActivity",
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:" + context.packageName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(miui)
        } catch (_: Exception) {
            try {
                context.startActivity(details)
            } catch (_: Exception) {
                // 放弃
            }
        }
    }

    /** ③ 自愈：回到前台时重新对时（杀后台后重排今天的下一班） */
    fun heal(context: Context) {
        if (!isEnabled(context)) return
        scheduleNext(context)
    }
}
