package com.lifecost.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.lifecost.app.data.DeletedEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import retrofit2.HttpException

private enum class EntryKind(val label: String) {
    ACCOUNT("账户"), CATEGORY("收支分类"), ITEM_CATEGORY("物品分类"),
}

private data class EntryDraft(
    val kind: EntryKind = EntryKind.ACCOUNT, val id: Int? = null, val name: String = "",
    val type: String = "cash", val initial: String = "0",
)

internal fun parseBalance(input: String): Double? {
    val value = input.trim()
    if (Regex("-?0+(\\.0{1,2})?").matches(value)) return 0.0
    return if (value.startsWith('-')) parseAmount(value.drop(1))?.let { -it } else parseAmount(value)
}

@Composable
internal fun LedgerSettings(vm: MainViewModel, onLogout: () -> Unit) {
    var manage by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf(false) }
    var trash by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = { manage = true }) { Text("账户与分类") }
        TextButton(onClick = { trash = true }) { Text("回收站") }
        TextButton(onClick = { password = true }) { Text("修改密码") }
    }
    if (manage) EntryDialog(vm) { manage = false }
    if (trash) TrashDialog(vm) { trash = false }
    if (password) PasswordDialog(vm, onLogout) { password = false }
}

@Composable
private fun EntryDialog(vm: MainViewModel, close: () -> Unit) {
    val accounts by vm.accounts.collectAsState()
    val categories by vm.categories.collectAsState()
    val groups by vm.itemCategories.collectAsState()
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(EntryDraft()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val pending = buildList {
        for (row in accounts.filter { it.pendingSync == 1 }) add(EntryDraft(EntryKind.ACCOUNT, row.id, row.name, row.type))
        for (row in categories.filter { it.pendingSync == 1 }) add(EntryDraft(EntryKind.CATEGORY, row.id, row.name, row.type))
        for (row in groups.filter { it.pendingSync == 1 }) add(EntryDraft(EntryKind.ITEM_CATEGORY, row.id, row.name))
    }
    val rename = draft.id != null
    fun save() {
        if (busy) return
        val current = draft
        val name = current.name.trim()
        val initial = parseBalance(current.initial)
        val duplicate = when (current.kind) {
            EntryKind.ACCOUNT -> accounts.any { it.name == name }
            EntryKind.CATEGORY -> categories.any { it.name == name && it.type == current.type }
            EntryKind.ITEM_CATEGORY -> groups.any { it.name == name }
        }
        error = when {
            name.isBlank() || name.length > 50 -> "名称需要 1 至 50 个字符"
            duplicate -> "名称重复，请换一个名称"
            current.kind == EntryKind.ACCOUNT && initial == null -> "初始余额最多两位小数"
            else -> ""
        }
        if (error.isNotEmpty()) return
        busy = true
        scope.launch {
            try {
                val id = current.id
                val saved = when (current.kind) {
                    EntryKind.ACCOUNT -> if (id == null) {
                        vm.repo.addAccount(name, current.type, requireNotNull(initial))
                        true
                    } else vm.repo.renameAccount(id, name)
                    EntryKind.CATEGORY -> if (id == null) vm.repo.addCategory(name, current.type, "#b84d66")
                        else vm.repo.renameCategory(id, name)
                    EntryKind.ITEM_CATEGORY -> if (id == null) vm.repo.addItemCategory(name, "📦", "#64748b")
                        else vm.repo.renameItemCategory(id, name)
                }
                if (saved) {
                    vm.toast.value = "已保存到本机"
                    vm.backgroundSync()
                    close()
                } else error = "请检查名称是否重复，或刷新后重试"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "本机保存失败，请重试"
            } finally {
                busy = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text(if (rename) "修改待同步名称" else "添加账户与分类") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!rename) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (kind in EntryKind.entries) {
                            FilterChip(selected = draft.kind == kind, enabled = !busy, label = { Text(kind.label) }, onClick = {
                                error = ""
                                draft = EntryDraft(kind = kind, type = if (kind == EntryKind.ACCOUNT) "cash" else "expense")
                            })
                        }
                    }
                }
                OutlinedTextField(value = draft.name, onValueChange = { draft = draft.copy(name = it); error = "" },
                    label = { Text("${draft.kind.label}名称") }, singleLine = true, enabled = !busy)
                if (!rename && draft.kind != EntryKind.ITEM_CATEGORY) {
                    val choices = if (draft.kind == EntryKind.ACCOUNT) listOf(
                        "cash" to "现金", "card" to "银行卡", "wechat" to "微信", "alipay" to "支付宝", "other" to "其他",
                    ) else listOf("expense" to "支出", "income" to "收入")
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for ((value, label) in choices) {
                            FilterChip(selected = draft.type == value, label = { Text(label) }, enabled = !busy,
                                onClick = { draft = draft.copy(type = value); error = "" })
                        }
                    }
                }
                if (!rename && draft.kind == EntryKind.ACCOUNT) {
                    OutlinedTextField(value = draft.initial, onValueChange = { draft = draft.copy(initial = it); error = "" },
                        label = { Text("初始余额（元）") }, singleLine = true, enabled = !busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                }
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
                if (pending.isNotEmpty()) {
                    Text("待同步 · 如有重名，点击改名后重试", style = MaterialTheme.typography.bodySmall)
                    for (entry in pending) {
                        TextButton(enabled = !busy, onClick = { draft = entry; error = "" }) {
                            Text("${entry.kind.label} · ${entry.name}")
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = ::save) { Text(if (rename) "改名并重试" else "保存") } },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("取消") } },
    )
}

