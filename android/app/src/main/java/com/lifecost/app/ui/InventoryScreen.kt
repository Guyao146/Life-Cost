package com.lifecost.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lifecost.app.data.ItemWithInfo
import kotlin.math.abs

/** 库存页：提醒区 + 物品清单 + 添加/盘点 */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun InventoryScreen(vm: MainViewModel) {
    val items by vm.items.collectAsState()
    val itemCategories by vm.itemCategories.collectAsState()
    val alerts by vm.invAlerts.collectAsState()
    val invMsg by vm.inventoryMsg.collectAsState()

    var showAddSheet by remember { mutableStateOf(false) }
    var checkItem by remember { mutableStateOf<ItemWithInfo?>(null) }
    var deleteItem by remember { mutableStateOf<ItemWithInfo?>(null) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---- 提醒区 ----
        if (alerts.expired.isNotEmpty() || alerts.expiring.isNotEmpty() || alerts.lowStock.isNotEmpty()) {
            item {
                enterBlock {
                    Card(
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    ) {
                        Column(Modifier.fillMaxWidth().padding(16.dp)) {
                            Text("库存提醒", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(8.dp))

                            AlertRow(
                                label = "已过期", color = MaterialTheme.colorScheme.error,
                                items = alerts.expired.map { it.name + "（剩" + expiredDays(it.expireDate) + "天）" },
                            )
                            AlertRow(
                                label = "临期", color = warningColor(),
                                items = alerts.expiring.map { it.name + "（剩" + expiringDays(it.expireDate) + "天）" },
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
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("物品清单", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "共 ${alerts.total} 种",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(onClick = { showAddSheet = true }, shape = MaterialTheme.shapes.large) {
                    Icon(Icons.Filled.Inventory2, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("添加物品")
                }
            }
        }

        // ---- 错误提示 ----
        if (invMsg.isNotEmpty()) {
            item {
                Card(
                    shape = MaterialTheme.shapes.medium,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                ) {
                    Text(
                        invMsg, modifier = Modifier.fillMaxWidth().padding(12.dp),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
        }

        // ---- 物品列表 ----
        if (items.isEmpty()) {
            item { EmptyHint("还没有物品\n点“添加物品”开始盘点") }
        } else {
            itemsIndexed(items) { index, item ->
                staggerEnter(index) {
                    ItemRow(item, onCheck = { checkItem = item }, onDelete = { deleteItem = item })
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }

    // ---- 添加物品弹窗 ----
    if (showAddSheet) {
        AddItemSheet(vm = vm, itemCategories = itemCategories, onDismiss = { showAddSheet = false })
    }
    // ---- 盘点弹窗 ----
    checkItem?.let { item -> CheckItemDialog(vm, item) { checkItem = null } }
    // ---- 删除确认 ----
    deleteItem?.let { item ->
        AlertDialog(
            onDismissRequest = { deleteItem = null },
            title = { Text("删除物品") },
            text = { Text("${item.name}（${fmtQty(item.quantity, item.unit)}）的历史盘点记录会保留。") },
            confirmButton = {
                TextButton(onClick = { vm.deleteItem(item.localId); deleteItem = null }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleteItem = null }) { Text("取消") } },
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
@Composable
private fun ItemRow(item: ItemWithInfo, onCheck: () -> Unit, onDelete: () -> Unit) {
    val expired = item.expireDate != null && item.expireDate < MainViewModel.today()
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
            Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(42.dp)
                    .background(Color(android.graphics.Color.parseColor(item.categoryColor ?: "#64748B")), MaterialTheme.shapes.medium),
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
                item.expireDate?.let {
                    Text(
                        "保质期至 $it" + (if (expired) " · 已过期！" else ""),
                        fontSize = 12.sp,
                        color = if (expired) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (low) {
                    Text("低库存预警", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                }
            }
            TextButton(onClick = onCheck) { Text("盘点") }
            IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, null, tint = MaterialTheme.colorScheme.error) }
        }
    }
}

// ==================== 添加物品 BottomSheet ====================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddItemSheet(vm: MainViewModel, itemCategories: List<com.lifecost.app.data.ItemCategoryEntity>, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var quantity by remember { mutableStateOf("") }
    var unit by remember { mutableStateOf("") }
    var location by remember { mutableStateOf("") }
    var expireDate by remember { mutableStateOf("") }
    var threshold by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var categoryId by remember { mutableStateOf(0) }

    val sheetState = rememberModalBottomSheetState()

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .imePadding()
                .padding(bottom = 24.dp),
        ) {
            Text("添加物品", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))

            // 分类 chips
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                itemCategories.forEach { c ->
                    val selected = categoryId == c.id
                    Text(
                        c.icon + " " + c.name,
                        modifier = Modifier
                            .clickable { categoryId = c.id }
                            .background(
                                if (selected) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceContainerHigh,
                                RoundedCornerShape(50),
                            )
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))

            OutlinedTextField(
                value = name, onValueChange = { name = it },
                label = { Text("物品名") },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
            )
            Spacer(Modifier.height(8.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = quantity, onValueChange = { quantity = it },
                    label = { Text("数量") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f), singleLine = true,
                )
                OutlinedTextField(
                    value = unit, onValueChange = { unit = it },
                    label = { Text("单位") },
                    modifier = Modifier.weight(1f), singleLine = true,
                )
            }
            Spacer(Modifier.height(8.dp))

            OutlinedTextField(
                value = location, onValueChange = { location = it },
                label = { Text("存放位置（可选）") },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
            )
            Spacer(Modifier.height(8.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = expireDate, onValueChange = { expireDate = it },
                    label = { Text("保质期至（可选 YYYY-MM-DD）") },
                    modifier = Modifier.weight(1f), singleLine = true,
                )
                OutlinedTextField(
                    value = threshold, onValueChange = { threshold = it },
                    label = { Text("低库存阈值（0=不提醒）") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f), singleLine = true,
                )
            }
            Spacer(Modifier.height(8.dp))

            OutlinedTextField(
                value = note, onValueChange = { note = it },
                label = { Text("备注（可选）") },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
            )
            Spacer(Modifier.height(16.dp))

            Button(
                onClick = {
                    vm.addItem(
                        categoryId = categoryId,
                        name = name,
                        quantity = quantity.toDoubleOrNull() ?: 1.0,
                        unit = unit,
                        location = location,
                        expireDate = expireDate.ifBlank { null },
                        threshold = threshold.toDoubleOrNull() ?: 0.0,
                        note = note,
                    )
                    onDismiss()
                },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text("保存", fontSize = 16.sp) }
        }
    }
}

// ==================== 盘点弹窗 ====================
@Composable
private fun CheckItemDialog(vm: MainViewModel, item: ItemWithInfo, onDismiss: () -> Unit) {
    var qty by remember { mutableStateOf(item.quantity.toString()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("盘点：${item.name}") },
        text = {
            Column {
                Text(
                    "当前库存：${fmtQty(item.quantity, item.unit)}（${item.location.ifBlank { "未填写位置" }}）",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = qty, onValueChange = { qty = it },
                    label = { Text("实际数量") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                )
                item.expireDate?.let {
                    Spacer(Modifier.height(8.dp))
                    Text("保质期至 $it", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                vm.checkItem(item.localId, qty.toDoubleOrNull() ?: item.quantity, MainViewModel.today())
                onDismiss()
            }) { Text("确认盘点") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

// ==================== 工具 ====================
fun fmtQty(q: Double, unit: String): String = "${trimZero(q)}${unit}"

private fun trimZero(n: Double): String = {
    val r = Math.round(n * 100.0) / 100.0
    if (r % 1.0 == 0.0) r.toInt().toString() else r.toString()
}()

/** 过期天数（负数 = 已过期天数） */
private fun expiredDays(date: String?): Int =
    if (date == null) 0 else abs(java.time.Duration.between(java.time.LocalDate.now(), java.time.LocalDate.parse(date)).toDays().toInt())

/** 剩余天数 */
private fun expiringDays(date: String?): Int =
    if (date == null) 0 else java.time.Duration.between(java.time.LocalDate.now(), java.time.LocalDate.parse(date)).toDays().toInt()
