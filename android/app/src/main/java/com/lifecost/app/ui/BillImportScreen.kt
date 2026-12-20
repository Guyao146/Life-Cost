package com.lifecost.app.ui

import android.app.DatePickerDialog
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lifecost.app.billimport.*
import com.lifecost.app.capture.CapturePrefs
import com.lifecost.app.data.AccountEntity
import com.lifecost.app.data.CategoryEntity
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter

@Composable
internal fun BillImportScreen(
    session: BillImportSession,
    accounts: List<AccountEntity>,
    categories: List<CategoryEntity>,
    onView: (YearMonth) -> Unit,
) {
    val context = LocalContext.current
    val resolver = context.applicationContext.contentResolver
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) session.choose { resolver.openInputStream(uri) }
    }
    Dialog(
        onDismissRequest = session::close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
            ImportContent(session, accounts, categories, onView) {
                // 部分邮件和文件管理器把加密账单标为二进制文件，按实际内容判断格式。
                try {
                    picker.launch(arrayOf("*/*"))
                } catch (_: android.content.ActivityNotFoundException) {
                    Toast.makeText(context, "无法打开系统文件选择器", Toast.LENGTH_SHORT).show()
                }
            }
        }
        if (session.askPassword) PasswordPrompt(session)
    }
}

@Composable
private fun PasswordPrompt(session: BillImportSession) {
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = session::clearFile,
        title = { Text("解压账单") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("请输入平台发送的账单解压密码。密码只用于本次读取。")
                OutlinedTextField(
                    value = password, onValueChange = { password = it }, singleLine = true,
                    label = { Text("解压密码") }, isError = session.error.isNotEmpty(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(),
                )
                if (session.error.isNotEmpty()) Text(session.error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(enabled = password.isNotEmpty(), onClick = {
            session.unlock(password.toCharArray())
            password = ""
        }) { Text("解压") } },
        dismissButton = { TextButton(onClick = session::clearFile) { Text("取消") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ImportContent(
    session: BillImportSession,
    accounts: List<AccountEntity>,
    categories: List<CategoryEntity>,
    onView: (YearMonth) -> Unit,
    onPick: () -> Unit,
) {
    val file = session.document
    val preview = session.preview
    val selected = session.selection
    val result = session.result
    val busy = session.reading || session.saving
    val context = LocalContext.current
    val defaultAccount = remember(file, accounts) {
        file?.let {
            val group = it.source.groupId
            val bound = CapturePrefs.boundAccount(context, it.owner, group)
            CapturePrefs.resolveAccount(group, bound, accounts)?.takeIf { a -> bound != null || a.type == group }
        }
    }
    val expenses = categories.filter { it.type == "expense" && it.isDeleted == 0 }
    val incomes = categories.filter { it.type == "income" && it.isDeleted == 0 }
    var accountKey by rememberSaveable(file) { mutableStateOf<String?>(null) }
    var expenseKey by rememberSaveable(file) { mutableStateOf<String?>(null) }
    var incomeKey by rememberSaveable(file) { mutableStateOf<String?>(null) }
    val account = if (accountKey == null) defaultAccount else accounts.find { it.syncId == accountKey && it.isDeleted == 0 }
    val expense = expenses.find { if (expenseKey == null) it.name == "其他支出" else it.syncId == expenseKey }
    val income = incomes.find { if (incomeKey == null) it.name == "其他收入" else it.syncId == incomeKey }
    val chosen = remember(preview, selected) { preview?.lines.orEmpty().filter { it.record.syncId in selected } }
    val canSave = !busy && chosen.isNotEmpty() && account != null &&
        chosen.all { if (it.record.type == "expense") expense != null else income != null }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = session::close, enabled = !session.saving) { Icon(Icons.Default.Close, "关闭导入") }
            Text("导入账单", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (file != null && result == null) TextButton(onClick = onPick, enabled = !busy) { Text("换文件") }
        }
        if (result != null) {
            ImportFinished(result, session::clearFile, onView)
            return@Column
        }
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { ImportDates(session.period, !busy, session::changePeriod) }
            if (file == null && !session.reading) {
                item { FileInstructions(onPick) }
            }
            if (session.reading) item {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("正在本机读取和核对账单…", style = MaterialTheme.typography.bodySmall)
            }
            if (session.error.isNotBlank() && !session.askPassword) item {
                Text(session.error, color = MaterialTheme.colorScheme.error)
            }
            if (file != null && preview != null) {
                item {
                    PreviewSummary(file, preview, !busy, session::changePeriod)
                }
                if (preview.lines.isNotEmpty()) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            ImportChoice("入账账户", account?.name, accounts.filter { it.isDeleted == 0 }.map { it.syncId to it.name }, !busy) { accountKey = it }
                            if (preview.lines.any { it.record.type == "expense" }) {
                                ImportChoice("支出分类", expense?.name, expenses.map { it.syncId to it.name }, !busy) { expenseKey = it }
                            }
                            if (preview.lines.any { it.record.type == "income" }) {
                                ImportChoice("收入分类", income?.name, incomes.map { it.syncId to it.name }, !busy) { incomeKey = it }
                            }
                        }
                    }
                    item {
                        Text("选择明细", style = MaterialTheme.typography.titleMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for ((type, label) in listOf("expense" to "支出", "income" to "收入")) {
                                val ids = remember(preview, type) { preview.safeIds(type) }
                                if (ids.isNotEmpty()) {
                                    val all = selected.containsAll(ids)
                                    FilterChip(selected = all, enabled = !busy, onClick = { session.toggleGroup(type) },
                                        label = { Text(if (all) "取消全选$label" else "全选$label") })
                                }
                            }
                        }
                        if (preview.lines.any { it.warning != null }) {
                            Text("疑似重复的明细需逐笔勾选，全选会跳过这些记录。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    items(preview.lines, key = { it.record.syncId }) { line ->
                        ImportLine(line, line.record.syncId in selected, !busy) { session.toggle(line.record.syncId) }
                    }
                }
            }
        }
        if (preview != null && preview.lines.isNotEmpty()) {
            Surface(shadowElevation = 4.dp, color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("支出 ¥${total(chosen, "expense")}", style = MaterialTheme.typography.bodyMedium)
                        Text("收入 ¥${total(chosen, "income")}", style = MaterialTheme.typography.bodyMedium)
                    }
                    if (!canSave && chosen.isNotEmpty() && !busy) {
                        Text("请先选择有效的入账账户和分类", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    Button(onClick = { session.confirm(ImportTarget(account?.syncId, expense?.syncId, income?.syncId)) },
                        enabled = canSave, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small) {
                        Text(if (session.saving) "正在导入…" else "确认导入 ${chosen.size} 笔")
                    }
                }
            }
        }
    }
}

private fun total(rows: List<PreviewLine>, type: String) = rows.asSequence().map { it.record }
    .filter { it.type == type }.sumOf { BigDecimal.valueOf(it.cents, 2) }.setScale(2).toPlainString()

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ImportDates(period: ImportPeriod, enabled: Boolean, onPick: (ImportPeriod) -> Unit) {
    var range by rememberSaveable { mutableStateOf(period.start != period.end) }
    var picker by remember { mutableStateOf<String?>(null) }
    val isRange = range || period.start != period.end
    Column {
        Text("交易日期", style = MaterialTheme.typography.titleMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!isRange, {
                range = false
                onPick(ImportPeriod(period.start, period.start))
            }, label = { Text("单日") }, enabled = enabled)
            FilterChip(isRange, { range = true }, label = { Text("日期范围") }, enabled = enabled)
            TextButton(onClick = {
                val month = YearMonth.now()
                range = true
                onPick(ImportPeriod(month.atDay(1), month.atEndOfMonth()))
            }, enabled = enabled) { Text("本月") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { picker = "from" }, enabled = enabled, modifier = Modifier.weight(1f),
                shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 12.dp)) {
                if (!isRange) Icon(Icons.Default.CalendarMonth, null, Modifier.padding(end = 8.dp))
                Text(period.start.toString())
            }
            if (isRange) OutlinedButton(onClick = { picker = "to" }, enabled = enabled, modifier = Modifier.weight(1f),
                shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 12.dp)) {
                Text(period.end.toString())
            }
        }
    }
    val context = LocalContext.current
    picker?.let { field ->
        DisposableEffect(field) {
            val initial = if (field == "from") period.start else period.end
            val dialog = DatePickerDialog(context, { _, y, m, d ->
                val day = LocalDate.of(y, m + 1, d)
                val next = when {
                    !isRange -> ImportPeriod(day, day)
                    field == "from" -> ImportPeriod(day, maxOf(period.end, day))
                    else -> ImportPeriod(minOf(period.start, day), day)
                }
                onPick(next)
            }, initial.year, initial.monthValue - 1, initial.dayOfMonth)
            dialog.setOnDismissListener { picker = null }
            dialog.show()
            onDispose { dialog.dismiss() }
        }
    }
}