@Composable
private fun TrashDialog(vm: MainViewModel, close: () -> Unit) {
    val deleted by remember(vm) { vm.repo.observeDeleted() }.collectAsState(initial = null)
    var selected by remember { mutableStateOf<DeletedEntry?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = close, title = { Text("回收站") },
        text = {
            if (deleted.isNullOrEmpty()) {
                Text(if (deleted == null) "正在读取…" else "没有已删除的账单或物品")
            } else {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                    items(deleted.orEmpty(), key = { "${it.kind}-${it.localId}" }) { row ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                val amount = if (row.kind == "item") fmtQty(row.value, row.unit)
                                    else (if (row.unit == "income") "+" else "−") + fmt(row.value)
                                Text("${row.name} · $amount", style = MaterialTheme.typography.titleSmall)
                                Text(listOf(row.detail, row.note).filter { it.isNotBlank() }.joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            TextButton(onClick = { selected = row }) { Text("恢复") }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("关闭") } },
    )
    selected?.let { row ->
        AlertDialog(
            onDismissRequest = { if (!busy) selected = null },
            title = { Text("恢复${row.name}？") },
            text = { Text(if (row.kind == "bill") "恢复后会重新计入余额和统计。" else "原库存数量和盘点记录会一并保留。") },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        try {
                            if (vm.repo.restore(row)) {
                                vm.backgroundSync()
                                vm.toast.value = "已恢复"
                            } else vm.toast.value = "记录已变动，或原账户与分类不可用"
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            vm.toast.value = "恢复失败，请刷新后重试"
                        } finally {
                            busy = false
                            selected = null
                        }
                    }
                }) { Text("确认恢复") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { selected = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun PasswordDialog(vm: MainViewModel, onLogout: () -> Unit, close: () -> Unit) {
    var current by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    fun save() {
        if (busy) return
        error = when {
            current.isEmpty() -> "请填写当前密码"
            password != repeat -> "两次输入的新密码不一致"
            password == current -> "新密码不能与当前密码相同"
            password.isBlank() || password.codePointCount(0, password.length) < 8 || password.toByteArray().size > 72 ->
                "新密码至少 8 个字符，最多 72 个 UTF-8 字节"
            else -> ""
        }
        if (error.isNotEmpty()) return
        busy = true
        scope.launch {
            try {
                vm.repo.changePassword(current, password)
                onLogout()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: HttpException) {
                error = when (failure.code()) {
                    400 -> "当前密码错误或新密码不符合要求"
                    401 -> "登录已过期，请重新登录"
                    429 -> "尝试过于频繁，请稍后再试"
                    else -> "修改失败，请检查服务端版本"
                }
            } catch (_: Exception) {
                error = "未能确认修改结果，请检查网络后重新登录"
            } finally {
                busy = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text("修改登录密码") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PasswordField("当前密码", current, busy) { current = it }
                PasswordField("新密码（至少 8 个字符）", password, busy) { password = it }
                PasswordField("再次输入新密码", repeat, busy) { repeat = it }
                Text("修改成功后所有设备都需重新登录。本机未同步记录会保留。", style = MaterialTheme.typography.bodySmall)
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = ::save) { Text(if (busy) "提交中…" else "修改并退出") } },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("取消") } },
    )
}

@Composable
private fun PasswordField(label: String, value: String, busy: Boolean, edit: (String) -> Unit) {
    OutlinedTextField(value = value, onValueChange = edit, label = { Text(label) }, enabled = !busy, singleLine = true,
        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
}
