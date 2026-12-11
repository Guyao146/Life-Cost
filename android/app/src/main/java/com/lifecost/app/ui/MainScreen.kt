package com.lifecost.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PieChart
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Wallet
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DisplayMode
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.lifecost.app.capture.AutoCaptureService
import com.lifecost.app.capture.CapturePrefs
import com.lifecost.app.data.AccountEntity
import com.lifecost.app.data.CategoryEntity
import com.lifecost.app.data.CategoryStatRow
import com.lifecost.app.data.SummaryRow
import com.lifecost.app.data.TxWithInfo
import com.lifecost.app.notify.ReminderSettings
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 主界面：账单 / 统计 双 Tab + 底部导航，HyperOS 风格（大圆角卡片、动态色、边到边） */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    vm: MainViewModel,
    onLogout: () -> Unit,
) {
    var tab by remember { mutableStateOf(0) }
    var showAddSheet by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }

    val syncLabel by vm.syncLabel.collectAsState()
    val pending by vm.pendingCount.collectAsState()

    Scaffold(
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("LifeCost", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(
                        if (pending > 0) "$syncLabel · $pending 条待同步" else syncLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row {
                    IconButton(onClick = { vm.refreshAll() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新")
                    }
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Default.Settings, contentDescription = "设置")
                    }
                }
            }
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAddSheet = true },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                shape = CircleShape,
            ) { Icon(Icons.Default.Add, "记一笔") }
        },
    ) { padding ->
        Column(Modifier.padding(padding)) {
            TabRow(selectedTabIndex = tab, containerColor = Color.Transparent) {
                Tab(tab == 0, onClick = { tab = 0 }, text = { Text("账单") })
                Tab(tab == 1, onClick = { tab = 1; vm.backgroundSync() }, text = { Text("统计") })
                Tab(tab == 2, onClick = { tab = 2 }, text = { Text("库存") })
            }
            if (tab == 0) BillTab(vm) else if (tab == 1) StatsTab(vm) else InventoryScreen(vm)
        }
    }

    if (showAddSheet) {
        AddTransactionSheet(
            vm = vm,
            onDismiss = { showAddSheet = false },
        )
    }
    if (showSettings) {
        SettingsDialog(vm, onDismiss = { showSettings = false }, onLogout = onLogout)
    }
}

