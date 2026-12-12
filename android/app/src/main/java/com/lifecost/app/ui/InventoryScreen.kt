package com.lifecost.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lifecost.app.data.ItemCategoryEntity
import com.lifecost.app.data.ItemCheckEntity
import com.lifecost.app.data.ItemWithInfo
import kotlinx.coroutines.CancellationException
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** 库存页：提醒区 + 物品清单 + 添加/盘点 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InventoryScreen(vm: MainViewModel) {
    val loadedItems by vm.items.collectAsState()
    val items = loadedItems.orEmpty()
    val itemCategories by vm.itemCategories.collectAsState()
    val alerts by vm.invAlerts.collectAsState()
    val saving by vm.saving.collectAsState()

    var editDraft by remember { mutableStateOf<ItemDraft?>(null) }
    var checkItem by remember { mutableStateOf<ItemWithInfo?>(null) }
    var deleteItem by remember { mutableStateOf<ItemWithInfo?>(null) }
    var historyId by remember { mutableStateOf<Long?>(null) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---- 提醒区 ----
        if (alerts.expired.isNotEmpty() || alerts.expiring.isNotEmpty() || alerts.lowStock.isNotEmpty()) {
            item {
                EnterBlock {
                    Card(
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    ) {
                        Column(Modifier.fillMaxWidth().padding(16.dp)) {
                            Text("库存提醒", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(8.dp))

                            AlertRow(
                                label = "已过期", color = MaterialTheme.colorScheme.error,
                                items = alerts.expired.map { it.name + "（已过期" + abs(expiringDays(it.expireDate)) + "天）" },
                            )
                            AlertRow(
                                label = "临期", color = warningColor(),
                                items = alerts.expiring.map {
                                    val days = expiringDays(it.expireDate)
                                    it.name + if (days == 0) "（今天到期）" else "（剩 $days 天）"
                                },
                            )
                            AlertRow(
                                label = "低库存", color = MaterialTheme.colorScheme.primary,
                                items = alerts.lowStock.map { it.name + "（剩" + fmtQty(it.quantity, it.unit) + "）" },
                            )
                        }
                    }
                }
            }
        }

        // ---- 顶部统计行 ----
        item {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(Modifier.align(Alignment.CenterVertically)) {
                    Text("物品清单", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        if (loadedItems == null) "正在读取…" else "共 ${items.size} 种",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(onClick = { editDraft = ItemDraft() }, shape = MaterialTheme.shapes.large) {
                    Icon(Icons.Filled.Inventory2, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("添加物品")
                }
            }
        }

        // ---- 物品列表 ----
        if (loadedItems != null && items.isEmpty()) {
            item {
                EmptyHint(
                    if (itemCategories.isEmpty()) "暂无物品分类\n请先在设置中添加物品分类或刷新同步"
                    else "还没有物品\n点“添加物品”开始盘点",
                )
            }
        } else {
            itemsIndexed(items, key = { _, item -> item.localId }) { index, item ->
                StaggerEnter(index) {
                    ItemRow(
                        item,
                        onEdit = { editDraft = item.toItemDraft() },
                        onCheck = { checkItem = item },
                        onHistory = { historyId = item.localId },
                        onDelete = { deleteItem = item },
                    )
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }

    // ---- 添加物品弹窗 ----
    editDraft?.let { draft ->
        ItemSheet(
            draft, itemCategories, saving,
            onSave = { if (editDraft != null) vm.saveItem(it) { editDraft = null } },
            onDismiss = { editDraft = null },
        )
    }
    historyId?.let { localId ->
        items.find { it.localId == localId }?.let { item ->
            ItemHistoryDialog(vm, item, onDismiss = { historyId = null })
        }
    }
    // ---- 盘点弹窗 ----
    checkItem?.let { item ->
        CheckItemDialog(
            item, saving,
            onConfirm = { quantity, date ->
                if (checkItem != null) vm.checkItem(item.localId, quantity, date) { checkItem = null }
            },
            onDismiss = { checkItem = null },
        )
    }
    // ---- 删除确认 ----
    deleteItem?.let { item ->
        AlertDialog(
            onDismissRequest = { if (!saving) deleteItem = null },
            title = { Text("删除物品") },
            text = { Text("确认删除 ${item.name}（${fmtQty(item.quantity, item.unit)}）？历史盘点记录会保留。") },
            confirmButton = {
                TextButton(enabled = !saving, onClick = { vm.deleteItem(item.localId) { deleteItem = null } }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(enabled = !saving, onClick = { deleteItem = null }) { Text("取消") } },
        )
    }
}

// ==================== 提醒行 ====================
@Composable
private fun AlertRow(label: String, color: Color, items: List<String>) {
    if (items.isNotEmpty()) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.Start,
            verticalAlignment = Alignment.Top,
        ) {
            Text(
                label, modifier = Modifier.padding(end = 6.dp),
                color = color, fontWeight = FontWeight.Bold, fontSize = 13.sp,
            )
            Text(items.joinToString("，"), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}

// ==================== 物品行 ====================
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ItemRow(
    item: ItemWithInfo,
    onEdit: () -> Unit,
    onCheck: () -> Unit,
    onHistory: () -> Unit,
    onDelete: () -> Unit,
) {
    val expiry = parseDay(item.expireDate.orEmpty())
    val expired = expiry?.isBefore(LocalDate.now()) == true
    val low = item.threshold > 0 && item.quantity <= item.threshold

    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            // 明暗随动：日间浅红底、夜间深红底（原硬编码浅色，夜间刺眼）
            containerColor = if (expired) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(42.dp)
                    .background(categoryColor(item.categoryColor), MaterialTheme.shapes.medium),
                contentAlignment = Alignment.Center,
            ) {
                Text((item.categoryIcon ?: "📦"), color = Color.White, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(item.name, fontWeight = FontWeight.SemiBold)
                Text(
                    listOf(
                        fmtQty(item.quantity, item.unit),
                        item.location.takeIf { it.isNotBlank() },
                        item.categoryName,
                    ).filterNotNull().joinToString(" · "),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                item.expireDate?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        if (expiry == null) "到期日期无效，请编辑" else "保质期至 $it" + (if (expired) " · 已过期！" else ""),
                        fontSize = 12.sp,
                        color = if (expired || expiry == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (low) {
                    Text("低库存预警", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onEdit) { Text("编辑") }
            TextButton(onClick = onCheck) { Text("盘点") }
            TextButton(onClick = onHistory) { Text("盘点历史") }
            IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, "删除物品", tint = MaterialTheme.colorScheme.error) }
        }
    }
}

// ==================== 添加物品 BottomSheet ====================
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ItemSheet(
    initial: ItemDraft,
    itemCategories: List<ItemCategoryEntity>,
    saving: Boolean,
    onSave: (ItemDraft) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(initial) { mutableStateOf(initial) }
    val error = draft.error(itemCategories)
    ModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                if (initial.localId == null) "添加物品" else "编辑物品",
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                itemCategories.forEach { category ->
                    FilterChip(
                        selected = draft.categoryId == category.id,
                        enabled = !saving,
                        onClick = { draft = draft.copy(categoryId = category.id) },
                        label = { Text("${category.icon} ${category.name}") },
                    )
                }
            }
            OutlinedTextField(
                value = draft.name, onValueChange = { draft = draft.copy(name = it) },
                enabled = !saving,
                label = { Text("物品名") },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = draft.quantity, onValueChange = { draft = draft.copy(quantity = it) },
                    enabled = !saving,
                    label = { Text("数量") },
                    isError = parseQuantity(draft.quantity) == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f), singleLine = true,
                )
                OutlinedTextField(
                    value = draft.unit, onValueChange = { draft = draft.copy(unit = it) },
                    enabled = !saving,
                    label = { Text("单位") },
                    placeholder = { Text("个") },
                    modifier = Modifier.weight(1f), singleLine = true,
                )
            }
            OutlinedTextField(
                value = draft.location, onValueChange = { draft = draft.copy(location = it) },
                enabled = !saving,
                label = { Text("存放位置（可选）") },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
            )
            OutlinedTextField(
                value = draft.expireDate, onValueChange = { draft = draft.copy(expireDate = it) },
                enabled = !saving,
                label = { Text("保质期至（可选）") },
                placeholder = { Text("YYYY-MM-DD") },
                isError = draft.expireDate.isNotBlank() && parseDay(draft.expireDate) == null,
                modifier = Modifier.fillMaxWidth(), singleLine = true,
            )
            OutlinedTextField(
                value = draft.threshold, onValueChange = { draft = draft.copy(threshold = it) },
                enabled = !saving,
                label = { Text("低库存阈值（留空或 0 不提醒）") },
                isError = draft.thresholdValue == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth(), singleLine = true,
            )
            OutlinedTextField(
                value = draft.note, onValueChange = { draft = draft.copy(note = it) },
                enabled = !saving,
                label = { Text("备注（可选）") },
                modifier = Modifier.fillMaxWidth(), maxLines = 3,
            )
            if (error != null) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            Button(
                enabled = error == null && !saving,
                onClick = { onSave(draft) },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text(if (saving) "保存中…" else "保存", fontSize = 16.sp) }
        }
    }
}

// ==================== 盘点弹窗 ====================
@Composable
internal fun CheckItemDialog(
    item: ItemWithInfo,
    saving: Boolean,
    onConfirm: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var quantity by remember(item.localId) { mutableStateOf(decimalText(item.quantity)) }
    var date by remember(item.localId) { mutableStateOf(MainViewModel.today()) }
    val validQuantity = parseQuantity(quantity) != null
    val validDate = parseDay(date) != null
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("盘点物品") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(item.name, fontWeight = FontWeight.SemiBold)
                Text(
                    "当前库存：${fmtQty(item.quantity, item.unit)}（${item.location.ifBlank { "未填写位置" }}）",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = quantity, onValueChange = { quantity = it },
                    label = { Text("实际数量") },
                    enabled = !saving,
                    isError = !validQuantity,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                )
                if (!validQuantity) Text("数量必须为非负数", color = MaterialTheme.colorScheme.error)
                OutlinedTextField(
                    value = date, onValueChange = { date = it },
                    label = { Text("盘点日期") },
                    enabled = !saving,
                    isError = !validDate,
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                )
                if (!validDate) Text("请填写有效日期 YYYY-MM-DD", color = MaterialTheme.colorScheme.error)
                Text("确认后将更新当前库存并保存盘点记录。", style = MaterialTheme.typography.bodySmall)
                item.expireDate?.let {
                    Text("保质期至 $it", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = validQuantity && validDate && !saving,
                onClick = { onConfirm(quantity, date) },
            ) { Text(if (saving) "保存中…" else "确认盘点") }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun ItemHistoryDialog(vm: MainViewModel, item: ItemWithInfo, onDismiss: () -> Unit) {
    var history by remember(item.historyItemId) { mutableStateOf<List<ItemCheckEntity>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(item.historyItemId, item.pendingSync, attempt) {
        failed = false
        history = null
        try {
            history = vm.itemCheckHistory(item)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("盘点历史") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(item.name, fontWeight = FontWeight.SemiBold)
                when {
                    failed -> {
                        Text("读取盘点记录失败", color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { attempt++ }) { Text("重试") }
                    }
                    history == null -> Text("正在读取…")
                    history.isNullOrEmpty() -> EmptyHint("暂无盘点记录\n确认盘点后可在这里查看")
                    else -> {
                        Text("按盘点日期倒序，最多显示 50 条", style = MaterialTheme.typography.bodySmall)
                        history.orEmpty().forEach { check ->
                            Column(Modifier.fillMaxWidth()) {
                                Text("${check.date} · ${fmtQty(check.quantity, item.unit)}", fontWeight = FontWeight.SemiBold)
                                if (check.note.isNotBlank()) Text(check.note)
                                if (check.pendingSync != 0) {
                                    Text("未同步", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

// ==================== 工具 ====================
fun fmtQty(quantity: Double, unit: String): String = decimalText(quantity).ifEmpty { "—" } + unit

/** 剩余天数 */
private fun expiringDays(date: String?): Int =
    parseDay(date.orEmpty())?.let { ChronoUnit.DAYS.between(LocalDate.now(), it).toInt() } ?: 0
