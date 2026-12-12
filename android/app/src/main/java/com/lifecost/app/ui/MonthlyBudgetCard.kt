package com.lifecost.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.lifecost.app.net.BudgetUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import retrofit2.HttpException

internal data class BudgetUsage(val limitCents: Long, val spentCents: Long) {
    val remaining = limitCents - spentCents
    val warning = spentCents * 5 >= limitCents * 4
    val fraction = (spentCents.toFloat() / limitCents).coerceIn(0f, 1f)
    val message: String get() = when {
        remaining < 0 -> "已超支 ¥${fmt(-remaining / 100.0)}"
        remaining == 0L -> "预算已用完"
        warning -> "即将用完 · 还可支出 ¥${fmt(remaining / 100.0)}"
        else -> "还可支出 ¥${fmt(remaining / 100.0)}"
    }
}

@Composable
internal fun MonthlyBudgetCard(month: String, expense: Double, vm: MainViewModel) = key(month, vm) {
    val scope = rememberCoroutineScope()
    val sync by vm.syncLabel.collectAsState()
    var limit by remember { mutableStateOf(vm.repo.cachedBudget(month)) }
    var editing by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf("") }
    var formError by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf("") }
    val usage = limit?.let { BudgetUsage(Math.round(it * 100), Math.round(expense * 100)) }

    LaunchedEffect(sync) {
        if (saving || editing) return@LaunchedEffect
        loading = true
        try {
            limit = vm.repo.budget(month)
            loadError = ""
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            loadError = when {
                error is HttpException && error.code() == 401 -> "登录已过期，请重新登录"
                error is HttpException && error.code() == 404 -> "请先升级云端服务"
                limit != null -> "暂时离线，使用上次同步的预算"
                else -> "无法获取预算，请联网后刷新"
            }
        } finally {
            loading = false
        }
    }

    fun save(amount: Double?) {
        if (saving) return
        saving = true
        formError = ""
        scope.launch {
            try {
                limit = vm.repo.budget(month, BudgetUpdate(amount))
                loadError = ""
                editing = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                formError = if (error is HttpException && error.code() == 401) "登录已过期，请重新登录"
                    else "未能确认预算，请联网后重试"
            } finally {
                saving = false
            }
        }
    }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("月度预算", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(enabled = !loading && !saving, onClick = {
                    draft = limit?.let(::decimalText).orEmpty()
                    formError = ""
                    editing = true
                }) { Text(if (limit != null) "调整预算" else "设置预算") }
            }
            if (usage != null) {
                val color = if (usage.warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                Text(usage.message, color = color, style = MaterialTheme.typography.titleMedium)
                LinearProgressIndicator(progress = { usage.fraction }, modifier = Modifier.fillMaxWidth(), color = color)
                Text("已用 ¥${fmt(usage.spentCents / 100.0)} / ¥${fmt(usage.limitCents / 100.0)}",
                    style = MaterialTheme.typography.bodySmall)
            } else if (loadError.isEmpty()) {
                Text(if (loading) "正在获取预算…" else "设定当月支出上限，用到 80% 时在这里提醒。")
            }
            if (loadError.isNotEmpty()) Text(loadError, style = MaterialTheme.typography.bodySmall)
        }
    }
    if (editing) {
        AlertDialog(
            onDismissRequest = { if (!saving) editing = false },
            title = { Text("$month 支出预算") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = draft, onValueChange = { draft = it; formError = "" },
                        label = { Text("预算金额（元）") }, singleLine = true, enabled = !saving,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                    Text("联网保存后，手机和网页共用本月预算。", style = MaterialTheme.typography.bodySmall)
                    if (limit != null) {
                        TextButton(enabled = !saving, onClick = { save(null) }) {
                            Text("移除本月预算", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    if (formError.isNotBlank()) Text(formError, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(enabled = !saving, onClick = {
                    val amount = parseAmount(draft)
                    if (amount == null) formError = "预算应大于零，最多两位小数" else save(amount)
                }) { Text(if (saving) "保存中…" else "保存") }
            },
            dismissButton = { TextButton(enabled = !saving, onClick = { editing = false }) { Text("取消") } },
        )
    }
}
