package com.lifecost.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Wallet
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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

/** 主界面：账单 / 统计 双 Tab + 底部导航，HyperOS 风格（大圆角卡片、动态色、边到边） */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    vm: MainViewModel,
    onLogout: () -> Unit,
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var billDraft by remember { mutableStateOf<BillDraft?>(null) }
    var showSettings by remember { mutableStateOf(false) }

    val syncLabel by vm.syncLabel.collectAsState()
    val pending by vm.pendingCount.collectAsState()
    val context = LocalContext.current
    val message by vm.toast.collectAsState()
    val resolver = context.applicationContext.contentResolver
    val fileName by vm.billExport.fileName.collectAsState()
    val createDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri == null) vm.billExport.finish(null)
        else vm.billExport.finish { resolver.openOutputStream(uri, "wt") }
    }
    LaunchedEffect(vm, fileName) {
        vm.billExport.chooseFile { createDocument.launch(it) }
    }
    LaunchedEffect(message) {
        message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            vm.toast.compareAndSet(it, null)
        }
    }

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
                Column(Modifier.weight(1f)) {
                    Text("LifeCost", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(
                        if (pending > 0) "$syncLabel · $pending 条待同步" else syncLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row {
                    QrLoginButton(vm)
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
            if (tab != 2) {
                FloatingActionButton(
                    onClick = {
                        val filter = vm.billFilter.value.takeIf { tab == 0 }
                        billDraft = BillDraft(type = filter?.type ?: "expense", accountId = filter?.accountId ?: 0)
                    },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    shape = CircleShape,
                ) { Icon(Icons.Default.Add, "记一笔") }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding)) {
            PrimaryTabRow(selectedTabIndex = tab, containerColor = Color.Transparent) {
                Tab(tab == 0, onClick = { tab = 0 }, text = { Text("账单") })
                Tab(tab == 1, onClick = { tab = 1; vm.backgroundSync() }, text = { Text("统计") })
                Tab(tab == 2, onClick = { tab = 2 }, text = { Text("库存") })
            }
            when (tab) {
                0 -> BillTab(vm) { billDraft = it }
                1 -> StatsTab(vm)
                else -> InventoryScreen(vm)
            }
        }
    }

    billDraft?.let { draft ->
        val categories by vm.categories.collectAsState()
        val accounts by vm.accounts.collectAsState()
        val saving by vm.saving.collectAsState()
        TransactionSheet(
            draft, accounts, categories, saving,
            onSave = { if (billDraft != null) vm.saveBill(it) { billDraft = null } },
            onDismiss = { billDraft = null },
        )
    }
    if (showSettings) {
        SettingsDialog(vm, onDismiss = { showSettings = false }, onLogout = onLogout)
    }
}

// ==================== 账单 Tab ====================
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BillTab(vm: MainViewModel, onEdit: (BillDraft) -> Unit) {
    val filter by vm.billFilter.collectAsState()
    val results by vm.bills.collectAsState()
    val current = results?.takeIf { it.filter == filter }
    val accounts by vm.accounts.collectAsState()
    val exporting by vm.billExport.busy.collectAsState()
    val saving by vm.saving.collectAsState()
    var showExport by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<TxWithInfo?>(null) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            EnterBlock { SummaryCard(current?.summary) }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                FilterChipMonth(filter.month, onPick = { vm.billFilter.value = filter.copy(month = it) }, modifier = Modifier.weight(1f))
                FilterChipAccount(accounts, filter.accountId, onPick = { vm.billFilter.value = filter.copy(accountId = it) }, modifier = Modifier.weight(1f))
            }
        }
        item {
            OutlinedTextField(
                value = filter.keyword,
                onValueChange = { vm.billFilter.value = filter.copy(keyword = it) },
                label = { Text("搜索备注、分类、账户") },
                leadingIcon = { Icon(Icons.Default.Search, null) },
                trailingIcon = {
                    if (filter.keyword.isNotEmpty()) {
                        IconButton(onClick = { vm.billFilter.value = filter.copy(keyword = "") }) {
                            Icon(Icons.Default.Clear, "清空搜索")
                        }
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            BillTypePicker(filter.type, includeAll = true) { vm.billFilter.value = filter.copy(type = it) }
        }
        item {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    if (current == null) "正在查询…" else "共 ${current.rows.size} 笔",
                    modifier = Modifier.align(Alignment.CenterVertically),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (filter.hasFilters) {
                    TextButton(onClick = { vm.billFilter.value = BillFilter(filter.month) }) { Text("清除筛选") }
                }
                TextButton(enabled = !exporting && !saving, onClick = {
                    vm.billImport.open(java.time.YearMonth.parse(filter.month))
                }) { Text("导入账单") }
                TextButton(enabled = !exporting, onClick = { showExport = true }) {
                    Text(if (exporting) "导出中…" else "导出 CSV")
                }
            }
        }
        if (current != null && current.rows.isEmpty()) {
            item { EmptyHint(if (filter.hasFilters) "没有匹配的账单\n试试清除筛选或更换月份" else "所选月份还没有账单\n点右下角 + 记一笔") }
        } else if (current != null) {
            itemsIndexed(current.rows, key = { _, bill -> bill.localId }) { index, tx ->
                StaggerEnter(index) {
                    TxRow(
                        tx,
                        onEdit = { onEdit(tx.toBillDraft()) },
                        onCopy = { onEdit(tx.toBillDraft(copyDate = MainViewModel.today())) },
                        onDelete = { deleting = tx },
                    )
                }
            }
        }
    }

    if (vm.billImport.visible) {
        val categories by vm.categories.collectAsState()
        BillImportScreen(vm.billImport, accounts, categories) { month ->
            vm.billFilter.value = BillFilter(month.toString())
            vm.billImport.close()
        }
    }
    if (showExport) {
        AlertDialog(
            onDismissRequest = { showExport = false },
            title = { Text("导出 CSV") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("包含未同步账单和同步状态。请选择安全的保存位置。")
                    TextButton(
                        enabled = !exporting && !current?.rows.isNullOrEmpty(),
                        onClick = {
                            showExport = false
                            current?.let { vm.billExport.current(it) }
                        },
                    ) { Text("当前结果（${current?.rows?.size ?: 0} 笔）") }
                    TextButton(
                        enabled = !exporting,
                        onClick = {
                            showExport = false
                            vm.billExport.all()
                        },
                    ) { Text("全部本地账单（不限月份和筛选）") }
                }
            },
            confirmButton = { TextButton(onClick = { showExport = false }) { Text("取消") } },
        )
    }
    deleting?.let { tx ->
        AlertDialog(
            onDismissRequest = { if (!saving) deleting = null },
            title = { Text("删除这条账单？") },
            text = { Text("${tx.date} · ${tx.categoryName ?: "未分类"} · ${fmt(tx.amount)} 元") },
            confirmButton = {
                TextButton(enabled = !saving, onClick = { vm.deleteTransaction(tx.localId) { deleting = null } }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(enabled = !saving, onClick = { deleting = null }) { Text("取消") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SummaryCard(summary: SummaryRow?) {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        FlowRow(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceAround,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SummaryCell("收入", summary?.let { "+${fmt(it.income)}" } ?: "—", MaterialTheme.colorScheme.tertiary)
            SummaryCell("支出", summary?.let { "-${fmt(it.expense)}" } ?: "—", MaterialTheme.colorScheme.error)
            SummaryCell("结余", summary?.let { fmt(it.income - it.expense) } ?: "—", MaterialTheme.colorScheme.onSurface)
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
        var text by remember { mutableStateOf(current) }
        val valid = parseMonth(text) != null
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text("选择月份") },
            text = {
                OutlinedTextField(value = text, onValueChange = { text = it }, label = { Text("YYYY-MM") },
                    singleLine = true, isError = !valid)
            },
            confirmButton = {
                TextButton(enabled = valid, onClick = { onPick(text.trim()); showDialog = false }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { showDialog = false }) { Text("取消") } },
        )
    }
}

@Composable
fun FilterChipAccount(
    accounts: List<AccountEntity>,
    current: Int,
    onPick: (Int) -> Unit,
    modifier: Modifier,
    includeAll: Boolean = true,
    enabled: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    val label = when {
        includeAll && current == 0 -> "全部账户"
        else -> accounts.find { it.id == current }?.name ?: "请选择账户"
    }
    Box(modifier) {
        Card(
            modifier = Modifier.fillMaxWidth().clickable(enabled = enabled) { expanded = true },
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        ) {
            Text(
                if (includeAll) label else "账户 · $label",
                modifier = Modifier.padding(12.dp),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (expanded) {
            AlertDialog(
                onDismissRequest = { expanded = false },
                confirmButton = { TextButton(onClick = { expanded = false }) { Text("关闭") } },
                title = { Text("选择账户") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        if (includeAll) OptionRow("全部账户", current == 0) { onPick(0); expanded = false }
                        if (accounts.isEmpty()) EmptyHint("暂无账户，可在设置中添加账户或刷新同步")
                        accounts.forEach { account ->
                            OptionRow(account.name, current == account.id) { onPick(account.id); expanded = false }
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun OptionRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        if (selected) "● $label" else "○ $label",
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TxRow(tx: TxWithInfo, onEdit: () -> Unit, onCopy: () -> Unit, onDelete: () -> Unit) {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.fillMaxWidth().clickable(onClick = onEdit).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(42.dp)
                    .background(categoryColor(tx.categoryColor), MaterialTheme.shapes.medium),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    (tx.categoryName ?: "?").take(1),
                    color = Color.White, fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(tx.categoryName ?: "未分类", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(end = 8.dp))
                    Text(
                        (if (tx.type == "income") "+" else "-") + fmt(tx.amount),
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        color = if (tx.type == "income") MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    listOfNotNull(tx.date, tx.accountName, if (tx.pendingSync != 0) "未同步" else null).joinToString(" · "),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (tx.description.isNotBlank()) {
                    Text(tx.description, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onEdit) { Text("编辑") }
            TextButton(onClick = onCopy) { Text("复制") }
            TextButton(onClick = onDelete) { Text("删除", color = MaterialTheme.colorScheme.error) }
        }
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
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { SummaryCard(summary) }
        item {
            FilterChipMonth(month, onPick = { vm.statMonth.value = it }, modifier = Modifier.fillMaxWidth())
        }
        item { MonthlyBudgetCard(month, summary.expense, vm) }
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
                            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Wallet, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(a.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
            Text(s.name ?: "未分类", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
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
            color = categoryColor(s.color),
            trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        )
    }
}

// ==================== 记账 BottomSheet ====================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BillTypePicker(type: String?, includeAll: Boolean, enabled: Boolean = true, onPick: (String?) -> Unit) {
    val options = if (includeAll) listOf(null, "expense", "income") else listOf("expense", "income")
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, option ->
            SegmentedButton(
                selected = type == option,
                enabled = enabled,
                onClick = { onPick(option) },
                shape = SegmentedButtonDefaults.itemShape(index, options.size),
            ) {
                Text(when (option) {
                    "expense" -> "支出"
                    "income" -> "收入"
                    else -> "全部"
                })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun TransactionSheet(
    initial: BillDraft,
    accounts: List<AccountEntity>,
    categories: List<CategoryEntity>,
    saving: Boolean,
    onSave: (BillDraft) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(initial) { mutableStateOf(initial) }
    val visibleCats = categories.filter { it.type == draft.type }
    val error = draft.error(accounts, categories)
    LaunchedEffect(accounts, visibleCats) {
        if (initial.localId == null && !initial.isCopy) {
            if (draft.accountId == 0 && accounts.isNotEmpty()) draft = draft.copy(accountId = accounts.first().id)
            if (draft.categoryId == 0 && visibleCats.isNotEmpty()) draft = draft.copy(categoryId = visibleCats.first().id)
        }
    }
    ModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val title = when {
                initial.isCopy -> "复制账单"
                initial.localId != null -> "编辑账单"
                else -> "记一笔"
            }
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            BillTypePicker(draft.type, includeAll = false, enabled = !saving) { type ->
                if (type != null && type != draft.type) {
                    draft = draft.copy(type = type, categoryId = categories.firstOrNull { it.type == type }?.id ?: 0)
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                visibleCats.forEach { category ->
                    FilterChip(
                        selected = draft.categoryId == category.id,
                        enabled = !saving,
                        onClick = { draft = draft.copy(categoryId = category.id) },
                        label = { Text(category.name) },
                    )
                }
            }
            OutlinedTextField(
                value = draft.amount, onValueChange = { draft = draft.copy(amount = it) },
                enabled = !saving,
                label = { Text("金额（最多两位小数）") },
                prefix = { Text("¥") },
                isError = draft.amount.isNotEmpty() && parseAmount(draft.amount) == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth(), singleLine = true,
            )
            FilterChipAccount(
                accounts, draft.accountId, onPick = { draft = draft.copy(accountId = it) },
                modifier = Modifier.fillMaxWidth(), includeAll = false, enabled = !saving,
            )
            OutlinedTextField(
                value = draft.date, onValueChange = { draft = draft.copy(date = it) },
                enabled = !saving,
                label = { Text("日期 YYYY-MM-DD") },
                isError = parseDay(draft.date) == null,
                modifier = Modifier.fillMaxWidth(), singleLine = true,
            )
            OutlinedTextField(
                value = draft.description, onValueChange = { draft = draft.copy(description = it) },
                enabled = !saving,
                label = { Text("备注（可选）") },
                modifier = Modifier.fillMaxWidth(), maxLines = 3,
            )
            if (error != null) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            Button(
                enabled = error == null && !saving,
                onClick = { onSave(draft) },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text(if (saving) "保存中…" else if (initial.isCopy) "保存为新账单" else "保存", fontSize = 16.sp) }
        }
    }
}

@Composable
private fun CaptureAccountPicker(owner: Long, group: CapturePrefs.SourceGroup, accounts: List<AccountEntity>) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var bound by remember(owner, group.id) { mutableStateOf(CapturePrefs.boundAccount(context, owner, group.id)) }
    var expanded by remember(owner, group.id) { mutableStateOf(false) }
    val account = CapturePrefs.resolveAccount(group.id, bound, accounts)
    val label = when {
        account == null -> "账户不可用，已暂停 · 重新选择"
        bound == null -> "自动选择 · ${account.name}"
        else -> account.name
    }
    TextButton(onClick = { expanded = true }) {
        Text("入账账户 · $label", color = if (account == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
    }
    if (expanded) {
        fun select(syncId: String?) {
            CapturePrefs.bindAccount(context, owner, group.id, syncId)
            bound = syncId
            expanded = false
        }
        AlertDialog(
            onDismissRequest = { expanded = false },
            title = { Text("${group.label}入账账户") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OptionRow("自动选择", bound == null) { select(null) }
                    if (accounts.isEmpty()) EmptyHint("暂无账户，可在设置中添加账户或刷新同步")
                    accounts.forEach { item ->
                        OptionRow(item.name, item.syncId == bound) { select(item.syncId) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { expanded = false }) { Text("取消") } },
        )
    }
}

// ==================== 设置 ====================
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun SettingsDialog(vm: MainViewModel, onDismiss: () -> Unit, onLogout: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var confirmLogout by remember { mutableStateOf(false) }
    var reminderOn by remember { mutableStateOf(ReminderSettings.isEnabled(ctx)) }
    var showTimePicker by remember { mutableStateOf(false) }
    var pendingEnable by remember { mutableStateOf(false) }
    val owner = vm.repo.owner
    var captureMaster by remember(owner) { mutableStateOf(CapturePrefs.masterEnabled(ctx, owner)) }
    var listenerOk by remember { mutableStateOf(CapturePrefs.listenerEnabled(ctx)) }
    var captureGroups by remember(owner) { mutableStateOf(CapturePrefs.enabledGroups(ctx, owner)) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) listenerOk = CapturePrefs.listenerEnabled(ctx)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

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
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("LifeCost v${com.lifecost.app.BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LedgerSettings(vm, onLogout)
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
                                android.os.Build.VERSION.SDK_INT < 33 ||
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
                            Text("打开电池优化设置")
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
                                !captureMaster -> "仅对当前账号生效，读取所选支付通知（未开启）"
                                !listenerOk -> "需在系统设置授予「通知使用权」"
                                else -> "从已开启的来源自动记账，联网后同步"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    androidx.compose.material3.Switch(
                        checked = captureMaster,
                        onCheckedChange = { on ->
                            captureMaster = on
                            CapturePrefs.setMaster(ctx, owner, on)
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
                    val accounts by vm.accounts.collectAsState()
                    // 来源分组开关（动态渲染；默认仅微信+支付宝）
                    CapturePrefs.GROUPS.forEach { g ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(g.label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            androidx.compose.material3.Switch(
                                checked = g.id in captureGroups,
                                onCheckedChange = { on ->
                                    CapturePrefs.setGroupEnabled(ctx, owner, g.id, on)
                                    captureGroups = CapturePrefs.enabledGroups(ctx, owner)
                                },
                            )
                        }
                        if (g.id in captureGroups) CaptureAccountPicker(owner, g, accounts)
                    }
                    Text(
                        "· 手机银行需在银行 App 内开启动账提醒\n· 指定账户不可用时暂停该来源，直至重新选择或账户恢复\n· 缺少共同交易号时可能重复，请定期核对带「自动」前缀的账单",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text("离线记账，联网同步至 cost.mcylyr.cn", style = MaterialTheme.typography.bodyMedium)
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
            text = { Text("未同步的记录会保留在本机，重新登录此账号后继续同步。") },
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
