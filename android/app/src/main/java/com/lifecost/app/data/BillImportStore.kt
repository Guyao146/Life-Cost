package com.lifecost.app.data

import androidx.room.withTransaction
import com.lifecost.app.billimport.BillPreview
import com.lifecost.app.billimport.ImportDocument
import com.lifecost.app.billimport.ImportPeriod
import com.lifecost.app.billimport.ImportRecord
import com.lifecost.app.billimport.ImportResult
import com.lifecost.app.billimport.ImportTarget
import com.lifecost.app.billimport.PreviewLine
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatterBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class BillImportStore(
    private val db: AppDatabase,
    private val session: SyncSession,
    private val owner: Long,
) {
    private val dao = db.transactionDao()
    private val zone = ZoneId.of("Asia/Shanghai")
    private val timestamp = DateTimeFormatterBuilder().appendInstant(3).toFormatter()

    private fun checkOwner(expected: Long) {
        check(expected == owner && owner > 0 && session.userId == owner && session.token.isNotBlank()) {
            "登录账号已变更，请重新选择账单"
        }
    }

    private data class Match(val date: String, val type: String, val cents: Long)

    private suspend fun known(records: List<ImportRecord>, period: ImportPeriod): Pair<Set<String>, Map<Match, String>> {
        if (records.isEmpty()) return emptySet<String>() to emptyMap()
        val ids = records.flatMap { listOfNotNull(it.syncId, it.captureId) }.distinct()
        val exact = ids.chunked(800).flatMap { dao.existingIds(it) }.toHashSet()
        val similar = mutableMapOf<Match, String>()
        for (row in dao.activeBetween(period.start.toString(), period.end.toString())) {
            if (row.syncId.startsWith("bill-") && !row.syncId.contains("-noid-")) continue
            val key = Match(row.date, row.type, Math.round(row.amount * 100))
            similar[key] = row.description.ifBlank { "已有同日同额账单" }.take(48)
        }
        return exact to similar
    }

    private fun ImportRecord.match() = Match(day.toString(), type, cents)

    suspend fun preview(document: ImportDocument, period: ImportPeriod): BillPreview = withContext(Dispatchers.Default) {
        checkOwner(document.owner)
        val records = document.records.filter { it.day in period }
        val (exact, similar) = known(records, period)
        val seen = mutableSetOf<String>()
        val lines = records.mapNotNull { row ->
            if (row.syncId in exact || row.captureId in exact || !seen.add(row.syncId)) return@mapNotNull null
            val warning = if (row.sameFingerprint) "文件中有相同明细，缺少交易单号"
                else similar[row.match()]?.let { "与已有账单同日同额 · $it" }
            PreviewLine(row, warning)
        }
        val skipped = document.skipped.filter { it.date == null || it.date in period }
        checkOwner(document.owner)
        BillPreview(
            document.source, owner, period, lines, records.size - lines.size,
            skipped.groupingBy { it.reason }.eachCount(),
            document.records.size - records.size + document.skipped.size - skipped.size,
        )
    }

    suspend fun commit(preview: BillPreview, selected: Set<String>, target: ImportTarget): ImportResult = db.withTransaction {
        checkOwner(preview.owner)
        val token = session.token
        val chosen = preview.lines.filter { it.record.syncId in selected }
        require(chosen.isNotEmpty()) { "请至少选择一笔交易" }
        val account = db.accountDao().getAll().singleOrNull { it.isDeleted == 0 && it.syncId == target.account }
            ?: error("入账账户不可用，请重新选择")
        val categories = db.categoryDao().getAll().filter { it.isDeleted == 0 }.associateBy { it.syncId }
        // 文件打开期间也可能收到付款通知或其他设备的同步记录。
        val (exact, similar) = known(chosen.map { it.record }, preview.period)
        var count = 0
        var lastDay: LocalDate? = null
        for ((row, warning) in chosen) {
            if (row.syncId in exact || row.captureId in exact) continue
            if (warning == null && row.match() in similar) continue
            val key = if (row.type == "expense") target.expense else target.income
            val category = categories[key]?.takeIf { it.type == row.type } ?: error("收支分类不可用，请重新选择")
            // 同一支付在不同设备导入时有相同的初始版本，不能覆盖后续编辑和删除。
            val instant = timestamp.format(row.time.atZone(zone).toInstant())
            val bill = TransactionEntity(
                syncId = row.syncId, accountId = account.id, categoryId = category.id,
                type = row.type, amount = row.cents / 100.0, date = row.day.toString(),
                description = "${preview.source.label} · ${row.detail}",
                createdAt = instant, updatedAt = instant, pendingSync = 1,
            )
            if (dao.insertIfNew(bill) != -1L) {
                count++
                if (lastDay == null || row.day > lastDay) lastDay = row.day
            }
        }
        checkOwner(preview.owner)
        check(token == session.token) { "登录状态已变更，请重试" }
        ImportResult(count, chosen.size - count, lastDay)
    }
}
