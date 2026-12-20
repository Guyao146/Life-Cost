package com.lifecost.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lifecost.app.data.AccountEntity
import com.lifecost.app.data.CategoryEntity
import com.lifecost.app.data.ItemCategoryEntity
import com.lifecost.app.data.ItemWithInfo
import com.lifecost.app.data.Repository
import com.lifecost.app.data.SummaryRow
import com.lifecost.app.data.TokenStore
import com.lifecost.app.sync.SyncEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.YearMonth
import java.util.Calendar
import java.util.Locale

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MainViewModel(
    internal val repo: Repository,
    private val tokenStore: TokenStore,
) : ViewModel() {

    val loggedIn: Boolean get() = tokenStore.isLoggedIn

    // ---- 全局状态 ----
    val syncLabel = MutableStateFlow(if (tokenStore.isLoggedIn) "离线" else "")
    val pendingCount = repo.observePendingCount().stateIn(viewModelScope, SharingStarted.WhileSubscribed(3000), 0)
    val toast = MutableStateFlow<String?>(null)
    val saving = MutableStateFlow(false)
    internal val billImport = BillImportSession(viewModelScope, repo) { backgroundSync() }
    internal val billExport = BillExport(
        scope = viewModelScope,
        loadAll = {
            repo.observeTransactions(
                start = null, end = null, accountId = 0, categoryId = 0, type = null,
            ).first()
        },
        onMessage = { toast.value = it },
    )

    // ---- 账单筛选 ----
    internal val billFilter = MutableStateFlow(BillFilter(currentMonth()))
    internal val bills = billFilter.map { it.copy(keyword = "") }.distinctUntilChanged()
        .flatMapLatest { query ->
            repo.observeTransactions(
                start = "${query.month}-01", end = monthEnd(query.month),
                accountId = query.accountId, categoryId = 0, type = query.type,
            ).combine(billFilter) { transactions, filter ->
                BillResults(query.copy(keyword = filter.keyword), transactions)
            }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(3000), null)

    val accounts: StateFlow<List<AccountEntity>> =
        repo.observeAccounts()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(3000), emptyList())

    val categories: StateFlow<List<CategoryEntity>> =
        repo.observeCategories().stateIn(viewModelScope, SharingStarted.WhileSubscribed(3000), emptyList())

    // ---- 库存 ----
    val itemCategories: StateFlow<List<ItemCategoryEntity>> =
        repo.observeItemCategories().stateIn(viewModelScope, SharingStarted.WhileSubscribed(3000), emptyList())

    val items: StateFlow<List<ItemWithInfo>?> =
        repo.observeItems().stateIn(viewModelScope, SharingStarted.WhileSubscribed(3000), null)

    val invAlerts = repo.observeItems().map { repo.inventoryAlerts() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(3000), Repository.InventoryAlerts(0, emptyList(), emptyList(), emptyList()))

    val statMonth = MutableStateFlow(currentMonth())
    val statsSummary = statMonth.flatMapLatest { repo.monthSummary("$it-01", monthEnd(it)) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(3000), SummaryRow(0.0, 0.0, 0))
    val catStats = statMonth.flatMapLatest { repo.byCategory("expense", "$it-01", monthEnd(it)) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(3000), emptyList())

    fun refreshAll() {
        viewModelScope.launch {
            syncLabel.value = "同步中…"
            when (val r = repo.fullSync()) {
                is SyncEngine.SyncResult.Success -> syncLabel.value = "已同步 ${timeNow()}"
                is SyncEngine.SyncResult.Failure -> syncLabel.value = r.message
            }
        }
    }

    /** 轻量增量同步：进前台/记账后触发 */
    fun backgroundSync() {
        if (!tokenStore.isLoggedIn) return
        viewModelScope.launch {
            when (val r = repo.incrementalSync()) {
                is SyncEngine.SyncResult.Success -> syncLabel.value = "已同步 ${timeNow()}"
                is SyncEngine.SyncResult.Failure -> syncLabel.value = r.message
            }
        }
    }

    private fun saveLocally(message: String, onSaved: () -> Unit, write: suspend () -> Unit) {
        if (!saving.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                write()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                toast.value = "本地保存失败，请重试"
                return@launch
            } finally {
                saving.value = false
            }
            onSaved()
            toast.value = message
            backgroundSync()
        }
    }

    internal fun saveBill(draft: BillDraft, onSaved: () -> Unit) {
        draft.error(accounts.value, categories.value)?.let { toast.value = it; return }
        val amount = parseAmount(draft.amount) ?: return
        val description = draft.description.trim()
        val date = draft.date.trim()
        saveLocally(if (draft.localId == null) "已新增账单" else "已更新账单", onSaved) {
            if (draft.localId == null) {
                repo.addTransaction(draft.accountId, draft.categoryId, draft.type, amount, description, date)
            } else {
                repo.updateTransaction(draft.localId, draft.accountId, draft.categoryId, draft.type, amount, description, date)
            }
        }
    }

    fun deleteTransaction(localId: Long, onSaved: () -> Unit) {
        saveLocally("已删除账单", onSaved) { repo.deleteTransaction(localId) }
    }

    // ---- 库存操作 ----
    internal fun saveItem(draft: ItemDraft, onSaved: () -> Unit) {
        draft.error(itemCategories.value)?.let { toast.value = it; return }
        val quantity = parseQuantity(draft.quantity) ?: return
        val threshold = draft.thresholdValue ?: return
        val name = draft.name.trim()
        val unit = draft.unit.trim().ifBlank { "个" }
        val location = draft.location.trim()
        val expireDate = draft.expireDate.trim().ifBlank { null }
        val note = draft.note.trim()
        saveLocally(if (draft.localId == null) "已添加物品" else "已更新物品", onSaved) {
            if (draft.localId == null) {
                repo.addItem(draft.categoryId, name, quantity, unit, location, expireDate, threshold, note)
            } else {
                repo.updateItem(draft.localId, draft.categoryId, name, quantity, unit, location, expireDate, threshold, note)
            }
        }
    }

    fun deleteItem(localId: Long, onSaved: () -> Unit) {
        saveLocally("已删除物品", onSaved) { repo.deleteItem(localId) }
    }

    fun checkItem(localId: Long, quantity: String, date: String, onSaved: () -> Unit) {
        val actual = parseQuantity(quantity)
        val day = parseDay(date)
        if (actual == null || day == null) {
            toast.value = "请检查盘点数量和日期"
            return
        }
        saveLocally("已保存盘点记录", onSaved) { repo.checkItem(localId, actual, day.toString()) }
    }

    suspend fun itemCheckHistory(item: ItemWithInfo) = repo.itemCheckHistory(item.historyItemId)

    suspend fun inspectQrLogin(id: String) = repo.inspectQrLogin(id)

    suspend fun decideQrLogin(id: String, approve: Boolean) = repo.decideQrLogin(id, approve)

    fun logout() {
        billImport.close()
        viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { repo.logout() }
    }

    // ---- 工具 ----
    companion object {
        fun currentMonth(): String = YearMonth.now().toString()

        fun monthEnd(month: String): String = YearMonth.parse(month).atEndOfMonth().toString()

        fun timeNow(): String =
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Calendar.getInstance().time)

        fun today(): String = LocalDate.now().toString()
    }
}
