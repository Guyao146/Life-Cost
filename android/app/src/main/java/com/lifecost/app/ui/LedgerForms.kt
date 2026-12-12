package com.lifecost.app.ui

import com.lifecost.app.data.AccountEntity
import com.lifecost.app.data.CategoryEntity
import com.lifecost.app.data.ItemCategoryEntity
import com.lifecost.app.data.ItemWithInfo
import com.lifecost.app.data.TxWithInfo
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth

private val moneyPattern = Regex("""[0-9]+(\.[0-9]{1,2})?""")
private val quantityPattern = Regex("""[0-9]+(\.[0-9]+)?""")
private val datePattern = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}""")
private val monthPattern = Regex("""[0-9]{4}-[0-9]{2}""")
private const val MAX_SAFE_CENTS = 9_007_199_254_740_991L

internal fun parseAmount(input: String): Double? {
    val text = input.trim()
    if (!moneyPattern.matches(text)) return null
    val amount = text.toDoubleOrNull() ?: return null
    val cents = Math.round(amount * 100)
    if (cents !in 1..MAX_SAFE_CENTS || cents / 100.0 != amount) return null
    return amount.takeIf { BigDecimal.valueOf(cents, 2).compareTo(BigDecimal(text)) == 0 }
}

internal fun parseQuantity(input: String): Double? {
    val text = input.trim()
    if (!quantityPattern.matches(text)) return null
    return text.toDoubleOrNull()?.takeIf { value ->
        value.isFinite() && (value > 0 || text.all { it == '0' || it == '.' })
    }
}

internal fun decimalText(value: Double): String =
    if (value.isFinite()) BigDecimal.valueOf(value).stripTrailingZeros().toPlainString() else ""

internal fun parseDay(input: String): LocalDate? {
    val text = input.trim()
    if (!datePattern.matches(text)) return null
    return runCatching { LocalDate.parse(text) }.getOrNull()?.takeIf { it.year > 0 }
}

internal fun parseMonth(input: String): YearMonth? {
    val text = input.trim()
    if (!monthPattern.matches(text)) return null
    return runCatching { YearMonth.parse(text) }.getOrNull()?.takeIf { it.year > 0 }
}

internal data class BillDraft(
    val localId: Long? = null,
    val isCopy: Boolean = false,
    val type: String = "expense",
    val accountId: Int = 0,
    val categoryId: Int = 0,
    val amount: String = "",
    val description: String = "",
    val date: String = LocalDate.now().toString(),
) {
    fun error(accounts: List<AccountEntity>, categories: List<CategoryEntity>): String? = when {
        accounts.isEmpty() -> "暂无账户，请先在设置中添加账户或刷新同步"
        accountId == 0 || accounts.none { it.id == accountId } -> "请重新选择账户"
        type != "expense" && type != "income" -> "请选择支出或收入"
        categories.none { it.type == type } -> "暂无对应分类，请先在设置中添加分类或刷新同步"
        categoryId == 0 || categories.none { it.id == categoryId && it.type == type } -> "请选择对应的收支分类"
        amount.isBlank() -> "请填写金额"
        parseAmount(amount) == null -> "请输入有效的正数金额，最多两位小数"
        parseDay(date) == null -> "请填写有效日期 YYYY-MM-DD"
        else -> null
    }
}

internal fun TxWithInfo.toBillDraft(copyDate: String? = null) = BillDraft(
    localId = if (copyDate == null) localId else null,
    isCopy = copyDate != null,
    type = type,
    accountId = accountId,
    categoryId = categoryId,
    amount = decimalText(amount),
    description = description,
    date = copyDate ?: date,
)

internal data class ItemDraft(
    val localId: Long? = null,
    val categoryId: Int = 0,
    val name: String = "",
    val quantity: String = "1",
    val unit: String = "个",
    val location: String = "",
    val expireDate: String = "",
    val threshold: String = "",
    val note: String = "",
) {
    val thresholdValue get() = parseQuantity(threshold.ifBlank { "0" })

    fun error(categories: List<ItemCategoryEntity>): String? = when {
        categories.isEmpty() -> "暂无物品分类，请先在设置中添加分类或刷新同步"
        categoryId == 0 || categories.none { it.id == categoryId } -> "请选择物品分类"
        name.isBlank() -> "请填写物品名"
        parseQuantity(quantity) == null -> "数量必须为非负数"
        thresholdValue == null -> "低库存阈值必须为非负数"
        expireDate.isNotBlank() && parseDay(expireDate) == null -> "请填写有效的到期日期 YYYY-MM-DD"
        else -> null
    }
}

internal fun ItemWithInfo.toItemDraft() = ItemDraft(
    localId = localId,
    categoryId = categoryId,
    name = name,
    quantity = decimalText(quantity),
    unit = unit,
    location = location,
    expireDate = expireDate.orEmpty(),
    threshold = decimalText(threshold),
    note = note,
)

internal val ItemWithInfo.historyItemId: Int
    get() = if (id > 0) id else -localId.toInt()