@Composable
private fun FileInstructions(onPick: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = onPick, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = MaterialTheme.shapes.small) {
            Icon(Icons.Default.FileOpen, null)
            Spacer(Modifier.width(8.dp))
            Text("选择微信或支付宝账单")
        }
        Text("支持 CSV、XLSX 和 ZIP。原文件和解压密码只在手机上使用，确认后才会同步选中的明细。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("如何获取账单", style = MaterialTheme.typography.titleMedium)
                Text("微信支付", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
                Text("我 → 服务 → 钱包 → 账单 → 常见问题 → 下载账单，选择用于个人对账。", style = MaterialTheme.typography.bodyMedium)
                Text("支付宝", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
                Text("我的 → 账单 → 右上角更多 → 开具交易流水证明，选择用于个人对账。", style = MaterialTheme.typography.bodyMedium)
                Text("导出时选好包含目标日期的时间段，将邮件附件保存到手机。每次选择一份账单。", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun PreviewSummary(file: ImportDocument, preview: BillPreview, enabled: Boolean, onPeriod: (ImportPeriod) -> Unit) {
    val start = file.firstDay
    val end = file.lastDay
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("${preview.source.label} · 可选 ${preview.lines.size} 笔", style = MaterialTheme.typography.titleMedium)
            Text("已跳过重复 ${preview.duplicates} 笔 · 日期范围外 ${preview.outside} 笔", style = MaterialTheme.typography.bodySmall)
            if (preview.skipped.isNotEmpty()) {
                Text("不导入：" + preview.skipped.entries.joinToString("、") { "${it.key.label} ${it.value} 笔" },
                    style = MaterialTheme.typography.bodySmall)
            }
            if (preview.lines.isEmpty()) Text("所选日期没有可导入的交易。", style = MaterialTheme.typography.bodyMedium)
            if (start != null && end != null && (start !in preview.period || end !in preview.period)) {
                TextButton(enabled = enabled, onClick = { onPeriod(ImportPeriod(start, end)) }) {
                    Text(if (start == end) "查看 $start" else "查看全部日期  $start 至 $end")
                }
            }
        }
    }
}

@Composable
private fun ImportChoice(label: String, current: String?, options: List<Pair<String, String>>, enabled: Boolean, onPick: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small, enabled = enabled) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Text(current ?: "请选择", modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("更改")
    }
    if (expanded) AlertDialog(
        onDismissRequest = { expanded = false }, title = { Text(label) },
        text = {
            LazyColumn(Modifier.heightIn(max = 340.dp)) {
                if (options.isEmpty()) item { Text("暂无可用选项，请先同步或在设置中添加。") }
                items(options) { option ->
                    TextButton(modifier = Modifier.fillMaxWidth(), onClick = {
                        onPick(option.first)
                        expanded = false
                    }) { Text(option.second) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { expanded = false }) { Text("取消") } },
    )
}

private val importTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

@Composable
private fun ImportLine(line: PreviewLine, selected: Boolean, enabled: Boolean, toggle: () -> Unit) {
    val row = line.record
    val sign = if (row.type == "expense") "−" else "+"
    Row(Modifier.fillMaxWidth().toggleable(selected, enabled, Role.Checkbox) { toggle() }.padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = selected, onCheckedChange = null, enabled = enabled)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(row.detail, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(row.time.format(importTime), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (line.warning != null) Text("疑似重复 · ${line.warning}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.width(8.dp))
        Text("$sign¥${BigDecimal.valueOf(row.cents, 2).toPlainString()}", fontWeight = FontWeight.SemiBold,
            color = if (row.type == "income") MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun ImportFinished(result: ImportResult, onNext: () -> Unit, onView: (YearMonth) -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("已导入 ${result.inserted} 笔", style = MaterialTheme.typography.headlineSmall)
        if (result.skipped > 0) Text("写入时发现 ${result.skipped} 笔新增的重复或疑似重复记录，已跳过。")
        result.lastDay?.let { day ->
            Text("已保存在手机上，联网后自动同步。每笔交易保留原来的日期。")
            Button(onClick = { onView(YearMonth.from(day)) }, modifier = Modifier.fillMaxWidth()) {
                Text("查看 ${day.year} 年 ${day.monthValue} 月账单")
            }
        }
        OutlinedButton(onClick = onNext, modifier = Modifier.fillMaxWidth()) { Text("继续导入其他账单") }
    }
}