// ==================== 账单 Tab ====================
@Composable
fun BillTab(vm: MainViewModel) {
    val txs by vm.transactions.collectAsState()
    val accounts by vm.accounts.collectAsState()
    val summary by vm.billSummary.collectAsState()
    val month by vm.filterMonth.collectAsState()
    val accountFilter by vm.filterAccount.collectAsState()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 月度汇总卡片
        item {
            enterBlock {
                Card(
                    shape = MaterialTheme.shapes.medium,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(20.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        SummaryCell("收入", "+${fmt(summary.income)}", MaterialTheme.colorScheme.tertiary)
                        SummaryCell("支出", "-${fmt(summary.expense)}", MaterialTheme.colorScheme.error)
                        SummaryCell("结余", fmt(summary.income - summary.expense), MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
        // 筛选行
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                FilterChipMonth(month, onPick = { vm.filterMonth.value = it }, modifier = Modifier.weight(1f))
                FilterChipAccount(accounts, accountFilter, onPick = { vm.filterAccount.value = it }, modifier = Modifier.weight(1f))
            }
        }
        // 明细
        if (txs.isEmpty()) {
            item { EmptyHint("本月还没有记录\n点右下角 + 记一笔") }
        } else {
            itemsIndexed(txs) { index, tx ->
                staggerEnter(index) {
                    TxRow(tx) { vm.deleteTransaction(tx.localId) }
                }
            }
        }
    }
}

@Composable
fun SummaryCell(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = color)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilterChipMonth(current: String, onPick: (String) -> Unit, modifier: Modifier) {
    var showDialog by remember { mutableStateOf(false) }
    Card(
        modifier = modifier.clickable { showDialog = true },
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Text(
            "${current.substring(0, 4)}年${current.substring(5, 7)}月",
            modifier = Modifier.padding(12.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    if (showDialog) {
        DatePickerDialog(
            onDismissRequest = { showDialog = false },
            confirmButton = {
                TextButton(onClick = { showDialog = false }) { Text("关闭") }
            },
        ) {
            val state = rememberDatePickerState(initialDisplayMode = DisplayMode.Input)
            Text("选择月份（如 2026-12-01 任一天）", modifier = Modifier.padding(16.dp))
            // 简化：直接用文本输入月份
            var text by remember { mutableStateOf(current) }
            OutlinedTextField(value = text, onValueChange = { text = it }, label = { Text("YYYY-MM") }, modifier = Modifier.padding(horizontal = 16.dp))
            TextButton(
                onClick = {
                    if (Regex("""^\d{4}-\d{2}$""").matches(text)) onPick(text)
                    showDialog = false
                },
                modifier = Modifier.align(Alignment.End).padding(8.dp),
            ) { Text("确定") }
        }
    }
}

@Composable
fun FilterChipAccount(accounts: List<AccountEntity>, current: Int, onPick: (Int) -> Unit, modifier: Modifier) {
    var expanded by remember { mutableStateOf(false) }
    val label = if (current == 0) "全部账户" else accounts.find { it.id == current }?.name ?: "全部账户"
    Box(modifier) {
        Card(
            modifier = Modifier.fillMaxWidth().clickable { expanded = true },
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        ) {
            Text(label, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
        }
        if (expanded) {
            AlertDialog(
                onDismissRequest = { expanded = false },
                confirmButton = { TextButton(onClick = { expanded = false }) { Text("关闭") } },
                title = { Text("选择账户") },
                text = {
                    Column {
        Option_row("全部账户", current == 0) { onPick(0); expanded = false }
                        accounts.forEach { a ->
                            Option_row(a.name, current == a.id) { onPick(a.id); expanded = false }
                        }
                    }
                },
            )
        }
    }
}

@Composable
fun Option_row(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        if (selected) "● $label" else "○ $label",
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
fun TxRow(tx: TxWithInfo, onDelete: () -> Unit) {
    var confirmDelete by remember { mutableStateOf(false) }
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize()
            .clickable { confirmDelete = true },
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(42.dp)
                    .background(Color(android.graphics.Color.parseColor(tx.categoryColor ?: "#64748B")), MaterialTheme.shapes.medium),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    (tx.categoryName ?: "?").take(1),
                    color = Color.White, fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(tx.categoryName ?: "未分类", fontWeight = FontWeight.SemiBold)
                Text(
                    listOf(tx.date, tx.accountName, tx.description.takeIf { it.isNotBlank() })
                        .filterNotNull().joinToString(" · "),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Text(
                (if (tx.type == "income") "+" else "-") + fmt(tx.amount),
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                color = if (tx.type == "income") MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
            )
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除这条记录？") },
            text = { Text("${tx.categoryName} ${fmt(tx.amount)} 元") },
            confirmButton = {
                TextButton(onClick = { onDelete(); confirmDelete = false }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } },
        )
    }
}

// ==================== 统计 Tab ====================
@Composable
fun StatsTab(vm: MainViewModel) {
    val summary by vm.statsSummary.collectAsState()
    val catStats by vm.catStats.collectAsState()
    val accounts by vm.accounts.collectAsState()
    val month by vm.statMonth.collectAsState()

    val total = catStats.sumOf { it.total }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card(
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(20.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    SummaryCell("收入", "+${fmt(summary.income)}", MaterialTheme.colorScheme.tertiary)
                    SummaryCell("支出", "-${fmt(summary.expense)}", MaterialTheme.colorScheme.error)
                    SummaryCell("结余", fmt(summary.income - summary.expense), MaterialTheme.colorScheme.onSurface)
                }
            }
        }
        item {
            FilterChipMonth(month, onPick = { vm.statMonth.value = it }, modifier = Modifier.fillMaxWidth())
        }
        item {
            Card(
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
                Column(Modifier.padding(20.dp)) {
                    Text("支出分类", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(12.dp))
                    if (catStats.isEmpty()) EmptyHint("暂无支出数据")
                    catStats.forEach { s ->
                        CategoryBar(s, total)
                        Spacer(Modifier.height(10.dp))
                    }
                }
            }
        }
        item {
            Card(
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
                Column(Modifier.padding(20.dp)) {
                    Text("账户余额", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    accounts.forEach { a ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Wallet, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(a.name)
                            }
                            Text(fmt(a.balance), fontWeight = FontWeight.Bold)
                        }
                    }
                    if (accounts.isEmpty()) EmptyHint("暂无账户")
                }
            }
        }
    }
}

@Composable
fun CategoryBar(s: CategoryStatRow, total: Double) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(s.name ?: "未分类", style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(fmt(s.total), fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                Text(
                    if (total > 0) "  ${(s.total / total * 100).toInt()}%" else "  0%",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        LinearProgressIndicator(
            progress = { if (total > 0) (s.total / total).toFloat() else 0f },
            modifier = Modifier.fillMaxWidth().height(8.dp),
            color = Color(android.graphics.Color.parseColor(s.color ?: "#64748B")),
            trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        )
    }
}

// ==================== 记账 BottomSheet ====================
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun AddTransactionSheet(vm: MainViewModel, onDismiss: () -> Unit) {
    val categories by vm.categories.collectAsState()
    val accounts by vm.accounts.collectAsState()

    var type by remember { mutableStateOf("expense") }
    var amount by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var date by remember { mutableStateOf(MainViewModel.today()) }
    var categoryId by remember { mutableStateOf(0) }
    var accountId by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf("") }

    val visibleCats = categories.filter { it.type == type }
    if (categoryId == 0 || visibleCats.none { it.id == categoryId }) categoryId = visibleCats.firstOrNull()?.id ?: 0
    if (accountId == 0) accountId = accounts.firstOrNull()?.id ?: 0

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState()),
        ) {
            // 收支切换（SegmentedButton，HyperOS 常用控件）
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = type == "expense",
                    onClick = { type = "expense" },
                    shape = SegmentedButtonDefaults.itemShape(0, 2),
                ) { Text("支出") }
                SegmentedButton(
                    selected = type == "income",
                    onClick = { type = "income" },
                    shape = SegmentedButtonDefaults.itemShape(1, 2),
                ) { Text("收入") }
            }
            Spacer(Modifier.height(16.dp))

            // 分类 chips
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                visibleCats.forEach { c ->
                    val selected = categoryId == c.id
                    Text(
                        c.name,
                        modifier = Modifier
                            .clickable { categoryId = c.id }
                            .background(
                                if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                                RoundedCornerShape(50),
                            )
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))

            OutlinedTextField(
                value = amount, onValueChange = { amount = it },
                label = { Text("金额") },
                prefix = { Text("¥") },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth(), singleLine = true,
            )
            Spacer(Modifier.height(12.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                // 账户选择（点击卡片弹窗选择，避免 readOnly 文本框与 clickable 冲突）
                var acctExpanded by remember { mutableStateOf(false) }
                var showAcctDialog by remember { mutableStateOf(false) }
                Box(Modifier.weight(1f)) {
                    Card(
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                        modifier = Modifier.fillMaxWidth().clickable { showAcctDialog = true },
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text("账户", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                accounts.find { it.id == accountId }?.name ?: "请选择",
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                    if (showAcctDialog) {
                        AlertDialog(
                            onDismissRequest = { showAcctDialog = false },
                            confirmButton = { TextButton(onClick = { showAcctDialog = false }) { Text("关闭") } },
                            title = { Text("选择账户") },
                            text = {
                                Column {
                                    accounts.forEach { a ->
                                        Option_row(a.name, accountId == a.id) { accountId = a.id; showAcctDialog = false }
                                    }
                                }
                            },
                        )
                    }
                }
                // 日期
                OutlinedTextField(
                    value = date, onValueChange = { date = it },
                    label = { Text("日期 YYYY-MM-DD") },
                    modifier = Modifier.weight(1f), singleLine = true,
                )
            }
            Spacer(Modifier.height(12.dp))

            OutlinedTextField(
                value = note, onValueChange = { note = it },
                label = { Text("备注（可选）") },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
            )
            Spacer(Modifier.height(8.dp))
            if (error.isNotEmpty()) {
                Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
            }

            Button(
                onClick = {
                    val amt = amount.toDoubleOrNull()
                    if (amt == null || amt <= 0) { error = "请输入正确金额"; return@Button }
                    if (categoryId == 0) { error = "请选择分类"; return@Button }
                    if (!Regex("""^\d{4}-\d{2}-\d{2}$""").matches(date)) { error = "日期格式 YYYY-MM-DD"; return@Button }
                    vm.addTransaction(accountId, categoryId, type, amt, note.trim(), date)
                    onDismiss()
                },
                modifier = Modifier.fillMaxWidth().height(52.dp).padding(bottom = 24.dp),
            ) { Text("保存", fontSize = 16.sp) }
        }
    }
}

// ==================== 设置 ====================
@Composable
fun SettingsDialog(vm: MainViewModel, onDismiss: () -> Unit, onLogout: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var confirmLogout by remember { mutableStateOf(false) }
    var reminderOn by remember { mutableStateOf(ReminderSettings.isEnabled(ctx)) }
    var showTimePicker by remember { mutableStateOf(false) }
    var pendingEnable by remember { mutableStateOf(false) }
    var captureMaster by remember { mutableStateOf(CapturePrefs.masterEnabled(ctx)) }
    var listenerOk by remember { mutableStateOf(CapturePrefs.listenerEnabled(ctx)) }
    var wechatOn by remember { mutableStateOf(CapturePrefs.wechatEnabled(ctx)) }
    var alipayOn by remember { mutableStateOf(CapturePrefs.alipayEnabled(ctx)) }

    val permissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted && pendingEnable) {
            ReminderSettings.setEnabled(ctx, true)
            reminderOn = true
        }
        pendingEnable = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        title = { Text("设置") },
        text = {
            Column {
                Text("LifeCost v1.2", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                // ---- 每日记账提醒（支持焦点通知的设备会显示为超级岛/状态栏胶囊）----
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("每日记账提醒", fontWeight = FontWeight.SemiBold)
                        Text(
                            if (reminderOn)
                                "每天 %02d:%02d".format(ReminderSettings.hour(ctx), ReminderSettings.minute(ctx)) + " 提醒记一笔"
                            else "未开启",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    androidx.compose.material3.Switch(
                        checked = reminderOn,
                        onCheckedChange = { on ->
                            when {
                                !on -> {
                                    ReminderSettings.setEnabled(ctx, false)
                                    reminderOn = false
                                }
                                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                                    == PackageManager.PERMISSION_GRANTED -> {
                                    ReminderSettings.setEnabled(ctx, true)
                                    reminderOn = true
                                }
                                else -> {
                                    pendingEnable = true
                                    permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            }
                        },
                    )
                }
                if (reminderOn) {
                    TextButton(onClick = { showTimePicker = true }) { Text("修改提醒时间") }
                    // 保活状态提示：HyperOS 省电策略可能推迟提醒，引导用户豁免电池优化
                    if (ReminderSettings.aliveStatus(ctx) == "battery") {
                        Text(
                            "⚠️ 系统省电策略可能推迟提醒（小米设备常见）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        TextButton(onClick = { ReminderSettings.openBatterySettings(ctx) }) {
                            Text("申请忽略电池优化")
                        }
                        TextButton(onClick = { ReminderSettings.openAutoStartPage(ctx) }) {
                            Text("自启动管理（小米）")
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                // ---- 自动记账（支付通知采集） ----
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("自动记账", fontWeight = FontWeight.SemiBold)
                        Text(
                            when {
                                !captureMaster -> "监听支付通知自动入账（未开启）"
                                !listenerOk -> "需在系统设置授予「通知使用权」"
                                else -> "微信/支付宝支付通知自动记一笔"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    androidx.compose.material3.Switch(
                        checked = captureMaster,
                        onCheckedChange = { on ->
                            captureMaster = on
                            CapturePrefs.setMaster(ctx, on)
                            if (on && !CapturePrefs.listenerEnabled(ctx)) {
                                listenerOk = false
                                AutoCaptureService.openListenerSettings(ctx)
                            } else {
                                listenerOk = CapturePrefs.listenerEnabled(ctx)
                            }
                        },
                    )
                }
                if (captureMaster && !listenerOk) {
                    TextButton(onClick = { AutoCaptureService.openListenerSettings(ctx) }) {
                        Text("去授予「通知使用权」")
                    }
                }
                if (captureMaster && listenerOk) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("微信", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        androidx.compose.material3.Switch(
                            checked = wechatOn,
                            onCheckedChange = { wechatOn = it; CapturePrefs.setWechat(ctx, it) },
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("支付宝", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        androidx.compose.material3.Switch(
                            checked = alipayOn,
                            onCheckedChange = { alipayOn = it; CapturePrefs.setAlipay(ctx, it) },
                        )
                    }
                    Text(
                        "· 金额解析不了的通知会跳过，不会记错\n· 自动记账带「自动」前缀，方便核对",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text("· 数据离线优先，联网自动同步\n· 服务器地址在登录页修改", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(16.dp))
                TextButton(onClick = { confirmLogout = true }) {
                    Text("退出登录", color = MaterialTheme.colorScheme.error)
                }
            }
        },
    )
    if (showTimePicker) {
        val tpState = androidx.compose.material3.rememberTimePickerState(
            initialHour = ReminderSettings.hour(ctx),
            initialMinute = ReminderSettings.minute(ctx),
            is24Hour = true,
        )
        AlertDialog(
            onDismissRequest = { showTimePicker = false },
            title = { Text("提醒时间") },
            text = { androidx.compose.material3.TimePicker(state = tpState) },
            confirmButton = {
                TextButton(onClick = {
                    ReminderSettings.setTime(ctx, tpState.hour, tpState.minute)
                    reminderOn = ReminderSettings.isEnabled(ctx)
                    showTimePicker = false
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { showTimePicker = false }) { Text("取消") } },
        )
    }
    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text("退出登录？") },
            text = { Text("本地离线数据将被清空，云端数据保留。") },
            confirmButton = {
                TextButton(onClick = { vm.logout(); onLogout() }) {
                    Text("退出", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text("取消") } },
        )
    }
}

@Composable
fun EmptyHint(text: String) {
    Text(
        text,
        modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
        textAlign = TextAlign.Center,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

fun fmt(n: Double): String = String.format(java.util.Locale.CHINA, "%,.2f", n)
