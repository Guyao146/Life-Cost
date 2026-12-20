package com.lifecost.app.billimport

import com.lifecost.app.capture.PaymentParser
import java.time.LocalDate
import java.time.LocalDateTime

/** 下游只保留去重所需的摘要，避免把支付单号写入账本。 */
internal data class ImportRecord(
    val syncId: String,
    val captureId: String?,
    val time: LocalDateTime,
    val type: String,
    val cents: Long,
    val detail: String,
    val sameFingerprint: Boolean,
) {
    val day: LocalDate get() = time.toLocalDate()
}

internal data class ImportDocument(
    val owner: Long,
    val source: PaymentSource,
    val records: List<ImportRecord>,
    val skipped: List<SkippedBill>,
) {
    private val dates = records.map { it.day } + skipped.mapNotNull { it.date }
    val firstDay = dates.minOrNull()
    val lastDay = dates.maxOrNull()
}

internal fun ParsedBill.prepare(owner: Long): ImportDocument {
    require(owner > 0)
    val occurrences = mutableMapOf<String, Int>()
    val records = entries.map { entry ->
        val trade = entry.tradeNo?.takeIf { it.isNotBlank() }?.let(PaymentParser::digest)
        val detail = listOf(entry.merchant, entry.product).map { it.trim() }
            .filter { it.isNotBlank() && it != "/" }.distinct().joinToString(" · ")
            .ifBlank { entry.category.ifBlank { if (entry.type == "expense") "付款" else "收款" } }
            .take(128)
        var occurrence = 0
        val id = if (trade != null) {
            PaymentParser.importId(owner, source.groupId, trade)
        } else {
            // 同一秒也可能发生两笔相同支付。保留各次出现，重复指纹交给用户核对。
            val key = PaymentParser.digest("$owner|${entry.time}|${entry.type}|${entry.cents}|$detail")
            occurrence = occurrences.getOrDefault(key, 0)
            occurrences[key] = occurrence + 1
            "bill-${source.groupId}-noid-$key-$occurrence"
        }
        val capture = trade?.let { PaymentParser.captureId(owner, "trade|$it", entry.cents / 100.0, entry.type) }
        ImportRecord(id, capture, entry.time, entry.type, entry.cents, detail, occurrence > 0)
    }
    return ImportDocument(owner, source, records.sortedByDescending { it.time }, skipped)
}

internal data class ImportPeriod(val start: LocalDate, val end: LocalDate) {
    init { require(!end.isBefore(start)) }
    operator fun contains(day: LocalDate) = day >= start && day <= end
}

internal data class PreviewLine(val record: ImportRecord, val warning: String?)

internal data class BillPreview(
    val source: PaymentSource,
    val owner: Long,
    val period: ImportPeriod,
    val lines: List<PreviewLine>,
    val duplicates: Int,
    val skipped: Map<SkipReason, Int>,
    val outside: Int,
) {
    fun safeIds(type: String) = lines.filter { it.warning == null && it.record.type == type }
        .mapTo(mutableSetOf()) { it.record.syncId }
}

internal data class ImportTarget(
    val account: String?,
    val expense: String?,
    val income: String?,
)

internal data class ImportResult(val inserted: Int, val skipped: Int, val lastDay: LocalDate?)
